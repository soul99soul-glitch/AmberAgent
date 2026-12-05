// CrossDeviceContinuityRuntime.ets — Plan A Phase 1 设备级实时事件长轮询、被动会话快照与一次性连续上下文注入
//
// 职责：
//   1. 前台长轮询 GET /v2/devices/self/events?sinceSeq=...&wait=25（指数退避重连、后台暂停、回前台立即补拉、404 静默降级）
//   2. 维护最新实时信号（handoff.created / handoff.checkpoint / relay.created / approval.* / proactive.whisper）供顶栏动态位消费
//   3. 每轮正常对话结束后防抖静默调用 PUT /v2/devices/self/checkpoint（不阻塞 UI）
//   4. 接收接力/快照后按 conversationId 持久化 PendingConversationContinuity，下一轮推理自动注入 <cross-device-continuity> 并在完成后标记已消费

import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  AmberRelayItemMeta,
  ContinuityLocalAttachment,
  Conversation,
  ConversationHandoffItem,
  ConversationHandoffListResponse,
  DeviceCheckpointsResponse,
  DeviceEvent,
  DeviceEventsResponse,
  DeviceSessionCheckpoint,
  DeviceSessionCheckpointUpsertRequest,
  DualSlotGatewayConfig,
  HandoffActiveTaskStatus,
  HandoffContinuityMode,
  HandoffContinuityPacket,
  HandoffMessageAttachment,
  HandoffRecentMessage,
  JsonObject,
  KeyValueStore,
  MemoryRecord,
  PendingConversationContinuity,
  PersonalTodoItem,
  RawConversationHandoffItem,
  RawPendingConversationContinuity,
  UIMessage,
} from '@amber/chat-domain';
import {
  DEVICE_EVENTS_DEFAULT_WAIT_SECONDS,
  buildDeviceSessionCheckpointRequest,
  buildHandoffContinuityPacket,
  computeSseReconnectDelayMs,
  currentMessages,
  deviceCheckpointFreshUntil,
  formatCrossDeviceContinuityBlock,
  isCrossDeviceEndpointUnsupportedStatus,
  makeHandoffContinuityId,
  normalizeConversationHandoffItem,
  normalizePendingConversationContinuity,
  normalizeRelayItemMeta,
  pickLatestFreshCheckpoint,
  sameGatewaySlotPairing,
} from '@amber/chat-domain';
import { resolveChatKvStore as getChatKvStore } from './ChatKvStoreProvider.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadDualSlotGateways,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import { APP_STORAGE_SOUL_REVISION } from './AgentSoulSync.ets';
import { getMemorySynchronizer } from './MemorySync.ets';
import { getMemoryLibraryOps } from './MemoryStore.ets';
import { getPersonalTodoStore } from './PersonalTodoRuntime.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.CrossDeviceContinuity';
const EVENTS_CURSOR_PREFIX: string = 'xdev_device_events_seq_v1:';
const PENDING_CONTINUITY_PREFIX: string = 'xdev_pending_continuity_v1/';
const CHECKPOINT_DEBOUNCE_MS: number = 2500;
const WHISPER_TTL_MS: number = 15 * 60 * 1000;
const HANDOFF_SIGNAL_TTL_MS: number = 15 * 60 * 1000;
const FALLBACK_HANDOFF_POLL_INTERVAL_MS: number = 8000;

export const APP_STORAGE_CONTINUITY_EVENT_TICK: string = 'xdevContinuityEventTick';
export const APP_STORAGE_ACTIVE_CHAT_CONVERSATION_ID: string = 'xdevActiveChatConversationId';

let activeChatConversationId: string = '';

export const setActiveChatConversationId = (conversationId: string): void => {
  const clean: string = conversationId.trim();
  activeChatConversationId = clean;
  try {
    AppStorage.setOrCreate<string>(APP_STORAGE_ACTIVE_CHAT_CONVERSATION_ID, clean);
  } catch (_e) {}
};

export const getActiveChatConversationId = (): string => {
  if (activeChatConversationId.length > 0) return activeChatConversationId;
  try {
    const stored: string = (AppStorage.get<string>(APP_STORAGE_ACTIVE_CHAT_CONVERSATION_ID) ?? '').trim();
    if (stored.length > 0) return stored;
  } catch (_e) {}
  return '';
};

export type IncomingHandoffAutoAcceptHandler = (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
) => Promise<void>;

let incomingHandoffAutoAcceptHandler: IncomingHandoffAutoAcceptHandler | null = null;
let incomingReturnResultHandler: IncomingHandoffAutoAcceptHandler | null = null;

export const registerIncomingHandoffHandlers = (
  onContinueHandoff: IncomingHandoffAutoAcceptHandler,
  onReturnResult: IncomingHandoffAutoAcceptHandler,
): void => {
  incomingHandoffAutoAcceptHandler = onContinueHandoff;
  incomingReturnResultHandler = onReturnResult;
};

export const dispatchIncomingHandoffItem = async (
  item: ConversationHandoffItem,
  kv: KeyValueStore,
): Promise<void> => {
  if (item.kind === 'return_result') {
    if (incomingReturnResultHandler !== null) {
      await incomingReturnResultHandler(item, kv);
    }
    return;
  }
  if (incomingHandoffAutoAcceptHandler !== null) {
    await incomingHandoffAutoAcceptHandler(item, kv);
  }
};

