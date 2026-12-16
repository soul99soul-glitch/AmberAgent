// CrossDeviceToolsRuntime.ets — 跨设备统一 Agent 工具集（§3）的鸿蒙平台执行适配器
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构。

import { activeVoiceCallFor } from './voice/VoiceCallTools.ets';
import { AWAITING_RETURNS_KEY, RECEIPT_TTL_MS, receiptReport, updateAwaitingReturn } from '@amber/chat-domain';
import type { DeviceReceipt } from '@amber/chat-domain';
import { util } from '@kit.ArkTS';
import { fileIo } from '@kit.CoreFileKit';
import type { common } from '@kit.AbilityKit';
import type {
  AgentTool,
  AmberRelayItemDetail,
  AmberRelayItemMeta,
  CloudDialogueEvent,
  CloudDialogueAttachmentInput,
  CloudDialogueEventsPage,
  CloudDialogueReceipt,
  ContinuityLocalAttachment,
  UIMessagePartCrossDeviceCard,
  Conversation,
  ConversationHandoffItem,
  ConversationHandoffCreateRequest,
  CrossDeviceCallResponse,
  CrossDeviceCardAttachment,
  CrossDeviceDelegateOutcome,
  CrossDeviceHandoffOutcome,
  CrossDeviceOutboundAction,
  CrossDeviceOutboundAuthorization,
  CrossDeviceOutboundScope,
  CrossDeviceRelayReceiveOutcome,
  CrossDeviceScreenRecordOutcome,
  CrossDeviceScreenSnapshotOutcome,
  CrossDeviceSendFileOutcome,
  CrossDeviceSendToDeviceInput,
  CrossDeviceSendToDeviceOutcome,
  CrossDeviceToolPort,
  CloudHealthDetailQuery,
  CloudHealthReadPort,
  CloudHealthSummaryQuery,
  DeviceCallScreenshot,
  OrchestrationFinalResult,
  OrchestrationStep,
  DeviceCapabilitiesSnapshot,
  DeviceSessionCheckpoint,
  DualSlotGatewayConfig,
  HandoffActiveTaskStatus,
  HandoffContinuityPacket,
  HandoffKind,
  HandoffMessageAttachment,
  HandoffOriginPointer,
  HandoffRecentMessage,
  JsonObject,
  KeyValueStore,
  PendingConversationContinuity,
  PendingRoundtripReply,
  ReturnResultDeliveryStatus,
  UIMessage,
  UIMessagePart,
  PosixWorkspaceManager,
} from '@amber/chat-domain';
import {
  AMBER_RELAY_MAX_BYTES,
  LAN_MAX_FILE_BYTES,
  buildHandoffCreateRequestFromMessages,
  buildIncomingRoundtripUserMessage,
  buildRemoteResultAssistantMessage,
  checkpointToConversationHandoffItem,
  buildReturnResultHandoffRequest,
  conversationHasPendingTools,
  createCloudHealthTools,
  createCrossDeviceTools,
  extractHandoffOriginFromConversation,
  extractMessagesAfterHandoffOrigin,
  findOnlineCloudMacDevice,
  getReturnResultTimingGate,
  isScreenCaptureTool,
  makeCheckpointContinuityId,
  makeConversation,
  makeHandoffContinuityId,
  makeHandoffCrossDeviceCard,
  updateCrossDeviceCardStatus,
  makeResultCrossDeviceCard,
  makeScreenCrossDeviceCard,
  matchesCrossDeviceOutboundAuthorization,
  findCrossDeviceCardInConversation,
  patchConversation,
  readDeviceCallResult,
  readDeviceCallScreenshot,
  readOrchestrationCardPayload,
  serializeHandoffContinuityPacket,
  splitRoundtripReplyMessages,
  toMessageNode,
  toText,
  upsertOrchestrationStep,
  upsertCrossDeviceCardInConversation,
  currentMessages,
  isUpfrontCloudAcknowledgement,
  newId,
  normalizeCloudDialogueReceipt,
  normalizeRoundtripId,
  normalizeWorkspacePath,
  sortCloudDialogueEventsAscending,
  sameGatewaySlotPairing,
} from '@amber/chat-domain';
import { resolveChatKvStore, resolveChatRepository, resolveConversationRunService } from './ChatKvStoreProvider.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadDualSlotGateways,
  setActiveDialogueHost,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import {
  buildContinuityPacketForConversation,
  getActiveChatConversationId,
  getCrossDeviceContinuityRuntime,
  getPendingRoundtripReply,
  markContinuityAutoGreeted,
  readPendingRoundtripReplies,
  readPendingConversationContinuity,
  registerCrossDeviceRoundtripTerminalHandler,
  registerIncomingHandoffHandlers,
  registerPendingRoundtripRecoveryHandler,
  savePendingConversationContinuity,
  selectHandoffConversationIfEmpty,
  updatePendingRoundtripReply,
  upsertPendingRoundtripReply,
  type CrossDeviceRoundtripTerminalPayload,
} from './CrossDeviceContinuityRuntime.ets';
import { hydrateMainConversationId } from './SpecialistBotRuntime.ets';
import { KeyedAsyncMutex } from './AtomicJsonFile.ets';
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
  screenRelayTracker,
  sendConversationHandoff,
  sendFileWithLanFallback,
  setCachedOnlineDevices,
  type RemoteScreenPeekResult,
  type RemoteScreenRecordResult,
  type SendFileLanOrCloudOutcome,
} from './CrossDeviceWave2Runtime.ets';
import { mimeByName, readUriBytes } from './chat/ChatAttachmentIO.ets';
import { compressRemoteScreenBase64IfLarge, type CompressedScreenImageResult } from './ImageCompress.ets';

const receiptMutex = new KeyedAsyncMutex();

// Wakeup synthesis waits for idle and runs runAssistantReply without a tool loop.
const deliverReceipt = (receipt: DeviceReceipt, awaitingReply: boolean): void => {
  if (activeVoiceCallFor(receipt.conversationId)?.enqueueReceipt(receipt)) return;
  if (awaitingReply) {
    resolveConversationRunService().enqueueSubAgentWakeup(receipt.conversationId, receiptReport(receipt));
  }
};

export interface DeviceCallOwner {
  expiresAt?: number;
  conversationId: string;
  deviceId: string;
  deviceName: string;
  tool?: string;
  orchestrationCardId?: string;
}

export const deviceCallOwnerKey = (connection: MacGatewayConnection, callId: string): string =>
  `cross_device_call_v1/${connection.gatewayId}/${connection.deviceId}/${callId}`;

const describeDeviceCallResult = (
  response: CrossDeviceCallResponse, owner: DeviceCallOwner,
): OrchestrationFinalResult => {
  const result: OrchestrationFinalResult = readDeviceCallResult(response.result);
  if (response.status === 'pending') {
    result.summary = `已交给 ${owner.deviceName} 处理，结果会回到本对话。`;
  } else if (response.status === 'failed') {
    const message: string = response.error?.message.trim() ?? '';
    result.summary = !message || /^(?:[a-z0-9_]+|HTTP\s+\d+)$/i.test(message)
      ? '远端设备未能完成操作。' : message;
  } else if (result.summary.length === 0) {
    result.summary = '远端设备已完成操作。';
  }
  return result;
};

const buildDeviceCallResultCard = (
  response: CrossDeviceCallResponse, owner: DeviceCallOwner,
): UIMessagePartCrossDeviceCard => {
  const detail: OrchestrationFinalResult = describeDeviceCallResult(response, owner);
  return makeResultCrossDeviceCard({
    cardId: `call-receipt-${response.callId}`,
    sourceDeviceId: owner.deviceId,
    sourceDeviceName: owner.deviceName,
    title: `${owner.deviceName}执行结果`,
    status: response.status === 'completed' ? 'done' : (response.status === 'failed' ? 'failed' : 'running'),
    targetLabel: owner.deviceName,
    summary: detail.summary.length > 120 ? `${detail.summary.substring(0, 119)}…` : detail.summary,
    detailText: detail.summary,
    attachments: detail.attachments,
  });
};

const conversationHasMessageId = (conv: Conversation, messageId: string): boolean => {
  for (let i: number = 0; i < conv.messageNodes.length; i++) {
    const msgs: UIMessage[] = conv.messageNodes[i].messages;
    for (let j: number = 0; j < msgs.length; j++) {
      if (msgs[j].id === messageId) return true;
    }
  }
  return false;
};

const downloadCardAttachmentsBestEffort = async (
  attachments: CrossDeviceCardAttachment[],
  connection: MacGatewayConnection,
  conversationId: string,
): Promise<CrossDeviceCardAttachment[]> => {
  if (attachments.length === 0) return [];
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  const out: CrossDeviceCardAttachment[] = [];
  for (let i: number = 0; i < attachments.length; i++) {
    const att: CrossDeviceCardAttachment = attachments[i];
    if ((att.url !== undefined && att.url.length > 0) || (att.localPath !== undefined && att.localPath.length > 0)) {
      out.push(att);
      continue;
    }
    if (att.relayId === undefined || att.relayId.trim().length === 0) continue;
    try {
      const detail: AmberRelayItemDetail = await client.getRelayItem(att.relayId);
      if (!detail.dataBase64 || detail.byteSize > AMBER_RELAY_MAX_BYTES) continue;
      const kind: 'image' | 'file' = detail.kind === 'image' || detail.mimeType.startsWith('image/') ? 'image' : 'file';
      const savedUrl: string = await saveBase64MediaToLocalFile(
        detail.dataBase64,
        detail.mimeType || att.mimeType,
        kind,
        att.name || detail.filename || (kind === 'image' ? 'image.jpg' : 'file.bin'),
        conversationId,
      );
      const savedPath: string = savedUrl.startsWith('file://') ? savedUrl.substring(7) : savedUrl;
      out.push({
        name: att.name || detail.filename || '附件',
        mimeType: detail.mimeType || att.mimeType,
        relayId: att.relayId,
        url: savedUrl,
        localPath: savedPath,
        sizeBytes: detail.byteSize,
      });
    } catch (_e) {
      // 单附件失败不阻塞正文回写
    }
  }
  return out;
};

