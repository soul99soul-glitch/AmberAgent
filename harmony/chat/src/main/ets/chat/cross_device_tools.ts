// cross_device_tools.ts — 跨设备统一 Agent 工具集（严格对齐合同 §3 冻结工具名、参数与返回）
// 工具：device_list / device_call / device_screen_snapshot / device_send_file / handoff_to_device / delegate_to
// 别名：relay_send_file / relay_receive_item（严禁将原始 base64 塞进模型上下文）
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart, UIMessagePartCrossDeviceCard, UIMessagePartImage } from './message.ts';
import type { DeviceCapabilitiesSnapshot, DeviceToolSpec } from './device_tool_mailbox.ts';
import { formatOnlineDeviceToolSpecsForPrompt } from './device_tool_mailbox.ts';
import type { CrossDeviceCallResponse } from './cross_device_contract.ts';
import { humanCapabilityLabel } from './cross_device_contract.ts';
import type { CrossDeviceCardAttachment, OrchestrationStep } from './cross_device_card.ts';
import {
  makeFileCrossDeviceCard,
  crossDeviceResultMessageParts,
  makeHandoffCrossDeviceCard,
  makeOrchestrationCrossDeviceCard,
  makeResultCrossDeviceCard,
  makeScreenCrossDeviceCard,
  upsertOrchestrationStep,
  readDeviceCallResult,
} from './cross_device_card.ts';
import type { HandoffKind } from './conversation_handoff.ts';
import { newId } from './ids.ts';
import type { DeviceCallScreenshot } from './screen_capture.ts';
import { isToolScreenRelayFile, makeProcessScreenshot, readDeviceCallScreenshot } from './screen_capture.ts';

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

export type CrossDeviceOutboundAction = 'handoff_continue' | 'handoff_return_result' | 'delegate';
export type CrossDeviceOutboundScope =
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

const activeOutboundAuthStack: CrossDeviceOutboundAuthorization[] = [];

export const withCrossDeviceOutboundAuthorization = async <T>(
  auth: CrossDeviceOutboundAuthorization,
  fn: () => Promise<T>,
): Promise<T> => {
  activeOutboundAuthStack.push(auth);
  try {
    return await fn();
  } finally {
    const idx: number = activeOutboundAuthStack.lastIndexOf(auth);
    if (idx >= 0) activeOutboundAuthStack.splice(idx, 1);
  }
};

export const peekActiveCrossDeviceOutboundAuthorization = (): CrossDeviceOutboundAuthorization | null =>
  activeOutboundAuthStack.length > 0 ? activeOutboundAuthStack[activeOutboundAuthStack.length - 1] : null;

