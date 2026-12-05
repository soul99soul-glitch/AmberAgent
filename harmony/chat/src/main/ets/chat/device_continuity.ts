// device_continuity.ts — Plan A Phase 1 设备级实时事件长轮询与被动活跃会话快照协议（纯逻辑，零 SDK 依赖）
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构。

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage } from './message.ts';
import { toText } from './message.ts';
import type { RemoteGatewaySlot } from './gateway_slots.ts';
import type {
  BuildContinuityPacketOptions,
  ConversationHandoffItem,
  HandoffContinuityPacket,
  HandoffRecentMessage,
  RawHandoffContinuityPacket,
  RawHandoffRecentMessage,
} from './conversation_handoff.ts';
import {
  buildHandoffContinuityPacket,
  normalizeHandoffContinuityPacket,
  normalizeHandoffRecentMessages,
  serializeHandoffContinuityPacket,
} from './conversation_handoff.ts';

export const DEVICE_EVENTS_DEFAULT_WAIT_SECONDS: number = 25;
export const DEVICE_EVENTS_MAX_WAIT_SECONDS: number = 25;
export const DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES: number = 6;
export const DEVICE_CHECKPOINT_TTL_MS: number = 30 * 60 * 1000;
export const DEVICE_CHECKPOINT_FRESH_WINDOW_MS: number = 3 * 60 * 1000;

export type DeviceEventType =
  | 'handoff.created'
  | 'handoff.checkpoint'
  | 'relay.created'
  | 'approval.pending'
  | 'approval.resolved'
  | 'proactive.whisper'
  | string;

export interface DeviceEvent {
  seq: number;
  type: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  entityId?: string;
  createdAtMs: number;
  payload?: JsonObject;
}

export interface RawDeviceEvent {
  seq?: number;
  type?: string;
  sourceDeviceId?: string;
  sourceDeviceName?: string;
  sourcePlatform?: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  entityId?: string;
  createdAtMs?: number;
  payload?: JsonObject;
}

export interface DeviceEventsResponse {
  events: DeviceEvent[];
  latestSeq: number;
  serverTimeMs: number;
}

export interface RawDeviceEventsResponse {
  events?: RawDeviceEvent[];
  latestSeq?: number;
  serverTimeMs?: number;
}

export interface DeviceSessionCheckpoint {
  deviceId: string;
  deviceName: string;
  platform: string;
  conversationId?: string;
  title?: string;
  summary: string;
  recentMessages: HandoffRecentMessage[];
  continuity?: HandoffContinuityPacket;
  updatedAtMs: number;
  expiresAtMs: number;
  slot?: RemoteGatewaySlot;
  gatewayId?: string;
  pairedDeviceId?: string;
  localExpiresAtMs?: number;
}

export interface RawDeviceSessionCheckpoint {
  deviceId?: string;
  deviceName?: string;
  platform?: string;
  conversationId?: string;
  title?: string;
  summary?: string;
  recentMessages?: RawHandoffRecentMessage[];
  continuity?: RawHandoffContinuityPacket;
  updatedAtMs?: number;
  expiresAtMs?: number;
}

export interface DeviceSessionCheckpointUpsertRequest {
  conversationId?: string;
  title?: string;
  summary: string;
  recentMessages: HandoffRecentMessage[];
  continuity?: HandoffContinuityPacket;
}

export interface DeviceCheckpointsResponse {
  checkpoints: DeviceSessionCheckpoint[];
  serverTimeMs: number;
}

export interface RawDeviceCheckpointsResponse {
  checkpoints?: RawDeviceSessionCheckpoint[];
  serverTimeMs?: number;
}

export interface ContinuityLocalAttachment {
  name: string;
  mimeType: string;
  localPath: string;
}

export interface PendingConversationContinuity {
  continuityId: string;
  conversationId: string;
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  topicTitle: string;
  summary: string;
  pendingTask?: string;
  recentMessages: HandoffRecentMessage[];
  continuity?: HandoffContinuityPacket;
  localAttachments: ContinuityLocalAttachment[];
  acceptedAtMs: number;
  autoGreeted: boolean;
  // 旧版本 KV 字段兜底，不再用于控制注入
  injectedText?: string;
  createdAtMs?: number;
}

export const makeHandoffContinuityId = (handoffId: string): string =>
  `handoff:${handoffId.trim()}`;

