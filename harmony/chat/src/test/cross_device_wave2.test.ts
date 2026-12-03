import test from 'node:test';
import assert from 'node:assert/strict';
import {
  normalizePendingApprovalItem,
  normalizePendingApprovalsResponse,
  normalizeApprovalResolveResponse,
  canApprovePendingRemotely,
  canApprovePendingByVoice,
  buildApprovalResolveRequest,
  validateApprovalResolveAction,
  mergeDualSlotPendingApprovals,
  pendingApprovalToVoiceInteraction,
  resolveSpokenInteractionDecision,
  DEVICE_CONTEXT_MIN_INTERVAL_MS,
  DEVICE_CONTEXT_MAX_SUMMARY_CHARS,
  sanitizeDeviceActiveSummary,
  buildHarmonyDeviceContextPayload,
  normalizeDeviceContextStatusResponse,
  DeviceContextThrottleGate,
  PersonalTodoStore,
  mergePersonalTodosLww,
  normalizeProceduralRuleListResponse,
  formatUnifiedSyncHumanSummary,
  buildHandoffCreateRequestFromMessages,
  normalizeConversationHandoffListResponse,
  pickLatestIncomingHandoff,
  buildHandoffContinuationDraft,
  makeUserMessage,
  makeAssistantMessage,
} from '../main/ets/index.ts';
import type {
  PendingApprovalItem,
  PersonalTodoItem,
  SyncTodoItem,
  ConversationHandoffItem,
} from '../main/ets/index.ts';

test('#3 Approve Anywhere: normalization, dual-slot merge, L3/highRisk safety & voice decision', () => {
  const cloudResp = normalizePendingApprovalsResponse({
    serverTimeMs: 5000,
    items: [
      {
        id: 'apr-1',
        kind: 'tool_approval',
        toolCallId: 'tc-1',
        toolName: 'calendar_create',
        detail: '创建周会日程',
        highRisk: false,
        riskLevel: 'L1',
        requiresLocalApproval: false,
        sourcePlatform: 'macos',
        createdAtMs: 4000,
        expiresAtMs: 9000,
      },
      {
        id: 'apr-expired',
        kind: 'tool_approval',
        toolCallId: 'tc-exp',
        toolName: 'note_add',
        detail: 'expired',
        highRisk: false,
        riskLevel: 'L1',
        requiresLocalApproval: false,
        createdAtMs: 1000,
        expiresAtMs: 4500,
      },
    ],
  }, 'cloud');

  const macResp = normalizePendingApprovalsResponse({
    serverTimeMs: 5000,
    items: [
      {
        id: 'apr-1',
        kind: 'tool_approval',
        toolCallId: 'tc-1',
        toolName: 'calendar_create',
        detail: 'duplicate from mac',
        highRisk: false,
        riskLevel: 'L1',
        requiresLocalApproval: false,
        createdAtMs: 4000,
      },
      {
        id: 'apr-l3',
        kind: 'tool_approval',
        toolCallId: 'tc-l3',
        toolName: 'shell_exec',
        detail: 'rm -rf build',
        highRisk: true,
        riskLevel: 'L3',
        requiresLocalApproval: true,
        sourcePlatform: 'macos',
        createdAtMs: 4800,
      },
      {
        id: 'apr-ask',
        kind: 'ask_user',
        toolCallId: 'tc-ask',
        toolName: 'ask_user',
        detail: '选择部署环境',
        question: '要发到哪个环境？',
        options: ['测试环境', '生产环境'],
        highRisk: false,
        riskLevel: 'L1',
        requiresLocalApproval: false,
        sourcePlatform: 'ios',
        createdAtMs: 4900,
      },
    ],
  }, 'mac');

  const merged: PendingApprovalItem[] = mergeDualSlotPendingApprovals(cloudResp.items, macResp.items, 5000);
  assert.equal(merged.length, 3);
  assert.equal(merged[0].id, 'apr-ask');
  assert.equal(merged[1].id, 'apr-l3');
  assert.equal(merged[2].id, 'apr-1');
  assert.equal(merged[2].slot, 'cloud');

  // L3 / requiresLocalApproval blocks remote & voice approval, but allows deny
  const l3Item: PendingApprovalItem = merged[1];
  assert.equal(canApprovePendingRemotely(l3Item), false);
  assert.equal(canApprovePendingByVoice(l3Item), false);
  assert.ok(validateApprovalResolveAction(l3Item, 'approve') !== null);
  assert.equal(validateApprovalResolveAction(l3Item, 'deny'), null);

  const l3Voice = pendingApprovalToVoiceInteraction(l3Item);
  assert.equal(l3Voice.highRiskBlocked, true);
  assert.equal(resolveSpokenInteractionDecision('同意', l3Voice).kind, 'needs_screen_confirmation');
  assert.equal(resolveSpokenInteractionDecision('拒绝', l3Voice).kind, 'deny');

  // L1 allows remote & voice approval
  const l1Item: PendingApprovalItem = merged[2];
  assert.equal(canApprovePendingRemotely(l1Item), true);
  assert.equal(canApprovePendingByVoice(l1Item), true);
  const l1Voice = pendingApprovalToVoiceInteraction(l1Item);
  assert.equal(resolveSpokenInteractionDecision('同意', l1Voice).kind, 'approve');
  const stricter = normalizePendingApprovalItem({
    id: l1Item.id, kind: 'tool_approval', highRisk: true, riskLevel: 'L1', requiresLocalApproval: false,
  }, 'mac')!;
  const mergedRisk = mergeDualSlotPendingApprovals([l1Item], [stricter], 5000)[0];
  assert.equal(mergedRisk.slot, 'mac');
  assert.equal(canApprovePendingRemotely(mergedRisk), false);
  assert.equal(canApprovePendingByVoice(mergedRisk), false);

  // ask_user allows voice ordinal choice & validates answer payload
  const askItem: PendingApprovalItem = merged[0];
  assert.ok(validateApprovalResolveAction(askItem, 'answer', '') !== null);
  assert.equal(validateApprovalResolveAction(askItem, 'answer', '测试环境'), null);
  const askVoice = pendingApprovalToVoiceInteraction(askItem);
  const voiceChoice = resolveSpokenInteractionDecision('选第一个', askVoice);
  assert.equal(voiceChoice.kind, 'answer');
  assert.ok(voiceChoice.answerPayload.includes('测试环境'));

  // Resolve request & response wire alignment
  const req = buildApprovalResolveRequest('approve', 'dev-hm-1', undefined, 'ok');
  assert.equal(req.decision, 'approve');
  assert.equal(req.actorDeviceId, 'dev-hm-1');
  assert.equal(req.actorPlatform, 'harmony');
  const parsedResp = normalizeApprovalResolveResponse({ resolved: true, id: 'apr-1', status: 'approved' }, 'apr-1');
  assert.equal(parsedResp?.status, 'approved');
  assert.equal(normalizeApprovalResolveResponse({ resolved: false, id: 'apr-1', status: 'approved' }, 'apr-1'), null);
  assert.equal(normalizePendingApprovalItem({ id: '' }), null);
});