export interface TopBarWhisperSignal {
  id: string;
  kind: 'proactive_whisper' | 'wakeup' | 'voice_recap';
  title: string;
  body: string;
  sourceDeviceName?: string;
  conversationId?: string;
  suggestedPrompt?: string;
  createdAtMs: number;
  expiresAtMs: number;
}

export interface TopBarHandoffPreviewSignal {
  id: string;
  kind: 'handoff' | 'checkpoint' | 'relay';
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  title: string;
  summary: string;
  remoteRunning: boolean;
  createdAtMs: number;
  expiresAtMs: number;
  handoffItem?: ConversationHandoffItem;
  checkpoint?: DeviceSessionCheckpoint;
  relayItem?: AmberRelayItemMeta;
}

export type DeviceEventListener = (event: DeviceEvent, conn: MacGatewayConnection) => void;

const bumpContinuityUiTick = (): void => {
  try {
    const prev: number = AppStorage.get<number>(APP_STORAGE_CONTINUITY_EVENT_TICK) ?? 0;
    AppStorage.setOrCreate<number>(APP_STORAGE_CONTINUITY_EVENT_TICK, prev + 1);
  } catch (_e) {
    // 非 UI 测试环境忽略
  }
};

const readSoulRevisionSafe = (): number | undefined => {
  try {
    const rev: number | undefined = AppStorage.get<number>(APP_STORAGE_SOUL_REVISION);
    if (typeof rev === 'number' && Number.isFinite(rev) && rev >= 0) return Math.floor(rev);
  } catch (_e) {}
  return undefined;
};

const collectWorkingMemoriesSafe = async (): Promise<string[]> => {
  try {
    const all: MemoryRecord[] = await getMemoryLibraryOps().getAllRecords();
    const sorted: MemoryRecord[] = all.slice().sort((a: MemoryRecord, b: MemoryRecord): number => {
      const aCore: number = a.scope === 'core' ? 1 : 0;
      const bCore: number = b.scope === 'core' ? 1 : 0;
      if (aCore !== bCore) return bCore - aCore;
      return b.updatedAt - a.updatedAt;
    });
    const out: string[] = [];
    for (let i: number = 0; i < sorted.length && out.length < 6; i++) {
      const text: string = sorted[i].content.replace(/\s+/g, ' ').trim();
      if (text.length > 0) out.push(text.length > 160 ? `${text.substring(0, 159)}…` : text);
    }
    return out;
  } catch (_e) {
    return [];
  }
};

const collectOpenLoopsSafe = (): string[] => {
  try {
    const items: PersonalTodoItem[] = getPersonalTodoStore().list();
    const out: string[] = [];
    for (let i: number = 0; i < items.length && out.length < 5; i++) {
      const item: PersonalTodoItem = items[i];
      if (item.completed) continue;
      const title: string = item.title.replace(/\s+/g, ' ').trim();
      if (title.length > 0) out.push(title);
    }
    return out;
  } catch (_e) {
    return [];
  }
};

export const buildContinuityPacketForConversation = async (
  conv: Conversation,
  kv: KeyValueStore,
  mode: HandoffContinuityMode,
  pendingTask?: string,
  attachmentsByMessageId?: Record<string, HandoffMessageAttachment[]>,
  activeTaskStatus?: HandoffActiveTaskStatus,
  activeTaskLabel?: string,
): Promise<HandoffContinuityPacket> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv).catch(
    (): DualSlotGatewayConfig => ({ cloud: null, mac: null, activeHost: 'local', migratedLegacy: false }),
  );
  const workingMemories: string[] = await collectWorkingMemoriesSafe();
  const openLoops: string[] = collectOpenLoopsSafe();
  let memoryRev: number | undefined;
  if (cfg.cloud !== null) {
    try {
      const cur: number = await getMemorySynchronizer().getCursor(cfg.cloud.gatewayId);
      if (cur > 0) memoryRev = cur;
    } catch (_e) {}
  }
  const soulRev: number | undefined = readSoulRevisionSafe();
  const history: UIMessage[] = currentMessages(conv);
  return buildHandoffContinuityPacket(history, {
    mode,
    topicTitle: conv.title || '当前对话',
    pendingTask,
    workingMemories,
    openLoops,
    memoryRev,
    soulRev,
    activeTaskStatus: activeTaskStatus ?? 'idle',
    activeTaskLabel,
    attachmentsByMessageId,
  });
};

// ── 持久跨端连续上下文存储（接收接力/快照后按会话持久化，后续每一轮持续注入，新接力覆盖旧接力） ──

const pendingContinuityCache: Map<string, PendingConversationContinuity> = new Map<string, PendingConversationContinuity>();

