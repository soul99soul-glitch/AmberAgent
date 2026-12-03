// device_context_snapshot.ts — #4 四端 DeviceContextSnapshot 活上下文上报协议与节流门控
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、零 SDK 依赖。

export const DEVICE_CONTEXT_REPORT_ENABLED_KEY: string = 'device_context_snapshot_enabled_v1';
export const DEVICE_CONTEXT_MIN_INTERVAL_MS: number = 60_000;
export const DEVICE_CONTEXT_DEFAULT_TTL_SECONDS: number = 3_600;
export const DEVICE_CONTEXT_MAX_SUMMARY_CHARS: number = 200;

export type DeviceContextPlatform = 'ios' | 'macos' | 'android' | 'harmony';
export type DeviceForegroundState = 'active' | 'background' | 'locked';
export type DeviceNetworkType = 'wifi' | 'cellular' | 'ethernet' | 'offline';

export interface DeviceContextEmptyDomains {
}

export interface DeviceContextSnapshotPutPayload {
  capturedAtEpochMs: number;
  ttlSeconds: number;
  domains: DeviceContextEmptyDomains;
  platform: DeviceContextPlatform;
  foregroundState: DeviceForegroundState;
  batteryPercent?: number;
  charging?: boolean;
  networkType?: DeviceNetworkType;
  lastActiveAtMs: number;
  activeSummary?: string;
}

export interface DeviceContextSnapshotInput {
  foregroundState: DeviceForegroundState;
  batteryPercent?: number;
  charging?: boolean;
  networkType?: string;
  lastActiveAtMs: number;
  activeSummary?: string;
  ttlSeconds?: number;
}

export interface DeviceContextSnapshotStatusResponse {
  status: 'active' | 'expired' | 'not_shared';
  deviceId?: string;
  capturedAtEpochMs?: number;
  ttlSeconds?: number;
  expiresAtEpochMs?: number;
  domains: string[];
  platform?: DeviceContextPlatform;
  foregroundState?: DeviceForegroundState;
  batteryPercent?: number;
  charging?: boolean;
  networkType?: DeviceNetworkType;
  lastActiveAtMs?: number;
  activeSummary?: string;
}

export interface RawDeviceContextSnapshotStatus {
  status?: string;
  deviceId?: string;
  capturedAtEpochMs?: number;
  ttlSeconds?: number;
  expiresAtEpochMs?: number;
  domains?: string[];
  platform?: string;
  foregroundState?: string;
  batteryPercent?: number;
  charging?: boolean;
  networkType?: string;
  lastActiveAtMs?: number;
  activeSummary?: string;
}

const SECRET_OR_PRIVACY_PATTERN: RegExp =
  /(sk-[A-Za-z0-9_-]{8,}|Bearer\s+[A-Za-z0-9._~+/-]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}|\b1[3-9]\d{9}\b)/gi;

export const normalizeDeviceNetworkType = (raw: string | undefined): DeviceNetworkType | undefined => {
  if (typeof raw !== 'string') return undefined;
  const clean: string = raw.trim().toLowerCase();
  if (clean === 'wifi' || clean === 'cellular' || clean === 'ethernet' || clean === 'offline') {
    return clean;
  }
  return undefined;
};

export const normalizeDeviceForegroundState = (raw: string | undefined): DeviceForegroundState => {
  const clean: string = typeof raw === 'string' ? raw.trim().toLowerCase() : '';
  if (clean === 'background') return 'background';
  if (clean === 'locked') return 'locked';
  return 'active';
};

/**
 * 清洗活跃摘要：去除换行与控制符、屏蔽疑似隐私/凭据片段，严格截断至 ≤200 字符。
 */
export const sanitizeDeviceActiveSummary = (raw: string | undefined): string | undefined => {
  if (typeof raw !== 'string') return undefined;
  const collapsed: string = raw
    .replace(/[\r\n\t\x00-\x1f\x7f]+/g, ' ')
    .replace(SECRET_OR_PRIVACY_PATTERN, '[已脱敏]')
    .replace(/\s+/g, ' ')
    .trim();
  if (collapsed.length === 0) return undefined;
  if (collapsed.length <= DEVICE_CONTEXT_MAX_SUMMARY_CHARS) return collapsed;
  return `${collapsed.substring(0, DEVICE_CONTEXT_MAX_SUMMARY_CHARS - 1).trimEnd()}…`;
};

