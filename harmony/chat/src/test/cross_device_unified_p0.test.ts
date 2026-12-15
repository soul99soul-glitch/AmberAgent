import test from 'node:test';
import assert from 'node:assert/strict';

import {
  createCrossDeviceTools,
  makeSendToDeviceOutboundAuthorization,
  makeUserHandoffOutboundAuthorization,
  makeDelegateOutboundAuthorization,
  makeProcessScreenshot,
  ScreenRelayTracker,
  normalizeRelayItemMeta,
  canRefreshScreenCard,
  projectAssistantTurns,
  PermissionDecisionResolver,
  preserveCrossDeviceCardWrites,
  type CrossDeviceToolPort,
  type DeviceCapabilitiesSnapshot,
  type CrossDeviceCallResponse,
  makeScreenCrossDeviceCard,
  makeResultCrossDeviceCard,
  makeFileCrossDeviceCard,
  makeApprovalCrossDeviceCard,
  makeHandoffCrossDeviceCard,
  readScreenCardPayload,
  readResultCardPayload,
  readFileCardPayload,
  readApprovalCardPayload,
  readHandoffCardPayload,
  updateCrossDeviceCardStatus,
  upsertCrossDeviceCardInConversation,
  findCrossDeviceCardInConversation,
  formatCrossDeviceCardForModel,
  formatCrossDeviceCardAttribution,
  serializePart,
  parsePart,
  serializeMessageList,
  parseMessageList,
  makeConversation,
  makeUIMessage,
  makeUserMessage,
  makeAssistantMessage,
  groupMessageParts,
  buildMessages,
  toClaudeContentBlock,
  toGooglePart,
  buildHandoffCreateRequestFromMessages,
  serializeHandoffWirePayload,
  buildHandoffContinuationConversation,
  normalizeCrossDeviceInboxResponse,
  CrossDeviceInboxDeduper,
  normalizeCrossDeviceCallResponse,
  defaultCrossDeviceApiSupport,
  markCrossDeviceFeatureUnsupported,
  isCrossDeviceEndpointUnsupportedStatus,
  deviceSupportsScreenPeek,
  deviceSupportsSendFile,
  deviceSupportsHandoff,
  buildRecentCrossDeviceActivities,
  canApprovePendingWithBiometrics,
  needsBiometricForPendingApproval,
  validateApprovalResolveAction,
  normalizePendingApprovalItem,
  toolInvocationPolicy,
  isEmptyUIMessage,
  type UIMessage,
  type UIMessagePart,
  type UIMessagePartCrossDeviceCard,
  type AgentTool,
  type JsonObject,
  type Conversation,
} from '../main/ets/index.ts';

class MockHttpError extends Error {
  statusCode: number;
  constructor(statusCode: number, message: string) {
    super(message);
    this.statusCode = statusCode;
  }
}

const makeMockPort = (overrides?: Partial<CrossDeviceToolPort>): CrossDeviceToolPort => ({
  isCloudPaired: async (): Promise<boolean> => true,
  isSlotPaired: async (): Promise<boolean> => true,
  selfDeviceId: async (): Promise<string> => 'dev-harmony-1',
  selfDeviceName: async (): Promise<string> => 'Mate 70 Pro',
  listDevices: async (): Promise<DeviceCapabilitiesSnapshot[]> => [
    {
      deviceId: 'dev-mac-1',
      deviceName: 'MacBook Pro',
      platform: 'macos',
      online: true,
      lastSeenAtMs: 1_700_000_000_000,
      tools: ['mac_run_task', 'screen.snapshot'],
    },
    {
      deviceId: 'dev-android-1',
      deviceName: 'Xiaomi 15',
      platform: 'android',
      online: true,
      lastSeenAtMs: 1_700_000_005_000,
      tools: ['android_virtual_screen_screenshot', 'android_virtual_screen_run'],
    },
  ],
  callDevice: async (deviceId: string, tool: string, args: JsonObject): Promise<CrossDeviceCallResponse> => ({
    callId: 'call-101',
    status: 'completed',
    result: { deviceId, tool, echo: args },
    error: null,
  }),
  captureDeviceScreen: async (deviceId: string) => ({
    ok: true,
    deviceId,
    deviceName: 'Xiaomi 15',
    imageUrl: 'file:///data/chat_images/c1/screen.jpg',
    relayId: 'rel-screen-1',
  }),
  sendFileToDevice: async (_deviceId: string, path?: string) => ({
    ok: true,
    relayId: 'rel-file-9',
    name: path ?? 'report.pdf',
    mimeType: 'application/pdf',
    sizeBytes: 20480,
    localPath: path ?? 'report.pdf',
  }),
  sendToDevice: async (req) => ({
    ok: true,
    roundtripId: 'rt_88888888888888888888888888888888',
    handoffId: 'ho-888',
    targetDeviceId: req.deviceId,
    targetDeviceName: req.deviceName,
    awaitingReply: true,
  }),
  handoffConversation: async (_deviceId?: string, pendingTask?: string) => ({
    ok: true,
    handoffId: 'ho-888',
    title: '架构评审讨论',
    summary: '已讨论完跨设备合同 P0 范围',
    messageCount: 12,
    sourceConversationId: 'conv-1',
    targetDeviceName: 'MacBook Pro',
    pendingTask,
  }),
  delegateTask: async (target: 'mac' | 'cloud', task: string) => ({
    ok: true,
    target,
    targetLabel: target === 'mac' ? 'Mac' : '云端',
    title: target === 'mac' ? 'Mac执行结果' : '云端执行结果',
    summary: `已完成：${task}`,
    detailText: `详细输出：${task} — 全部通过`,
    status: 'done',
    attachments: [{ name: 'desktop.png', mimeType: 'image/png', url: 'file:///tmp/desktop.png' }],
  }),
  receiveRelayItem: async (relayId: string) => {
    if (relayId === 'rel-img-1') {
      return {
        ok: true,
        relayId,
        kind: 'image',
        name: 'shot.png',
        mimeType: 'image/png',
        sizeBytes: 4096,
        sourceDeviceId: 'dev-mac-1',
        sourceDeviceName: 'MacBook Pro',
        imageUrl: 'file:///data/chat_images/shot.png',
        summary: '收到来自 MacBook Pro 的图片',
      };
    }
    return {
      ok: true,
      relayId,
      kind: 'file',
      name: 'spec.pdf',
      mimeType: 'application/pdf',
      sizeBytes: 81920,
      sourceDeviceId: 'dev-mac-1',
      sourceDeviceName: 'MacBook Pro',
      localPath: '/data/relay_files/spec.pdf',
      summary: '收到 PDF 文件 spec.pdf',
    };
  },
  ...overrides,
});

