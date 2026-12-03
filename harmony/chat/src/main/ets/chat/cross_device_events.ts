// cross_device_events.ts — 跨设备二期 B（SSE 实时事件通道 + HMS 深链）与 C（LAN 加速票据 + D4 迁云）纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type { DeviceCapabilitiesSnapshot, DeviceLanAccelInfo } from './device_tool_mailbox.ts';

// ── §2.2 SSE 实时事件通道（GET /v2/events/stream） ──

export const SSE_IDLE_TIMEOUT_MS: number = 45_000;
export const SSE_POLL_FALLBACK_DELAY_MS: number = 5_000;
export const SSE_RECONNECT_BACKOFF_MS: ReadonlyArray<number> = [1000, 2000, 4000, 8000, 15000];

export type CrossDeviceSseEventType =
  | 'approval.created'
  | 'approval.resolved'
  | 'handoff.created'
  | 'handoff.deleted'
  | 'relay.created'
  | 'relay.deleted'
  | 'device_call.queued'
  | 'device_call.completed'
  | 'lan_ticket.issued'
  | 'dialogue.event'
  | 'dialogue.process'
  | 'device.presence'
  | 'sync.hint'
  | 'stream.reset'
  | 'orchestration.step_updated';

export type CrossDeviceSseState = 'disconnected' | 'connecting' | 'connected' | 'unsupported';

export interface CrossDeviceSseEnvelope {
  eventSeq: number;
  eventId: string;
  type: string;
  occurredAtMs: number;
  conversationId?: string;
  payload: JsonValue;
}

export interface RawCrossDeviceSseEnvelope {
  eventSeq?: number;
  eventId?: string;
  type?: string;
  occurredAtMs?: number;
  conversationId?: string | null;
  payload?: JsonValue;
}

export interface CrossDeviceSseFrame {
  id: string;
  event: string;
  data: string;
}

export const normalizeCrossDeviceSseEnvelope = (
  raw: RawCrossDeviceSseEnvelope | null | undefined,
  fallbackId: string = '',
  fallbackEvent: string = '',
): CrossDeviceSseEnvelope | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const type: string = typeof raw.type === 'string' && raw.type.trim().length > 0
    ? raw.type.trim()
    : fallbackEvent.trim();
  if (type.length === 0) return null;
  let eventSeq: number = 0;
  if (typeof raw.eventSeq === 'number' && Number.isFinite(raw.eventSeq) && raw.eventSeq >= 0) {
    eventSeq = Math.floor(raw.eventSeq);
  } else if (fallbackId.trim().length > 0) {
    const parsedId: number = Number(fallbackId.trim());
    if (Number.isFinite(parsedId) && parsedId >= 0) eventSeq = Math.floor(parsedId);
  }
  const eventId: string = typeof raw.eventId === 'string' && raw.eventId.trim().length > 0
    ? raw.eventId.trim()
    : (fallbackId.trim().length > 0 ? fallbackId.trim() : `sse-${eventSeq}`);
  const occurredAtMs: number = typeof raw.occurredAtMs === 'number' && Number.isFinite(raw.occurredAtMs) && raw.occurredAtMs > 0
    ? Math.floor(raw.occurredAtMs)
    : Date.now();
  const out: CrossDeviceSseEnvelope = {
    eventSeq,
    eventId,
    type,
    occurredAtMs,
    payload: raw.payload !== undefined ? raw.payload : null,
  };
  if (typeof raw.conversationId === 'string' && raw.conversationId.trim().length > 0) {
    out.conversationId = raw.conversationId.trim();
  }
  return out;
};

export interface CrossDeviceSseParserCallbacks {
  onEnvelope: (envelope: CrossDeviceSseEnvelope) => void;
  onPing?: (comment: string) => void;
  onMalformed?: (raw: string) => void;
}

/**
 * 增量 SSE 帧解析器：支持分片到达、CRLF/LF、多行 data:、`: ping` 心跳注释与 Last-Event-ID 追踪。
 */
export class CrossDeviceSseParser {
  private buffer: string = '';
  private currentId: string = '';
  private currentEvent: string = '';
  private dataLines: string[] = [];
  private lastEventId: string = '';
  private callbacks: CrossDeviceSseParserCallbacks;

