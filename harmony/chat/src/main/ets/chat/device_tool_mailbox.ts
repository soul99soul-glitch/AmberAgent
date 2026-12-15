// device_tool_mailbox.ts — 轻量 DeviceToolMailbox 协议契约与调度器（严格对齐 device-tool/1）
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、零 SDK 依赖。

import type { PeerDirectIdentity } from './peer_direct.ts';
import type { JsonObject, JsonValue } from './json.ts';
import { utf8ByteLength } from './memory_sync.ts';

export const DEVICE_TOOL_PROTOCOL_VERSION: string = 'device-tool/1';
export const DEVICE_TOOL_PLATFORM_HARMONY: 'harmony' = 'harmony';
export const DEVICE_TOOL_MAX_RESULT_BYTES: number = 64 * 1024;
export const DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS: number = 25;
export const DEVICE_TOOL_MAX_POLL_WAIT_SECONDS: number = 25;
export const DEVICE_TOOL_MAILBOX_CONSENT_KEY: string = 'device_tool_mailbox_consent_v1';

export type DeviceToolConsentKey = 'deviceStatus' | 'clipboard' | 'mediaBridge';
export type DeviceToolCallStatus = 'ok' | 'error' | 'denied' | 'unsupported' | 'device_locked';

export interface DeviceToolConsentState {
  deviceStatus: boolean;
  clipboard: boolean;
  mediaBridge: boolean;
}

export const defaultDeviceToolConsent = (): DeviceToolConsentState => ({
  deviceStatus: false,
  clipboard: false,
  mediaBridge: false,
});

export const normalizeDeviceToolConsent = (
  raw: Partial<DeviceToolConsentState> | null | undefined,
): DeviceToolConsentState => ({
  deviceStatus: raw?.deviceStatus === true,
  clipboard: raw?.clipboard === true,
  mediaBridge: raw?.mediaBridge === true,
});

export const hasAnyDeviceToolConsentEnabled = (consent: DeviceToolConsentState): boolean =>
  consent.deviceStatus || consent.clipboard || consent.mediaBridge;

export const HARMONY_DEVICE_TOOLS: ReadonlyArray<string> = [
  'device_status',
  'device_clipboard_read',
  'device_clipboard_write',
  'device_media_search',
  'device_media_latest',
  'device_media_read',
];

export const requiredConsentForDeviceTool = (tool: string): DeviceToolConsentKey | null => {
  const clean: string = tool.trim();
  if (clean === 'device_status') return 'deviceStatus';
  if (clean === 'device_clipboard_read' || clean === 'device_clipboard_write') return 'clipboard';
  if (clean === 'device_media_search' || clean === 'device_media_latest' || clean === 'device_media_read') return 'mediaBridge';
  return null;
};

export const isDeviceToolConsentGranted = (
  tool: string,
  consent: DeviceToolConsentState,
): boolean => {
  const key: DeviceToolConsentKey | null = requiredConsentForDeviceTool(tool);
  if (key === null) return false;
  if (key === 'deviceStatus') return consent.deviceStatus;
  if (key === 'clipboard') return consent.clipboard;
  return consent.mediaBridge;
};

export const DEVICE_TOOL_MAX_TOOL_SPECS_BYTES: number = 16 * 1024;

export interface DeviceToolSpec {
  name: string;
  description: string;
  parameters: JsonObject;
}

export interface DeviceLanAccelInfo {
  enabled: boolean;
  addresses: string[];
  port: number;
  spkiFingerprint: string;
}

