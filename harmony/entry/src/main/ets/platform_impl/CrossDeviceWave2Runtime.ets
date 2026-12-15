import { isMacDecisionUnlockedForeground } from './MacGatewayTrustAuth.ets';
// CrossDeviceWave2Runtime.ets — 鸿蒙跨端大增强 Wave 2 平台运行时
// 覆盖：
//   #3 Approve Anywhere（双槽位待批拉取 + 安全决议）
//   #4 DeviceContextSnapshot 活上下文节流上报（前后台切换 + ≥60s 节流，无隐私原文）
//   #5 PersonalTodo + Memory + /v2/rules + /v2/soul 统一同步协调
//   #7 远程看屏（Android 虚拟屏截图预览）+ 一键对话接力（Conversation Handoff）

import { batteryInfo, deviceInfo } from '@kit.BasicServicesKit';
import { connection } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { image } from '@kit.ImageKit';
import { util } from '@kit.ArkTS';
import { fileIo } from '@kit.CoreFileKit';
import type { common } from '@kit.AbilityKit';
import type {
  KeyValueStore,
  RemoteGatewaySlot,
  DualSlotGatewayConfig,
  PendingApprovalItem,
  ApprovalResolveDecision,
  ApprovalResolveResponse,
  DeviceForegroundState,
  DeviceContextSnapshotPutPayload,
  DeviceContextSnapshotStatusResponse,
  PersonalTodoState,
  PersonalTodoLwwMergeResult,
  SyncTodoItem,
  TodoSyncListResponse,
  TodoSyncBatchResponse,
  ProceduralRuleItem,
  ProceduralRuleListResponse,
  CloudDialogueEvent,
  CrossDeviceCardAttachment,
  ConversationHandoffCreateRequest,
  ConversationHandoffItem,
  ConversationHandoffListResponse,
  AmberRelayItemDetail,
  AmberRelayItemMeta,
  CrossDeviceApiFeature,
  CrossDeviceApiSupportState,
  CrossDeviceInboxResponse,
  CrossDeviceCallReceipt,
  CrossDeviceCallResponse,
  DeviceCapabilitiesSnapshot,
  JsonObject,
  JsonValue,
  LanTicketResponse,
  MacDecisionTrustContext,
} from '@amber/chat-domain';
import {
  isPendingApprovalExpired,
  isApprovalResolveWaitingOrSuspended,
  canApprovePendingByVoice,
  sameGatewaySlotPairing,
  DEVICE_CONTEXT_REPORT_ENABLED_KEY,
  DEVICE_CONTEXT_MIN_INTERVAL_MS,
  DeviceContextThrottleGate,
  buildHarmonyDeviceContextPayload,
  AMBER_RELAY_MAX_BYTES,
  LAN_MAX_FILE_BYTES,
  LAN_OVER_8MB_FALLBACK_MESSAGE,
  buildApprovalResolveRequest,
  validateApprovalResolveAction,
  mergeDualSlotPendingApprovals,
  mergePersonalTodosLww,
  formatUnifiedSyncHumanSummary,
  pickLatestIncomingHandoff,
  defaultCrossDeviceApiSupport,
  markCrossDeviceFeatureUnsupported,
  isCrossDeviceEndpointUnsupportedStatus,
  newId,
  registerCrossDeviceNameResolver,
  sortOnlineDevicesByPresence,
  upsertOnlineDevicePresence,
  ScreenRelayTracker,
} from '@amber/chat-domain';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';
import { getPersonalTodoStore } from './PersonalTodoRuntime.ets';
import { syncMemoryNow, type MemorySyncRunResult } from './MemorySync.ets';
import { getAgentSoulSynchronizer } from './AgentSoulSync.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadCloudPreferredGatewayConnection,
  loadDualSlotGateways,
  type DeviceRenameResult,
  type MacGatewayConnection,
  type RemoteScreenPeekResponse,
} from './MacGatewayClient.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.Wave2';
export const screenRelayTracker: ScreenRelayTracker = new ScreenRelayTracker();

const RULES_CACHE_KEY_PREFIX: string = 'procedural_rules_cache_v1:';
// The server limits a batch to 200 rows and 256 KiB; 80 fits the local title/note limits.
const TODO_SYNC_BATCH_ITEMS: number = 80;

export const APP_STORAGE_UNIFIED_SYNC_SUMMARY: string = 'crossDeviceUnifiedSyncSummary';
export const APP_STORAGE_UNIFIED_SYNC_TIME_MS: string = 'crossDeviceUnifiedSyncTimeMs';
export const APP_STORAGE_XDEV_API_INBOX_SUPPORTED: string = 'xdevApiInboxSupported';
export const APP_STORAGE_XDEV_API_CALLS_SUPPORTED: string = 'xdevApiCallsSupported';
export const APP_STORAGE_XDEV_API_PEEK_SUPPORTED: string = 'xdevApiPeekSupported';
export const APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED: string = 'xdevApiHandoffSupported';
export const APP_STORAGE_XDEV_API_RELAY_SUPPORTED: string = 'xdevApiRelaySupported';
export const APP_STORAGE_XDEV_API_SSE_SUPPORTED: string = 'xdevApiSseSupported';
export const APP_STORAGE_XDEV_API_LAN_SUPPORTED: string = 'xdevApiLanSupported';
export const APP_STORAGE_XDEV_API_SCREEN_RECORD_SUPPORTED: string = 'xdevApiScreenRecordSupported';

let apiSupportState: CrossDeviceApiSupportState = defaultCrossDeviceApiSupport();
let apiSupportGatewayKey: string = '';
let cachedOnlineDevices: DeviceCapabilitiesSnapshot[] = [];
let onlineDevicesPairing: MacGatewayConnection | null = null;

registerCrossDeviceNameResolver((deviceId: string): string | null => {
  const clean: string = deviceId.trim();
  if (clean.length === 0) return null;
  for (let i: number = 0; i < cachedOnlineDevices.length; i++) {
    if (cachedOnlineDevices[i].deviceId === clean) {
      const name: string = cachedOnlineDevices[i].deviceName.trim();
      return name.length > 0 ? name : null;
    }
  }
  return null;
});

export const getCachedOnlineDevices = (): DeviceCapabilitiesSnapshot[] => cachedOnlineDevices.slice();

export const getCachedPairedDevices = (connection: MacGatewayConnection): DeviceCapabilitiesSnapshot[] =>
  sameGatewaySlotPairing(onlineDevicesPairing, connection)
    ? cachedOnlineDevices.filter((device: DeviceCapabilitiesSnapshot): boolean => device.deviceId !== connection.deviceId)
    : [];

export const setCachedOnlineDevices = (devices: DeviceCapabilitiesSnapshot[], connection: MacGatewayConnection): void => {
  cachedOnlineDevices = sortOnlineDevicesByPresence(devices);
  onlineDevicesPairing = connection;
};

export const updateCachedOnlineDevicePresence = (
  snapshot: DeviceCapabilitiesSnapshot, connection: MacGatewayConnection,
): void => {
  if (!sameGatewaySlotPairing(onlineDevicesPairing, connection)) {
    setCachedOnlineDevices([snapshot], connection);
    return;
  }
  cachedOnlineDevices = upsertOnlineDevicePresence(cachedOnlineDevices, snapshot);
};

export const refreshCachedOnlineDevices = async (
  kv?: KeyValueStore, current: () => boolean = (): boolean => true,
): Promise<DeviceCapabilitiesSnapshot[]> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  if (!current()) return [];
  if (cfg.cloud === null) {
    cachedOnlineDevices = [];
    onlineDevicesPairing = null;
    return [];
  }
  try {
    const list: DeviceCapabilitiesSnapshot[] = await MacGatewayClient.of(cfg.cloud).getDeviceCapabilities();
    if (!sameGatewaySlotPairing((await loadDualSlotGateways(store)).cloud, cfg.cloud) || !current()) return [];
    setCachedOnlineDevices(list, cfg.cloud);
    return list;
  } catch (e) {
    if (e instanceof MacGatewayError && e.kind === 'unauthorized') {
      if (sameGatewaySlotPairing(onlineDevicesPairing, cfg.cloud)) {
        cachedOnlineDevices = [];
        onlineDevicesPairing = null;
      }
      await clearRevokedGatewayPairing(store, cfg.cloud);
      return [];
    }
    return sameGatewaySlotPairing(onlineDevicesPairing, cfg.cloud) ? cachedOnlineDevices.slice() : [];
  }
};

