// CrossDeviceToolsRuntime.ets — 跨设备统一 Agent 工具集（§3）的鸿蒙平台执行适配器
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构。

import { util } from '@kit.ArkTS';
import { fileIo } from '@kit.CoreFileKit';
import type { common } from '@kit.AbilityKit';
import type {
  AgentTool,
  AmberRelayCreateRequest,
  AmberRelayItemDetail,
  AmberRelayItemMeta,
  CloudDialogueEvent,
  CloudDialogueEventsPage,
  CloudDialogueReceipt,
  Conversation,
  CrossDeviceCallResponse,
  CrossDeviceCardAttachment,
  CrossDeviceDelegateOutcome,
  CrossDeviceHandoffOutcome,
  CrossDeviceRelayReceiveOutcome,
  CrossDeviceScreenSnapshotOutcome,
  CrossDeviceSendFileOutcome,
  CrossDeviceToolPort,
  DeviceCapabilitiesSnapshot,
  DualSlotGatewayConfig,
  HandoffMessageAttachment,
  JsonObject,
  KeyValueStore,
  UIMessage,
  UIMessagePart,
  PosixWorkspaceManager,
} from '@amber/chat-domain';
import {
  AMBER_RELAY_MAX_BYTES,
  buildHandoffCreateRequestFromMessages,
  createCrossDeviceTools,
  currentMessages,
  isUpfrontCloudAcknowledgement,
  newId,
  normalizeCloudDialogueReceipt,
  normalizeWorkspacePath,
  sortCloudDialogueEventsAscending,
} from '@amber/chat-domain';
import { getChatKvStore } from '../di/AppContainer.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  loadDualSlotGateways,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import {
  localHarmonyDeviceName,
  markCrossDeviceApiFeatureUnsupported,
  requestRemoteScreenPeek,
  saveBase64MediaToLocalFile,
  sendConversationHandoff,
  type RemoteScreenPeekResult,
} from './CrossDeviceWave2Runtime.ets';
import { mimeByName, readUriBytes } from './chat/ChatAttachmentIO.ets';

export interface CrossDeviceToolsContext {
  conversationId: string;
  kv?: KeyValueStore;
  workspace: PosixWorkspaceManager;
  getConversation: () => Conversation;
}

const sleepMs = (ms: number): Promise<void> =>
  new Promise<void>((resolve: () => void): void => {
    setTimeout((): void => { resolve(); }, ms);
  });

const basenameOf = (pathOrUrl: string): string => {
  const clean: string = pathOrUrl.trim();
  const slash: number = clean.lastIndexOf('/');
  return slash >= 0 ? clean.substring(slash + 1) : clean;
};

interface LoadedLocalFileBytes {
  bytes: Uint8Array;
  name: string;
  mimeType: string;
  localPath: string;
}

interface FoundConversationAttachment {
  url: string;
  name: string;
  mimeType: string;
}

const readLocalFileBytes = async (
  rawPath: string,
  workspace: PosixWorkspaceManager,
): Promise<LoadedLocalFileBytes> => {
  const trimmed: string = rawPath.trim();
  const ctx: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
  const filesDir: string = ctx?.filesDir ?? '';
  if (trimmed.startsWith('file://')) {
    const plain: string = trimmed.substring(7);
    if (filesDir.length > 0 && !plain.startsWith(`${filesDir}/`)) {
      throw new Error('仅支持发送工作区或应用本地目录内的文件');
    }
    const bytes: Uint8Array = readUriBytes(trimmed);
    const name: string = basenameOf(plain) || 'file.bin';
    return { bytes, name, mimeType: mimeByName(name), localPath: plain };
  }
  if (trimmed.startsWith('/') && filesDir.length > 0 && trimmed.startsWith(`${filesDir}/`)) {
    const stat: fileIo.Stat = fileIo.statSync(trimmed);
    if (stat.size <= 0 || stat.size > AMBER_RELAY_MAX_BYTES) {
      throw new Error('文件为空或超过 8 MB 大小限制');
    }
    const file: fileIo.File = fileIo.openSync(trimmed, fileIo.OpenMode.READ_ONLY);
    try {
      const buf: ArrayBuffer = new ArrayBuffer(stat.size);
      const readLen: number = fileIo.readSync(file.fd, buf);
      const name: string = basenameOf(trimmed) || 'file.bin';
      return { bytes: new Uint8Array(buf, 0, readLen), name, mimeType: mimeByName(name), localPath: trimmed };
    } finally {
      fileIo.closeSync(file);
    }
  }
  const relPath: string = normalizeWorkspacePath(trimmed);
  const bytes: Uint8Array = await workspace.readBytesCapped(relPath, AMBER_RELAY_MAX_BYTES);
  const name: string = basenameOf(relPath) || 'file.bin';
  return { bytes, name, mimeType: mimeByName(name), localPath: relPath };
};