export const makeCheckpointContinuityId = (
  deviceId: string,
  conversationId: string | undefined,
  updatedAtMs: number,
): string =>
  `checkpoint:${deviceId.trim()}:${(conversationId ?? '').trim()}:${Math.max(0, Math.floor(updatedAtMs))}`;

export const buildHandoffAutoGreetPrompt = (sourceDeviceName: string): string => {
  const cleanName: string = sourceDeviceName.trim() || '另一台设备';
  return `[internal:handoff_open] 用户刚把这段对话从 ${cleanName} 接力到这里。请结合 <cross-device-continuity> 中的背景，用你平时的人设和语气简短自然地接一句话（2–4 句）：说明你已经知道刚才聊到哪里，并给出清晰的下一步建议或待确认项。不要出现「已接收接力」「已载入上下文」等系统提示语。`;
};

export interface RawPendingConversationContinuity {
  continuityId?: string;
  conversationId?: string;
  sourceDeviceId?: string;
  sourceDeviceName?: string;
  sourcePlatform?: string;
  topicTitle?: string;
  summary?: string;
  pendingTask?: string;
  recentMessages?: RawHandoffRecentMessage[];
  continuity?: RawHandoffContinuityPacket;
  localAttachments?: ContinuityLocalAttachment[];
  acceptedAtMs?: number;
  createdAtMs?: number;
  autoGreeted?: boolean;
  injectedText?: string;
}

export const normalizePendingConversationContinuity = (
  raw: RawPendingConversationContinuity | null | undefined,
  expectedConversationId: string,
): PendingConversationContinuity | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const convId: string = typeof raw.conversationId === 'string' ? raw.conversationId.trim() : '';
  if (convId.length === 0 || convId !== expectedConversationId.trim()) return null;
  const sourceDeviceName: string = typeof raw.sourceDeviceName === 'string' && raw.sourceDeviceName.trim().length > 0
    ? raw.sourceDeviceName.trim() : '其他设备';
  const summary: string = typeof raw.summary === 'string' ? raw.summary.trim() : '';
  const injectedText: string | undefined = typeof raw.injectedText === 'string' && raw.injectedText.trim().length > 0
    ? raw.injectedText : undefined;
  const continuity: HandoffContinuityPacket | undefined = normalizeHandoffContinuityPacket(raw.continuity);
  if (summary.length === 0 && continuity === undefined && injectedText === undefined) return null;
  const acceptedAtMs: number = typeof raw.acceptedAtMs === 'number' && Number.isFinite(raw.acceptedAtMs) && raw.acceptedAtMs > 0
    ? Math.floor(raw.acceptedAtMs)
    : (typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs) && raw.createdAtMs > 0
      ? Math.floor(raw.createdAtMs) : Date.now());
  const rawId: string = typeof raw.continuityId === 'string' ? raw.continuityId.trim() : '';
  const continuityId: string = rawId.length > 0 ? rawId : `legacy:${convId}:${acceptedAtMs}`;
  const localAttachments: ContinuityLocalAttachment[] = [];
  if (Array.isArray(raw.localAttachments)) {
    for (let i: number = 0; i < raw.localAttachments.length; i++) {
      const a: ContinuityLocalAttachment = raw.localAttachments[i];
      if (a === null || a === undefined || typeof a !== 'object') continue;
      const localPath: string = typeof a.localPath === 'string' ? a.localPath.trim() : '';
      if (localPath.length === 0) continue;
      localAttachments.push({
        name: typeof a.name === 'string' && a.name.trim().length > 0 ? a.name.trim() : '附件',
        mimeType: typeof a.mimeType === 'string' && a.mimeType.trim().length > 0 ? a.mimeType.trim() : 'application/octet-stream',
        localPath,
      });
    }
  }
  const rec: PendingConversationContinuity = {
    continuityId,
    conversationId: convId,
    sourceDeviceId: typeof raw.sourceDeviceId === 'string' ? raw.sourceDeviceId.trim() : '',
    sourceDeviceName,
    sourcePlatform: typeof raw.sourcePlatform === 'string' && raw.sourcePlatform.trim().length > 0
      ? raw.sourcePlatform.trim().toLowerCase() : 'unknown',
    topicTitle: typeof raw.topicTitle === 'string' && raw.topicTitle.trim().length > 0
      ? raw.topicTitle.trim() : (continuity?.topicTitle ?? ''),
    summary,
    recentMessages: normalizeHandoffRecentMessages(raw.recentMessages),
    localAttachments,
    acceptedAtMs,
    autoGreeted: raw.autoGreeted === true,
  };
  const pendingTask: string | undefined = trimOptional(raw.pendingTask);
  if (pendingTask !== undefined) rec.pendingTask = pendingTask;
  if (continuity !== undefined) rec.continuity = continuity;
  if (injectedText !== undefined) rec.injectedText = injectedText;
  return rec;
};