const findTool = (tools: AgentTool[], name: string): AgentTool => {
  const found: AgentTool | undefined = tools.find((t: AgentTool): boolean => t.name === name);
  assert.ok(found, `expected tool ${name}`);
  return found;
};

test('§3 unified 6 tools + relay aliases match frozen names, params, outputs & approval policies', async () => {
  const persistedCards: UIMessagePartCrossDeviceCard[] = [];
  const tools: AgentTool[] = createCrossDeviceTools(makeMockPort({
    persistCardToConversation: async (card: UIMessagePartCrossDeviceCard): Promise<void> => {
      persistedCards.push(card);
    },
  }), [], 'c1');

  // 1. device_list
  const listTool: AgentTool = findTool(tools, 'device_list');
  const listPolicy = toolInvocationPolicy(listTool, {});
  assert.equal(listPolicy.needsApproval, false);
  const listOut: UIMessagePart[] = await listTool.execute({});
  assert.equal(listOut[0].type, 'text');
  const devices = JSON.parse((listOut[0] as { text: string }).text) as Array<Record<string, unknown>>;
  assert.equal(devices.length, 2);
  assert.equal(devices[0]['deviceId'], 'dev-mac-1');
  assert.equal(devices[0]['name'], 'MacBook Pro');
  assert.equal(devices[0]['platform'], 'macos');
  assert.equal(devices[0]['online'], true);
  assert.equal(devices[0]['lastActiveAt'], 1_700_000_000_000);
  assert.deepEqual(devices[0]['capabilities'], ['screen.snapshot']);

  // 2. device_call + risk policy
  const callTool: AgentTool = findTool(tools, 'device_call');
  assert.equal(toolInvocationPolicy(callTool, { deviceId: 'dev-mac-1', tool: 'device_status' }).needsApproval, false);
  assert.equal(toolInvocationPolicy(callTool, { deviceId: 'dev-mac-1', tool: 'mac_run_task' }).needsApproval, true);
  const callOut: UIMessagePart[] = await callTool.execute({
    deviceId: 'dev-mac-1',
    tool: 'mac_open_url',
    arguments: { url: 'https://example.com' },
  });
  const callJson = JSON.parse((callOut[0] as { text: string }).text) as Record<string, unknown>;
  assert.equal(callJson['callId'], 'call-101');
  assert.equal(callJson['status'], 'completed');
  assert.equal(callJson['error'], null);

  // 3. device_screen_snapshot (mandatory single-shot approval; one process image)
  const peekTool: AgentTool = findTool(tools, 'device_screen_snapshot');
  const peekPolicy = toolInvocationPolicy(peekTool, { deviceId: 'dev-android-1' });
  assert.equal(peekPolicy.needsApproval, true);
  assert.equal(peekPolicy.autoApprovable, false);
  const peekOut: UIMessagePart[] = await peekTool.execute({ deviceId: 'dev-android-1' });
  assert.deepEqual(peekOut.map(part => part.type), ['image', 'text']);
  assert.deepEqual(peekOut[0], {
    type: 'image', url: 'file:///data/chat_images/c1/screen.jpg',
    metadata: { source_kind: 'remote_screen_capture', relay_id: 'rel-screen-1' },
  });
  // Empty deviceId on Harmony returns clean message without crash
  const emptyPeekOut: UIMessagePart[] = await peekTool.execute({});
  assert.equal(emptyPeekOut[0].type, 'text');
  assert.ok((emptyPeekOut[0] as { text: string }).text.includes('local_virtual_screen_unsupported'));

  // 4. device_send_file（旧别名 relay_send_file 与 relay_receive_item 已收敛不再注册给 LLM）
  const sendFileTool: AgentTool = findTool(tools, 'device_send_file');
  assert.equal(toolInvocationPolicy(sendFileTool, { deviceId: 'dev-mac-1', path: 'report.pdf' }).needsApproval, true);
  const sendOut: UIMessagePart[] = await sendFileTool.execute({ deviceId: 'dev-mac-1', path: 'report.pdf' });
  assert.equal(sendOut[0].type, 'crossDeviceCard');
  assert.equal((sendOut[0] as UIMessagePartCrossDeviceCard).kind, 'file');
  assert.equal(readFileCardPayload(sendOut[0] as UIMessagePartCrossDeviceCard).relayId, 'rel-file-9');
  assert.equal(JSON.parse((sendOut[1] as { text: string }).text).relayId, 'rel-file-9');
  assert.equal(tools.some((t) => t.name === 'relay_send_file'), false);
  assert.equal(tools.some((t) => t.name === 'relay_receive_item'), false);
  assert.equal(tools.some((t) => t.name === 'handoff_to_device'), false);

  // 5. send_to_device（统一对话往返主工具，需宿主出端授权，不插入大卡片）
  const sendToDeviceTool: AgentTool = findTool(tools, 'send_to_device');
  assert.equal(toolInvocationPolicy(sendToDeviceTool, { deviceId: 'dev-mac-1', message: '继续看测试' }).needsApproval, true);
  const sendToOut: UIMessagePart[] = await sendToDeviceTool.execute(
    { deviceId: 'dev-mac-1', message: '继续看测试' }, undefined,
    makeSendToDeviceOutboundAuthorization('c1', 'dev-mac-1'),
  );
  assert.equal(sendToOut.length, 1);
  assert.equal(sendToOut[0].type, 'text');
  const sendToJson = JSON.parse((sendToOut[0] as { text: string }).text) as { ok: boolean; handoffId: string; awaitingReply: boolean };
  assert.equal(sendToJson.ok, true);
  assert.equal(sendToJson.handoffId, 'ho-888');
  assert.equal(sendToJson.awaitingReply, true);

  // 6. delegate_to（收窄为仅限 cloud，需宿主出端授权）
  const delegateTool: AgentTool = findTool(tools, 'delegate_to');
  assert.equal(toolInvocationPolicy(delegateTool, { target: 'cloud', task: '后台整理周报' }).needsApproval, true);
  const delOut: UIMessagePart[] = await delegateTool.execute(
    { target: 'cloud', task: '后台整理周报' }, undefined, makeDelegateOutboundAuthorization('cloud', 'c1'),
  );
  assert.equal(delOut.length, 1);
  assert.equal(delOut[0].type, 'text');
  const delPayload = JSON.parse((delOut[0] as { text: string }).text) as { targetLabel: string; attachments: unknown[] };
  assert.equal(delPayload.targetLabel, '云端');
  assert.equal(delPayload.attachments.length, 1);
  assert.equal(persistedCards.length, 0);
});