export const HARMONY_DEVICE_TOOL_SPECS: ReadonlyArray<DeviceToolSpec> = [
  {
    name: 'device_status',
    description: '查询鸿蒙设备当前电量、充电状态、网络类型、机型名称与前后台状态。',
    parameters: { type: 'object', properties: {}, required: [] },
  },
  {
    name: 'device_clipboard_read',
    description: '读取鸿蒙设备当前剪贴板文本（仅应用在前台时可用）。',
    parameters: { type: 'object', properties: {}, required: [] },
  },
  {
    name: 'device_clipboard_write',
    description: '向鸿蒙设备剪贴板写入一段文本。',
    parameters: {
      type: 'object',
      properties: { text: { type: 'string', description: '要写入剪贴板的文本内容' } },
      required: ['text'],
    },
  },
  {
    name: 'device_media_search',
    description: '按关键字检索鸿蒙设备 Amber 托管目录中的图片。',
    parameters: {
      type: 'object',
      properties: {
        query: { type: 'string', description: '文件名关键词' },
        limit: { type: 'number', description: '返回数量上限（1-10）' },
        screenshotsOnly: { type: 'boolean', description: '是否仅筛选截图' },
        uploadThumbnail: { type: 'boolean', description: '是否同时上传首张缩略图到中转' },
      },
      required: [],
    },
  },
  {
    name: 'device_media_latest',
    description: '获取鸿蒙设备 Amber 托管目录中最近保存的图片列表。',
    parameters: {
      type: 'object',
      properties: {
        limit: { type: 'number', description: '返回数量上限（1-10）' },
        screenshotsOnly: { type: 'boolean', description: '是否仅筛选截图' },
        uploadThumbnail: { type: 'boolean', description: '是否同时上传首张缩略图到中转' },
      },
      required: [],
    },
  },
  {
    name: 'device_media_read',
    description: '读取指定 ID 的 Amber 托管图片并上传中转返回 relayId。',
    parameters: {
      type: 'object',
      properties: {
        id: { type: 'string', description: '图片 ID（来自 device_media_latest 或 device_media_search）' },
      },
      required: ['id'],
    },
  },
];

export interface DeviceCapabilitiesRegisterRequest {
  protocol: string;
  appVersion: string;
  platform: 'harmony';
  tools: string[];
  consent: Record<string, boolean>;
  toolSpecs?: DeviceToolSpec[];
}

export const buildDeviceCapabilitiesRequest = (
  appVersion: string,
  consent: DeviceToolConsentState,
): DeviceCapabilitiesRegisterRequest => {
  const tools: string[] = [];
  if (consent.deviceStatus) tools.push('device_status');
  if (consent.clipboard) {
    tools.push('device_clipboard_read');
    tools.push('device_clipboard_write');
  }
  if (consent.mediaBridge) tools.push('device_media_search', 'device_media_latest', 'device_media_read');
  const toolSpecs: DeviceToolSpec[] = [];
  for (let i: number = 0; i < HARMONY_DEVICE_TOOL_SPECS.length; i++) {
    const spec: DeviceToolSpec = HARMONY_DEVICE_TOOL_SPECS[i];
    if (tools.indexOf(spec.name) >= 0) {
      toolSpecs.push(spec);
    }
  }
  const consentMap: Record<string, boolean> = {
    'deviceStatus': consent.deviceStatus,
    'clipboard': consent.clipboard,
    'mediaBridge': consent.mediaBridge,
  };
  return {
    protocol: DEVICE_TOOL_PROTOCOL_VERSION,
    appVersion: appVersion.trim().length > 0 ? appVersion.trim() : '1.0.0',
    platform: DEVICE_TOOL_PLATFORM_HARMONY,
    tools,
    consent: consentMap,
    toolSpecs,
  };
};

export interface DeviceCallPollItem {
  callId: string;
  invocationId?: string;
  requesterDeviceId?: string;
  tool: string;
  args: JsonObject;
  deadlineAt: number;
}

export interface DeviceCallResultPayload {
  status: DeviceToolCallStatus;
  result: JsonValue;
  durationMs: number;
}

export type DevicePresenceState = 'online' | 'standby' | 'offline';

export interface DeviceCapabilitiesSnapshot {
  deviceId: string;
  deviceName: string;
  platform: string;
  appVersion?: string;
  online?: boolean;
  pushReachable?: boolean;
  peerDirect?: PeerDirectIdentity;
  lastSeenAtMs?: number;
  tools: string[];
  consent?: Record<string, boolean>;
  toolSpecs?: DeviceToolSpec[];
  lanAccel?: DeviceLanAccelInfo;
}