const trimOptional = (raw: string | undefined): string | undefined => {
  if (typeof raw !== 'string') return undefined;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
};

const clipText = (raw: string, maxChars: number): string => {
  const clean: string = raw.trim();
  if (clean.length <= maxChars) return clean;
  const end: number = maxChars - 1;
  const lastUnit: number = clean.charCodeAt(end - 1);
  return `${clean.substring(0, lastUnit >= 0xd800 && lastUnit <= 0xdbff ? end - 1 : end).trimEnd()}…`;
};

export const normalizeDeviceEvent = (raw: RawDeviceEvent | null | undefined): DeviceEvent | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const seq: number = typeof raw.seq === 'number' && Number.isFinite(raw.seq) && raw.seq >= 0
    ? Math.floor(raw.seq) : -1;
  const type: string = typeof raw.type === 'string' ? raw.type.trim() : '';
  if (seq < 0 || type.length === 0) return null;
  const createdAtMs: number = typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs) && raw.createdAtMs >= 0
    ? Math.floor(raw.createdAtMs) : 0;
  const ev: DeviceEvent = {
    seq,
    type,
    sourceDeviceId: typeof raw.sourceDeviceId === 'string' ? raw.sourceDeviceId.trim() : '',
    sourceDeviceName: typeof raw.sourceDeviceName === 'string' && raw.sourceDeviceName.trim().length > 0
      ? raw.sourceDeviceName.trim() : '其他设备',
    sourcePlatform: typeof raw.sourcePlatform === 'string' && raw.sourcePlatform.trim().length > 0
      ? raw.sourcePlatform.trim().toLowerCase() : 'unknown',
    createdAtMs,
  };
  const targetDeviceId: string | undefined = trimOptional(raw.targetDeviceId);
  if (targetDeviceId !== undefined) ev.targetDeviceId = targetDeviceId;
  const targetPlatform: string | undefined = trimOptional(raw.targetPlatform);
  if (targetPlatform !== undefined) ev.targetPlatform = targetPlatform.toLowerCase();
  const entityId: string | undefined = trimOptional(raw.entityId);
  if (entityId !== undefined) ev.entityId = entityId;
  if (raw.payload !== undefined && raw.payload !== null && typeof raw.payload === 'object' && !Array.isArray(raw.payload)) {
    ev.payload = raw.payload;
  }
  return ev;
};

export const normalizeDeviceEventsResponse = (
  raw: RawDeviceEventsResponse | null | undefined,
): DeviceEventsResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { events: [], latestSeq: 0, serverTimeMs: 0 };
  }
  const events: DeviceEvent[] = [];
  let maxSeq: number = 0;
  if (Array.isArray(raw.events)) {
    for (let i: number = 0; i < raw.events.length; i++) {
      const ev: DeviceEvent | null = normalizeDeviceEvent(raw.events[i]);
      if (ev !== null) {
        events.push(ev);
        if (ev.seq > maxSeq) maxSeq = ev.seq;
      }
    }
  }
  const latestSeq: number = typeof raw.latestSeq === 'number' && Number.isFinite(raw.latestSeq) && raw.latestSeq >= 0
    ? Math.max(Math.floor(raw.latestSeq), maxSeq) : maxSeq;
  const serverTimeMs: number = typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs >= 0
    ? Math.floor(raw.serverTimeMs) : 0;
  return { events, latestSeq, serverTimeMs };
};

