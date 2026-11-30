import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  PersonalTodoStore,
  createPersonalTodoTools,
  buildTaskInboxProjection,
  computeTaskInboxBadgeCount,
  cloudTodoExternalId,
  localTodoExternalId,
  subAgentTodoExternalId,
  isPlaceholderTaskTitle,
  sanitizeExternalTaskDisplayText,
  parsePersonalTodoEnvelope,
  serializePersonalTodoEnvelope,
  isResidentTool,
  scopedSubAgentTools,
  filterToolProfile,
  toolInvocationPolicy,
  TODO_ADD_TOOL_NAME,
  TODO_COMPLETE_TOOL_NAME,
  TODO_LIST_TOOL_NAME,
  type PersonalTodoPersistencePort,
  type SpecialistBot,
} from '../main/ets/index.ts';

class MemoryPersistence implements PersonalTodoPersistencePort {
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
  id: 'bot-finance',
  name: '管钱助手',
  avatarEmoji: '💰',
  tagline: '预算与账单',
  instructions: '帮你盯住每月支出',
  conversationId: 'conv-bot-finance',
  createdAtMs: 1000,
  updatedAtMs: 1000,
  unreadCount: 0,
  lastMessagePreview: '',
  lastMessageAtMs: 0,
});

describe('PersonalTodoStore & persistence', () => {
  it('persists atomically across reloads and rejects corrupt JSON without overwriting', async () => {
    const port = new MemoryPersistence();
    let now = 10_000;
    const store = new PersonalTodoStore({ persistence: port, clock: () => now });

    const added = await store.add({
      title: '核对 GTA VI 发售日并整理历代发售表',
      note: '顺便对比历代首发平台',
      conversationId: 'conv-main',
      sourceLabel: '主对话',
    });
    assert.equal(port.writes, 1);
    assert.equal(added.kind, 'todo');
    assert.equal(added.completed, false);

    now += 1000;
    await store.togglePinned(added.id);
    await store.toggleExternalPinned(cloudTodoExternalId('work-1'));
    await store.dismissExternal(localTodoExternalId('local-stale'));

    // Reload into a fresh store instance
    const reloaded = new PersonalTodoStore({ persistence: port });
    await reloaded.ensureLoaded();
    assert.equal(reloaded.list().length, 1);
    assert.equal(reloaded.list()[0].pinned, true);
    assert.deepEqual(reloaded.snapshot().pinnedExternalIds, [cloudTodoExternalId('work-1')]);
    assert.deepEqual(reloaded.snapshot().dismissedExternalIds, [localTodoExternalId('local-stale')]);

    // Corrupt JSON must fail explicitly rather than silently resetting to empty
    const corruptPort = new MemoryPersistence('{not-valid-json');
    const corruptStore = new PersonalTodoStore({ persistence: corruptPort });
    await assert.rejects(() => corruptStore.ensureLoaded(), /无法读取待办数据/);
    assert.equal(corruptPort.writes, 0);
  });

  it('supports add, complete/reopen, adopt suggestion, delete and clearCompleted', async () => {
    let now = 50_000;
    const store = new PersonalTodoStore({ clock: () => ++now });
    const sug = await store.add({ title: '补发周报给项目组', kind: 'suggested', note: '周五下班前' });
    const done = await store.add({ title: '整理 Q3 预算表', kind: 'done', resultSummary: '已导出汇总表' });
    assert.equal(done.completed, true);
    assert.equal(done.completedAtMs, now);

    const adopted = await store.adoptAndAttachConversation(sug.id, 'conv-main', '主对话');
    assert.equal(adopted?.kind, 'todo');
    assert.equal(adopted?.conversationId, 'conv-main');

    const completed = await store.completeByQuery({ title: '周报', resultSummary: '已发送邮件' });
    assert.equal(completed?.completed, true);
    assert.equal(completed?.resultSummary, '已发送邮件');

    const cleared = await store.clearCompleted([cloudTodoExternalId('work-done')]);
    assert.equal(cleared, 3);
    assert.equal(store.list().length, 0);
    assert.ok(store.snapshot().dismissedExternalIds.includes(cloudTodoExternalId('work-done')));

    // Serialize/parse round-trip
    const encoded = serializePersonalTodoEnvelope(store.snapshot());
    const parsed = parsePersonalTodoEnvelope(encoded);
    assert.deepEqual(parsed.dismissedExternalIds, [cloudTodoExternalId('work-done')]);
  });
});