export const persistCloudDeviceCallReceipt = async (
  response: CrossDeviceCallResponse, connection: MacGatewayConnection, kv: KeyValueStore, notify: boolean = true,
): Promise<void> => {
  if (response.status === 'pending') return;
  const key: string = deviceCallOwnerKey(connection, response.callId);
  await receiptMutex.withLock(key, (): Promise<void> => persistOwnedCallReceipt(response, connection, kv, key, notify));
};

const persistOwnedCallReceipt = async (
  response: CrossDeviceCallResponse, connection: MacGatewayConnection, kv: KeyValueStore, key: string, notify: boolean,
): Promise<void> => {
  const raw: string | null = await kv.get(key);
  if (raw === null) return;
  const owner: DeviceCallOwner = JSON.parse(raw) as DeviceCallOwner;
  const screenshot: DeviceCallScreenshot | null = readDeviceCallScreenshot(owner.tool ?? '', response.result);
  if (screenshot !== null) screenRelayTracker.remember(screenshot.relayId);
  const result: OrchestrationFinalResult = describeDeviceCallResult(response, owner);
  const screenResult: JsonObject | null = owner.tool === 'screen.record' && response.status === 'completed'
    ? response.result as JsonObject : null;
  let localPoster: string | undefined;
  const poster = screenResult?.['posterRef'];
  if (typeof poster === 'string' && poster.length > 0) {
    screenRelayTracker.remember(poster);
    try {
      const item: AmberRelayItemDetail = await MacGatewayClient.of(connection).getRelayItem(poster);
      if (item.kind === 'image' && item.dataBase64) {
        localPoster = await saveBase64MediaToLocalFile(item.dataBase64, item.mimeType, 'image',
          item.filename ?? 'screen-poster.jpg', owner.conversationId);
      }
    } catch (_e) {
      // The video remains available independently of its optional poster.
    }
  }
  const localAttachments: CrossDeviceCardAttachment[] = screenResult !== null
    ? []
    : await downloadCardAttachmentsBestEffort(result.attachments, connection, owner.conversationId);
  const saved = await resolveConversationRunService().mutateStoredConversation(owner.conversationId,
    (latest: Conversation): Conversation | null => {
      const orchestration: UIMessagePartCrossDeviceCard | null = owner.orchestrationCardId
        ? findCrossDeviceCardInConversation(latest, owner.orchestrationCardId) : null;
      if (orchestration !== null) {
        const step: OrchestrationStep | undefined = readOrchestrationCardPayload(orchestration).steps.find(
          (entry: OrchestrationStep): boolean => entry.callId === response.callId);
        if (step !== undefined) {
          if (step.status === 'done' || step.status === 'failed') return null;
          step.status = response.status === 'completed' ? 'done' : 'failed';
          step.outputSummary = result.summary;
          const resultObject: JsonObject | null = response.result !== null && typeof response.result === 'object'
            && !Array.isArray(response.result) ? response.result as JsonObject : null;
          const relayId = resultObject?.['relayId'];
          step.relayId = typeof relayId === 'string' ? relayId : (result.attachments[0]?.relayId ?? null);
          return upsertCrossDeviceCardInConversation(latest, upsertOrchestrationStep(
            orchestration, step, undefined, result,
          ));
        }
      }
      if (screenResult !== null) {
        const video = screenResult['relayId'];
        const duration = screenResult['durationMs'];
        if (typeof video === 'string') {
          const card: UIMessagePartCrossDeviceCard = makeScreenCrossDeviceCard({
            cardId: `call-receipt-${response.callId}`, sourceDeviceId: owner.deviceId, sourceDeviceName: owner.deviceName,
            title: `${owner.deviceName} 的屏幕录制`, status: 'done', videoRef: video,
            posterRef: localPoster ?? (typeof poster === 'string' ? poster : undefined),
            durationMs: typeof duration === 'number' ? duration : undefined,
          });
          return upsertCrossDeviceCardInConversation(latest, card, { modelId: 'cloud-gateway' });
        }
      }
      // 拍板 #3 + §5.2：异步完成的跨端任务直接作为带来源署名的普通 Agent 消息落回原对话，不写 result 卡片
      const replyId: string = `xdev-call-${response.callId}`;
      if (conversationHasMessageId(latest, replyId)) return null;
      const existingLegacy = findCrossDeviceCardInConversation(latest, `call-receipt-${response.callId}`);
      if (existingLegacy !== null && (existingLegacy.status === 'done' || existingLegacy.status === 'failed')) return null;
      const msg: UIMessage = buildRemoteResultAssistantMessage({
        messageId: replyId,
        sourceDeviceName: owner.deviceName,
        modelId: owner.tool === 'mac_run_task' ? 'mac-gateway' : `device:${owner.deviceName}`,
        text: result.summary,
        attachments: localAttachments,
      });
      return patchConversation(latest, {
        messageNodes: latest.messageNodes.concat([toMessageNode(msg)]),
      });
    });
  await kv.delete(key);
  if (saved !== null && notify) {
    deliverReceipt({
      conversationId: owner.conversationId, messageId: `xdev-call-${response.callId}`,
      source: owner.deviceName, status: response.status === 'failed' ? 'failed' : 'completed',
      summary: result.summary,
    }, (owner.expiresAt ?? 0) > Date.now());
  }
};

const submitCloudMacTask = async (
  connection: MacGatewayConnection, device: DeviceCapabilitiesSnapshot, conversationId: string,
  text: string, kv: KeyValueStore, attachments?: CloudDialogueAttachmentInput[],
  recordInput?: (callId: string) => Promise<void>,
): Promise<CrossDeviceDelegateOutcome> => {
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  const inputRelayIds: string[] = [];
  for (const attachment of attachments ?? []) {
    if (attachment.dataBase64 === undefined) throw new Error('附件无法读取，请重新选择');
    const relay: AmberRelayItemMeta = await client.createRelayItem({
      kind: attachment.mimeType.startsWith('image/') ? 'image' : 'file',
      mimeType: attachment.mimeType, filename: attachment.filename, dataBase64: attachment.dataBase64,
      targetDeviceId: device.deviceId,
    });
    inputRelayIds.push(relay.id);
  }
  const current: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  if (!sameGatewaySlotPairing(current.cloud, connection)) throw new Error('云端连接已切换，请重新发送');
  const response: CrossDeviceCallResponse = await client.createDeviceCall(device.deviceId, {
    tool: 'mac_run_task',
    arguments: { task: text || '请处理附件', inputRelayIds },
    waitSeconds: 0,
    conversationId,
  });
  const owner: DeviceCallOwner = {
    expiresAt: Date.now() + RECEIPT_TTL_MS, conversationId, deviceId: device.deviceId, deviceName: device.deviceName,
    tool: 'mac_run_task' };
  if (recordInput !== undefined) await recordInput(response.callId);
  const result: OrchestrationFinalResult = describeDeviceCallResult(response, owner);
  if (response.status === 'pending') {
    await kv.put(deviceCallOwnerKey(connection, response.callId), JSON.stringify(owner));
    // A fast completion can arrive before the local owner exists.
    client.getDeviceCall(response.callId).then((currentResp: CrossDeviceCallResponse): Promise<void> =>
      persistCloudDeviceCallReceipt(currentResp, connection, kv)).catch((): void => {});
  } else {
    const localAtts: CrossDeviceCardAttachment[] = await downloadCardAttachmentsBestEffort(
      result.attachments, connection, conversationId,
    );
    const replyId: string = `xdev-call-${response.callId}`;
    const msg: UIMessage = buildRemoteResultAssistantMessage({
      messageId: replyId,
      sourceDeviceName: owner.deviceName,
      modelId: 'mac-gateway',
      text: result.summary,
      attachments: localAtts,
    });
    await resolveConversationRunService().mutateStoredConversation(conversationId, (latest: Conversation): Conversation | null => {
      if (conversationHasMessageId(latest, replyId)) return null;
      return patchConversation(latest, { messageNodes: latest.messageNodes.concat([toMessageNode(msg)]) });
    });
  }
  return {
    ok: response.status !== 'failed', target: 'mac', targetLabel: owner.deviceName, cardId: `call-receipt-${response.callId}`,
    title: `${owner.deviceName}执行结果`, summary: result.summary, detailText: result.summary,
    status: response.status === 'completed' ? 'done' : (response.status === 'failed' ? 'failed' : 'running'),
    attachments: result.attachments, sourceDeviceId: owner.deviceId, sourceDeviceName: owner.deviceName, persisted: true,
  };
};