test('early relay notifications skip internal captures while preserving genuine image drops', async () => {
  const tracker = new ScreenRelayTracker();
  const relay = (id: string, filename?: string) => normalizeRelayItemMeta({
    id, filename, kind: 'image', mimeType: 'image/jpeg', sourceDeviceId: 'dev-android-1',
  })!;
  let finish!: (id: string) => void;
  const request = tracker.track('dev-android-1', new Promise<string>(resolve => { finish = resolve; }), id => id);
  const screenshot = tracker.shouldPresentInInbox(relay('screen-id'));
  const ordinary = tracker.shouldPresentInInbox(relay('user-photo', 'screen-design.jpg'));
  finish('screen-id');
  await request;
  assert.equal(await screenshot, false);
  assert.equal(await ordinary, true);
  assert.equal(await tracker.shouldPresentInInbox(relay('screen-id')), false);
  for (const name of ['virtual-screen.jpg', 'virtual-screen-amber-tool.jpg', 'screen-123456.jpg', 'video-poster.jpg']) {
    assert.equal(await tracker.shouldPresentInInbox(relay(name, name)), false);
  }
});

test('device call and relay receive project a single screenshot group and hide the matching old inbox card', async () => {
  const port = makeMockPort({
    callDevice: async () => ({
      callId: 'call-screen', status: 'completed', error: null,
      result: { screenshot: { relayId: 'rel-screen', thumbnailBase64: 'inline-thumbnail' } },
    }),
    loadDeviceCallScreenshot: async () => 'file:///screen-first.jpg',
    receiveRelayItem: async (relayId: string) => ({
      ok: true, relayId, kind: 'image', name: 'virtual-screen.jpg', mimeType: 'image/jpeg', sizeBytes: 124,
      sourceDeviceId: 'dev-android-1', sourceDeviceName: 'Xiaomi', imageUrl: 'file:///screen-again.jpg', summary: '截图',
    }),
  });
  const tools = createCrossDeviceTools(port);
  const call = await findTool(tools, 'device_call').execute({
    deviceId: 'dev-android-1', tool: 'android_virtual_screen_run',
  });
  const received: UIMessagePart[] = [
    makeProcessScreenshot('file:///screen-again.jpg', 'rel-screen'),
    { type: 'text', text: JSON.stringify({ relayId: 'rel-screen', kind: 'image' }), metadata: null },
  ];
  assert.deepEqual(call.map(part => part.type), ['text', 'image']);
  assert.ok(call[0].type === 'text' && !call[0].text.includes('inline-thumbnail'));
  assert.deepEqual(received.map(part => part.type), ['image', 'text']);
  const legacyFile = makeFileCrossDeviceCard({
    cardId: 'file-in-rel-screen', sourceDeviceId: 'dev-android-1', sourceDeviceName: 'Xiaomi',
    name: 'image.jpg', mimeType: 'image/jpeg', sizeBytes: 124, relayId: 'rel-screen', direction: 'in',
  });
  const taskMessage = (toolCallId: string, toolName: string, output: UIMessagePart[]): UIMessage =>
    makeUIMessage('assistant', [{ type: 'tool', toolCallId, toolName, input: '{}', output,
      approvalState: { type: 'auto' }, metadata: null }]);
  const projections = projectAssistantTurns([
    taskMessage('call', 'device_call', call),
    makeUIMessage('assistant', [legacyFile]),
    taskMessage('read', 'relay_receive_item', received),
  ]);
  assert.deepEqual(projections[0].processScreenshotUrls, ['file:///screen-first.jpg']);
  assert.deepEqual(projections[0].standaloneToolIds, []);
  assert.deepEqual(projections[1].hiddenScreenFileIds, ['file-in-rel-screen']);
  assert.equal(projections[2].processScreenshotUrls, undefined);
  const screen = makeScreenCrossDeviceCard({
    cardId: 'snapshot', sourceDeviceId: 'dev-android-1', sourceDeviceName: 'Xiaomi', imageRef: 'file:///screen.jpg',
  });
  assert.equal(canRefreshScreenCard(screen), false);
  assert.equal(canRefreshScreenCard({
    ...screen, payload: { ...screen.payload, liveSessionId: 'explicit-session' },
  }), true);
});

