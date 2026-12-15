import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  AgentNotesStore,
  AgentNotesStoreError,
  createLeaveNoteTool,
  parseNotePreviewMarkdown,
  flattenNotePreviewSpans,
  stripNoteMarkdownSyntax,
  sanitizeNoteBody,
  deriveNoteTitleFromBody,
  buildNotesWallProjection,
  buildContinueNotePrompt,
  isNearDuplicateNotesWallEntry,
  isProactiveCardExpired,
  isResidentTool,
  scopedSubAgentTools,
  filterToolProfile,
  toolInvocationPolicy,
  LEAVE_NOTE_TOOL_NAME,
  NOTES_WALL_INSIGHT_RETENTION_MS,
  NOTES_WALL_MAX_GRID_NOTES,
  NOTE_MAX_AUTO_NOTES_PER_DAY,
  type AgentNotesPersistencePort,
  type CloudProactiveCardItem,
  type SpecialistBot,
} from '../main/ets/index.ts';

class NotesMemoryPersistence implements AgentNotesPersistencePort {
  raw: string | null = null;
  writes: number = 0;

  constructor(initial: string | null = null) {
    this.raw = initial;
  }

  async read(): Promise<string | null> {
    return this.raw;
  }

  async writeAtomic(raw: string): Promise<void> {
    this.writes += 1;
    this.raw = raw;
  }
}

const sampleBot = (): SpecialistBot => ({
  id: 'bot-travel',
  name: '旅行搭子',
  avatarEmoji: '🧳',
  tagline: '行程与机酒',
  instructions: '帮我安排周末短途',
  conversationId: 'conv-bot-travel',
  createdAtMs: 1000,
  updatedAtMs: 1000,
  unreadCount: 0,
  lastMessagePreview: '',
  lastMessageAtMs: 0,
});

describe('AgentNotesStore & persistence', () => {
  it('supports atomic persistence, idempotent explicit ids, pin/read/archive and corrupt file protection', async () => {
    const port = new NotesMemoryPersistence();
    let now = 100_000;
    const store = new AgentNotesStore({ persistence: port, clock: () => ++now });

    const cronNote = await store.add({
      id: 'cron:daily-brief:run:1',
      title: '每日晨报',
      body: '**今日重点**：天气转凉，记得带伞。',
      authorName: 'Amber',
      isMainPersona: true,
      sourceKind: 'cron',
    });
    // Idempotent retry with same explicit id must not duplicate
    const retry = await store.add({
      id: 'cron:daily-brief:run:1',
      title: '每日晨报',
      body: '重复写入',
      authorName: 'Amber',
      isMainPersona: true,
      sourceKind: 'cron',
    });
    assert.equal(retry.id, cronNote.id);
    assert.equal(store.listActive().length, 1);
    assert.equal(store.unreadCount(), 1);

    await store.markRead(cronNote.id);
    assert.equal(store.unreadCount(), 0);
    await store.togglePinned(cronNote.id);
    assert.equal(store.findById(cronNote.id)?.pinned, true);

    // Reload from persistence
    const reloaded = new AgentNotesStore({ persistence: port });
    await reloaded.ensureLoaded();
    assert.equal(reloaded.listActive().length, 1);
    assert.equal(reloaded.listActive()[0].pinned, true);

    // Archive hides note and persists
    await reloaded.archive(cronNote.id);
    assert.equal(reloaded.listActive().length, 0);

    // Corrupt JSON rejected without clobbering
    const badPort = new NotesMemoryPersistence('{"notes": "oops"}');
    const badStore = new AgentNotesStore({ persistence: badPort });
    await assert.rejects(() => badStore.ensureLoaded(), /无法读取动态便签/);
    assert.equal(badPort.writes, 0);
  });
});