export const normalizeDeviceSessionCheckpoint = (
  raw: RawDeviceSessionCheckpoint | null | undefined,
  slot?: RemoteGatewaySlot,
): DeviceSessionCheckpoint | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const deviceId: string = typeof raw.deviceId === 'string' ? raw.deviceId.trim() : '';
  const summary: string = typeof raw.summary === 'string' ? clipText(raw.summary, 800) : '';
  if (deviceId.length === 0 || summary.length === 0) return null;
  const recentAll: HandoffRecentMessage[] = normalizeHandoffRecentMessages(raw.recentMessages);
  const recentMessages: HandoffRecentMessage[] = recentAll.length > DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES
    ? recentAll.slice(recentAll.length - DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES)
    : recentAll;
  const updatedAtMs: number = typeof raw.updatedAtMs === 'number' && Number.isFinite(raw.updatedAtMs) && raw.updatedAtMs >= 0
    ? Math.floor(raw.updatedAtMs) : 0;
  const expiresAtMs: number = typeof raw.expiresAtMs === 'number' && Number.isFinite(raw.expiresAtMs) && raw.expiresAtMs > 0
    ? Math.floor(raw.expiresAtMs)
    : (updatedAtMs > 0 ? updatedAtMs + DEVICE_CHECKPOINT_TTL_MS : Date.now() + DEVICE_CHECKPOINT_TTL_MS);

  const cp: DeviceSessionCheckpoint = {
    deviceId,
    deviceName: typeof raw.deviceName === 'string' && raw.deviceName.trim().length > 0
      ? raw.deviceName.trim() : '其他设备',
    platform: typeof raw.platform === 'string' && raw.platform.trim().length > 0
      ? raw.platform.trim().toLowerCase() : 'unknown',
    summary,
    recentMessages,
    updatedAtMs,
    expiresAtMs,
  };
  const convId: string | undefined = trimOptional(raw.conversationId);
  if (convId !== undefined) cp.conversationId = convId;
  const title: string | undefined = trimOptional(raw.title);
  if (title !== undefined) cp.title = clipText(title, 160);
  const continuity: HandoffContinuityPacket | undefined = normalizeHandoffContinuityPacket(raw.continuity);
  if (continuity !== undefined) cp.continuity = continuity;
  if (slot !== undefined) cp.slot = slot;
  return cp;
};

export const normalizeDeviceCheckpointsResponse = (
  raw: RawDeviceCheckpointsResponse | null | undefined,
  slot?: RemoteGatewaySlot,
): DeviceCheckpointsResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { checkpoints: [], serverTimeMs: 0 };
  }
  const checkpoints: DeviceSessionCheckpoint[] = [];
  if (Array.isArray(raw.checkpoints)) {
    for (let i: number = 0; i < raw.checkpoints.length; i++) {
      const cp: DeviceSessionCheckpoint | null = normalizeDeviceSessionCheckpoint(raw.checkpoints[i], slot);
      if (cp !== null) checkpoints.push(cp);
    }
  }
  const serverTimeMs: number = typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs >= 0
    ? Math.floor(raw.serverTimeMs) : 0;
  return { checkpoints, serverTimeMs };
};

export const buildDeviceSessionCheckpointRequest = (
  conversationId: string,
  title: string,
  messages: UIMessage[],
  opts?: BuildContinuityPacketOptions,
): DeviceSessionCheckpointUpsertRequest | null => {
  const recent: HandoffRecentMessage[] = [];
  for (let i: number = 0; i < messages.length; i++) {
    const m: UIMessage = messages[i];
    if (m.role !== 'user' && m.role !== 'assistant') continue;
    const text: string = clipText(toText(m), 1000);
    if (text.length === 0) continue;
    recent.push({ role: m.role, text });
  }
  if (recent.length === 0) return null;
  const tail: HandoffRecentMessage[] = recent.length > DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES
    ? recent.slice(recent.length - DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES)
    : recent;
  const cleanTitle: string = clipText(title, 160) || '当前对话';
  const packetOpts: BuildContinuityPacketOptions = {
    mode: 'passive_checkpoint',
    topicTitle: opts?.topicTitle ?? cleanTitle,
    pendingTask: opts?.pendingTask,
    workingMemories: opts?.workingMemories,
    openLoops: opts?.openLoops,
    memoryRev: opts?.memoryRev,
    soulRev: opts?.soulRev,
    activeTaskStatus: opts?.activeTaskStatus ?? 'idle',
    activeTaskLabel: opts?.activeTaskLabel,
    attachmentsByMessageId: opts?.attachmentsByMessageId,
  };
  const continuity: HandoffContinuityPacket = buildHandoffContinuityPacket(messages, packetOpts);
  const req: DeviceSessionCheckpointUpsertRequest = {
    title: cleanTitle,
    summary: clipText(continuity.whatJustHappened || cleanTitle, 600),
    recentMessages: tail,
    continuity,
  };
  const cleanConvId: string = conversationId.trim();
  if (cleanConvId.length > 0) req.conversationId = cleanConvId;
  return req;
};

