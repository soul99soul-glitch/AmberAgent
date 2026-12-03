// CrossDeviceToolsRuntime.ets — 跨设备统一 Agent 工具集（§3）的鸿蒙平台执行适配器
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构。

import { util } from '@kit.ArkTS';
import { fileIo } from '@kit.CoreFileKit';
import type { common } from '@kit.AbilityKit';
import type {
  AgentTool,
  AmberRelayItemDetail,
  AmberRelayItemMeta,
  CloudDialogueEvent,
  CloudDialogueEventsPage,
  CloudDialogueReceipt,
  UIMessagePartCrossDeviceCard,
  Conversation,
  ConversationHandoffItem,
  ConversationHandoffCreateRequest,
  CrossDeviceCallResponse,
  CrossDeviceCardAttachment,
  CrossDeviceDelegateOutcome,
  CrossDeviceHandoffOutcome,
  CrossDeviceRelayReceiveOutcome,
  CrossDeviceScreenRecordOutcome,
  CrossDeviceScreenSnapshotOutcome,
  CrossDeviceSendFileOutcome,
  CrossDeviceToolPort,
  DeviceCapabilitiesSnapshot,
  DualSlotGatewayConfig,
  HandoffKind,
  HandoffMessageAttachment,
  HandoffOriginPointer,
  JsonObject,
  KeyValueStore,
  UIMessage,
  UIMessagePart,
  PosixWorkspaceManager,
} from '@amber/chat-domain';
import {
  AMBER_RELAY_MAX_BYTES,
  LAN_MAX_FILE_BYTES,
  buildHandoffContinuationConversation,
  buildHandoffCreateRequestFromMessages,
  buildReturnResultCrossDeviceCard,
  buildReturnResultHandoffRequest,
  createCrossDeviceTools,
  extractHandoffOriginFromConversation,
  findOnlineCloudMacDevice,
  makeResultCrossDeviceCard,
  upsertCrossDeviceCardInConversation,
  currentMessages,
  isUpfrontCloudAcknowledgement,
  newId,
  normalizeCloudDialogueReceipt,
  normalizeWorkspacePath,
  sortCloudDialogueEventsAscending,
  sameGatewaySlotPairing,
} from '@amber/chat-domain';
import { getChatKvStore, getChatRepository, getConversationRunService } from '../di/AppContainer.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  loadDualSlotGateways,
  setActiveDialogueHost,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import {
  canAcceptIncomingHandoff,
  dismissIncomingHandoff,
  getCachedOnlineDevices,
  localHarmonyDeviceName,
  loadDialogueResultAttachments,
  markCrossDeviceApiFeatureUnsupported,
  requestRemoteScreenPeek,
  requestRemoteScreenRecord,
  saveBase64MediaToLocalFile,
  sendConversationHandoff,
  sendFileWithLanFallback,
  setCachedOnlineDevices,
  type RemoteScreenPeekResult,
  type RemoteScreenRecordResult,
  type SendFileLanOrCloudOutcome,
} from './CrossDeviceWave2Runtime.ets';
import { mimeByName, readUriBytes } from './chat/ChatAttachmentIO.ets';

export interface DeviceCallOwner {
  conversationId: string;
  deviceId: string;
  deviceName: string;
}

export const deviceCallOwnerKey = (connection: MacGatewayConnection, callId: string): string =>
  `cross_device_call_v1/${connection.gatewayId}/${connection.deviceId}/${callId}`;

const PENDING_DELEGATIONS_KEY: string = 'cross_device_pending_delegations_v1';

interface PendingDelegation {
  conversationId: string;
  target: 'mac' | 'cloud';
  gatewayId: string;
  deviceId: string;
  cardId: string;
  receipt: CloudDialogueReceipt;
  cursor: number;
}

let delegationWrites: Promise<void> = Promise.resolve();
let delegationRefreshInFlight: boolean = false;

const readPendingDelegations = async (kv: KeyValueStore): Promise<PendingDelegation[]> => {
  const raw: string | null = await kv.get(PENDING_DELEGATIONS_KEY);
  return raw === null ? [] : JSON.parse(raw) as PendingDelegation[];
};