export const savePendingConversationContinuity = async (
  conversationId: string,
  item: ConversationHandoffItem,
  kv?: KeyValueStore,
  continuityIdOverride?: string,
  localAttachments: ContinuityLocalAttachment[] = [],
): Promise<PendingConversationContinuity> => {
  const store: KeyValueStore = kv ?? getChatKvStore();
  const cleanConvId: string = conversationId.trim();
  const continuityId: string = (continuityIdOverride ?? makeHandoffContinuityId(item.id)).trim();
  const existing: PendingConversationContinuity | null = await readPendingConversationContinuity(cleanConvId, store);
  // §3.3 同一接力重复触发幂等忽略，不覆盖 autoGreeted
  if (existing !== null && existing.continuityId === continuityId) {
    return existing;
  }
  const sourceDeviceName: string = item.sourceDeviceName.trim() || '其他设备';
  const topicTitle: string = (item.title ?? item.continuity?.topicTitle ?? '').trim();
  const rawRecent: HandoffRecentMessage[] = item.messages.length > 0 ? item.messages : item.recentMessages;
  const recentMessages: HandoffRecentMessage[] = rawRecent.length > 6
    ? rawRecent.slice(rawRecent.length - 6)
    : rawRecent.slice();
  const injectedText: string = formatCrossDeviceContinuityBlock(
    sourceDeviceName,
    item.continuity,
    item.summary,
    item.pendingTask,
    { recentMessages, localAttachments, topicTitle, compact: false },
  );
  const record: PendingConversationContinuity = {
    continuityId,
    conversationId: cleanConvId,
    sourceDeviceId: item.sourceDeviceId,
    sourceDeviceName,
    sourcePlatform: item.sourcePlatform || 'unknown',
    topicTitle,
    summary: item.summary,
    pendingTask: item.pendingTask,
    recentMessages,
    continuity: item.continuity,
    localAttachments: localAttachments.slice(),
    acceptedAtMs: Date.now(),
    autoGreeted: false,
    injectedText,
  };
  await store.put(`${PENDING_CONTINUITY_PREFIX}${cleanConvId}`, JSON.stringify(record));
  pendingContinuityCache.set(cleanConvId, record);
  return record;
};

export const readPendingConversationContinuity = async (
  conversationId: string,
  kv?: KeyValueStore,
): Promise<PendingConversationContinuity | null> => {
  const cleanId: string = conversationId.trim();
  if (cleanId.length === 0) return null;
  const cached: PendingConversationContinuity | undefined = pendingContinuityCache.get(cleanId);
  if (cached !== undefined) return cached;
  try {
    const store: KeyValueStore = kv ?? getChatKvStore();
    const raw: string | null = await store.get(`${PENDING_CONTINUITY_PREFIX}${cleanId}`);
    if (raw === null || raw.trim().length === 0) return null;
    const parsed: PendingConversationContinuity | null = normalizePendingConversationContinuity(
      JSON.parse(raw) as RawPendingConversationContinuity,
      cleanId,
    );
    if (parsed === null) return null;
    const latest: PendingConversationContinuity | undefined = pendingContinuityCache.get(cleanId);
    if (latest !== undefined) return latest;
    pendingContinuityCache.set(cleanId, parsed);
    return parsed;
  } catch (_e) {
    return null;
  }
};

export const markContinuityAutoGreeted = async (
  conversationId: string,
  continuityId: string,
  kv?: KeyValueStore,
): Promise<void> => {
  const cleanConvId: string = conversationId.trim();
  const cleanContId: string = continuityId.trim();
  if (cleanConvId.length === 0 || cleanContId.length === 0) return;
  const store: KeyValueStore = kv ?? getChatKvStore();
  const existing: PendingConversationContinuity | null = await readPendingConversationContinuity(cleanConvId, store);
  if (existing === null || existing.continuityId !== cleanContId || existing.autoGreeted) return;
  const updated: PendingConversationContinuity = {
    continuityId: existing.continuityId,
    conversationId: existing.conversationId,
    sourceDeviceId: existing.sourceDeviceId,
    sourceDeviceName: existing.sourceDeviceName,
    sourcePlatform: existing.sourcePlatform,
    topicTitle: existing.topicTitle,
    summary: existing.summary,
    pendingTask: existing.pendingTask,
    recentMessages: existing.recentMessages,
    continuity: existing.continuity,
    localAttachments: existing.localAttachments,
    acceptedAtMs: existing.acceptedAtMs,
    autoGreeted: true,
    injectedText: existing.injectedText,
  };
  pendingContinuityCache.set(cleanConvId, updated);
  try {
    await store.put(`${PENDING_CONTINUITY_PREFIX}${cleanConvId}`, JSON.stringify(updated));
  } catch (_e) {
    hilog.warn(DOMAIN, TAG, 'failed to persist autoGreeted continuity context');
  }
};

export const clearPendingConversationContinuity = async (
  conversationId: string,
  kv?: KeyValueStore,
): Promise<void> => {
  const cleanId: string = conversationId.trim();
  if (cleanId.length === 0) return;
  pendingContinuityCache.delete(cleanId);
  try {
    const store: KeyValueStore = kv ?? getChatKvStore();
    await store.delete(`${PENDING_CONTINUITY_PREFIX}${cleanId}`);
  } catch (_e) {
    hilog.warn(DOMAIN, TAG, 'failed to delete continuity context');
  }
};

// ── 长轮询消费者 + 被动快照上报调度器 ──

class CrossDeviceContinuityRuntimeController {
  private foreground: boolean = false;
  private destroyed: boolean = false;
  private pollEpoch: number = 0;
  private polling: boolean = false;
  private activeClient: MacGatewayClient | null = null;
  private boundGatewayKey: string = '';
  private eventsUnsupportedKey: string = '';
  private checkpointUnsupportedKey: string = '';
  private checkpointReadUnsupportedKey: string = '';
  private checkpointReadId: number = 0;
  private checkpointUploadEpoch: number = 0;
  private checkpointUploadTail: Promise<void> = Promise.resolve();
  private sinceSeq: number = 0;
  private backoffAttempt: number = 0;
  private retryTimer: number = -1;
  private fallbackHandoffPollTimer: number = -1;
  private handoffPullInFlight: boolean = false;
  private sseConnected: boolean = false;
  private activeKvStore: KeyValueStore | null = null;
  private checkpointDebounceTimer: number = -1;
  private signalExpiryTimer: number = -1;
  private listeners: Set<DeviceEventListener> = new Set<DeviceEventListener>();