export const trySubmitCloudMacTask = async (
  connection: MacGatewayConnection | null, conversationId: string, task: string, kv: KeyValueStore,
  attachments?: CloudDialogueAttachmentInput[], recordInput?: (callId: string) => Promise<void>,
): Promise<CrossDeviceDelegateOutcome | null> => {
  if (connection === null) return null;
  const devices: DeviceCapabilitiesSnapshot[] = await MacGatewayClient.of(connection).getDeviceCapabilities()
    .catch((): DeviceCapabilitiesSnapshot[] => []);
  const mac: DeviceCapabilitiesSnapshot | null = findOnlineCloudMacDevice(devices);
  if (mac === null) return null;
  try {
    return await submitCloudMacTask(connection, mac, conversationId, task, kv, attachments, recordInput);
  } catch (e) {
    if (e instanceof MacGatewayError && e.kind === 'unauthorized') {
      await clearRevokedGatewayPairing(kv, connection);
    }
    if (e instanceof MacGatewayError) throw new Error('无法把任务交给 Mac，请检查云端连接和 Mac 的状态后重试。');
    throw e instanceof Error ? e : new Error('无法把任务交给 Mac。');
  }
};

const preserveSettledOrchestrationSteps = (
  conversation: Conversation, card: UIMessagePartCrossDeviceCard,
): UIMessagePartCrossDeviceCard => {
  if (card.kind !== 'orchestration') return card;
  const previous = findCrossDeviceCardInConversation(conversation, card.cardId);
  if (previous === null) return card;
  const before = readOrchestrationCardPayload(previous);
  const after = readOrchestrationCardPayload(card);
  let updated: UIMessagePartCrossDeviceCard = card;
  for (const step of before.steps) {
    if (step.status !== 'done' && step.status !== 'failed') continue;
    const next: OrchestrationStep | undefined = after.steps.find(
      (candidate: OrchestrationStep): boolean => candidate.stepId === step.stepId);
    if (next !== undefined && next.status !== 'done' && next.status !== 'failed') {
      updated = upsertOrchestrationStep(updated, step, undefined, after.finalResult ?? before.finalResult);
    }
  }
  return updated;
};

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

const persistDelegationOutcome = async (
  kv: KeyValueStore, item: PendingDelegation, outcome: CrossDeviceDelegateOutcome,
): Promise<void> => {
  const replyId: string = `xdev-delegate-${item.cardId}`;
  const replyMsg: UIMessage = buildRemoteResultAssistantMessage({
    messageId: replyId,
    sourceDeviceName: outcome.sourceDeviceName ?? outcome.targetLabel,
    modelId: item.target === 'mac' ? 'mac-gateway' : 'cloud-gateway',
    text: outcome.detailText,
    attachments: outcome.attachments ?? [],
  });
  await resolveConversationRunService().mutateStoredConversation(
    item.conversationId, (conversation: Conversation): Conversation | null => {
      if (conversationHasMessageId(conversation, replyId)) return null;
      return patchConversation(conversation, {
        messageNodes: conversation.messageNodes.concat([toMessageNode(replyMsg)]),
      });
    },
  );
  await savePendingDelegation(kv, item, true);
};

export const refreshPendingCrossDeviceDelegations = async (kv: KeyValueStore, isForeground: () => boolean): Promise<void> => {
  if (delegationRefreshInFlight) return;
  delegationRefreshInFlight = true;
  try {
    const runService = resolveConversationRunService();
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
        await persistDelegationOutcome(kv, item, outcome);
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
  authorization?: CrossDeviceOutboundAuthorization,
): Promise<ConversationHandoffItem> => {
  const requestedDeviceId: string = deviceId?.trim() ?? '';
  const expectedAction: CrossDeviceOutboundAction = kind === 'return_result'
    ? 'handoff_return_result'
    : 'handoff_continue';
  const expectedScope: CrossDeviceOutboundScope = kind === 'return_result'
    ? 'return_result_to_origin'
    : 'conversation_history_and_attachments';
  if (!matchesCrossDeviceOutboundAuthorization(
    authorization,
    expectedAction,
    expectedScope,
    conv.id,
    requestedDeviceId || (kind === 'return_result' ? authorization?.target : undefined),
    kind === 'return_result' ? authorization?.targetConversationId : undefined,
  )) {
    throw new Error('需要你先确认接力目标与发送范围后，才能发送本机对话。');
  }
  const origin: HandoffOriginPointer | null = kind === 'return_result'
    ? extractHandoffOriginFromConversation(conv)
    : null;
  let resolvedTargetDeviceId: string | undefined;
  if (kind === 'return_result') {
    const originDeviceId: string = origin !== null ? origin.sourceDeviceId.trim() : '';
    const originConvId: string = origin !== null ? origin.sourceConversationId.trim() : '';
    if (originDeviceId.length === 0 || originConvId.length === 0) {
      throw new Error('找不到这次接力的原设备和原会话，无法回传结果。');
    }
    if ((requestedDeviceId.length > 0 && requestedDeviceId !== originDeviceId)
      || (authorization?.target !== undefined && authorization.target !== originDeviceId)
      || (authorization?.targetConversationId !== undefined && authorization.targetConversationId !== originConvId)) {
      throw new Error('结果回传只能发回原设备和原会话。');
    }
    resolvedTargetDeviceId = originDeviceId;
  } else {
    resolvedTargetDeviceId = requestedDeviceId.length > 0 ? requestedDeviceId : undefined;
  }
  const history: UIMessage[] = currentMessages(conv);
  let msgs: UIMessage[];
  if (kind === 'return_result') {
    msgs = extractMessagesAfterHandoffOrigin(history, origin);
    if (msgs.length === 0 && !pendingTask?.trim()) throw new Error('当前还没有可带回的助手结果。');
  } else {
    msgs = history.filter((message: UIMessage): boolean =>
      message.role === 'user' || message.role === 'assistant').slice(-30);
  }
  const conn: MacGatewayConnection | null = (await loadDualSlotGateways(kv)).cloud;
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
          uploaded.push({ relayId: meta.id, mimeType: meta.mimeType, name: meta.filename ?? name, partIndex: j });
        } catch (_e) {
          // 单个附件上传失败不阻断文本接力
        }
      }
      if (uploaded.length > 0) attachmentsByMessageId[m.id] = uploaded;
    }
  }
  const run = resolveConversationRunService().snapshot(conv.id);
  const taskStatus: HandoffActiveTaskStatus = run?.awaitingTools === true ? 'waiting_approval'
    : (run?.sending === true ? 'running' : 'idle');
  const continuity: HandoffContinuityPacket | undefined = kind === 'return_result'
    ? undefined
    : await buildContinuityPacketForConversation(
      conv,
      kv,
      'explicit_handoff',
      pendingTask,
      attachmentsByMessageId,
      taskStatus,
      run?.liveActivity?.title,
    ).catch((): undefined => undefined);
  const req: ConversationHandoffCreateRequest = kind === 'return_result' && origin !== null
    ? buildReturnResultHandoffRequest(
      origin,
      conv.id,
      '处理结果',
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
        continuity,
      },
    );
  return sendConversationHandoff(req, kv, conn ?? undefined);
};

export interface AcceptHandoffConversationResult {
  ok: boolean;
  conversationId?: string;
  continuityId?: string;
  expired?: boolean;
}

const inFlightHandoffAccepts: Set<string> = new Set<string>();
const handoffAcceptMutex: KeyedAsyncMutex = new KeyedAsyncMutex();
const HANDOFF_DESTINATIONS_KEY: string = 'xdev_handoff_destinations_v1';

interface HandoffDestination {
  conversationId: string;
  expiresAtMs: number;
}

const resolveExplicitHandoffDestination = (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  targetConversationId?: string,
  assistantId?: string,
  continuityId?: string,
): Promise<Conversation> => {
  return handoffAcceptMutex.withLock(HANDOFF_DESTINATIONS_KEY, async (): Promise<Conversation> => {
    const raw: string | null = await kv.get(HANDOFF_DESTINATIONS_KEY);
    const stored: Record<string, HandoffDestination> = raw === null
      ? {} : JSON.parse(raw) as Record<string, HandoffDestination>;
    const destinations: Record<string, HandoffDestination> = {};
    const key: string = continuityId ?? makeHandoffContinuityId(item.id);
    const now: number = Date.now();
    for (const id of Object.keys(stored)) {
      if (stored[id].expiresAtMs > now) destinations[id] = stored[id];
    }
    // 进程在落盘和回执之间退出时，重投仍落到原目的地。
    const previous: HandoffDestination | undefined = destinations[key];
    if (previous !== undefined) {
      const original: Conversation | null = await resolveChatRepository().getById(previous.conversationId);
      if (original !== null) return original;
    }
    const target: Conversation = await resolveTargetConversationForHandoff(kv, targetConversationId, assistantId);
    destinations[key] = { conversationId: target.id, expiresAtMs: item.localExpiresAtMs ?? item.expiresAtMs };
    await kv.put(HANDOFF_DESTINATIONS_KEY, JSON.stringify(destinations));
    return target;
  });
};

const resolveTargetConversationForHandoff = async (
  kv: KeyValueStore,
  targetConversationId?: string,
  assistantId?: string,
): Promise<Conversation> => {
  const repo = resolveChatRepository();
  const candidates: string[] = [];
  const explicit: string = (targetConversationId ?? '').trim();
  if (explicit.length > 0) candidates.push(explicit);
  const active: string = getActiveChatConversationId();
  if (active.length > 0 && candidates.indexOf(active) < 0) candidates.push(active);
  const mainId: string = await hydrateMainConversationId(kv);
  if (mainId.length > 0 && candidates.indexOf(mainId) < 0) candidates.push(mainId);

  for (let i: number = 0; i < candidates.length; i++) {
    const found: Conversation | null = await repo.getById(candidates[i]);
    if (found !== null) {
      selectHandoffConversationIfEmpty(found.id);
      return found;
    }
    const seeded: Conversation | null = await resolveConversationRunService()
      .mutateStoredConversation(candidates[i], (latest: Conversation): Conversation => latest)
      .catch((): null => null);
    if (seeded !== null) {
      return seeded;
    }
  }
  // §1.1 当前无打开对话时：静默新建空本地对话并设为当前对话，再走同一套当前对话内接续
  const convId: string = newId();
  const blank: Conversation = makeConversation(convId, [], { assistantId });
  await repo.save(blank);
  selectHandoffConversationIfEmpty(blank.id);
  return blank;
};