test('#4 DeviceContextSnapshot: payload format, privacy redaction & >=60s throttle gate', () => {
  const dirtySummary = '正在看 Bearer secret_token_12345 和 sk-abcdef12345678 以及 test@example.com 13812345678\n'
    + 'a'.repeat(260);
  const clean = sanitizeDeviceActiveSummary(dirtySummary);
  assert.ok(clean !== undefined);
  assert.ok(clean.length <= DEVICE_CONTEXT_MAX_SUMMARY_CHARS);
  assert.equal(clean.includes('secret_token_12345'), false);
  assert.equal(clean.includes('sk-abcdef12345678'), false);
  assert.equal(clean.includes('test@example.com'), false);
  assert.equal(clean.includes('13812345678'), false);

  const payload = buildHarmonyDeviceContextPayload({
    foregroundState: 'active',
    batteryPercent: 84,
    charging: true,
    networkType: 'wifi',
    lastActiveAtMs: 1_700_000_000_000,
    activeSummary: '鸿蒙端对话中',
  }, 1_700_000_000_100);
  assert.equal(payload.platform, 'harmony');
  assert.equal(payload.foregroundState, 'active');
  assert.equal(payload.batteryPercent, 84);
  assert.equal(payload.charging, true);
  assert.equal(payload.networkType, 'wifi');
  assert.equal(payload.capturedAtEpochMs, 1_700_000_000_100);
  assert.deepEqual(payload.domains, {});

  const status = normalizeDeviceContextStatusResponse({
    status: 'active',
    deviceId: 'dev-hm-1',
    platform: 'harmony',
    foregroundState: 'background',
    batteryPercent: 80,
    domains: [],
  });
  assert.equal(status.status, 'active');
  assert.equal(status.platform, 'harmony');
  assert.equal(status.foregroundState, 'background');

  // Throttle gate: immediate on state change, >= 60s within same state
  const gate = new DeviceContextThrottleGate(DEVICE_CONTEXT_MIN_INTERVAL_MS);
  assert.equal(gate.shouldReport('active', 1000), true);
  gate.markReported('active', 1000);
  assert.equal(gate.shouldReport('active', 30_000), false);
  assert.equal(gate.shouldReport('active', 60_999), false);
  assert.equal(gate.shouldReport('active', 61_000), true);
  // State transition bypasses interval throttle
  assert.equal(gate.shouldReport('background', 10_000), true);
  gate.markReported('background', 10_000);
  assert.equal(gate.shouldReport('background', 20_000), false);
  assert.equal(gate.shouldReport('active', 21_000), true);
});