const cloneDeviceSnapshotWithName = (
  existing: DeviceCapabilitiesSnapshot,
  nextName: string,
): DeviceCapabilitiesSnapshot => {
  const copy: DeviceCapabilitiesSnapshot = {
    deviceId: existing.deviceId,
    deviceName: nextName,
    platform: existing.platform,
    pushReachable: existing.pushReachable === true,
    tools: existing.tools.slice(),
  };
  if (existing.appVersion !== undefined) copy.appVersion = existing.appVersion;
  if (existing.online !== undefined) copy.online = existing.online;
  if (existing.lastSeenAtMs !== undefined) copy.lastSeenAtMs = existing.lastSeenAtMs;
  if (existing.consent !== undefined) copy.consent = existing.consent;
  if (existing.toolSpecs !== undefined) copy.toolSpecs = existing.toolSpecs;
  if (existing.peerDirect !== undefined) copy.peerDirect = existing.peerDirect;
  if (existing.lanAccel !== undefined) copy.lanAccel = existing.lanAccel;
  return copy;
};

export const applyRenamedOnlineDevice = (
  devices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
  deviceId: string,
  nextName: string,
): DeviceCapabilitiesSnapshot[] => {
  const cleanId: string = deviceId.trim();
  const cleanName: string = nextName.trim();
  if (cleanId.length === 0 || cleanName.length === 0) return sortOnlineDevicesByPresence(devices);
  const out: DeviceCapabilitiesSnapshot[] = [];
  for (let i: number = 0; i < devices.length; i++) {
    const item: DeviceCapabilitiesSnapshot = devices[i];
    out.push(item.deviceId === cleanId ? cloneDeviceSnapshotWithName(item, cleanName) : item);
  }
  return sortOnlineDevicesByPresence(out);
};

export interface RenameOnlineDeviceOutcome {
  result: DeviceRenameResult;
  devices: DeviceCapabilitiesSnapshot[];
  refreshed: boolean;
}

export const renameOnlineDevice = async (
  deviceId: string,
  name: string,
  connection?: MacGatewayConnection | null,
  kv?: KeyValueStore,
): Promise<RenameOnlineDeviceOutcome> => {
  let conn: MacGatewayConnection | null = connection ?? null;
  if (conn === null) {
    const store: KeyValueStore = kv ?? resolveChatKvStore();
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    conn = cfg.cloud;
  }
  if (conn === null) {
    throw new MacGatewayError('unreachable', 'cloud_not_paired');
  }
  const client: MacGatewayClient = MacGatewayClient.of(conn);
  const result: DeviceRenameResult = await client.renameDevice(deviceId, name);
  if (sameGatewaySlotPairing(onlineDevicesPairing, conn)) {
    cachedOnlineDevices = applyRenamedOnlineDevice(cachedOnlineDevices, result.deviceId, result.name);
  }
  let devices: DeviceCapabilitiesSnapshot[] = sameGatewaySlotPairing(onlineDevicesPairing, conn)
    ? cachedOnlineDevices.slice()
    : [];
  let refreshed: boolean = false;
  try {
    const fresh: DeviceCapabilitiesSnapshot[] = await client.getDeviceCapabilities();
    setCachedOnlineDevices(fresh, conn);
    devices = fresh;
    refreshed = true;
  } catch (_e) {
    // 刷新失败不影响本次已成功的重命名，保留即时更新后的本地状态
  }
  return { result, devices, refreshed };
};

const publishApiSupportToAppStorage = (): void => {
  try {
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_INBOX_SUPPORTED, apiSupportState.inbox);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_CALLS_SUPPORTED, apiSupportState.deviceCalls);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_PEEK_SUPPORTED, apiSupportState.screenPeek);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED, apiSupportState.handoff);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_RELAY_SUPPORTED, apiSupportState.relay);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_SSE_SUPPORTED, apiSupportState.sse);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_LAN_SUPPORTED, apiSupportState.lanTicket);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_XDEV_API_SCREEN_RECORD_SUPPORTED, apiSupportState.screenRecord);
  } catch (_e) {
    // 非 UI 环境忽略
  }
};

export const getCrossDeviceApiSupport = (): CrossDeviceApiSupportState => ({
  inbox: apiSupportState.inbox,
  deviceCalls: apiSupportState.deviceCalls,
  screenPeek: apiSupportState.screenPeek,
  handoff: apiSupportState.handoff,
  relay: apiSupportState.relay,
  sse: apiSupportState.sse,
  lanTicket: apiSupportState.lanTicket,
  screenRecord: apiSupportState.screenRecord,
});

export const resetCrossDeviceApiSupport = (gatewayKey: string = ''): void => {
  apiSupportGatewayKey = gatewayKey;
  apiSupportState = defaultCrossDeviceApiSupport();
  publishApiSupportToAppStorage();
};

const syncApiSupportGatewayKey = (conn: MacGatewayConnection | null): void => {
  const nextKey: string = conn !== null ? `${conn.gatewayId}:${conn.deviceId}` : '';
  if (nextKey !== apiSupportGatewayKey) {
    resetCrossDeviceApiSupport(nextKey);
  }
};

export const markCrossDeviceApiFeatureUnsupported = (feature: CrossDeviceApiFeature): void => {
  apiSupportState = markCrossDeviceFeatureUnsupported(apiSupportState, feature);
  publishApiSupportToAppStorage();
};

export const localHarmonyDeviceName = (): string => {
  const name: string = (deviceInfo.marketName ?? '').trim();
  return name.length > 0 ? name : '鸿蒙设备';
};

const isUnsupportedStatus = (err: Error): boolean =>
  err instanceof MacGatewayError
  && isCrossDeviceEndpointUnsupportedStatus(err.statusCode ?? 0);

const isUnauthorizedError = (err: Error): boolean =>
  err instanceof MacGatewayError && (err.kind === 'unauthorized' || err.statusCode === 401);

// ── #3 Approve Anywhere ──

const closedApprovals: Map<string, number> = new Map<string, number>();
const APPROVAL_CLOSE_GRACE_MS: number = 120_000;

export const fetchDualSlotPendingApprovals = async (
  kv?: KeyValueStore,
): Promise<PendingApprovalItem[]> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const cloudItems: PendingApprovalItem[] = [];
  const macItems: PendingApprovalItem[] = [];

  const fetchSlot = async (
    conn: MacGatewayConnection | null,
    slot: RemoteGatewaySlot,
    target: PendingApprovalItem[],
  ): Promise<void> => {
    if (conn === null) return;
    try {
      const res = await MacGatewayClient.of(conn).getPendingApprovals(slot);
      const receivedAt: number = Date.now();
      for (let i: number = 0; i < res.items.length; i++) {
        const item: PendingApprovalItem = res.items[i];
        item.gatewayId = conn.gatewayId;
        item.pairedDeviceId = conn.deviceId;
        if (item.expiresAtMs !== undefined && res.serverTimeMs > 0) {
          item.localExpiresAtMs = receivedAt + item.expiresAtMs - res.serverTimeMs;
        }
        target.push(item);
      }
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (isUnauthorizedError(err)) {
        await clearRevokedGatewayPairing(store, conn);
        return;
      }
      if (!isUnsupportedStatus(err)) {
        hilog.warn(DOMAIN, TAG, 'fetch pending approvals (%{public}s) skipped: %{public}s', slot, err.message);
      }
    }
  };

  await Promise.all([
    fetchSlot(cfg.cloud, 'cloud', cloudItems),
    fetchSlot(cfg.mac, 'mac', macItems),
  ]);
  const now: number = Date.now();
  closedApprovals.forEach((until: number, id: string): void => {
    if (until <= now) closedApprovals.delete(id);
  });
  return mergeDualSlotPendingApprovals(cloudItems, macItems, now)
    .filter((item: PendingApprovalItem): boolean => !closedApprovals.has(item.id));
};

export const resolveCrossDeviceApproval = async (
  item: PendingApprovalItem,
  decision: ApprovalResolveDecision,
  answer?: string,
  reason?: string,
  kv?: KeyValueStore,
  byVoice: boolean = false,
  biometricVerified: boolean = false,
): Promise<ApprovalResolveResponse> => {
  if (closedApprovals.has(item.id) || isPendingApprovalExpired(item, Date.now())) {
    return { resolved: true, id: item.id, status: 'already_resolved' };
  }
  const validationError: string | null = validateApprovalResolveAction(item, decision, answer, biometricVerified);
  if (validationError !== null) {
    throw new Error(validationError);
  }
  if (byVoice && decision === 'approve' && !canApprovePendingByVoice(item)) {
    throw new Error('此操作需要在屏幕上确认');
  }
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const conn: MacGatewayConnection | null = item.slot === 'mac' ? cfg.mac
    : (item.slot === 'cloud' ? cfg.cloud : null);
  if (conn === null || item.gatewayId !== conn.gatewayId || item.pairedDeviceId !== conn.deviceId) {
    throw new Error('未配对目标终端，无法提交审批结果');
  }
  const trustedBiometricApprove: boolean = !byVoice && decision === 'approve' && biometricVerified;
  const req = buildApprovalResolveRequest(decision, conn.deviceId, answer, reason, trustedBiometricApprove);
  const trustContext: MacDecisionTrustContext | undefined = trustedBiometricApprove
    ? {
      surface: 'app',
      trustedForeground: true,
      biometricVerified: true,
      gatewayIdMatches: true,
    }
    : undefined;
  try {
    const source: MacGatewayConnection = conn;
    const result: ApprovalResolveResponse = await MacGatewayClient.of(source).resolveApproval(
      item.id, req, byVoice, async (): Promise<boolean> => {
        const latest: DualSlotGatewayConfig = await loadDualSlotGateways(store);
        return sameGatewaySlotPairing(item.slot === 'mac' ? latest.mac : latest.cloud, source)
          && !isPendingApprovalExpired(item, Date.now())
          && (trustContext === undefined || await isMacDecisionUnlockedForeground());
      }, trustContext,
    );
    if (!isApprovalResolveWaitingOrSuspended(result.status)) {
      closedApprovals.set(item.id, Date.now() + APPROVAL_CLOSE_GRACE_MS);
    }
    return result;
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn);
    }
    if (err instanceof MacGatewayError && err.statusCode === 404 && err.errorCode === 'approval_not_found') {
      closedApprovals.set(item.id, Date.now() + APPROVAL_CLOSE_GRACE_MS);
      return { resolved: true, id: item.id, status: 'already_resolved' };
    }
    throw err;
  }
};

