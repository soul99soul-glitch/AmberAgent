// cross_device_tools.ts — 跨设备统一 Agent 工具集（严格对齐合同 §3 冻结工具名、参数与返回）
// 工具：device_list / device_call / device_screen_snapshot / device_send_file / handoff_to_device / delegate_to
// 别名：relay_send_file / relay_receive_item（严禁将原始 base64 塞进模型上下文）
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart, UIMessagePartCrossDeviceCard, UIMessagePartImage } from './message.ts';
import type { DeviceCapabilitiesSnapshot } from './device_tool_mailbox.ts';
import type { CrossDeviceCallResponse } from './cross_device_contract.ts';
import type { CrossDeviceCardAttachment } from './cross_device_card.ts';
import {
  makeFileCrossDeviceCard,
  makeHandoffCrossDeviceCard,
  makeResultCrossDeviceCard,
  makeScreenCrossDeviceCard,
} from './cross_device_card.ts';
import { newId } from './ids.ts';

export interface CrossDeviceScreenSnapshotOutcome {
  ok: boolean;
  deviceId: string;
  deviceName: string;
  imageUrl?: string;
  relayId?: string;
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
  localPath?: string;
  summary: string;
  errorCode?: string;
  message?: string;
}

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
  ) => Promise<CrossDeviceCallResponse>;
  captureDeviceScreen: (deviceId: string) => Promise<CrossDeviceScreenSnapshotOutcome>;
  sendFileToDevice: (
    deviceId: string,
    path?: string,
    attachmentId?: string,
  ) => Promise<CrossDeviceSendFileOutcome>;
  handoffConversation: (
    deviceId?: string,
    pendingTask?: string,
  ) => Promise<CrossDeviceHandoffOutcome>;
  delegateTask: (
    target: 'mac' | 'cloud',
    task: string,
  ) => Promise<CrossDeviceDelegateOutcome>;
  receiveRelayItem: (relayId: string) => Promise<CrossDeviceRelayReceiveOutcome>;
  persistCardToConversation?: (
    card: UIMessagePartCrossDeviceCard,
    modelId?: string | null,
  ) => Promise<void>;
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

interface StatusCodeErrorLike {
  statusCode?: number;
}

const isNotFoundError = (err: Error): boolean => {
  const candidate: StatusCodeErrorLike = err as StatusCodeErrorLike;
  return candidate.statusCode === 404 || candidate.statusCode === 405 || candidate.statusCode === 501;
};

