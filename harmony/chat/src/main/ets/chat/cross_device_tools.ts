// cross_device_tools.ts — 跨设备统一 Agent 工具集（严格对齐 2026-12-06 统一对话往返规格 §2）
// 工具：device_list / send_to_device / device_send_file / device_screen_snapshot / device_screen_record / device_call / delegate_to(cloud)
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { AbortSignalLike } from '@amber/deepread-domain';
import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart, UIMessagePartCrossDeviceCard } from './message.ts';
import type { DeviceCapabilitiesSnapshot, DeviceToolSpec } from './device_tool_mailbox.ts';
import { deviceCloudRoute } from './peer_direct.ts';
import { formatOnlineDeviceToolSpecsForPrompt } from './device_tool_mailbox.ts';
import type { CrossDeviceCallResponse } from './cross_device_contract.ts';
import { humanCapabilityLabel } from './cross_device_contract.ts';
import type { CrossDeviceCardAttachment, OrchestrationStep } from './cross_device_card.ts';
import {
  makeFileCrossDeviceCard,
  makeOrchestrationCrossDeviceCard,
  makeScreenCrossDeviceCard,
  upsertOrchestrationStep,
  readDeviceCallResult,
} from './cross_device_card.ts';
import type { HandoffKind } from './conversation_handoff.ts';
import { newId } from './ids.ts';
import type { DeviceCallScreenshot } from './screen_capture.ts';
import { makeProcessScreenshot, readDeviceCallScreenshot } from './screen_capture.ts';
import { enhanceCrossDeviceScreenCallArgs } from './screen_fast_path.ts';

