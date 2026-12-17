import { wantAgent } from '@kit.AbilityKit';
import type { Want } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SEND_TO_CHAT_DESCRIPTION, inputStringValue, loadVoiceSettings, makeAgentTool, makeInputSchemaObj } from '@amber/chat-domain';
import type {
  AgentTool, InputSchemaObj, JsonObject, JsonValue, KeyValueStore, UIMessagePart, VoiceCallEngineMode,
} from '@amber/chat-domain';
import { getAppBundleName } from '../ProductIdentity.ets';
import { notificationIdFor } from '../NotificationNotifier.ets';
import { sharedKvMutex } from '../AtomicJsonFile.ets';
import { hasMicrophonePermission } from './HarmonySpeechRecognizer.ets';
import type { VoiceCallController } from './VoiceCallController.ets';

let activeCall: VoiceCallController | null = null;
let visibleCall: VoiceCallController | null = null;
let openCallConversation: ((conversationId: string) => void) | null = null;

export const bindVoiceCallRoute = (open: (conversationId: string) => void): void => {
  openCallConversation = open;
};

export const setVoiceCallPageVisible = (controller: VoiceCallController, visible: boolean): void => {
  if (visible) visibleCall = controller;
  else if (visibleCall === controller) visibleCall = null;
};

export const claimVoiceCall = (controller: VoiceCallController): boolean => {
  if (activeCall !== null && activeCall !== controller) return false;
  activeCall = controller;
  return true;
};

export const releaseVoiceCall = (controller: VoiceCallController): void => {
  if (activeCall === controller) activeCall = null;
};

export const voiceCallOwnedByAnotherPage = (controller: VoiceCallController): boolean =>
  activeCall !== null && activeCall !== controller;

export const activeVoiceCallFor = (conversationId: string): VoiceCallController | null =>
  activeCall !== null && activeCall.isCallActive() && activeCall.callConversationId() === conversationId
    ? activeCall : null;

const appIsForeground = (): boolean => AppStorage.get<boolean>('appBackgrounded') === false;

const existingCallStatus = (conversationId: string): string | null => {
  if (activeCall === null) return null;
  return activeCall.callConversationId() === conversationId ? 'already_active' : 'busy_in_other_conversation';
};

export const startVisibleVoiceCall = async (conversationId: string, allowPermissionPrompt: boolean = false): Promise<string> => {
  if (!appIsForeground() || visibleCall === null || !visibleCall.isShowingConversation(conversationId)) {
    return 'conversation_unavailable';
  }
  const existing: string | null = existingCallStatus(conversationId);
  if (existing !== null) return existing;
  if (!allowPermissionPrompt && !hasMicrophonePermission()) return 'permission_required';
  return await visibleCall.startCall() ? 'started' : 'start_failed';
};

export const tryAcceptVoiceCallOnCurrentPage = (conversationId: string): boolean => {
  const existing: string | null = existingCallStatus(conversationId);
  if (existing === 'already_active') return true;
  if (existing !== null || visibleCall?.isShowingConversation(conversationId) !== true) return false;
  startVisibleVoiceCall(conversationId, true).catch((error: Error): void => {
    hilog.warn(0x0001, 'Amber.VoiceCall', 'invite start failed: %{public}s', error.message);
  });
  return true;
};

const inviteKey = (conversationId: string): string => `voice_call_invite/${conversationId}`;
const inviteLifetimeMs: number = 10 * 60 * 1000;

// EntryAbility is exported. Only a locally issued, one-time notification token can auto-dial.
export const consumeVoiceCallInvite = (kv: KeyValueStore, conversationId: string, token: string): Promise<boolean> => {
  const key: string = inviteKey(conversationId);
  return sharedKvMutex.withLock(key, async (): Promise<boolean> => {
    const value: string = await kv.get(key) ?? '';
    const separator: number = value.indexOf(':');
    if (separator < 0 || value.substring(separator + 1) !== token) return false;
    await kv.delete(key);
    return Number(value.substring(0, separator)) > Date.now();
  });
};

const publishVoiceCallInvite = (kv: KeyValueStore, conversationId: string): Promise<string> => {
  const key: string = inviteKey(conversationId);
  return sharedKvMutex.withLock(key, async (): Promise<string> => {
    const existing: string | null = existingCallStatus(conversationId);
    if (existing !== null) return existing;
    const id: number = notificationIdFor(key);
    const token: string = util.generateRandomUUID(false);
    const want: Want = {
      bundleName: getAppBundleName(), abilityName: 'EntryAbility',
      parameters: { conversationId, autoDialVoiceCall: true, voiceCallInviteToken: token },
    };
    await kv.put(key, `${Date.now() + inviteLifetimeMs}:${token}`);
    try {
      const agent = await wantAgent.getWantAgent({
        wants: [want], actionType: wantAgent.OperationType.START_ABILITY, requestCode: id,
        actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG],
      });
      await notificationManager.publish({
        id, notificationSlotType: notificationManager.SlotType.SOCIAL_COMMUNICATION, wantAgent: agent,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: { title: 'Amber 邀请你语音通话', text: '点此接通' },
        },
      });
      return 'notification_sent';
    } catch (error) {
      await kv.delete(key);
      hilog.warn(0x0001, 'Amber.VoiceCall', 'invite publish failed: %{public}s', String(error));
      return 'notification_failed';
    }
  });
};