test('§4 five crossDeviceCard kinds persist round-trip, deduplicate, group, and are readable by local models', () => {
  const cards: UIMessagePartCrossDeviceCard[] = [
    makeScreenCrossDeviceCard({
      cardId: 'c-screen',
      sourceDeviceId: 'dev-android-1',
      sourceDeviceName: 'Xiaomi 15',
      imageRef: 'file:///tmp/screen.png',
    }),
    makeResultCrossDeviceCard({
      cardId: 'c-result',
      sourceDeviceId: 'mac',
      sourceDeviceName: 'MacBook Pro',
      title: '桌面截图',
      targetLabel: 'Mac',
      summary: '已截取桌面',
      detailText: '已截取桌面并上传图片',
      attachments: [{ name: 'desk.png', mimeType: 'image/png', relayId: 'rel-1' }],
    }),
    makeFileCrossDeviceCard({
      cardId: 'c-file',
      sourceDeviceId: 'dev-mac-1',
      sourceDeviceName: 'MacBook Pro',
      name: 'design.pdf',
      mimeType: 'application/pdf',
      sizeBytes: 102400,
      relayId: 'rel-pdf-1',
    }),
    makeApprovalCrossDeviceCard({
      cardId: 'c-approval',
      sourceDeviceId: 'dev-mac-1',
      sourceDeviceName: 'Mac',
      title: '删除构建目录',
      requestId: 'apr-1',
      actionSummary: '执行 rm -rf build/',
      riskLevel: 'L2',
      expiresAt: 1_900_000_000_000,
    }),
    makeHandoffCrossDeviceCard({
      cardId: 'c-handoff',
      sourceDeviceId: 'dev-ios-1',
      sourceDeviceName: 'iPhone 18 Pro',
      title: '旅行规划',
      handoffId: 'ho-1',
      direction: 'in',
      summary: '正在筛选京都酒店',
      messageCount: 8,
    }),
  ];

  // Round-trip serialize/parse of every card kind
  for (const card of cards) {
    assert.equal(isEmptyUIMessage([card]), false);
    const wire = serializePart(card);
    assert.equal(wire['type'], 'crossDeviceCard');
    assert.equal(wire['kind'], card.kind);
    const parsed = parsePart(wire, () => '2026-12-03T12:00:00.000Z');
    assert.equal(parsed.type, 'crossDeviceCard');
    assert.deepEqual(parsed, card);
  }

  // Persist in conversation, update status idempotently, and reload via JSON message list
  let conv: Conversation = makeConversation('conv-persist', []);
  conv = upsertCrossDeviceCardInConversation(conv, cards[1], { modelId: 'mac-gateway' });
  const beforeInboxWrite: Conversation = conv;
  conv = upsertCrossDeviceCardInConversation(conv, cards[3], { modelId: 'mac-gateway' });
  assert.equal(conv.messageNodes.length, 2);

  // Updating approval card status mutates in place (no duplicate node)
  const approvedCard = updateCrossDeviceCardStatus(cards[3], 'done');
  conv = upsertCrossDeviceCardInConversation(conv, approvedCard);
  assert.equal(conv.messageNodes.length, 2);
  const found = findCrossDeviceCardInConversation(conv, 'c-approval');
  assert.equal(found?.status, 'done');
  const checkpointed = preserveCrossDeviceCardWrites(beforeInboxWrite, conv, null);
  assert.equal(findCrossDeviceCardInConversation(checkpointed, 'c-approval')?.status, 'done');

  // Reloading persisted messages preserves cards & local LLM providers can read them
  const rawJson: string = serializeMessageList(conv.messageNodes.map((n) => n.messages[0]));
  const reloaded: UIMessage[] = parseMessageList(rawJson, () => '2026-12-03T12:00:00.000Z');
  assert.equal(reloaded.length, 2);
  assert.equal(reloaded[0].modelId, 'mac-gateway');
  assert.equal(formatCrossDeviceCardAttribution('赵匡胤', reloaded[0].modelId), '赵匡胤·Mac');
  assert.equal(formatCrossDeviceCardAttribution('赵匡胤', 'cloud-gateway'), '赵匡胤·云端');

  // OpenAI / Claude / Google all project crossDeviceCard to readable model text
  const openaiMsgs = buildMessages(reloaded);
  assert.equal(openaiMsgs.length, 2);
  assert.ok(JSON.stringify(openaiMsgs[0]).includes('已截取桌面并上传图片'));

  const claudeBlock = toClaudeContentBlock(cards[1], () => ({ mimeType: 'image/png', base64: '' }));
  assert.ok(claudeBlock !== null && String(claudeBlock['text']).includes('已截取桌面'));

  const googlePart = toGooglePart(cards[1], () => ({ mimeType: 'image/png', base64: '' }));
  assert.ok(googlePart !== null && String(googlePart['text']).includes('已截取桌面'));

  // Tool output carrying crossDeviceCard is promoted to a standalone block by groupMessageParts
  const toolMsg: UIMessage = makeUIMessage('assistant', [{
    type: 'tool',
    toolCallId: 'tc-1',
    toolName: 'device_screen_snapshot',
    input: '{"deviceId":"dev-android-1"}',
    output: [cards[0], { type: 'text', text: '{"ok":true}', metadata: null }],
    approvalState: { type: 'approved' },
    metadata: null,
  }]);
  const grouped = groupMessageParts(toolMsg.parts);
  assert.ok(grouped.some((b) => b.kind === 'content' && b.part.type === 'crossDeviceCard' && b.part.cardId === 'c-screen'));
  assert.ok(formatCrossDeviceCardForModel(cards[4]).includes('正在筛选京都酒店'));
});

