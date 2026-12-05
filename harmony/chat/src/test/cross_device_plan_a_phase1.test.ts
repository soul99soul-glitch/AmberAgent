// cross_device_plan_a_phase1.test.ts — Plan A Phase 1 定向单测
// 覆盖：设备级实时事件协议、结构化 continuity 连续上下文包、被动会话快照 checkpoint、以及顶栏 40vp 7 态纯布尔优先级
import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  HANDOFF_CONTINUITY_MAX_ARTIFACTS,
  HANDOFF_CONTINUITY_MAX_MEMORIES,
  HANDOFF_CONTINUITY_MAX_OPEN_LOOPS,
  HANDOFF_CONTINUITY_MAX_TOOLS,
  HANDOFF_CONTINUITY_PROMPT_MAX_CHARS,
  HANDOFF_CONTINUITY_WHAT_MAX_CHARS,
  HANDOFF_WIRE_RECENT_MESSAGES_LIMIT,
  DEVICE_CHECKPOINT_FRESH_WINDOW_MS,
  DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES,
  makeUIMessage,
  makeUserMessage,
  makeAssistantMessage,
  buildHandoffContinuityPacket,
  buildHandoffCreateRequestFromMessages,
  formatCrossDeviceContinuityBlock,
  normalizeConversationHandoffItem,
  serializeHandoffWirePayload,
  normalizeDeviceEventsResponse,
  buildDeviceSessionCheckpointRequest,
  serializeDeviceSessionCheckpointRequest,
  normalizeDeviceCheckpointsResponse,
  pickLatestFreshCheckpoint,
  checkpointToConversationHandoffItem,
  resolveTopBarDynamicSlot,
} from '../main/ets/index.ts';
import type {
  UIMessage,
  UIMessagePart,
  TopBarDynamicSlotInput,
} from '../main/ets/index.ts';

test('Plan A §1: GET /v2/devices/self/events response normalizes all 6 event types and latestSeq', () => {
  const res = normalizeDeviceEventsResponse({
    events: [
      {
        seq: 40,
        type: 'handoff.created',
        sourceDeviceId: 'mac-1',
        sourceDeviceName: 'MacBook Pro',
        sourcePlatform: 'macOS',
        targetDeviceId: 'hm-1',
        entityId: 'ho-40',
        createdAtMs: 1796400000000,
        payload: { id: 'ho-40', summary: '继续修测试' },
      },
      {
        seq: 41,
        type: 'handoff.checkpoint',
        sourceDeviceId: 'ios-1',
        sourceDeviceName: 'iPhone 18 Pro',
        sourcePlatform: 'iOS',
        entityId: 'cp-ios-1',
        createdAtMs: 1796400005000,
        payload: { deviceId: 'ios-1', summary: '刚整理了周报' },
      },
      {
        seq: 42,
        type: 'proactive.whisper',
        sourceDeviceId: 'cloud-1',
        sourceDeviceName: 'Amber 云端',
        sourcePlatform: 'cloud',
        entityId: 'wh-42',
        createdAtMs: 1796400010000,
        payload: { title: '提醒', body: '航班值机已开放' },
      },
      // Invalid entry without seq/type should be dropped cleanly
      { type: '' },
    ],
    latestSeq: 42,
    serverTimeMs: 1796400012000,
  });

  assert.equal(res.events.length, 3);
  assert.equal(res.latestSeq, 42);
  assert.equal(res.serverTimeMs, 1796400012000);
  assert.equal(res.events[0].type, 'handoff.created');
  assert.equal(res.events[0].sourcePlatform, 'macos');
  assert.equal(res.events[1].type, 'handoff.checkpoint');
  assert.equal(res.events[2].type, 'proactive.whisper');
  assert.equal(res.events[2].entityId, 'wh-42');
});

