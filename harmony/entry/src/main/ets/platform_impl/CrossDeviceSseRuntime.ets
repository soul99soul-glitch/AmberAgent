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
  CrossDeviceSseEnvelope,
  CrossDeviceSseState,
  DeviceCallPollItem,
  DeviceCapabilitiesSnapshot,
  DualSlotGatewayConfig,
  KeyValueStore,
} from '@amber/chat-domain';
import {
  SSE_IDLE_TIMEOUT_MS,
  computeSseReconnectDelayMs,
  isCrossDeviceEndpointUnsupportedStatus,
  normalizeDeviceCallPollItem,
  normalizeDeviceCapabilitiesSnapshot,
  parseSseSyncHint,
  shouldFallbackToPolling,
} from '@amber/chat-domain';
import { getChatKvStore } from '../di/AppContainer.ets';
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
  updateCachedOnlineDevicePresence,
} from './CrossDeviceWave2Runtime.ets';
import { hydrateAgentSoulOnForeground } from './AgentSoulSync.ets';
import { syncMemoryOnForeground } from './MemorySync.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.CrossDeviceSSE';
const SSE_CURSOR_KEY_PREFIX: string = 'xdev_sse_cursor_v1:';

export const APP_STORAGE_XDEV_SSE_CONNECTED: string = 'xdevSseConnected';
export const APP_STORAGE_XDEV_SSE_UNSUPPORTED: string = 'xdevSseUnsupported';

export type CrossDeviceSseListener = (envelope: CrossDeviceSseEnvelope) => void;
export type CrossDeviceSseStateListener = (state: CrossDeviceSseState) => void;

class CrossDeviceSseRuntimeController {
  private state: CrossDeviceSseState = 'disconnected';
  private foreground: boolean = false;
  private activeHandle: CrossDeviceEventStreamHandle | null = null;
  private boundGatewayKey: string = '';
  private unsupportedGatewayKey: string = '';
  private lastEventSeq: number = 0;
  private reconnectAttempt: number = 0;
  private disconnectedSinceMs: number = 0;
  private reconnectTimer: number = -1;
  private idleTimer: number = -1;
  private connectionEpoch: number = 0;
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
    this.reconnectAttempt = 0;
    this.connectNow(kv ?? getChatKvStore()).catch((): void => {});
  }

  onBackground(): void {
    this.foreground = false;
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
      this.connectNow(kv ?? getChatKvStore()).catch((): void => {});
    }
  }

  onDestroy(): void {
    this.foreground = false;
    this.teardownStream('disconnected', false);
    this.listeners.clear();
    this.stateListeners.clear();
  }

  private publishState(next: CrossDeviceSseState): void {
    if (this.state === next) return;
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
    getDeviceToolMailboxRuntime().setSseManaged(next === 'connected');
    this.stateListeners.forEach((fn: CrossDeviceSseStateListener): void => {
      try { fn(next); } catch (_e) {}
    });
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

  private persistCursor(store: KeyValueStore, conn: MacGatewayConnection, seq: number): void {
    if (seq <= 0) return;
    store.put(this.cursorKey(conn), `${seq}`).catch((): void => {});
  }

  private async connectNow(store: KeyValueStore): Promise<void> {
    if (!this.foreground) return;
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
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
    this.boundGatewayKey = key;
    const epoch: number = this.connectionEpoch;
    if (this.lastEventSeq <= 0) {
      this.lastEventSeq = await this.loadSavedCursor(store, conn);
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
        this.armIdleWatchdog(epoch, store);
      },
      onActivity: (): void => {
        if (epoch !== this.connectionEpoch || !this.foreground) return;
        this.armIdleWatchdog(epoch, store);
      },
      onEvent: (envelope: CrossDeviceSseEnvelope): void => {
        if (epoch !== this.connectionEpoch || !this.foreground) return;
        this.armIdleWatchdog(epoch, store);
        if (envelope.eventSeq > this.lastEventSeq) {
          this.lastEventSeq = envelope.eventSeq;
          this.persistCursor(store, conn, this.lastEventSeq);
        }
        this.dispatchEnvelope(envelope, store);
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
        if (epoch !== this.connectionEpoch) return;
        this.teardownStream('disconnected', true);
        this.scheduleReconnect(store);
      },
    });
  }

  private dispatchEnvelope(envelope: CrossDeviceSseEnvelope, store: KeyValueStore): void {
    if (envelope.type === 'device_call.queued') {
      const item: DeviceCallPollItem | null = normalizeDeviceCallPollItem(envelope.payload as Partial<DeviceCallPollItem>);
      if (item !== null) {
        getDeviceToolMailboxRuntime().handleIncomingSseCall(item).catch((): void => {});
      }
    } else if (envelope.type === 'device.presence') {
      const snap: DeviceCapabilitiesSnapshot | null = normalizeDeviceCapabilitiesSnapshot(
        envelope.payload as Partial<DeviceCapabilitiesSnapshot>,
      );
      if (snap !== null) {
        updateCachedOnlineDevicePresence(snap);
      }
    } else if (envelope.type === 'sync.hint') {
      const hint = parseSseSyncHint(envelope.payload);
      if (hint !== null) {
        if (hint.domain === 'soul') hydrateAgentSoulOnForeground();
        else if (hint.domain === 'memory') syncMemoryOnForeground();
        else if (hint.domain === 'todos') syncPersonalTodosWithCloud(store).catch((): void => {});
        else if (hint.domain === 'rules') syncRulesWithCloud(store).catch((): void => {});
      }
    } else if (envelope.type === 'stream.reset') {
      if (typeof envelope.payload === 'object' && envelope.payload !== null && !Array.isArray(envelope.payload)) {
        const latestSeq = (envelope.payload as Record<string, Object>)['latestEventSeq'];
        if (typeof latestSeq === 'number' && Number.isFinite(latestSeq) && latestSeq >= 0) {
          this.lastEventSeq = Math.floor(latestSeq);
        }
      }
    }

    this.listeners.forEach((listener: CrossDeviceSseListener): void => {
      try { listener(envelope); } catch (_e) {}
    });
  }
}

const sharedSseRuntime: CrossDeviceSseRuntimeController = new CrossDeviceSseRuntimeController();

export const getCrossDeviceSseRuntime = (): CrossDeviceSseRuntimeController => sharedSseRuntime;