interface RawDeviceCallPollEnvelope {
  calls?: Partial<DeviceCallPollItem>[];
  items?: Partial<DeviceCallPollItem>[];
}

interface RawDeviceCapabilitiesEnvelope {
  devices?: DeviceCapabilitiesWireSnapshot[];
  items?: DeviceCapabilitiesWireSnapshot[];
}

interface RawDeviceToolSpecWire {
  name?: string;
  description?: string;
  parameters?: JsonValue;
}

interface RawDeviceLanAccelWire {
  enabled?: boolean;
  addresses?: string[];
  port?: number;
  spkiFingerprint?: string;
}

interface DeviceCapabilitiesWireSnapshot extends Partial<Omit<DeviceCapabilitiesSnapshot, 'toolSpecs' | 'lanAccel'>> {
  live?: boolean;
  updatedAtMs?: number;
  toolSpecs?: RawDeviceToolSpecWire[];
  lanAccel?: RawDeviceLanAccelWire;
}

export const normalizeDeviceCallPollItem = (
  raw: Partial<DeviceCallPollItem> | null | undefined,
): DeviceCallPollItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const callId: string = typeof raw.callId === 'string' ? raw.callId.trim() : '';
  const tool: string = typeof raw.tool === 'string' ? raw.tool.trim() : '';
  if (callId.length === 0 || tool.length === 0) return null;
  const args: JsonObject = raw.args !== null && raw.args !== undefined && typeof raw.args === 'object' && !Array.isArray(raw.args)
    ? raw.args as JsonObject
    : {};
  const deadlineAt: number = typeof raw.deadlineAt === 'number' && Number.isFinite(raw.deadlineAt) && raw.deadlineAt > 0
    ? Math.floor(raw.deadlineAt)
    : 0;
  const item: DeviceCallPollItem = { callId, tool, args, deadlineAt };
  // Never turn an invalid redelivery into an ordinary, independently executable call.
  if (raw.invocationId != null || raw.requesterDeviceId != null) {
    item.invocationId = typeof raw.invocationId === 'string' ? raw.invocationId : '';
    item.requesterDeviceId = typeof raw.requesterDeviceId === 'string' ? raw.requesterDeviceId : '';
  }
  return item;
};

export const normalizeDeviceCallPollItems = (
  raw: Partial<DeviceCallPollItem>[] | RawDeviceCallPollEnvelope | null | undefined,
): DeviceCallPollItem[] => {
  if (raw === null || raw === undefined) return [];
  let list: Partial<DeviceCallPollItem>[] = [];
  if (Array.isArray(raw)) {
    list = raw;
  } else if (typeof raw === 'object') {
    const env: RawDeviceCallPollEnvelope = raw as RawDeviceCallPollEnvelope;
    if (Array.isArray(env.calls)) list = env.calls;
    else if (Array.isArray(env.items)) list = env.items;
  }
  const out: DeviceCallPollItem[] = [];
  for (let i: number = 0; i < list.length; i++) {
    const item: DeviceCallPollItem | null = normalizeDeviceCallPollItem(list[i]);
    if (item !== null) out.push(item);
  }
  return out;
};