export interface CrossDeviceScreenSnapshotOutcome {
  ok: boolean;
  deviceId: string;
  deviceName: string;
  imageUrl?: string;
  relayId?: string;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceScreenRecordOutcome {
  ok: boolean;
  callId?: string;
  deviceId: string;
  deviceName: string;
  relayId?: string;
  localPath?: string;
  videoRef?: string;
  posterRef?: string;
  durationMs: number;
  sizeBytes: number;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceSendFileOutcome {
  ok: boolean;
  relayId: string;
  name: string;
  mimeType: string;
  sizeBytes: number;
  localPath?: string;
  targetDeviceName?: string;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceHandoffOutcome {
  ok: boolean;
  handoffId: string;
  title: string;
  summary: string;
  messageCount: number;
  sourceConversationId: string;
  targetDeviceName?: string;
  pendingTask?: string;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceSendToDeviceInput {
  deviceId: string;
  deviceName: string;
  message: string;
  includeContext: boolean;
  attachmentIds: string[];
  authorization?: CrossDeviceOutboundAuthorization;
}

export interface CrossDeviceSendToDeviceOutcome {
  ok: boolean;
  roundtripId: string;
  handoffId: string;
  targetDeviceId: string;
  targetDeviceName: string;
  awaitingReply: boolean;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceDelegateOutcome {
  cardId?: string;
  persisted?: boolean;
  ok: boolean;
  target: 'mac' | 'cloud';
  targetLabel: string;
  title: string;
  summary: string;
  detailText: string;
  status: 'done' | 'running' | 'failed';
  attachments?: CrossDeviceCardAttachment[];
  sourceDeviceId?: string;
  sourceDeviceName?: string;
  errorCode?: string;
  message?: string;
}

export interface CrossDeviceRelayReceiveOutcome {
  ok: boolean;
  relayId: string;
  kind: 'clipboard' | 'image' | 'file';
  name: string;
  mimeType: string;
  sizeBytes: number;
  sourceDeviceId: string;
  sourceDeviceName: string;
  text?: string;
  imageUrl?: string;
  toolScreenshot?: boolean;
  localPath?: string;
  summary: string;
  errorCode?: string;
  message?: string;
}

export type CrossDeviceOutboundAction =
  | 'cross_device_send'
  | 'handoff_continue'
  | 'handoff_return_result'
  | 'delegate'
  | 'device_task';
export type CrossDeviceOutboundScope =
  | 'cross_device_send'
  | 'conversation_history_and_attachments'
  | 'return_result_to_origin'
  | 'delegate_task_body';

export interface CrossDeviceOutboundAuthorization {
  action: CrossDeviceOutboundAction;
  conversationId?: string;
  target?: string;
  scope: CrossDeviceOutboundScope;
  targetConversationId?: string;
}

export const makeSendToDeviceOutboundAuthorization = (
  conversationId?: string,
  targetDeviceId?: string,
): CrossDeviceOutboundAuthorization => {
  const auth: CrossDeviceOutboundAuthorization = {
    action: 'cross_device_send',
    scope: 'cross_device_send',
  };
  const convClean: string = (conversationId ?? '').trim();
  if (convClean.length > 0) auth.conversationId = convClean;
  const targetClean: string = (targetDeviceId ?? '').trim();
  if (targetClean.length > 0) auth.target = targetClean;
  return auth;
};

export const makeUserHandoffOutboundAuthorization = (
  conversationId?: string,
  targetDeviceId?: string,
  kind: HandoffKind = 'continue',
  targetConversationId?: string,
): CrossDeviceOutboundAuthorization => {
  const isReturn: boolean = kind === 'return_result';
  const auth: CrossDeviceOutboundAuthorization = {
    action: isReturn ? 'handoff_return_result' : 'handoff_continue',
    scope: isReturn ? 'return_result_to_origin' : 'conversation_history_and_attachments',
  };
  const convClean: string = (conversationId ?? '').trim();
  if (convClean.length > 0) auth.conversationId = convClean;
  const targetClean: string = (targetDeviceId ?? '').trim();
  if (targetClean.length > 0) auth.target = targetClean;
  const targetConvClean: string = (targetConversationId ?? '').trim();
  if (targetConvClean.length > 0) auth.targetConversationId = targetConvClean;
  return auth;
};

export const makeDelegateOutboundAuthorization = (
  target: 'mac' | 'cloud',
  conversationId?: string,
): CrossDeviceOutboundAuthorization => {
  const auth: CrossDeviceOutboundAuthorization = {
    action: 'delegate',
    target,
    scope: 'delegate_task_body',
  };
  const convClean: string = (conversationId ?? '').trim();
  if (convClean.length > 0) auth.conversationId = convClean;
  return auth;
};

export const buildCrossDeviceOutboundAuthorizationFromTool = (
  toolName: string,
  input: JsonValue,
  conversationId?: string,
): CrossDeviceOutboundAuthorization | null => {
  if (!conversationId?.trim()) return null;
  const obj: JsonObject = asInputObject(input);
  if (toolName === 'send_to_device') {
    return makeSendToDeviceOutboundAuthorization(
      conversationId,
      readStringArg(obj, 'deviceId') ?? undefined,
    );
  }
  if (toolName === 'device_call' && readStringArg(obj, 'tool') === 'mac_run_task') {
    const deviceId = readStringArg(obj, 'deviceId');
    if (deviceId === null) return null;
    return { action: 'device_task', scope: 'delegate_task_body', target: deviceId, conversationId };
  }
  if (toolName === 'handoff_to_device') {
    const kindRaw: string | null = readStringArg(obj, 'kind');
    const kind: HandoffKind = kindRaw === 'return_result' ? 'return_result' : 'continue';
    return makeUserHandoffOutboundAuthorization(
      conversationId,
      readStringArg(obj, 'deviceId') ?? undefined,
      kind,
      readStringArg(obj, 'targetConversationId') ?? undefined,
    );
  }
  if (toolName === 'delegate_to') {
    const targetRaw: string | null = readStringArg(obj, 'target');
    if (targetRaw !== 'cloud') return null;
    return makeDelegateOutboundAuthorization(targetRaw, conversationId);
  }
  return null;
};

export const matchesCrossDeviceOutboundAuthorization = (
  auth: CrossDeviceOutboundAuthorization | null | undefined,
  expectedAction: CrossDeviceOutboundAction,
  expectedScope: CrossDeviceOutboundScope,
  expectedConversationId?: string,
  expectedTarget?: string,
  expectedTargetConversationId?: string,
): boolean => {
  if (auth === null || auth === undefined) return false;
  if (auth.action !== expectedAction || auth.scope !== expectedScope) return false;
  const normExpectedConv: string = (expectedConversationId ?? '').trim();
  const normAuthConv: string = (auth.conversationId ?? '').trim();
  if (normExpectedConv.length === 0 || normAuthConv !== normExpectedConv) return false;
  const target = (expectedTarget ?? '').trim();
  const targetConversation = (expectedTargetConversationId ?? '').trim();
  if (expectedAction === 'handoff_return_result') {
    // The entry runtime resolves omitted return arguments from the stored origin.
    return (auth.target === undefined || auth.target === target)
      && (auth.targetConversationId === undefined || auth.targetConversationId === targetConversation);
  }
  return (auth.target ?? '') === target && (auth.targetConversationId ?? '') === targetConversation;
};

export const describeCrossDeviceOutboundConfirmation = (
  toolName: string,
  inputTextOrJson: string | JsonValue,
): string | null => {
  let parsed: JsonValue = {};
  if (typeof inputTextOrJson === 'string') {
    try {
      parsed = JSON.parse(inputTextOrJson.trim().length > 0 ? inputTextOrJson : '{}') as JsonValue;
    } catch (_e) {
      parsed = {};
    }
  } else {
    parsed = inputTextOrJson;
  }
  const obj: JsonObject = asInputObject(parsed);
  if (toolName === 'send_to_device') {
    const target: string = readStringArg(obj, 'deviceId') ?? '已配对设备';
    const includeCtx: boolean = obj['includeContext'] === true || obj['includeContext'] === 'true';
    const scopeText: string = includeCtx ? '本次消息与当前对话精简背景' : '仅发送本次指定消息（不带历史记录）';
    return `目标：${target} · 范围：${scopeText}`;
  }
  if (toolName === 'device_call' && readStringArg(obj, 'tool') === 'mac_run_task') {
    return `目标：${readStringArg(obj, 'deviceId') ?? ''} · 范围：本次 Mac 任务的参数`;
  }
  if (toolName === 'handoff_to_device') {
    const kindRaw: string | null = readStringArg(obj, 'kind');
    if (kindRaw === 'return_result') {
      return '目标：原发起设备与原会话 · 范围：仅回传最近的助手答复及其产出文件，或本次结果摘要';
    }
    const target: string = readStringArg(obj, 'deviceId') ?? '任意其他已配对设备';
    return `目标：${target} · 范围：上传本会话最近最多 30 条消息与附件`;
  }
  if (toolName === 'delegate_to') {
    const targetRaw: string | null = readStringArg(obj, 'target');
    const label: string = targetRaw === 'mac' ? 'Mac' : (targetRaw === 'cloud' ? 'Amber 云端' : '远端设备');
    return `目标：${label} · 范围：仅发送本次委派的任务正文（不含完整本地历史）`;
  }
  return null;
};

export interface CrossDeviceToolPort {
  isCloudPaired: () => Promise<boolean>;
  isSlotPaired: (target: 'mac' | 'cloud') => Promise<boolean>;
  selfDeviceId: () => Promise<string>;
  selfDeviceName: () => Promise<string>;
  listDevices: () => Promise<DeviceCapabilitiesSnapshot[]>;
  callDevice: (
    deviceId: string,
    tool: string,
    args: JsonObject,
    waitSeconds?: number,
    orchestrationCardId?: string,
    onPending?: (response: CrossDeviceCallResponse) => Promise<void>,
    authorizedTarget?: DeviceCapabilitiesSnapshot,
  ) => Promise<CrossDeviceCallResponse>;
  captureDeviceScreen: (deviceId: string) => Promise<CrossDeviceScreenSnapshotOutcome>;
  loadDeviceCallScreenshot?: (deviceId: string, screenshot: DeviceCallScreenshot) => Promise<string | null>;
  recordDeviceScreen?: (deviceId: string, seconds: number) => Promise<CrossDeviceScreenRecordOutcome>;
  sendFileToDevice: (
    deviceId: string,
    path?: string,
    attachmentId?: string,
  ) => Promise<CrossDeviceSendFileOutcome>;
  sendToDevice?: (
    req: CrossDeviceSendToDeviceInput,
  ) => Promise<CrossDeviceSendToDeviceOutcome>;
  handoffConversation?: (
    deviceId?: string,
    pendingTask?: string,
    kind?: HandoffKind,
    authorization?: CrossDeviceOutboundAuthorization,
  ) => Promise<CrossDeviceHandoffOutcome>;
  delegateTask: (
    target: 'mac' | 'cloud',
    task: string,
    authorization?: CrossDeviceOutboundAuthorization,
  ) => Promise<CrossDeviceDelegateOutcome>;
  receiveRelayItem?: (relayId: string) => Promise<CrossDeviceRelayReceiveOutcome>;
  persistCardToConversation?: (
    card: UIMessagePartCrossDeviceCard,
    modelId?: string | null,
  ) => Promise<void>;
  cachedOnlineDevices?: () => DeviceCapabilitiesSnapshot[];
}

const asInputObject = (input: JsonValue): JsonObject => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return {};
  return input as JsonObject;
};

const readStringArg = (obj: JsonObject, key: string): string | null => {
  const raw: JsonValue | undefined = obj[key];
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
};

const readObjectArg = (obj: JsonObject, key: string): JsonObject => {
  const raw: JsonValue | undefined = obj[key];
  if (typeof raw === 'object' && raw !== null && !Array.isArray(raw)) {
    return raw as JsonObject;
  }
  return {};
};

const readStringArrayArg = (obj: JsonObject, key: string, maxItems: number): string[] => {
  const raw: JsonValue | undefined = obj[key];
  if (!Array.isArray(raw)) return [];
  const out: string[] = [];
  for (let i: number = 0; i < raw.length && out.length < maxItems; i++) {
    const entry: JsonValue = raw[i];
    if (typeof entry !== 'string') continue;
    const trimmed: string = entry.trim();
    if (trimmed.length > 0 && out.indexOf(trimmed) < 0) out.push(trimmed);
  }
  return out;
};

const textPart = (payload: JsonValue): UIMessagePart => ({
  type: 'text',
  text: JSON.stringify(payload),
  metadata: null,
});

const errorTextPart = (code: string, message: string): UIMessagePart =>
  textPart({ ok: false, error: { code, message } });

const deviceCallErrorPart = (code: string, message: string): UIMessagePart =>
  textPart({ callId: '', status: 'failed', result: null, error: { code, message } });

interface StatusCodeErrorLike {
  statusCode?: number;
}

const isNotFoundError = (err: Error): boolean => {
  const candidate: StatusCodeErrorLike = err as StatusCodeErrorLike;
  return candidate.statusCode === 404 || candidate.statusCode === 405 || candidate.statusCode === 501;
};

const extractRelayIdFromResult = (result: JsonValue | null): string | null => {
  if (typeof result !== 'object' || result === null || Array.isArray(result)) return null;
  const obj: JsonObject = result as JsonObject;
  const raw: JsonValue | undefined = obj['relayId'];
  if (typeof raw === 'string' && raw.trim().length > 0) return raw.trim();
  return null;
};

const withoutScreenshotBytes = (result: JsonValue | null): JsonValue | null => {
  if (result === null || typeof result !== 'object' || Array.isArray(result)) return result;
  const safe: JsonObject = {};
  for (const key of Object.keys(result)) {
    if (key === 'dataBase64' || key === 'thumbnailBase64') continue;
    safe[key] = key === 'screenshot' ? withoutScreenshotBytes(result[key] ?? null) : result[key];
  }
  return safe;
};

const summarizeCallResult = (resp: CrossDeviceCallResponse): string | null => {
  if (resp.error !== null) return resp.error.message;
  if (resp.result === null) return resp.status === 'completed' ? '已完成' : null;
  if (typeof resp.result === 'string') {
    const clean: string = resp.result.trim();
    return clean.length > 100 ? `${clean.substring(0, 99)}…` : clean;
  }
  if (typeof resp.result === 'object' && !Array.isArray(resp.result)) {
    const obj: JsonObject = resp.result as JsonObject;
    const summaryRaw: JsonValue | undefined = obj['summary'] ?? obj['message'] ?? obj['text'];
    if (typeof summaryRaw === 'string' && summaryRaw.trim().length > 0) {
      const clean: string = summaryRaw.trim();
      return clean.length > 100 ? `${clean.substring(0, 99)}…` : clean;
    }
  }
  return '已完成';
};

const serializeToolSpecs = (specs: DeviceToolSpec[]): JsonValue[] => {
  const out: JsonValue[] = [];
  for (let i: number = 0; i < specs.length; i++) {
    const s: DeviceToolSpec = specs[i];
    out.push({
      name: s.name,
      description: s.description,
      parameters: s.parameters,
    });
  }
  return out;
};

export const createCrossDeviceTools = (
  port: CrossDeviceToolPort,
  initialOnlineDevices: ReadonlyArray<DeviceCapabilitiesSnapshot> = [],
  conversationId?: string,
): AgentTool[] => {
  let latestDevices: DeviceCapabilitiesSnapshot[] = initialOnlineDevices.length > 0
    ? initialOnlineDevices.slice()
    : (port.cachedOnlineDevices !== undefined ? port.cachedOnlineDevices().slice() : []);
  let activeOrchestrationCard: UIMessagePartCrossDeviceCard | null = null;
  let pendingFirstStep: OrchestrationStep | null = null;
  let orchestrationStepSeq: number = 0;

  const resolveDeviceName = (deviceId: string): string => {
    const found: DeviceCapabilitiesSnapshot | undefined = latestDevices.find(
      (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === deviceId,
    );
    return found !== undefined ? found.deviceName : deviceId;
  };
  const canOffer = (device: DeviceCapabilitiesSnapshot, name: string): boolean => {
    if (name === 'mac_run_task') return false;
    if (name !== 'device_wake') return true;
    return device.platform === 'android' && device.tools.includes(name) && device.consent?.['remoteWake'] === true
      && deviceCloudRoute(device) !== 'offline';
  };

  // 1. device_list — 无需审批
  const deviceListTool: AgentTool = makeAgentTool({
    name: 'device_list',
    description: '列出当前账号下已配对的跨设备列表、在线状态、最近活跃时间和各自开放的能力（含 toolSpecs）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({}, []),
    execute: async (_input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '跨设备协作需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      try {
        const snapshots: DeviceCapabilitiesSnapshot[] = await port.listDevices();
        latestDevices = snapshots.slice();
        const rows: JsonValue[] = snapshots.map((d: DeviceCapabilitiesSnapshot): JsonObject => {
          const row: JsonObject = {
            deviceId: d.deviceId,
            name: d.deviceName,
            platform: d.platform,
            online: d.online === true,
            lastActiveAt: d.lastSeenAtMs ?? 0,
            pushReachable: d.pushReachable === true,
            route: deviceCloudRoute(d),
            capabilities: d.tools.filter((tool: string) => canOffer(d, tool)),
          };
          if (d.toolSpecs !== undefined && d.toolSpecs.length > 0) {
            row['toolSpecs'] = serializeToolSpecs(d.toolSpecs.filter((spec: DeviceToolSpec): boolean =>
              canOffer(d, spec.name)));
          }
          return row;
        });
        return [textPart(rows)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (isNotFoundError(err)) {
          return [textPart([])];
        }
        return [errorTextPart('device_list_failed', err.message || '获取在线设备列表失败')];
      }
    },
  });

  // 2. device_call — 仅用于调用目标设备声明的确定性底层能力
  const specsSuffix: string = formatOnlineDeviceToolSpecsForPrompt(latestDevices.map(
    (device: DeviceCapabilitiesSnapshot): DeviceCapabilitiesSnapshot => ({
      ...device,
      toolSpecs: device.toolSpecs?.filter((spec: DeviceToolSpec): boolean => canOffer(device, spec.name)),
    }),
  ));
  const deviceCallTool: AgentTool = makeAgentTool({
    name: 'device_call',
    description: `仅用于调用目标设备已声明的确定性底层能力（如设备状态、读写剪贴板、Android 虚拟屏等）。仅对已开启远程唤醒的 Android 使用 device_wake，参数 bringToForeground 可选，不能绕过安全锁。给对方发消息、让对方思考回答或办事必须使用 send_to_device。连续多步调用跨设备能力时会自动在当前对话原地更新跨设备编排卡片。${specsSuffix}`,
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId（来自 device_list）' },
      tool: { type: 'string', description: '目标设备 capabilities 中已声明的工具名' },
      arguments: { type: 'object', description: '传给目标工具的参数对象' },
      orchestrationId: { type: 'string', description: '可选：多步跨设备编排卡片 ID，传入同一 ID 原地更新同一张卡片' },
      taskTitle: { type: 'string', description: '可选：本次跨设备编排任务的标题' },
      stepTitle: { type: 'string', description: '可选：当前这一步的人类可读步骤名称' },
    }, ['deviceId', 'tool', 'arguments']),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [deviceCallErrorPart('cloud_not_paired', '需要先在「设置 › Amber 多终端 › 云端」连接云端，才能调用其他设备。')];
      }
      const obj: JsonObject = asInputObject(input);
      const deviceId: string | null = readStringArg(obj, 'deviceId');
      const toolName: string | null = readStringArg(obj, 'tool');
      if (deviceId === null || toolName === null) {
        return [deviceCallErrorPart('invalid_request', '请指定目标设备和要调用的能力。')];
      }
      if (toolName === 'mac_run_task') {
        return [deviceCallErrorPart('unsupported', '给 Mac 发消息或交代事情，请使用跨端发消息。')];
      }
      const rawArgs: JsonObject = readObjectArg(obj, 'arguments');
      let authorizedTarget: DeviceCapabilitiesSnapshot | undefined;
      if (toolName === 'device_wake') {
        const inputArgs = obj['arguments'];
        if (inputArgs === null || typeof inputArgs !== 'object' || Array.isArray(inputArgs) ||
          Object.keys(rawArgs).some((key: string) => key !== 'bringToForeground' || typeof rawArgs[key] !== 'boolean')) {
          return [deviceCallErrorPart('invalid_request', '唤醒只接受可选的布尔参数 bringToForeground。')];
        }
        try {
          const selfId = await port.selfDeviceId();
          const fresh = await port.listDevices();
          const matches = fresh.filter((d: DeviceCapabilitiesSnapshot) => d.deviceId === deviceId);
          if (!selfId.trim() || deviceId === selfId || matches.length !== 1 || matches[0].platform !== 'android') {
            return [deviceCallErrorPart('unknown_target_device', '请指定另一台已配对的 Android 设备。')];
          }
          if (deviceCloudRoute(matches[0]) === 'offline') {
            return [deviceCallErrorPart('device_offline', '目标设备当前离线。')];
          }
          if (!canOffer(matches[0], toolName)) {
            return [deviceCallErrorPart('device_denied', '对方没有开放远程唤醒。')];
          }
          latestDevices = fresh;
          authorizedTarget = matches[0];
        } catch (_e) {
          return [deviceCallErrorPart('device_list_failed', '暂时无法核对目标设备的唤醒授权。')];
        }
      }
      const args: JsonObject = enhanceCrossDeviceScreenCallArgs(toolName, rawArgs);
      const orchestrationId: string | null = readStringArg(obj, 'orchestrationId');
      const taskTitle: string | null = readStringArg(obj, 'taskTitle');
      const stepTitleArg: string | null = readStringArg(obj, 'stepTitle');
      const targetDeviceName: string = resolveDeviceName(deviceId);
      const stepTitle: string = stepTitleArg ?? `${targetDeviceName} · ${humanCapabilityLabel(toolName)}`;
      const explicitOrch: boolean = orchestrationId !== null || taskTitle !== null || stepTitleArg !== null;
      orchestrationStepSeq += 1;
      const stepId: string = `s${orchestrationStepSeq}`;
      const runningStep: OrchestrationStep = {
        stepId,
        title: stepTitle,
        targetDeviceId: deviceId,
        targetDeviceName,
        tool: toolName,
        status: 'running',
        callId: null,
        outputSummary: null,
        relayId: null,
      };

      const shouldTrackOrchestration: boolean = explicitOrch
        || activeOrchestrationCard !== null
        || pendingFirstStep !== null;

      if (shouldTrackOrchestration) {
        const selfId: string = await port.selfDeviceId();
        const selfName: string = await port.selfDeviceName();
        if (activeOrchestrationCard === null
          || (orchestrationId !== null && activeOrchestrationCard.cardId !== orchestrationId)) {
          const initialSteps: OrchestrationStep[] = pendingFirstStep !== null
            ? [pendingFirstStep, runningStep]
            : [runningStep];
          pendingFirstStep = null;
          activeOrchestrationCard = makeOrchestrationCrossDeviceCard({
            cardId: orchestrationId ?? `orch_${newId().substring(0, 12)}`,
            sourceDeviceId: selfId,
            sourceDeviceName: selfName || '本机',
            title: taskTitle ?? '跨设备多步任务',
            status: 'running',
            currentStepIndex: initialSteps.length - 1,
            steps: initialSteps,
          });
        } else {
          activeOrchestrationCard = upsertOrchestrationStep(activeOrchestrationCard, runningStep, 'running');
        }
        if (port.persistCardToConversation !== undefined) {
          await port.persistCardToConversation(activeOrchestrationCard, null).catch((): void => {});
        }
      }

      try {
        const onPending = async (pending: CrossDeviceCallResponse): Promise<void> => {
          if (activeOrchestrationCard === null) return;
          runningStep.callId = pending.callId;
          if (toolName === 'screen.record') runningStep.status = 'waiting_approval';
          activeOrchestrationCard = upsertOrchestrationStep(activeOrchestrationCard, runningStep);
          await port.persistCardToConversation?.(activeOrchestrationCard, null);
        };
        const resp: CrossDeviceCallResponse = await port.callDevice(
          deviceId, toolName, args, 25, activeOrchestrationCard?.cardId, onPending, authorizedTarget);
        const doneStep: OrchestrationStep = {
          stepId,
          title: stepTitle,
          targetDeviceId: deviceId,
          targetDeviceName,
          tool: toolName,
          status: resp.status === 'completed' ? 'done' : (resp.status === 'failed' ? 'failed' : runningStep.status),
          callId: resp.callId.length > 0 ? resp.callId : null,
          outputSummary: summarizeCallResult(resp),
          relayId: extractRelayIdFromResult(resp.result),
        };
        if (activeOrchestrationCard !== null) {
          const result = resp.status === 'completed' ? readDeviceCallResult(resp.result) : undefined;
          activeOrchestrationCard = upsertOrchestrationStep(activeOrchestrationCard, doneStep, undefined, result);
          if (port.persistCardToConversation !== undefined) {
            await port.persistCardToConversation(activeOrchestrationCard, null).catch((): void => {});
          }
        } else {
          pendingFirstStep = doneStep;
        }
        const screenshot: DeviceCallScreenshot | null = resp.status === 'completed'
          ? readDeviceCallScreenshot(toolName, resp.result) : null;
        const imageUrl: string | null = screenshot !== null
          ? await port.loadDeviceCallScreenshot?.(deviceId, screenshot).catch((): null => null) ?? null : null;
        const out: JsonObject = {
          callId: resp.callId,
          status: resp.status,
          result: imageUrl !== null ? withoutScreenshotBytes(resp.result) : resp.result,
          error: resp.error !== null ? { code: resp.error.code, message: resp.error.message } : null,
        };
        if (activeOrchestrationCard !== null) {
          out['orchestrationCardId'] = activeOrchestrationCard.cardId;
        }
        return imageUrl !== null && screenshot !== null
          ? [textPart(out), makeProcessScreenshot(imageUrl, screenshot.relayId)] : [textPart(out)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        const failedStep: OrchestrationStep = {
          stepId,
          title: stepTitle,
          targetDeviceId: deviceId,
          targetDeviceName,
          tool: toolName,
          status: 'failed',
          callId: null,
          outputSummary: '远程设备调用失败，请检查连接后重试。',
          relayId: null,
        };
        if (activeOrchestrationCard !== null) {
          activeOrchestrationCard = upsertOrchestrationStep(activeOrchestrationCard, failedStep, 'failed');
          if (port.persistCardToConversation !== undefined) {
            await port.persistCardToConversation(activeOrchestrationCard, null).catch((): void => {});
          }
        }
        if (isNotFoundError(err)) {
          return [textPart({
            callId: '',
            status: 'failed',
            result: null,
            error: { code: 'unsupported', message: '当前云端版本暂不支持远程调用其他设备。' },
          })];
        }
        return [textPart({
          callId: '',
          status: 'failed',
          result: null,
          error: { code: 'call_failed', message: err.message || '远程设备调用失败' },
        })];
      }
    },
  });

  // 3. device_screen_snapshot — 需要审批，单次授权
  const deviceScreenSnapshotTool: AgentTool = makeAgentTool({
    name: 'device_screen_snapshot',
    description: '获取另一台在线设备的屏幕画面（需目标设备声明 screen.snapshot 能力）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId；留空时表示看本机虚拟屏（鸿蒙端无本机虚拟屏，请指定目标 deviceId）' },
    }, []),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asInputObject(input);
      const deviceId: string = readStringArg(obj, 'deviceId') ?? '';
      if (deviceId.length === 0) {
        return [errorTextPart(
          'local_virtual_screen_unsupported',
          '当前鸿蒙设备没有本机虚拟屏；请先调用 device_list 获取支持看屏的设备，再传入 deviceId。',
        )];
      }
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '查看其他设备屏幕需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      try {
        const outcome: CrossDeviceScreenSnapshotOutcome = await port.captureDeviceScreen(deviceId);
        if (!outcome.ok || outcome.imageUrl === undefined || outcome.imageUrl.trim().length === 0) {
          return [errorTextPart(
            outcome.errorCode ?? 'screen_peek_failed',
            outcome.message ?? '暂时无法获取该设备的屏幕画面。',
          )];
        }
        const summaryJson: JsonObject = {
          ok: true,
          deviceId: outcome.deviceId || deviceId,
          deviceName: outcome.deviceName || '远端设备',
          imageRef: outcome.imageUrl,
        };
        if (outcome.relayId !== undefined && outcome.relayId.length > 0) {
          summaryJson['relayId'] = outcome.relayId;
        }
        return [makeProcessScreenshot(outcome.imageUrl, outcome.relayId), textPart(summaryJson)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('screen_peek_failed', err.message || '获取远程屏幕画面失败')];
      }
    },
  });

  // 3b. device_screen_record (F-lite) — 需要审批，单次授权；鸿蒙不做本机录屏，委托其他设备录屏并插入视频卡片
  const deviceScreenRecordTool: AgentTool = makeAgentTool({
    name: 'device_screen_record',
    description: '让另一台支持录屏的在线设备（如 Android 虚拟屏或 Mac，需声明 screen.record）录制短视频（1-30 秒，默认 10 秒），返回视频并在对话中插入视频卡片。鸿蒙端不提供本机录屏，请指定目标 deviceId。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId（为空表示本机，但鸿蒙端不支持本机录屏）' },
      seconds: { type: 'number', description: '录制时长（秒），范围 1–30，默认 10' },
    }, []),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asInputObject(input);
      const deviceId: string = readStringArg(obj, 'deviceId') ?? '';
      if (deviceId.length === 0) {
        return [errorTextPart(
          'local_screen_record_unsupported',
          '当前鸿蒙设备不提供本机录屏；请先调用 device_list 选择支持 screen.record 的 Android 或 Mac 设备，再传入 deviceId。',
        )];
      }
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '远程录制屏幕需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      if (port.recordDeviceScreen === undefined) {
        return [errorTextPart('unsupported', '当前环境暂不支持远程录制屏幕。')];
      }
      const rawSeconds: JsonValue | undefined = obj['seconds'];
      const seconds: number = typeof rawSeconds === 'number' && Number.isFinite(rawSeconds)
        ? Math.max(1, Math.min(30, Math.round(rawSeconds)))
        : 10;
      try {
        const outcome: CrossDeviceScreenRecordOutcome = await port.recordDeviceScreen(deviceId, seconds);
        if (!outcome.ok) {
          return [errorTextPart(
            outcome.errorCode ?? 'screen_record_failed',
            outcome.message ?? '暂时无法录制该设备的屏幕。',
          )];
        }
        if (outcome.callId !== undefined) {
          return [textPart({ callId: outcome.callId, status: 'pending', message: outcome.message ?? '等待确认' })];
        }
        const videoRef: string = (outcome.videoRef ?? outcome.localPath ?? outcome.relayId ?? '').trim();
        const card: UIMessagePartCrossDeviceCard = makeScreenCrossDeviceCard({
          cardId: `screen-rec-${newId()}`,
          sourceDeviceId: outcome.deviceId || deviceId,
          sourceDeviceName: outcome.deviceName || '远端设备',
          title: `${outcome.deviceName || '远端设备'} 屏幕录制`,
          status: 'done',
          videoRef: videoRef.length > 0 ? videoRef : undefined,
          durationMs: outcome.durationMs,
          posterRef: outcome.posterRef,
          targetDeviceId: outcome.deviceId || deviceId,
          targetDeviceName: outcome.deviceName || '远端设备',
        });
        const outJson: JsonObject = {
          durationMs: outcome.durationMs,
          sizeBytes: outcome.sizeBytes,
          cardId: card.cardId,
        };
        if (outcome.relayId !== undefined && outcome.relayId.length > 0) {
          outJson['relayId'] = outcome.relayId;
        }
        if (outcome.localPath !== undefined && outcome.localPath.length > 0) {
          outJson['localPath'] = outcome.localPath;
        }
        if (outcome.posterRef !== undefined && outcome.posterRef.length > 0) {
          outJson['posterRef'] = outcome.posterRef;
        }
        return [card, textPart(outJson)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (isNotFoundError(err)) {
          return [errorTextPart('unsupported', '当前云端或目标设备暂不支持录制屏幕。')];
        }
        return [errorTextPart('screen_record_failed', err.message || '远程录制屏幕失败')];
      }
    },
  });

  // 4. device_send_file — 需要审批
  const executeSendFile = async (input: JsonValue): Promise<UIMessagePart[]> => {
    if (!(await port.isCloudPaired())) {
      return [errorTextPart('cloud_not_paired', '跨设备发文件需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
    }
    const obj: JsonObject = asInputObject(input);
    const deviceId: string | null = readStringArg(obj, 'deviceId') ?? readStringArg(obj, 'target_device_id');
    const filePath: string | undefined = readStringArg(obj, 'path') ?? undefined;
    const attachmentId: string | undefined = readStringArg(obj, 'attachmentId') ?? undefined;
    if (deviceId === null) {
      return [errorTextPart('invalid_request', '请提供接收文件的目标 deviceId。')];
    }
    if (filePath === undefined && attachmentId === undefined) {
      return [errorTextPart('invalid_request', '请提供要发送的文件 path 或 attachmentId。')];
    }
    try {
      const outcome: CrossDeviceSendFileOutcome = await port.sendFileToDevice(deviceId, filePath, attachmentId);
      if (!outcome.ok || outcome.relayId.length === 0) {
        return [errorTextPart(outcome.errorCode ?? 'send_file_failed', outcome.message ?? '发送文件失败')];
      }
      const selfId: string = await port.selfDeviceId();
      const selfName: string = await port.selfDeviceName();
      const card: UIMessagePartCrossDeviceCard = makeFileCrossDeviceCard({
        cardId: `file-${outcome.relayId}`,
        sourceDeviceId: selfId,
        sourceDeviceName: selfName || '本机',
        title: outcome.name,
        status: 'done',
        name: outcome.name,
        mimeType: outcome.mimeType,
        sizeBytes: outcome.sizeBytes,
        relayId: outcome.relayId,
        localPath: outcome.localPath,
        direction: 'out',
      });
      return [card, textPart({ relayId: outcome.relayId })];
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      return [errorTextPart('send_file_failed', err.message || '跨设备发送文件失败')];
    }
  };

  const deviceSendFileTool: AgentTool = makeAgentTool({
    name: 'device_send_file',
    description: '仅用于跨端发送工作区文件或当前对话图片/文件本身（不带对话回复预期）；给对方发文字消息、提问或交代事情必须使用 send_to_device。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId' },
      path: { type: 'string', description: '工作区内的相对路径或本机文件路径（与 attachmentId 二选一）' },
      attachmentId: { type: 'string', description: '当前对话附件 ID（与 path 二选一）' },
    }, ['deviceId']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: executeSendFile,
  });

  // 5. send_to_device — 2026-12-06 唯一跨端发消息/对话往返主工具（需宿主出端授权 H-01，完全托管发往已配对设备自动放行）
  const sendToDeviceTool: AgentTool = makeAgentTool({
    name: 'send_to_device',
    description: '向另一台已配对设备（iPhone / 小米 / Mac / 鸿蒙等）发送消息、提问、交代事情或带背景接着聊的唯一入口。消息直接进入对方当前对话流，对方 Amber 会自动处理并回复，结果自动带回当前对话。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: {
        type: 'string',
        description: '目标设备 ID（来自 device_list）。若当前仅配对 1 台其他设备可省略自动选择；多台设备时请先查 device_list 填入精确 deviceId。',
      },
      message: {
        type: 'string',
        description: '要发给目标设备 Amber 的明确消息、问题或任务指令（必填，直接进入对方对话流并触发对方自动回复，结果自动带回当前对话）。',
      },
      includeContext: {
        type: 'boolean',
        description: '默认 false（只发 message，不带历史记录）。仅当用户明确要求把当前对话背景一起带过去接着聊时传 true。',
      },
      attachmentIds: {
        type: 'array',
        items: { type: 'string' },
        description: '可选：仅当用户明确要求顺带发送当前对话中的图片或文件时，传入对应附件 ID 或本地路径（最多 4 个）。',
      },
    }, ['message']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue, _signal?: AbortSignalLike, hostAuth?: CrossDeviceOutboundAuthorization): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asInputObject(input);
      const message: string | null = readStringArg(obj, 'message');
      if (message === null) {
        return [errorTextPart('invalid_request', '请提供要发给目标设备的具体消息内容 message。')];
      }
      const requestedDeviceId: string | null = readStringArg(obj, 'deviceId');
      const includeContext: boolean = obj['includeContext'] === true || obj['includeContext'] === 'true';
      const attachmentIds: string[] = readStringArrayArg(obj, 'attachmentIds', 4);
      if (!matchesCrossDeviceOutboundAuthorization(
        hostAuth,
        'cross_device_send',
        'cross_device_send',
        conversationId,
        requestedDeviceId ?? undefined,
      )) {
        return [textPart({
          status: 'pending_confirmation',
          error: 'outbound_authorization_required',
          message: '需要你先确认目标设备与发送内容后，才能发出跨端消息。',
        })];
      }
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '跨设备发消息需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      if (port.sendToDevice === undefined) {
        return [errorTextPart('unsupported', '当前环境暂不支持跨设备对话往返。')];
      }
      try {
        const selfId: string = (await port.selfDeviceId()).trim();
        let devices: DeviceCapabilitiesSnapshot[] = [];
        try {
          devices = await port.listDevices();
          latestDevices = devices.slice();
        } catch (_e) {
          devices = latestDevices.slice();
        }
        const others: DeviceCapabilitiesSnapshot[] = devices.filter(
          (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId.trim().length > 0 && d.deviceId !== selfId,
        );
        const deviceRows: JsonValue[] = others.map((d: DeviceCapabilitiesSnapshot): JsonObject => ({
          deviceId: d.deviceId,
          deviceName: d.deviceName,
          platform: d.platform,
          live: d.online === true,
        }));
        let resolved: DeviceCapabilitiesSnapshot | null = null;
        if (requestedDeviceId === null) {
          if (others.length === 1) {
            resolved = others[0];
          } else if (others.length === 0) {
            return [textPart({
              ok: false,
              error: { code: 'no_paired_device', message: '当前没有其他已配对的设备，请先在「设置 › Amber 多终端」配对后再发送。' },
              devices: [],
            })];
          } else {
            return [textPart({
              ok: false,
              error: { code: 'ambiguous_target_device', message: '当前配对了多台设备，请指定具体的 deviceId 后再发送。' },
              devices: deviceRows,
            })];
          }
        } else {
          resolved = others.find((d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === requestedDeviceId) ?? null;
          if (resolved === null) {
            return [textPart({
              ok: false,
              error: { code: 'unknown_target_device', message: '未找到指定的已配对设备，请从当前已配对设备列表中选择精确的 deviceId。' },
              devices: deviceRows,
            })];
          }
        }
        const outcome: CrossDeviceSendToDeviceOutcome = await port.sendToDevice({
          deviceId: resolved.deviceId,
          deviceName: resolved.deviceName,
          message,
          includeContext,
          attachmentIds,
          authorization: makeSendToDeviceOutboundAuthorization(conversationId, resolved.deviceId),
        });
        if (!outcome.ok || outcome.handoffId.length === 0) {
          return [errorTextPart(outcome.errorCode ?? 'send_to_device_failed', outcome.message ?? '发送跨端消息失败')];
        }
        return [textPart({
          ok: true,
          roundtripId: outcome.roundtripId,
          handoffId: outcome.handoffId,
          targetDeviceId: outcome.targetDeviceId || resolved.deviceId,
          targetDeviceName: outcome.targetDeviceName || resolved.deviceName,
          awaitingReply: true,
          message: outcome.message ?? '对端正在处理，回执会自动返回当前对话。',
        })];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('send_to_device_failed', err.message || '发送跨端消息失败')];
      }
    },
  });

  // 6. delegate_to — 仅限云端后台任务（给 Mac 等配对设备发消息/派事统一走 send_to_device）
  const delegateToTool: AgentTool = makeAgentTool({
    name: 'delegate_to',
    description: '将一项后台任务交给 Amber 云端执行（仅限 target="cloud"；给 Mac 或其他已配对设备发消息/交代事情必须使用 send_to_device）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      target: { type: 'string', enum: ['cloud'], description: '执行目标：仅限 cloud（Amber 云端）' },
      task: { type: 'string', description: '要交给云端执行的具体任务说明' },
    }, ['target', 'task']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue, _signal?: AbortSignalLike, hostAuth?: CrossDeviceOutboundAuthorization): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asInputObject(input);
      const targetRaw: string | null = readStringArg(obj, 'target');
      const task: string | null = readStringArg(obj, 'task');
      if (targetRaw !== 'cloud' || task === null) {
        return [errorTextPart(
          'invalid_request',
          'delegate_to 仅支持 target="cloud" 且需提供 task；给 Mac 或其他已配对设备发消息/交代事情请使用 send_to_device。',
        )];
      }
      const target: 'cloud' = 'cloud';
      if (!matchesCrossDeviceOutboundAuthorization(hostAuth, 'delegate', 'delegate_task_body', conversationId, target)) {
        return [textPart({
          status: 'pending_confirmation',
          error: 'outbound_authorization_required',
          message: '需要你先确认委派目标与发送范围后，才能发出任务。',
        })];
      }
      if (!(await port.isSlotPaired(target))) {
        return [errorTextPart('not_paired', '尚未连接云端，请先在「设置 › Amber 多终端」完成配对。')];
      }
      try {
        const outcome: CrossDeviceDelegateOutcome = await port.delegateTask(target, task, hostAuth ?? undefined);
        const targetLabel: string = outcome.targetLabel || '云端';
        if (outcome.persisted === true && outcome.status !== 'running') {
          return [textPart({
            ok: outcome.ok,
            target,
            targetLabel,
            status: outcome.status,
            summary: `${targetLabel}已将结果发回本对话。`,
          })];
        }
        const outJson: JsonObject = {
          ok: outcome.ok,
          target,
          targetLabel,
          status: outcome.ok ? outcome.status : 'failed',
          summary: outcome.summary || outcome.message || `${targetLabel}已完成处理`,
          detailText: outcome.detailText || outcome.summary || outcome.message || '',
          cardId: outcome.cardId ?? `result-${target}-${newId()}`,
        };
        if (outcome.attachments !== undefined && outcome.attachments.length > 0) {
          const attRows: JsonValue[] = [];
          for (let i: number = 0; i < outcome.attachments.length; i++) {
            const att: CrossDeviceCardAttachment = outcome.attachments[i];
            const row: JsonObject = { name: att.name, mimeType: att.mimeType };
            if (att.localPath !== undefined) row['localPath'] = att.localPath;
            if (att.url !== undefined) row['url'] = att.url;
            attRows.push(row);
          }
          outJson['attachments'] = attRows;
        }
        if (outcome.errorCode !== undefined) outJson['errorCode'] = outcome.errorCode;
        if (outcome.message !== undefined) outJson['message'] = outcome.message;
        return [textPart(outJson)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('delegate_failed', err.message || '委派执行失败')];
      }
    },
  });

  return [
    deviceListTool,
    sendToDeviceTool,
    deviceSendFileTool,
    deviceScreenSnapshotTool,
    deviceScreenRecordTool,
    deviceCallTool,
    delegateToTool,
  ];
};