// ── #4 DeviceContextSnapshot 活上下文上报 ──

interface HarmonyBatteryStatus {
  percent?: number;
  charging?: boolean;
}

const readHarmonyBatteryStatus = (): HarmonyBatteryStatus => {
  try {
    const soc: number = batteryInfo.batterySOC;
    const cs: batteryInfo.BatteryChargeState = batteryInfo.chargingStatus;
    const charging: boolean =
      cs === batteryInfo.BatteryChargeState.ENABLE || cs === batteryInfo.BatteryChargeState.FULL;
    return {
      percent: soc >= 0 && soc <= 100 ? Math.floor(soc) : undefined,
      charging,
    };
  } catch (_e) {
    return {};
  }
};

const readHarmonyNetworkType = (): string | undefined => {
  try {
    const net: connection.NetHandle = connection.getDefaultNetSync();
    if (net.netId <= 0) return 'offline';
    const caps: connection.NetCapabilities = connection.getNetCapabilitiesSync(net);
    const bearers: Array<connection.NetBearType> = caps.bearerTypes;
    if (bearers.indexOf(connection.NetBearType.BEARER_WIFI) >= 0) return 'wifi';
    if (bearers.indexOf(connection.NetBearType.BEARER_CELLULAR) >= 0) return 'cellular';
    if (bearers.indexOf(connection.NetBearType.BEARER_ETHERNET) >= 0) return 'ethernet';
    return undefined;
  } catch (_e) {
    return undefined;
  }
};

export const loadDeviceContextReportEnabled = async (kv?: KeyValueStore): Promise<boolean> => {
  try {
    const store: KeyValueStore = kv ?? resolveChatKvStore();
    const raw: string | null = await store.get(DEVICE_CONTEXT_REPORT_ENABLED_KEY);
    return raw !== 'false' && raw !== '0';
  } catch (_e) {
    return false;
  }
};

export const setDeviceContextReportEnabled = async (
  enabled: boolean,
  kv?: KeyValueStore,
): Promise<boolean> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  await store.put(DEVICE_CONTEXT_REPORT_ENABLED_KEY, enabled ? 'true' : 'false');
  const inFlight: Promise<DeviceContextSnapshotStatusResponse | null> | null = deviceContextInFlight;
  stopDeviceContextReporting();
  if (!enabled) {
    // Finish the in-flight PUT before deleting the server copy.
    await inFlight?.catch((): null => null);
    try {
      const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
      if (cfg.cloud !== null && !await loadDeviceContextReportEnabled(store)) {
        await MacGatewayClient.of(cfg.cloud).deleteDeviceContextSnapshot();
      }
    } catch (_e) {
      // An offline or older server removes the old snapshot when its TTL expires.
    }
  }
  return enabled;
};

const deviceContextGate: DeviceContextThrottleGate = new DeviceContextThrottleGate(DEVICE_CONTEXT_MIN_INTERVAL_MS);
let deviceContextGatewayKey: string = '';
let deviceContextUnsupported: boolean = false;
let deviceContextEpoch: number = 0;
let deviceContextLastActiveAtMs: number = 0;
let deviceContextInFlight: Promise<DeviceContextSnapshotStatusResponse | null> | null = null;
let pendingDeviceContext: DeviceContextReport | null = null;

export type DeviceContextActivity = 'chat' | 'voice';

interface DeviceContextReport {
  foregroundState: DeviceForegroundState;
  activity?: DeviceContextActivity;
  force: boolean;
  kv: KeyValueStore;
  epoch: number;
}

export const stopDeviceContextReporting = (): void => {
  deviceContextEpoch++;
  pendingDeviceContext = null;
  deviceContextGate.reset();
};

export const reportHarmonyDeviceContext = async (
  foregroundState: DeviceForegroundState,
  activity?: DeviceContextActivity,
  force: boolean = false,
  kv?: KeyValueStore,
): Promise<DeviceContextSnapshotStatusResponse | null> => {
  if (foregroundState === 'active') deviceContextLastActiveAtMs = Date.now();
  const running: Promise<DeviceContextSnapshotStatusResponse | null> | null = deviceContextInFlight;
  pendingDeviceContext = { foregroundState, activity, force, kv: kv ?? resolveChatKvStore(), epoch: deviceContextEpoch };
  if (running !== null) return await running;
  const drain: Promise<DeviceContextSnapshotStatusResponse | null> = drainDeviceContextReports();
  deviceContextInFlight = drain;
  return await drain;
};

const drainDeviceContextReports = async (): Promise<DeviceContextSnapshotStatusResponse | null> => {
  let result: DeviceContextSnapshotStatusResponse | null = null;
  try {
    while (pendingDeviceContext !== null) {
      const report: DeviceContextReport = pendingDeviceContext;
      pendingDeviceContext = null;
      result = await putDeviceContextReport(report);
    }
    return result;
  } finally {
    deviceContextInFlight = null;
  }
};

const putDeviceContextReport = async (report: DeviceContextReport): Promise<DeviceContextSnapshotStatusResponse | null> => {
  if (!await loadDeviceContextReportEnabled(report.kv)) return null;
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(report.kv);
  const conn: MacGatewayConnection | null = cfg.cloud;
  if (conn === null || report.epoch !== deviceContextEpoch || pendingDeviceContext !== null) return null;
  const key: string = `${conn.gatewayId}:${conn.deviceId}`;
  if (key !== deviceContextGatewayKey) {
    deviceContextGatewayKey = key;
    deviceContextUnsupported = false;
    deviceContextGate.reset();
  }
  const nowMs: number = Date.now();
  if (deviceContextUnsupported && !report.force) return null;
  if (!deviceContextGate.shouldReport(report.foregroundState, nowMs, report.force)) return null;
  deviceContextGate.markReported(report.foregroundState, nowMs);
  try {
    const battery = readHarmonyBatteryStatus();
    const summary: string = report.foregroundState === 'active'
      ? (report.activity === 'voice' ? '鸿蒙端语音通话中' : (report.activity === 'chat' ? '鸿蒙端对话中' : '鸿蒙端前台活跃'))
      : (report.foregroundState === 'locked' ? '鸿蒙端已锁屏' : '鸿蒙端在后台待命');
    const payload: DeviceContextSnapshotPutPayload = buildHarmonyDeviceContextPayload({
      foregroundState: report.foregroundState,
      batteryPercent: battery.percent,
      charging: battery.charging,
      networkType: readHarmonyNetworkType(),
      lastActiveAtMs: deviceContextLastActiveAtMs,
      activeSummary: summary,
    }, nowMs);
    const resp: DeviceContextSnapshotStatusResponse = await MacGatewayClient.of(conn).putDeviceContextSnapshot(
      payload, (): Promise<boolean> => Promise.resolve(report.epoch === deviceContextEpoch),
    );
    deviceContextUnsupported = false;
    return resp;
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(report.kv, conn);
    } else if (report.epoch !== deviceContextEpoch) {
      return null;
    } else if (isUnsupportedStatus(err) || (err instanceof MacGatewayError && err.statusCode === 403)) {
      // 老服务端未开放 /v2/device-context/snapshot 或未放开 harmony 平台时静默降级
      deviceContextUnsupported = true;
    } else {
      hilog.warn(DOMAIN, TAG, 'device context report skipped: %{public}s', err.message);
    }
    return null;
  }
};

// ── #5 PersonalTodo + Memory + Rules + Soul 四端统一同步 ──

export interface TodoSyncRunResult {
  status: 'synced' | 'unpaired' | 'unsupported' | 'error';
  localCount: number;
  pushedCount: number;
  pulledCount: number;
  errorMessage?: string;
}