export const normalizeDeviceCapabilitiesSnapshot = (
  raw: DeviceCapabilitiesWireSnapshot | null | undefined,
): DeviceCapabilitiesSnapshot | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const deviceId: string = typeof raw.deviceId === 'string' ? raw.deviceId.trim() : '';
  if (deviceId.length === 0) return null;
  const deviceName: string = typeof raw.deviceName === 'string' && raw.deviceName.trim().length > 0
    ? raw.deviceName.trim()
    : deviceId;
  const platform: string = typeof raw.platform === 'string' && raw.platform.trim().length > 0
    ? raw.platform.trim().toLowerCase()
    : 'unknown';
  const tools: string[] = Array.isArray(raw.tools)
    ? raw.tools.filter((t: string): boolean => typeof t === 'string' && t.trim().length > 0)
    : [];
  const snap: DeviceCapabilitiesSnapshot = {
    deviceId,
    deviceName,
    platform,
    pushReachable: raw.pushReachable === true,
    tools,
  };
  if (typeof raw.appVersion === 'string' && raw.appVersion.trim().length > 0) {
    snap.appVersion = raw.appVersion.trim();
  }
  if (typeof raw.online === 'boolean') snap.online = raw.online;
  else if (typeof raw.live === 'boolean') snap.online = raw.live;
  const lastSeen: number | undefined = raw.lastSeenAtMs ?? raw.updatedAtMs;
  if (typeof lastSeen === 'number' && Number.isFinite(lastSeen) && lastSeen > 0) {
    snap.lastSeenAtMs = Math.floor(lastSeen);
  }
  if (raw.consent !== null && raw.consent !== undefined && typeof raw.consent === 'object') {
    const consentOut: Record<string, boolean> = {};
    const keys: string[] = Object.keys(raw.consent);
    for (let i: number = 0; i < keys.length; i++) {
      const k: string = keys[i];
      consentOut[k] = raw.consent[k] === true;
    }
    snap.consent = consentOut;
  }
  if (Array.isArray(raw.toolSpecs)) {
    const specs: DeviceToolSpec[] = [];
    for (let i: number = 0; i < raw.toolSpecs.length; i++) {
      const entry: RawDeviceToolSpecWire = raw.toolSpecs[i];
      if (entry === null || entry === undefined || typeof entry !== 'object') continue;
      const name: string = typeof entry.name === 'string' ? entry.name.trim() : '';
      if (name.length === 0) continue;
      const description: string = typeof entry.description === 'string' ? entry.description.trim() : '';
      const parameters: JsonObject = entry.parameters !== null && entry.parameters !== undefined
        && typeof entry.parameters === 'object' && !Array.isArray(entry.parameters)
        ? entry.parameters as JsonObject
        : { type: 'object', properties: {} };
      specs.push({ name, description, parameters });
    }
    if (specs.length > 0) snap.toolSpecs = specs;
  }
  if (raw.lanAccel !== null && raw.lanAccel !== undefined && typeof raw.lanAccel === 'object') {
    const la: RawDeviceLanAccelWire = raw.lanAccel;
    const addrs: string[] = [];
    if (Array.isArray(la.addresses)) {
      for (let i: number = 0; i < la.addresses.length; i++) {
        const a: string = typeof la.addresses[i] === 'string' ? la.addresses[i].trim() : '';
        if (a.length > 0 && addrs.indexOf(a) < 0) addrs.push(a);
      }
    }
    const fp: string = typeof la.spkiFingerprint === 'string' ? la.spkiFingerprint.trim() : '';
    const port: number = typeof la.port === 'number' && Number.isFinite(la.port) && la.port > 0 && la.port <= 65535
      ? Math.floor(la.port)
      : 47823;
    if (addrs.length > 0 && fp.length > 0) {
      snap.lanAccel = {
        enabled: la.enabled !== false,
        addresses: addrs,
        port,
        spkiFingerprint: fp,
      };
    }
  }
  return snap;
};

/**
 * D-lite：将每台在线设备上报的 toolSpecs 格式化为 device_call 的工具说明片段，
 * 让模型清楚知道每台在线设备能做什么以及参数结构，仍统一走 device_call。
 */
export const formatOnlineDeviceToolSpecsForPrompt = (
  devices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
  maxChars: number = 6000,
): string => {
  const sections: string[] = [];
  for (let i: number = 0; i < devices.length; i++) {
    const dev: DeviceCapabilitiesSnapshot = devices[i];
    if (dev.online === false) continue;
    const specs: DeviceToolSpec[] | undefined = dev.toolSpecs;
    if (specs === undefined || specs.length === 0) continue;
    const lines: string[] = [`- ${dev.deviceName} (${dev.platform}, deviceId=${dev.deviceId}):`];
    for (let j: number = 0; j < specs.length; j++) {
      const s: DeviceToolSpec = specs[j];
      const schemaStr: string = JSON.stringify(s.parameters);
      const clippedSchema: string = schemaStr.length > 260 ? `${schemaStr.substring(0, 259)}…` : schemaStr;
      lines.push(`  • ${s.name}: ${s.description || '远程设备能力'} | params=${clippedSchema}`);
    }
    sections.push(lines.join('\n'));
  }
  if (sections.length === 0) return '';
  const body: string = `\n当前在线设备能力规格（toolSpecs）：\n${sections.join('\n')}`;
  if (body.length <= maxChars) return body;
  return `${body.substring(0, Math.max(0, maxChars - 1))}…`;
};