  constructor(callbacks: CrossDeviceSseParserCallbacks) {
    this.callbacks = callbacks;
  }

  getLastEventId(): string {
    return this.lastEventId;
  }

  reset(): void {
    this.buffer = '';
    this.currentId = '';
    this.currentEvent = '';
    this.dataLines = [];
  }

  feed(chunk: string): void {
    if (chunk.length === 0) return;
    this.buffer += chunk;
    let start: number = 0;
    for (let i: number = 0; i < this.buffer.length; i++) {
      const ch: string = this.buffer.charAt(i);
      if (ch === '\n') {
        let line: string = this.buffer.substring(start, i);
        if (line.endsWith('\r')) line = line.substring(0, line.length - 1);
        this.processLine(line);
        start = i + 1;
      }
    }
    if (start > 0) {
      this.buffer = this.buffer.substring(start);
    }
  }

  flush(): void {
    if (this.buffer.length > 0) {
      let line: string = this.buffer;
      if (line.endsWith('\r')) line = line.substring(0, line.length - 1);
      this.buffer = '';
      this.processLine(line);
    }
    this.dispatchFrame();
  }

  private processLine(line: string): void {
    if (line.length === 0) {
      this.dispatchFrame();
      return;
    }
    // 注释/心跳行（如 `: ping 1733238020123`）
    if (line.startsWith(':')) {
      this.callbacks.onPing?.(line.substring(1).trim());
      return;
    }
    const colonIdx: number = line.indexOf(':');
    const field: string = colonIdx >= 0 ? line.substring(0, colonIdx) : line;
    let value: string = colonIdx >= 0 ? line.substring(colonIdx + 1) : '';
    if (value.startsWith(' ')) value = value.substring(1);
    if (field === 'id') {
      if (value.indexOf('\0') < 0) this.currentId = value;
    } else if (field === 'event') {
      this.currentEvent = value;
    } else if (field === 'data') {
      this.dataLines.push(value);
    }
  }

  private dispatchFrame(): void {
    if (this.dataLines.length === 0 && this.currentEvent.length === 0) {
      this.currentId = '';
      return;
    }
    const id: string = this.currentId;
    const eventName: string = this.currentEvent;
    const rawData: string = this.dataLines.join('\n');
    this.currentId = '';
    this.currentEvent = '';
    this.dataLines = [];
    if (id.length > 0) this.lastEventId = id;
    if (rawData.trim().length === 0) return;
    try {
      const parsed: RawCrossDeviceSseEnvelope = JSON.parse(rawData) as RawCrossDeviceSseEnvelope;
      const envelope: CrossDeviceSseEnvelope | null = normalizeCrossDeviceSseEnvelope(parsed, id, eventName);
      if (envelope !== null) {
        if (envelope.eventSeq > 0) this.lastEventId = `${envelope.eventSeq}`;
        this.callbacks.onEnvelope(envelope);
      } else {
        this.callbacks.onMalformed?.(rawData);
      }
    } catch (_e) {
      this.callbacks.onMalformed?.(rawData);
    }
  }
}

/**
 * 计算 SSE 重连指数退避延迟：1s -> 2s -> 4s -> 8s -> 15s（±20% 抖动）。
 */
export const computeSseReconnectDelayMs = (attempt: number, randomUnit: number = Math.random()): number => {
  const safeAttempt: number = Math.max(0, Math.floor(attempt));
  const idx: number = Math.min(SSE_RECONNECT_BACKOFF_MS.length - 1, safeAttempt);
  const base: number = SSE_RECONNECT_BACKOFF_MS[idx];
  const clampedUnit: number = Number.isFinite(randomUnit) ? Math.max(0, Math.min(1, randomUnit)) : 0.5;
  const factor: number = 0.8 + clampedUnit * 0.4;
  return Math.max(200, Math.round(base * factor));
};

export const shouldFallbackToPolling = (
  sseState: CrossDeviceSseState,
  disconnectedSinceMs: number,
  nowMs: number,
): boolean => {
  if (sseState === 'connected') return false;
  if (sseState === 'unsupported') return true;
  if (disconnectedSinceMs <= 0) return false;
  return nowMs - disconnectedSinceMs >= SSE_POLL_FALLBACK_DELAY_MS;
};