const findAttachmentInConversation = (
  conv: Conversation,
  attachmentId: string,
): FoundConversationAttachment | null => {
  const target: string = attachmentId.trim();
  if (target.length === 0) return null;
  const msgs: UIMessage[] = currentMessages(conv);
  for (let i: number = msgs.length - 1; i >= 0; i--) {
    const m: UIMessage = msgs[i];
    for (let j: number = 0; j < m.parts.length; j++) {
      const p: UIMessagePart = m.parts[j];
      if (p.type === 'document') {
        if (p.url === target || p.fileName === target || p.url.endsWith(`/${target}`) || `${m.id}:${j}` === target) {
          return { url: p.url, name: p.fileName || basenameOf(p.url) || 'file.bin', mimeType: p.mime || mimeByName(p.fileName) };
        }
      } else if (p.type === 'image') {
        if (p.url === target || p.url.endsWith(`/${target}`) || `${m.id}:${j}` === target) {
          const name: string = basenameOf(p.url) || 'image.jpg';
          return { url: p.url, name, mimeType: mimeByName(name) || 'image/jpeg' };
        }
      }
    }
  }
  return null;
};

export const createEntryCrossDeviceTools = (ctx: CrossDeviceToolsContext): AgentTool[] => {
  const kvStore = (): KeyValueStore => ctx.kv ?? getChatKvStore();

  const resolveCloudConn = async (): Promise<MacGatewayConnection | null> => {
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
    return cfg.cloud;
  };

  const port: CrossDeviceToolPort = {
    isCloudPaired: async (): Promise<boolean> => (await resolveCloudConn()) !== null,

    isSlotPaired: async (target: 'mac' | 'cloud'): Promise<boolean> => {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      return target === 'mac' ? cfg.mac !== null : cfg.cloud !== null;
    },

    selfDeviceId: async (): Promise<string> => {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      return cfg.cloud?.deviceId ?? cfg.mac?.deviceId ?? 'harmony-local';
    },

    selfDeviceName: async (): Promise<string> => localHarmonyDeviceName(),

    listDevices: async (): Promise<DeviceCapabilitiesSnapshot[]> => {
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) return [];
      return await MacGatewayClient.of(conn).getDeviceCapabilities();
    },

    callDevice: async (
      deviceId: string,
      tool: string,
      args: JsonObject,
      waitSeconds: number = 25,
    ): Promise<CrossDeviceCallResponse> => {
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) {
        return {
          callId: '',
          status: 'failed',
          result: null,
          error: { code: 'cloud_not_paired', message: '请先连接 Amber 云端后再调用其他设备。' },
        };
      }
      const client: MacGatewayClient = MacGatewayClient.of(conn);
      try {
        let resp: CrossDeviceCallResponse = await client.createDeviceCall(deviceId, {
          tool,
          arguments: args,
          waitSeconds,
          conversationId: ctx.conversationId,
        });
        // 若仍在处理中，补查最多 3 次
        let attempts: number = 0;
        while (resp.status === 'pending' && resp.callId.length > 0 && attempts < 3) {
          attempts++;
          await sleepMs(2000);
          resp = await client.getDeviceCall(resp.callId);
        }
        return resp;
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (err instanceof MacGatewayError && (err.statusCode === 404 || err.statusCode === 405 || err.statusCode === 501)) {
          markCrossDeviceApiFeatureUnsupported('deviceCalls');
        }
        if (err instanceof MacGatewayError && err.statusCode === 429) {
          return {
            callId: '',
            status: 'failed',
            result: null,
            error: { code: 'rate_limited', message: '跨设备调用过于频繁，请稍后再试。' },
          };
        }
        throw err;
      }
    },

    captureDeviceScreen: async (deviceId: string): Promise<CrossDeviceScreenSnapshotOutcome> => {
      const res: RemoteScreenPeekResult = await requestRemoteScreenPeek(deviceId, kvStore(), {
        saveToFile: true,
        conversationId: ctx.conversationId,
        decodePixelMap: false,
      });
      if (res.status !== 'ok' || res.imageUrl === undefined) {
        return {
          ok: false,
          deviceId,
          deviceName: res.deviceName ?? '远端设备',
          errorCode: res.status,
          message: res.message,
        };
      }
      return {
        ok: true,
        deviceId: res.deviceId ?? deviceId,
        deviceName: res.deviceName ?? '远端设备',
        imageUrl: res.imageUrl,
        relayId: res.relayId,
      };
    },

    sendFileToDevice: async (
      deviceId: string,
      path?: string,
      attachmentId?: string,
    ): Promise<CrossDeviceSendFileOutcome> => {
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) {
        return {
          ok: false,
          relayId: '',
          name: '',
          mimeType: '',
          sizeBytes: 0,
          errorCode: 'cloud_not_paired',
          message: '请先连接 Amber 云端后再发送文件。',
        };
      }
      let bytes: Uint8Array;
      let name: string;
      let mimeType: string;
      let localPath: string | undefined = undefined;
      if (path !== undefined && path.trim().length > 0) {
        const loaded = await readLocalFileBytes(path, ctx.workspace);
        bytes = loaded.bytes;
        name = loaded.name;
        mimeType = loaded.mimeType;
        localPath = loaded.localPath;
      } else if (attachmentId !== undefined && attachmentId.trim().length > 0) {
        const found = findAttachmentInConversation(ctx.getConversation(), attachmentId);
        if (found === null) {
          return {
            ok: false,
            relayId: '',
            name: '',
            mimeType: '',
            sizeBytes: 0,
            errorCode: 'attachment_not_found',
            message: '在当前对话中未找到指定的附件。',
          };
        }
        bytes = readUriBytes(found.url);
        name = found.name;
        mimeType = found.mimeType;
        localPath = found.url;
      } else {
        return {
          ok: false,
          relayId: '',
          name: '',
          mimeType: '',
          sizeBytes: 0,
          errorCode: 'invalid_request',
          message: '请提供文件路径或附件 ID。',
        };
      }
      if (bytes.byteLength === 0 || bytes.byteLength > AMBER_RELAY_MAX_BYTES) {
        return {
          ok: false,
          relayId: '',
          name,
          mimeType,
          sizeBytes: bytes.byteLength,
          errorCode: 'file_too_large',
          message: '文件为空或超过 8 MB 大小限制。',
        };
      }
      const dataBase64: string = await new util.Base64Helper().encodeToString(bytes);
      const req: AmberRelayCreateRequest = {
        kind: mimeType.startsWith('image/') ? 'image' : 'file',
        mimeType,
        filename: name,
        dataBase64,
        targetDeviceId: deviceId.trim(),
        ttlSeconds: 900,
      };
      const meta: AmberRelayItemMeta = await MacGatewayClient.of(conn).createRelayItem(req);
      return {
        ok: true,
        relayId: meta.id,
        name: meta.filename ?? name,
        mimeType: meta.mimeType,
        sizeBytes: meta.byteSize,
        localPath,
      };
    },

    handoffConversation: async (
      deviceId?: string,
      pendingTask?: string,
    ): Promise<CrossDeviceHandoffOutcome> => {
      const conv: Conversation = ctx.getConversation();
      const msgs: UIMessage[] = currentMessages(conv);
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      const attachmentsByMessageId: Record<string, HandoffMessageAttachment[]> = {};
      // 尽最大努力把最近 30 条消息里的本地附件上传为 relayId，确保 §2.3 完整上下文
      if (conn !== null) {
        const client: MacGatewayClient = MacGatewayClient.of(conn);
        const startIdx: number = Math.max(0, msgs.length - 30);
        for (let i: number = startIdx; i < msgs.length; i++) {
          const m: UIMessage = msgs[i];
          if (m.role !== 'user' && m.role !== 'assistant') continue;
          const uploaded: HandoffMessageAttachment[] = [];
          for (let j: number = 0; j < m.parts.length; j++) {
            const p: UIMessagePart = m.parts[j];
            if (p.type !== 'document' && p.type !== 'image') continue;
            if (!p.url.startsWith('file://')) continue;
            try {
              const bytes: Uint8Array = readUriBytes(p.url);
              if (bytes.byteLength === 0 || bytes.byteLength > AMBER_RELAY_MAX_BYTES) continue;
              const name: string = p.type === 'document'
                ? (p.fileName || basenameOf(p.url) || 'file.bin')
                : (basenameOf(p.url) || 'image.jpg');
              const mimeType: string = p.type === 'document'
                ? (p.mime || mimeByName(name))
                : (mimeByName(name) || 'image/jpeg');
              const dataBase64: string = await new util.Base64Helper().encodeToString(bytes);
              const meta: AmberRelayItemMeta = await client.createRelayItem({
                kind: p.type === 'image' ? 'image' : 'file',
                mimeType,
                filename: name,
                dataBase64,
                targetDeviceId: deviceId,
                ttlSeconds: 900,
              });
              uploaded.push({ relayId: meta.id, mimeType: meta.mimeType, name: meta.filename ?? name });
            } catch (_e) {
              // 单个附件上传失败不阻断文本接力
            }
          }
          if (uploaded.length > 0) attachmentsByMessageId[m.id] = uploaded;
        }
      }
      const req = buildHandoffCreateRequestFromMessages(
        conv.id,
        conv.title || '当前对话',
        'local',
        msgs,
        undefined,
        undefined,
        deviceId,
        {
          sourceDeviceName: localHarmonyDeviceName(),
          pendingTask,
          attachmentsByMessageId,
        },
      );
      const item = await sendConversationHandoff(req, kvStore());
      return {
        ok: true,
        handoffId: item.id,
        title: item.title ?? (conv.title || '当前对话'),
        summary: item.summary,
        messageCount: (req.messages ?? []).length,
        sourceConversationId: conv.id,
        pendingTask,
      };
    },

    delegateTask: async (
      target: 'mac' | 'cloud',
      task: string,
    ): Promise<CrossDeviceDelegateOutcome> => {
      const targetLabel: string = target === 'mac' ? 'Mac' : '云端';
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      const conn: MacGatewayConnection | null = target === 'mac' ? cfg.mac : cfg.cloud;
      if (conn === null) {
        return {
          ok: false,
          target,
          targetLabel,
          title: `${targetLabel}执行结果`,
          summary: `尚未连接 ${targetLabel}`,
          detailText: '',
          status: 'failed',
          errorCode: 'not_paired',
          message: `请先在「设置 › Amber 多终端」连接 ${targetLabel}。`,
        };
      }
      const client: MacGatewayClient = MacGatewayClient.of(conn);
      const reqId: string = `delegate-${Date.now()}-${newId().substring(0, 10)}`;
      let cursor: number = 0;
      try {
        const baseline: CloudDialogueEventsPage = await client.events(0, 1, ctx.conversationId);
        cursor = baseline.nextCursor;
      } catch (_e) {
        cursor = 0;
      }
      const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(
        await client.messages(reqId, task, ctx.conversationId),
      );
      const deadlineMs: number = Date.now() + 35_000;
      let latestReplyText: string = '';
      let terminalStatus: 'done' | 'running' | 'failed' = 'running';
      const attachments: CrossDeviceCardAttachment[] = [];

      while (Date.now() < deadlineMs) {
        await sleepMs(1200);
        try {
          const page: CloudDialogueEventsPage = await client.events(cursor, 100, ctx.conversationId);
          const sorted: CloudDialogueEvent[] = sortCloudDialogueEventsAscending(page.items);
          for (let i: number = 0; i < sorted.length; i++) {
            const ev: CloudDialogueEvent = sorted[i];
            if (ev.conversationId && ev.conversationId !== ctx.conversationId) continue;
            const matches: boolean = ev.causedByInputId || ev.causedByRequestId
              ? ev.causedByInputId === receipt.eventId || ev.causedByRequestId === receipt.requestId
              : (typeof ev.workItemId === 'string' && receipt.workItemIds.includes(ev.workItemId))
                || (typeof ev.topicId === 'string' && ev.topicId.length > 0 && ev.topicId === receipt.topicId);
            if (!matches) continue;
            if (ev.kind === 'assistant_reply' && !isUpfrontCloudAcknowledgement(ev)) {
              if (ev.text.trim().length > 0) latestReplyText = ev.text.trim();
            } else if (ev.kind === 'task_result') {
              if (ev.text.trim().length > 0) latestReplyText = ev.text.trim();
              if (ev.outcome === 'failed' || ev.outcome === 'cancelled') {
                terminalStatus = 'failed';
              } else {
                terminalStatus = 'done';
              }
            }
          }
          cursor = Math.max(cursor, page.nextCursor);
          if (terminalStatus === 'done' || terminalStatus === 'failed') break;
          if (latestReplyText.length > 0 && receipt.workItemIds.length === 0) {
            terminalStatus = 'done';
            break;
          }
        } catch (_e) {
          // 瞬时网络波动继续等到超时
        }
      }

      const detailText: string = latestReplyText.length > 0
        ? latestReplyText
        : `已将任务交给 ${targetLabel} 处理中，稍后结果会自动同步回本对话。`;
      const summary: string = detailText.length > 120
        ? `${detailText.substring(0, 119).trimEnd()}…`
        : detailText;
      return {
        ok: terminalStatus !== 'failed',
        target,
        targetLabel,
        title: `${targetLabel}执行结果`,
        summary,
        detailText,
        status: terminalStatus,
        attachments,
        sourceDeviceId: conn.gatewayId,
        sourceDeviceName: conn.name || targetLabel,
      };
    },

    receiveRelayItem: async (relayId: string): Promise<CrossDeviceRelayReceiveOutcome> => {
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) {
        return {
          ok: false,
          relayId,
          kind: 'file',
          name: '',
          mimeType: '',
          sizeBytes: 0,
          sourceDeviceId: '',
          sourceDeviceName: '',
          summary: '',
          errorCode: 'cloud_not_paired',
          message: '请先连接 Amber 云端后再接收内容。',
        };
      }
      const detail: AmberRelayItemDetail = await MacGatewayClient.of(conn).getRelayItem(relayId);
      const name: string = detail.filename ?? (detail.kind === 'image' ? 'image.jpg' : 'file.bin');
      if (detail.kind === 'image' && detail.dataBase64 !== undefined && detail.dataBase64.length > 0) {
        const imageUrl: string = await saveBase64MediaToLocalFile(
          detail.dataBase64,
          detail.mimeType,
          'image',
          name,
          ctx.conversationId,
        );
        return {
          ok: true,
          relayId: detail.id,
          kind: 'image',
          name,
          mimeType: detail.mimeType,
          sizeBytes: detail.byteSize,
          sourceDeviceId: detail.sourceDeviceId,
          sourceDeviceName: detail.sourceDeviceName,
          imageUrl,
          summary: `已收到来自 ${detail.sourceDeviceName} 的图片「${name}」`,
        };
      }
      if (detail.kind === 'file' && detail.dataBase64 !== undefined && detail.dataBase64.length > 0) {
        const localPath: string = await saveBase64MediaToLocalFile(
          detail.dataBase64,
          detail.mimeType,
          'file',
          name,
          ctx.conversationId,
        );
        return {
          ok: true,
          relayId: detail.id,
          kind: 'file',
          name,
          mimeType: detail.mimeType,
          sizeBytes: detail.byteSize,
          sourceDeviceId: detail.sourceDeviceId,
          sourceDeviceName: detail.sourceDeviceName,
          localPath,
          summary: `已接收来自 ${detail.sourceDeviceName} 的文件「${name}」（${detail.mimeType}，${detail.byteSize} 字节）`,
        };
      }
      const textVal: string = detail.text ?? '';
      return {
        ok: true,
        relayId: detail.id,
        kind: 'clipboard',
        name: '剪贴板文本',
        mimeType: detail.mimeType,
        sizeBytes: detail.byteSize,
        sourceDeviceId: detail.sourceDeviceId,
        sourceDeviceName: detail.sourceDeviceName,
        text: textVal,
        summary: textVal.length > 120 ? `${textVal.substring(0, 119)}…` : textVal,
      };
    },
  };

  return createCrossDeviceTools(port);
};