export const normalizeDeviceCapabilitiesSnapshots = (
  raw: DeviceCapabilitiesWireSnapshot[] | RawDeviceCapabilitiesEnvelope | null | undefined,
): DeviceCapabilitiesSnapshot[] => {
  if (raw === null || raw === undefined) return [];
  let list: DeviceCapabilitiesWireSnapshot[] = [];
  if (Array.isArray(raw)) {
    list = raw;
  } else if (typeof raw === 'object') {
    const env: RawDeviceCapabilitiesEnvelope = raw as RawDeviceCapabilitiesEnvelope;
    if (Array.isArray(env.devices)) list = env.devices;
    else if (Array.isArray(env.items)) list = env.items;
  }
  const out: DeviceCapabilitiesSnapshot[] = [];
  for (let i: number = 0; i < list.length; i++) {
    const snap: DeviceCapabilitiesSnapshot | null = normalizeDeviceCapabilitiesSnapshot(list[i]);
    if (snap !== null) out.push(snap);
  }
  return out;
};

export const resolveDevicePresenceState = (
  dev: DeviceCapabilitiesSnapshot | null | undefined,
): DevicePresenceState => {
  if (dev === null || dev === undefined) return 'offline';
  if (dev.online !== false) return 'online';
  return dev.pushReachable === true ? 'standby' : 'offline';
};

export const devicePresenceLabel = (
  dev: DeviceCapabilitiesSnapshot | null | undefined,
): string => {
  const state: DevicePresenceState = resolveDevicePresenceState(dev);
  if (state === 'online') return '在线';
  if (state === 'standby') return '待机 · 推送可达';
  return '离线';
};

const devicePresenceRank = (state: DevicePresenceState): number => {
  if (state === 'online') return 0;
  if (state === 'standby') return 1;
  return 2;
};

export const sortOnlineDevicesByPresence = (
  devices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
): DeviceCapabilitiesSnapshot[] => {
  return devices.slice().sort((a: DeviceCapabilitiesSnapshot, b: DeviceCapabilitiesSnapshot): number => {
    const rankDiff: number = devicePresenceRank(resolveDevicePresenceState(a))
      - devicePresenceRank(resolveDevicePresenceState(b));
    if (rankDiff !== 0) return rankDiff;
    const aTime: number = a.lastSeenAtMs ?? 0;
    const bTime: number = b.lastSeenAtMs ?? 0;
    return bTime - aTime;
  });
};

export const upsertOnlineDevicePresence = (
  devices: ReadonlyArray<DeviceCapabilitiesSnapshot>,
  snapshot: DeviceCapabilitiesSnapshot,
): DeviceCapabilitiesSnapshot[] => {
  const next: DeviceCapabilitiesSnapshot[] = [];
  let replaced: boolean = false;
  for (let i: number = 0; i < devices.length; i++) {
    const existing: DeviceCapabilitiesSnapshot = devices[i];
    if (existing.deviceId === snapshot.deviceId) {
      next.push(snapshot);
      replaced = true;
    } else {
      next.push(existing);
    }
  }
  if (!replaced) next.push(snapshot);
  return sortOnlineDevicesByPresence(next);
};