// ── §3.3 局域网直连加速数据面（仅大文件与看屏，1.5s 超时自动回退） ──

export const LAN_CONNECT_TIMEOUT_MS: number = 1500;
export const LAN_MAX_FILE_BYTES: number = 512 * 1024 * 1024;
export const LAN_OVER_8MB_FALLBACK_MESSAGE: string = '文件超过 8 MB，请在与 Mac 处于同一局域网时重试';

export type LanTicketScope = 'file_upload' | 'file_download' | 'screen_peek';

export interface LanTicketRequest {
  scope: LanTicketScope;
  sizeBytes?: number;
  mimeType?: string;
  filename?: string;
}

export interface LanTicketResponse {
  ticketId: string;
  secret: string;
  expiresAtMs: number;
  lanAccel: DeviceLanAccelInfo;
}

export interface RawLanAccelInfo {
  enabled?: boolean;
  addresses?: string[];
  port?: number;
  spkiFingerprint?: string;
}

export interface RawLanTicketResponse {
  ticketId?: string;
  secret?: string;
  expiresAtMs?: number;
  lanAccel?: RawLanAccelInfo;
}

export const normalizeLanAccelInfo = (
  raw: RawLanAccelInfo | null | undefined,
): DeviceLanAccelInfo | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const addresses: string[] = [];
  if (Array.isArray(raw.addresses)) {
    for (let i: number = 0; i < raw.addresses.length; i++) {
      const addr: string = typeof raw.addresses[i] === 'string' ? raw.addresses[i].trim() : '';
      if (addr.length > 0 && addresses.indexOf(addr) < 0) addresses.push(addr);
    }
  }
  const port: number = typeof raw.port === 'number' && Number.isFinite(raw.port) && raw.port > 0 && raw.port <= 65535
    ? Math.floor(raw.port)
    : 47823;
  const spkiFingerprint: string = typeof raw.spkiFingerprint === 'string' ? raw.spkiFingerprint.trim() : '';
  if (addresses.length === 0 || spkiFingerprint.length === 0) return null;
  return {
    enabled: raw.enabled !== false,
    addresses,
    port,
    spkiFingerprint,
  };
};

export const normalizeLanTicketResponse = (
  raw: RawLanTicketResponse | null | undefined,
): LanTicketResponse | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const ticketId: string = typeof raw.ticketId === 'string' ? raw.ticketId.trim() : '';
  const secret: string = typeof raw.secret === 'string' ? raw.secret.trim() : '';
  const expiresAtMs: number = typeof raw.expiresAtMs === 'number' && Number.isFinite(raw.expiresAtMs) && raw.expiresAtMs > 0
    ? Math.floor(raw.expiresAtMs)
    : 0;
  const lanAccel: DeviceLanAccelInfo | null = normalizeLanAccelInfo(raw.lanAccel);
  if (ticketId.length === 0 || secret.length === 0 || expiresAtMs <= 0 || lanAccel === null) return null;
  return { ticketId, secret, expiresAtMs, lanAccel };
};

export const buildLanTicketHeaderValue = (ticketId: string, secret: string): string =>
  `${ticketId.trim()}.${secret.trim()}`;

// ── §2.3 HMS 推送点击深链解析 ──

export type CrossDeviceDeepLinkKind = 'approval' | 'handoff' | 'relay' | 'cloud_dialogue' | 'proactive';

export interface CrossDeviceDeepLinkTarget {
  kind: CrossDeviceDeepLinkKind;
  id?: string;
  conversationId?: string;
  handoffKind?: string;
  workItemId?: string;
}

interface RawHmsClickData {
  deepLink?: string;
  deep_link?: string;
  type?: string;
  approvalId?: string;
  approval_id?: string;
  handoffId?: string;
  handoff_id?: string;
  handoffKind?: string;
  handoff_kind?: string;
  relayId?: string;
  relay_id?: string;
  conversationId?: string;
  conversation_id?: string;
  workItemId?: string;
  work_item_id?: string;
  signalId?: string;
  signal_id?: string;
}

const trimStr = (v: string | undefined): string => (typeof v === 'string' ? v.trim() : '');

