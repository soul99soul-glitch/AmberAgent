import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  AgentNotesStore,
  createLeaveNoteTool,
  parseNotePreviewMarkdown,
  flattenNotePreviewSpans,
  stripNoteMarkdownSyntax,
  sanitizeNoteBody,
  deriveNoteTitleFromBody,
  buildNotesWallProjection,
  isResidentTool,
  scopedSubAgentTools,
  filterToolProfile,
  toolInvocationPolicy,
  LEAVE_NOTE_TOOL_NAME,
  type AgentNotesPersistencePort,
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
});