test('Plan A §2: HandoffContinuityPacket enforces bounds, serializes cleanly, and formats <cross-device-continuity>', () => {
  const messages: UIMessage[] = [];
  for (let i: number = 0; i < 12; i++) {
    messages.push(makeUserMessage(`用户第 ${i + 1} 轮需求：处理跨端连续性`));
    const toolParts: UIMessagePart[] = [
      {
        type: 'tool',
        toolCallId: `tc-${i}`,
        toolName: `tool_${i}`,
        input: `{"idx":${i}}`,
        output: [{ type: 'text', text: `执行成功 #${i}`, metadata: null }],
        approvalState: { type: 'approved' },
        metadata: null,
      },
      {
        type: 'document',
        url: `file:///tmp/doc-${i}.md`,
        fileName: `doc-${i}.md`,
        mime: 'text/markdown',
        metadata: null,
      },
      { type: 'text', text: `助手第 ${i + 1} 轮回复：已完成步骤 ${i + 1}`, metadata: null },
    ];
    messages.push(makeUIMessage('assistant', toolParts));
  }

  const continuity = buildHandoffContinuityPacket(messages, {
    mode: 'explicit_handoff',
    topicTitle: '跨端连续性联调',
    pendingTask: '完成真机联调验收',
    workingMemories: ['m1', 'm2', 'm3', 'm4', 'm5', 'm6', 'm7', 'm8'],
    openLoops: ['l1', 'l2', 'l3', 'l4', 'l5', 'l6'],
    memoryRev: 18,
    soulRev: 7,
    activeTaskStatus: 'running',
    activeTaskLabel: '构建检查中',
    attachmentsByMessageId: {
      [messages[messages.length - 1].id]: [
        { relayId: 'rel-doc-11', mimeType: 'text/markdown', name: 'doc-11.md', partIndex: 1 },
      ],
    },
  });

  assert.equal(continuity.mode, 'explicit_handoff');
  assert.ok(continuity.whatJustHappened.length <= HANDOFF_CONTINUITY_WHAT_MAX_CHARS);
  assert.equal(continuity.toolSummaries.length, HANDOFF_CONTINUITY_MAX_TOOLS);
  assert.equal(continuity.toolSummaries[0].toolName, 'tool_6');
  assert.equal(continuity.artifactRefs.length, HANDOFF_CONTINUITY_MAX_ARTIFACTS);
  assert.equal(continuity.workingMemories.length, HANDOFF_CONTINUITY_MAX_MEMORIES);
  assert.equal(continuity.openLoops.length, HANDOFF_CONTINUITY_MAX_OPEN_LOOPS);
  assert.equal(continuity.openLoops[0], '完成真机联调验收');
  assert.equal(continuity.memoryRev, 18);
  assert.equal(continuity.soulRev, 7);
  assert.equal(continuity.activeTaskStatus, 'running');

  const req = buildHandoffCreateRequestFromMessages(
    'conv-harmony-1',
    '跨端连续性联调',
    'local',
    messages,
    undefined,
    undefined,
    'mac-1',
    { sourceDeviceName: 'Pura X Max', pendingTask: '完成真机联调验收', continuity },
  );
  assert.equal(req.recentMessages?.length, HANDOFF_WIRE_RECENT_MESSAGES_LIMIT);

  const wire = JSON.parse(serializeHandoffWirePayload(req, 'Pura X Max')) as Record<string, unknown>;
  assert.equal(wire['conversationId'], 'conv-harmony-1');
  assert.equal(wire['host'], 'local');
  assert.equal((wire['recentMessages'] as unknown[]).length, HANDOFF_WIRE_RECENT_MESSAGES_LIMIT);
  assert.ok(wire['continuity'] !== undefined);

  const roundTripped = normalizeConversationHandoffItem({
    id: 'ho-rt-1',
    host: 'cloud',
    title: '跨端连续性联调',
    summary: String(wire['summary']),
    recentMessages: wire['recentMessages'] as Array<{ role: string; text: string }>,
    continuity: wire['continuity'] as Record<string, unknown>,
    sourceDeviceId: 'hm-1',
    sourceDeviceName: 'Pura X Max',
    sourcePlatform: 'harmony',
    createdAtMs: 1796400000000,
    expiresAtMs: 1796400900000,
  }, 'cloud');
  assert.ok(roundTripped !== null);
  assert.equal(roundTripped.continuity?.memoryRev, 18);
  assert.deepEqual(roundTripped.continuity, continuity);
  assert.equal(roundTripped.continuity?.artifactRefs.at(-1)?.relayId, 'rel-doc-11');

  const block: string = formatCrossDeviceContinuityBlock(
    'MacBook Pro',
    roundTripped.continuity,
    roundTripped.summary,
    '完成真机联调验收',
  );
  assert.ok(block.startsWith('<cross-device-continuity>'));
  assert.ok(block.endsWith('</cross-device-continuity>'));
  assert.ok(block.length <= HANDOFF_CONTINUITY_PROMPT_MAX_CHARS);
  assert.ok(block.includes('来源设备：MacBook Pro'));
  assert.ok(block.includes('tool_11'));
});