interface DownloadedHandoffAttachments {
  byRelayId: Map<string, UIMessagePart>;
  localAttachments: ContinuityLocalAttachment[];
  cardAttachments: CrossDeviceCardAttachment[];
}

const downloadHandoffAttachmentsBestEffort = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  conversationId: string,
): Promise<DownloadedHandoffAttachments> => {
  const byRelayId: Map<string, UIMessagePart> = new Map<string, UIMessagePart>();
  const localAttachments: ContinuityLocalAttachment[] = [];
  const cardAttachments: CrossDeviceCardAttachment[] = [];
  const connection: MacGatewayConnection | null = (await loadDualSlotGateways(kv)).cloud;
  if (connection === null || connection.gatewayId !== item.gatewayId || connection.deviceId !== item.pairedDeviceId) {
    return { byRelayId, localAttachments, cardAttachments };
  }
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  const messages: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  const seenRelays: Set<string> = new Set<string>();
  for (const message of messages) {
    for (const attachment of message.attachments ?? []) {
      if (seenRelays.has(attachment.relayId)) continue;
      seenRelays.add(attachment.relayId);
      try {
        const detail: AmberRelayItemDetail = await client.getRelayItem(attachment.relayId);
        if (!detail.dataBase64 || detail.byteSize > AMBER_RELAY_MAX_BYTES) continue;
        const kind: 'image' | 'file' = detail.kind === 'image' ? 'image' : 'file';
        const url: string = await saveBase64MediaToLocalFile(
          detail.dataBase64, detail.mimeType, kind, attachment.name, conversationId,
        );
        const localPath: string = url.startsWith('file://') ? url.substring(7) : url;
        const part: UIMessagePart = kind === 'image'
          ? { type: 'image', url, metadata: null }
          : { type: 'document', url, fileName: attachment.name, mime: detail.mimeType, metadata: null };
        byRelayId.set(attachment.relayId, part);
        localAttachments.push({ name: attachment.name, mimeType: detail.mimeType, localPath });
        cardAttachments.push({
          name: attachment.name,
          mimeType: detail.mimeType,
          relayId: attachment.relayId,
          url,
          localPath,
          sizeBytes: detail.byteSize,
        });
      } catch (_e) {
        // §1.1 单附件失败不阻塞文本接力
      }
    }
  }
  return { byRelayId, localAttachments, cardAttachments };
};

const applyContinuityMarkerAndGreet = async (
  targetConv: Conversation,
  item: ConversationHandoffItem,
  continuityId: string,
  markerCardId: string,
  kv: KeyValueStore,
  localAttachments: ContinuityLocalAttachment[],
  cardAttachments: CrossDeviceCardAttachment[],
  isExplicitHandoff: boolean,
): Promise<AcceptHandoffConversationResult> => {
  const convId: string = targetConv.id;
  const runService = resolveConversationRunService();
  const sourceName: string = item.sourceDeviceName.trim() || '其他设备';
  const topicTitle: string = (item.title ?? item.continuity?.topicTitle ?? '').trim();
  const messages: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  const downloadedIds: Set<string> = new Set<string>();
  for (const attachment of cardAttachments) {
    if (attachment.relayId !== undefined) downloadedIds.add(attachment.relayId);
  }
  const missingAttachment: boolean = messages.some((message: HandoffRecentMessage): boolean =>
    message.attachments?.some((attachment: HandoffMessageAttachment): boolean => !downloadedIds.has(attachment.relayId)) === true);

  const markerCard: UIMessagePartCrossDeviceCard = makeHandoffCrossDeviceCard({
    cardId: markerCardId,
    sourceDeviceId: item.sourceDeviceId,
    sourceDeviceName: sourceName,
    title: topicTitle,
    status: 'done',
    createdAt: item.createdAtMs > 0 ? item.createdAtMs : Date.now(),
    handoffId: item.id,
    direction: 'in',
    summary: missingAttachment ? `有附件未能下载。\n${item.summary}` : item.summary,
    messageCount: messages.length,
    sourceConversationId: item.sourceConversationId ?? item.conversationId ?? '',
    pendingTask: item.pendingTask,
    slot: item.slot ?? 'cloud',
    gatewayId: item.gatewayId,
    pairedDeviceId: item.pairedDeviceId,
    continuity: item.continuity === undefined ? undefined : serializeHandoffContinuityPacket(item.continuity),
    localAttachments: cardAttachments,
    expiresAt: item.localExpiresAtMs ?? item.expiresAtMs,
  });

  await setActiveDialogueHost('local', kv);
  let markerAlreadySaved: boolean = false;
  const saved: Conversation | null = await runService.mutateStoredConversation(
    convId, async (latest: Conversation): Promise<Conversation | null> => {
      if (findCrossDeviceCardInConversation(latest, markerCardId) !== null) {
        markerAlreadySaved = true;
        return null;
      }
      await savePendingConversationContinuity(convId, item, kv, continuityId, localAttachments);
      const oldCard: UIMessagePartCrossDeviceCard | null = findCrossDeviceCardInConversation(latest, `handoff-in-${item.id}`);
      const cleaned: Conversation = oldCard?.status === 'pending'
        ? upsertCrossDeviceCardInConversation(latest, updateCrossDeviceCardStatus(oldCard, 'expired')) : latest;
      return upsertCrossDeviceCardInConversation(cleaned, markerCard, { modelId: null });
    });
  if (saved === null && !markerAlreadySaved) throw new Error('接力尚未保存到本地对话');
  // 本地落盘成功后，再删除云端接力项并清理顶栏候选（防丢单）
  if (isExplicitHandoff) {
    await dismissIncomingHandoff(item, kv);
    getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${item.id}`);
  } else {
    getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`cp:${item.sourceDeviceId}:${item.createdAtMs}`);
  }
  // §2 落盘后立即触发 Agent 主动接话（进程内锁 + 持久化 autoGreeted 双重防重）
  if (!markerAlreadySaved) {
    runService.enqueueHandoffAutoGreet(convId, continuityId, sourceName).catch((): void => {});
  }
  return { ok: true, conversationId: convId, continuityId };
};

/**
 * §1.1 唯一接续入口：在当前对话内接续显式接力（不新建对话、不复制历史消息），
 * 下载附件落盘 → 写一行来源标记 → 更新持久 activeContinuity → DELETE 云端项 → 触发主动接话一次。
 */
export const continueHandoffInConversation = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  targetConversationId?: string,
  assistantId?: string,
): Promise<AcceptHandoffConversationResult> => {
  if (item.kind === 'return_result') {
    const status: ReturnResultDeliveryStatus = await handleIncomingReturnResultHandoff(item, kv);
    return { ok: status !== 'failed', conversationId: item.targetConversationId };
  }
  if (item.autoReturn === true) {
    return await ingestCrossDeviceRoundtripHandoff(item, kv, targetConversationId, assistantId);
  }
  const continuityId: string = makeHandoffContinuityId(item.id);
  return handoffAcceptMutex.withLock(continuityId, async (): Promise<AcceptHandoffConversationResult> => {
    if (!await canAcceptIncomingHandoff(item, kv)) {
      if (await canAcceptIncomingHandoff(item, kv, true)) await dismissIncomingHandoff(item, kv);
      return { ok: false, expired: true };
    }
    const targetConv: Conversation = await resolveExplicitHandoffDestination(item, kv, targetConversationId, assistantId);
    const markerCardId: string = `handoff:continued:${item.id}`;
    if (findCrossDeviceCardInConversation(targetConv, markerCardId) !== null) {
      await dismissIncomingHandoff(item, kv);
      getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${item.id}`);
      return { ok: true, conversationId: targetConv.id, continuityId };
    }
    const downloaded: DownloadedHandoffAttachments = await downloadHandoffAttachmentsBestEffort(item, kv, targetConv.id);
    if (!await canAcceptIncomingHandoff(item, kv)) {
      return { ok: false, expired: true };
    }
    return await applyContinuityMarkerAndGreet(
      targetConv,
      item,
      continuityId,
      markerCardId,
      kv,
      downloaded.localAttachments,
      downloaded.cardAttachments,
      true,
    );
  });
};

const ROUNDTRIP_RETURN_RETRY_DELAYS_MS: ReadonlyArray<number> = [2000, 6000, 15000];
const inFlightRoundtripReturns: Set<string> = new Set<string>();
let roundtripRecoveryInFlight: boolean = false;

const clipPlainText = (raw: string, maxChars: number): string => {
  const clean: string = raw.trim();
  if (clean.length <= maxChars) return clean;
  const end: number = maxChars - 1;
  const lastUnit: number = clean.charCodeAt(end - 1);
  return `${clean.substring(0, lastUnit >= 0xd800 && lastUnit <= 0xdbff ? end - 1 : end).trimEnd()}…`;
};

