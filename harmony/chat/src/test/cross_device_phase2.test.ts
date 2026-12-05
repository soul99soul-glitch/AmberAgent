import test from 'node:test';
import assert from 'node:assert/strict';

import {
  // §1 Handoff
  buildHandoffCreateRequestFromMessages,
  buildHandoffContinuationConversation,
  buildReturnResultHandoffRequest,
  buildReturnResultCrossDeviceCard,
  extractHandoffOriginFromConversation,
  normalizeConversationHandoffItem,
  selectDefaultHandoffTarget,
  serializeHandoffWirePayload,
  makeUserMessage,
  makeAssistantMessage,
  // §2 B SSE & HMS DeepLink
  CrossDeviceSseParser,
  computeSseReconnectDelayMs,
  shouldFallbackToPolling,
  parseCrossDeviceDeepLink,
  parseSseSyncHint,
  parseSseDialogueProcess,
  SSE_POLL_FALLBACK_DELAY_MS,
  // §3 C LAN & D4 & D6
  normalizeLanTicketResponse,
  buildLanTicketHeaderValue,
  evaluateMacMigrationStatus,
  shouldRouteMacViaCloud,
  normalizePendingApprovalItem,
  canApprovePendingRemotely,
  canApprovePendingWithBiometrics,
  needsBiometricForPendingApproval,
  canApprovePendingByVoice,
  validateApprovalResolveAction,
  stripInternalCloudMessageSuffix,
  // §4 Orchestration
  makeOrchestrationCrossDeviceCard,
  readOrchestrationCardPayload,
  upsertOrchestrationStep,
  normalizeOrchestrationCardFromWire,
  formatCrossDeviceCardForModel,
  // D-lite
  buildDeviceCapabilitiesRequest,
  normalizeDeviceCapabilitiesSnapshot,
  formatOnlineDeviceToolSpecsForPrompt,
  // F-lite
  makeScreenCrossDeviceCard,
  readScreenCardPayload,
  createCrossDeviceTools,
  toolInvocationPolicy,
  PermissionDecisionResolver,
  serializePart,
  parsePart,
  defaultCrossDeviceApiSupport,
  markCrossDeviceFeatureUnsupported,
  deviceSupportsScreenRecord,
  type CrossDeviceSseEnvelope,
  type CrossDeviceToolPort,
  type DeviceCapabilitiesSnapshot,
  type CrossDeviceCallResponse,
  type UIMessagePartCrossDeviceCard,
  type JsonObject,
} from '../main/ets/index.ts';