// Count the serialized string so escaping quotes and controls cannot exceed the wire budget.
const clampJsonString = (text: string, maxBytes: number): string => {
  let lo: number = 0;
  let hi: number = text.length;
  while (lo < hi) {
    const mid: number = Math.ceil((lo + hi) / 2);
    if (utf8ByteLength(JSON.stringify(text.substring(0, mid))) <= maxBytes) lo = mid;
    else hi = mid - 1;
  }
  const last: number = text.charCodeAt(lo - 1);
  const next: number = text.charCodeAt(lo);
  if (last >= 0xd800 && last <= 0xdbff && next >= 0xdc00 && next <= 0xdfff) lo--;
  return text.substring(0, lo);
};

/**
 * 保证上报给 `/v2/devices/self/calls/{callId}/result` 的结果体 JSON 严格 ≤ 64 KB。
 */
export const clampDeviceToolResult = (
  result: JsonValue,
  maxBytes: number = DEVICE_TOOL_MAX_RESULT_BYTES,
): JsonValue => {
  const safeMax: number = Math.max(2, Math.floor(maxBytes));
  const serialized: string = JSON.stringify(result);
  const originalBytes: number = utf8ByteLength(serialized);
  if (originalBytes <= safeMax) {
    return result;
  }
  if (typeof result === 'string') {
    return clampJsonString(result, safeMax);
  }
  const fallback: JsonObject = {
    truncated: true,
    originalBytes,
    maxBytes: safeMax,
    preview: '',
  };
  const overhead: number = utf8ByteLength(JSON.stringify(fallback));
  if (overhead > safeMax) return '';
  fallback['preview'] = clampJsonString(serialized, Math.min(4096, safeMax - overhead + 2));
  return fallback;
};

export interface DeviceToolExecutionOutcome {
  status: DeviceToolCallStatus;
  result: JsonValue;
}

export interface DeviceToolExecutorPort {
  execute(tool: string, args: JsonObject, deadlineAt: number): Promise<DeviceToolExecutionOutcome>;
}

export interface DeviceToolMailboxTransport {
  putCapabilities(req: DeviceCapabilitiesRegisterRequest): Promise<void>;
  pollCalls(waitSeconds: number): Promise<DeviceCallPollItem[]>;
  cancelPoll?(): void;
  postCallResult(callId: string, payload: DeviceCallResultPayload): Promise<void>;
}

export interface DeviceToolMailboxRunnerOptions {
  transport: DeviceToolMailboxTransport;
  executor: DeviceToolExecutorPort;
  appVersion: string;
  getConsent: () => DeviceToolConsentState;
  waitSeconds?: number;
  backoffDelaysMs?: number[];
  now?: () => number;
  sleep?: (ms: number) => Promise<void>;
  onError?: (err: Error, consecutiveFailures: number) => void;
  onUnauthorized?: () => void;
  onUnsupported?: () => void;
}

const DEFAULT_BACKOFF_MS: number[] = [1000, 2000, 5000, 10000, 30000];
const MAX_HANDLED_CALL_IDS: number = 128;

interface StatusCodeLikeError {
  statusCode?: number;
  kind?: string;
}

interface PendingDeviceCallResult {
  callId: string;
  payload: DeviceCallResultPayload;
}

const extractHttpStatusCode = (err: Error): number => {
  const candidate: StatusCodeLikeError = err as StatusCodeLikeError;
  if (typeof candidate.statusCode === 'number' && Number.isFinite(candidate.statusCode)) {
    return candidate.statusCode;
  }
  if (candidate.kind === 'unauthorized') return 401;
  return 0;
};

export class DeviceToolMailboxRunner {
  private options: DeviceToolMailboxRunnerOptions;
  private running: boolean = false;
  private generation: number = 0;
  private activeLoop: Promise<void> | null = null;
  private capabilitiesRegistered: boolean = false;
  private capabilitiesTail: Promise<void> = Promise.resolve();
  private consecutiveFailures: number = 0;
  private handledCallIds: string[] = [];
  private pendingCalls: DeviceCallPollItem[] = [];
  private pendingResult: PendingDeviceCallResult | null = null;
  private wakeBackoff: (() => void) | null = null;