const uploadRoundtripAttachmentsBestEffort = async (
  paths: ReadonlyArray<string>,
  conn: MacGatewayConnection,
  targetDeviceId?: string,
): Promise<HandoffMessageAttachment[]> => {
  const out: HandoffMessageAttachment[] = [];
  if (paths.length === 0) return out;
  const client: MacGatewayClient = MacGatewayClient.of(conn);
  for (let i: number = 0; i < paths.length && out.length < 4; i++) {
    const rawPath: string = paths[i].trim();
    if (rawPath.length === 0) continue;
    try {
      const uri: string = rawPath.startsWith('file://') ? rawPath : `file://${rawPath}`;
      const bytes: Uint8Array = readUriBytes(uri);
      if (bytes.byteLength === 0 || bytes.byteLength > AMBER_RELAY_MAX_BYTES) continue;
      const name: string = basenameOf(rawPath) || 'file.bin';
      const mimeType: string = mimeByName(name) || 'application/octet-stream';
      const dataBase64: string = await new util.Base64Helper().encodeToString(bytes);
      const meta: AmberRelayItemMeta = await client.createRelayItem({
        kind: mimeType.startsWith('image/') ? 'image' : 'file',
        mimeType,
        filename: name,
        dataBase64,
        targetDeviceId,
        ttlSeconds: 900,
      });
      out.push({
        relayId: meta.id,
        mimeType: meta.mimeType,
        name: meta.filename ?? name,
      });
    } catch (_e) {
      // 单附件上传失败不阻塞回传正文
    }
  }
  return out;
};

const postPendingRoundtripReturnResult = async (
  record: PendingRoundtripReply,
  kv: KeyValueStore,
  retryDelaysMs: ReadonlyArray<number>,
): Promise<boolean> => {
  const targetTerminalState: 'returned' | 'failed' = record.returnFailed === true ? 'failed' : 'returned';
  if (record.sourceDeviceId.trim().length === 0 || record.sourceConversationId.trim().length === 0) {
    await updatePendingRoundtripReply(record.roundtripId, (existing: PendingRoundtripReply): PendingRoundtripReply => {
      existing.state = 'failed';
      return existing;
    }, kv);
    return false;
  }
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  const conn: MacGatewayConnection | null = record.endpointRole === 'mac' ? cfg.mac : cfg.cloud;
  if (conn === null) return false;
  if (record.gatewayId !== undefined && record.gatewayId.length > 0 && conn.gatewayId !== record.gatewayId) return false;
  if (record.pairingDeviceId.length > 0 && conn.deviceId !== record.pairingDeviceId) return false;

  const selfName: string = localHarmonyDeviceName();
  const bodyText: string = (record.replyText ?? '').trim();
  const uploadedAttachments: HandoffMessageAttachment[] = targetTerminalState === 'returned'
    ? await uploadRoundtripAttachmentsBestEffort(record.replyAttachmentPaths, conn, record.sourceDeviceId)
    : [];
  const wireMessages: HandoffRecentMessage[] = splitRoundtripReplyMessages(bodyText, uploadedAttachments);
  const summaryText: string = clipPlainText(
    bodyText.length > 0 ? bodyText : (uploadedAttachments.length > 0 ? `${selfName}发回了附件` : `${selfName}已完成处理`),
    800,
  );
  const req: ConversationHandoffCreateRequest = {
    kind: 'return_result',
    roundtripId: record.roundtripId,
    autoReturn: false,
    host: 'local',
    sourceConversationId: record.conversationId,
    conversationId: record.conversationId,
    sourceDeviceName: selfName,
    targetDeviceId: record.sourceDeviceId,
    targetConversationId: record.sourceConversationId,
    title: '处理结果',
    summary: summaryText,
    messages: wireMessages,
    recentMessages: wireMessages,
  };

  const maxAttempts: number = 1 + retryDelaysMs.length;
  for (let attempt: number = 0; attempt < maxAttempts; attempt++) {
    if (attempt > 0) {
      await sleepMs(retryDelaysMs[attempt - 1]);
    }
    try {
      await sendConversationHandoff(req, kv, conn);
      await updatePendingRoundtripReply(record.roundtripId, (existing: PendingRoundtripReply): PendingRoundtripReply => {
        existing.state = targetTerminalState;
        existing.returnAttempts = existing.returnAttempts + 1;
        return existing;
      }, kv);
      return true;
    } catch (_e) {
      await updatePendingRoundtripReply(record.roundtripId, (existing: PendingRoundtripReply): PendingRoundtripReply => {
        existing.returnAttempts = existing.returnAttempts + 1;
        return existing;
      }, kv);
      if (Date.now() >= record.expiresAtMs) break;
    }
  }
  if (Date.now() >= record.expiresAtMs) {
    await updatePendingRoundtripReply(record.roundtripId, (existing: PendingRoundtripReply): PendingRoundtripReply => {
      if (existing.state !== 'returned') existing.state = 'failed';
      return existing;
    }, kv);
  }
  return false;
};

export const sendPendingRoundtripReturnResult = async (
  record: PendingRoundtripReply,
  kv: KeyValueStore,
  retryDelaysMs: ReadonlyArray<number> = [],
): Promise<boolean> => {
  if (inFlightRoundtripReturns.has(record.roundtripId)) return false;
  inFlightRoundtripReturns.add(record.roundtripId);
  try {
    const latest: PendingRoundtripReply | null = await getPendingRoundtripReply(record.roundtripId, kv);
    if (latest === null || latest.state !== 'pending_return') return false;
    return await postPendingRoundtripReturnResult(latest, kv, retryDelaysMs);
  } finally {
    inFlightRoundtripReturns.delete(record.roundtripId);
  }
};

export const completeCrossDeviceRoundtripReply = async (
  payload: CrossDeviceRoundtripTerminalPayload,
  kv: KeyValueStore,
  retryDelaysMs: ReadonlyArray<number> = ROUNDTRIP_RETURN_RETRY_DELAYS_MS,
): Promise<boolean> => {
  const selfName: string = localHarmonyDeviceName();
  let finalText: string = '';
  let targetState: 'returned' | 'failed' = 'returned';
  let attachmentPaths: string[] = [];
  if (payload.outcome === 'cancelled') {
    finalText = `已在 ${selfName} 取消这次回复。`;
    targetState = 'failed';
  } else if (payload.outcome === 'failed') {
    const reason: string = payload.errorMessage === '回复过程被中断' ? '（回复过程被中断）' : '';
    finalText = `${selfName}暂时没能完成回复${reason}，你可以稍后再试。`;
    targetState = 'failed';
  } else {
    finalText = payload.replyText.trim();
    attachmentPaths = payload.replyAttachmentPaths.slice();
    if (finalText.length === 0 && attachmentPaths.length === 0) {
      finalText = `${selfName}已完成处理，但未返回文本内容。`;
    }
    targetState = 'returned';
  }
  const updated: PendingRoundtripReply | null = await updatePendingRoundtripReply(
    payload.roundtripId,
    (current: PendingRoundtripReply): PendingRoundtripReply | null => {
      if (current.state !== 'replying' || current.conversationId !== payload.conversationId) return null;
      current.state = 'pending_return';
      current.returnFailed = targetState === 'failed';
      current.contextPrompt = undefined;
      current.replyText = finalText;
      current.replyAttachmentPaths = attachmentPaths;
      return current;
    },
    kv,
  );
  if (updated === null) return false;
  return await sendPendingRoundtripReturnResult(updated, kv, retryDelaysMs);
};

export const recoverPendingRoundtripReplies = async (kv: KeyValueStore): Promise<void> => {
  if (roundtripRecoveryInFlight) return;
  roundtripRecoveryInFlight = true;
  try {
    const list: PendingRoundtripReply[] = await readPendingRoundtripReplies(kv);
    const nowMs: number = Date.now();
    const runService = resolveConversationRunService();
    const repo = resolveChatRepository();
    for (let i: number = 0; i < list.length; i++) {
      const rec: PendingRoundtripReply = list[i];
      if (rec.state === 'returned' || rec.state === 'failed') continue;
      if (nowMs >= rec.expiresAtMs) {
        await updatePendingRoundtripReply(rec.roundtripId, (cur: PendingRoundtripReply): PendingRoundtripReply => {
          if (cur.state !== 'returned') cur.state = 'failed';
          return cur;
        }, kv);
        continue;
      }
      if (rec.state === 'pending_reply') {
        await runService.enqueueCrossDeviceRoundtripReply(
          rec.conversationId, rec.roundtripId, rec.sourceDeviceName, rec.anchorMessageId,
        ).catch((): void => {});
      } else if (rec.state === 'pending_return') {
        sendPendingRoundtripReturnResult(rec, kv).catch((): void => {});
      } else if (rec.state === 'replying' && !runService.isBusy(rec.conversationId)) {
        // Streaming checkpoints can contain partial text. Only pending_return holds a finished reply.
        const conv: Conversation | null = await repo.getById(rec.conversationId).catch((): null => null);
        if (conv !== null && conversationHasPendingTools(conv)) continue;
        await completeCrossDeviceRoundtripReply({
          conversationId: rec.conversationId,
          roundtripId: rec.roundtripId,
          outcome: 'failed',
          replyText: '',
          replyAttachmentPaths: [],
          errorMessage: '回复过程被中断',
        }, kv, []).catch((): void => {});
      }
    }
  } finally {
    roundtripRecoveryInFlight = false;
  }
};