test('Handoff serialization respects the gateway byte limit and preserves complete Unicode', () => {
  const messages: UIMessage[] = Array.from({ length: 30 }, (): UIMessage =>
    makeUserMessage(`${'字'.repeat(3998)}😀结束`));
  const req = buildHandoffCreateRequestFromMessages('conv-1', '长对话', 'local', messages);
  const body: string = serializeHandoffWirePayload(req, 'Harmony', 65536);
  const wire = JSON.parse(body);
  assert.ok(Buffer.byteLength(body, 'utf8') <= 65536);
  assert.ok(wire.messages.length > 0);
  assert.ok(wire.messages.every((message: { text: string }) => message.text.isWellFormed()));
});

test('Plan A §3: DeviceSessionCheckpoint caps recentMessages to 6, filters fresh <3min checkpoints, and converts to handoff', () => {
  const msgs: UIMessage[] = [];
  for (let i: number = 0; i < 8; i++) {
    msgs.push(i % 2 === 0 ? makeUserMessage(`问 ${i}`) : makeAssistantMessage(`答 ${i}`));
  }
  const req = buildDeviceSessionCheckpointRequest('conv-1', '架构讨论', msgs, {
    memoryRev: 9,
    soulRev: 3,
    workingMemories: ['偏好简洁代码'],
    openLoops: ['补完单元测试'],
  });
  assert.ok(req !== null);
  assert.equal(req.recentMessages.length, DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES);
  assert.equal(req.continuity?.mode, 'passive_checkpoint');

  const wire = JSON.parse(serializeDeviceSessionCheckpointRequest(req)) as Record<string, unknown>;
  assert.equal((wire['recentMessages'] as unknown[]).length, DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES);
  assert.ok(wire['continuity'] !== undefined);

  const now: number = 1796400300000;
  const list = normalizeDeviceCheckpointsResponse({
    serverTimeMs: now,
    checkpoints: [
      {
        deviceId: 'hm-self',
        deviceName: 'Pura X Max',
        platform: 'harmony',
        summary: '本机快照应被跳过',
        recentMessages: [{ role: 'user', text: 'self' }],
        updatedAtMs: now - 10000,
        expiresAtMs: now + 1800000,
      },
      {
        deviceId: 'ios-stale',
        deviceName: 'iPhone',
        platform: 'ios',
        summary: '4 分钟前的旧快照',
        recentMessages: [{ role: 'user', text: 'stale' }],
        updatedAtMs: now - DEVICE_CHECKPOINT_FRESH_WINDOW_MS - 60000,
        expiresAtMs: now + 1800000,
      },
      {
        deviceId: 'mac-fresh',
        deviceName: 'MacBook Pro',
        platform: 'macos',
        conversationId: 'conv-mac-9',
        title: 'API 设计评审',
        summary: '刚确认了事件通道协议',
        recentMessages: [{ role: 'user', text: '确认协议' }, { role: 'assistant', text: '已锁定' }],
        continuity: {
          mode: 'passive_checkpoint',
          topicTitle: 'API 设计评审',
          whatJustHappened: '锁定了 /v2/devices/self/events 协议',
          toolSummaries: [],
          artifactRefs: [],
          workingMemories: [],
          openLoops: ['同步鸿蒙端'],
          activeTaskStatus: 'running',
        },
        updatedAtMs: now - 45000,
        expiresAtMs: now + 1800000,
      },
    ],
  }, 'cloud');

  const picked = pickLatestFreshCheckpoint(list.checkpoints, ['hm-self'], now, new Set<string>());
  assert.ok(picked !== null);
  assert.equal(picked.deviceId, 'mac-fresh');
  assert.equal(picked.continuity?.activeTaskStatus, 'running');

  const asHandoff = checkpointToConversationHandoffItem(picked);
  assert.equal(asHandoff.sourceDeviceId, 'mac-fresh');
  assert.equal(asHandoff.sourceDeviceName, 'MacBook Pro');
  assert.equal(asHandoff.pendingTask, '同步鸿蒙端');

  // The sender/server clock can be ahead of the receiving phone.
  picked.updatedAtMs += 600000;
  picked.expiresAtMs += 600000;
  picked.localExpiresAtMs = now + 1800000;
  assert.equal(pickLatestFreshCheckpoint([picked], [], now + 140000, new Set<string>()), null);
});