export const serializeDeviceSessionCheckpointRequest = (
  req: DeviceSessionCheckpointUpsertRequest,
): string => {
  const msgRows: JsonValue[] = [];
  const cap: number = Math.min(req.recentMessages.length, DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES);
  const startIdx: number = Math.max(0, req.recentMessages.length - cap);
  for (let i: number = startIdx; i < req.recentMessages.length; i++) {
    const m: HandoffRecentMessage = req.recentMessages[i];
    msgRows.push({ role: m.role, text: clipText(m.text, 1000) });
  }
  const obj: JsonObject = {
    summary: clipText(req.summary, 800),
    recentMessages: msgRows,
  };
  if (req.conversationId !== undefined && req.conversationId.trim().length > 0) {
    obj['conversationId'] = req.conversationId.trim();
  }
  if (req.title !== undefined && req.title.trim().length > 0) {
    obj['title'] = clipText(req.title, 160);
  }
  if (req.continuity !== undefined) {
    obj['continuity'] = serializeHandoffContinuityPacket(req.continuity);
  }
  return JSON.stringify(obj);
};

export const deviceCheckpointFreshUntil = (
  cp: DeviceSessionCheckpoint,
  freshWindowMs: number = DEVICE_CHECKPOINT_FRESH_WINDOW_MS,
): number => {
  const expiry: number = cp.localExpiresAtMs ?? cp.expiresAtMs;
  if (cp.updatedAtMs <= 0) return expiry;
  const localUpdatedAt: number = cp.updatedAtMs + expiry - cp.expiresAtMs;
  return Math.min(expiry, localUpdatedAt + freshWindowMs);
};

export const pickLatestFreshCheckpoint = (
  checkpoints: ReadonlyArray<DeviceSessionCheckpoint>,
  selfDeviceIds: ReadonlyArray<string>,
  nowMs: number,
  dismissedKeys: ReadonlySet<string>,
  freshWindowMs: number = DEVICE_CHECKPOINT_FRESH_WINDOW_MS,
): DeviceSessionCheckpoint | null => {
  let latest: DeviceSessionCheckpoint | null = null;
  for (let i: number = 0; i < checkpoints.length; i++) {
    const cp: DeviceSessionCheckpoint = checkpoints[i];
    if (selfDeviceIds.indexOf(cp.deviceId) >= 0) continue;
    const key: string = `cp:${cp.deviceId}:${cp.updatedAtMs}`;
    if (dismissedKeys.has(key)) continue;
    if (nowMs >= deviceCheckpointFreshUntil(cp, freshWindowMs)) continue;
    if (latest === null || cp.updatedAtMs > latest.updatedAtMs) {
      latest = cp;
    }
  }
  return latest;
};

export const checkpointToConversationHandoffItem = (
  cp: DeviceSessionCheckpoint,
): ConversationHandoffItem => {
  const item: ConversationHandoffItem = {
    id: `checkpoint-${cp.deviceId}-${cp.updatedAtMs}`,
    kind: 'continue',
    host: 'cloud',
    title: cp.title ?? cp.continuity?.topicTitle ?? `${cp.deviceName} 的最近对话`,
    summary: cp.summary,
    messages: cp.recentMessages.slice(),
    recentMessages: cp.recentMessages.slice(),
    sourceDeviceId: cp.deviceId,
    sourceDeviceName: cp.deviceName,
    sourcePlatform: cp.platform,
    createdAtMs: cp.updatedAtMs,
    expiresAtMs: cp.expiresAtMs,
  };
  if (cp.conversationId !== undefined) {
    item.sourceConversationId = cp.conversationId;
    item.conversationId = cp.conversationId;
  }
  if (cp.continuity !== undefined) {
    item.continuity = cp.continuity;
    if (cp.continuity.openLoops.length > 0) {
      item.pendingTask = cp.continuity.openLoops[0];
    }
  }
  if (cp.slot !== undefined) item.slot = cp.slot;
  if (cp.gatewayId !== undefined) item.gatewayId = cp.gatewayId;
  if (cp.pairedDeviceId !== undefined) item.pairedDeviceId = cp.pairedDeviceId;
  if (cp.localExpiresAtMs !== undefined) item.localExpiresAtMs = cp.localExpiresAtMs;
  return item;
};