test('§2.3 handoff packages <=30 newest messages within 256 KiB and creates new local conversation on continue', () => {
  const history: UIMessage[] = [];
  for (let i: number = 1; i <= 35; i++) {
    history.push(i % 2 === 1 ? makeUserMessage(`用户消息 #${i}`) : makeAssistantMessage(`助手回复 #${i}`));
  }
  const req = buildHandoffCreateRequestFromMessages(
    'conv-src',
    '长任务讨论',
    'local',
    history,
    undefined,
    undefined,
    'dev-mac-1',
    { sourceDeviceName: 'Mate 70 Pro', pendingTask: '完成最终回归测试' },
  );
  assert.equal(req.messages?.length, 30);
  assert.equal(req.messages?.[0].text, '助手回复 #6');
  assert.equal(req.messages?.[29].text, '用户消息 #35');

  const wireStr: string = serializeHandoffWirePayload(req, 'Mate 70 Pro');
  const wire = JSON.parse(wireStr) as Record<string, unknown>;
  assert.equal(wire['targetDeviceId'], 'dev-mac-1');
  assert.equal(wire['sourceDeviceName'], 'Mate 70 Pro');
  assert.equal(wire['sourceConversationId'], 'conv-src');
  assert.equal(wire['pendingTask'], '完成最终回归测试');
  assert.ok(String(wire['summary']).length <= 800);
  assert.equal((wire['messages'] as unknown[]).length, 30);

  // Receiver taps Continue -> creates a brand-new local conversation with context & source label
  const newConv: Conversation = buildHandoffContinuationConversation({
    id: 'ho-recv-1',
    host: 'cloud',
    title: '长任务讨论',
    summary: '已讨论 30 轮，待完成回归测试',
    messages: [
      { role: 'user', text: '把方案发给 Mac 接着改',
        attachments: [{ relayId: 'rel-doc', name: 'spec.pdf', mimeType: 'application/pdf' }] },
      { role: 'assistant', text: '好的，已完成第一阶段修改' },
    ],
    recentMessages: [],
    pendingTask: '完成最终回归测试',
    sourceDeviceId: 'dev-ios-1',
    sourceDeviceName: 'iPhone 18 Pro',
    sourcePlatform: 'ios',
    createdAtMs: 1_700_000_000_000,
    expiresAtMs: 1_700_000_900_000,
  }, 'conv-new-local', 'assistant-1', new Map<string, UIMessagePart>([
    ['rel-doc', { type: 'document', url: 'file:///handoff/spec.pdf', fileName: 'spec.pdf', mime: 'application/pdf', metadata: null }],
  ]));

  assert.equal(newConv.id, 'conv-new-local');
  assert.ok(newConv.title.includes('从 iPhone 18 Pro 接力'));
  assert.ok(newConv.messageNodes.length >= 4); // system context + 2 history msgs + intro assistant msg
  const sysText = (newConv.messageNodes[0].messages[0].parts[0] as { text: string }).text;
  assert.ok(sysText.includes('iPhone 18 Pro'));
  assert.ok(sysText.includes('完成最终回归测试'));
  assert.equal(newConv.messageNodes[1].messages[0].parts[1].type, 'document');
});