  // 供对话页右上角 40vp 动态位读取的实时跨端状态
  private cachedCheckpoints: DeviceSessionCheckpoint[] = [];
  private latestHandoffSignal: TopBarHandoffPreviewSignal | null = null;
  private latestWhisperSignal: TopBarWhisperSignal | null = null;
  private dismissedHandoffKeys: Set<string> = new Set<string>();
  private selfDeviceIds: string[] = [];

  subscribe(listener: DeviceEventListener): () => void {
    this.listeners.add(listener);
    return (): void => { this.listeners.delete(listener); };
  }

  onSseConnectionChanged(connected: boolean): void {
    this.sseConnected = connected;
    if (connected) {
      this.stopFallbackHandoffPoll();
    } else if (this.foreground && this.activeKvStore !== null) {
      this.ensureFallbackHandoffPoll(this.activeKvStore);
    }
  }

  onForeground(kv?: KeyValueStore): void {
    const store: KeyValueStore = kv ?? getChatKvStore();
    this.activeKvStore = store;
    if (this.foreground) {
      // 已在前台再次回调时仍主动补拉一次接力，防止遗漏
      this.pullPendingHandoffsNow(store).catch((): void => {});
      return;
    }
    this.destroyed = false;
    this.foreground = true;
    this.backoffAttempt = 0;
    this.startLoop(store, true);
    this.pullPendingHandoffsNow(store).catch((): void => {});
    if (!this.sseConnected) {
      this.ensureFallbackHandoffPoll(store);
    }
    this.updateSignalExpiry();
  }

  onBackground(): void {
    this.foreground = false;
    this.stopFallbackHandoffPoll();
    this.stopLoop();
    this.updateSignalExpiry();
  }

  onNetworkRecovered(kv?: KeyValueStore): void {
    if (!this.foreground) return;
    const store: KeyValueStore = kv ?? getChatKvStore();
    this.activeKvStore = store;
    this.pullPendingHandoffsNow(store).catch((): void => {});
    if (this.polling) return;
    this.backoffAttempt = 0;
    this.startLoop(store, true);
    if (!this.sseConnected) {
      this.ensureFallbackHandoffPoll(store);
    }
  }

  onPairingChanged(kv?: KeyValueStore): void {
    const store: KeyValueStore = kv ?? getChatKvStore();
    this.activeKvStore = store;
    this.eventsUnsupportedKey = '';
    this.checkpointUnsupportedKey = '';
    this.checkpointReadUnsupportedKey = '';
    this.boundGatewayKey = '';
    this.sinceSeq = 0;
    this.cachedCheckpoints = [];
    this.dismissedHandoffKeys.clear();
    this.latestHandoffSignal = null;
    if (this.latestWhisperSignal?.kind === 'proactive_whisper') this.latestWhisperSignal = null;
    this.cancelPendingCheckpointUpload();
    this.stopFallbackHandoffPoll();
    this.stopLoop();
    if (this.foreground) {
      this.backoffAttempt = 0;
      this.startLoop(store, true);
      this.pullPendingHandoffsNow(store).catch((): void => {});
      if (!this.sseConnected) this.ensureFallbackHandoffPoll(store);
    }
    this.updateSignalExpiry();
  }

  private ensureFallbackHandoffPoll(store: KeyValueStore): void {
    if (!this.foreground || this.destroyed) return;
    if (this.fallbackHandoffPollTimer !== -1) return;
    this.fallbackHandoffPollTimer = setInterval((): void => {
      if (!this.foreground || this.destroyed) {
        this.stopFallbackHandoffPoll();
        return;
      }
      if (this.sseConnected && this.eventsUnsupportedKey.length === 0) {
        this.stopFallbackHandoffPoll();
        return;
      }
      this.pullPendingHandoffsNow(store).catch((): void => {});
    }, FALLBACK_HANDOFF_POLL_INTERVAL_MS);
  }

  private stopFallbackHandoffPoll(): void {
    if (this.fallbackHandoffPollTimer !== -1) {
      clearInterval(this.fallbackHandoffPollTimer);
      this.fallbackHandoffPollTimer = -1;
    }
  }