test('Phase 2 §1: handoff target selection, origin pointer, and return_result round-trip', () => {
  const devices: DeviceCapabilitiesSnapshot[] = [
    { deviceId: 'dev-hm', deviceName: 'Pura 90', platform: 'harmony', online: true, tools: [] },
    { deviceId: 'dev-mac', deviceName: 'MacBook Pro', platform: 'macos', online: true, tools: ['mac_run_task'] },
  ];
  assert.equal(selectDefaultHandoffTarget(devices, 'dev-hm')?.deviceId, 'dev-mac');
  assert.equal(
    selectDefaultHandoffTarget(
      devices.concat([{ deviceId: 'dev-ios', deviceName: 'iPhone', platform: 'ios', online: true, tools: [] }]),
      'dev-hm',
    ),
    null,
  );

  // Incoming continue handoff creates conversation with handoffOrigin pointer
  const incoming = normalizeConversationHandoffItem({
    id: 'ho-in-1',
    kind: 'continue',
    sourceConversationId: 'conv-origin-ios',
    sourceDeviceId: 'dev-ios',
    sourceDeviceName: 'iPhone 18 Pro',
    sourcePlatform: 'ios',
    title: '合同整理',
    summary: '已拍好合同，待整理重点',
    messages: [{ role: 'user', text: '帮我整理合同重点' }],
    createdAtMs: 1_700_000_000_000,
    expiresAtMs: 1_700_000_900_000,
  }, 'cloud')!;
  assert.equal(incoming.kind, 'continue');

  const conv = buildHandoffContinuationConversation(incoming, 'conv-local-2');
  const origin = extractHandoffOriginFromConversation(conv);
  assert.ok(origin !== null);
  assert.equal(origin.sourceDeviceId, 'dev-ios');
  assert.equal(origin.sourceDeviceName, 'iPhone 18 Pro');
  assert.equal(origin.sourceConversationId, 'conv-origin-ios');

  // Build return_result back to original device & conversation
  const returnReq = buildReturnResultHandoffRequest(
    origin,
    conv.id,
    '合同重点清单',
    [makeUserMessage('请整理'), makeAssistantMessage('重点如下：1. 付款周期 30 天')],
    'Mate 70 Pro',
    '已整理 3 条合同重点',
  );
  assert.equal(returnReq.kind, 'return_result');
  assert.equal(returnReq.targetDeviceId, 'dev-ios');
  assert.equal(returnReq.targetConversationId, 'conv-origin-ios');

  const wire = JSON.parse(serializeHandoffWirePayload(returnReq, 'Mate 70 Pro')) as Record<string, unknown>;
  assert.equal(wire['kind'], 'return_result');
  assert.equal(wire['targetDeviceId'], 'dev-ios');
  assert.equal(wire['targetConversationId'], 'conv-origin-ios');

  // Receiving side builds crossDeviceCard(kind="result")
  const returnItem = normalizeConversationHandoffItem({
    id: 'ho-ret-9',
    kind: 'return_result',
    targetConversationId: 'conv-origin-ios',
    sourceDeviceId: 'dev-mac',
    sourceDeviceName: 'MacBook Pro',
    summary: 'Mac 已整理完成',
    messages: [{ role: 'assistant', text: '重点 1、2、3' }],
    createdAtMs: 1_700_000_100_000,
    expiresAtMs: 1_700_000_900_000,
  }, 'cloud')!;
  assert.equal(returnItem.kind, 'return_result');
  assert.equal(returnItem.targetConversationId, 'conv-origin-ios');
  const card = buildReturnResultCrossDeviceCard(returnItem, [
    { name: 'summary.pdf', mimeType: 'application/pdf', relayId: 'rly-2' },
  ]);
  assert.equal(card.kind, 'result');
  assert.equal(card.cardId, 'handoff-return-ho-ret-9');
  assert.ok(formatCrossDeviceCardForModel(card).includes('Mac 已整理完成'));

  // Default handoff without kind omits kind for Phase 1 compatibility
  const p1Req = buildHandoffCreateRequestFromMessages('c1', 'T', 'local', [makeUserMessage('hi')]);
  const p1Wire = JSON.parse(serializeHandoffWirePayload(p1Req)) as Record<string, unknown>;
  assert.equal(p1Wire['kind'], undefined);
});