/**
 * 2026-12-06 §4.2 B 侧统一对话往返入流（autoReturn === true）：
 * 幂等检查 → 最佳努力下载附件 → 原子落盘带「来自 {sourceName}」的 user 消息与 PendingRoundtripReply(pending_reply)
 * → 仅落盘成功后 ACK 云端（Persist-Before-Ack） → 触发正常对话轮次（保留本机工具、硬剔除 send_to_device、终态自动回传）。
 */
export const ingestCrossDeviceRoundtripHandoff = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  targetConversationId?: string,
  assistantId?: string,
): Promise<AcceptHandoffConversationResult> => {
  const key: string = normalizeRoundtripId(item.roundtripId) ?? item.id.trim();
  const lockKey: string = `roundtrip:${key}`;
  return handoffAcceptMutex.withLock(lockKey, async (): Promise<AcceptHandoffConversationResult> => {
    if (!await canAcceptIncomingHandoff(item, kv)) {
      if (await canAcceptIncomingHandoff(item, kv, true)) await dismissIncomingHandoff(item, kv);
      return { ok: false, expired: true };
    }
    const runService = resolveConversationRunService();
    const existing: PendingRoundtripReply | null = await getPendingRoundtripReply(key, kv);
    if (existing !== null) {
      await dismissIncomingHandoff(item, kv);
      getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${item.id}`);
      if (existing.state === 'pending_reply') {
        runService.enqueueCrossDeviceRoundtripReply(
          existing.conversationId, existing.roundtripId, existing.sourceDeviceName, existing.anchorMessageId,
        ).catch((): void => {});
      } else if (existing.state === 'pending_return') {
        sendPendingRoundtripReturnResult(existing, kv).catch((): void => {});
      }
      return { ok: true, conversationId: existing.conversationId, continuityId: lockKey };
    }

    const targetConv: Conversation = await resolveExplicitHandoffDestination(
      item, kv, targetConversationId, assistantId, lockKey,
    );
    const incomingMsgId: string = `xdev-in-${key}`;
    const sourceName: string = item.sourceDeviceName.trim() || '其他设备';
    const hasBackgroundContext: boolean = item.continuity !== undefined || item.messages.length > 1;
    let contextPrompt: string | undefined;
    // If a previous delivery stopped between the conversation write and the KV write, finish the record before ACK.
    if (!conversationHasMessageId(targetConv, incomingMsgId)) {
      const downloaded: DownloadedHandoffAttachments = await downloadHandoffAttachmentsBestEffort(item, kv, targetConv.id);
      if (!await canAcceptIncomingHandoff(item, kv)) return { ok: false, expired: true };
      const incomingMsg: UIMessage = buildIncomingRoundtripUserMessage(item, downloaded.cardAttachments);
      await setActiveDialogueHost('local', kv);
      const saved: Conversation | null = await runService.mutateStoredConversation(
        targetConv.id,
        async (latest: Conversation): Promise<Conversation> => {
          if (conversationHasMessageId(latest, incomingMsg.id)) return latest;
          if (hasBackgroundContext) {
            const background: PendingConversationContinuity = await savePendingConversationContinuity(
              targetConv.id, item, kv, lockKey, downloaded.localAttachments,
            );
            contextPrompt = background.injectedText;
            await markContinuityAutoGreeted(targetConv.id, lockKey, kv);
          }
          return patchConversation(latest, {
            messageNodes: latest.messageNodes.concat([toMessageNode(incomingMsg)]),
          });
        },
      );
      if (saved === null) throw new Error('跨端消息尚未保存到本地对话');
    }
    if (hasBackgroundContext && contextPrompt === undefined) {
      const background: PendingConversationContinuity | null = await readPendingConversationContinuity(targetConv.id, kv);
      if (background?.continuityId === lockKey) contextPrompt = background.injectedText;
    }
    const pendingRecord: PendingRoundtripReply = {
      roundtripId: key,
      handoffId: item.id,
      conversationId: targetConv.id,
      anchorMessageId: incomingMsgId,
      sourceDeviceId: item.sourceDeviceId,
      sourceDeviceName: sourceName,
      sourceConversationId: item.sourceConversationId ?? item.conversationId ?? '',
      endpointRole: item.slot === 'mac' ? 'mac' : 'cloud',
      pairingDeviceId: item.pairedDeviceId ?? '',
      gatewayId: item.gatewayId,
      state: 'pending_reply',
      replyText: null,
      replyAttachmentPaths: [],
      contextPrompt,
      returnAttempts: 0,
      createdAtMs: item.createdAtMs > 0 ? item.createdAtMs : Date.now(),
      expiresAtMs: item.localExpiresAtMs ?? item.expiresAtMs,
    };
    await upsertPendingRoundtripReply(pendingRecord, kv);
    // Persist-Before-Ack：仅在本地消息与 PendingRoundtripReply 均落盘成功后才删除云端项
    await dismissIncomingHandoff(item, kv);
    getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${item.id}`);
    runService.enqueueCrossDeviceRoundtripReply(targetConv.id, key, sourceName, incomingMsgId).catch((): void => {});
    return { ok: true, conversationId: targetConv.id, continuityId: lockKey };
  });
};

/**
 * 第一条验收：显式接力/往返来信到达时自动进入当前对话；
 * autoReturn === true 走 2026-12-06 统一对话往返闭环，旧式接力保持兼容。
 */
export const autoAcceptIncomingHandoff = continueHandoffInConversation;

/**
 * §1.1 从其他设备的被动活跃快照（DeviceSessionCheckpoint）在当前对话内接续。
 */
export const continueCheckpointInConversation = async (
  cp: DeviceSessionCheckpoint,
  kv: KeyValueStore,
  targetConversationId?: string,
  assistantId?: string,
): Promise<AcceptHandoffConversationResult> => {
  const now: number = Date.now();
  const expiry: number = cp.localExpiresAtMs ?? cp.expiresAtMs;
  const conn: MacGatewayConnection | null = (await loadDualSlotGateways(kv)).cloud;
  if (now >= expiry || conn === null || cp.gatewayId !== conn.gatewayId || cp.pairedDeviceId !== conn.deviceId) {
    return { ok: false, expired: true };
  }
  const continuityId: string = makeCheckpointContinuityId(cp.deviceId, cp.conversationId, cp.updatedAtMs);
  if (inFlightHandoffAccepts.has(continuityId)) {
    return { ok: true, conversationId: targetConversationId || getActiveChatConversationId() || undefined, continuityId };
  }
  inFlightHandoffAccepts.add(continuityId);
  try {
    const item: ConversationHandoffItem = checkpointToConversationHandoffItem(cp);
    const targetConv: Conversation = await resolveTargetConversationForHandoff(kv, targetConversationId, assistantId);
    const markerCardId: string = `checkpoint:continued:${cp.deviceId}:${cp.updatedAtMs}`;
    if (findCrossDeviceCardInConversation(targetConv, markerCardId) !== null) {
      getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`cp:${cp.deviceId}:${cp.updatedAtMs}`);
      return { ok: true, conversationId: targetConv.id, continuityId };
    }
    return await applyContinuityMarkerAndGreet(
      targetConv,
      item,
      continuityId,
      markerCardId,
      kv,
      [],
      [],
      false,
    );
  } finally {
    inFlightHandoffAccepts.delete(continuityId);
  }
};

/** Return true once delivered or when no original local destination exists; false leaves a failed write retryable. */
export const applyIncomingReturnResultHandoff = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
): Promise<boolean> => {
  const targetId = item.targetConversationId?.trim();
  if (item.kind !== 'return_result' || !targetId || !item.pairedDeviceId || item.targetDeviceId !== item.pairedDeviceId) return true;
  const destination = await resolveChatRepository().getById(targetId);
  if (destination === null) {
    // §4.2 原对话已删除：安全丢弃并 ACK，不崩溃、不污染其他对话
    await dismissIncomingHandoff(item, kv);
    return true;
  }
  const destId: string = destination.id;
  const dedupKey: string = normalizeRoundtripId(item.roundtripId) ?? item.id;
  const replyId: string = `xdev-return-${dedupKey}`;
  const legacyReplyId: string = `xdev-return-${item.id}`;
  if (conversationHasMessageId(destination, replyId)
    || conversationHasMessageId(destination, legacyReplyId)
    || findCrossDeviceCardInConversation(destination, `handoff-return-${item.id}`) !== null) {
    await dismissIncomingHandoff(item, kv);
    return true;
  }
  const downloaded: DownloadedHandoffAttachments = await downloadHandoffAttachmentsBestEffort(item, kv, destId);
  const msgLines: string[] = [];
  const list: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  for (let i: number = 0; i < list.length; i++) {
    const t: string = list[i].text.trim();
    if (t.length > 0) msgLines.push(t);
  }
  const detailText: string = msgLines.length > 0 ? msgLines.join('\n\n') : item.summary;
  const sourceName: string = item.sourceDeviceName.trim() || '其他设备';
  const replyMsg: UIMessage = buildRemoteResultAssistantMessage({
    messageId: replyId,
    sourceDeviceName: sourceName,
    modelId: `device:${sourceName}`,
    text: detailText,
    attachments: downloaded.cardAttachments,
    createdAtMs: item.createdAtMs,
  });
  let alreadyExists: boolean = false;
  const saved: Conversation | null = await resolveConversationRunService().mutateStoredConversation(
    destId,
    (latest: Conversation): Conversation | null => {
      if (conversationHasMessageId(latest, replyId) || conversationHasMessageId(latest, legacyReplyId)) {
        alreadyExists = true;
        return null;
      }
      return patchConversation(latest, {
        messageNodes: latest.messageNodes.concat([toMessageNode(replyMsg)]),
      });
    },
  );
  if (saved === null && !alreadyExists && !conversationHasMessageId(destination, replyId)) return false;
  if (saved !== null && !alreadyExists) {
    const awaiting = await receiptMutex.withLock(AWAITING_RETURNS_KEY, (): Promise<boolean> =>
      updateAwaitingReturn(kv, 'consume', dedupKey, destId, item.sourceDeviceId));
    deliverReceipt({
      conversationId: destId, messageId: replyId, source: sourceName, status: 'completed', summary: detailText,
    }, awaiting);
  }
  await dismissIncomingHandoff(item, kv);
  return true;
};