  /**
   * 主动拉取待接续的显式接力并自动进入当前对话（支持前台恢复立即补拉、事件通知补拉、以及无实时通道时的降级轮询）。
   */
  async pullPendingHandoffsNow(kv?: KeyValueStore): Promise<void> {
    if (!this.foreground || this.destroyed || this.handoffPullInFlight) return;
    const store: KeyValueStore = kv ?? this.activeKvStore ?? getChatKvStore();
    this.handoffPullInFlight = true;
    try {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
      if (!this.foreground || this.destroyed) return;
      this.updateSelfDeviceIds(cfg);
      const conn: MacGatewayConnection | null = cfg.cloud;
      if (conn === null) return;
      const res: ConversationHandoffListResponse = await MacGatewayClient.of(conn).getLatestHandoffs(undefined, 'cloud');
      if (!this.foreground || this.destroyed) return;
      const receivedAt: number = Date.now();
      for (let i: number = 0; i < res.items.length; i++) {
        const item: ConversationHandoffItem = res.items[i];
        item.gatewayId = conn.gatewayId;
        item.pairedDeviceId = conn.deviceId;
        if (res.serverTimeMs > 0) {
          item.localExpiresAtMs = receivedAt + item.expiresAtMs - res.serverTimeMs;
        }
        if (receivedAt >= (item.localExpiresAtMs ?? item.expiresAtMs)) continue;
        if (item.sourceDeviceId.length > 0 && this.selfDeviceIds.indexOf(item.sourceDeviceId) >= 0) continue;
        if (item.targetDeviceId !== undefined && item.targetDeviceId !== conn.deviceId) continue;
        if (item.targetDeviceId === undefined && item.targetPlatform !== undefined && item.targetPlatform !== 'harmony') {
          continue;
        }
        await dispatchIncomingHandoffItem(item, store).catch((): void => {});
      }
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (err instanceof MacGatewayError && (err.kind === 'unauthorized' || err.statusCode === 401)) {
        await clearRevokedGatewayPairing(store, (await loadDualSlotGateways(store)).cloud!).catch((): void => {});
      }
    } finally {
      this.handoffPullInFlight = false;
    }
  }

  onDestroy(): void {
    this.destroyed = true;
    this.onBackground();
    this.cancelPendingCheckpointUpload();
    this.cachedCheckpoints = [];
    this.latestHandoffSignal = null;
    this.latestWhisperSignal = null;
    this.dismissedHandoffKeys.clear();
    this.listeners.clear();
  }

  // ── 顶栏动态位读取与状态维护 ──

  currentHandoffPreviewSignal(nowMs: number = Date.now()): TopBarHandoffPreviewSignal | null {
    if (this.latestHandoffSignal !== null && nowMs < this.latestHandoffSignal.expiresAtMs) {
      return this.latestHandoffSignal;
    }
    const freshCp: DeviceSessionCheckpoint | null = pickLatestFreshCheckpoint(
      this.cachedCheckpoints,
      this.selfDeviceIds,
      nowMs,
      this.dismissedHandoffKeys,
    );
    if (freshCp === null) return null;
    return {
      id: `cp:${freshCp.deviceId}:${freshCp.updatedAtMs}`,
      kind: 'checkpoint',
      sourceDeviceId: freshCp.deviceId,
      sourceDeviceName: freshCp.deviceName,
      sourcePlatform: freshCp.platform,
      title: freshCp.title ?? freshCp.continuity?.topicTitle ?? `${freshCp.deviceName} 的最近对话`,
      summary: freshCp.summary,
      remoteRunning: freshCp.continuity?.activeTaskStatus === 'running',
      createdAtMs: freshCp.updatedAtMs,
      expiresAtMs: deviceCheckpointFreshUntil(freshCp),
      checkpoint: freshCp,
    };
  }

  currentWhisperSignal(nowMs: number = Date.now()): TopBarWhisperSignal | null {
    const signal: TopBarWhisperSignal | null = this.latestWhisperSignal;
    return signal !== null && nowMs < signal.expiresAtMs ? signal : null;
  }

  recordIncomingHandoff(item: ConversationHandoffItem): void {
    const expiry: number = item.localExpiresAtMs ?? item.expiresAtMs;
    const id: string = `ho:${item.id}`;
    if (!this.foreground || item.kind === 'return_result' || Date.now() >= expiry || this.dismissedHandoffKeys.has(id)) return;
    const latest: TopBarHandoffPreviewSignal | null = this.currentHandoffPreviewSignal();
    if (latest !== null && latest.kind !== 'checkpoint' && latest.createdAtMs > item.createdAtMs) return;
    this.latestHandoffSignal = {
      id,
      kind: 'handoff',
      sourceDeviceId: item.sourceDeviceId,
      sourceDeviceName: item.sourceDeviceName,
      sourcePlatform: item.sourcePlatform,
      title: item.title ?? item.continuity?.topicTitle ?? '跨端接力对话',
      summary: item.summary,
      remoteRunning: item.continuity?.activeTaskStatus === 'running',
      createdAtMs: item.createdAtMs,
      expiresAtMs: expiry,
      handoffItem: item,
    };
    this.updateSignalExpiry();
  }

  private updateSignalExpiry(): void {
    if (this.signalExpiryTimer !== -1) {
      clearTimeout(this.signalExpiryTimer);
      this.signalExpiryTimer = -1;
    }
    bumpContinuityUiTick();
    if (!this.foreground) return;
    const now: number = Date.now();
    const next: number = Math.min(
      this.currentHandoffPreviewSignal(now)?.expiresAtMs ?? Infinity,
      this.currentWhisperSignal(now)?.expiresAtMs ?? Infinity,
    );
    if (Number.isFinite(next)) {
      this.signalExpiryTimer = setTimeout((): void => {
        this.signalExpiryTimer = -1;
        this.updateSignalExpiry();
      }, Math.max(1, next - now));
    }
  }