const savePendingDelegation = (kv: KeyValueStore, pending: PendingDelegation, finished: boolean): Promise<void> => {
  const write: Promise<void> = delegationWrites.then(async (): Promise<void> => {
    const entries: PendingDelegation[] = (await readPendingDelegations(kv))
      .filter((item: PendingDelegation): boolean => item.cardId !== pending.cardId);
    if (!finished) entries.push(pending);
    await kv.put(PENDING_DELEGATIONS_KEY, JSON.stringify(entries));
  });
  delegationWrites = write.catch((): void => {});
  return write;
};

const matchesDelegation = (event: CloudDialogueEvent, pending: PendingDelegation): boolean => {
  if (event.conversationId && event.conversationId !== pending.conversationId) return false;
  const receipt: CloudDialogueReceipt = pending.receipt;
  if (event.causedByInputId || event.causedByRequestId) {
    return event.causedByInputId === receipt.eventId || event.causedByRequestId === receipt.requestId;
  }
  return (typeof event.workItemId === 'string' && receipt.workItemIds.includes(event.workItemId))
    || (typeof event.topicId === 'string' && event.topicId.length > 0 && event.topicId === receipt.topicId);
};

const readDelegationOutcome = async (
  pending: PendingDelegation,
  connection: MacGatewayConnection,
): Promise<CrossDeviceDelegateOutcome> => {
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  const page: CloudDialogueEventsPage = await client.events(pending.cursor, 100, pending.conversationId);
  const targetLabel: string = pending.target === 'mac' ? 'Mac' : '云端';
  let status: 'done' | 'running' | 'failed' = 'running';
  let detailText: string = '';
  let attachments: CrossDeviceCardAttachment[] = [];
  for (const event of sortCloudDialogueEventsAscending(page.items)) {
    if (!matchesDelegation(event, pending)) continue;
    const directReply: boolean = event.kind === 'assistant_reply' && !isUpfrontCloudAcknowledgement(event)
      && pending.receipt.workItemIds.length === 0;
    const terminalTask: boolean = event.kind === 'task_result'
      && (event.outcome === 'completed' || event.outcome === 'failed' || event.outcome === 'cancelled');
    if (!directReply && !terminalTask && event.kind !== 'input_cancelled') continue;
    status = event.outcome === 'failed' || event.outcome === 'cancelled' || event.kind === 'input_cancelled'
      ? 'failed' : 'done';
    detailText = event.text.trim();
    attachments = await loadDialogueResultAttachments(event, client, pending.conversationId);
  }
  pending.cursor = Math.max(pending.cursor, page.nextCursor);
  if (detailText.length === 0) {
    detailText = status === 'done' ? `${targetLabel}已完成处理。` : (status === 'failed'
      ? `${targetLabel}未完成这项任务。` : `已交给 ${targetLabel} 处理，结果会回到本对话。`);
  }
  return {
    ok: status !== 'failed',
    target: pending.target,
    targetLabel,
    cardId: pending.cardId,
    title: `${targetLabel}执行结果`,
    summary: detailText.length > 120 ? `${detailText.substring(0, 119).trimEnd()}…` : detailText,
    detailText,
    status,
    attachments,
    sourceDeviceId: connection.gatewayId,
    sourceDeviceName: connection.name || targetLabel,
  };
};