export interface RulesSyncRunResult {
  status: 'synced' | 'unpaired' | 'unsupported' | 'error';
  rules: ProceduralRuleItem[];
  activeCount: number;
  proposedCount: number;
  errorMessage?: string;
}

export interface UnifiedSyncRunResult {
  syncedAtMs: number;
  todos: TodoSyncRunResult;
  memory: MemorySyncRunResult;
  rules: RulesSyncRunResult;
  soulOk: boolean;
  soulDisplayName: string;
  summaryText: string;
}

let todoSyncTail: Promise<void> = Promise.resolve();

export const syncPersonalTodosWithCloud = (
  kv?: KeyValueStore,
  explicitConn?: MacGatewayConnection | null,
): Promise<TodoSyncRunResult> => {
  const run: Promise<TodoSyncRunResult> = todoSyncTail.then(
    (): Promise<TodoSyncRunResult> => executePersonalTodoSync(kv, explicitConn),
  );
  todoSyncTail = run.then((): void => {}, (): void => {});
  return run;
};

const executePersonalTodoSync = async (
  kv?: KeyValueStore,
  explicitConn?: MacGatewayConnection | null,
): Promise<TodoSyncRunResult> => {
  let conn: MacGatewayConnection | null = null;
  let localCount: number = 0;
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  try {
    const todoStore = getPersonalTodoStore();
    localCount = (await todoStore.ensureLoaded()).items.length;
    conn = explicitConn !== undefined ? explicitConn : await loadCloudPreferredGatewayConnection(store);
    if (conn === null) {
      return { status: 'unpaired', localCount, pushedCount: 0, pulledCount: 0 };
    }
    const client: MacGatewayClient = MacGatewayClient.of(conn);
    // /v2/todos filters client wall-clock timestamps. A server time cursor can skip late writes.
    const remoteList: TodoSyncListResponse = await client.getTodos();
    const currentState: PersonalTodoState = await todoStore.ensureLoaded();
    const merged: PersonalTodoLwwMergeResult = mergePersonalTodosLww(
      currentState.items,
      currentState.deletedItemTimestamps ?? {},
      remoteList.items,
      conn.deviceId,
    );
    let remoteItems: SyncTodoItem[] = remoteList.items;
    let pushedCount: number = 0;
    for (let i: number = 0; i < merged.toPush.length; i += TODO_SYNC_BATCH_ITEMS) {
      if (!sameGatewaySlotPairing(await loadCloudPreferredGatewayConnection(store), conn)) {
        return { status: 'unpaired', localCount, pushedCount, pulledCount: 0 };
      }
      const items: SyncTodoItem[] = merged.toPush.slice(i, i + TODO_SYNC_BATCH_ITEMS);
      const batchResp: TodoSyncBatchResponse = await client.postTodosBatch({ items });
      pushedCount += items.length;
      remoteItems = batchResp.items;
    }
    if (!sameGatewaySlotPairing(await loadCloudPreferredGatewayConnection(store), conn)) {
      return { status: 'unpaired', localCount, pushedCount, pulledCount: 0 };
    }
    const finalState: PersonalTodoState = await todoStore.applySyncedTodos(
      (latest: PersonalTodoState): PersonalTodoLwwMergeResult =>
        mergePersonalTodosLww(latest.items, latest.deletedItemTimestamps ?? {}, remoteItems),
    );
    return {
      status: 'synced',
      localCount: finalState.items.length,
      pushedCount,
      pulledCount: remoteList.items.length,
    };
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (conn !== null && isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn).catch((): void => {});
      return { status: 'unpaired', localCount, pushedCount: 0, pulledCount: 0 };
    }
    if (isUnsupportedStatus(err)) {
      return { status: 'unsupported', localCount, pushedCount: 0, pulledCount: 0 };
    }
    hilog.warn(DOMAIN, TAG, 'todo sync failed: %{public}s', err.message);
    return {
      status: 'error',
      localCount,
      pushedCount: 0,
      pulledCount: 0,
      errorMessage: err.message,
    };
  }
};

export const syncRulesWithCloud = async (
  kv?: KeyValueStore,
  explicitConn?: MacGatewayConnection | null,
): Promise<RulesSyncRunResult> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  let conn: MacGatewayConnection | null = null;
  try {
    conn = explicitConn !== undefined ? explicitConn : await loadCloudPreferredGatewayConnection(store);
    if (conn === null) {
      return { status: 'unpaired', rules: [], activeCount: 0, proposedCount: 0 };
    }
    const resp: ProceduralRuleListResponse = await MacGatewayClient.of(conn).getRules();
    if (!sameGatewaySlotPairing(await loadCloudPreferredGatewayConnection(store), conn)) {
      return { status: 'unpaired', rules: [], activeCount: 0, proposedCount: 0 };
    }
    await store.put(`${RULES_CACHE_KEY_PREFIX}${conn.gatewayId}`, JSON.stringify(resp));
    return {
      status: 'synced',
      rules: resp.rules,
      activeCount: resp.activeCount,
      proposedCount: resp.proposedCount,
    };
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (conn !== null && isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn).catch((): void => {});
      return { status: 'unpaired', rules: [], activeCount: 0, proposedCount: 0 };
    }
    if (isUnsupportedStatus(err) || (err instanceof MacGatewayError && err.statusCode === 403)) {
      return { status: 'unsupported', rules: [], activeCount: 0, proposedCount: 0 };
    }
    return {
      status: 'error',
      rules: [],
      activeCount: 0,
      proposedCount: 0,
      errorMessage: err.message,
    };
  }
};

export const syncAllCrossDeviceState = async (kv?: KeyValueStore): Promise<UnifiedSyncRunResult> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const results = await Promise.all([
    syncPersonalTodosWithCloud(store),
    Promise.resolve().then((): Promise<MemorySyncRunResult> => syncMemoryNow('manual'))
      .catch((): MemorySyncRunResult => ({
        status: 'error', cursor: 0, pushedBatches: 0, pulledPages: 0, resetHandled: false, purgedTombstones: 0,
      })),
    syncRulesWithCloud(store),
    Promise.resolve().then(() => getAgentSoulSynchronizer().reconcile('manual', undefined, undefined, true))
      .catch((): null => null),
  ]);
  const todos: TodoSyncRunResult = results[0];
  const memory: MemorySyncRunResult = results[1];
  const rules: RulesSyncRunResult = results[2];
  const soulState = results[3];
  const soulOk: boolean = soulState !== null;
  const soulDisplayName: string = soulState?.displayName ?? 'Amber';
  const summaryText: string = formatUnifiedSyncHumanSummary({
    todosOk: todos.status === 'synced',
    todosUnsupported: todos.status === 'unsupported',
    todoCount: todos.localCount,
    memoryOk: (memory.status === 'synced' || memory.status === 'noop') && !memory.rejectedCount,
    memoryRejectedCount: memory.rejectedCount,
    rulesOk: rules.status === 'synced',
    rulesUnsupported: rules.status === 'unsupported',
    activeRulesCount: rules.activeCount,
    soulOk,
    soulDisplayName,
  });
  const syncedAtMs: number = Date.now();
  try {
    AppStorage.setOrCreate<string>(APP_STORAGE_UNIFIED_SYNC_SUMMARY, summaryText);
    AppStorage.setOrCreate<number>(APP_STORAGE_UNIFIED_SYNC_TIME_MS, syncedAtMs);
  } catch (_e) {
    // 非 UI 测试环境忽略
  }
  return {
    syncedAtMs,
    todos,
    memory,
    rules,
    soulOk,
    soulDisplayName,
    summaryText,
  };
};

// ── #7 一键对话接力（Conversation Handoff）+ 远程看屏（Remote Screen Peek） ──

const DISMISSED_HANDOFFS_KEY: string = 'dismissed_handoffs_v1';
const dismissedHandoffs: Map<string, number> = new Map<string, number>();
let handoffDismissWrites: Promise<void> = Promise.resolve();

const loadDismissedHandoffs = async (store: KeyValueStore): Promise<Set<string>> => {
  const raw: string | null = await store.get(DISMISSED_HANDOFFS_KEY).catch((): null => null);
  const now: number = Date.now();
  const remembered: Set<string> = new Set<string>();
  if (raw !== null) {
    try {
      const entries: Record<string, number> = JSON.parse(raw) as Record<string, number>;
      Object.keys(entries).forEach((id: string): void => {
        if (entries[id] > now) remembered.add(id);
      });
    } catch (_e) {}
  }
  dismissedHandoffs.forEach((until: number, id: string): void => {
    if (until <= now) dismissedHandoffs.delete(id);
    else remembered.add(id);
  });
  return remembered;
};