  recordVoiceCallRecapWhisper(durationSeconds: number, conversationId?: string): void {
    if (this.destroyed || durationSeconds <= 20) return;
    const mins: number = Math.max(1, Math.round(durationSeconds / 60));
    const now: number = Date.now();
    this.latestWhisperSignal = {
      id: `voice-recap:${now}`,
      kind: 'voice_recap',
      title: '整理刚才的语音纪要？',
      body: `刚结束约 ${durationSeconds < 60 ? `${durationSeconds} 秒` : `${mins} 分钟`}的语音通话，可一键提炼要点与待办。`,
      conversationId,
      suggestedPrompt: '帮我把刚才那通语音通话的重点、决定和待办整理成简洁纪要。',
      createdAtMs: now,
      expiresAtMs: now + WHISPER_TTL_MS,
    };
    this.updateSignalExpiry();
  }

  recordWakeupWhisper(title: string, body: string, conversationId?: string): void {
    const cleanBody: string = body.trim();
    if (this.destroyed || cleanBody.length === 0) return;
    const now: number = Date.now();
    this.latestWhisperSignal = {
      id: `wakeup:${now}`,
      kind: 'wakeup',
      title: title.trim() || '后台进展已落回',
      body: cleanBody,
      conversationId,
      createdAtMs: now,
      expiresAtMs: now + WHISPER_TTL_MS,
    };
    this.updateSignalExpiry();
  }

  clearHandoffPreviewSignal(signalId?: string): void {
    if (signalId !== undefined) this.dismissedHandoffKeys.add(signalId);
    if (signalId === undefined || this.latestHandoffSignal?.id === signalId) {
      this.latestHandoffSignal = null;
    }
    this.updateSignalExpiry();
  }

  clearWhisperSignal(signalId?: string): void {
    if (signalId === undefined || this.latestWhisperSignal?.id === signalId) {
      this.latestWhisperSignal = null;
      this.updateSignalExpiry();
    }
  }

  // ── 被动活跃会话快照防抖上报（每轮正常对话结束后静默触发，不阻塞 UI） ──

  schedulePassiveCheckpoint(conversation: Conversation, kv?: KeyValueStore): void {
    if (this.destroyed) return;
    if (this.checkpointDebounceTimer !== -1) {
      clearTimeout(this.checkpointDebounceTimer);
    }
    const store: KeyValueStore = kv ?? getChatKvStore();
    const epoch: number = ++this.checkpointUploadEpoch;
    this.checkpointDebounceTimer = setTimeout((): void => {
      this.checkpointDebounceTimer = -1;
      this.checkpointUploadTail = this.checkpointUploadTail.then(async (): Promise<void> => {
        if (epoch === this.checkpointUploadEpoch) await this.uploadPassiveCheckpoint(conversation, store, epoch);
      }).catch((): void => {});
    }, CHECKPOINT_DEBOUNCE_MS);
  }

  private cancelPendingCheckpointUpload(): void {
    this.checkpointUploadEpoch++;
    if (this.checkpointDebounceTimer !== -1) {
      clearTimeout(this.checkpointDebounceTimer);
      this.checkpointDebounceTimer = -1;
    }
  }