test('§2.4 inbox normalization, L2 biometric vs L3 local-only approval, and 404 graceful degradation', async () => {
  // 404 degradation hides buttons cleanly and never throws in tools
  assert.equal(isCrossDeviceEndpointUnsupportedStatus(404), true);
  assert.equal(isCrossDeviceEndpointUnsupportedStatus(200), false);
  let support = defaultCrossDeviceApiSupport();
  assert.equal(deviceSupportsScreenPeek(['screen.snapshot'], support), true);
  assert.equal(deviceSupportsSendFile(support), true);
  assert.equal(deviceSupportsHandoff(support), true);

  support = markCrossDeviceFeatureUnsupported(support, 'screenPeek');
  assert.equal(deviceSupportsScreenPeek(['screen.snapshot'], support), false);
  assert.equal(deviceSupportsSendFile(support), true);

  support = markCrossDeviceFeatureUnsupported(support, 'handoff');
  assert.equal(deviceSupportsHandoff(support), false);

  support = markCrossDeviceFeatureUnsupported(support, 'relay');
  assert.equal(deviceSupportsSendFile(support), false);

  // Tools handle 404 gracefully without throwing
  const tools404: AgentTool[] = createCrossDeviceTools(makeMockPort({
    listDevices: async (): Promise<DeviceCapabilitiesSnapshot[]> => { throw new MockHttpError(404, 'Not Found'); },
    callDevice: async (): Promise<CrossDeviceCallResponse> => { throw new MockHttpError(404, 'Not Found'); },
  }), [], 'c1');
  const list404 = await findTool(tools404, 'device_list').execute({});
  assert.equal((list404[0] as { text: string }).text, '[]');

  const call404 = await findTool(tools404, 'device_call').execute({
    deviceId: 'dev-mac-1', tool: 'device_status', arguments: {},
  });
  const parsedCall404 = JSON.parse((call404[0] as { text: string }).text) as Record<string, unknown>;
  assert.equal(parsedCall404['status'], 'failed');
  assert.equal((parsedCall404['error'] as Record<string, unknown>)['code'], 'unsupported');

  // §2.4 inbox normalization + recent activities capped at 5
  const inbox = normalizeCrossDeviceInboxResponse({
    now: 1_700_000_010_000,
    approvals: [{
      id: 'apr-l2',
      kind: 'tool_approval',
      toolName: 'shell_exec',
      detail: 'npm test',
      highRisk: true,
      riskLevel: 'L2',
      requiresLocalApproval: false,
      sourcePlatform: 'macos',
      createdAtMs: 1_700_000_009_000,
    }],
    handoffs: [{
      id: 'ho-2',
      summary: '继续改 PR',
      sourceDeviceId: 'dev-ios-1',
      sourceDeviceName: 'iPhone',
      createdAtMs: 1_700_000_008_000,
      expiresAtMs: 1_700_000_900_000,
    }],
    relayItems: [{
      id: 'rel-5',
      kind: 'file',
      sourceDeviceId: 'dev-mac-1',
      sourceDeviceName: 'Mac',
      sourcePlatform: 'macos',
      mimeType: 'application/pdf',
      filename: 'brief.pdf',
      byteSize: 4096,
      createdAtMs: 1_700_000_007_000,
      expiresAtMs: 1_700_000_900_000,
    }],
    callReceipts: [{
      callId: 'call-9',
      targetDeviceId: 'dev-mac-1',
      targetDeviceName: 'Mac',
      tool: 'mac_run_task',
      status: 'completed',
      result: { ok: true },
      error: null,
      createdAtMs: 1_700_000_006_000,
    }],
  }, 'cloud');

  assert.equal(inbox.approvals.length, 1);
  assert.equal(inbox.handoffs.length, 1);
  assert.equal(inbox.relayItems.length, 1);
  assert.equal(inbox.callReceipts.length, 1);

  const activities = buildRecentCrossDeviceActivities(
    inbox.approvals, inbox.handoffs, inbox.relayItems, inbox.callReceipts, 5,
  );
  assert.equal(activities.length, 4);
  assert.equal(activities[0].kind, 'approval');

  // L2 & L3 (D6 2026-12-04 拍板): biometric approval allowed ONLY when biometricVerified=true
  const l2 = inbox.approvals[0];
  assert.equal(canApprovePendingWithBiometrics(l2), true);
  assert.equal(needsBiometricForPendingApproval(l2), true);
  assert.ok(validateApprovalResolveAction(l2, 'approve', undefined, false) !== null);
  assert.equal(validateApprovalResolveAction(l2, 'approve', undefined, true), null);

  const l3 = normalizePendingApprovalItem({
    id: 'apr-l3',
    kind: 'tool_approval',
    toolName: 'keychain_export',
    detail: '导出证书',
    highRisk: true,
    riskLevel: 'L3',
    requiresLocalApproval: true,
    sourcePlatform: 'macos',
    createdAtMs: 1_700_000_009_500,
  }, 'mac')!;
  assert.equal(canApprovePendingWithBiometrics(l3), true);
  assert.equal(needsBiometricForPendingApproval(l3), true);
  assert.ok(validateApprovalResolveAction(l3, 'approve', undefined, false) !== null);
  assert.equal(validateApprovalResolveAction(l3, 'approve', undefined, true), null);

  // normalizeCrossDeviceCallResponse handles failed device_offline cleanly
  const offlineResp = normalizeCrossDeviceCallResponse({
    callId: 'c-off',
    status: 'failed',
    result: null,
    error: { code: 'device_offline', message: '目标设备当前离线' },
  });
  assert.equal(offlineResp?.status, 'failed');
  assert.equal(offlineResp?.error?.code, 'device_offline');
});