export const createCrossDeviceTools = (port: CrossDeviceToolPort): AgentTool[] => {
  // 1. device_list — 无需审批
  const deviceListTool: AgentTool = makeAgentTool({
    name: 'device_list',
    description: '列出当前账号下已配对的跨设备列表、在线状态、最近活跃时间和各自开放的能力。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({}, []),
    execute: async (_input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '跨设备协作需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      try {
        const snapshots: DeviceCapabilitiesSnapshot[] = await port.listDevices();
        const rows: JsonValue[] = snapshots.map((d: DeviceCapabilitiesSnapshot): JsonObject => ({
          deviceId: d.deviceId,
          name: d.deviceName,
          platform: d.platform,
          online: d.online !== false,
          lastActiveAt: d.lastSeenAtMs ?? 0,
          capabilities: d.tools.slice(),
        }));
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

  // 2. device_call — 按目标工具风险级别
  const deviceCallTool: AgentTool = makeAgentTool({
    name: 'device_call',
    description: '通过云端调用另一台在线设备已声明的能力工具（如 Android 虚拟屏工具、Mac 任务工具或剪贴板/媒体工具）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '目标设备的 deviceId（来自 device_list）' },
      tool: { type: 'string', description: '目标设备 capabilities 中已声明的工具名' },
      arguments: { type: 'object', description: '传给目标工具的参数对象' },
    }, ['deviceId', 'tool']),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '需要先在「设置 › Amber 多终端 › 云端」连接云端，才能调用其他设备。')];
      }
      const obj: JsonObject = asInputObject(input);
      const deviceId: string | null = readStringArg(obj, 'deviceId');
      const toolName: string | null = readStringArg(obj, 'tool');
      if (deviceId === null || toolName === null) {
        return [errorTextPart('invalid_request', '请提供目标设备的 deviceId 和要调用的 tool 名称。')];
      }
      const args: JsonObject = readObjectArg(obj, 'arguments');
      try {
        const resp: CrossDeviceCallResponse = await port.callDevice(deviceId, toolName, args, 25);
        const out: JsonObject = {
          callId: resp.callId,
          status: resp.status,
          result: resp.result,
          error: resp.error !== null ? { code: resp.error.code, message: resp.error.message } : null,
        };
        return [textPart(out)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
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
    description: '获取另一台在线设备的屏幕画面（需目标设备声明 screen.snapshot 能力），返回图片并在对话中插入屏幕画面卡片。',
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
        const card: UIMessagePartCrossDeviceCard = makeScreenCrossDeviceCard({
          cardId: `screen-${newId()}`,
          sourceDeviceId: outcome.deviceId || deviceId,
          sourceDeviceName: outcome.deviceName || '远端设备',
          title: `${outcome.deviceName || '远端设备'} 屏幕画面`,
          status: 'done',
          imageRef: outcome.imageUrl,
          targetDeviceId: outcome.deviceId || deviceId,
          targetDeviceName: outcome.deviceName || '远端设备',
        });
        const imgPart: UIMessagePartImage = {
          type: 'image',
          url: outcome.imageUrl,
          metadata: null,
        };
        const summaryJson: JsonObject = {
          ok: true,
          deviceId: outcome.deviceId || deviceId,
          deviceName: outcome.deviceName || '远端设备',
          imageRef: outcome.imageUrl,
          cardId: card.cardId,
        };
        if (outcome.relayId !== undefined && outcome.relayId.length > 0) {
          summaryJson['relayId'] = outcome.relayId;
        }
        return [imgPart, card, textPart(summaryJson)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        return [errorTextPart('screen_peek_failed', err.message || '获取远程屏幕画面失败')];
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
          const img: UIMessagePartImage = { type: 'image', url: outcome.imageUrl, metadata: null };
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

  // 5. handoff_to_device — 无需审批
  const handoffToDeviceTool: AgentTool = makeAgentTool({
    name: 'handoff_to_device',
    description: '将当前对话的完整上下文（摘要、最近最多 30 条消息和未完成事项）接力到另一台设备，并在对话中插入接力卡片。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      deviceId: { type: 'string', description: '可选：目标设备 deviceId；留空时允许任意已配对设备接续' },
      pendingTask: { type: 'string', description: '可选：当前尚未完成、希望对方继续的事' },
    }, []),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [errorTextPart('cloud_not_paired', '对话接力需要先在「设置 › Amber 多终端 › 云端」完成连接。')];
      }
      const obj: JsonObject = asInputObject(input);
      const deviceId: string | undefined = readStringArg(obj, 'deviceId') ?? undefined;
      const pendingTask: string | undefined = readStringArg(obj, 'pendingTask') ?? undefined;
      try {
        const outcome: CrossDeviceHandoffOutcome = await port.handoffConversation(deviceId, pendingTask);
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

  // 6. delegate_to — 沿用现有执行去向规则
  const delegateToTool: AgentTool = makeAgentTool({
    name: 'delegate_to',
    description: '将一项任务交给 Mac 或云端执行，等待或跟踪结果并插入执行结果卡片，同时写回本机会话记录。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      target: { type: 'string', enum: ['mac', 'cloud'], description: '执行目标：mac 或 cloud' },
      task: { type: 'string', description: '要交给目标端执行的具体任务说明' },
    }, ['target', 'task']),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asInputObject(input);
      const targetRaw: string | null = readStringArg(obj, 'target');
      const task: string | null = readStringArg(obj, 'task');
      if ((targetRaw !== 'mac' && targetRaw !== 'cloud') || task === null) {
        return [errorTextPart('invalid_request', '请指定 target（"mac" 或 "cloud"）以及具体任务内容 task。')];
      }
      const target: 'mac' | 'cloud' = targetRaw;
      if (!(await port.isSlotPaired(target))) {
        const label: string = target === 'mac' ? 'Mac' : '云端';
        return [errorTextPart('not_paired', `尚未连接 ${label}，请先在「设置 › Amber 多终端」完成配对。`)];
      }
      try {
        const outcome: CrossDeviceDelegateOutcome = await port.delegateTask(target, task);
        const targetLabel: string = outcome.targetLabel || (target === 'mac' ? 'Mac' : '云端');
        const card: UIMessagePartCrossDeviceCard = makeResultCrossDeviceCard({
          cardId: `result-${target}-${newId()}`,
          sourceDeviceId: outcome.sourceDeviceId ?? target,
          sourceDeviceName: outcome.sourceDeviceName ?? targetLabel,
          title: outcome.title || `${targetLabel}执行结果`,
          status: outcome.ok ? outcome.status : 'failed',
          targetLabel,
          summary: outcome.summary || outcome.message || `${targetLabel}已完成处理`,
          detailText: outcome.detailText || outcome.summary || outcome.message || '',
          attachments: outcome.attachments ?? [],
        });
        if (port.persistCardToConversation !== undefined) {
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
        const parts: UIMessagePart[] = [card];
        if (outcome.attachments !== undefined) {
          for (let i: number = 0; i < outcome.attachments.length; i++) {
            const att: CrossDeviceCardAttachment = outcome.attachments[i];
            if (att.mimeType.startsWith('image/') && att.url !== undefined && att.url.length > 0) {
              parts.push({ type: 'image', url: att.url, metadata: null });
            }
          }
        }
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
    deviceSendFileTool,
    handoffToDeviceTool,
    delegateToTool,
    relaySendFileAlias,
    relayReceiveItemTool,
  ];
};