export const parseCrossDeviceDeepLinkUri = (rawUri: string): CrossDeviceDeepLinkTarget | null => {
  const uri: string = rawUri.trim();
  if (!uri.startsWith('amber://')) return null;
  const rest: string = uri.substring('amber://'.length);
  const queryIdx: number = rest.indexOf('?');
  const pathPart: string = queryIdx >= 0 ? rest.substring(0, queryIdx) : rest;
  const segments: string[] = pathPart.split('/').filter((s: string): boolean => s.length > 0);
  if (segments.length === 0) return null;
  const head: string = segments[0].toLowerCase();
  const tailId: string = segments.length > 1 ? decodeURIComponent(segments[1]).trim() : '';
  if (head === 'approval') {
    return tailId.length > 0 ? { kind: 'approval', id: tailId } : { kind: 'approval' };
  }
  if (head === 'handoff') {
    return tailId.length > 0 ? { kind: 'handoff', id: tailId } : { kind: 'handoff' };
  }
  if (head === 'relay') {
    return tailId.length > 0 ? { kind: 'relay', id: tailId } : { kind: 'relay' };
  }
  if (head === 'cloud-dialogue' || head === 'cloud_dialogue') {
    return tailId.length > 0
      ? { kind: 'cloud_dialogue', conversationId: tailId }
      : { kind: 'cloud_dialogue' };
  }
  if (head === 'proactive') {
    return tailId.length > 0 ? { kind: 'proactive', id: tailId } : { kind: 'proactive' };
  }
  return null;
};

/**
 * 解析 HMS 推送点击携带的 deepLink 字符串或 clickAction.data JSON。
 */
export const parseCrossDeviceDeepLink = (rawInput: string): CrossDeviceDeepLinkTarget | null => {
  const clean: string = rawInput.trim();
  if (clean.length === 0) return null;
  if (clean.startsWith('amber://')) {
    return parseCrossDeviceDeepLinkUri(clean);
  }
  if (clean.startsWith('{') && clean.endsWith('}')) {
    try {
      const parsed: RawHmsClickData = JSON.parse(clean) as RawHmsClickData;
      const uriStr: string = trimStr(parsed.deepLink) || trimStr(parsed.deep_link);
      const fromUri: CrossDeviceDeepLinkTarget | null = uriStr.length > 0
        ? parseCrossDeviceDeepLinkUri(uriStr)
        : null;
      const convId: string = trimStr(parsed.conversationId) || trimStr(parsed.conversation_id);
      const handoffKind: string = trimStr(parsed.handoffKind) || trimStr(parsed.handoff_kind);
      const workItemId: string = trimStr(parsed.workItemId) || trimStr(parsed.work_item_id);
      if (fromUri !== null) {
        if (convId.length > 0 && fromUri.conversationId === undefined) fromUri.conversationId = convId;
        if (handoffKind.length > 0) fromUri.handoffKind = handoffKind;
        if (workItemId.length > 0) fromUri.workItemId = workItemId;
        return fromUri;
      }
      const type: string = trimStr(parsed.type).toLowerCase();
      const approvalId: string = trimStr(parsed.approvalId) || trimStr(parsed.approval_id);
      const handoffId: string = trimStr(parsed.handoffId) || trimStr(parsed.handoff_id);
      const relayId: string = trimStr(parsed.relayId) || trimStr(parsed.relay_id);
      const signalId: string = trimStr(parsed.signalId) || trimStr(parsed.signal_id);
      if (type === 'approval' || approvalId.length > 0) {
        const t: CrossDeviceDeepLinkTarget = { kind: 'approval' };
        if (approvalId.length > 0) t.id = approvalId;
        if (convId.length > 0) t.conversationId = convId;
        return t;
      }
      if (type === 'handoff' || handoffId.length > 0) {
        const t: CrossDeviceDeepLinkTarget = { kind: 'handoff' };
        if (handoffId.length > 0) t.id = handoffId;
        if (handoffKind.length > 0) t.handoffKind = handoffKind;
        if (convId.length > 0) t.conversationId = convId;
        return t;
      }
      if (type === 'relay' || relayId.length > 0) {
        const t: CrossDeviceDeepLinkTarget = { kind: 'relay' };
        if (relayId.length > 0) t.id = relayId;
        return t;
      }
      if (type === 'cloud_reply' || type === 'cloud-dialogue' || workItemId.length > 0) {
        const t: CrossDeviceDeepLinkTarget = { kind: 'cloud_dialogue' };
        if (convId.length > 0) t.conversationId = convId;
        if (workItemId.length > 0) t.workItemId = workItemId;
        return t;
      }
      if (type === 'proactive' || signalId.length > 0) {
        const t: CrossDeviceDeepLinkTarget = { kind: 'proactive' };
        if (signalId.length > 0) t.id = signalId;
        return t;
      }
    } catch (_e) {
      return null;
    }
  }
  return null;
};