export const createVoiceChatTools = (conversationId: string, runId: string): AgentTool[] => {
  const owner: VoiceCallController | null = activeCall;
  if (owner === null || !owner.canSendToChat(conversationId)) return [];
  const epoch: number = owner.callGeneration();
  return [makeAgentTool({
    name: 'send_to_chat',
    description: SEND_TO_CHAT_DESCRIPTION,
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      content: { type: 'string', description: '要发到主对话流的完整内容，支持 Markdown、链接、代码、表格、清单等。' },
      title: { type: 'string', description: '简短标题' },
    }, ['content']),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const result: JsonObject = activeCall === owner
        ? await owner.sendToChat(conversationId, epoch, input, runId)
        : { ok: false, visible: false, status: 'not_in_call' };
      return [{ type: 'text', text: JSON.stringify(result), metadata: null }];
    },
  })];
};

export const createEntryVoiceCallTool = (conversationId: string, kv: KeyValueStore): AgentTool => {
  const owner: VoiceCallController | null = activeCall?.callConversationId() === conversationId ? activeCall : null;
  const generation: number = owner?.callGeneration() ?? -1;
  const status = async (): Promise<JsonObject> => {
    const selectedMode: VoiceCallEngineMode | null = await loadVoiceSettings(kv)
      .then((settings): VoiceCallEngineMode => settings.callEngineMode)
      .catch((): null => null);
    const current: VoiceCallController | null = activeCall?.callConversationId() === conversationId ? activeCall : null;
    const visible: VoiceCallController | null = activeCall === null && visibleCall?.isShowingConversation(conversationId)
      ? visibleCall : null;
    return {
      ok: true, active: current !== null, mode: current?.engineMode ?? selectedMode,
      state: current?.phase ?? visible?.phase ?? 'idle', conversation_id: current?.callConversationId() ?? null,
      app_foreground: appIsForeground(), microphone_permission: hasMicrophonePermission() ? 'granted' : 'denied',
    };
  };
  const start = async (): Promise<string> => {
    const existing: string | null = existingCallStatus(conversationId);
    if (existing !== null) return existing;
    if (!appIsForeground()) return publishVoiceCallInvite(kv, conversationId);
    if (!hasMicrophonePermission()) return 'permission_required';
    if (visibleCall?.isShowingConversation(conversationId) === true) return startVisibleVoiceCall(conversationId);
    if (openCallConversation === null) return 'conversation_unavailable';
    openCallConversation(conversationId);
    return 'opening_conversation';
  };
  const end = (immediate: boolean): string => {
    if (activeCall === null) return 'not_in_call';
    if (activeCall.callConversationId() !== conversationId) return 'busy_in_other_conversation';
    if (owner !== null && (owner !== activeCall || generation !== activeCall.callGeneration())) return 'not_in_call';
    return activeCall.requestHangUp(immediate);
  };
  return makeAgentTool({
    name: 'voice_call',
    description: '查看、发起或结束当前会话的 Amber 语音通话。仅在用户明确要求通话或明确同意语音联系时调用 start。'
      + '用户要求挂断时调用 end，默认等告别语播完；标准通话请在本轮输出简短自然的告别语，极速通话由语音侧道别。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      action: { type: 'string', enum: ['start', 'end', 'status'] },
      reason: { type: 'string' },
      immediate: { type: 'boolean', default: false, description: '仅用于 end。用户明确要求立即挂断时设为 true。' },
    }, ['action']),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const action: string | null = inputStringValue(input, 'action');
      let result: JsonObject;
      if (action === 'status') {
        result = await status();
      } else {
        let outcome: string = 'invalid_action';
        if (action === 'start') outcome = await start();
        if (action === 'end') outcome = end((input as JsonObject)['immediate'] === true);
        const ok: boolean = ['started', 'opening_conversation', 'already_active', 'notification_sent',
          'ended', 'ending', 'not_in_call'].includes(outcome);
        result = { ok, status: outcome };
      }
      return [{ type: 'text', text: JSON.stringify(result), metadata: null }];
    },
  });
};
