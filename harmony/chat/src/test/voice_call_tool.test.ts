import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { runInNewContext } from 'node:vm';
import ts from 'typescript';
import { createMemoryKeyValueStore } from '../main/ets/chat/kv_store.ts';
import { isResidentTool } from '../main/ets/chat/builtin_introspection_tools.ts';
import { toolStaticLabel } from '../main/ets/chat/tool_display.ts';
import { inputStringValue, toolInvocationPolicy } from '../main/ets/chat/tool_policy.ts';
import { filterToolProfile } from '../main/ets/chat/tool_profile_filter.ts';
import { makeAgentTool, makeInputSchemaObj, type AgentTool } from '../main/ets/chat/tool.ts';
import { buildCodexRealtimeInstructions } from '../main/ets/voice/codex_realtime_protocol.ts';
import { VoiceCallHangup } from '../main/ets/voice/voice_call_hangup.ts';

const source = readFileSync(new URL('../../../entry/src/main/ets/platform_impl/voice/VoiceCallTools.ets', import.meta.url), 'utf8');
const platformSource = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText;

function fixture() {
  const platform: Record<string, any> = {};
  const state = { background: false, microphone: true, publishFails: false };
  const notifications: any[] = [];
  const routed: string[] = [];
  const imports: Record<string, unknown> = {
    '@kit.AbilityKit': { wantAgent: { getWantAgent: async (info: unknown) => info,
      OperationType: { START_ABILITY: 1 }, WantAgentFlags: { UPDATE_PRESENT_FLAG: 1 } } },
    '@kit.NotificationKit': { notificationManager: {
      publish: async (request: unknown) => {
        if (state.publishFails) throw new Error('notifications disabled');
        notifications.push(request);
      },
      SlotType: { SOCIAL_COMMUNICATION: 1 }, ContentType: { NOTIFICATION_CONTENT_BASIC_TEXT: 1 },
    } },
    '@kit.ArkTS': { util: { generateRandomUUID: () => 'issued-token' } },
    '@kit.PerformanceAnalysisKit': { hilog: { warn: () => {} } },
    '@amber/chat-domain': {
      inputStringValue,
      loadVoiceSettings: async () => ({ callEngineMode: 'cascaded' }),
      makeAgentTool,
      makeInputSchemaObj,
    },
    '../ProductIdentity.ets': { getAppBundleName: () => 'app.amber.test' },
    '../NotificationNotifier.ets': { notificationIdFor: () => 23 },
    '../AtomicJsonFile.ets': { sharedKvMutex: { withLock: (_: string, run: () => unknown) => run() } },
    './HarmonySpeechRecognizer.ets': { hasMicrophonePermission: () => state.microphone },
  };
  runInNewContext(platformSource, {
    exports: platform,
    require: (name: string) => { assert.ok(name in imports, name); return imports[name]; },
    AppStorage: { get: () => state.background },
  });
  const kv = createMemoryKeyValueStore();
  const actions: boolean[] = [];
  let generation = 0;
  const controller = {
    engineMode: 'codex_realtime', phase: 'speaking',
    canSendToChat: (id: string) => id === 'chat-a',
    sendToChat: async (id: string, epoch: number) => ({ visible: id === 'chat-a' && epoch === generation }),
    callConversationId: () => 'chat-a',
    callGeneration: () => generation,
    isShowingConversation: (id: string) => id === 'chat-a',
    startCall: async () => { generation++; return platform.claimVoiceCall(controller); },
    requestHangUp: (immediate: boolean) => {
      actions.push(immediate);
      if (immediate) platform.releaseVoiceCall(controller);
      return immediate ? 'ended' : 'ending';
    },
  };
  platform.bindVoiceCallRoute((id: string) => routed.push(id));
  platform.setVoiceCallPageVisible(controller, true);
  const tool = (id = 'chat-a'): AgentTool => platform.createEntryVoiceCallTool(id, kv);
  const execute = async (input: { action: string; immediate?: boolean }, instance = tool()) => {
    const [part] = await instance.execute(input);
    assert.equal(part.type, 'text');
    return JSON.parse(part.text);
  };
  return { platform, kv, state, notifications, routed, actions, controller, tool, execute };
}

test('voice_call checks foreground permission, owns one conversation and rejects an old generation', async () => {
  const { state, routed, actions, tool, execute } = fixture();
  state.microphone = false;
  assert.equal((await execute({ action: 'start' })).status, 'permission_required');
  state.microphone = true;
  assert.equal((await execute({ action: 'start' }, tool('chat-b'))).status, 'opening_conversation');
  assert.deepEqual(routed, ['chat-b']);
  assert.equal((await execute({ action: 'start' })).status, 'started');
  assert.equal((await execute({ action: 'start' })).status, 'already_active');
  assert.equal((await execute({ action: 'start' }, tool('chat-b'))).status, 'busy_in_other_conversation');
  assert.equal((await execute({ action: 'end' }, tool('chat-b'))).status, 'busy_in_other_conversation');
  assert.deepEqual(await execute({ action: 'status' }, tool('chat-b')), {
    ok: true, active: false, mode: 'cascaded', state: 'idle', conversation_id: null,
    app_foreground: true, microphone_permission: 'granted',
  });
  assert.deepEqual(await execute({ action: 'status' }), {
    ok: true, active: true, mode: 'codex_realtime', state: 'speaking', conversation_id: 'chat-a',
    app_foreground: true, microphone_permission: 'granted',
  });
  const old = tool();
  assert.equal((await execute({ action: 'end' }, old)).status, 'ending');
  assert.equal((await execute({ action: 'end', immediate: true })).status, 'ended');
  assert.equal((await execute({ action: 'end' })).status, 'not_in_call');
  await execute({ action: 'start' });
  assert.equal((await execute({ action: 'end' }, old)).status, 'not_in_call');
  assert.deepEqual(actions, [false, true]);
});