// ── §3.4 D4 Mac 网关并入云端：迁移状态与路由决策 ──

export type MacMigrationStatus = 'none' | 'pure_mac_upgrade' | 'dual_paired_cloud_mac_online' | 'cloud_only';

export const findOnlineCloudMacDevice = (
  onlineDevices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
): DeviceCapabilitiesSnapshot | null => {
  for (let i: number = 0; i < onlineDevices.length; i++) {
    const dev: DeviceCapabilitiesSnapshot = onlineDevices[i];
    if (dev.platform.trim().toLowerCase() === 'macos' && dev.online !== false) {
      return dev;
    }
  }
  return null;
};

export const evaluateMacMigrationStatus = (
  hasCloud: boolean,
  hasLegacyMac: boolean,
  onlineDevices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
): MacMigrationStatus => {
  if (!hasCloud && hasLegacyMac) return 'pure_mac_upgrade';
  if (hasCloud && hasLegacyMac && findOnlineCloudMacDevice(onlineDevices) !== null) {
    return 'dual_paired_cloud_mac_online';
  }
  if (hasCloud && !hasLegacyMac) return 'cloud_only';
  return 'none';
};

export const shouldRouteMacViaCloud = (
  hasCloud: boolean,
  onlineDevices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
): boolean => hasCloud && findOnlineCloudMacDevice(onlineDevices) !== null;

// ── §2.2 sync.hint 与 dialogue.process 载荷解析 ──

export interface SseSyncHintPayload {
  domain: 'soul' | 'memory' | 'todos' | 'rules' | 'proactive';
  revision: number;
}

export const parseSseSyncHint = (payload: JsonValue): SseSyncHintPayload | null => {
  if (typeof payload !== 'object' || payload === null || Array.isArray(payload)) return null;
  const obj: JsonObject = payload as JsonObject;
  const domainRaw: JsonValue | undefined = obj['domain'];
  const revRaw: JsonValue | undefined = obj['revision'];
  if (typeof domainRaw !== 'string') return null;
  const d: string = domainRaw.trim().toLowerCase();
  if (d !== 'soul' && d !== 'memory' && d !== 'todos' && d !== 'rules' && d !== 'proactive') return null;
  const revision: number = typeof revRaw === 'number' && Number.isFinite(revRaw) && revRaw >= 0
    ? Math.floor(revRaw)
    : 0;
  return { domain: d, revision };
};

export interface SseDialogueProcessPayload {
  conversationId: string;
  workItemId: string;
  host: 'cloud' | 'mac';
  statusText: string;
  updatedAtMs: number;
}

export const parseSseDialogueProcess = (payload: JsonValue): SseDialogueProcessPayload | null => {
  if (typeof payload !== 'object' || payload === null || Array.isArray(payload)) return null;
  const obj: JsonObject = payload as JsonObject;
  const conversationId: string = typeof obj['conversationId'] === 'string' ? (obj['conversationId'] as string).trim() : '';
  const workItemId: string = typeof obj['workItemId'] === 'string' ? (obj['workItemId'] as string).trim() : '';
  const hostRaw: string = typeof obj['host'] === 'string' ? (obj['host'] as string).trim().toLowerCase() : 'cloud';
  const host: 'cloud' | 'mac' = hostRaw === 'mac' ? 'mac' : 'cloud';
  const statusText: string = typeof obj['statusText'] === 'string' ? (obj['statusText'] as string).trim() : '';
  const updatedRaw: JsonValue | undefined = obj['updatedAtMs'];
  const updatedAtMs: number = typeof updatedRaw === 'number' && Number.isFinite(updatedRaw) && updatedRaw > 0
    ? Math.floor(updatedRaw)
    : Date.now();
  if (statusText.length === 0) return null;
  return { conversationId, workItemId, host, statusText, updatedAtMs };
};