test('#5 PersonalTodo LWW merge + tombstones + /v2/rules normalization', async () => {
  const localItems: PersonalTodoItem[] = [
    {
      id: 't-local-newer',
      title: '本地更新版',
      note: '本地备注',
      kind: 'todo',
      completed: false,
      pinned: true,
      resultSummary: '',
      createdAtMs: 1000,
      updatedAtMs: 3000,
      completedAtMs: null,
      conversationId: 'c-1',
      sourceLabel: '主对话',
    },
    {
      id: 't-remote-newer',
      title: '旧标题',
      note: '',
      kind: 'todo',
      completed: false,
      pinned: false,
      resultSummary: '',
      createdAtMs: 1000,
      updatedAtMs: 1500,
      completedAtMs: null,
      conversationId: null,
      sourceLabel: null,
    },
    {
      id: 't-remote-deleted',
      title: '即将被远端删除',
      note: '',
      kind: 'todo',
      completed: false,
      pinned: false,
      resultSummary: '',
      createdAtMs: 1000,
      updatedAtMs: 1200,
      completedAtMs: null,
      conversationId: null,
      sourceLabel: null,
    },
  ];
  const localTombstones: Record<string, number> = {
    't-local-deleted': 4000,
  };
  const remoteItems: SyncTodoItem[] = [
    { id: 't-local-newer', title: '远端旧版', status: 'open', updatedAtMs: 2000 },
    { id: 't-remote-newer', title: '远端新版', notes: '来自 Mac', status: 'done', updatedAtMs: 3500 },
    { id: 't-remote-deleted', title: '即将被远端删除', status: 'archived', updatedAtMs: 2500, deletedAtMs: 2500 },
    { id: 't-local-deleted', title: '远端旧条目', status: 'open', updatedAtMs: 2000 },
    { id: 't-remote-new', title: 'iOS 新增待办', status: 'open', priority: 1, updatedAtMs: 3800 },
  ];

  const merged = mergePersonalTodosLww(localItems, localTombstones, remoteItems, 'dev-hm-1');
  assert.equal(merged.localChanged, true);
  assert.equal(merged.mergedItems.length, 3);
  assert.equal(merged.mergedItems.some((x: PersonalTodoItem): boolean => x.id === 't-remote-deleted'), false);
  assert.equal(merged.mergedItems.some((x: PersonalTodoItem): boolean => x.id === 't-local-deleted'), false);
  const updatedFromRemote = merged.mergedItems.find((x: PersonalTodoItem): boolean => x.id === 't-remote-newer');
  assert.equal(updatedFromRemote?.title, '远端新版');
  assert.equal(updatedFromRemote?.completed, true);
  const newFromRemote = merged.mergedItems.find((x: PersonalTodoItem): boolean => x.id === 't-remote-new');
  assert.equal(newFromRemote?.pinned, true);
  // toPush contains local newer + local deletion tombstone
  assert.equal(merged.toPush.some((x: SyncTodoItem): boolean => x.id === 't-local-newer' && x.title === '本地更新版'), true);
  assert.equal(merged.toPush.some((x: SyncTodoItem): boolean => x.id === 't-local-deleted' && x.deletedAtMs === 4000), true);

  // PersonalTodoStore persists tombstones on delete() and applies synced merge cleanly
  let storedRaw: string | null = null;
  let now = 5000;
  const todoStore = new PersonalTodoStore({
    clock: (): number => now,
    persistence: {
      read: async (): Promise<string | null> => storedRaw,
      writeAtomic: async (raw: string): Promise<void> => { storedRaw = raw; },
    },
  });
  const added = await todoStore.add({ title: '买咖啡' });
  now = 6000;
  await todoStore.delete(added.id);
  const afterDel = todoStore.snapshot();
  assert.equal(afterDel.items.length, 0);
  assert.equal(afterDel.deletedItemTimestamps?.[added.id], 6000);

  await todoStore.applySyncedTodos(() => merged);
  assert.equal(todoStore.list().length, 3);

  now = 2000; // Local clock is behind the last remote update.
  await todoStore.delete('t-remote-newer');
  const latest = todoStore.snapshot();
  const concurrent = mergePersonalTodosLww(latest.items, latest.deletedItemTimestamps ?? {}, [
    { id: 't-remote-newer', title: '远端旧墓碑', status: 'archived', updatedAtMs: 3500, deletedAtMs: 3500 },
  ]);
  assert.equal(concurrent.toPush.find(item => item.id === 't-remote-newer')?.deletedAtMs, 3501);

  // /v2/rules & human sync summary
  const rulesResp = normalizeProceduralRuleListResponse({
    rules: [
      { id: 'r1', title: '精简回复', instruction: '回复不超过三行', status: 'active', hitCount: 2, createdAt: 1, updatedAt: 2 },
      { id: 'r2', title: '待确认', instruction: '默认中文', status: 'proposed', createdAt: 1, updatedAt: 2 },
    ],
    activeCount: 1,
    proposedCount: 1,
  });
  assert.equal(rulesResp.rules.length, 2);
  assert.equal(rulesResp.activeCount, 1);
  const summary = formatUnifiedSyncHumanSummary({
    todosOk: true,
    todoCount: 3,
    memoryOk: true,
    rulesOk: true,
    activeRulesCount: 1,
    soulOk: true,
    soulDisplayName: 'Amber',
  });
  assert.ok(summary.includes('待办 3 项'));
  assert.ok(summary.includes('规则 1 条生效'));
});