test('background start publishes a high-priority invite with a one-time dial token', async () => {
  const { platform, kv, state, notifications, execute } = fixture();
  state.background = true;
  state.microphone = false;
  assert.equal((await execute({ action: 'start' })).status, 'notification_sent');
  const [notification] = notifications;
  const params = notification.wantAgent.wants[0].parameters;
  assert.equal(notification.notificationSlotType, 1);
  assert.equal(notification.content.normal.title, 'Amber 邀请你语音通话');
  assert.equal(params.autoDialVoiceCall, true);
  assert.equal(params.conversationId, 'chat-a');
  assert.equal(await platform.consumeVoiceCallInvite(kv, 'chat-b', params.voiceCallInviteToken), false);
  assert.equal(await platform.consumeVoiceCallInvite(kv, 'chat-a', 'forged'), false);
  assert.equal(await platform.consumeVoiceCallInvite(kv, 'chat-a', params.voiceCallInviteToken), true);
  assert.equal(await platform.consumeVoiceCallInvite(kv, 'chat-a', params.voiceCallInviteToken), false);
  state.publishFails = true;
  assert.deepEqual(await execute({ action: 'start' }), { ok: false, status: 'notification_failed' });
  state.background = false;
  assert.equal(platform.tryAcceptVoiceCallOnCurrentPage('chat-b'), false);
  assert.equal(platform.tryAcceptVoiceCallOnCurrentPage('chat-a'), true);
  assert.equal((await execute({ action: 'status' })).active, true);
});

test('graceful hang-up uses audio completion and clears old deadlines on redial', () => {
  const timers: { run: () => void; delay: number; cancelled: boolean }[] = [];
  const hungUp: number[] = [];
  const hangup = new VoiceCallHangup(
    (run, delay) => timers.push({ run, delay, cancelled: false }) - 1,
    id => { timers[id].cancelled = true; },
    generation => { hungUp.push(generation); },
  );
  hangup.request(1, 'cascaded');
  hangup.request(1, 'cascaded');
  assert.deepEqual(timers.map(timer => timer.delay), [9000]);
  hangup.playbackFinished(1, 0);
  timers[1].run();
  assert.deepEqual(hungUp, [1]);
  hangup.request(2, 'cascaded');
  hangup.playbackFinished(2, 800);
  hangup.clear();
  hangup.request(3, 'codex_realtime');
  assert.equal(timers[2].cancelled, true);
  assert.equal(timers[3].cancelled, true);
  timers[2].run();
  timers[3].run();
  hangup.playbackFinished(3, 1000);
  hangup.playbackResumed();
  assert.equal(timers[5].cancelled, true);
  assert.deepEqual(timers.map(timer => timer.delay), [9000, 0, 9000, 800, 5000, 1000]);
  timers[4].run();
  assert.deepEqual(hungUp, [1, 3]);
});

test('voice_call is resident in each profile, labeled in Chinese and excluded from speculation', () => {
  const { tool } = fixture();
  const instance = tool();
  for (const profile of ['minimal', 'web_read', 'workspace_read', 'coding', 'mobile_control', 'full'] as const) {
    assert.equal(filterToolProfile([instance], profile).tools[0], instance);
  }
  assert.equal(isResidentTool('voice_call', null), true);
  assert.equal(toolInvocationPolicy(instance, { action: 'start' }).speculativeEligible, false);
  assert.deepEqual(Array.from(instance.parameters()?.required ?? []), ['action']);
  assert.equal(toolStaticLabel('voice_call', { action: 'start' }), '发起语音通话');
  assert.equal(toolStaticLabel('voice_call', { action: 'end' }), '结束语音通话');
  assert.equal(toolStaticLabel('voice_call', { action: 'status' }), '查看通话状态');
  assert.match(buildCodexRealtimeInstructions('Amber'), /先简短自然道别.*立即发起 client 委派.*voice_call\(action="end"\)/);
});

test('send_to_chat is active only for the call owner and retains the epoch across tool rebuilds', async () => {
  const { platform, controller } = fixture();
  const tools = (id = 'chat-a'): AgentTool[] => platform.createVoiceChatTools(id, 'run');
  assert.equal(tools().length, 0);
  await controller.startCall();
  assert.equal(tools('chat-b').length, 0);
  const tool = tools()[0];
  assert.equal(tool.name, 'send_to_chat');
  assert.deepEqual(Array.from(tool.parameters()!.required!), ['content']);
  assert.equal(isResidentTool(tool.name, null), true);
  assert.equal(filterToolProfile([tool], 'minimal').tools[0], tool);
  assert.equal(toolInvocationPolicy(tool, {}).speculativeEligible, false);
  const visible = async (t: AgentTool) => {
    const [receipt] = await t.execute({ content: '资料' });
    assert.equal(receipt.type, 'text');
    return JSON.parse(receipt.text).visible;
  };
  assert.equal(await visible(tool), true);
  controller.requestHangUp(true);
  assert.equal(tools().length, 0);
  assert.equal(await visible(tool), false);
  await controller.startCall();
  assert.equal(await visible(tool), false);
  assert.equal(await visible(tools()[0]), true);
  assert.match(buildCodexRealtimeInstructions('Amber'), /client 委派主脑调用 send_to_chat.*visible=true/);
});