test('Phase 2 §2 B: SSE parser handles split chunks, pings, Last-Event-ID, backoff, and HMS deep links', () => {
  const events: CrossDeviceSseEnvelope[] = [];
  let pings: number = 0;
  const parser = new CrossDeviceSseParser({
    onEnvelope: (e) => events.push(e),
    onPing: () => { pings += 1; },
  });

  parser.feed(': ping 1733238020123\r\n\r\n');
  parser.feed('id: 1042\nevent: approval.created\ndata: {"eventSeq":1042,"eventId":"evt_1",');
  parser.feed('"type":"approval.created","occurredAtMs":1733238000123,"payload":{"id":"apr-1"}}\n\n');
  parser.feed('id: 1043\nevent: sync.hint\ndata: {"eventSeq":1043,"type":"sync.hint","payload":{"domain":"soul","revision":5}}\n\n');
  parser.feed('id: 1044\nevent: dialogue.process\ndata: {"eventSeq":1044,"type":"dialogue.process","payload":{"conversationId":"c1","workItemId":"w1","host":"mac","statusText":"正在跑测试","updatedAtMs":123}}\n\n');

  assert.equal(pings, 1);
  assert.equal(events.length, 3);
  assert.equal(events[0].eventSeq, 1042);
  assert.equal(events[0].type, 'approval.created');
  assert.equal(parser.getLastEventId(), '1044');

  const hint = parseSseSyncHint(events[1].payload);
  assert.deepEqual(hint, { domain: 'soul', revision: 5 });

  const proc = parseSseDialogueProcess(events[2].payload);
  assert.equal(proc?.host, 'mac');
  assert.equal(proc?.statusText, '正在跑测试');

  // Reconnect backoff: 1s -> 2s -> 4s -> 8s -> 15s (±20% jitter)
  assert.equal(computeSseReconnectDelayMs(0, 0.5), 1000);
  assert.equal(computeSseReconnectDelayMs(1, 0.5), 2000);
  assert.equal(computeSseReconnectDelayMs(2, 0.5), 4000);
  assert.equal(computeSseReconnectDelayMs(3, 0.5), 8000);
  assert.equal(computeSseReconnectDelayMs(4, 0.5), 15000);
  assert.equal(computeSseReconnectDelayMs(10, 0.0), 12000);
  assert.equal(computeSseReconnectDelayMs(10, 1.0), 18000);

  // Fallback polling policy
  assert.equal(shouldFallbackToPolling('connected', 0, 10_000), false);
  assert.equal(shouldFallbackToPolling('unsupported', 0, 10_000), true);
  assert.equal(shouldFallbackToPolling('disconnected', 1000, 1000 + SSE_POLL_FALLBACK_DELAY_MS - 1), false);
  assert.equal(shouldFallbackToPolling('disconnected', 1000, 1000 + SSE_POLL_FALLBACK_DELAY_MS), true);

  // HMS deep link parsing (URI & clickAction.data JSON)
  assert.deepEqual(parseCrossDeviceDeepLink('amber://approval/apr-77'), { kind: 'approval', id: 'apr-77' });
  assert.deepEqual(parseCrossDeviceDeepLink('amber://handoff/ho-99'), { kind: 'handoff', id: 'ho-99' });
  assert.deepEqual(parseCrossDeviceDeepLink('amber://relay/rly-55'), { kind: 'relay', id: 'rly-55' });
  assert.deepEqual(parseCrossDeviceDeepLink('amber://cloud-dialogue'), { kind: 'cloud_dialogue' });
  assert.deepEqual(parseCrossDeviceDeepLink('amber://proactive/sig-1'), { kind: 'proactive', id: 'sig-1' });
  const fromJson = parseCrossDeviceDeepLink(JSON.stringify({
    deepLink: 'amber://handoff/ho-100',
    type: 'handoff',
    handoffKind: 'return_result',
    conversationId: 'conv-origin',
  }));
  assert.deepEqual(fromJson, {
    kind: 'handoff',
    id: 'ho-100',
    handoffKind: 'return_result',
    conversationId: 'conv-origin',
  });
});