export const refreshPendingCrossDeviceDelegations = async (kv: KeyValueStore, isForeground: () => boolean): Promise<void> => {
  if (delegationRefreshInFlight) return;
  delegationRefreshInFlight = true;
  try {
    const runService = getConversationRunService();
    const pending: PendingDelegation[] = await readPendingDelegations(kv);
    if (pending.length === 0 || !isForeground()) return;
    const config: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
    for (const item of pending) {
      if (!isForeground()) break;
      const connection: MacGatewayConnection | null = item.target === 'mac' ? config.mac : config.cloud;
      if (connection === null || connection.gatewayId !== item.gatewayId || connection.deviceId !== item.deviceId
        || runService.isBusy(item.conversationId)) continue;
      try {
        const outcome: CrossDeviceDelegateOutcome = await readDelegationOutcome(item, connection);
        if (!isForeground()) break;
        const latest: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
        if (!sameGatewaySlotPairing(item.target === 'mac' ? latest.mac : latest.cloud, connection)) continue;
        if (outcome.status === 'running') {
          await savePendingDelegation(kv, item, false);
          continue;
        }
        const card: UIMessagePartCrossDeviceCard = makeResultCrossDeviceCard({
          cardId: item.cardId,
          sourceDeviceId: connection.gatewayId,
          sourceDeviceName: outcome.sourceDeviceName ?? outcome.targetLabel,
          title: outcome.title,
          status: outcome.status,
          targetLabel: outcome.targetLabel,
          summary: outcome.summary,
          detailText: outcome.detailText,
          attachments: outcome.attachments ?? [],
        });
        let busy: boolean = false;
        await runService.mutateStoredConversation(item.conversationId, (conversation: Conversation): Conversation | null => {
          busy = runService.isBusy(item.conversationId);
          if (busy) return null;
          return upsertCrossDeviceCardInConversation(conversation, card, {
            modelId: item.target === 'mac' ? 'mac-gateway' : 'cloud-gateway',
          });
        });
        if (!busy) await savePendingDelegation(kv, item, true);
      } catch (_e) {
        // Retain the accepted request for the next foreground poll.
      }
    }
  } finally {
    delegationRefreshInFlight = false;
  }
};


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
    if (stat.size <= 0 || stat.size > LAN_MAX_FILE_BYTES) {
      throw new Error('文件为空或超过最大传输大小限制');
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
  const bytes: Uint8Array = await workspace.readBytesCapped(relPath, LAN_MAX_FILE_BYTES);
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

export const sendStoredConversationHandoff = async (
  conv: Conversation,
  kv: KeyValueStore,
  deviceId?: string,
  pendingTask?: string,
  kind: HandoffKind = 'continue',
): Promise<ConversationHandoffItem> => {
  const msgs: UIMessage[] = currentMessages(conv).filter((message: UIMessage): boolean =>
    message.role === 'user' || message.role === 'assistant').slice(-30);
  const conn: MacGatewayConnection | null = (await loadDualSlotGateways(kv)).cloud;
  const origin: HandoffOriginPointer | null = kind === 'return_result'
    ? extractHandoffOriginFromConversation(conv)
    : null;
  const resolvedTargetDeviceId: string | undefined = deviceId !== undefined && deviceId.trim().length > 0
    ? deviceId.trim()
    : (origin?.sourceDeviceId && origin.sourceDeviceId.length > 0 ? origin.sourceDeviceId : undefined);
  const attachmentsByMessageId: Record<string, HandoffMessageAttachment[]> = {};
  // 尽最大努力把最近 30 条消息里的本地附件上传为 relayId，确保 §1.3 完整上下文
  if (conn !== null) {
    const client: MacGatewayClient = MacGatewayClient.of(conn);
    for (const m of msgs) {
      const uploaded: HandoffMessageAttachment[] = [];
      for (let j: number = 0; j < m.parts.length && uploaded.length < 10; j++) {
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
            targetDeviceId: resolvedTargetDeviceId,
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
  const req: ConversationHandoffCreateRequest = kind === 'return_result' && origin !== null
    ? buildReturnResultHandoffRequest(
      origin,
      conv.id,
      conv.title || '处理结果',
      msgs,
      localHarmonyDeviceName(),
      pendingTask,
      attachmentsByMessageId,
    )
    : buildHandoffCreateRequestFromMessages(
      conv.id,
      conv.title || '当前对话',
      'local',
      msgs,
      undefined,
      undefined,
      resolvedTargetDeviceId,
      {
        kind,
        targetConversationId: origin?.sourceConversationId || undefined,
        sourceDeviceName: localHarmonyDeviceName(),
        pendingTask,
        attachmentsByMessageId,
      },
    );
  return sendConversationHandoff(req, kv, conn ?? undefined);
};

export interface AcceptHandoffConversationResult {
  ok: boolean;
  conversationId?: string;
  expired?: boolean;
}

/**
 * §1.3 接收端（聊天页 / 设置页统一复用）：下载落盘附件 → 新建带来源指针的本地续聊会话 → 写盘成功后 DELETE /v2/handoff/{id}。
 */
export const acceptIncomingHandoffConversation = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  assistantId?: string,
): Promise<AcceptHandoffConversationResult> => {
  if (!await canAcceptIncomingHandoff(item, kv)) {
    return { ok: false, expired: true };
  }
  const newConvId: string = newId();
  const attachments: Map<string, UIMessagePart> = await downloadHandoffAttachments(item, kv, newConvId);
  if (!await canAcceptIncomingHandoff(item, kv)) {
    return { ok: false, expired: true };
  }
  const newConv: Conversation = buildHandoffContinuationConversation(
    item,
    newConvId,
    assistantId,
    attachments,
  );
  await getChatRepository().save(newConv);
  await setActiveDialogueHost('local', kv);
  // 本地会话写入成功后再删除云端接力项，防止中途退出丢单
  dismissIncomingHandoff(item, kv).catch((): void => {});
  return { ok: true, conversationId: newConv.id };
};

export interface ApplyReturnResultOutcome {
  applied: boolean;
  targetConversationId: string;
  usedFallbackConversation: boolean;
}

/**
 * §1.3 原设备收到 kind="return_result" 后，下载落盘附件并以 crossDeviceCard(kind="result") 插入原对话（原对话已删则写入当前打开会话）。
 */
export const applyIncomingReturnResultHandoff = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  fallbackConversationId?: string,
): Promise<ApplyReturnResultOutcome> => {
  const repo = getChatRepository();
  const preferredId: string = (item.targetConversationId ?? '').trim();
  let destination: Conversation | null = preferredId.length > 0 ? await repo.getById(preferredId) : null;
  let usedFallback: boolean = false;
  if (destination === null && fallbackConversationId !== undefined && fallbackConversationId.trim().length > 0) {
    destination = await repo.getById(fallbackConversationId.trim());
    usedFallback = destination !== null;
  }
  if (destination === null) {
    return { applied: false, targetConversationId: '', usedFallbackConversation: false };
  }
  const destId: string = destination.id;
  const downloaded: Map<string, UIMessagePart> = await downloadHandoffAttachments(item, kv, destId);
  const cardAttachments: CrossDeviceCardAttachment[] = [];
  const seenRelays: Set<string> = new Set<string>();
  const list = item.messages.length > 0 ? item.messages : item.recentMessages;
  for (let i: number = 0; i < list.length; i++) {
    const atts: HandoffMessageAttachment[] = list[i].attachments ?? [];
    for (let j: number = 0; j < atts.length; j++) {
      const att: HandoffMessageAttachment = atts[j];
      if (seenRelays.has(att.relayId)) continue;
      seenRelays.add(att.relayId);
      const part: UIMessagePart | undefined = downloaded.get(att.relayId);
      const entry: CrossDeviceCardAttachment = {
        name: att.name,
        mimeType: att.mimeType,
        relayId: att.relayId,
      };
      if (part !== undefined) {
        if (part.type === 'image') entry.url = part.url;
        else if (part.type === 'document') {
          entry.url = part.url;
          entry.localPath = part.url.startsWith('file://') ? part.url.substring(7) : part.url;
        }
      }
      cardAttachments.push(entry);
    }
  }
  const card: UIMessagePartCrossDeviceCard = buildReturnResultCrossDeviceCard(item, cardAttachments);
  await getConversationRunService().mutateStoredConversation(destId, (latest: Conversation): Conversation | null =>
    upsertCrossDeviceCardInConversation(latest, card, { modelId: 'cloud-gateway' }),
  );
  dismissIncomingHandoff(item, kv).catch((): void => {});
  return { applied: true, targetConversationId: destId, usedFallbackConversation: usedFallback };
};

export const downloadHandoffAttachments = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  conversationId: string,
): Promise<Map<string, UIMessagePart>> => {
  const loaded: Map<string, UIMessagePart> = new Map<string, UIMessagePart>();
  const connection: MacGatewayConnection | null = (await loadDualSlotGateways(kv)).cloud;
  if (connection === null || connection.gatewayId !== item.gatewayId || connection.deviceId !== item.pairedDeviceId) {
    return loaded;
  }
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  for (const message of item.messages) {
    for (const attachment of message.attachments ?? []) {
      if (loaded.has(attachment.relayId)) continue;
      try {
        const detail: AmberRelayItemDetail = await client.getRelayItem(attachment.relayId);
        if (!detail.dataBase64 || detail.byteSize > AMBER_RELAY_MAX_BYTES) continue;
        const kind: 'image' | 'file' = detail.kind === 'image' ? 'image' : 'file';
        const url: string = await saveBase64MediaToLocalFile(
          detail.dataBase64, detail.mimeType, kind, attachment.name, conversationId);
        const part: UIMessagePart = kind === 'image'
          ? { type: 'image', url, metadata: null }
          : { type: 'document', url, fileName: attachment.name, mime: detail.mimeType, metadata: null };
        loaded.set(attachment.relayId, part);
      } catch (_e) {
        // 过期或无法读取的附件仍在来源消息里显示名称。
      }
    }
  }
  return loaded;
};

export const createEntryCrossDeviceTools = (ctx: CrossDeviceToolsContext): AgentTool[] => {
  const kvStore = (): KeyValueStore => ctx.kv ?? getChatKvStore();

  let knownDevices: DeviceCapabilitiesSnapshot[] = [];

  const resolveCloudConn = async (): Promise<MacGatewayConnection | null> => {
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
    return cfg.cloud;
  };

  const port: CrossDeviceToolPort = {
    isCloudPaired: async (): Promise<boolean> => (await resolveCloudConn()) !== null,

    isSlotPaired: async (target: 'mac' | 'cloud'): Promise<boolean> => {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      if (target === 'cloud') return cfg.cloud !== null;
      if (cfg.mac !== null) return true;
      if (cfg.cloud === null) return false;
      const devices: DeviceCapabilitiesSnapshot[] = getCachedOnlineDevices();
      if (findOnlineCloudMacDevice(devices) !== null) return true;
      try {
        const fresh: DeviceCapabilitiesSnapshot[] = await MacGatewayClient.of(cfg.cloud).getDeviceCapabilities();
        setCachedOnlineDevices(fresh);
        return findOnlineCloudMacDevice(fresh) !== null;
      } catch (_e) {
        return false;
      }
    },

    selfDeviceId: async (): Promise<string> => {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      return cfg.cloud?.deviceId ?? cfg.mac?.deviceId ?? 'harmony-local';
    },

    selfDeviceName: async (): Promise<string> => localHarmonyDeviceName(),

    cachedOnlineDevices: (): DeviceCapabilitiesSnapshot[] => getCachedOnlineDevices(),

    listDevices: async (): Promise<DeviceCapabilitiesSnapshot[]> => {
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) return [];
      knownDevices = await MacGatewayClient.of(conn).getDeviceCapabilities();
      setCachedOnlineDevices(knownDevices);
      return knownDevices;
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
        if (resp.callId.length > 0 && resp.status === 'pending') {
          const device: DeviceCapabilitiesSnapshot | undefined = knownDevices.find(
            (item: DeviceCapabilitiesSnapshot): boolean => item.deviceId === deviceId);
          const owner: DeviceCallOwner = {
            conversationId: ctx.conversationId,
            deviceId,
            deviceName: device?.deviceName ?? '远端设备',
          };
          await kvStore().put(deviceCallOwnerKey(conn, resp.callId), JSON.stringify(owner));
        }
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

    recordDeviceScreen: async (deviceId: string, seconds: number): Promise<CrossDeviceScreenRecordOutcome> => {
      const res: RemoteScreenRecordResult = await requestRemoteScreenRecord(
        deviceId,
        seconds,
        kvStore(),
        ctx.conversationId,
      );
      if (res.status !== 'ok') {
        return {
          ok: false,
          deviceId: res.deviceId,
          deviceName: res.deviceName,
          durationMs: 0,
          sizeBytes: 0,
          errorCode: res.status,
          message: res.message,
        };
      }
      return {
        ok: true,
        deviceId: res.deviceId,
        deviceName: res.deviceName,
        relayId: res.relayId,
        localPath: res.localPath,
        videoRef: res.videoRef,
        posterRef: res.posterRef,
        durationMs: res.durationMs,
        sizeBytes: res.sizeBytes,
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
      if (bytes.byteLength === 0 || bytes.byteLength > LAN_MAX_FILE_BYTES) {
        return {
          ok: false,
          relayId: '',
          name,
          mimeType,
          sizeBytes: bytes.byteLength,
          errorCode: 'file_too_large',
          message: '文件为空或超过最大传输限制。',
        };
      }
      const sent: SendFileLanOrCloudOutcome = await sendFileWithLanFallback(
        conn,
        deviceId.trim(),
        bytes,
        mimeType,
        name,
      );
      return {
        ok: true,
        relayId: sent.relayId,
        name: sent.name,
        mimeType: sent.mimeType,
        sizeBytes: sent.sizeBytes,
        localPath,
      };
    },

    handoffConversation: async (
      deviceId?: string,
      pendingTask?: string,
      kind?: HandoffKind,
    ): Promise<CrossDeviceHandoffOutcome> => {
      const conv: Conversation = ctx.getConversation();
      const item: ConversationHandoffItem = await sendStoredConversationHandoff(
        conv,
        kvStore(),
        deviceId,
        pendingTask,
        kind ?? 'continue',
      );
      return {
        ok: true,
        handoffId: item.id,
        title: item.title ?? (conv.title || '当前对话'),
        summary: item.summary,
        messageCount: item.messages.length,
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
      // §3.4 C：双配对或纯云端存在在线 Mac 设备时，交给 Mac 自动走云端 device_call(mac_run_task)
      if (target === 'mac' && cfg.cloud !== null) {
        let onlineMac: DeviceCapabilitiesSnapshot | null = findOnlineCloudMacDevice(getCachedOnlineDevices());
        if (onlineMac === null) {
          try {
            const fresh: DeviceCapabilitiesSnapshot[] = await MacGatewayClient.of(cfg.cloud).getDeviceCapabilities();
            setCachedOnlineDevices(fresh);
            onlineMac = findOnlineCloudMacDevice(fresh);
          } catch (_e) {}
        }
        if (onlineMac !== null) {
          const callResp: CrossDeviceCallResponse = await port.callDevice(
            onlineMac.deviceId,
            'mac_run_task',
            { task },
            25,
          );
          const detailText: string = callResp.error !== null
            ? callResp.error.message
            : (typeof callResp.result === 'string'
              ? callResp.result
              : JSON.stringify(callResp.result ?? { status: callResp.status }));
          const status: 'done' | 'running' | 'failed' = callResp.status === 'completed'
            ? 'done'
            : (callResp.status === 'failed' ? 'failed' : 'running');
          return {
            ok: status !== 'failed',
            target: 'mac',
            targetLabel: onlineMac.deviceName || 'Mac',
            cardId: callResp.callId.length > 0 ? `call-receipt-${callResp.callId}` : `result-mac-${newId()}`,
            title: `${onlineMac.deviceName || 'Mac'}执行结果`,
            summary: detailText.length > 120 ? `${detailText.substring(0, 119).trimEnd()}…` : detailText,
            detailText,
            status,
            sourceDeviceId: onlineMac.deviceId,
            sourceDeviceName: onlineMac.deviceName || 'Mac',
          };
        }
      }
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
      const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(
        await client.messages(reqId, task, ctx.conversationId),
      );
      const pending: PendingDelegation = {
        conversationId: ctx.conversationId,
        target,
        gatewayId: conn.gatewayId,
        deviceId: conn.deviceId,
        cardId: `result-${reqId}`,
        receipt,
        cursor: 0,
      };
      await savePendingDelegation(kvStore(), pending, false);
      const deadlineMs: number = Date.now() + 35_000;
      const initial = (): CrossDeviceDelegateOutcome => ({
        ok: true,
        target,
        targetLabel,
        cardId: pending.cardId,
        title: `${targetLabel}执行结果`,
        summary: `已交给 ${targetLabel} 处理`,
        detailText: `已交给 ${targetLabel} 处理，结果会回到本对话。`,
        status: 'running',
        sourceDeviceId: conn.gatewayId,
        sourceDeviceName: conn.name || targetLabel,
      });
      while (Date.now() < deadlineMs) {
        try {
          const outcome: CrossDeviceDelegateOutcome = await readDelegationOutcome(pending, conn);
          if (outcome.status !== 'running') return outcome;
        } catch (_e) {
          break;
        }
        await sleepMs(1200);
      }
      return initial();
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

    persistCardToConversation: async (
      card: UIMessagePartCrossDeviceCard,
      modelId?: string | null,
    ): Promise<void> => {
      await getConversationRunService().mutateStoredConversation(
        ctx.conversationId,
        (latest: Conversation): Conversation | null =>
          upsertCrossDeviceCardInConversation(latest, card, { modelId: modelId ?? null }),
      );
    },
  };

  return createCrossDeviceTools(port, getCachedOnlineDevices());
};