test('#7 Conversation Handoff wire normalization and targeting', () => {
  const req = buildHandoffCreateRequestFromMessages(
    'conv-1',
    '周五晚饭计划',
    'cloud',
    [
      makeUserMessage('帮我找一家安静的日料'),
      makeAssistantMessage('好的，附近有三家评分不错。'),
    ],
    'wi-123',
    'ios',
  );
  assert.equal(req.host, 'cloud');
  assert.equal(req.conversationId, 'conv-1');
  assert.equal(req.workItemId, 'wi-123');
  assert.equal(req.targetPlatform, 'ios');
  assert.equal(req.recentMessages?.length, 2);

  const list = normalizeConversationHandoffListResponse({
    serverTimeMs: 10_000,
    items: [
      {
        id: 'ho-self',
        host: 'cloud',
        summary: 'own',
        sourceDeviceId: 'dev-hm-1',
        sourceDeviceName: 'Pura X',
        sourcePlatform: 'harmony',
        createdAtMs: 9500,
        expiresAtMs: 20_000,
      },
      {
        id: 'ho-other-plat',
        host: 'mac',
        summary: 'for ios only',
        sourceDeviceId: 'dev-mac-1',
        sourceDeviceName: 'iMac',
        sourcePlatform: 'macos',
        targetPlatform: 'ios',
        createdAtMs: 9800,
        expiresAtMs: 20_000,
      },
      {
        id: 'ho-valid',
        host: 'cloud',
        title: '周报整理',
        summary: '已经列好三条进展',
        recentMessages: [{ role: 'assistant', text: '需要我补上指标吗？' }],
        sourceDeviceId: 'dev-ios-1',
        sourceDeviceName: 'iPhone 18 Pro',
        sourcePlatform: 'ios',
        createdAtMs: 9200,
        expiresAtMs: 20_000,
      },
    ],
  }, 'cloud');

  const picked: ConversationHandoffItem | null = pickLatestIncomingHandoff(
    list.items,
    ['dev-hm-1'],
    10_000,
    new Set<string>(),
  );
  assert.equal(picked?.id, 'ho-valid');
  const draft = buildHandoffContinuationDraft(picked!);
  assert.ok(draft.includes('继续来自 iPhone 18 Pro'));
  assert.ok(draft.includes('周报整理'));
  assert.ok(draft.includes('需要我补上指标吗'));

  // Dismissed handoff is skipped
  assert.equal(
    pickLatestIncomingHandoff(list.items, ['dev-hm-1'], 10_000, new Set<string>(['ho-valid'])),
    null,
  );

  assert.equal(pickLatestIncomingHandoff(list.items, ['dev-hm-1'], 20_000, new Set<string>()), null);
  assert.equal(pickLatestIncomingHandoff(
    [{ ...picked!, targetDeviceId: 'other-slot', pairedDeviceId: 'dev-hm-1' }],
    ['dev-hm-1', 'other-slot'], 10_000, new Set<string>(),
  ), null);
});
