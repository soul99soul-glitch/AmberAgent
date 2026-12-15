// CrossDeviceSseRuntime.ets — 跨设备二期 B：前台 SSE 实时事件通道与断线续传/404 降级调度器
// 规则（严格对齐 §2.2）：
//   - 前台连接 GET /v2/events/stream?after=<seq>&deviceState=active（复用 MacGatewayClient SPKI pinning）；
//   - 45s 无任何字节（含 `: ping`）视为半开连接主动断开重连；
//   - 指数退避 1s -> 2s -> 4s -> 8s -> 15s（±20% 抖动）；
//   - 退后台立即关闭 SSE（云端改走 HMS 后台推送），回前台立即重连；
//   - 服务端返回 404 时静默降级为 unsupported（回到既有轮询），绝不报错；
//   - SSE connected 期间停止冗余轮询，并接管 device_call.queued / sync.hint / device.presence / stream.reset 等事件。

import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  ConversationHandoffItem,
  CrossDeviceSseEnvelope,
  CrossDeviceSseState,
  DeviceCallPollItem,
  DualSlotGatewayConfig,
  KeyValueStore,
  RawConversationHandoffItem,
  ReturnResultDeliveryStatus,
} from '@amber/chat-domain';
import {
  SSE_IDLE_TIMEOUT_MS,
  SSE_POLL_FALLBACK_DELAY_MS,
  computeSseReconnectDelayMs,
  isCrossDeviceEndpointUnsupportedStatus,
  normalizeConversationHandoffItem,
  normalizeDeviceCallPollItem,
  normalizeCrossDeviceCallResponse,
  normalizeOrchestrationCardFromWire,
  upsertCrossDeviceCardInConversation,
  parseSseSyncHint,
  shouldFallbackToPolling,
} from '@amber/chat-domain';
import { getChatKvStore, getConversationRunService } from '../di/AppContainer.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadDualSlotGateways,
  type CrossDeviceEventStreamHandle,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';
import { getDeviceToolMailboxRuntime } from './DeviceToolMailboxRuntime.ets';
import {
  markCrossDeviceApiFeatureUnsupported,
  syncPersonalTodosWithCloud,
  syncRulesWithCloud,
  refreshCachedOnlineDevices,
} from './CrossDeviceWave2Runtime.ets';
import {
  autoAcceptIncomingHandoff,
  handleIncomingReturnResultHandoff,
  persistCloudDeviceCallReceipt,
} from './CrossDeviceToolsRuntime.ets';
import { getCrossDeviceContinuityRuntime } from './CrossDeviceContinuityRuntime.ets';
import type { Conversation, CrossDeviceCallResponse, JsonObject, UIMessagePartCrossDeviceCard } from '@amber/chat-domain';
import { hydrateAgentSoulOnForeground } from './AgentSoulSync.ets';
import { syncMemoryOnForeground } from './MemorySync.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.CrossDeviceSSE';
const SSE_CURSOR_KEY_PREFIX: string = 'xdev_sse_cursor_v1:';

export const APP_STORAGE_XDEV_SSE_CONNECTED: string = 'xdevSseConnected';
export const APP_STORAGE_XDEV_SSE_UNSUPPORTED: string = 'xdevSseUnsupported';

export type CrossDeviceSseListener = (envelope: CrossDeviceSseEnvelope) => Promise<void>;
export type CrossDeviceSseStateListener = (state: CrossDeviceSseState) => void;

class CrossDeviceSseRuntimeController {
  private state: CrossDeviceSseState = 'disconnected';
  private foreground: boolean = false;
  private activeHandle: CrossDeviceEventStreamHandle | null = null;
  private boundGatewayKey: string = '';
  private unsupportedGatewayKey: string = '';
  private lastEventSeq: number = 0;
  private eventTail: Promise<void> = Promise.resolve();
  private reconnectAttempt: number = 0;
  private disconnectedSinceMs: number = 0;
  private reconnectTimer: number = -1;
  private idleTimer: number = -1;
  private mailboxFallbackTimer: number = -1;
  private connectionEpoch: number = 0;
  private presenceRevision: number = 0;
  private listeners: Set<CrossDeviceSseListener> = new Set<CrossDeviceSseListener>();
  private stateListeners: Set<CrossDeviceSseStateListener> = new Set<CrossDeviceSseStateListener>();

  getState(): CrossDeviceSseState {
    return this.state;
  }

  isConnected(): boolean {
    return this.state === 'connected';
  }

  shouldUseFallbackPolling(nowMs: number = Date.now()): boolean {
    return shouldFallbackToPolling(this.state, this.disconnectedSinceMs, nowMs);
  }

  subscribe(listener: CrossDeviceSseListener): () => void {
    this.listeners.add(listener);
    return (): void => {
      this.listeners.delete(listener);
    };
  }