test('2026-12-03 changelog: inbox event-ID dedup across boundary-ms replays & handoff strict wire constraints', () => {
  // 1. Intra-response + cross-poll boundary-ms replay dedup by event ID
  const dedupedRaw = normalizeCrossDeviceInboxResponse({
    now: 1_700_000_050_000,
    approvals: [
      { id: 'apr-dup', kind: 'tool_approval', toolName: 'git_push', detail: 'push', riskLevel: 'L2', highRisk: true, createdAtMs: 1_700_000_050_000 },
      { id: 'apr-dup', kind: 'tool_approval', toolName: 'git_push', detail: 'push', riskLevel: 'L2', highRisk: true, createdAtMs: 1_700_000_050_000 },
    ],
    handoffs: [
      { id: 'ho-dup', summary: '接力一次', sourceDeviceId: 'dev-1', sourceDeviceName: 'Mac', createdAtMs: 1_700_000_050_000, expiresAtMs: 1_700_000_950_000 },
      { id: 'ho-dup', summary: '接力一次', sourceDeviceId: 'dev-1', sourceDeviceName: 'Mac', createdAtMs: 1_700_000_050_000, expiresAtMs: 1_700_000_950_000 },
    ],
    relayItems: [
      { id: 'rel-dup', kind: 'file', sourceDeviceId: 'dev-1', sourceDeviceName: 'Mac', sourcePlatform: 'macos', mimeType: 'application/pdf', filename: 'a.pdf', byteSize: 100, createdAtMs: 1_700_000_050_000, expiresAtMs: 1_700_000_950_000 },
      { id: 'rel-dup', kind: 'file', sourceDeviceId: 'dev-1', sourceDeviceName: 'Mac', sourcePlatform: 'macos', mimeType: 'application/pdf', filename: 'a.pdf', byteSize: 100, createdAtMs: 1_700_000_050_000, expiresAtMs: 1_700_000_950_000 },
    ],
    callReceipts: [
      { callId: 'call-dup', targetDeviceId: 'dev-1', targetDeviceName: 'Mac', tool: 'mac_run_task', status: 'pending', result: null, error: null, createdAtMs: 1_700_000_050_000 },
      { callId: 'call-dup', targetDeviceId: 'dev-1', targetDeviceName: 'Mac', tool: 'mac_run_task', status: 'pending', result: null, error: null, createdAtMs: 1_700_000_050_000 },
    ],
  }, 'cloud');
  assert.equal(dedupedRaw.approvals.length, 1);
  assert.equal(dedupedRaw.handoffs.length, 1);
  assert.equal(dedupedRaw.relayItems.length, 1);
  assert.equal(dedupedRaw.callReceipts.length, 1);

  const deduper = new CrossDeviceInboxDeduper();
  const first = deduper.filterNewEvents(dedupedRaw);
  assert.equal(first.approvals.length, 1);
  assert.equal(first.handoffs.length, 1);
  assert.equal(first.relayItems.length, 1);
  assert.equal(first.callReceipts.length, 1);

  // Exact same millisecond replay on next poll is dropped completely
  const replay = deduper.filterNewEvents(dedupedRaw);
  assert.equal(replay.approvals.length, 0);
  assert.equal(replay.handoffs.length, 0);
  assert.equal(replay.relayItems.length, 0);
  assert.equal(replay.callReceipts.length, 0);

  // Same callId transitioning from pending -> completed IS delivered
  const transitioned = deduper.filterNewEvents(normalizeCrossDeviceInboxResponse({
    now: 1_700_000_055_000,
    callReceipts: [
      { callId: 'call-dup', targetDeviceId: 'dev-1', targetDeviceName: 'Mac', tool: 'mac_run_task', status: 'completed', result: { ok: true }, error: null, createdAtMs: 1_700_000_055_000 },
    ],
  }, 'cloud'));
  assert.equal(transitioned.callReceipts.length, 1);
  assert.equal(transitioned.callReceipts[0].status, 'completed');

  // 2. Handoff wire serializer enforces summary <= 800, messages <= 30, role strictly user|assistant
  const overlongSummary: string = '摘'.repeat(1200);
  const mixedMessages = [
    { role: 'system' as 'user', text: 'must drop system' },
    { role: 'tool' as 'user', text: 'must drop tool' },
    ...Array.from({ length: 35 }, (_v, idx: number) => ({
      role: (idx % 2 === 0 ? 'user' : 'assistant') as 'user' | 'assistant',
      text: `msg-${idx + 1}`,
    })),
  ];
  const wireStr: string = serializeHandoffWirePayload({
    host: 'cloud',
    sourceDeviceName: 'Mate 70',
    sourceConversationId: 'conv-x',
    title: '测试',
    summary: overlongSummary,
    messages: mixedMessages,
  });
  const wire = JSON.parse(wireStr) as { summary: string; messages: Array<{ role: string; text: string }> };
  assert.ok(wire.summary.length <= 800);
  assert.equal(wire.messages.length, 30);
  assert.ok(wire.messages.every((m) => m.role === 'user' || m.role === 'assistant'));
  assert.equal(wire.messages[0].text, 'msg-6');
  assert.equal(wire.messages[29].text, 'msg-35');
});