  constructor(options: DeviceToolMailboxRunnerOptions) {
    this.options = options;
  }

  isRunning(): boolean {
    return this.running;
  }

  private nowMs(): number {
    return this.options.now !== undefined ? this.options.now() : Date.now();
  }

  private sleepMs(ms: number): Promise<void> {
    if (this.options.sleep !== undefined) return this.options.sleep(ms);
    return new Promise<void>((resolve: () => void): void => {
      const timer = setTimeout((): void => {
        this.wakeBackoff = null;
        resolve();
      }, ms);
      this.wakeBackoff = (): void => {
        clearTimeout(timer);
        this.wakeBackoff = null;
        resolve();
      };
    });
  }

  private waitSeconds(): number {
    const raw: number = this.options.waitSeconds ?? DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS;
    if (!Number.isFinite(raw)) return DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS;
    return Math.max(0, Math.min(DEVICE_TOOL_MAX_POLL_WAIT_SECONDS, Math.floor(raw)));
  }

  private nextBackoffDelay(): number {
    const table: number[] = this.options.backoffDelaysMs !== undefined && this.options.backoffDelaysMs.length > 0
      ? this.options.backoffDelaysMs
      : DEFAULT_BACKOFF_MS;
    const idx: number = Math.min(table.length - 1, Math.max(0, this.consecutiveFailures - 1));
    return table[idx];
  }

  private rememberHandledCallId(callId: string): boolean {
    if (this.handledCallIds.indexOf(callId) >= 0) return false;
    this.handledCallIds.push(callId);
    if (this.handledCallIds.length > MAX_HANDLED_CALL_IDS) {
      this.handledCallIds = this.handledCallIds.slice(this.handledCallIds.length - MAX_HANDLED_CALL_IDS);
    }
    return true;
  }

  async syncCapabilities(): Promise<boolean> {
    const sync: Promise<void> = this.capabilitiesTail.then(async (): Promise<void> => {
      const req: DeviceCapabilitiesRegisterRequest = buildDeviceCapabilitiesRequest(
        this.options.appVersion,
        this.options.getConsent(),
      );
      await this.options.transport.putCapabilities(req);
      this.capabilitiesRegistered = true;
    });
    this.capabilitiesTail = sync.catch((): void => {});
    await sync;
    return true;
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    this.generation += 1;
    const gen: number = this.generation;
    this.consecutiveFailures = 0;
    const previous: Promise<void> = this.activeLoop ?? Promise.resolve();
    const loopPromise: Promise<void> = previous.then((): Promise<void> => this.runLoop(gen)).finally((): void => {
      if (this.activeLoop === loopPromise) {
        this.activeLoop = null;
      }
    });
    this.activeLoop = loopPromise;
  }

  stop(): void {
    this.running = false;
    this.generation += 1;
    this.pendingCalls = [];
    this.pendingResult = null;
    this.wakeBackoff?.();
    this.options.transport.cancelPoll?.();
  }

  async waitUntilStopped(): Promise<void> {
    if (this.activeLoop !== null) {
      await this.activeLoop;
    }
  }

  /**
   * 单次执行指定 call（也供单测直接调用验证鉴权、截断与耗时上报）。
   */
  async handleCall(item: DeviceCallPollItem): Promise<DeviceCallResultPayload | null> {
    const payload = await this.claimCall(item);
    if (payload !== null) await this.options.transport.postCallResult(item.callId, payload);
    return payload;
  }

  // SSE, recovery and long polling share one runner per pairing. Until the frozen
  // platform list admits Harmony, we cannot advertise v1 or execute a v1 redelivery.
  private async claimCall(item: DeviceCallPollItem): Promise<DeviceCallResultPayload | null> {
    if (!this.rememberHandledCallId(item.callId)) return null;
    if (item.invocationId !== undefined || item.requesterDeviceId !== undefined) {
      const error = item.requesterDeviceId?.trim() ? 'invocation_unknown' : 'requester_required';
      return { status: 'denied', result: { error }, durationMs: 0 };
    }
    const payload = await this.executeCall(item);
    if (payload.status === 'ok' && !isDeviceToolConsentGranted(item.tool, this.options.getConsent())) {
      return { status: 'denied', result: { error: 'consent_not_granted' }, durationMs: payload.durationMs };
    }
    return payload;
  }