  subscribeState(listener: CrossDeviceSseStateListener): () => void {
    this.stateListeners.add(listener);
    return (): void => {
      this.stateListeners.delete(listener);
    };
  }

  onForeground(kv?: KeyValueStore): void {
    this.foreground = true;
    if (!this.isConnected()) this.disconnectedSinceMs = Date.now();
    this.reconnectAttempt = 0;
    if (!this.isConnected() && this.state !== 'unsupported') this.holdMailboxForSse();
    this.connectNow(kv ?? getChatKvStore()).catch((): void => {});
  }

  onBackground(): void {
    this.foreground = false;
    this.clearMailboxFallbackTimer();
    this.teardownStream('disconnected', false);
  }

  onNetworkRecovered(kv?: KeyValueStore): void {
    if (!this.foreground) return;
    if (this.state === 'connected' || this.state === 'unsupported') return;
    this.reconnectAttempt = 0;
    this.connectNow(kv ?? getChatKvStore()).catch((): void => {});
  }

  onPairingChanged(kv?: KeyValueStore): void {
    this.unsupportedGatewayKey = '';
    this.lastEventSeq = 0;
    this.reconnectAttempt = 0;
    this.teardownStream('disconnected', false);
    if (this.foreground) {
      this.disconnectedSinceMs = Date.now();
      this.holdMailboxForSse();
      this.connectNow(kv ?? getChatKvStore()).catch((): void => {});
    }
  }

  onDestroy(): void {
    this.foreground = false;
    this.clearMailboxFallbackTimer();
    this.teardownStream('disconnected', false);
    this.listeners.clear();
    this.stateListeners.clear();
  }