test('Phase 2 §3 C + D6 + suffix strip: LAN ticket, D4 migration, L3 biometric approval, and clean bubbles', () => {
  const ticket = normalizeLanTicketResponse({
    ticketId: 'lan_01',
    secret: 'sec_abc',
    expiresAtMs: 1_900_000_000_000,
    lanAccel: {
      enabled: true,
      addresses: ['192.168.1.24', 'macbook.local'],
      port: 47823,
      spkiFingerprint: 'sha256-fp-1',
    },
  });
  assert.ok(ticket !== null);
  assert.equal(buildLanTicketHeaderValue(ticket.ticketId, ticket.secret), 'lan_01.sec_abc');
  assert.equal(ticket.lanAccel.addresses.length, 2);

  // D4 migration states
  const cloudMacOnline: DeviceCapabilitiesSnapshot[] = [
    { deviceId: 'mac-1', deviceName: 'MacBook Pro', platform: 'macos', online: true, tools: ['mac_run_task'] },
  ];
  assert.equal(evaluateMacMigrationStatus(false, true, []), 'pure_mac_upgrade');
  assert.equal(evaluateMacMigrationStatus(true, true, cloudMacOnline), 'dual_paired_cloud_mac_online');
  assert.equal(evaluateMacMigrationStatus(true, false, cloudMacOnline), 'cloud_only');
  assert.equal(shouldRouteMacViaCloud(true, cloudMacOnline), true);
  assert.equal(shouldRouteMacViaCloud(false, cloudMacOnline), false);

  // D6 (2026-12-04 拍板): Mac L3 with requiresLocalApproval=true allowed remotely WITH biometrics, blocked WITHOUT
  const macL3 = normalizePendingApprovalItem({
    id: 'apr-mac-l3',
    kind: 'tool_approval',
    toolName: 'terminal_execute',
    detail: 'rm -rf tmp',
    riskLevel: 'L3',
    highRisk: true,
    requiresLocalApproval: true,
    sourcePlatform: 'macos',
    createdAtMs: 1000,
  }, 'cloud')!;
  assert.equal(canApprovePendingRemotely(macL3), false);
  assert.equal(canApprovePendingByVoice(macL3), false);
  assert.equal(canApprovePendingWithBiometrics(macL3), true);
  assert.equal(needsBiometricForPendingApproval(macL3), true);
  assert.ok(validateApprovalResolveAction(macL3, 'approve', undefined, false) !== null);
  assert.equal(validateApprovalResolveAction(macL3, 'approve', undefined, true), null);

  // Strip internal [received] / [consumed] / [cancelled] suffixes
  assert.equal(
    stripInternalCloudMessageSuffix('帮我查天气\n\n— 云端消息 · 已接收待消费 [received]'),
    '帮我查天气',
  );
  assert.equal(
    stripInternalCloudMessageSuffix('继续\n\n— 补充说明(w123) · 已消费 [consumed]'),
    '继续',
  );
});