  private async executeCall(item: DeviceCallPollItem): Promise<DeviceCallResultPayload> {
    const startedAt: number = this.nowMs();
    const consent: DeviceToolConsentState = this.options.getConsent();
    const requiredConsent: DeviceToolConsentKey | null = requiredConsentForDeviceTool(item.tool);

    let outcome: DeviceToolExecutionOutcome;
    if (requiredConsent === null) {
      outcome = {
        status: 'unsupported',
        result: { error: `unsupported_tool:${item.tool}` },
      };
    } else if (!isDeviceToolConsentGranted(item.tool, consent)) {
      outcome = {
        status: 'denied',
        result: { error: 'consent_not_granted', requiredConsent },
      };
    } else if (item.deadlineAt > 0 && startedAt >= item.deadlineAt) {
      outcome = {
        status: 'error',
        result: { error: 'deadline_exceeded' },
      };
    } else {
      try {
        outcome = await this.options.executor.execute(item.tool, item.args, item.deadlineAt);
      } catch (e) {
        const msg: string = e instanceof Error ? e.message : String(e);
        outcome = {
          status: 'error',
          result: { error: msg },
        };
      }
    }

    const durationMs: number = Math.max(0, Math.floor(this.nowMs() - startedAt));
    const payload: DeviceCallResultPayload = {
      status: outcome.status,
      result: null,
      durationMs,
    };
    const envelopeBytes: number = utf8ByteLength(JSON.stringify(payload)) - 4;
    payload.result = clampDeviceToolResult(outcome.result, DEVICE_TOOL_MAX_RESULT_BYTES - envelopeBytes);
    return payload;
  }

  async pollOnce(gen?: number): Promise<number> {
    const current = (): boolean => gen === undefined || (this.running && this.generation === gen);
    if (!this.capabilitiesRegistered) {
      await this.syncCapabilities();
    }
    if (!current()) return 0;
    if (this.pendingResult === null && this.pendingCalls.length === 0) {
      const items: DeviceCallPollItem[] = await this.options.transport.pollCalls(this.waitSeconds());
      if (!current()) return 0;
      this.pendingCalls = items;
    }
    let handled: number = 0;
    while (current()) {
      if (this.pendingResult === null) {
        const item: DeviceCallPollItem | undefined = this.pendingCalls.shift();
        if (item === undefined) break;
        const payload = await this.claimCall(item);
        if (payload === null) continue;
        if (!current()) break;
        this.pendingResult = { callId: item.callId, payload };
      }
      try {
        await this.options.transport.postCallResult(this.pendingResult.callId, this.pendingResult.payload);
        handled += 1;
      } catch (e) {
        const status: number = extractHttpStatusCode(e as Error);
        // The server already delivered the batch. Keep transient results for retry and skip terminal calls.
        if (status !== 400 && status !== 404 && status !== 409 && status !== 410) throw e;
      }
      this.pendingResult = null;
    }
    return handled;
  }

  private async runLoop(gen: number): Promise<void> {
    while (this.running && this.generation === gen) {
      try {
        await this.pollOnce(gen);
        this.consecutiveFailures = 0;
      } catch (e) {
        if (!this.running || this.generation !== gen) break;
        const err: Error = e instanceof Error ? e : new Error(String(e));
        const status: number = extractHttpStatusCode(err);
        if (status === 401) {
          this.running = false;
          this.options.onUnauthorized?.();
          break;
        }
        if (status === 404) {
          // 老版服务端不支持 device-tool/1：停止轮询，避免刷 404
          this.running = false;
          this.options.onUnsupported?.();
          break;
        }
        this.consecutiveFailures += 1;
        this.options.onError?.(err, this.consecutiveFailures);
        await this.sleepMs(this.nextBackoffDelay());
      }
    }
  }
}
