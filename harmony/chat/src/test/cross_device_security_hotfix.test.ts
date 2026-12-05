import test from 'node:test';
import assert from 'node:assert/strict';

import {
  createCrossDeviceTools, createToolRegistry,
  PermissionDecisionResolver,
  AgentToolDispatcher,
  toolInvocationPolicy,
  buildToolApprovalSummary,
  normalizeApprovalResolveResponse,
  isApprovalResolveWaitingOrSuspended,
  isApprovalResolveDeniedOrRejected,
  type CrossDeviceToolPort,
  type AgentTool,
  type UIMessagePartTool,
} from '../main/ets/index.ts';

function makeCountingPort(): {
  port: CrossDeviceToolPort;
  counts: { sendToDevice: number; delegate: number; isCloudPaired: number; isSlotPaired: number };
} {
  const counts = { sendToDevice: 0, delegate: 0, isCloudPaired: 0, isSlotPaired: 0 };
  const port: CrossDeviceToolPort = {
    isCloudPaired: async () => { counts.isCloudPaired++; return true; },
    isSlotPaired: async () => { counts.isSlotPaired++; return true; },
    selfDeviceId: async () => 'harmony-self',
    selfDeviceName: async () => 'Mate',
    listDevices: async () => [{ deviceId: 'mac-1', deviceName: 'Mac', platform: 'macos', online: true, tools: [] }],
    callDevice: async () => ({ callId: 'c1', status: 'completed', result: null, error: null }),
    captureDeviceScreen: async () => ({ ok: true, deviceId: 'mac-1', imageUrl: 'file:///a.jpg', deviceName: 'Mac' }),
    sendFileToDevice: async () => ({ ok: true, relayId: 'r1', name: 'a.txt', mimeType: 'text/plain', sizeBytes: 1 }),
    sendToDevice: async (req) => {
      counts.sendToDevice++;
      return {
        ok: true,
        roundtripId: `rt_${counts.sendToDevice}`,
        handoffId: `ho-${counts.sendToDevice}`,
        targetDeviceId: req.deviceId,
        targetDeviceName: req.deviceName,
        awaitingReply: true,
      };
    },
    delegateTask: async (target: 'mac' | 'cloud', task: string) => {
      counts.delegate++;
      return {
        ok: true,
        target,
        targetLabel: target === 'mac' ? 'Mac' : '云端',
        title: '执行结果',
        summary: `完成: ${task}`,
        detailText: task,
        status: 'done',
      };
    },
  };
  return { port, counts };
}