test('Phase 2 §4 + D-lite + F-lite: orchestration card in-place updates, toolSpecs injection, and device_screen_record', async () => {
  // D-lite: Harmony capabilities include toolSpecs matching enabled consents
  const capReq = buildDeviceCapabilitiesRequest('2.0.0', {
    deviceStatus: true,
    clipboard: true,
    mediaBridge: false,
  });
  assert.ok(Array.isArray(capReq.toolSpecs));
  assert.deepEqual(capReq.toolSpecs?.map((s) => s.name), [
    'device_status',
    'device_clipboard_read',
    'device_clipboard_write',
  ]);

  const parsedSnap = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'dev-mac-1',
    deviceName: 'MacBook Pro',
    platform: 'macos',
    online: true,
    tools: ['mac_run_task', 'screen.record'],
    toolSpecs: [{
      name: 'mac_run_task',
      description: '在 Mac 上执行任务',
      parameters: { type: 'object', properties: { task: { type: 'string' } }, required: ['task'] },
    }],
    lanAccel: {
      enabled: true,
      addresses: ['192.168.1.24'],
      port: 47823,
      spkiFingerprint: 'fp-mac',
    },
  })!;
  assert.equal(parsedSnap.toolSpecs?.length, 1);
  assert.equal(parsedSnap.lanAccel?.port, 47823);
  assert.ok(formatOnlineDeviceToolSpecsForPrompt([parsedSnap]).includes('mac_run_task'));
  assert.equal(deviceSupportsScreenRecord(parsedSnap.tools, defaultCrossDeviceApiSupport()), true);
  assert.equal(
    deviceSupportsScreenRecord(parsedSnap.tools, markCrossDeviceFeatureUnsupported(defaultCrossDeviceApiSupport(), 'screenRecord')),
    false,
  );

  // §4 Orchestration card wire round-trip & in-place step updates
  const orchCard = makeOrchestrationCrossDeviceCard({
    cardId: 'orch_1',
    sourceDeviceId: 'dev-hm',
    sourceDeviceName: 'Mate 70 Pro',
    title: '拍合同并让 Mac 整理',
    status: 'running',
    steps: [{
      stepId: 's1',
      title: '读取合同图片',
      targetDeviceId: 'dev-hm',
      targetDeviceName: 'Mate 70 Pro',
      tool: 'device_media_latest',
      status: 'done',
      callId: 'c1',
      outputSummary: '已获取合同.jpg',
      relayId: 'rly_1',
    }],
  });
  const updatedOrch = upsertOrchestrationStep(orchCard, {
    stepId: 's2',
    title: 'Mac 整理重点',
    targetDeviceId: 'dev-mac-1',
    targetDeviceName: 'MacBook Pro',
    tool: 'mac_run_task',
    status: 'done',
    callId: 'c2',
    outputSummary: '已生成清单',
    relayId: null,
  }, 'done', { summary: '已完成整理', attachments: [{ name: 'notes.md', mimeType: 'text/markdown', relayId: 'rly_2' }] });
  assert.equal(updatedOrch.status, 'done');
  assert.equal(readOrchestrationCardPayload(updatedOrch).steps.length, 2);
  assert.equal(readOrchestrationCardPayload(updatedOrch).finalResult?.summary, '已完成整理');
  const wireOrch = serializePart(updatedOrch);
  assert.deepEqual(parsePart(wireOrch, () => '2026-12-04T00:00:00.000Z'), updatedOrch);
  assert.ok(normalizeOrchestrationCardFromWire(wireOrch) !== null);
  assert.ok(formatCrossDeviceCardForModel(updatedOrch).includes('Mac 整理重点'));

  // Agent tools: D-lite description + sequential device_call in-place orchestration + F-lite device_screen_record
  const persisted: UIMessagePartCrossDeviceCard[] = [];
  const mockPort: CrossDeviceToolPort = {
    isCloudPaired: async () => true,
    isSlotPaired: async () => true,
    selfDeviceId: async () => 'dev-hm',
    selfDeviceName: async () => 'Pura 90',
    listDevices: async () => [parsedSnap],
    callDevice: async (deviceId: string, tool: string, args: JsonObject): Promise<CrossDeviceCallResponse> => ({
      callId: `call-${tool}`,
      status: 'completed',
      result: { deviceId, tool, args, summary: `${tool} 完成`, relayId: 'rly_step' },
      error: null,
    }),
    captureDeviceScreen: async (deviceId: string) => ({ ok: true, deviceId, deviceName: 'Mac', imageUrl: 'file:///a.jpg' }),
    recordDeviceScreen: async (deviceId: string, seconds: number) => ({
      ok: true,
      deviceId,
      deviceName: 'MacBook Pro',
      relayId: 'rly_vid_1',
      localPath: 'file:///data/relay_files/rec.mp4',
      videoRef: 'file:///data/relay_files/rec.mp4',
      posterRef: 'file:///data/chat_images/poster.jpg',
      durationMs: seconds * 1000,
      sizeBytes: 1_500_000,
    }),
    sendFileToDevice: async () => ({ ok: true, relayId: 'r1', name: 'a.txt', mimeType: 'text/plain', sizeBytes: 10 }),
    handoffConversation: async () => ({
      ok: true, handoffId: 'ho-1', title: 'T', summary: 'S', messageCount: 2, sourceConversationId: 'c1',
    }),
    delegateTask: async () => ({
      ok: true, target: 'mac', targetLabel: 'Mac', title: 'Mac', summary: 'ok', detailText: 'ok', status: 'done',
    }),
    receiveRelayItem: async () => ({
      ok: true, relayId: 'r1', kind: 'clipboard', name: 'txt', mimeType: 'text/plain', sizeBytes: 2,
      sourceDeviceId: 'd1', sourceDeviceName: 'Mac', text: 'hi', summary: 'hi',
    }),
    persistCardToConversation: async (card: UIMessagePartCrossDeviceCard) => {
      persisted.push(card);
    },
  };

  const tools = createCrossDeviceTools(mockPort, [parsedSnap], 'c1');
  const callTool = tools.find((t) => t.name === 'device_call')!;
  assert.ok(callTool.description.includes('mac_run_task'), 'D-lite: device_call description lists online toolSpecs');
  assert.ok(callTool.description.includes('MacBook Pro'));

  // Sequential device_call updates single orchestration card in place
  await callTool.execute({
    deviceId: 'dev-mac-1',
    tool: 'mac_run_task',
    arguments: { task: 'step 1' },
    orchestrationId: 'orch_live',
    taskTitle: '跨端流水线',
    stepTitle: '步骤一',
  }, undefined, { action: 'device_task', scope: 'delegate_task_body', conversationId: 'c1', target: 'dev-mac-1' });
  await callTool.execute({
    deviceId: 'dev-mac-1',
    tool: 'mac_run_task',
    arguments: { task: 'step 2' },
    orchestrationId: 'orch_live',
    stepTitle: '步骤二',
  }, undefined, { action: 'device_task', scope: 'delegate_task_body', conversationId: 'c1', target: 'dev-mac-1' });
  const finalOrch = persisted[persisted.length - 1];
  assert.equal(finalOrch.kind, 'orchestration');
  assert.equal(finalOrch.cardId, 'orch_live');
  assert.equal(readOrchestrationCardPayload(finalOrch).steps.length, 2);
  assert.equal(finalOrch.status, 'done');

  // F-lite device_screen_record: trust a paired target only in a normal full-auto turn
  const recTool = tools.find((t) => t.name === 'device_screen_record')!;
  const recPolicy = toolInvocationPolicy(recTool, { deviceId: 'dev-mac-1', seconds: 8 });
  assert.equal(recPolicy.needsApproval, true);
  assert.equal(recPolicy.autoApprovable, false);
  const resolver = new PermissionDecisionResolver({ pairedTargets: () => ({
    devices: [{ deviceId: 'dev-mac-1', deviceName: 'Mac', platform: 'macos', tools: [] }],
    hasCloud: true, hasMac: true,
  }) });
  const recPart = {
    type: 'tool' as const,
    toolName: 'device_screen_record',
    toolCallId: 'call-rec',
    input: JSON.stringify({ deviceId: 'dev-mac-1', seconds: 8 }),
    output: [],
    approvalState: { type: 'auto' as const },
    metadata: null,
  };
  // F-lite device_screen_record: Cautious/Standard/SubAgent still require approval; full_auto normal auto-allows paired device
  assert.equal(
    resolver.resolve(recTool, recPart, true, false, ['device_screen_record'], 'normal', { device_screen_record: 'allow' }).action,
    'ask',
  );
  assert.equal(
    resolver.resolve(recTool, recPart, true, true, ['device_screen_record'], 'subagent').action,
    'ask',
  );
  assert.equal(
    resolver.resolve(recTool, recPart, true, true, [], 'normal').action,
    'allow',
  );

  // Empty deviceId on Harmony returns friendly unsupported error
  const localRec = await recTool.execute({});
  assert.ok((localRec[0] as { text: string }).text.includes('local_screen_record_unsupported'));

  // Remote record inserts screen video card with videoRef + durationMs + posterRef
  const remoteRec = await recTool.execute({ deviceId: 'dev-mac-1', seconds: 12 });
  assert.equal(remoteRec[0].type, 'crossDeviceCard');
  const vidCard = remoteRec[0] as UIMessagePartCrossDeviceCard;
  assert.equal(vidCard.kind, 'screen');
  const vp = readScreenCardPayload(vidCard);
  assert.equal(vp.videoRef, 'file:///data/relay_files/rec.mp4');
  assert.equal(vp.posterRef, 'file:///data/chat_images/poster.jpg');
  assert.equal(vp.durationMs, 12000);
  assert.deepEqual(parsePart(serializePart(vidCard), () => '2026-12-04T00:00:00.000Z'), vidCard);

  // Poster-only screen card (without videoRef or imageRef) falls back to posterRef
  const posterOnly = makeScreenCrossDeviceCard({
    cardId: 'screen-poster-only',
    sourceDeviceId: 'dev-mac-1',
    sourceDeviceName: 'MacBook Pro',
    posterRef: 'file:///data/chat_images/frame0.jpg',
  });
  assert.equal(readScreenCardPayload(posterOnly).videoRef, '');
  assert.equal(readScreenCardPayload(posterOnly).posterRef, 'file:///data/chat_images/frame0.jpg');
  assert.ok(formatCrossDeviceCardForModel(posterOnly).includes('frame0.jpg'));
});