  private async uploadPassiveCheckpoint(conversation: Conversation, store: KeyValueStore, epoch: number): Promise<void> {
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    const conn: MacGatewayConnection | null = cfg.cloud;
    if (conn === null) return;
    const key: string = `${conn.gatewayId}:${conn.deviceId}:${conn.token}`;
    if (this.checkpointUnsupportedKey === key) return;
    const continuity: HandoffContinuityPacket = await buildContinuityPacketForConversation(
      conversation,
      store,
      'passive_checkpoint',
    );
    const req: DeviceSessionCheckpointUpsertRequest | null = buildDeviceSessionCheckpointRequest(
      conversation.id,
      conversation.title || '当前对话',
      currentMessages(conversation),
      {
        mode: 'passive_checkpoint',
        topicTitle: continuity.topicTitle,
        workingMemories: continuity.workingMemories,
        openLoops: continuity.openLoops,
        memoryRev: continuity.memoryRev,
        soulRev: continuity.soulRev,
        activeTaskStatus: 'idle',
      },
    );
    if (req === null || epoch !== this.checkpointUploadEpoch) return;
    const latest: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    if (epoch !== this.checkpointUploadEpoch || !sameGatewaySlotPairing(latest.cloud, conn)) return;
    req.continuity = continuity;
    try {
      await MacGatewayClient.of(conn).putSelfDeviceCheckpoint(req, 'cloud');
    } catch (e) {
      if (epoch !== this.checkpointUploadEpoch) return;
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (err instanceof MacGatewayError && (err.kind === 'unauthorized' || err.statusCode === 401)) {
        await clearRevokedGatewayPairing(store, conn);
        return;
      }
      if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode ?? 0)) {
        this.checkpointUnsupportedKey = key;
        return;
      }
      hilog.warn(DOMAIN, TAG, 'passive checkpoint upload skipped: %{public}s', err.message);
    }
  }

  private async refreshCheckpoints(client: MacGatewayClient, conn: MacGatewayConnection, epoch: number): Promise<void> {
    const key: string = `${conn.gatewayId}:${conn.deviceId}:${conn.token}`;
    if (this.checkpointReadUnsupportedKey === key || !this.isCurrentPoll(epoch)) return;
    const readId: number = ++this.checkpointReadId;
    try {
      const res: DeviceCheckpointsResponse = await client.getDeviceCheckpoints('cloud');
      if (!this.isCurrentPoll(epoch) || readId !== this.checkpointReadId) return;
      const now: number = Date.now();
      const next: DeviceSessionCheckpoint[] = [];
      for (let i: number = 0; i < res.checkpoints.length; i++) {
        const cp: DeviceSessionCheckpoint = res.checkpoints[i];
        cp.gatewayId = conn.gatewayId;
        cp.pairedDeviceId = conn.deviceId;
        if (res.serverTimeMs > 0) {
          cp.localExpiresAtMs = now + cp.expiresAtMs - res.serverTimeMs;
        }
        next.push(cp);
      }
      this.cachedCheckpoints = next;
      this.updateSignalExpiry();
    } catch (e) {
      if (!this.isCurrentPoll(epoch) || readId !== this.checkpointReadId) return;
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode ?? 0)) {
        this.checkpointReadUnsupportedKey = key;
        return;
      }
      throw err;
    }
  }

  // ── 内部长轮询循环（GET /v2/devices/self/events?sinceSeq=...&wait=25） ──

  private updateSelfDeviceIds(cfg: DualSlotGatewayConfig): void {
    const ids: string[] = [];
    if (cfg.cloud !== null && cfg.cloud.deviceId.length > 0) ids.push(cfg.cloud.deviceId);
    if (cfg.mac !== null && cfg.mac.deviceId.length > 0 && ids.indexOf(cfg.mac.deviceId) < 0) {
      ids.push(cfg.mac.deviceId);
    }
    this.selfDeviceIds = ids;
  }

  private clearRetryTimer(): void {
    if (this.retryTimer !== -1) {
      clearTimeout(this.retryTimer);
      this.retryTimer = -1;
    }
  }

  private stopLoop(): void {
    this.pollEpoch++;
    this.polling = false;
    this.clearRetryTimer();
    if (this.activeClient !== null) {
      this.activeClient.cancelSelfDeviceEventsPoll();
      this.activeClient = null;
    }
  }

  private isCurrentPoll(epoch: number): boolean {
    return this.foreground && epoch === this.pollEpoch;
  }

  private startLoop(store: KeyValueStore, refresh: boolean): void {
    if (!this.foreground || this.polling) return;
    this.clearRetryTimer();
    const epoch: number = this.pollEpoch;
    this.polling = true;
    this.runLongPollLoop(epoch, store, refresh).catch((): void => {
      this.scheduleRetry(epoch, store);
    }).finally((): void => {
      if (epoch === this.pollEpoch) {
        this.polling = false;
        this.activeClient = null;
      }
    });
  }

  private scheduleRetry(epoch: number, store: KeyValueStore): void {
    if (!this.foreground || epoch !== this.pollEpoch) return;
    this.clearRetryTimer();
    const delayMs: number = computeSseReconnectDelayMs(this.backoffAttempt);
    this.backoffAttempt += 1;
    this.retryTimer = setTimeout((): void => {
      this.retryTimer = -1;
      if (!this.foreground || epoch !== this.pollEpoch) return;
      this.startLoop(store, false);
    }, delayMs);
  }

  private cursorKey(conn: MacGatewayConnection): string {
    return `${EVENTS_CURSOR_PREFIX}${conn.gatewayId}:${conn.deviceId}`;
  }

  private async loadCursor(store: KeyValueStore, conn: MacGatewayConnection): Promise<number> {
    try {
      const raw: string | null = await store.get(this.cursorKey(conn));
      if (raw === null) return 0;
      const parsed: number = Number(raw.trim());
      return Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : 0;
    } catch (_e) {
      return 0;
    }
  }

  private async runLongPollLoop(epoch: number, store: KeyValueStore, refresh: boolean): Promise<void> {
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    if (!this.isCurrentPoll(epoch)) return;
    this.updateSelfDeviceIds(cfg);
    const conn: MacGatewayConnection | null = cfg.cloud;
    if (conn === null) return;
    const key: string = `${conn.gatewayId}:${conn.deviceId}:${conn.token}`;
    const client: MacGatewayClient = MacGatewayClient.of(conn);
    if (refresh || this.boundGatewayKey !== key) this.refreshCheckpoints(client, conn, epoch).catch((): void => {});
    if (this.eventsUnsupportedKey === key) return;
    if (this.boundGatewayKey !== key) {
      const cursor: number = await this.loadCursor(store, conn);
      if (!this.isCurrentPoll(epoch)) return;
      this.boundGatewayKey = key;
      this.sinceSeq = cursor;
    }
    this.activeClient = client;

    while (this.isCurrentPoll(epoch)) {
      const requestedSeq: number = this.sinceSeq;
      let res: DeviceEventsResponse;
      try {
        res = await client.pollSelfDeviceEvents(requestedSeq, DEVICE_EVENTS_DEFAULT_WAIT_SECONDS);
      } catch (e) {
        if (!this.isCurrentPoll(epoch)) return;
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (err instanceof MacGatewayError && (err.kind === 'unauthorized' || err.statusCode === 401)) {
          await clearRevokedGatewayPairing(store, conn);
          if (this.isCurrentPoll(epoch)) this.onPairingChanged(store);
          return;
        }
        if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode ?? 0)) {
          this.eventsUnsupportedKey = key;
          if (!this.sseConnected) this.ensureFallbackHandoffPoll(store);
          return;
        }
        throw err;
      }
      if (!this.isCurrentPoll(epoch)) return;
      if (res.latestSeq < requestedSeq) {
        // A poll above the restarted sequence returns no events, even when the new ring has entries.
        this.sinceSeq = 0;
        this.checkpointReadId++;
        this.cachedCheckpoints = [];
        this.latestHandoffSignal = null;
        if (this.latestWhisperSignal?.kind === 'proactive_whisper') this.latestWhisperSignal = null;
        this.updateSignalExpiry();
        await store.put(this.cursorKey(conn), '0').catch((): void => {});
        this.refreshCheckpoints(client, conn, epoch).catch((): void => {});
        continue;
      }
      let checkpointChanged: boolean = false;
      for (const ev of res.events) {
        if (ev.seq <= requestedSeq || this.selfDeviceIds.indexOf(ev.sourceDeviceId) >= 0) continue;
        if (ev.type === 'handoff.checkpoint') checkpointChanged = true;
        this.handleDeviceEvent(ev, conn, res.serverTimeMs, store);
      }
      // Checkpoint events carry a change notification. Only the list contains the resumable conversation.
      if (checkpointChanged) await this.refreshCheckpoints(client, conn, epoch);
      if (!this.isCurrentPoll(epoch)) return;
      this.backoffAttempt = 0;
      if (res.latestSeq !== requestedSeq) {
        this.sinceSeq = res.latestSeq;
        await store.put(this.cursorKey(conn), `${res.latestSeq}`).catch((): void => {});
      }
    }
  }

  private handleDeviceEvent(
    ev: DeviceEvent,
    conn: MacGatewayConnection,
    serverTimeMs: number,
    store: KeyValueStore,
  ): void {
    const now: number = Date.now();
    const clockOffset: number = serverTimeMs > 0 ? now - serverTimeMs : 0;
    const localCreatedAt: number = ev.createdAtMs > 0 ? ev.createdAtMs + clockOffset : now;
    if (ev.type === 'handoff.created') {
      const payloadItem: ConversationHandoffItem | null = ev.payload !== undefined
        ? normalizeConversationHandoffItem(ev.payload as RawConversationHandoffItem, 'cloud')
        : null;
      if (payloadItem !== null) {
        payloadItem.gatewayId = conn.gatewayId;
        payloadItem.pairedDeviceId = conn.deviceId;
        if (serverTimeMs > 0) {
          payloadItem.localExpiresAtMs = now + payloadItem.expiresAtMs - serverTimeMs;
        }
        dispatchIncomingHandoffItem(payloadItem, store).catch((): void => {});
      } else {
        this.pullPendingHandoffsNow(store).catch((): void => {});
      }
    } else if (ev.type === 'relay.created') {
      const payload: JsonObject = ev.payload ?? {};
      const relay: AmberRelayItemMeta | null = normalizeRelayItemMeta(payload as Partial<AmberRelayItemMeta>);
      if (relay !== null && !this.dismissedHandoffKeys.has(`relay:${relay.id}`)) {
        const expiresAt: number = relay.expiresAtMs > 0
          ? relay.expiresAtMs + clockOffset : localCreatedAt + HANDOFF_SIGNAL_TTL_MS;
        this.latestHandoffSignal = {
          id: `relay:${relay.id}`,
          kind: 'relay',
          sourceDeviceId: ev.sourceDeviceId,
          sourceDeviceName: ev.sourceDeviceName,
          sourcePlatform: ev.sourcePlatform,
          title: relay.filename ?? (relay.kind === 'image' ? '收到一张跨端图片' : '收到一个跨端文件'),
          summary: `来自 ${ev.sourceDeviceName}`,
          remoteRunning: false,
          createdAtMs: ev.createdAtMs,
          expiresAtMs: expiresAt,
          relayItem: relay,
        };
        this.updateSignalExpiry();
      }
    } else if (ev.type === 'proactive.whisper') {
      const payload: JsonObject = ev.payload ?? {};
      const title: string = typeof payload['title'] === 'string' && (payload['title'] as string).trim().length > 0
        ? (payload['title'] as string).trim() : 'Amber 悄悄话';
      const body: string = typeof payload['body'] === 'string' && (payload['body'] as string).trim().length > 0
        ? (payload['body'] as string).trim()
        : (typeof payload['summary'] === 'string' ? (payload['summary'] as string).trim() : '');
      const prompt: string | undefined = typeof payload['suggestedPrompt'] === 'string'
        && (payload['suggestedPrompt'] as string).trim().length > 0
        ? (payload['suggestedPrompt'] as string).trim() : undefined;
      if (body.length > 0 && localCreatedAt + WHISPER_TTL_MS > now) {
        this.latestWhisperSignal = {
          id: `whisper:${ev.entityId ?? ev.seq}`,
          kind: 'proactive_whisper',
          title,
          body,
          sourceDeviceName: ev.sourceDeviceName,
          suggestedPrompt: prompt,
          createdAtMs: localCreatedAt,
          expiresAtMs: localCreatedAt + WHISPER_TTL_MS,
        };
        this.updateSignalExpiry();
      }
    }

    for (const listener of this.listeners) {
      try {
        listener(ev, conn);
      } catch (_e) {}
    }
  }
}

const sharedContinuityRuntime: CrossDeviceContinuityRuntimeController = new CrossDeviceContinuityRuntimeController();

export const getCrossDeviceContinuityRuntime = (): CrossDeviceContinuityRuntimeController => sharedContinuityRuntime;