test('cross-device screen and file permissions ask in cautious/standard/subagent and auto-allow paired devices in full auto', () => {
  const resolver = new PermissionDecisionResolver({ pairedTargets: () => ({
    devices: [{ deviceId: 'phone', deviceName: 'Phone', platform: 'android', tools: [] }],
    hasCloud: true, hasMac: false,
  }) });
  const tools = createCrossDeviceTools(makeMockPort());
  for (const [name, input] of [
    ['send_to_device', { deviceId: 'phone', message: '你好' }],
    ['device_screen_snapshot', { deviceId: 'phone' }],
    ['device_call', { deviceId: 'phone', tool: 'screen.snapshot', arguments: {} }],
    ['device_send_file', { deviceId: 'phone', path: 'report.pdf' }],
  ] as const) {
    const tool = findTool(tools, name);
    const part = { type: 'tool' as const, toolName: name, toolCallId: 'call', input: JSON.stringify(input),
      output: [], approvalState: { type: 'auto' as const }, metadata: null };
    assert.equal(resolver.resolve(tool, part, true, false, [name], 'normal', { [name]: 'allow' }).action, 'ask');
    assert.equal(resolver.resolve(tool, part, true, true, [name], 'subagent').action, 'ask');
    assert.equal(resolver.resolve(tool, part, true, true, [], 'normal').action, 'allow');
  }
});

test('device_wake uses device_call, fresh Android consent, exact pairing, boolean only and no lock retry', async () => {
  const remote: DeviceCapabilitiesSnapshot = {
    deviceId: 'phone', deviceName: 'Phone', platform: 'android', online: true, consent: { remoteWake: true },
    tools: ['device_wake'], toolSpecs: [{ name: 'device_wake', description: 'wake', parameters: {} }],
  };
  let targets = [remote];
  let sent = 0;
  let paired = true;
  const tools = createCrossDeviceTools(makeMockPort({
    isCloudPaired: async () => paired,
    listDevices: async () => targets,
    async callDevice(id, tool, args, _wait, _card, _pending, target) {
      assert.equal(id, remote.deviceId);
      assert.equal(tool, 'device_wake');
      assert.deepEqual(args, { bringToForeground: false });
      assert.equal(target, targets[0]);
      sent++;
      return { callId: 'wake', status: 'failed', result: null, error: { code: 'device_locked', message: 'locked' } };
    },
  }), [remote], 'c1');
  const call = findTool(tools, 'device_call');
  const input = { deviceId: 'phone', tool: 'device_wake', arguments: { bringToForeground: false } };
  assert.equal(toolInvocationPolicy(call, input).needsApproval, true);
  for (const denied of [[], [remote, remote], [{ ...remote, platform: 'ios' }], [{ ...remote, online: false }],
    [{ ...remote, deviceId: 'other' }], [{ ...remote, tools: [] }], [{ ...remote, consent: { remoteWake: false } }]]) {
    targets = denied;
    await call.execute(input);
  }
  const list = await findTool(tools, 'device_list').execute({});
  assert.ok(!JSON.stringify(list).includes('device_wake'));
  targets = [{ ...remote, deviceId: 'dev-harmony-1' }];
  await call.execute({ ...input, deviceId: 'dev-harmony-1' });
  targets = [remote];
  await call.execute({ ...input, arguments: { targetDeviceId: 'other' } });
  await call.execute({ ...input, arguments: { bringToForeground: 'false' } });
  paired = false;
  await call.execute(input);
  assert.equal(sent, 0);
  paired = true;
  targets = [{ ...remote, online: false, pushReachable: true }];
  const result = await call.execute(input);
  assert.match(JSON.stringify(result), /device_locked/);
  assert.equal(sent, 1);
});