test('Plan A §B: resolveTopBarDynamicSlot enforces 7-state pure boolean priority and zero-idle contract', () => {
  const base: TopBarDynamicSlotInput = {
    hasPendingApproval: false,
    hasDeviceControlRunning: false,
    hasRecoverableFailure: false,
    hasHandoffReady: false,
    hasForegroundDew: false,
    hasWhisper: false,
    hasOffscreenArtifact: false,
  };

  // Idle -> null (0vp empty)
  assert.equal(resolveTopBarDynamicSlot(base), null);

  // All 7 active -> L1 approval wins with breathingRing=true
  const allActive: TopBarDynamicSlotInput = {
    hasPendingApproval: true,
    approvalDismissKey: 'apr-1',
    hasDeviceControlRunning: true,
    emergencyStopDismissKey: 'stop-1',
    hasRecoverableFailure: true,
    retryErrorDismissKey: 'err-1',
    hasHandoffReady: true,
    handoffDismissKey: 'ho-1',
    handoffRemoteRunning: true,
    hasForegroundDew: true,
    foregroundDewIsImage: true,
    foregroundDewDismissKey: 'dew-1',
    hasWhisper: true,
    whisperDismissKey: 'wh-1',
    hasOffscreenArtifact: true,
    offscreenArtifactDismissKey: 'art-1',
  };

  const s1 = resolveTopBarDynamicSlot(allActive);
  assert.equal(s1?.kind, 'approval');
  assert.equal(s1?.breathingRing, true);
  assert.equal(s1?.tintRole, 'accent');

  // Dismiss approval -> emergency_stop (red, no breathingRing)
  const dismissed = new Set<string>(['apr-1']);
  const s2 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s2?.kind, 'emergency_stop');
  assert.equal(s2?.tintRole, 'error');
  assert.equal(s2?.breathingRing, false);

  // Dismiss emergency_stop -> retry_error (amber)
  dismissed.add('stop-1');
  const s3 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s3?.kind, 'retry_error');
  assert.equal(s3?.tintRole, 'amber');

  // Dismiss retry_error -> handoff_ready (accent + thin progressRing when remoteRunning)
  dismissed.add('err-1');
  const s4 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s4?.kind, 'handoff_ready');
  assert.equal(s4?.progressRing, true);
  assert.equal(s4?.breathingRing, false);

  // Dismiss handoff_ready -> foreground_dew (image icon)
  dismissed.add('ho-1');
  const s5 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s5?.kind, 'foreground_dew');
  assert.equal(s5?.iconName, 'image');

  // Dismiss foreground_dew -> whisper
  dismissed.add('dew-1');
  const s6 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s6?.kind, 'whisper');
  assert.equal(s6?.iconName, 'spark');

  // Dismiss whisper -> offscreen_artifact
  dismissed.add('wh-1');
  const s7 = resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed });
  assert.equal(s7?.kind, 'offscreen_artifact');
  assert.equal(s7?.priorityLevel, 3);

  // Dismiss offscreen_artifact -> null
  dismissed.add('art-1');
  assert.equal(resolveTopBarDynamicSlot({ ...allActive, dismissedKeys: dismissed }), null);
});