export const sendConversationHandoff = async (
  req: ConversationHandoffCreateRequest,
  kv?: KeyValueStore,
  source?: MacGatewayConnection,
): Promise<ConversationHandoffItem> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const conn: MacGatewayConnection | null = cfg.cloud;
  syncApiSupportGatewayKey(conn);
  if (conn === null) {
    throw new Error('请先在「Amber 多终端」连接 Amber 云端后再使用对话接力');
  }
  if (source !== undefined && !sameGatewaySlotPairing(conn, source)) {
    throw new Error('云端连接已变更，请重新发起接力。');
  }
  try {
    return await MacGatewayClient.of(conn).createHandoff(req, conn.slot);
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn);
    }
    if (isUnsupportedStatus(err)) {
      markCrossDeviceApiFeatureUnsupported('handoff');
      throw err;
    }
    throw err;
  }
};

export const fetchLatestIncomingHandoff = async (
  kv?: KeyValueStore,
): Promise<ConversationHandoffItem | null> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const collected: ConversationHandoffItem[] = [];
  const selfDeviceIds: string[] = [];
  if (cfg.cloud !== null && cfg.cloud.deviceId.length > 0) selfDeviceIds.push(cfg.cloud.deviceId);
  if (cfg.mac !== null && cfg.mac.deviceId.length > 0 && selfDeviceIds.indexOf(cfg.mac.deviceId) < 0) {
    selfDeviceIds.push(cfg.mac.deviceId);
  }

  const querySlot = async (conn: MacGatewayConnection | null, slot: RemoteGatewaySlot): Promise<void> => {
    if (conn === null) return;
    try {
      const res: ConversationHandoffListResponse = await MacGatewayClient.of(conn).getLatestHandoffs(undefined, slot);
      const receivedAt: number = Date.now();
      for (let i: number = 0; i < res.items.length; i++) {
        const item: ConversationHandoffItem = res.items[i];
        item.gatewayId = conn.gatewayId;
        item.pairedDeviceId = conn.deviceId;
        if (res.serverTimeMs > 0) item.localExpiresAtMs = receivedAt + item.expiresAtMs - res.serverTimeMs;
        collected.push(item);
      }
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (isUnauthorizedError(err)) {
        await clearRevokedGatewayPairing(store, conn);
        return;
      }
      if (!isUnsupportedStatus(err)) {
        hilog.warn(DOMAIN, TAG, 'fetch handoff (%{public}s) skipped: %{public}s', slot, err.message);
      }
    }
  };

  await querySlot(cfg.cloud, 'cloud');
  const dismissed: Set<string> = await loadDismissedHandoffs(store);
  return pickLatestIncomingHandoff(collected, selfDeviceIds, Date.now(), dismissed);
};

const handoffConnection = async (
  store: KeyValueStore, item: ConversationHandoffItem,
): Promise<MacGatewayConnection | null> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const conn: MacGatewayConnection | null = item.slot === 'mac' ? cfg.mac
    : (item.slot === 'cloud' ? cfg.cloud : null);
  if (conn === null || item.gatewayId !== conn.gatewayId || item.pairedDeviceId !== conn.deviceId) return null;
  return conn;
};

export const canAcceptIncomingHandoff = async (
  item: ConversationHandoffItem, store: KeyValueStore, includeDismissed: boolean = false,
): Promise<boolean> => {
  const conn: MacGatewayConnection | null = await handoffConnection(store, item);
  if (conn === null) return false;
  const dismissed: Set<string> = includeDismissed ? new Set<string>() : await loadDismissedHandoffs(store);
  return pickLatestIncomingHandoff([item], [conn.deviceId], Date.now(), dismissed) !== null;
};

export const dismissIncomingHandoff = async (
  item: ConversationHandoffItem,
  kv?: KeyValueStore,
): Promise<void> => {
  const until: number = item.localExpiresAtMs ?? item.expiresAtMs;
  if (until <= Date.now()) return;
  dismissedHandoffs.set(item.id, until);
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const saveDismissed: Promise<void> = handoffDismissWrites.then(async (): Promise<void> => {
    const raw: string | null = await store.get(DISMISSED_HANDOFFS_KEY);
    let entries: Record<string, number> = {};
    if (raw !== null) {
      try { entries = JSON.parse(raw) as Record<string, number> ?? {}; } catch (_e) {}
    }
    const now: number = Date.now();
    const nextEntries: Record<string, number> = {};
    Object.keys(entries).forEach((id: string): void => {
      if (entries[id] > now) nextEntries[id] = entries[id];
    });
    nextEntries[item.id] = until;
    await store.put(DISMISSED_HANDOFFS_KEY, JSON.stringify(nextEntries));
  });
  handoffDismissWrites = saveDismissed.catch((): void => {});
  await handoffDismissWrites;
  const conn: MacGatewayConnection | null = await handoffConnection(store, item);
  if (conn === null) return;
  try {
    await MacGatewayClient.of(conn).deleteHandoff(item.id);
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn);
    }
  }
};

export interface CrossDeviceInboxPollResult {
  now: number;
  approvals: PendingApprovalItem[];
  handoffs: ConversationHandoffItem[];
  relayItems: AmberRelayItemMeta[];
  callReceipts: CrossDeviceCallReceipt[];
  usedUnifiedInbox: boolean;
}

/**
 * §2.4 跨设备事件汇总拉取：优先调 GET /v2/cross-device/inbox?since=...；
 * 若旧版云端返回 404，则静默标记 inbox 不支持（不报错）并回退拉取 /v2/approvals/pending 与 /v2/handoff/latest。
 */
export const fetchCrossDeviceInbox = async (
  sinceMs?: number,
  kv?: KeyValueStore,
): Promise<CrossDeviceInboxPollResult> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const primary: MacGatewayConnection | null = cfg.cloud ?? cfg.mac;
  syncApiSupportGatewayKey(cfg.cloud);
  if (primary === null) {
    return { now: 0, approvals: [], handoffs: [], relayItems: [], callReceipts: [], usedUnifiedInbox: false };
  }

  const selfDeviceIds: string[] = [];
  if (cfg.cloud !== null && cfg.cloud.deviceId.length > 0) selfDeviceIds.push(cfg.cloud.deviceId);
  if (cfg.mac !== null && cfg.mac.deviceId.length > 0 && selfDeviceIds.indexOf(cfg.mac.deviceId) < 0) {
    selfDeviceIds.push(cfg.mac.deviceId);
  }
  const dismissed: Set<string> = await loadDismissedHandoffs(store);
  const nowLocal: number = Date.now();
  closedApprovals.forEach((until: number, id: string): void => {
    if (until <= nowLocal) closedApprovals.delete(id);
  });

  if (cfg.cloud !== null && apiSupportState.inbox) {
    try {
      const inbox: CrossDeviceInboxResponse = await MacGatewayClient.of(cfg.cloud).getCrossDeviceInbox(sinceMs, 'cloud');
      const receivedAt: number = Date.now();
      const approvals: PendingApprovalItem[] = [];
      for (let i: number = 0; i < inbox.approvals.length; i++) {
        const a: PendingApprovalItem = inbox.approvals[i];
        if (closedApprovals.has(a.id)) continue;
        a.gatewayId = cfg.cloud.gatewayId;
        a.pairedDeviceId = cfg.cloud.deviceId;
        if (a.expiresAtMs !== undefined && inbox.now > 0) {
          a.localExpiresAtMs = receivedAt + a.expiresAtMs - inbox.now;
        }
        if (!isPendingApprovalExpired(a, receivedAt)) approvals.push(a);
      }
      const handoffs: ConversationHandoffItem[] = [];
      for (let i: number = 0; i < inbox.handoffs.length; i++) {
        const h: ConversationHandoffItem = inbox.handoffs[i];
        h.gatewayId = cfg.cloud.gatewayId;
        h.pairedDeviceId = cfg.cloud.deviceId;
        if (inbox.now > 0) h.localExpiresAtMs = receivedAt + h.expiresAtMs - inbox.now;
        if (dismissed.has(h.id)) continue;
        if (receivedAt >= (h.localExpiresAtMs ?? h.expiresAtMs)) continue;
        if (h.sourceDeviceId.length > 0 && selfDeviceIds.indexOf(h.sourceDeviceId) >= 0) continue;
        if (h.targetDeviceId !== undefined && selfDeviceIds.indexOf(h.targetDeviceId) < 0) continue;
        handoffs.push(h);
      }
      const relayItems: AmberRelayItemMeta[] = inbox.relayItems.filter(
        (r: AmberRelayItemMeta): boolean => selfDeviceIds.indexOf(r.sourceDeviceId) < 0,
      );
      // 若同时配对了独立 Mac 槽位，补充拉取 Mac 待批项合并
      if (cfg.mac !== null) {
        const macOnly: PendingApprovalItem[] = [];
        try {
          const macRes = await MacGatewayClient.of(cfg.mac).getPendingApprovals('mac');
          for (let i: number = 0; i < macRes.items.length; i++) {
            const m: PendingApprovalItem = macRes.items[i];
            if (closedApprovals.has(m.id)) continue;
            m.gatewayId = cfg.mac.gatewayId;
            m.pairedDeviceId = cfg.mac.deviceId;
            if (m.expiresAtMs !== undefined && macRes.serverTimeMs > 0) {
              m.localExpiresAtMs = receivedAt + m.expiresAtMs - macRes.serverTimeMs;
            }
            macOnly.push(m);
          }
        } catch (_e) {
          // Mac 离线不阻塞云端 inbox
        }
        const mergedApprovals: PendingApprovalItem[] = mergeDualSlotPendingApprovals(approvals, macOnly, receivedAt)
          .filter((a: PendingApprovalItem): boolean => !closedApprovals.has(a.id));
        return {
          now: inbox.now > 0 ? inbox.now : receivedAt,
          approvals: mergedApprovals,
          handoffs,
          relayItems,
          callReceipts: inbox.callReceipts,
          usedUnifiedInbox: true,
        };
      }
      return {
        now: inbox.now > 0 ? inbox.now : receivedAt,
        approvals,
        handoffs,
        relayItems,
        callReceipts: inbox.callReceipts,
        usedUnifiedInbox: true,
      };
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (isUnauthorizedError(err)) {
        await clearRevokedGatewayPairing(store, cfg.cloud);
        return { now: 0, approvals: [], handoffs: [], relayItems: [], callReceipts: [], usedUnifiedInbox: false };
      }
      if (isUnsupportedStatus(err)) {
        markCrossDeviceApiFeatureUnsupported('inbox');
      } else {
        hilog.warn(DOMAIN, TAG, 'unified inbox fetch skipped: %{public}s', err.message);
      }
    }
  }

  // 404 或仅配 Mac 时的静默降级路径：回退至既有待批 + 接力接口（不报错）
  const fallback = await Promise.all([
    fetchDualSlotPendingApprovals(store),
    fetchLatestIncomingHandoff(store),
  ]);
  return {
    now: 0,
    approvals: fallback[0],
    handoffs: fallback[1] !== null ? [fallback[1]] : [],
    relayItems: [],
    callReceipts: [],
    usedUnifiedInbox: false,
  };
};