describe('leave_note resident tool & scoping', () => {
  it('posts a note with specialist bot attribution without approval and stays isolated from subagents', async () => {
    const store = new AgentNotesStore({ clock: () => 200_000 });
    const tool = createLeaveNoteTool({
      notesStore: store,
      conversationId: 'conv-bot-travel',
      authorDescriptorProvider: () => ({
        botId: 'bot-travel',
        name: '旅行搭子',
        avatarEmoji: '🧳',
        isMainPersona: false,
      }),
    });

    assert.equal(tool.name, LEAVE_NOTE_TOOL_NAME);
    assert.equal(tool.needsApproval, false);
    assert.equal(tool.allowsAutoApproval, true);
    assert.equal(isResidentTool(tool.name, 'context'), true);
    assert.equal(toolInvocationPolicy(tool, {}).needsApproval, false);
    assert.equal(filterToolProfile([tool], 'minimal').tools.length, 1);
    assert.equal(scopedSubAgentTools([tool]).some((t) => t.name === LEAVE_NOTE_TOOL_NAME), false);

    const res = JSON.parse(((await tool.execute({
      title: '京都枫叶季机票降价',
      body: '直飞往返降到 **2,380 元**，详见 [航班对比](https://example.com/flight)。',
    }))[0] as { text: string }).text);
    assert.equal(res.ok, true);
    assert.equal(res.status, 'posted');
    assert.equal(res.note.author_name, '旅行搭子');
    assert.equal(res.note.is_main_persona, false);
    assert.equal(store.listActive().length, 1);
  });
});

describe('Markdown preview cleaning & rich inline spans', () => {
  it('strips raw **, ###, [label](url), code fences and preserves inline styles without raw markers', () => {
    const raw = [
      '### 本周**摘要** ###',
      '',
      '> **重点结论**: `amberd` 运行稳定，详见 [巡检报告](https://example.com/report)。',
      '- [x] 核对 **预算** 与 *报销*',
      '- [ ] 检查 ~~旧提醒~~ 与 foo_bar_baz 变量',
      '- 普通列表项 ![截图](https://example.com/a.png)',
      '---',
      '```ts',
      'const ok = true;',
      '```',
    ].join('\n');

    const lines = parseNotePreviewMarkdown(raw);
    const flat = flattenNotePreviewSpans(lines);
    const plain = stripNoteMarkdownSyntax(raw);

    // Zero raw Markdown markers leaked
    assert.equal(plain.includes('**'), false);
    assert.equal(plain.includes('###'), false);
    assert.equal(plain.includes(']('), false);
    assert.equal(plain.includes('```'), false);
    assert.equal(plain.includes('~~'), false);

    // Content preserved cleanly
    assert.ok(plain.includes('本周摘要'));
    assert.ok(plain.includes('重点结论: amberd 运行稳定，详见 巡检报告。'));
    assert.ok(plain.includes('✓ 核对 预算 与 报销'));
    assert.ok(plain.includes('○ 检查 旧提醒 与 foo_bar_baz 变量'));
    assert.ok(plain.includes('• 普通列表项 截图'));
    assert.ok(plain.includes('const ok = true;'));

    // Inline spans preserve bold/italic/code/strike formatting
    assert.ok(flat.some((s) => s.kind === 'bold' && s.text === '重点结论'));
    assert.ok(flat.some((s) => s.kind === 'code' && s.text === 'amberd'));
    assert.ok(flat.some((s) => s.kind === 'italic' && s.text === '报销'));
    assert.ok(flat.some((s) => s.kind === 'strike' && s.text === '旧提醒'));
  });
});