  private publishState(next: CrossDeviceSseState): void {
    if (this.state === next) return;
    const wasConnected: boolean = this.state === 'connected';
    this.state = next;
    if (next === 'connected') {
      this.disconnectedSinceMs = 0;
    } else if (next === 'disconnected' && this.disconnectedSinceMs === 0) {
      this.disconnectedSinceMs = Date.now();
    }
    try {
      AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_SSE_CONNECTED, next === 'connected');
      AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_SSE_UNSUPPORTED, next === 'unsupported');
    } catch (_e) {
      // 非 UI 环境忽略
    }
    if (next === 'connected' || next === 'unsupported') {
      this.clearMailboxFallbackTimer();
      getDeviceToolMailboxRuntime().setSseManaged(next === 'connected');
    } else if (this.foreground && wasConnected) {
      this.holdMailboxForSse();
    }
    getCrossDeviceContinuityRuntime().onSseConnectionChanged(next === 'connected');
    this.notifyStateListeners();
  }

  private notifyStateListeners(): void {
    for (const listener of this.stateListeners) {
      try { listener(this.state); } catch (_e) {}
    }
  }

  private holdMailboxForSse(): void {
    this.clearMailboxFallbackTimer();
    getDeviceToolMailboxRuntime().setSseManaged(true);
    this.mailboxFallbackTimer = setTimeout((): void => {
      this.mailboxFallbackTimer = -1;
      if (!this.foreground || this.isConnected()) return;
      getDeviceToolMailboxRuntime().setSseManaged(false);
      this.notifyStateListeners();
    }, SSE_POLL_FALLBACK_DELAY_MS);
  }

  private clearMailboxFallbackTimer(): void {
    if (this.mailboxFallbackTimer < 0) return;
    clearTimeout(this.mailboxFallbackTimer);
    this.mailboxFallbackTimer = -1;
  }

  private clearTimers(): void {
    if (this.reconnectTimer !== -1) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    if (this.idleTimer !== -1) {
      clearTimeout(this.idleTimer);
      this.idleTimer = -1;
    }
  }

  private armIdleWatchdog(epoch: number, store: KeyValueStore): void {
    if (this.idleTimer !== -1) {
      clearTimeout(this.idleTimer);
      this.idleTimer = -1;
    }
    this.idleTimer = setTimeout((): void => {
      if (epoch !== this.connectionEpoch || !this.foreground) return;
      hilog.warn(DOMAIN, TAG, 'SSE idle timeout (45s), reconnecting');
      this.teardownStream('disconnected', true);
      this.scheduleReconnect(store);
    }, SSE_IDLE_TIMEOUT_MS);
  }

  private teardownStream(nextState: CrossDeviceSseState, keepDisconnectedTimestamp: boolean): void {
    this.connectionEpoch += 1;
    this.clearTimers();
    const handle: CrossDeviceEventStreamHandle | null = this.activeHandle;
    this.activeHandle = null;
    if (handle !== null) {
      try { handle.close(); } catch (_e) {}
    }
    if (!keepDisconnectedTimestamp && nextState !== 'disconnected') {
      this.disconnectedSinceMs = 0;
    }
    this.publishState(nextState);
  }

  private scheduleReconnect(store: KeyValueStore): void {
    if (!this.foreground || this.state === 'unsupported') return;
    if (this.reconnectTimer !== -1) return;
    if (this.disconnectedSinceMs === 0) this.disconnectedSinceMs = Date.now();
    const delayMs: number = computeSseReconnectDelayMs(this.reconnectAttempt);
    this.reconnectAttempt += 1;
    this.reconnectTimer = setTimeout((): void => {
      this.reconnectTimer = -1;
      if (!this.foreground) return;
      this.connectNow(store).catch((): void => {});
    }, delayMs);
  }

  private cursorKey(conn: MacGatewayConnection): string {
    return `${SSE_CURSOR_KEY_PREFIX}${conn.gatewayId}:${conn.deviceId}`;
  }

  private async loadSavedCursor(store: KeyValueStore, conn: MacGatewayConnection): Promise<number> {
    try {
      const raw: string | null = await store.get(this.cursorKey(conn));
      if (raw === null) return 0;
      const parsed: number = Number(raw.trim());
      return Number.isFinite(parsed) && parsed > 0 ? Math.floor(parsed) : 0;
    } catch (_e) {
      return 0;
    }
  }

  private persistCursor(store: KeyValueStore, conn: MacGatewayConnection, seq: number): Promise<void> {
    return store.put(this.cursorKey(conn), `${seq}`);
  }

  private async connectNow(store: KeyValueStore): Promise<void> {
    if (!this.foreground) return;
    const startEpoch: number = this.connectionEpoch;
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    if (startEpoch !== this.connectionEpoch || !this.foreground) return;
    const conn: MacGatewayConnection | null = cfg.cloud;
    if (conn === null) {
      this.boundGatewayKey = '';
      this.teardownStream('disconnected', false);
      return;
    }
    const key: string = `${conn.gatewayId}:${conn.deviceId}:${conn.token}`;
    if (this.unsupportedGatewayKey === key) {
      this.publishState('unsupported');
      return;
    }
    if (this.boundGatewayKey === key && (this.state === 'connected' || this.state === 'connecting') && this.activeHandle !== null) {
      return;
    }
    this.teardownStream('connecting', true);
    const gatewayChanged: boolean = this.boundGatewayKey !== key;
    this.boundGatewayKey = key;
    const epoch: number = this.connectionEpoch;
    if (gatewayChanged || this.lastEventSeq <= 0) {
      const savedCursor: number = await this.loadSavedCursor(store, conn);
      if (epoch !== this.connectionEpoch || !this.foreground) return;
      this.lastEventSeq = savedCursor;
    }
    if (epoch !== this.connectionEpoch || !this.foreground) return;

    this.armIdleWatchdog(epoch, store);
    const client: MacGatewayClient = MacGatewayClient.of(conn);
    this.activeHandle = client.openEventStream({
      afterSeq: this.lastEventSeq > 0 ? this.lastEventSeq : undefined,
      deviceState: 'active',
      onConnected: (): void => {
        if (epoch !== this.connectionEpoch || !this.foreground) return;
        this.reconnectAttempt = 0;
        this.publishState('connected');
        if (this.lastEventSeq === 0) this.recoverQueuedCalls(client, conn, epoch);
        this.armIdleWatchdog(epoch, store);
      },
      onActivity: (): void => {
        if (epoch !== this.connectionEpoch || !this.foreground) return;
        this.armIdleWatchdog(epoch, store);
      },
      onEvent: (envelope: CrossDeviceSseEnvelope): void => {
        if (epoch !== this.connectionEpoch || !this.foreground) return;
        this.armIdleWatchdog(epoch, store);
        this.eventTail = this.eventTail.then(async (): Promise<void> => {
          if (epoch !== this.connectionEpoch || !this.foreground) return;
          if (envelope.type !== 'stream.reset' && envelope.eventSeq <= this.lastEventSeq) return;
          await this.dispatchEnvelope(envelope, conn, store);
          if (epoch !== this.connectionEpoch || !this.foreground) return;
          const resetSeq = envelope.type === 'stream.reset'
            ? (envelope.payload as JsonObject)?.['latestEventSeq'] : undefined;
          const nextSeq: number = typeof resetSeq === 'number' ? resetSeq : envelope.eventSeq;
          await this.persistCursor(store, conn, nextSeq);
          if (epoch === this.connectionEpoch) this.lastEventSeq = nextSeq;
        }).catch((): void => {
          if (epoch !== this.connectionEpoch || !this.foreground) return;
          this.teardownStream('disconnected', true);
          this.scheduleReconnect(store);
        });
      },
      onError: (err: Error | MacGatewayError): void => {
        if (epoch !== this.connectionEpoch) return;
        if (err instanceof MacGatewayError && (err.kind === 'unauthorized' || err.statusCode === 401)) {
          this.teardownStream('disconnected', false);
          clearRevokedGatewayPairing(store, conn).catch((): void => {});
          return;
        }
        if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode ?? 0)) {
          this.unsupportedGatewayKey = key;
          markCrossDeviceApiFeatureUnsupported('sse');
          this.teardownStream('unsupported', false);
          return;
        }
        this.teardownStream('disconnected', true);
        this.scheduleReconnect(store);
      },
      onClose: (): void => {
        this.eventTail.then((): void => {
          if (epoch !== this.connectionEpoch) return;
          this.teardownStream('disconnected', true);
          this.scheduleReconnect(store);
        });
      },
    });
  }

  private recoverQueuedCalls(client: MacGatewayClient, conn: MacGatewayConnection, epoch: number): void {
    client.pollDeviceCalls(0).then((items: DeviceCallPollItem[]): void => {
      if (epoch !== this.connectionEpoch || !this.foreground) return;
      for (const item of items) getDeviceToolMailboxRuntime().handleIncomingSseCall(item, conn).catch((): void => {});
    }).catch((): void => {});
  }

  private async dispatchEnvelope(
    envelope: CrossDeviceSseEnvelope, conn: MacGatewayConnection, store: KeyValueStore,
  ): Promise<void> {
    if (envelope.type === 'device_call.queued') {
      const item: DeviceCallPollItem | null = normalizeDeviceCallPollItem(envelope.payload as Partial<DeviceCallPollItem>);
      if (item !== null) {
        getDeviceToolMailboxRuntime().handleIncomingSseCall(item, conn).catch((): void => {});
      }
    } else if (envelope.type === 'device.presence') {
      // Never block queued RPCs on a presence GET, or trust a push payload as a pairing list.
      const epoch = this.connectionEpoch;
      const revision = ++this.presenceRevision;
      const current = (): boolean => this.foreground && epoch === this.connectionEpoch &&
        revision === this.presenceRevision;
      refreshCachedOnlineDevices(store, current).then(async (): Promise<void> => {
        if (current()) {
          for (const listener of this.listeners) await listener(envelope);
        }
      }).catch((): void => {});
      return;
    } else if (envelope.type === 'sync.hint') {
      const hint = parseSseSyncHint(envelope.payload);
      if (hint !== null) {
        if (hint.domain === 'soul') hydrateAgentSoulOnForeground();
        else if (hint.domain === 'memory') syncMemoryOnForeground();
        else if (hint.domain === 'todos') syncPersonalTodosWithCloud(store).catch((): void => {});
        else if (hint.domain === 'rules') syncRulesWithCloud(store).catch((): void => {});
      }
    } else if (envelope.type === 'stream.reset') {
      this.recoverQueuedCalls(MacGatewayClient.of(conn), conn, this.connectionEpoch);
    } else if (envelope.type === 'handoff.created') {
      const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(
        envelope.payload as RawConversationHandoffItem, 'cloud',
      );
      if (item !== null && item.sourceDeviceId !== conn.deviceId) {
        item.gatewayId = conn.gatewayId;
        item.pairedDeviceId = conn.deviceId;
        if (item.kind === 'return_result') {
          const status: ReturnResultDeliveryStatus = await handleIncomingReturnResultHandoff(item, store);
          if (status === 'failed') throw new Error('接力结果尚未保存');
        } else {
          await autoAcceptIncomingHandoff(item, store);
        }
      } else if (item === null) {
        // 云端 SSE 只通知有新接力，正文和附件仍从收件箱获取。
        await getCrossDeviceContinuityRuntime().pullPendingHandoffsNow(store);
      }
    } else if (envelope.type === 'device_call.completed') {
      const response: CrossDeviceCallResponse | null = normalizeCrossDeviceCallResponse(envelope.payload as JsonObject);
      if (response !== null) await persistCloudDeviceCallReceipt(response, conn, store);
    } else if (envelope.type === 'orchestration.step_updated' && envelope.conversationId !== undefined) {
      const card: UIMessagePartCrossDeviceCard | null = normalizeOrchestrationCardFromWire(envelope.payload);
      if (card !== null) {
        await getConversationRunService().mutateStoredConversation(envelope.conversationId,
          (latest: Conversation): Conversation => upsertCrossDeviceCardInConversation(latest, card, { modelId: 'cloud-gateway' }));
      }
    }

    for (const listener of this.listeners) await listener(envelope);
  }
}

const sharedSseRuntime: CrossDeviceSseRuntimeController = new CrossDeviceSseRuntimeController();

export const getCrossDeviceSseRuntime = (): CrossDeviceSseRuntimeController => sharedSseRuntime;