export interface RemoteScreenPeekResult {
  status: 'ok' | 'unpaired' | 'no_device_online' | 'no_android_online' | 'unsupported' | 'error';
  message: string;
  deviceId?: string;
  deviceName?: string;
  relayId?: string;
  imageUrl?: string;
  pixelMap?: image.PixelMap;
}

const extensionForMime = (mime: string, fallbackName: string = ''): string => {
  const lower: string = mime.trim().toLowerCase();
  if (lower === 'image/png') return 'png';
  if (lower === 'image/webp') return 'webp';
  if (lower === 'image/jpeg' || lower === 'image/jpg') return 'jpg';
  if (lower === 'video/mp4') return 'mp4';
  if (lower === 'application/pdf') return 'pdf';
  if (lower === 'text/plain') return 'txt';
  if (lower === 'application/json') return 'json';
  const dot: number = fallbackName.lastIndexOf('.');
  if (dot > 0 && dot < fallbackName.length - 1) {
    const ext: string = fallbackName.substring(dot + 1).replace(/[^A-Za-z0-9]/g, '').toLowerCase();
    if (ext.length > 0 && ext.length <= 8) return ext;
  }
  return 'bin';
};

const sanitizeLocalFilename = (name: string, fallbackExt: string): string => {
  const clean: string = name.replace(/[\\/:\*\?"<>\|]/g, '_').trim();
  if (clean.length > 0) return clean.substring(0, 80);
  return `file_${Date.now()}.${fallbackExt}`;
};

export const saveBinaryMediaToLocalFile = (
  bytes: Uint8Array,
  mime: string,
  kind: 'image' | 'file' | 'video',
  filename?: string,
  conversationId: string = 'cross_device',
  maxBytes: number = AMBER_RELAY_MAX_BYTES,
): string => {
  const ctx: common.UIAbilityContext | undefined = AppStorage.get<common.UIAbilityContext>('abilityContext');
  if (ctx === undefined || ctx.filesDir.length === 0) {
    throw new Error('本地存储目录未就绪');
  }
  if (bytes.byteLength === 0 || bytes.byteLength > maxBytes) {
    throw new Error('内容为空或超过大小限制');
  }
  const safeConv: string = conversationId.replace(/[^A-Za-z0-9_-]/g, '_').substring(0, 48) || 'cross_device';
  const rootName: string = kind === 'image' ? 'chat_images' : 'relay_files';
  const folder: string = `${rootName}/${safeConv}`;
  const parentDir: string = `${ctx.filesDir}/${rootName}`;
  const targetDir: string = `${ctx.filesDir}/${folder}`;
  try { fileIo.mkdirSync(parentDir); } catch (_e) {}
  try { fileIo.mkdirSync(targetDir); } catch (_e) {}
  const ext: string = extensionForMime(mime, filename ?? '');
  const baseName: string = filename !== undefined && filename.trim().length > 0
    ? `${Date.now()}_${sanitizeLocalFilename(filename, ext)}`
    : `xdev_${Date.now()}_${newId().substring(0, 8)}.${ext}`;
  const fullPath: string = `${targetDir}/${baseName}`;
  const file: fileIo.File = fileIo.openSync(fullPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC | fileIo.OpenMode.WRITE_ONLY);
  try {
    const ab: ArrayBuffer = bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength
      ? bytes.buffer as ArrayBuffer
      : bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
    fileIo.writeSync(file.fd, ab);
  } finally {
    fileIo.closeSync(file);
  }
  return kind === 'image' || kind === 'video' ? `file://${fullPath}` : fullPath;
};

export const saveBase64MediaToLocalFile = async (
  base64: string,
  mime: string,
  kind: 'image' | 'file' | 'video',
  filename?: string,
  conversationId: string = 'cross_device',
): Promise<string> => {
  const bytes: Uint8Array = await new util.Base64Helper().decode(base64);
  return saveBinaryMediaToLocalFile(bytes, mime, kind, filename, conversationId, AMBER_RELAY_MAX_BYTES);
};

export interface RemoteScreenPeekOptions {
  saveToFile?: boolean;
  conversationId?: string;
  decodePixelMap?: boolean;
}

const decodeScreenPeekImage = async (base64: string, mime: string): Promise<image.PixelMap> => {
  if (mime !== 'image/jpeg' && mime !== 'image/png' && mime !== 'image/webp') {
    throw new Error('远端画面使用了不支持的图片格式');
  }
  if (base64.length === 0 || base64.length > Math.ceil(AMBER_RELAY_MAX_BYTES / 3) * 4) {
    throw new Error('远端画面为空或超过大小上限');
  }
  const bytes: Uint8Array = await new util.Base64Helper().decode(base64);
  if (bytes.byteLength === 0 || bytes.byteLength > AMBER_RELAY_MAX_BYTES) {
    throw new Error('远端画面为空或超过大小上限');
  }
  const buffer: ArrayBuffer = bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength
    ? bytes.buffer as ArrayBuffer
    : bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
  const source: image.ImageSource = image.createImageSource(buffer);
  try {
    const info: image.ImageInfo = await source.getImageInfo();
    const edge: number = Math.max(info.size.width, info.size.height);
    if (info.size.width <= 0 || info.size.height <= 0 || edge > 2048) {
      throw new Error('远端画面尺寸无效或超过上限');
    }
    const scale: number = Math.min(1, 1280 / edge);
    return await source.createPixelMap({ desiredSize: {
      width: Math.max(1, Math.round(info.size.width * scale)),
      height: Math.max(1, Math.round(info.size.height * scale)),
    } });
  } finally {
    await source.release().catch((): void => {});
  }
};

// Existing ticket-based LAN transfers only. No discovery, listener or background service.
const LAN_TRANSFER_ENABLED_KEY = 'cross_device_lan_transfer_enabled';

export const loadLanTransferEnabled = async (store: KeyValueStore): Promise<boolean> => {
  const value = await store.get(LAN_TRANSFER_ENABLED_KEY);
  return value === null || value === 'true';
};

export const setLanTransferEnabled = (store: KeyValueStore, enabled: boolean): Promise<void> =>
  store.put(LAN_TRANSFER_ENABLED_KEY, enabled ? 'true' : 'false');

const canUseLanTransfer = async (store: KeyValueStore): Promise<boolean> =>
  apiSupportState.lanTicket && AppStorage.get<boolean>('appBackgrounded') !== true &&
    await loadLanTransferEnabled(store).catch(() => false);

export const requestRemoteScreenPeek = async (
  targetDeviceId?: string,
  kv?: KeyValueStore,
  options?: RemoteScreenPeekOptions,
): Promise<RemoteScreenPeekResult> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const conn: MacGatewayConnection | null = cfg.cloud;
  syncApiSupportGatewayKey(conn);
  if (conn === null) {
    return {
      status: 'unpaired',
      message: '请先在「设置 › Amber 多终端 › 云端」完成连接，才能查看其他设备的屏幕画面。',
    };
  }
  if (!apiSupportState.screenPeek) {
    return { status: 'unsupported', message: '当前云端版本暂不支持远程查看屏幕。' };
  }
  const client: MacGatewayClient = MacGatewayClient.of(conn);
  // §3.3 局域网直连看屏加速：目标声明 lanAccel 时优先走 1.5s LAN 直连，任一失败自动回退云端通道
  if (targetDeviceId !== undefined && targetDeviceId.trim().length > 0 && await canUseLanTransfer(store)) {
    const cleanTarget: string = targetDeviceId.trim();
    const targetSnap: DeviceCapabilitiesSnapshot | undefined = getCachedPairedDevices(conn).find(
      (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === cleanTarget,
    );
    if (targetSnap !== undefined && targetSnap.lanAccel !== undefined && targetSnap.lanAccel.enabled) {
      try {
        const ticket: LanTicketResponse = await client.issueLanTicket(cleanTarget, { scope: 'screen_peek' });
        if (!sameGatewaySlotPairing((await loadDualSlotGateways(store)).cloud, conn)) {
          return { status: 'unpaired', message: '云端连接已变更。' };
        }
        const jpegBytes = await canUseLanTransfer(store) ? await client.lanScreenPeek(ticket, 1280) : null;
        if (jpegBytes !== null && jpegBytes.byteLength > 0) {
          if (!await canUseLanTransfer(store) || !sameGatewaySlotPairing((await loadDualSlotGateways(store)).cloud, conn)) {
            return { status: 'error', message: '已停止查看画面。' };
          }
          let imageUrl: string | undefined = undefined;
          if (options?.saveToFile === true) {
            imageUrl = saveBinaryMediaToLocalFile(jpegBytes, 'image/jpeg', 'image', undefined, options.conversationId);
          }
          let pixelMap: image.PixelMap | undefined = undefined;
          if (options?.decodePixelMap !== false) {
            const b64: string = await new util.Base64Helper().encodeToString(jpegBytes);
            pixelMap = await decodeScreenPeekImage(b64, 'image/jpeg');
          }
          const devName: string = targetSnap.deviceName || '远端设备';
          return {
            status: 'ok',
            deviceId: cleanTarget,
            deviceName: devName,
            imageUrl,
            pixelMap,
            message: `已获取 ${devName} 的屏幕画面`,
          };
        }
      } catch (lanErr) {
        const err: Error = lanErr instanceof Error ? lanErr : new Error(String(lanErr));
        if (isUnsupportedStatus(err)) {
          markCrossDeviceApiFeatureUnsupported('lanTicket');
        }
        // LAN 不可达或失败时静默回退云端看屏
      }
    }
  }
  try {
    const request: Promise<RemoteScreenPeekResponse> = client.requestScreenPeek(targetDeviceId, true)
      .catch((err: Error): Promise<RemoteScreenPeekResponse> => {
        if (!(err instanceof MacGatewayError && err.statusCode === 400 && err.errorCode === 'invalid_screen_peek_request')) {
          throw err;
        }
        // Wave 2 gateways reject the new option before dispatching any screen request.
        return client.requestScreenPeek(targetDeviceId, false);
      });
    const response: RemoteScreenPeekResponse = await screenRelayTracker.track(targetDeviceId ?? '', request,
      (result: RemoteScreenPeekResponse): string => result.relayId?.trim() ?? '');
    if (response.status === 'offline') {
      return {
        status: 'no_device_online',
        message: '目标设备当前不在线或尚未允许查看屏幕。',
      };
    }
    if (response.status === 'error') {
      return { status: 'error', message: '目标设备暂时无法提供屏幕画面。' };
    }
    if (typeof response.deviceId !== 'string' || response.deviceId.trim().length === 0) {
      throw new Error('远端画面缺少设备来源');
    }
    if (targetDeviceId && response.deviceId !== targetDeviceId) throw new Error('远端画面来源不一致');
    let base64: string = response.dataBase64 ?? response.result?.thumbnailBase64 ?? '';
    let mime: string = response.mimeType ?? 'image/jpeg';
    const relayId: string = response.relayId?.trim() ?? '';
    if (relayId.length > 0) {
      const detail: AmberRelayItemDetail = await client.getRelayItem(relayId);
      // §2.2 去掉“仅 Android”硬编码：任意声明 screen.snapshot 的在线设备均可被看
      if (detail.kind !== 'image' || detail.sourceDeviceId !== response.deviceId || detail.byteSize > AMBER_RELAY_MAX_BYTES) {
        throw new Error('远端画面格式或大小无效');
      }
      base64 = detail.dataBase64 ?? '';
      mime = detail.mimeType;
    }
    const latest: DualSlotGatewayConfig = await loadDualSlotGateways(store);
    if (!sameGatewaySlotPairing(latest.cloud, conn)) {
      return { status: 'unpaired', message: '云端连接已变更，请重新尝试。' };
    }
    let imageUrl: string | undefined = undefined;
    if (options?.saveToFile === true) {
      imageUrl = await saveBase64MediaToLocalFile(base64, mime, 'image', undefined, options.conversationId);
    }
    let pixelMap: image.PixelMap | undefined = undefined;
    if (options?.decodePixelMap !== false) {
      pixelMap = await decodeScreenPeekImage(base64, mime);
    }
    const devName: string = response.deviceName || '远端设备';
    return {
      status: 'ok',
      deviceId: response.deviceId,
      deviceName: devName,
      relayId: relayId.length > 0 ? relayId : undefined,
      imageUrl,
      pixelMap,
      message: `已获取 ${devName} 的屏幕画面`,
    };
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn).catch((): void => {});
      return { status: 'unpaired', message: '云端连接已失效，请重新连接。' };
    }
    if (isUnsupportedStatus(err)) {
      markCrossDeviceApiFeatureUnsupported('screenPeek');
      return { status: 'unsupported', message: '当前云端版本暂不支持远程查看屏幕。' };
    }
    return { status: 'error', message: `暂时无法获取屏幕画面，请稍后重试。` };
  }
};