export const buildHarmonyDeviceContextPayload = (
  input: DeviceContextSnapshotInput,
  nowMs: number = Date.now(),
): DeviceContextSnapshotPutPayload => {
  const safeNow: number = Number.isFinite(nowMs) && nowMs > 0 ? Math.floor(nowMs) : Date.now();
  const safeLastActive: number = Number.isFinite(input.lastActiveAtMs) && input.lastActiveAtMs > 0
    ? Math.floor(input.lastActiveAtMs)
    : safeNow;
  const rawTtl: number = input.ttlSeconds !== undefined && Number.isFinite(input.ttlSeconds)
    ? Math.floor(input.ttlSeconds)
    : DEVICE_CONTEXT_DEFAULT_TTL_SECONDS;
  const ttlSeconds: number = Math.max(900, Math.min(86_400, rawTtl));

  const payload: DeviceContextSnapshotPutPayload = {
    capturedAtEpochMs: safeNow,
    ttlSeconds,
    domains: {},
    platform: 'harmony',
    foregroundState: normalizeDeviceForegroundState(input.foregroundState),
    lastActiveAtMs: safeLastActive,
  };

  if (
    typeof input.batteryPercent === 'number'
    && Number.isFinite(input.batteryPercent)
    && input.batteryPercent >= 0
    && input.batteryPercent <= 100
  ) {
    payload.batteryPercent = Math.floor(input.batteryPercent);
  }
  if (typeof input.charging === 'boolean') {
    payload.charging = input.charging;
  }
  const networkType: DeviceNetworkType | undefined = normalizeDeviceNetworkType(input.networkType);
  if (networkType !== undefined) {
    payload.networkType = networkType;
  }
  const activeSummary: string | undefined = sanitizeDeviceActiveSummary(input.activeSummary);
  if (activeSummary !== undefined) {
    payload.activeSummary = activeSummary;
  }
  return payload;
};

export const normalizeDeviceContextStatusResponse = (
  raw: RawDeviceContextSnapshotStatus | null | undefined,
): DeviceContextSnapshotStatusResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { status: 'not_shared', domains: [] };
  }
  const statusRaw: string = typeof raw.status === 'string' ? raw.status.trim().toLowerCase() : '';
  const status: 'active' | 'expired' | 'not_shared' =
    statusRaw === 'active' ? 'active' : (statusRaw === 'expired' ? 'expired' : 'not_shared');
  const domains: string[] = Array.isArray(raw.domains)
    ? raw.domains.filter((d: string): boolean => typeof d === 'string' && d.trim().length > 0)
    : [];
  const res: DeviceContextSnapshotStatusResponse = { status, domains };
  if (typeof raw.deviceId === 'string' && raw.deviceId.trim().length > 0) res.deviceId = raw.deviceId.trim();
  if (typeof raw.capturedAtEpochMs === 'number' && Number.isFinite(raw.capturedAtEpochMs)) {
    res.capturedAtEpochMs = Math.floor(raw.capturedAtEpochMs);
  }
  if (typeof raw.ttlSeconds === 'number' && Number.isFinite(raw.ttlSeconds)) {
    res.ttlSeconds = Math.floor(raw.ttlSeconds);
  }
  if (typeof raw.expiresAtEpochMs === 'number' && Number.isFinite(raw.expiresAtEpochMs)) {
    res.expiresAtEpochMs = Math.floor(raw.expiresAtEpochMs);
  }
  const plat: string = typeof raw.platform === 'string' ? raw.platform.trim().toLowerCase() : '';
  if (plat === 'ios' || plat === 'macos' || plat === 'android' || plat === 'harmony') {
    res.platform = plat;
  }
  if (typeof raw.foregroundState === 'string' && raw.foregroundState.trim().length > 0) {
    res.foregroundState = normalizeDeviceForegroundState(raw.foregroundState);
  }
  if (typeof raw.batteryPercent === 'number' && Number.isFinite(raw.batteryPercent)) {
    res.batteryPercent = Math.floor(raw.batteryPercent);
  }
  if (typeof raw.charging === 'boolean') res.charging = raw.charging;
  const net: DeviceNetworkType | undefined = normalizeDeviceNetworkType(raw.networkType);
  if (net !== undefined) res.networkType = net;
  if (typeof raw.lastActiveAtMs === 'number' && Number.isFinite(raw.lastActiveAtMs)) {
    res.lastActiveAtMs = Math.floor(raw.lastActiveAtMs);
  }
  const summary: string | undefined = sanitizeDeviceActiveSummary(raw.activeSummary);
  if (summary !== undefined) res.activeSummary = summary;
  return res;
};

/**
 * 活上下文节流门控：前后台切换立即放行，同状态心跳严格节流（默认 ≥60s）。
 */
export class DeviceContextThrottleGate {
  private readonly minIntervalMs: number;
  private lastReportedAtMs: number = 0;
  private lastReportedState: DeviceForegroundState | null = null;

  constructor(minIntervalMs: number = DEVICE_CONTEXT_MIN_INTERVAL_MS) {
    this.minIntervalMs = Math.max(DEVICE_CONTEXT_MIN_INTERVAL_MS, Math.floor(minIntervalMs));
  }

  shouldReport(nextState: DeviceForegroundState, nowMs: number, force: boolean = false): boolean {
    if (force) return true;
    if (this.lastReportedState === null) return true;
    if (this.lastReportedState !== nextState) return true;
    return nowMs < this.lastReportedAtMs || nowMs - this.lastReportedAtMs >= this.minIntervalMs;
  }

  markReported(state: DeviceForegroundState, nowMs: number): void {
    this.lastReportedState = state;
    this.lastReportedAtMs = nowMs;
  }

  reset(): void {
    this.lastReportedState = null;
    this.lastReportedAtMs = 0;
  }
}