describe('todo_* resident tools & scoping', () => {
  it('executes todo_add, todo_list, todo_complete without approval and isolates subagents', async () => {
    const store = new PersonalTodoStore({ clock: () => 20_000 });
    const tools = createPersonalTodoTools({
      todoStore: store,
      conversationId: 'conv-bot-finance',
      sourceLabelProvider: () => '管钱助手',
    });
    assert.deepEqual(
      tools.map((t) => t.name),
      [TODO_ADD_TOOL_NAME, TODO_COMPLETE_TOOL_NAME, TODO_LIST_TOOL_NAME],
    );
    for (const tool of tools) {
      assert.equal(tool.needsApproval, false);
      assert.equal(tool.allowsAutoApproval, true);
      assert.equal(isResidentTool(tool.name, 'task'), true);
      const policy = toolInvocationPolicy(tool, {});
      assert.equal(policy.needsApproval, false);
    }

    // Minimal profile retains todo_* tools
    const minimal = filterToolProfile(tools, 'minimal');
    assert.equal(minimal.tools.length, 3);

    // Subagent scope excludes todo_* tools
    const subagentScoped = scopedSubAgentTools(tools);
    assert.equal(
      subagentScoped.some((t) => t.name.startsWith('todo_')),
      false,
    );

    const addTool = tools[0];
    const completeTool = tools[1];
    const listTool = tools[2];

    const addParts1 = await addTool.execute({
      title: '核对本月信用卡账单',
      note: '留意自动续费扣款',
      kind: 'todo',
    });
    const addRes1 = JSON.parse((addParts1[0] as { text: string }).text);
    assert.equal(addRes1.ok, true);
    assert.equal(addRes1.todo.source_label, '管钱助手');

    const addParts2 = await addTool.execute({
      title: '整理报销发票',
      kind: 'suggested',
    });
    const addRes2 = JSON.parse((addParts2[0] as { text: string }).text);
    assert.equal(addRes2.ok, true);

    const listRes = JSON.parse(((await listTool.execute({ include_completed: false }))[0] as { text: string }).text);
    assert.equal(listRes.ok, true);
    assert.equal(listRes.active_todo_count, 1);
    assert.equal(listRes.suggested_count, 1);

    const compRes = JSON.parse(((await completeTool.execute({
      title: '信用卡账单',
      result_summary: '已核对无异常扣款',
    }))[0] as { text: string }).text);
    assert.equal(compRes.ok, true);
    assert.equal(compRes.status, 'completed');
    assert.equal(compRes.todo.result_summary, '已核对无异常扣款');
  });
});

describe('Task Inbox projection, sanitization & real-time badge sync', () => {
  it('filters debug noise/UUIDs/placeholders and updates badgeCount immediately on complete or delete', async () => {
    const store = new PersonalTodoStore({ clock: () => 30_000 });
    const todo = await store.add({ title: '联系设计师确认图标方案', kind: 'todo' });
    await store.add({ title: '给旧笔记补充标签', kind: 'suggested', note: '本周有 3 篇未分类' });

    assert.equal(isPlaceholderTaskTitle('生成回复'), true);
    assert.equal(isPlaceholderTaskTitle('123e4567-e89b-12d3-a456-426614174000'), true);
    assert.equal(isPlaceholderTaskTitle('work:abc12345'), true);
    assert.equal(sanitizeExternalTaskDisplayText('Socket timeout has expired [url=https://api.x.com]'), null);
    assert.equal(sanitizeExternalTaskDisplayText('generation · 24 · terminal · cleanup'), null);
    assert.equal(sanitizeExternalTaskDisplayText('正在整理搜索结果'), '正在整理搜索结果');

    const extTasks = [
      {
        externalId: cloudTodoExternalId('work-fail-1'),
        kind: 'cloud_task' as const,
        title: '抓取本周行业周报',
        endpointLabel: '云端',
        conversationId: 'conv-main',
        status: 'failed' as const,
        progressText: 'java.net.SocketTimeoutException: timeout has expired',
        updatedAtMs: 31_000,
      },
      {
        externalId: localTodoExternalId('local-placeholder'),
        kind: 'local_task' as const,
        title: '生成回复',
        endpointLabel: '本机',
        conversationId: 'conv-main',
        status: 'running' as const,
        updatedAtMs: 32_000,
      },
      {
        externalId: subAgentTodoExternalId('run-1', 29_000),
        kind: 'sub_agent_task' as const,
        title: '对比三款云存储价格',
        endpointLabel: '子代理',
        conversationId: 'conv-bot-finance',
        status: 'completed' as const,
        updatedAtMs: 33_000,
      },
    ];

    const initial = buildTaskInboxProjection({
      todoState: store.snapshot(),
      externalTasks: extTasks,
      mainConversationId: 'conv-main',
      specialistBots: [sampleBot()],
    });
    // Placeholder task excluded; active has 1 personal todo + 1 failed cloud task
    assert.equal(initial.activeItems.length, 2);
    assert.equal(initial.suggestedItems.length, 1);
    assert.equal(initial.recentDoneItems.length, 1);
    assert.equal(initial.recentDoneItems[0].sourceLabel, '管钱助手 · 子代理');
    assert.equal(initial.badgeCount, 2);
    assert.equal(initial.attentionCount, 1);
    // Failed task subtitle never leaks Java exception
    const failedEntry = initial.activeItems.find((e) => e.id === cloudTodoExternalId('work-fail-1'));
    assert.ok(failedEntry !== undefined);
    assert.equal(failedEntry.subtitle?.includes('Exception'), false);

    // Completing personal todo immediately decrements badgeCount
    await store.toggleCompleted(todo.id);
    assert.equal(
      computeTaskInboxBadgeCount({
        todoState: store.snapshot(),
        externalTasks: extTasks,
        mainConversationId: 'conv-main',
      }),
      1,
    );

    // Swiping left to dismiss failed cloud task immediately decrements badgeCount to 0
    await store.dismissExternal(cloudTodoExternalId('work-fail-1'));
    assert.equal(
      computeTaskInboxBadgeCount({
        todoState: store.snapshot(),
        externalTasks: extTasks,
        mainConversationId: 'conv-main',
      }),
      0,
    );
  });
});