export const loadDialogueResultAttachments = async (
  event: CloudDialogueEvent,
  client: MacGatewayClient,
  conversationId: string,
): Promise<CrossDeviceCardAttachment[]> => {
  const attachments: CrossDeviceCardAttachment[] = [];
  for (const item of event.attachments ?? []) {
    if (!item.relayId || !item.mimeType) continue;
    const attachment: CrossDeviceCardAttachment = {
      name: item.filename || '附件',
      mimeType: item.mimeType,
      relayId: item.relayId,
      sizeBytes: item.byteSize,
    };
    if (item.mimeType.startsWith('image/')) {
      try {
        const detail: AmberRelayItemDetail = await client.getRelayItem(item.relayId);
        if (detail.kind === 'image' && detail.dataBase64 && detail.byteSize <= AMBER_RELAY_MAX_BYTES) {
          attachment.url = await saveBase64MediaToLocalFile(
            detail.dataBase64, detail.mimeType, 'image', attachment.name, conversationId);
        }
      } catch (_e) {
        // 文件卡仍保留引用，用户可点开重试。
      }
    }
    attachments.push(attachment);
  }
  return attachments;
};

export interface SendFileLanOrCloudOutcome {
  viaLan: boolean;
  relayId: string;
  ticketId?: string;
  name: string;
  mimeType: string;
  sizeBytes: number;
}

/**
 * §3.3 跨设备发文件：目标启用 lanAccel 时优先走 1.5s 局域网直连；
 * 失败时 ≤ 8 MiB 自动无感回退云端 /v2/relay/items，> 8 MiB 返回明确人话提示。
 */