describe('Notes Wall projection (leave_note + Cron + Cloud ProactiveCard)', () => {
  it('promotes pinned/unread focus postcard, cleans Markdown titles, distinguishes authors, and respects archive', async () => {
    let now = 500_000;
    const store = new AgentNotesStore({ clock: () => (now += 1000) });
    const botNote = await store.add({
      title: '### **机票提醒**',
      body: '**摘要**: 东京往返降价，[点此查看](https://example.com) 123e4567-e89b-12d3-a456-426614174000',
      authorBotId: 'bot-travel',
      authorName: '旧名字',
      authorAvatarEmoji: '✈️',
      isMainPersona: false,
      sourceKind: 'bot_note',
    });
    const cronNote = await store.add({
      id: 'cron:1:run:1',
      title: '早间新闻汇总',
      body: '科技与金融 3 条要闻',
      authorName: 'Amber',
      isMainPersona: true,
      sourceKind: 'cron',
    });
    await store.markRead(cronNote.id);

    const cloudCards = [
      {
        signalId: 'sig-1',
        eventId: 'proactive:sig-1',
        title: '**云端巡检**：会议准备',
        text: '下午 3 点评审会的要点已备好',
        receivedAtMs: 505_000,
        conversationId: 'conv-main',
        feedbackState: null,
      },
      {
        signalId: 'sig-dismissed',
        eventId: 'proactive:sig-dismissed',
        title: '已忽略的提醒',
        text: '不应出现',
        receivedAtMs: 506_000,
        conversationId: 'conv-main',
        feedbackState: 'dismiss',
      },
    ];

    const proj = buildNotesWallProjection({
      notesState: store.snapshot(),
      cloudCards,
      mainConversationId: 'conv-main',
      mainPersonaName: '小琥珀',
      specialistBots: [sampleBot()],
    });

    // Latest unread cloud card promoted to focusNote; dismissed card excluded
    assert.equal(proj.focusNote?.id, 'cloud:sig-1');
    assert.equal(proj.focusNote?.title, '云端巡检：会议准备');
    assert.equal(proj.focusNote?.authorName, '小琥珀');
    assert.equal(proj.focusNote?.isMainPersona, true);
    assert.equal(proj.gridNotes.length, 2);
    assert.equal(proj.unreadCount, 2);

    // The preview hides UUIDs while the detail keeps the original Markdown.
    const projectedBotNote = proj.gridNotes.find((n) => n.rawId === botNote.id);
    assert.ok(projectedBotNote !== undefined);
    assert.equal(projectedBotNote.title, '机票提醒');
    assert.equal(projectedBotNote.authorName, '旅行搭子');
    assert.equal(projectedBotNote.authorAvatarEmoji, '🧳');
    assert.equal(projectedBotNote.isMainPersona, false);
    assert.equal(projectedBotNote.body, botNote.body);
    assert.equal(sanitizeNoteBody(projectedBotNote.body).includes('123e4567'), false);

    // Pinning botNote promotes it to focusNote
    await store.togglePinned(botNote.id);
    const afterPin = buildNotesWallProjection({
      notesState: store.snapshot(),
      cloudCards,
      mainConversationId: 'conv-main',
      mainPersonaName: '小琥珀',
      specialistBots: [sampleBot()],
    });
    assert.equal(afterPin.focusNote?.rawId, botNote.id);

    // Archiving cloud card removes it permanently from projection
    await store.archiveCloudCard('sig-1');
    const afterArchive = buildNotesWallProjection({
      notesState: store.snapshot(),
      cloudCards,
      mainConversationId: 'conv-main',
      mainPersonaName: '小琥珀',
      specialistBots: [sampleBot()],
    });
    assert.equal(afterArchive.gridNotes.some((n) => n.id === 'cloud:sig-1'), false);
  });

  it('cleans title markup before shortening and retains Markdown whitespace and links across reload', async () => {
    const port = new NotesMemoryPersistence();
    const store = new AgentNotesStore({ persistence: port });
    const longUrl = `https://example.com/${'report/'.repeat(20)}`;
    const link = `[本周报告](${longUrl})`;
    const body = `    const offset =  1;\n\n${link}  \n下一行`;
    assert.equal(deriveNoteTitleFromBody(`### **${link}**`), '本周报告');
    await store.add({ title: `### **${link}**`, body, authorName: 'Amber', isMainPersona: true });
    const reloaded = new AgentNotesStore({ persistence: port });
    await reloaded.ensureLoaded();

    const wall = buildNotesWallProjection({ notesState: reloaded.snapshot(), cloudCards: [] });
    assert.equal(wall.focusNote?.title, '本周报告');
    assert.equal(wall.focusNote?.body, body);
  });

  it('enforces 72h dedupKey & similar-title guardrails, daily auto-note quota, and archived ID tombstones', async () => {
    const port = new NotesMemoryPersistence();
    let now = Date.parse('2026-12-14T10:00:00+08:00');
    const store = new AgentNotesStore({ persistence: port, clock: () => now });
    const tool = createLeaveNoteTool({ notesStore: store, conversationId: 'conv-main' });

    // 1. Explicit dedup_key blocks duplicates within 72h (even if archived)
    const r1 = JSON.parse(((await tool.execute({
      title: '明晚体检前需禁食',
      body: '明天上午体检，今晚十点以后不要吃东西。',
      dedup_key: 'event:physical-exam-1215',
      category: 'reminder',
    }))[0] as { text: string }).text);
    assert.equal(r1.ok, true);
    assert.equal(r1.note.category, 'reminder');
    assert.equal(r1.note.dedup_key, 'event:physical-exam-1215');

    await store.archive(r1.note.id);
    now += 3_600_000;
    const rDupKey = JSON.parse(((await tool.execute({
      title: '体检空腹别忘啦',
      body: '记得空腹',
      dedup_key: 'event:physical-exam-1215',
    }))[0] as { text: string }).text);
    assert.equal(rDupKey.ok, false);
    assert.equal(rDupKey.status, 'skipped_duplicate');
    assert.equal(rDupKey.reason, 'dedup_key');

    // 2. Similar title within 72h blocked for automated leave_note, allowed if user_requested=true
    const r2 = JSON.parse(((await tool.execute({
      title: '提醒：Q4 预算核对清单',
      body: '差旅费超预算 12%',
      category: 'insight',
    }))[0] as { text: string }).text);
    assert.equal(r2.ok, true);

    const rSim = JSON.parse(((await tool.execute({
      title: 'Q4 预算核对清单整理',
      body: '又核了一遍差旅费',
      category: 'insight',
    }))[0] as { text: string }).text);
    assert.equal(rSim.ok, false);
    assert.equal(rSim.status, 'skipped_duplicate');

    // 3. Daily auto-note quota caps at 3/day; 4th auto note rejected while user_requested=true succeeds
    const r3 = JSON.parse(((await tool.execute({
      title: '东京返程航班降价',
      body: '直飞降了 420 元',
      category: 'discovery',
    }))[0] as { text: string }).text);
    assert.equal(r3.ok, true);
    assert.equal(NOTE_MAX_AUTO_NOTES_PER_DAY, 3);

    const r4Quota = JSON.parse(((await tool.execute({
      title: '周末天气转晴适合露营',
      body: '周六最高 22 度',
    }))[0] as { text: string }).text);
    assert.equal(r4Quota.ok, false);
    assert.equal(r4Quota.status, 'quota_exceeded');

    const rUserReq = JSON.parse(((await tool.execute({
      title: '周末天气转晴适合露营',
      body: '用户主动要求记一下',
      user_requested: true,
    }))[0] as { text: string }).text);
    assert.equal(rUserReq.ok, true);

    // Invalid category rejected cleanly
    const rBadCat = JSON.parse(((await tool.execute({
      title: '测试分类',
      body: '内容',
      category: 'unknown_cat',
    }))[0] as { text: string }).text);
    assert.equal(rBadCat.ok, false);
    assert.equal(rBadCat.error, 'invalid_category');

    // Archived explicit-ID note cannot be resurrected by a retry
    await store.add({ id: 'cron:morning:1', title: '晨报', body: '今日要闻', authorName: 'Amber', sourceKind: 'cron' });
    await store.deleteNote('cron:morning:1');
    const resurrected = await store.add({ id: 'cron:morning:1', title: '晨报', body: '重试写入', authorName: 'Amber', sourceKind: 'cron' });
    assert.equal(resurrected.archived, true);
    assert.equal(store.findById('cron:morning:1'), null);

    // After 72h, the same dedup_key is allowed again
    now += NOTES_WALL_INSIGHT_RETENTION_MS + 60_000;
    const afterWindow = await store.add({
      title: '新一轮体检复查提醒',
      body: '记得带上次报告',
      authorName: 'Amber',
      dedupKey: 'event:physical-exam-1215',
    });
    assert.equal(afterWindow.dedupKey, 'event:physical-exam-1215');
    assert.throws(() => {
      throw new AgentNotesStoreError('empty_content', 'empty');
    }, AgentNotesStoreError);
  });

  it('deduplicates cloud ProactiveCards, local leave_note & schedule reminders, expires stale cards, and caps grid at 12', async () => {
    const baseNow = Date.parse('2026-12-15T09:00:00+08:00');
    let clock = baseNow - 3_600_000;
    const store = new AgentNotesStore({ clock: () => (clock += 1000) });

    // Local leave_note covering the same 13号体检 event as a Cloud ProactiveCard
    await store.add({
      title: '13号体检前别忘空腹',
      body: '周日早上体检抽血，头天晚上十点后禁食禁水。',
      authorName: '赵匡胤',
      isMainPersona: true,
      sourceKind: 'bot_note',
      category: 'insight',
      isUserRequested: true,
    });

    const cloudCards: CloudProactiveCardItem[] = [
      // Duplicate signalId: newer seq/receivedAtMs wins
      {
        signalId: 'sig-exam-1',
        eventId: 'ev-1',
        title: '旧版体检提醒',
        text: '13号体检记得空腹抽血',
        receivedAtMs: baseNow - 7_200_000,
        conversationId: 'conv-main',
        feedbackState: null,
        sourceLabel: '洞察留言',
        category: 'PROACTIVE_INSIGHT',
        topicKey: 'insight:exam-13',
        seq: 10,
      },
      {
        signalId: 'sig-exam-1',
        eventId: 'ev-2',
        title: '宝宝，13号体检记得提前空腹',
        text: '周日早上的体检需要空腹抽血，头天晚上十点后别吃东西咧。',
        receivedAtMs: baseNow - 1_800_000,
        conversationId: 'conv-main',
        feedbackState: null,
        sourceLabel: '洞察留言',
        category: 'PROACTIVE_INSIGHT',
        topicKey: 'insight:exam-13',
        seq: 12,
      },
      // Schedule / countdown near-duplicate pair
      {
        signalId: 'sig-meet-1',
        eventId: 'ev-m1',
        title: 'VENICE项目口碑运营会 15分钟后开始',
        text: '会议将在 09:15 开始，请提前打开评审文档。',
        receivedAtMs: baseNow - 600_000,
        conversationId: 'conv-main',
        feedbackState: null,
        sourceLabel: '日程提醒',
        category: 'CALENDAR',
        topicKey: 'prep:event:venice-1',
        seq: 20,
      },
      {
        signalId: 'sig-meet-2',
        eventId: 'ev-m2',
        title: 'VENICE项目口碑运营会KO',
        text: 'VENICE项目口碑运营会即将开始',
        receivedAtMs: baseNow - 900_000,
        conversationId: 'conv-main',
        feedbackState: null,
        sourceLabel: '日程提醒',
        category: 'CALENDAR',
        topicKey: 'prep:event:venice-2',
        seq: 19,
      },
      // Expired countdown prep card (created 3h ago > 2h TTL)
      {
        signalId: 'sig-expired-prep',
        eventId: 'ev-exp',
        title: '早会 10分钟后开始',
        text: '已经过时的倒计时准备卡',
        receivedAtMs: baseNow - 3 * 3_600_000,
        conversationId: 'conv-main',
        feedbackState: null,
        sourceLabel: '会前准备',
        topicKey: 'prep:event:morning',
        seq: 5,
      },
      // Expired regular cloud card (> 7 days)
      {
        signalId: 'sig-old-cloud',
        eventId: 'ev-old',
        title: '十天前的行业周报',
        text: '超过 7 天应自动清理',
        receivedAtMs: baseNow - 10 * 86_400_000,
        conversationId: 'conv-main',
        feedbackState: null,
        seq: 1,
      },
    ];

    assert.equal(isProactiveCardExpired(
      { sourceLabel: '会前准备', topicKey: 'prep:event:morning' },
      '早会 10分钟后开始',
      '已经过时的倒计时准备卡',
      baseNow - 3 * 3_600_000,
      baseNow,
    ), true);

    const wall = buildNotesWallProjection({
      notesState: store.snapshot(),
      cloudCards,
      mainConversationId: 'conv-main',
      mainPersonaName: '赵匡胤',
      nowMs: baseNow,
    });

    const allIds = [wall.focusNote?.id, ...wall.gridNotes.map((n) => n.id)].filter(Boolean);
    // Expired cards excluded
    assert.equal(allIds.includes('cloud:sig-expired-prep'), false);
    assert.equal(allIds.includes('cloud:sig-old-cloud'), false);
    // Cross-source 13号体检 deduped to 1 entry (newest cloud card wins over older local note)
    const examEntries = [wall.focusNote, ...wall.gridNotes].filter((e) => e && e.title.includes('体检'));
    assert.equal(examEntries.length, 1);
    assert.equal(examEntries[0]?.id, 'cloud:sig-exam-1');
    assert.equal(examEntries[0]?.sourceBadgeLabel, '洞察留言');
    // Schedule countdown pair collapsed to 1 entry (newest wins)
    const veniceEntries = [wall.focusNote, ...wall.gridNotes].filter((e) => e && e.title.includes('VENICE'));
    assert.equal(veniceEntries.length, 1);
    assert.equal(veniceEntries[0]?.id, 'cloud:sig-meet-1');
    assert.equal(isNearDuplicateNotesWallEntry(examEntries[0]!, veniceEntries[0]!), false);
    assert.ok(buildContinueNotePrompt(examEntries[0]!).includes('关于「'));

    // Grid cap at NOTES_WALL_MAX_GRID_NOTES (12) and unreadCount synced with displayed notes
    const distinctTopics: Array<[string, string]> = [
      ['咖啡机除垢保养', '意式浓缩机出水变慢需要柠檬酸清洗'],
      ['滑雪护具采购', '单板护腕和雪镜防雾涂层对比'],
      ['摄影定焦镜头', '35mm大光圈夜景虚化实拍测评'],
      ['吉他换弦调音', '民谣磷铜弦手感顺滑音色温暖'],
      ['京都赏枫路线', '清水寺清晨人少适合散步拍照'],
      ['机械键盘轴体', '静音红轴触发轻柔适合办公打字'],
      ['家庭路由器升级', '客厅书房双频漫游无缝切换测试'],
      ['健身蛋白粉挑选', '乳清分离配方溶解快不结块'],
      ['多肉植物度夏', '通风控水遮阳网防黑腐要点'],
      ['书房护眼台灯', '全光谱显色指数九十八无频闪'],
      ['自制酸奶发酵', '恒温四十二度八小时口感浓稠'],
      ['电动车胎压检测', '冬季降温前轮补气至二点五巴'],
      ['蓝牙降噪耳机', '通勤地铁低频隔音续航三十小时'],
      ['手工皮革卡包', '植鞣牛皮双针马鞍缝线教程'],
      ['阳台番茄种植', '授粉修剪侧枝促进果实膨大'],
      ['古典黑胶唱片', '贝多芬交响曲德版首压收藏价'],
    ];
    const manyCards: CloudProactiveCardItem[] = distinctTopics.map(([title, text], i) => ({
      signalId: `sig-unique-${i}`,
      eventId: `ev-u-${i}`,
      title,
      text,
      receivedAtMs: baseNow - i * 60_000,
      conversationId: 'conv-main',
      feedbackState: null,
      seq: 100 - i,
    }));
    const capped = buildNotesWallProjection({
      notesState: { notes: [], pinnedCloudSignalIds: [], readCloudSignalIds: [], archivedCloudSignalIds: [] },
      cloudCards: manyCards,
      nowMs: baseNow,
    });
    assert.ok(capped.focusNote !== null);
    assert.equal(capped.gridNotes.length, NOTES_WALL_MAX_GRID_NOTES);
    assert.equal(capped.unreadCount, 1 + NOTES_WALL_MAX_GRID_NOTES);
  });
});