test('H-01: send_to_device and delegate_to always ask with target+scope and upload zero times when unauthorized', async () => {
  const { port, counts } = makeCountingPort();
  const tools: AgentTool[] = createToolRegistry(createCrossDeviceTools(port, [], 'conversation-a')).tools();
  const sendTool: AgentTool = tools.find((t: AgentTool): boolean => t.name === 'send_to_device')!;
  const delegateTool: AgentTool = tools.find((t: AgentTool): boolean => t.name === 'delegate_to')!;

  assert.equal(toolInvocationPolicy(sendTool, { deviceId: 'mac-1', message: 'hi' }).mandatoryApproval, true);
  assert.equal(toolInvocationPolicy(delegateTool, { target: 'cloud', task: '秘密' }).mandatoryApproval, true);

  const resolver = new PermissionDecisionResolver({ pairedTargets: () => ({
    devices: [{ deviceId: 'mac-1', deviceName: 'Mac', platform: 'macos', tools: [] }],
    hasCloud: true, hasMac: true,
  }) });
  const sendPart: UIMessagePartTool = {
    type: 'tool',
    toolCallId: 'tc-send-1',
    toolName: 'send_to_device',
    input: JSON.stringify({ deviceId: 'mac-1', message: '帮我查一下状态' }),
    output: [],
    approvalState: { type: 'auto' },
    metadata: null,
  };
  const delegatePart: UIMessagePartTool = {
    type: 'tool',
    toolCallId: 'tc-del-1',
    toolName: 'delegate_to',
    input: JSON.stringify({ target: 'cloud', task: '把本机内容总结上云' }),
    output: [],
    approvalState: { type: 'auto' },
    metadata: null,
  };

  // Standard/Cautious and subagent contexts must still ASK with target + scope
  const sendStdDecision = resolver.resolve(sendTool, sendPart, true, false, [], 'normal');
  assert.equal(sendStdDecision.action, 'ask');
  assert.ok(sendStdDecision.reason.includes('mac-1'));
  assert.ok(sendStdDecision.reason.includes('范围'));

  // Under full_auto (normal), paired cross-device target auto-allows; subagent still asks
  const sendFullAutoDecision = resolver.resolve(sendTool, sendPart, true, true, [], 'normal');
  assert.equal(sendFullAutoDecision.action, 'allow');
  assert.equal(sendFullAutoDecision.source, 'settings_unattended');

  const delDecision = resolver.resolve(delegateTool, delegatePart, true, true, [], 'subagent');
  assert.equal(delDecision.action, 'ask');
  assert.ok(delDecision.reason.includes('云端'));
  assert.ok(delDecision.reason.includes('范围'));

  // Approval summary discloses target and scope cleanly without raw engineering IDs
  const sendSummary = buildToolApprovalSummary('send_to_device', { deviceId: 'mac-1', message: '帮我查一下状态' });
  assert.ok(sendSummary !== null);
  assert.ok(sendSummary.lines.some(l => l.label === '目标设备' && l.value.length > 0));
  assert.ok(sendSummary.lines.some(l => l.label === '消息内容' && l.value.includes('查一下状态')));
  assert.ok(sendSummary.lines.some(l => l.label === '发送范围' && l.value.includes('不带历史')));

  const delSummary = buildToolApprovalSummary('delegate_to', { target: 'cloud', task: '摘要' });
  assert.ok(delSummary !== null);
  assert.ok(delSummary.lines.some(l => l.label === '目标' && l.value.includes('云端')));
  assert.ok(delSummary.lines.some(l => l.label === '范围'));

  // Direct tool execution without host authorization performs 0 uploads
  const blockedSend = await sendTool.execute({ deviceId: 'mac-1', message: '未授权消息' });
  assert.equal(JSON.parse((blockedSend[0] as { text: string }).text).status, 'pending_confirmation');
  const blockedDel = await delegateTool.execute({ target: 'cloud', task: '总结' });
  assert.equal(JSON.parse((blockedDel[0] as { text: string }).text).status, 'pending_confirmation');
  assert.equal(counts.sendToDevice, 0);
  assert.equal(counts.delegate, 0);
  assert.equal(counts.isCloudPaired, 0);
  assert.equal(counts.isSlotPaired, 0);

  // Dispatcher parks auto calls in pending under standard mode (0 uploads), and authorizes once approved
  const dispatcher = new AgentToolDispatcher({ conversationId: 'conversation-a' });
  const parked = await dispatcher.execute(delegatePart, delegateTool, true, false, [], 'normal');
  assert.equal(parked?.approvalState.type, 'pending');
  assert.equal(counts.delegate, 0);

  const approvedPart: UIMessagePartTool = { ...delegatePart, approvalState: { type: 'approved' } };
  const other = new AgentToolDispatcher({ conversationId: 'conversation-b' });
  const foreign = await other.execute(approvedPart, delegateTool, true, true, [], 'normal');
  assert.equal(JSON.parse((foreign!.output[0] as { text: string }).text).status, 'pending_confirmation');
  assert.equal(counts.delegate, 0);
  const macCall = tools.find(t => t.name === 'device_call')!;
  const macPart = { ...delegatePart, toolName: 'device_call', input: JSON.stringify({ tool: 'mac_run_task', deviceId: 'mac-1' }) };
  assert.equal((await dispatcher.execute(macPart, macCall, true, false))?.approvalState.type, 'pending');
  const ran = await dispatcher.execute(approvedPart, delegateTool, true, false, [], 'normal');
  assert.equal(counts.delegate, 1);
  assert.ok(ran !== null && ran.output.some(p => p.type === 'text' && p.text.includes('"ok":true')));
});

test('H-02: normalizeApprovalResolveResponse accepts suspended/waiting and rejected statuses without failing', () => {
  const suspended = normalizeApprovalResolveResponse(
    { resolved: false, id: 'apr-l3-1', status: 'suspended' },
    'apr-l3-1',
  );
  assert.ok(suspended !== null);
  assert.equal(suspended.resolved, false);
  assert.equal(suspended.status, 'suspended');
  assert.equal(isApprovalResolveWaitingOrSuspended(suspended.status), true);

  const awaitingLocal = normalizeApprovalResolveResponse(
    { resolved: false, id: 'apr-l3-2', status: 'awaiting_local_approval' },
    'apr-l3-2',
  );
  assert.ok(awaitingLocal !== null);
  assert.equal(isApprovalResolveWaitingOrSuspended(awaitingLocal.status), true);

  const rejected = normalizeApprovalResolveResponse(
    { resolved: true, id: 'apr-l3-3', status: 'rejected' },
    'apr-l3-3',
  );
  assert.ok(rejected !== null);
  assert.equal(isApprovalResolveDeniedOrRejected(rejected.status), true);
  assert.equal(isApprovalResolveWaitingOrSuspended(rejected.status), false);
});