export const consumeActiveCrossDeviceOutboundAuthorization = (): CrossDeviceOutboundAuthorization | null =>
  activeOutboundAuthStack.length > 0 ? (activeOutboundAuthStack.pop() ?? null) : null;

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
  const obj: JsonObject = asInputObject(input);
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
    if (targetRaw !== 'mac' && targetRaw !== 'cloud') return null;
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
  if (normExpectedConv.length > 0 && normAuthConv.length > 0 && normAuthConv !== normExpectedConv) {
    return false;
  }
  const normExpectedTarget: string = (expectedTarget ?? '').trim();
  const normAuthTarget: string = (auth.target ?? '').trim();
  if (expectedAction === 'delegate') {
    if (normExpectedTarget.length === 0 || normAuthTarget !== normExpectedTarget) return false;
  } else if (normAuthTarget.length > 0 && normExpectedTarget.length > 0 && normAuthTarget !== normExpectedTarget) {
    return false;
  }
  const normExpectedTargetConv: string = (expectedTargetConversationId ?? '').trim();
  const normAuthTargetConv: string = (auth.targetConversationId ?? '').trim();
  if (normAuthTargetConv.length > 0 && normExpectedTargetConv.length > 0 && normAuthTargetConv !== normExpectedTargetConv) {
    return false;
  }
  return true;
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
  if (toolName === 'handoff_to_device') {
    const kindRaw: string | null = readStringArg(obj, 'kind');
    if (kindRaw === 'return_result') {
      return '目标：原发起设备与原会话 · 范围：回传本会话最近最多 30 条消息与附件';
    }
    const target: string = readStringArg(obj, 'deviceId') ?? '当前在线的已配对设备';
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
  ) => Promise<CrossDeviceCallResponse>;
  captureDeviceScreen: (deviceId: string) => Promise<CrossDeviceScreenSnapshotOutcome>;
  loadDeviceCallScreenshot?: (deviceId: string, screenshot: DeviceCallScreenshot) => Promise<string | null>;
  recordDeviceScreen?: (deviceId: string, seconds: number) => Promise<CrossDeviceScreenRecordOutcome>;
  sendFileToDevice: (
    deviceId: string,
    path?: string,
    attachmentId?: string,
  ) => Promise<CrossDeviceSendFileOutcome>;
  handoffConversation: (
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
  receiveRelayItem: (relayId: string) => Promise<CrossDeviceRelayReceiveOutcome>;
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
            capabilities: d.tools.slice(),
          };
          if (d.toolSpecs !== undefined && d.toolSpecs.length > 0) {
            row['toolSpecs'] = serializeToolSpecs(d.toolSpecs);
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

  // 2. device_call — 按目标工具风险级别；D-lite 注入在线设备 toolSpecs；§4 顺序调用原地更新编排卡片
  const specsSuffix: string = formatOnlineDeviceToolSpecsForPrompt(latestDevices);
  const deviceCallTool: AgentTool = makeAgentTool({
    name: 'device_call',
    description: `通过云端调用另一台在线设备已声明的能力工具（如 Android 虚拟屏工具、Mac 任务工具或剪贴板/媒体工具）。连续多步调用跨设备能力时会自动在当前对话原地更新跨设备编排卡片。${specsSuffix}`,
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
      const args: JsonObject = readObjectArg(obj, 'arguments');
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
          deviceId, toolName, args, 25, activeOrchestrationCard?.cardId, onPending);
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
    description: '将工作区文件或当前对话附件发送给指定在线设备，并在对话中插入文件卡片。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId' },
      path: { type: 'string', description: '工作区内的相对路径或本机文件路径（与 attachmentId 二选一）' },
      attachmentId: { type: 'string', description: '当前对话附件 ID（与 path 二选一）' },
    }, ['deviceId']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: executeSendFile,
  });

  // 别名：relay_send_file -> device_send_file
  const relaySendFileAlias: AgentTool = makeAgentTool({
    name: 'relay_send_file',
    description: 'device_send_file 的兼容别名：发送文件给指定在线设备。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId' },
      path: { type: 'string', description: '文件路径' },
      attachmentId: { type: 'string', description: '附件 ID' },
    }, ['deviceId']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: executeSendFile,
  });

  // 别名：relay_receive_item — 不再把原始 base64 塞进模型上下文（F-06）
  const relayReceiveItemTool: AgentTool = makeAgentTool({
    name: 'relay_receive_item',
    description: '接收跨设备快传的条目：图片直接以图像块交给模型，文件落盘为文件卡片并仅向模型返回文件名与摘要。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      relayId: { type: 'string', description: '中转条目 relayId' },
      id: { type: 'string', description: 'relayId 的兼容别名' },
    }, []),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '尚未连接云端，无法接收跨设备文件。')];
      }
      const obj: JsonObject = asInputObject(input);
      const relayId: string | null = readStringArg(obj, 'relayId') ?? readStringArg(obj, 'id');
      if (relayId === null) {
        return [errorTextPart('invalid_request', '请提供要接收的 relayId。')];
      }
      try {
        const outcome: CrossDeviceRelayReceiveOutcome = await port.receiveRelayItem(relayId);
        if (!outcome.ok) {
          return [errorTextPart(outcome.errorCode ?? 'relay_receive_failed', outcome.message ?? '接收文件失败')];
        }
        if (outcome.kind === 'image' && outcome.imageUrl !== undefined && outcome.imageUrl.length > 0) {
          const img: UIMessagePartImage = outcome.toolScreenshot === true || isToolScreenRelayFile(outcome.mimeType, outcome.name)
            ? makeProcessScreenshot(outcome.imageUrl, outcome.relayId)
            : { type: 'image', url: outcome.imageUrl, metadata: null };
          return [img, textPart({
            relayId: outcome.relayId,
            kind: 'image',
            name: outcome.name,
            mimeType: outcome.mimeType,
            sizeBytes: outcome.sizeBytes,
            summary: outcome.summary,
          })];
        }
        if (outcome.kind === 'file') {
          const card: UIMessagePartCrossDeviceCard = makeFileCrossDeviceCard({
            cardId: `file-${outcome.relayId}`,
            sourceDeviceId: outcome.sourceDeviceId,
            sourceDeviceName: outcome.sourceDeviceName,
            title: outcome.name,
            status: 'done',
            name: outcome.name,
            mimeType: outcome.mimeType,
            sizeBytes: outcome.sizeBytes,
            relayId: outcome.relayId,
            localPath: outcome.localPath,
            direction: 'in',
          });
          const summaryPayload: JsonObject = {
            relayId: outcome.relayId,
            kind: 'file',
            name: outcome.name,
            mimeType: outcome.mimeType,
            sizeBytes: outcome.sizeBytes,
            summary: outcome.summary,
          };
          if (outcome.localPath !== undefined && outcome.localPath.length > 0) {
            summaryPayload['localPath'] = outcome.localPath;
          }
          return [card, textPart(summaryPayload)];
        }
        return [textPart({
          relayId: outcome.relayId,
          kind: 'clipboard',
          text: outcome.text ?? '',
          summary: outcome.summary,
        })];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('relay_receive_failed', err.message || '接收跨设备内容失败')];
      }
    },
  });

  // 5. handoff_to_device — 需宿主出端授权与单次确认（H-01）
  const handoffToDeviceTool: AgentTool = makeAgentTool({
    name: 'handoff_to_device',
    description: '将当前对话的完整上下文（摘要、最近最多 30 条消息、附件和未完成事项）接力到另一台设备（kind="continue"），或在接力会话中把结果带回原设备原对话（kind="return_result"）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '可选：目标设备 deviceId；留空时允许任意已配对设备接续（或 return_result 时默认回传原设备）' },
      pendingTask: { type: 'string', description: '可选：当前尚未完成、希望对方继续的事，或 return_result 时的结果摘要' },
      kind: { type: 'string', enum: ['continue', 'return_result'], description: '可选：continue（默认，接力到其他设备）或 return_result（把结果带回原设备原对话）' },
    }, []),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const hostAuth: CrossDeviceOutboundAuthorization | null = consumeActiveCrossDeviceOutboundAuthorization();
      const obj: JsonObject = asInputObject(input);
      const deviceId: string | undefined = readStringArg(obj, 'deviceId') ?? undefined;
      const pendingTask: string | undefined = readStringArg(obj, 'pendingTask') ?? undefined;
      const kindRaw: string | null = readStringArg(obj, 'kind');
      const kind: HandoffKind = kindRaw === 'return_result' ? 'return_result' : 'continue';
      const expectedAction: CrossDeviceOutboundAction = kind === 'return_result'
        ? 'handoff_return_result'
        : 'handoff_continue';
      const expectedScope: CrossDeviceOutboundScope = kind === 'return_result'
        ? 'return_result_to_origin'
        : 'conversation_history_and_attachments';
      if (!matchesCrossDeviceOutboundAuthorization(hostAuth, expectedAction, expectedScope, undefined, deviceId)) {
        return [textPart({
          status: 'pending_confirmation',
          error: 'outbound_authorization_required',
          message: '需要你先确认接力目标与发送范围后，才能发送本机对话。',
        })];
      }
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '对话接力需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      try {
        const outcome: CrossDeviceHandoffOutcome = await port.handoffConversation(
          deviceId,
          pendingTask,
          kind,
          hostAuth ?? undefined,
        );
        if (!outcome.ok || outcome.handoffId.length === 0) {
          return [errorTextPart(outcome.errorCode ?? 'handoff_failed', outcome.message ?? '发起对话接力失败')];
        }
        const selfId: string = await port.selfDeviceId();
        const selfName: string = await port.selfDeviceName();
        const card: UIMessagePartCrossDeviceCard = makeHandoffCrossDeviceCard({
          cardId: `handoff-${outcome.handoffId}`,
          sourceDeviceId: selfId,
          sourceDeviceName: selfName || '本机',
          title: outcome.title || '当前对话',
          status: 'done',
          handoffId: outcome.handoffId,
          direction: 'out',
          summary: outcome.summary,
          messageCount: outcome.messageCount,
          sourceConversationId: outcome.sourceConversationId,
          pendingTask: outcome.pendingTask,
          targetDeviceName: outcome.targetDeviceName,
        });
        return [card, textPart({ handoffId: outcome.handoffId })];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('handoff_failed', err.message || '发起对话接力失败')];
      }
    },
  });

  // 6. delegate_to — 需宿主出端授权与单次确认（H-01）
  const delegateToTool: AgentTool = makeAgentTool({
    name: 'delegate_to',
    description: '将一项任务交给 Mac 或云端执行，等待或跟踪结果并插入执行结果卡片，同时写回本机会话记录。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      target: { type: 'string', enum: ['mac', 'cloud'], description: '执行目标：mac 或 cloud' },
      task: { type: 'string', description: '要交给目标端执行的具体任务说明' },
    }, ['target', 'task']),
    needsApproval: true,
    allowsAutoApproval: false,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const hostAuth: CrossDeviceOutboundAuthorization | null = consumeActiveCrossDeviceOutboundAuthorization();
      const obj: JsonObject = asInputObject(input);
      const targetRaw: string | null = readStringArg(obj, 'target');
      const task: string | null = readStringArg(obj, 'task');
      if ((targetRaw !== 'mac' && targetRaw !== 'cloud') || task === null) {
        return [errorTextPart('invalid_request', '请指定 target（"mac" 或 "cloud"）以及具体任务内容 task。')];
      }
      const target: 'mac' | 'cloud' = targetRaw;
      if (!matchesCrossDeviceOutboundAuthorization(hostAuth, 'delegate', 'delegate_task_body', undefined, target)) {
        return [textPart({
          status: 'pending_confirmation',
          error: 'outbound_authorization_required',
          message: '需要你先确认委派目标与发送范围后，才能发出任务。',
        })];
      }
      if (!(await port.isSlotPaired(target))) {
        const label: string = target === 'mac' ? 'Mac' : '云端';
        return [errorTextPart('not_paired', `尚未连接 ${label}，请先在「设置 › Amber 多终端」完成配对。`)];
      }
      try {
        const outcome: CrossDeviceDelegateOutcome = await port.delegateTask(target, task, hostAuth ?? undefined);
        const targetLabel: string = outcome.targetLabel || (target === 'mac' ? 'Mac' : '云端');
        const card: UIMessagePartCrossDeviceCard = makeResultCrossDeviceCard({
          cardId: outcome.cardId ?? `result-${target}-${newId()}`,
          sourceDeviceId: outcome.sourceDeviceId ?? target,
          sourceDeviceName: outcome.sourceDeviceName ?? targetLabel,
          title: outcome.title || `${targetLabel}执行结果`,
          status: outcome.ok ? outcome.status : 'failed',
          targetLabel,
          summary: outcome.summary || outcome.message || `${targetLabel}已完成处理`,
          detailText: outcome.detailText || outcome.summary || outcome.message || '',
          attachments: outcome.attachments ?? [],
        });
        if (!outcome.persisted && port.persistCardToConversation !== undefined) {
          await port.persistCardToConversation(
            card,
            target === 'mac' ? 'mac-gateway' : 'cloud-gateway',
          ).catch((): void => {});
        }
        const outJson: JsonObject = {
          ok: outcome.ok,
          target,
          targetLabel,
          status: outcome.ok ? outcome.status : 'failed',
          summary: outcome.summary,
          detailText: outcome.detailText,
          cardId: card.cardId,
        };
        if (outcome.errorCode !== undefined) outJson['errorCode'] = outcome.errorCode;
        if (outcome.message !== undefined) outJson['message'] = outcome.message;
        const parts: UIMessagePart[] = outcome.persisted ? [] : crossDeviceResultMessageParts(card);
        parts.push(textPart(outJson));
        return parts;
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('delegate_failed', err.message || '委派执行失败')];
      }
    },
  });

  return [
    deviceListTool,
    deviceCallTool,
    deviceScreenSnapshotTool,
    deviceScreenRecordTool,
    deviceSendFileTool,
    handoffToDeviceTool,
    delegateToTool,
    relaySendFileAlias,
    relayReceiveItemTool,
  ];
};