export const sendFileWithLanFallback = async (
  conn: MacGatewayConnection,
  targetDeviceId: string,
  bytes: Uint8Array,
  mimeType: string,
  filename: string,
  store: KeyValueStore = resolveChatKvStore(),
): Promise<SendFileLanOrCloudOutcome> => {
  if (bytes.byteLength <= 0 || bytes.byteLength > LAN_MAX_FILE_BYTES) {
    throw new Error('文件为空或超过最大传输限制。');
  }
  const client: MacGatewayClient = MacGatewayClient.of(conn);
  const cleanTarget: string = targetDeviceId.trim();
  const targetSnap: DeviceCapabilitiesSnapshot | undefined = getCachedPairedDevices(conn).find(
    (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === cleanTarget,
  );
  const checkPairing = async (): Promise<void> => {
    if (!cleanTarget || cleanTarget === conn.deviceId || !sameGatewaySlotPairing((await loadDualSlotGateways(store)).cloud, conn)) {
      throw new Error('请重新确认目标设备和配对状态。');
    }
  };
  await checkPairing();
  const enabled = await canUseLanTransfer(store);
  const shouldTryLan: boolean = enabled && (
    bytes.byteLength > AMBER_RELAY_MAX_BYTES
    || (targetSnap !== undefined && targetSnap.lanAccel !== undefined && targetSnap.lanAccel.enabled)
  );
  if (shouldTryLan && cleanTarget.length > 0) {
    try {
      const ticket: LanTicketResponse = await client.issueLanTicket(cleanTarget, {
        scope: 'file_upload',
        sizeBytes: bytes.byteLength,
        mimeType,
        filename,
      });
      await checkPairing();
      const ok = await canUseLanTransfer(store) && await client.lanUploadFile(ticket, bytes, mimeType, filename);
      if (ok) {
        return {
          viaLan: true,
          relayId: `lan:${ticket.ticketId}`,
          ticketId: ticket.ticketId,
          name: filename,
          mimeType,
          sizeBytes: bytes.byteLength,
        };
      }
    } catch (lanErr) {
      const err: Error = lanErr instanceof Error ? lanErr : new Error(String(lanErr));
      if (isUnsupportedStatus(err)) {
        markCrossDeviceApiFeatureUnsupported('lanTicket');
      }
    }
  }
  if (bytes.byteLength > AMBER_RELAY_MAX_BYTES) {
    if (!enabled) throw new Error('文件超过 8 MB，请在前台开启局域网直连后重试。');
    throw new Error(LAN_OVER_8MB_FALLBACK_MESSAGE);
  }
  const dataBase64: string = await new util.Base64Helper().encodeToString(bytes);
  await checkPairing();
  const meta: AmberRelayItemMeta = await client.createRelayItem({
    kind: mimeType.startsWith('image/') ? 'image' : 'file',
    mimeType,
    filename,
    dataBase64,
    targetDeviceId: cleanTarget,
    ttlSeconds: 900,
  });
  return {
    viaLan: false,
    relayId: meta.id,
    name: meta.filename ?? filename,
    mimeType: meta.mimeType,
    sizeBytes: meta.byteSize,
  };
};

export interface RemoteScreenRecordResult {
  status: 'ok' | 'pending' | 'unpaired' | 'unsupported' | 'error';
  message: string;
  deviceId: string;
  deviceName: string;
  relayId?: string;
  localPath?: string;
  videoRef?: string;
  posterRef?: string;
  durationMs: number;
  sizeBytes: number;
  callId?: string;
}

const readJsonStr = (obj: JsonObject, key: string): string => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'string' ? v.trim() : '';
};

const readJsonNum = (obj: JsonObject, key: string, fallback: number): number => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : fallback;
};

/**
 * F-lite：委托其他在线设备执行 screen.record（1–30s），下载短视频和可选首帧图落盘供对话视频卡片播放。
 */
export const requestRemoteScreenRecord = async (
  targetDeviceId: string,
  seconds: number,
  kv?: KeyValueStore,
  conversationId: string = 'cross_device',
): Promise<RemoteScreenRecordResult> => {
  const cleanTarget: string = targetDeviceId.trim();
  const safeSeconds: number = Math.max(1, Math.min(30, Math.round(Number.isFinite(seconds) ? seconds : 10)));
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  const conn: MacGatewayConnection | null = cfg.cloud;
  syncApiSupportGatewayKey(conn);
  if (conn === null) {
    return {
      status: 'unpaired',
      message: '请先在「设置 › Amber 多终端 › 云端」完成连接后再录制其他设备屏幕。',
      deviceId: cleanTarget,
      deviceName: '远端设备',
      durationMs: 0,
      sizeBytes: 0,
    };
  }
  const targetSnap: DeviceCapabilitiesSnapshot | undefined = getCachedPairedDevices(conn).find(
    (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === cleanTarget,
  );
  const devName: string = targetSnap?.deviceName ?? '远端设备';
  const client: MacGatewayClient = MacGatewayClient.of(conn);
  try {
    const resp: CrossDeviceCallResponse = await client.createDeviceCall(cleanTarget, {
      tool: 'screen.record',
      arguments: { seconds: safeSeconds },
      waitSeconds: 0,
      conversationId,
    });
    if (resp.status === 'pending') {
      return {
        status: 'pending', message: '录屏正在等待确认，完成后会回到本对话。',
        deviceId: cleanTarget, deviceName: devName, callId: resp.callId, durationMs: 0, sizeBytes: 0,
      };
    }
    if (resp.status !== 'completed' || resp.result === null || typeof resp.result !== 'object' || Array.isArray(resp.result)) {
      const errCode: string = resp.error?.code ?? '';
      if (errCode === 'unsupported' || errCode === 'unsupported_tool') {
        return {
          status: 'unsupported',
          message: '目标设备暂不支持录制屏幕。',
          deviceId: cleanTarget,
          deviceName: devName,
          durationMs: 0,
          sizeBytes: 0,
        };
      }
      return {
        status: 'error',
        message: resp.error?.message ?? '目标设备未能完成录屏。',
        deviceId: cleanTarget,
        deviceName: devName,
        durationMs: 0,
        sizeBytes: 0,
      };
    }
    const resObj: JsonObject = resp.result as JsonObject;
    const relayId: string = readJsonStr(resObj, 'relayId');
    const posterRelayId: string = readJsonStr(resObj, 'posterRef') || readJsonStr(resObj, 'posterRelayId');
    const durationMs: number = readJsonNum(resObj, 'durationMs', safeSeconds * 1000);
    let sizeBytes: number = readJsonNum(resObj, 'sizeBytes', 0);
    let localVideoUrl: string | undefined = undefined;
    let localPosterUrl: string | undefined = posterRelayId || undefined;
    if (relayId.length > 0) {
      try {
        const detail: AmberRelayItemDetail = await client.getRelayItem(relayId);
        if (detail.dataBase64 !== undefined && detail.dataBase64.length > 0 && detail.byteSize <= AMBER_RELAY_MAX_BYTES) {
          localVideoUrl = await saveBase64MediaToLocalFile(
            detail.dataBase64,
            detail.mimeType || 'video/mp4',
            'video',
            detail.filename ?? `screen_record_${Date.now()}.mp4`,
            conversationId,
          );
          sizeBytes = detail.byteSize;
        }
      } catch (_e) {
        // 下载失败仍保留 relayId 供卡片点击时按需下载
      }
    }
    if (posterRelayId.length > 0) {
      if (posterRelayId.startsWith('file://') || posterRelayId.startsWith('/')) {
        localPosterUrl = posterRelayId.startsWith('file://') ? posterRelayId : `file://${posterRelayId}`;
      } else {
        try {
          const posterDetail: AmberRelayItemDetail = await client.getRelayItem(posterRelayId);
          if (posterDetail.dataBase64 !== undefined && posterDetail.dataBase64.length > 0) {
            localPosterUrl = await saveBase64MediaToLocalFile(
              posterDetail.dataBase64,
              posterDetail.mimeType || 'image/jpeg',
              'image',
              posterDetail.filename ?? `poster_${Date.now()}.jpg`,
              conversationId,
            );
          }
        } catch (_e) {
          localPosterUrl = posterRelayId;
        }
      }
    }
    return {
      status: 'ok',
      message: `已获取 ${devName} 的屏幕录制`,
      deviceId: cleanTarget,
      deviceName: devName,
      relayId: relayId.length > 0 ? relayId : undefined,
      localPath: localVideoUrl,
      videoRef: localVideoUrl ?? (relayId.length > 0 ? relayId : undefined),
      posterRef: localPosterUrl,
      durationMs,
      sizeBytes,
    };
  } catch (e) {
    const err: Error = e instanceof Error ? e : new Error(String(e));
    if (isUnauthorizedError(err)) {
      await clearRevokedGatewayPairing(store, conn).catch((): void => {});
      return {
        status: 'unpaired',
        message: '云端连接已失效，请重新连接。',
        deviceId: cleanTarget,
        deviceName: devName,
        durationMs: 0,
        sizeBytes: 0,
      };
    }
    if (isUnsupportedStatus(err)) {
      markCrossDeviceApiFeatureUnsupported('screenRecord');
      return {
        status: 'unsupported',
        message: '当前云端版本暂不支持远程录制屏幕。',
        deviceId: cleanTarget,
        deviceName: devName,
        durationMs: 0,
        sizeBytes: 0,
      };
    }
    return {
      status: 'error',
      message: '暂时无法录制目标设备屏幕，请稍后重试。',
      deviceId: cleanTarget,
      deviceName: devName,
      durationMs: 0,
      sizeBytes: 0,
    };
  }
};

export const requestAndroidRemoteScreenPeek = async (
  kv?: KeyValueStore,
): Promise<RemoteScreenPeekResult> => requestRemoteScreenPeek(undefined, kv);