const isConversationBusyForReturnResult = (conversationId: string): boolean => {
  try {
    return resolveConversationRunService().isBusy(conversationId);
  } catch (_e) {
    return false;
  }
};

const ensureReturnResultTimingGateConfigured = (): void => {
  getReturnResultTimingGate().configure(isConversationBusyForReturnResult, applyIncomingReturnResultHandoff);
};

/**
 * 跨端 return_result 统一入口（带时序闸门）：
 * 目标对话忙或整段气泡揭示未结束时仅内存 FIFO 暂存（不落盘、不 ACK）；
 * 目标对话空闲则立即落盘并 ACK，或由终态/揭示结束自动按 FIFO 冲刷。
 */
export const handleIncomingReturnResultHandoff = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
): Promise<ReturnResultDeliveryStatus> => {
  ensureReturnResultTimingGateConfigured();
  return await getReturnResultTimingGate().deliverOrQueue(item, kv);
};

export const downloadHandoffAttachments = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
  conversationId: string,
): Promise<Map<string, UIMessagePart>> => {
  const downloaded: DownloadedHandoffAttachments = await downloadHandoffAttachmentsBestEffort(item, kv, conversationId);
  return downloaded.byRelayId;
};

export const createEntryCrossDeviceTools = (ctx: CrossDeviceToolsContext): AgentTool[] => {
  const kvStore = (): KeyValueStore => ctx.kv ?? resolveChatKvStore();

  let knownDevices: DeviceCapabilitiesSnapshot[] = [];
  let knownPairing: MacGatewayConnection | null = null;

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
        setCachedOnlineDevices(fresh, cfg.cloud);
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
      const devices = await MacGatewayClient.of(conn).getDeviceCapabilities();
      if (!sameGatewaySlotPairing(await resolveCloudConn(), conn)) throw new Error('配对已变更');
      knownPairing = conn;
      knownDevices = devices;
      setCachedOnlineDevices(knownDevices, conn);
      return knownDevices;
    },

    callDevice: async (
      deviceId: string,
      tool: string,
      args: JsonObject,
      waitSeconds: number = 25,
      orchestrationCardId?: string,
      onPending?: (response: CrossDeviceCallResponse) => Promise<void>,
      authorizedTarget?: DeviceCapabilitiesSnapshot,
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
      if (tool === 'device_wake' && (!sameGatewaySlotPairing(knownPairing, conn) ||
        authorizedTarget?.deviceId !== deviceId || !knownDevices.includes(authorizedTarget))) {
        throw new Error('目标设备的配对已变更，请重新确认。');
      }
      const client: MacGatewayClient = MacGatewayClient.of(conn);
      try {
        const request: Promise<CrossDeviceCallResponse> = client.createDeviceCall(deviceId, {
          tool,
          arguments: args,
          waitSeconds: tool === 'screen.record' ? 0 : waitSeconds,
          conversationId: ctx.conversationId,
        }, async (): Promise<boolean> => sameGatewaySlotPairing(await resolveCloudConn(), conn));
        const screenshotRelayId = (response: CrossDeviceCallResponse): string =>
          readDeviceCallScreenshot(tool, response.result)?.relayId ?? '';
        let resp: CrossDeviceCallResponse = isScreenCaptureTool(tool)
          ? await screenRelayTracker.track(deviceId, request, screenshotRelayId) : await request;
        if (resp.callId.length > 0 && resp.status === 'pending') {
          const device: DeviceCapabilitiesSnapshot | undefined = knownDevices.find(
            (item: DeviceCapabilitiesSnapshot): boolean => item.deviceId === deviceId);
          const owner: DeviceCallOwner = { expiresAt: Date.now() + RECEIPT_TTL_MS,
            conversationId: ctx.conversationId,
            deviceId,
            deviceName: device?.deviceName ?? getCachedOnlineDevices().find(
              (item: DeviceCapabilitiesSnapshot): boolean => item.deviceId === deviceId)?.deviceName ?? '远端设备',
            tool,
            orchestrationCardId,
          };
          await onPending?.(resp);
          await kvStore().put(deviceCallOwnerKey(conn, resp.callId), JSON.stringify(owner));
        }
        if (resp.status === 'pending' && resp.callId.length > 0) {
          const checked: CrossDeviceCallResponse = await client.getDeviceCall(resp.callId).catch(
            (): CrossDeviceCallResponse => resp);
          // Caller returns `checked` directly to the active tool loop; do not fire a duplicate async receipt wakeup.
          await persistCloudDeviceCallReceipt(checked, conn, kvStore(), false);
          resp = checked;
        }
        return resp;
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (err instanceof MacGatewayError && (err.statusCode === 404 || err.statusCode === 405 || err.statusCode === 501)) {
          markCrossDeviceApiFeatureUnsupported('deviceCalls');
        }
        if (err instanceof MacGatewayError && err.errorCode === 'invocation_unknown') {
          return { callId: '', status: 'failed', result: null,
            error: { code: 'invocation_unknown', message: '暂时无法确认结果，请先核对目标设备。' } };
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

    loadDeviceCallScreenshot: async (deviceId: string, screenshot: DeviceCallScreenshot): Promise<string | null> => {
      let base64: string = screenshot.dataBase64;
      let mime: string = screenshot.mimeType;
      if (screenshot.relayId.length > 0) {
        screenRelayTracker.remember(screenshot.relayId);
        const conn: MacGatewayConnection | null = await resolveCloudConn();
        if (conn === null) return null;
        const detail: AmberRelayItemDetail = await MacGatewayClient.of(conn).getRelayItem(screenshot.relayId);
        if (detail.kind !== 'image' || detail.sourceDeviceId !== deviceId || detail.byteSize > AMBER_RELAY_MAX_BYTES) {
          return null;
        }
        base64 = detail.dataBase64 ?? '';
        mime = detail.mimeType;
      }
      if (base64.length === 0 || !mime.startsWith('image/')) return null;
      const compacted: CompressedScreenImageResult = await compressRemoteScreenBase64IfLarge(base64, mime);
      return saveBase64MediaToLocalFile(compacted.base64, compacted.mimeType, 'image', undefined, ctx.conversationId);
    },

    recordDeviceScreen: async (deviceId: string, seconds: number): Promise<CrossDeviceScreenRecordOutcome> => {
      const res: RemoteScreenRecordResult = await requestRemoteScreenRecord(
        deviceId,
        seconds,
        kvStore(),
        ctx.conversationId,
      );
      if (res.status === 'pending' && res.callId !== undefined) {
        const conn: MacGatewayConnection | null = await resolveCloudConn();
        if (conn === null) throw new Error('云端连接已切换');
        const owner: DeviceCallOwner = { expiresAt: Date.now() + RECEIPT_TTL_MS,
          conversationId: ctx.conversationId, deviceId: res.deviceId, deviceName: res.deviceName, tool: 'screen.record',
        };
        const pending: CrossDeviceCallResponse = { callId: res.callId, status: 'pending', result: null, error: null };
        const card: UIMessagePartCrossDeviceCard = buildDeviceCallResultCard(pending, owner);
        card.title = '屏幕录制';
        card.payload['summary'] = res.message;
        card.payload['detailText'] = res.message;
        await port.persistCardToConversation?.(card, 'cloud-gateway');
        await kvStore().put(deviceCallOwnerKey(conn, res.callId), JSON.stringify(owner));
        MacGatewayClient.of(conn).getDeviceCall(res.callId).then((current: CrossDeviceCallResponse): Promise<void> =>
          persistCloudDeviceCallReceipt(current, conn, kvStore())).catch((): void => {});
        return { ok: true, callId: res.callId, deviceId: res.deviceId, deviceName: res.deviceName,
          message: res.message, durationMs: 0, sizeBytes: 0 };
      }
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
        kvStore(),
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

    sendToDevice: async (
      req: CrossDeviceSendToDeviceInput,
    ): Promise<CrossDeviceSendToDeviceOutcome> => {
      if (!matchesCrossDeviceOutboundAuthorization(
        req.authorization,
        'cross_device_send',
        'cross_device_send',
        ctx.conversationId,
        req.deviceId,
      )) {
        return {
          ok: false,
          roundtripId: '',
          handoffId: '',
          targetDeviceId: req.deviceId,
          targetDeviceName: req.deviceName,
          awaitingReply: false,
          errorCode: 'outbound_authorization_required',
          message: '需要你先确认目标设备与发送内容后，才能发出跨端消息。',
        };
      }
      const conn: MacGatewayConnection | null = await resolveCloudConn();
      if (conn === null) {
        return {
          ok: false,
          roundtripId: '',
          handoffId: '',
          targetDeviceId: req.deviceId,
          targetDeviceName: req.deviceName,
          awaitingReply: false,
          errorCode: 'cloud_not_paired',
          message: '跨设备发消息需要先在「设置 › Amber 多终端 › 云端」完成连接。',
        };
      }
      const conv: Conversation = ctx.getConversation();
      const roundtripId: string = `rt_${newId().replace(/-/g, '').toLowerCase().substring(0, 32)}`;
      const uploadedAttachments: HandoffMessageAttachment[] = [];
      if (req.attachmentIds.length > 0) {
        const client: MacGatewayClient = MacGatewayClient.of(conn);
        for (let i: number = 0; i < req.attachmentIds.length && uploadedAttachments.length < 4; i++) {
          const attRef: string = req.attachmentIds[i].trim();
          if (attRef.length === 0) continue;
          try {
            let bytes: Uint8Array;
            let name: string;
            let mimeType: string;
            const found: FoundConversationAttachment | null = findAttachmentInConversation(conv, attRef);
            if (found !== null) {
              bytes = readUriBytes(found.url);
              name = found.name;
              mimeType = found.mimeType;
            } else {
              const loaded: LoadedLocalFileBytes = await readLocalFileBytes(attRef, ctx.workspace);
              bytes = loaded.bytes;
              name = loaded.name;
              mimeType = loaded.mimeType;
            }
            if (bytes.byteLength === 0 || bytes.byteLength > AMBER_RELAY_MAX_BYTES) continue;
            const dataBase64: string = await new util.Base64Helper().encodeToString(bytes);
            const meta: AmberRelayItemMeta = await client.createRelayItem({
              kind: mimeType.startsWith('image/') ? 'image' : 'file',
              mimeType,
              filename: name,
              dataBase64,
              targetDeviceId: req.deviceId,
              ttlSeconds: 900,
            });
            uploadedAttachments.push({
              relayId: meta.id,
              mimeType: meta.mimeType,
              name: meta.filename ?? name,
            });
          } catch (_e) {
            // 单个显式附件上传失败不阻断文本发送
          }
        }
      }

      const wireMessages: HandoffRecentMessage[] = [];
      let continuity: HandoffContinuityPacket | undefined = undefined;
      if (req.includeContext) {
        const history: UIMessage[] = currentMessages(conv);
        const recentEligible: HandoffRecentMessage[] = [];
        for (let i: number = 0; i < history.length; i++) {
          const m: UIMessage = history[i];
          if (m.role !== 'user' && m.role !== 'assistant') continue;
          const plain: string = clipPlainText(toText(m), 4000);
          if (plain.length === 0) continue;
          recentEligible.push({ role: m.role, text: plain });
        }
        const tail: HandoffRecentMessage[] = recentEligible.length > 6
          ? recentEligible.slice(recentEligible.length - 6)
          : recentEligible;
        for (let i: number = 0; i < tail.length; i++) {
          wireMessages.push(tail[i]);
        }
        continuity = await buildContinuityPacketForConversation(
          conv,
          kvStore(),
          'explicit_handoff',
          req.message,
        ).catch((): undefined => undefined);
      }

      const outboundEntry: HandoffRecentMessage = {
        role: 'user',
        text: clipPlainText(req.message, 4000),
      };
      if (uploadedAttachments.length > 0) {
        outboundEntry.attachments = uploadedAttachments;
      }
      wireMessages.push(outboundEntry);

      const handoffReq: ConversationHandoffCreateRequest = {
        kind: 'continue',
        roundtripId,
        autoReturn: true,
        host: 'local',
        sourceConversationId: conv.id,
        conversationId: conv.id,
        sourceDeviceName: localHarmonyDeviceName(),
        targetDeviceId: req.deviceId,
        title: conv.title || '当前对话',
        summary: clipPlainText(req.message, 800),
        pendingTask: clipPlainText(req.message, 1000),
        messages: wireMessages,
        recentMessages: wireMessages,
      };
      if (continuity !== undefined) {
        handoffReq.continuity = continuity;
      }
      const sent: ConversationHandoffItem = await sendConversationHandoff(handoffReq, kvStore(), conn);
      const trackedRoundtripId: string = normalizeRoundtripId(sent.roundtripId) ?? roundtripId;
      await receiptMutex.withLock(AWAITING_RETURNS_KEY, (): Promise<boolean> =>
        updateAwaitingReturn(kvStore(), 'track', trackedRoundtripId, conv.id, req.deviceId));
      return {
        ok: true,
        roundtripId: trackedRoundtripId,
        handoffId: sent.id,
        targetDeviceId: req.deviceId,
        targetDeviceName: req.deviceName,
        awaitingReply: true,
        message: activeVoiceCallFor(conv.id) !== null
          ? '对端正在处理，回执会自动推送到当前通话。' : '对端正在处理，回执会自动返回当前对话。',
      };
    },

    handoffConversation: async (
      deviceId?: string,
      pendingTask?: string,
      kind?: HandoffKind,
      authorization?: CrossDeviceOutboundAuthorization,
    ): Promise<CrossDeviceHandoffOutcome> => {
      const conv: Conversation = ctx.getConversation();
      const item: ConversationHandoffItem = await sendStoredConversationHandoff(
        conv,
        kvStore(),
        deviceId,
        pendingTask,
        kind ?? 'continue',
        authorization,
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
      authorization?: CrossDeviceOutboundAuthorization,
    ): Promise<CrossDeviceDelegateOutcome> => {
      const targetLabel: string = target === 'mac' ? 'Mac' : '云端';
      if (!matchesCrossDeviceOutboundAuthorization(
        authorization,
        'delegate',
        'delegate_task_body',
        ctx.conversationId,
        target,
      )) {
        return {
          ok: false,
          target,
          targetLabel,
          title: `${targetLabel}执行结果`,
          summary: '等待确认后才可委派',
          detailText: '需要你先确认委派目标与发送范围后，才能发出任务。',
          status: 'failed',
          errorCode: 'outbound_authorization_required',
          message: '需要你先确认委派目标与发送范围后，才能发出任务。',
        };
      }
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kvStore());
      if (target === 'mac') {
        const cloudOutcome: CrossDeviceDelegateOutcome | null = await trySubmitCloudMacTask(
          cfg.cloud, ctx.conversationId, task, kvStore());
        if (cloudOutcome !== null) return cloudOutcome;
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
          if (outcome.status !== 'running') {
            await persistDelegationOutcome(kvStore(), pending, outcome);
            outcome.persisted = true;
            return outcome;
          }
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
          toolScreenshot: screenRelayTracker.isToolImage(detail),
          summary: `已收到来自 ${detail.sourceDeviceName} 的图片「${name}」`,
        };
      }
      if ((detail.kind === 'file' || detail.kind === 'video') && detail.dataBase64 !== undefined && detail.dataBase64.length > 0) {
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
      await resolveConversationRunService().mutateStoredConversation(
        ctx.conversationId,
        (latest: Conversation): Conversation | null =>
          upsertCrossDeviceCardInConversation(latest, preserveSettledOrchestrationSteps(latest, card),
            { modelId: modelId ?? null }),
      );
    },
  };

  return createCrossDeviceTools(port, getCachedOnlineDevices(), ctx.conversationId);
};

export const createEntryCloudHealthTools = (kv?: KeyValueStore): AgentTool[] => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const resolveCloud = async (): Promise<MacGatewayConnection | null> =>
    (await loadDualSlotGateways(store)).cloud;
  const port: CloudHealthReadPort = {
    isCloudPaired: async (): Promise<boolean> => (await resolveCloud()) !== null,
    getHealthSummary: async (query: CloudHealthSummaryQuery): Promise<JsonObject> => {
      const conn: MacGatewayConnection | null = await resolveCloud();
      if (conn === null) {
        throw new Error('未连接云端，无法读取跨端健康数据。');
      }
      try {
        return await MacGatewayClient.of(conn).getHealthSummary(query);
      } catch (e) {
        if (e instanceof MacGatewayError && e.kind === 'unauthorized') {
          await clearRevokedGatewayPairing(store, conn);
        }
        throw e instanceof Error ? e : new Error(String(e));
      }
    },
    getHealthDetail: async (query: CloudHealthDetailQuery): Promise<JsonObject> => {
      const conn: MacGatewayConnection | null = await resolveCloud();
      if (conn === null) {
        throw new Error('未连接云端，无法读取跨端健康明细。');
      }
      try {
        return await MacGatewayClient.of(conn).getHealthDetail(query);
      } catch (e) {
        if (e instanceof MacGatewayError && e.kind === 'unauthorized') {
          await clearRevokedGatewayPairing(store, conn);
        }
        throw e instanceof Error ? e : new Error(String(e));
      }
    },
  };
  return createCloudHealthTools(port);
};

// 注册全局显式接力自动进入与结果回传处理器，确保在其他页面或后台回前台时也能无需刷新自动落入当前对话
ensureReturnResultTimingGateConfigured();
registerIncomingHandoffHandlers(
  async (item: ConversationHandoffItem, kv: KeyValueStore): Promise<void> => {
    await autoAcceptIncomingHandoff(item, kv);
  },
  async (item: ConversationHandoffItem, kv: KeyValueStore): Promise<void> => {
    const status: ReturnResultDeliveryStatus = await handleIncomingReturnResultHandoff(item, kv);
    if (status === 'failed') throw new Error('接力结果尚未保存');
  },
);
registerCrossDeviceRoundtripTerminalHandler(
  async (payload: CrossDeviceRoundtripTerminalPayload, kv: KeyValueStore): Promise<void> => {
    await completeCrossDeviceRoundtripReply(payload, kv);
  },
);
registerPendingRoundtripRecoveryHandler(
  async (kv: KeyValueStore): Promise<void> => {
    await recoverPendingRoundtripReplies(kv);
  },
);
