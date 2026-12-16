// cloud_dialogue_contract.ts — Dialogue Event Contract v1 (HarmonyOS)
// 严格遵循 ArkTS V1 / strict mode 规范：无 any、无对象展开未知字段、API 12 兼容。

import type { JsonObject } from '@amber/deepread-domain';
import { utf8ByteLength } from './memory_sync.ts';
import type {
  MessageOriginRef, MessageReactionActor, MessageReplyTo, UIMessage,
} from './message.ts';

export type CloudExecutionTarget = 'local' | 'cloud' | 'mac';

export const CLOUD_DIALOGUE_VERSION_HEADER: string = 'X-Amber-Dialogue-Version';
export const CLOUD_DIALOGUE_CONTRACT_VERSION: string = '1';
export const CLOUD_DIALOGUE_FEATURES_HEADER: string = 'X-Amber-Dialogue-Features';
export const CLOUD_DIALOGUE_FEATURE_REPLY_REF: string = 'reply-ref-v1';
export const CLOUD_DIALOGUE_FEATURE_REACTION: string = 'reaction-v1';
export const CLOUD_DIALOGUE_FEATURE_ATTACHMENTS: string = 'attachments-v1';
export const CLOUD_DIALOGUE_DEFAULT_FEATURES: string =
  `${CLOUD_DIALOGUE_FEATURE_REPLY_REF},${CLOUD_DIALOGUE_FEATURE_REACTION},${CLOUD_DIALOGUE_FEATURE_ATTACHMENTS}`;
export const CLOUD_LOCAL_APPROVAL_NOTICE: string = '此高危操作请在 Mac 上批准';
export const CLOUD_DIALOGUE_CARD_METADATA_KEY: string = 'cloudDialogueCard';
export const PROACTIVE_SIGNAL_METADATA_KEY: string = 'proactiveSignalId';

export const AMBER_RELAY_MAX_BYTES: number = 8 * 1024 * 1024;
export const AMBER_RELAY_DEFAULT_TTL_SECONDS: number = 900;
export const AMBER_RELAY_MAX_TTL_SECONDS: number = 3600;
export const MAX_DIALOGUE_ATTACHMENTS: number = 6;

export interface CloudDialogueFeatureSupport {
  negotiated: boolean;
  replyRef: boolean;
  reaction: boolean;
  attachments?: boolean;
  raw: string[];
}

export interface CloudDialogueAttachmentInput {
  relayId?: string;
  mimeType: string;
  filename?: string;
  dataBase64?: string;
  caption?: string;
}

export type AmberRelayItemKind = 'clipboard' | 'image' | 'file' | 'video' | 'audio';
export type AmberRelayTargetPlatform = 'ios' | 'macos' | 'android' | 'harmony';

export interface AmberRelayCreateRequest {
  kind: AmberRelayItemKind;
  targetDeviceId?: string;
  targetPlatform?: AmberRelayTargetPlatform;
  mimeType: string;
  filename?: string;
  text?: string;
  dataBase64?: string;
  ttlSeconds?: number;
}

export interface AmberRelayItemMeta {
  id: string;
  kind: AmberRelayItemKind;
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  mimeType: string;
  filename?: string;
  byteSize: number;
  textPreview?: string;
  createdAtMs: number;
  expiresAtMs: number;
}

export interface AmberRelayListResponse {
  items: AmberRelayItemMeta[];
  serverTimeMs: number;
}

export interface AmberRelayItemDetail extends AmberRelayItemMeta {
  text?: string;
  dataBase64?: string;
}

export interface AmberRelayDeleteResponse {
  deleted: boolean;
  id: string;
}

export interface CloudDialogueReplyRefInput {
  conversationId: string;
  originLedgerId: string;
  eventId: string;
}

export interface CloudDialogueReactionRequest {
  conversationId: string;
  originLedgerId: string;
  requestId: string;
  baseSeq: number;
  emoji: string | null;
}

export interface CloudDialogueReactionResult {
  eventId: string;
  conversationId: string;
  originLedgerId: string;
  actor: MessageReactionActor;
  emoji: string | null;
  seq: number;
  updatedAtMs?: number;
  replayed?: boolean;
  unchanged?: boolean;
  conflict?: boolean;
}

export type CloudDialogueInputState = 'received' | 'consumed' | 'cancelled';

export type CloudDialogueKnownEventKind =
  | 'user_message'
  | 'followup'
  | 'stop_too_late'
  | 'stop_requested'
  | 'assistant_reply'
  | 'proactive_message'
  | 'message_reaction'
  | 'input_consumed'
  | 'input_cancelled'
  | 'process_event'
  | 'task_result'
  | 'approval_required'
  | 'approval_resolved';

export type CloudDialogueEventKind = CloudDialogueKnownEventKind | string;

export type CloudDialogueEventRole = 'user' | 'assistant' | 'system';

export type CloudDialogueRiskLevel = 'L1' | 'L2' | 'L3';

export interface CloudDialogueSourceRefInput {
  path?: string | null;
  filePath?: string | null;
  ref?: string | null;
  uri?: string | null;
  label?: string | null;
  title?: string | null;
  line?: number | null;
  lineStart?: number | null;
  lineEnd?: number | null;
}

export type CloudDialogueSourceRefEntry = string | CloudDialogueSourceRefInput;

export interface CloudDialogueSourceChip {
  path: string;
  label: string;
  lineRange?: string;
}

export interface CloudDialogueProactiveMeta {
  signalId?: string | null;
  title?: string | null;
  category?: string | null;
  topicKey?: string | null;
  checkPrompt?: string | null;
  sourceLabel?: string | null;
  expiresAtMs?: number | null;
}

export interface CloudDialogueApprovalPayload {
  approvalId?: string | null;
  toolCallId?: string | null;
  sessionKey?: string | null;
  tool?: string | null;
  riskLevel?: string | null;
  targetDevice?: string | null;
  targetSummary?: string | null;
  diffPreview?: string | null;
  requiresLocalApproval?: boolean | null;
  highRisk?: boolean | null;
  sourceRefs?: CloudDialogueSourceRefEntry[] | null;
  sourcePaths?: string[] | null;
}

export interface CloudDialogueReceipt {
  eventId: string;
  requestId: string;
  topicId?: string | null;
  workItemIds: string[];
  state: CloudDialogueInputState;
  replayed: boolean;
  // Contract v1 optional fields
  conversationId?: string | null;
  originLedgerId?: string | null;
  ledgerId?: string | null;
  replyTo?: MessageReplyTo | null;
  supportedFeatures?: CloudDialogueFeatureSupport;
  causedByInputId?: string | null;
  causedByRequestId?: string | null;
  parentRunId?: string | null;
  executorKind?: string | null;
  executorId?: string | null;
  epoch?: number | null;
  outcomeUnknown?: boolean | null;
  stopTooLate?: boolean | null;
  stop_too_late?: boolean | null;
  outcome?: string | null;
  code?: string | null;
  reason?: string | null;
}

export interface CloudDialogueAttachmentMeta {
  relayId?: string;
  mimeType: string;
  filename?: string;
  byteSize?: number;
}

export interface CloudDialogueEvent {
  seq: number;
  id: string;
  kind: CloudDialogueEventKind;
  role: CloudDialogueEventRole;
  text: string;
  attachments?: CloudDialogueAttachmentMeta[] | null;
  topicId?: string | null;
  workItemId?: string | null;
  outcome?: string | null;
  // Contract v1 optional causal / runtime fields
  conversationId?: string | null;
  originLedgerId?: string | null;
  ledgerId?: string | null;
  replyTo?: MessageReplyTo | null;
  proactiveSignalId?: string | null;
  signalId?: string | null;
  proactive?: CloudDialogueProactiveMeta | null;
  // M3 message_reaction payload (nested target or flat fields)
  target?: MessageOriginRef | null;
  targetConversationId?: string | null;
  targetOriginLedgerId?: string | null;
  targetEventId?: string | null;
  actor?: MessageReactionActor | string | null;
  emoji?: string | null;
  createdAtMs?: number | null;
  updatedAtMs?: number | null;
  causedByInputId?: string | null;
  causedByRequestId?: string | null;
  parentRunId?: string | null;
  executorKind?: string | null;
  executorId?: string | null;
  epoch?: number | null;
  outcomeUnknown?: boolean | null;
  stopTooLate?: boolean | null;
  stop_too_late?: boolean | null;
  code?: string | null;
  reason?: string | null;
  // Contract v1 source & structured diff / approval fields
  sourceRefs?: CloudDialogueSourceRefEntry[] | null;
  sourcePaths?: string[] | null;
  approvalId?: string | null;
  toolCallId?: string | null;
  sessionKey?: string | null;
  tool?: string | null;
  riskLevel?: string | null;
  targetDevice?: string | null;
  targetSummary?: string | null;
  diffPreview?: string | null;
  requiresLocalApproval?: boolean | null;
  highRisk?: boolean | null;
  approval?: CloudDialogueApprovalPayload | null;
}

export interface CloudDialogueEventsPage {
  items: CloudDialogueEvent[];
  nextCursor: number;
  // C-SOUL-V1: 轮询顺带返回最新 soulRevision
  soulRevision?: number;
  // C-MEM-V1: 轮询顺带返回最新 memoryRev（默认 0，兼容老服务端）
  memoryRev?: number;
  conversationId?: string | null;
  epoch?: number | null;
  supportedFeatures?: CloudDialogueFeatureSupport;
}

export type CloudDialogueCardKind = 'diff' | 'approval';
export type CloudDialogueCardStatus = 'pending' | 'approved' | 'rejected' | 'revision_requested' | 'readonly';

export interface CloudDialogueCardModel {
  cardId: string;
  cardKind: CloudDialogueCardKind;
  workItemId: string;
  topicId: string;
  conversationId: string;
  title: string;
  bodyText: string;
  targetDevice: string;
  targetSummary: string;
  riskLevel: CloudDialogueRiskLevel | null;
  sourceChips: CloudDialogueSourceChip[];
  diffPreview: string;
  requiresLocalApproval: boolean;
  remoteBlockedBy403?: boolean;
  remoteApprovalBlockedReason: string;
  approvalId: string;
  toolCallId: string;
  sessionKey: string;
  status: CloudDialogueCardStatus;
  epoch?: number;
  executorKind?: string;
  executorId?: string;
  parentRunId?: string;
  createdAt: number;
}

const KNOWN_KINDS: ReadonlyArray<string> = [
  'user_message',
  'followup',
  'stop_too_late',
  'stop_requested',
  'assistant_reply',
  'proactive_message',
  'message_reaction',
  'input_consumed',
  'input_cancelled',
  'process_event',
  'task_result',
  'approval_required',
  'approval_resolved',
];

export const isKnownCloudDialogueEventKind = (kind: string): boolean => {
  return KNOWN_KINDS.indexOf(kind) >= 0;
};

export const buildCloudDialogueHeaders = (
  extra?: Record<string, string>,
  includeFeatures: boolean = true,
): Record<string, string> => {
  const headers: Record<string, string> = {};
  if (extra !== undefined) {
    const keys: string[] = Object.keys(extra);
    for (const k of keys) {
      headers[k] = extra[k];
    }
  }
  headers[CLOUD_DIALOGUE_VERSION_HEADER] = CLOUD_DIALOGUE_CONTRACT_VERSION;
  if (includeFeatures && headers[CLOUD_DIALOGUE_FEATURES_HEADER] === undefined) {
    headers[CLOUD_DIALOGUE_FEATURES_HEADER] = CLOUD_DIALOGUE_DEFAULT_FEATURES;
  }
  return headers;
};

export const parseNegotiatedDialogueFeatures = (
  headerValue: string | string[] | null | undefined,
): CloudDialogueFeatureSupport => {
  let rawText: string = '';
  if (typeof headerValue === 'string') {
    rawText = headerValue;
  } else if (Array.isArray(headerValue)) {
    rawText = headerValue.join(',');
  }
  const trimmed: string = rawText.trim();
  if (trimmed.length === 0) {
    return { negotiated: false, replyRef: false, reaction: false, attachments: false, raw: [] };
  }
  const tokens: string[] = [];
  const seen: Set<string> = new Set<string>();
  const parts: string[] = trimmed.split(',');
  for (const part of parts) {
    const tok: string = part.trim().toLowerCase();
    if (tok.length > 0 && !seen.has(tok)) {
      seen.add(tok);
      tokens.push(tok);
    }
  }
  return {
    negotiated: true,
    replyRef: seen.has(CLOUD_DIALOGUE_FEATURE_REPLY_REF),
    reaction: seen.has(CLOUD_DIALOGUE_FEATURE_REACTION),
    attachments: seen.has(CLOUD_DIALOGUE_FEATURE_ATTACHMENTS),
    raw: tokens,
  };
};

export const estimateBase64DecodedBytes = (b64: string): number => {
  const clean: string = b64.replace(/[\r\n\s]/g, '');
  if (clean.length === 0) return 0;
  let pad: number = 0;
  if (clean.endsWith('==')) pad = 2;
  else if (clean.endsWith('=')) pad = 1;
  return Math.max(0, Math.floor((clean.length * 3) / 4) - pad);
};

export const estimateUtf8Bytes = utf8ByteLength;

export const validateRelayCreateRequest = (req: AmberRelayCreateRequest): string | null => {
  if (req.kind !== 'clipboard' && req.kind !== 'image' && req.kind !== 'file' && req.kind !== 'video' && req.kind !== 'audio') {
    return '不支持的接力内容类型';
  }
  if (typeof req.mimeType !== 'string' || req.mimeType.trim().length === 0) {
    return '缺少内容 MIME 类型';
  }
  const hasText: boolean = typeof req.text === 'string' && req.text.length > 0;
  const base64: string = typeof req.dataBase64 === 'string' ? req.dataBase64.trim() : '';
  const hasB64: boolean = base64.length > 0;
  if (!hasText && !hasB64) {
    return '接力内容不能为空';
  }
  if (hasB64 && (!/^[A-Za-z0-9+/]+={0,2}$/.test(base64) || base64.length % 4 !== 0)) {
    return 'Base64 内容格式无效';
  }
  const textBytes: number = hasText ? estimateUtf8Bytes(req.text ?? '') : 0;
  const binBytes: number = hasB64 ? estimateBase64DecodedBytes(base64) : 0;
  if (textBytes + binBytes > AMBER_RELAY_MAX_BYTES) {
    return '接力内容超过 8 MB 上限';
  }
  if (req.ttlSeconds !== undefined) {
    if (!Number.isInteger(req.ttlSeconds) || req.ttlSeconds <= 0 || req.ttlSeconds > AMBER_RELAY_MAX_TTL_SECONDS) {
      return `有效期需在 1–${AMBER_RELAY_MAX_TTL_SECONDS} 秒之间`;
    }
  }
  return null;
};

export const normalizeDialogueAttachmentInput = (
  raw: CloudDialogueAttachmentInput | null | undefined,
): CloudDialogueAttachmentInput | null => {
  if (raw === undefined || raw === null) return null;
  const mimeType: string = readTrimmedString(raw.mimeType);
  if (mimeType.length === 0) return null;
  const relayId: string | undefined = readOptionalString(raw.relayId);
  const dataBase64: string | undefined = readOptionalString(raw.dataBase64);
  if (relayId === undefined && dataBase64 === undefined) return null;
  const out: CloudDialogueAttachmentInput = { mimeType };
  if (relayId !== undefined) out.relayId = relayId;
  else if (dataBase64 !== undefined) out.dataBase64 = dataBase64;
  const filename: string | undefined = readOptionalString(raw.filename);
  if (filename !== undefined) out.filename = filename;
  const caption: string | undefined = readOptionalString(raw.caption);
  if (caption !== undefined) out.caption = caption;
  return out;
};

export const normalizeRelayItemMeta = (
  raw: Partial<AmberRelayItemMeta> | null | undefined,
): AmberRelayItemMeta | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = readTrimmedString(raw.id);
  if (id.length === 0) return null;
  const kind: string = readTrimmedString(raw.kind).toLowerCase();
  if (kind !== 'image' && kind !== 'file' && kind !== 'clipboard' && kind !== 'video' && kind !== 'audio') return null;
  const mimeType: string = readTrimmedString(raw.mimeType) || 'application/octet-stream';
  const meta: AmberRelayItemMeta = {
    id,
    kind,
    sourceDeviceId: readTrimmedString(raw.sourceDeviceId),
    sourceDeviceName: readTrimmedString(raw.sourceDeviceName) || '其他设备',
    sourcePlatform: readTrimmedString(raw.sourcePlatform) || 'unknown',
    mimeType,
    byteSize: typeof raw.byteSize === 'number' && Number.isFinite(raw.byteSize) && raw.byteSize >= 0
      ? Math.floor(raw.byteSize) : 0,
    createdAtMs: typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs) && raw.createdAtMs > 0
      ? Math.floor(raw.createdAtMs) : 0,
    expiresAtMs: typeof raw.expiresAtMs === 'number' && Number.isFinite(raw.expiresAtMs) && raw.expiresAtMs > 0
      ? Math.floor(raw.expiresAtMs) : 0,
  };
  const targetDeviceId: string | undefined = readOptionalString(raw.targetDeviceId);
  if (targetDeviceId !== undefined) meta.targetDeviceId = targetDeviceId;
  const targetPlatform: string | undefined = readOptionalString(raw.targetPlatform);
  if (targetPlatform !== undefined) meta.targetPlatform = targetPlatform;
  const filename: string | undefined = readOptionalString(raw.filename);
  if (filename !== undefined) meta.filename = filename;
  const textPreview: string | undefined = readOptionalString(raw.textPreview);
  if (textPreview !== undefined) meta.textPreview = textPreview;
  return meta;
};

export const normalizeRelayItemDetail = (
  raw: Partial<AmberRelayItemDetail> | null | undefined,
): AmberRelayItemDetail | null => {
  const meta: AmberRelayItemMeta | null = normalizeRelayItemMeta(raw);
  if (meta === null || raw === null || raw === undefined) return null;
  const detail: AmberRelayItemDetail = {
    id: meta.id,
    kind: meta.kind,
    sourceDeviceId: meta.sourceDeviceId,
    sourceDeviceName: meta.sourceDeviceName,
    sourcePlatform: meta.sourcePlatform,
    mimeType: meta.mimeType,
    byteSize: meta.byteSize,
    createdAtMs: meta.createdAtMs,
    expiresAtMs: meta.expiresAtMs,
  };
  if (meta.targetDeviceId !== undefined) detail.targetDeviceId = meta.targetDeviceId;
  if (meta.targetPlatform !== undefined) detail.targetPlatform = meta.targetPlatform;
  if (meta.filename !== undefined) detail.filename = meta.filename;
  if (meta.textPreview !== undefined) detail.textPreview = meta.textPreview;
  if (typeof raw.text === 'string') detail.text = raw.text;
  if (typeof raw.dataBase64 === 'string' && raw.dataBase64.length > 0) detail.dataBase64 = raw.dataBase64;
  return detail;
};

export const normalizeRelayListResponse = (
  raw: Partial<AmberRelayListResponse> | null | undefined,
): AmberRelayListResponse => {
  const items: AmberRelayItemMeta[] = [];
  if (raw !== null && raw !== undefined && Array.isArray(raw.items)) {
    for (let i: number = 0; i < raw.items.length; i++) {
      const normalized: AmberRelayItemMeta | null = normalizeRelayItemMeta(raw.items[i]);
      if (normalized !== null) items.push(normalized);
    }
  }
  const serverTimeMs: number = raw !== null && raw !== undefined
    && typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs > 0
    ? Math.floor(raw.serverTimeMs)
    : Date.now();
  return { items, serverTimeMs };
};

export const normalizeCloudDialogueReplyTo = (
  raw: Partial<MessageReplyTo> | null | undefined,
): MessageReplyTo | undefined => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return undefined;
  const eventId: string = readTrimmedString(raw.eventId);
  if (eventId.length === 0) return undefined;
  const conversationId: string = readTrimmedString(raw.conversationId);
  const originLedgerId: string = readTrimmedString(raw.originLedgerId);
  const role: 'user' | 'assistant' = raw.role === 'assistant' ? 'assistant' : 'user';
  const unavailable: boolean = raw.unavailable === true;
  const preview: string = unavailable ? '' : (typeof raw.preview === 'string' ? raw.preview : '');
  const out: MessageReplyTo = {
    conversationId,
    originLedgerId,
    eventId,
    role,
    preview,
  };
  if (unavailable) out.unavailable = true;
  return out;
};

export const normalizeCloudDialogueOriginRef = (
  raw: Partial<MessageOriginRef> | null | undefined,
): MessageOriginRef | undefined => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return undefined;
  const conversationId: string = readTrimmedString(raw.conversationId);
  const originLedgerId: string = readTrimmedString(raw.originLedgerId);
  const eventId: string = readTrimmedString(raw.eventId);
  if (conversationId.length === 0 || originLedgerId.length === 0 || eventId.length === 0) {
    return undefined;
  }
  return { conversationId, originLedgerId, eventId };
};

export const normalizeCloudDialogueReactionResult = (
  raw: Partial<CloudDialogueReactionResult> | null | undefined,
  fallbackTarget?: MessageOriginRef,
  conflict: boolean = false,
): CloudDialogueReactionResult => {
  const obj: Partial<CloudDialogueReactionResult> = raw ?? {};
  const eventId: string = readTrimmedString(obj.eventId) || (fallbackTarget?.eventId ?? '');
  const conversationId: string = readTrimmedString(obj.conversationId) || (fallbackTarget?.conversationId ?? '');
  const originLedgerId: string = readTrimmedString(obj.originLedgerId) || (fallbackTarget?.originLedgerId ?? '');
  const actor: MessageReactionActor = obj.actor === 'agent' ? 'agent' : 'user';
  const emoji: string | null = typeof obj.emoji === 'string' && obj.emoji.trim().length > 0
    ? obj.emoji.trim()
    : null;
  const seq: number = typeof obj.seq === 'number' && Number.isFinite(obj.seq) && obj.seq >= 0
    ? Math.floor(obj.seq)
    : 0;
  const result: CloudDialogueReactionResult = {
    eventId,
    conversationId,
    originLedgerId,
    actor,
    emoji,
    seq,
  };
  if (typeof obj.updatedAtMs === 'number' && Number.isFinite(obj.updatedAtMs)) {
    result.updatedAtMs = Math.floor(obj.updatedAtMs);
  }
  if (obj.replayed === true) result.replayed = true;
  if (obj.unchanged === true) result.unchanged = true;
  if (conflict || obj.conflict === true) result.conflict = true;
  return result;
};

export const buildProactiveSignalMetadata = (signalId: string, existing?: JsonObject | null): JsonObject => {
  const meta: JsonObject = {};
  if (existing !== null && existing !== undefined) {
    const keys: string[] = Object.keys(existing);
    for (const k of keys) {
      meta[k] = existing[k];
    }
  }
  meta[PROACTIVE_SIGNAL_METADATA_KEY] = signalId;
  return meta;
};

export const readProactiveSignalId = (metadata: JsonObject | null | undefined): string => {
  if (metadata === null || metadata === undefined) return '';
  const raw: Object | null | undefined = metadata[PROACTIVE_SIGNAL_METADATA_KEY] as Object | null | undefined;
  return typeof raw === 'string' ? raw.trim() : '';
};

const readTrimmedString = (raw: string | null | undefined): string => {
  return typeof raw === 'string' ? raw.trim() : '';
};

const readOptionalString = (raw: string | null | undefined): string | undefined => {
  const trimmed: string = readTrimmedString(raw);
  return trimmed.length > 0 ? trimmed : undefined;
};

const readOptionalFiniteNumber = (raw: number | null | undefined): number | undefined => {
  return typeof raw === 'number' && Number.isFinite(raw) ? raw : undefined;
};

const readOptionalBoolean = (raw: boolean | null | undefined): boolean | undefined => {
  return typeof raw === 'boolean' ? raw : undefined;
};

export const normalizeCloudDialogueRiskLevel = (
  rawRisk?: string | null,
  requiresLocalApproval?: boolean | null,
  highRisk?: boolean | null,
): CloudDialogueRiskLevel | null => {
  const normalized: string = readTrimmedString(rawRisk).toUpperCase();
  if (normalized === 'L1' || normalized === 'LOW') return 'L1';
  if (normalized === 'L2' || normalized === 'MEDIUM' || normalized === 'MODERATE') return 'L2';
  if (normalized === 'L3' || normalized === 'HIGH' || normalized === 'CRITICAL') return 'L3';
  if (requiresLocalApproval === true || highRisk === true) return 'L3';
  return null;
};

export const isRemoteApprovalForbidden = (
  riskLevel: CloudDialogueRiskLevel | null,
  requiresLocalApproval?: boolean | null,
  highRisk?: boolean | null,
  remoteBlockedBy403: boolean = false,
): boolean => {
  if (remoteBlockedBy403) return true;
  if (requiresLocalApproval === true) return true;
  // Older gateways only sent highRisk. V1 also sets it for L2 operations needing a trusted foreground.
  return riskLevel === 'L3' || (riskLevel === null && highRisk === true);
};

export const isStopTooLate = (
  item: {
    stopTooLate?: boolean | null;
    stop_too_late?: boolean | null;
    outcome?: string | null;
    code?: string | null;
    reason?: string | null;
  } | null | undefined,
): boolean => {
  if (item === null || item === undefined) return false;
  if (item.stopTooLate === true || item.stop_too_late === true) return true;
  const outcome: string = readTrimmedString(item.outcome).toLowerCase();
  const code: string = readTrimmedString(item.code).toLowerCase();
  const reason: string = readTrimmedString(item.reason).toLowerCase();
  return outcome === 'stop_too_late' || code === 'stop_too_late' || reason === 'stop_too_late';
};

/**
 * 剥离云端/Mac 用户气泡尾部残留的内部队列状态尾缀（如 `— 云端消息 · 已接收待消费 [received]` / `[consumed]`）。
 */
export const stripInternalCloudMessageSuffix = (text: string): string => {
  if (text.length === 0) return text;
  let cleaned: string = text.replace(
    /(?:\r?\n){1,2}[—-]\s*(?:云端消息|本地提问|补充说明(?:\([^)]*\))?|停止请求)\s*·\s*[^\r\n]*\[(?:received|consumed|cancelled)\]\s*$/i,
    '',
  );
  cleaned = cleaned.replace(/\s*\[(?:received|consumed|cancelled)\]\s*$/i, '');
  return cleaned;
};

export const isOutcomeUnknown = (
  item: {
    outcomeUnknown?: boolean | null;
    outcome?: string | null;
    code?: string | null;
  } | null | undefined,
): boolean => {
  if (item === null || item === undefined) return false;
  if (item.outcomeUnknown === true) return true;
  const outcome: string = readTrimmedString(item.outcome).toLowerCase();
  const code: string = readTrimmedString(item.code).toLowerCase();
  return outcome === 'unknown' || outcome === 'outcomeunknown' || outcome === 'outcome_unknown'
    || code === 'outcome_unknown' || code === 'outcomeunknown';
};

const compactSourceLabel = (rawPath: string): string => {
  const clean: string = rawPath.replace(/\\/g, '/').replace(/\/+$/, '');
  const parts: string[] = clean.split('/').filter((seg: string): boolean => seg.length > 0);
  if (parts.length === 0) return rawPath;
  if (parts.length === 1) return parts[0];
  return `${parts[parts.length - 2]}/${parts[parts.length - 1]}`;
};

const formatSourceLineRange = (
  line?: number | null,
  lineStart?: number | null,
  lineEnd?: number | null,
): string | undefined => {
  const start: number | undefined = readOptionalFiniteNumber(lineStart) ?? readOptionalFiniteNumber(line);
  const end: number | undefined = readOptionalFiniteNumber(lineEnd);
  if (start === undefined) return undefined;
  const s: number = Math.max(1, Math.floor(start));
  if (end !== undefined && Math.floor(end) > s) {
    return `L${s}-L${Math.floor(end)}`;
  }
  return `L${s}`;
};

export const extractCloudDialogueSources = (
  sourceRefs?: CloudDialogueSourceRefEntry[] | null,
  sourcePaths?: string[] | null,
): CloudDialogueSourceChip[] => {
  const chips: CloudDialogueSourceChip[] = [];
  const seen: Set<string> = new Set<string>();

  const pushChip = (pathVal: string, labelVal: string, lineRange?: string): void => {
    const cleanPath: string = pathVal.trim();
    if (cleanPath.length === 0) return;
    const dedupKey: string = `${cleanPath}#${lineRange ?? ''}`;
    if (seen.has(dedupKey)) return;
    seen.add(dedupKey);
    const cleanLabel: string = labelVal.trim().length > 0 ? labelVal.trim() : compactSourceLabel(cleanPath);
    const chip: CloudDialogueSourceChip = { path: cleanPath, label: cleanLabel };
    if (lineRange !== undefined && lineRange.length > 0) {
      chip.lineRange = lineRange;
    }
    chips.push(chip);
  };

  if (Array.isArray(sourceRefs)) {
    for (const entry of sourceRefs) {
      if (typeof entry === 'string') {
        pushChip(entry, '');
      } else if (entry !== null && typeof entry === 'object') {
        const refObj: CloudDialogueSourceRefInput = entry as CloudDialogueSourceRefInput;
        const p: string = readTrimmedString(refObj.path)
          || readTrimmedString(refObj.filePath)
          || readTrimmedString(refObj.ref)
          || readTrimmedString(refObj.uri);
        const l: string = readTrimmedString(refObj.label) || readTrimmedString(refObj.title);
        const lr: string | undefined = formatSourceLineRange(refObj.line, refObj.lineStart, refObj.lineEnd);
        pushChip(p, l, lr);
      }
    }
  }

  if (Array.isArray(sourcePaths)) {
    for (const rawPath of sourcePaths) {
      if (typeof rawPath === 'string') {
        pushChip(rawPath, '');
      }
    }
  }

  return chips;
};

export const normalizeCloudDialogueReceipt = (raw: Partial<CloudDialogueReceipt>): CloudDialogueReceipt => {
  const stateRaw: string = typeof raw.state === 'string' ? raw.state : 'received';
  const state: CloudDialogueInputState =
    stateRaw === 'consumed' || stateRaw === 'cancelled' ? stateRaw : 'received';
  const workItemIds: string[] = Array.isArray(raw.workItemIds)
    ? raw.workItemIds.filter((w: string): boolean => typeof w === 'string' && w.trim().length > 0)
    : [];
  const stopTooLateFlag: boolean | undefined =
    raw.stopTooLate === true || raw.stop_too_late === true
      ? true
      : (raw.stopTooLate === false || raw.stop_too_late === false ? false : undefined);
  const receipt: CloudDialogueReceipt = {
    eventId: typeof raw.eventId === 'string' ? raw.eventId : '',
    requestId: typeof raw.requestId === 'string' ? raw.requestId : '',
    topicId: raw.topicId ?? null,
    workItemIds: workItemIds,
    state: state,
    replayed: raw.replayed === true,
  };
  const conversationId: string | undefined = readOptionalString(raw.conversationId);
  if (conversationId !== undefined) receipt.conversationId = conversationId;
  const originLedgerId: string | undefined = readOptionalString(raw.originLedgerId) ?? readOptionalString(raw.ledgerId);
  if (originLedgerId !== undefined) receipt.originLedgerId = originLedgerId;
  const replyTo: MessageReplyTo | undefined = normalizeCloudDialogueReplyTo(raw.replyTo);
  if (replyTo !== undefined) receipt.replyTo = replyTo;
  if (raw.supportedFeatures !== undefined) receipt.supportedFeatures = raw.supportedFeatures;
  const causedByInputId: string | undefined = readOptionalString(raw.causedByInputId);
  if (causedByInputId !== undefined) receipt.causedByInputId = causedByInputId;
  const causedByRequestId: string | undefined = readOptionalString(raw.causedByRequestId);
  if (causedByRequestId !== undefined) receipt.causedByRequestId = causedByRequestId;
  const parentRunId: string | undefined = readOptionalString(raw.parentRunId);
  if (parentRunId !== undefined) receipt.parentRunId = parentRunId;
  const executorKind: string | undefined = readOptionalString(raw.executorKind);
  if (executorKind !== undefined) receipt.executorKind = executorKind;
  const executorId: string | undefined = readOptionalString(raw.executorId);
  if (executorId !== undefined) receipt.executorId = executorId;
  const epoch: number | undefined = readOptionalFiniteNumber(raw.epoch);
  if (epoch !== undefined) receipt.epoch = epoch;
  const outcomeUnknown: boolean | undefined = readOptionalBoolean(raw.outcomeUnknown);
  if (outcomeUnknown !== undefined) receipt.outcomeUnknown = outcomeUnknown;
  if (stopTooLateFlag !== undefined) {
    receipt.stopTooLate = stopTooLateFlag;
    receipt.stop_too_late = stopTooLateFlag;
  }
  const outcome: string | undefined = readOptionalString(raw.outcome);
  if (outcome !== undefined) receipt.outcome = outcome;
  const code: string | undefined = readOptionalString(raw.code);
  if (code !== undefined) receipt.code = code;
  const reason: string | undefined = readOptionalString(raw.reason);
  if (reason !== undefined) receipt.reason = reason;
  return receipt;
};

export const normalizeCloudDialogueEvent = (raw: Partial<CloudDialogueEvent>): CloudDialogueEvent => {
  const roleRaw: string = typeof raw.role === 'string' ? raw.role : 'system';
  const role: CloudDialogueEventRole =
    roleRaw === 'user' || roleRaw === 'assistant' ? roleRaw : 'system';
  const stopTooLateFlag: boolean | undefined =
    raw.stopTooLate === true || raw.stop_too_late === true
      ? true
      : (raw.stopTooLate === false || raw.stop_too_late === false ? false : undefined);
  const ev: CloudDialogueEvent = {
    seq: typeof raw.seq === 'number' && Number.isFinite(raw.seq) ? raw.seq : 0,
    id: typeof raw.id === 'string' ? raw.id : '',
    kind: typeof raw.kind === 'string' ? raw.kind : '',
    role: role,
    text: typeof raw.text === 'string' ? raw.text : '',
    topicId: raw.topicId ?? null,
    workItemId: raw.workItemId ?? null,
    outcome: raw.outcome ?? null,
  };
  if (Array.isArray(raw.attachments)) ev.attachments = raw.attachments;
  const conversationId: string | undefined = readOptionalString(raw.conversationId);
  if (conversationId !== undefined) ev.conversationId = conversationId;
  const originLedgerId: string | undefined = readOptionalString(raw.originLedgerId) ?? readOptionalString(raw.ledgerId);
  if (originLedgerId !== undefined) ev.originLedgerId = originLedgerId;
  const replyTo: MessageReplyTo | undefined = normalizeCloudDialogueReplyTo(raw.replyTo);
  if (replyTo !== undefined) ev.replyTo = replyTo;
  const rawProactive: CloudDialogueProactiveMeta | null | undefined = raw.proactive;
  if (rawProactive !== undefined && rawProactive !== null && typeof rawProactive === 'object') {
    const pMeta: CloudDialogueProactiveMeta = {};
    const pSignalId: string | undefined = readOptionalString(rawProactive.signalId);
    if (pSignalId !== undefined) pMeta.signalId = pSignalId;
    const pTitle: string | undefined = readOptionalString(rawProactive.title);
    if (pTitle !== undefined) pMeta.title = pTitle;
    const pCategory: string | undefined = readOptionalString(rawProactive.category);
    if (pCategory !== undefined) pMeta.category = pCategory;
    const pTopicKey: string | undefined = readOptionalString(rawProactive.topicKey);
    if (pTopicKey !== undefined) pMeta.topicKey = pTopicKey;
    const pCheckPrompt: string | undefined = readOptionalString(rawProactive.checkPrompt);
    if (pCheckPrompt !== undefined) pMeta.checkPrompt = pCheckPrompt;
    const pSourceLabel: string | undefined = readOptionalString(rawProactive.sourceLabel);
    if (pSourceLabel !== undefined) pMeta.sourceLabel = pSourceLabel;
    if (typeof rawProactive.expiresAtMs === 'number' && Number.isFinite(rawProactive.expiresAtMs)) {
      pMeta.expiresAtMs = rawProactive.expiresAtMs;
    }
    ev.proactive = pMeta;
  }
  const signalId: string | undefined = readOptionalString(raw.proactiveSignalId)
    ?? readOptionalString(raw.signalId)
    ?? readOptionalString(ev.proactive?.signalId)
    ?? (ev.id.startsWith('proactive:') && ev.id.length > 'proactive:'.length
      ? ev.id.substring('proactive:'.length)
      : undefined);
  if (signalId !== undefined) ev.proactiveSignalId = signalId;
  const nestedTarget: MessageOriginRef | undefined = normalizeCloudDialogueOriginRef(raw.target);
  if (nestedTarget !== undefined) {
    ev.target = nestedTarget;
  } else {
    const flatConv: string = readTrimmedString(raw.targetConversationId) || (conversationId ?? '');
    const flatLedger: string = readTrimmedString(raw.targetOriginLedgerId) || (originLedgerId ?? '');
    const flatEventId: string = readTrimmedString(raw.targetEventId);
    if (flatConv.length > 0 && flatLedger.length > 0 && flatEventId.length > 0) {
      ev.target = { conversationId: flatConv, originLedgerId: flatLedger, eventId: flatEventId };
    }
  }
  const actorRaw: string = readTrimmedString(raw.actor as string | null | undefined).toLowerCase();
  if (actorRaw === 'user' || actorRaw === 'agent') {
    ev.actor = actorRaw;
  }
  if (raw.emoji === null) {
    ev.emoji = null;
  } else if (typeof raw.emoji === 'string') {
    const cleanEmoji: string = raw.emoji.trim();
    ev.emoji = cleanEmoji.length > 0 ? cleanEmoji : null;
  }
  const createdAtMs: number | undefined = readOptionalFiniteNumber(raw.createdAtMs);
  if (createdAtMs !== undefined && createdAtMs > 0) ev.createdAtMs = Math.floor(createdAtMs);
  const updatedAtMs: number | undefined = readOptionalFiniteNumber(raw.updatedAtMs);
  if (updatedAtMs !== undefined) ev.updatedAtMs = Math.floor(updatedAtMs);
  const causedByInputId: string | undefined = readOptionalString(raw.causedByInputId);
  if (causedByInputId !== undefined) ev.causedByInputId = causedByInputId;
  const causedByRequestId: string | undefined = readOptionalString(raw.causedByRequestId);
  if (causedByRequestId !== undefined) ev.causedByRequestId = causedByRequestId;
  const parentRunId: string | undefined = readOptionalString(raw.parentRunId);
  if (parentRunId !== undefined) ev.parentRunId = parentRunId;
  const executorKind: string | undefined = readOptionalString(raw.executorKind);
  if (executorKind !== undefined) ev.executorKind = executorKind;
  const executorId: string | undefined = readOptionalString(raw.executorId);
  if (executorId !== undefined) ev.executorId = executorId;
  const epoch: number | undefined = readOptionalFiniteNumber(raw.epoch);
  if (epoch !== undefined) ev.epoch = epoch;
  const outcomeUnknown: boolean | undefined = readOptionalBoolean(raw.outcomeUnknown);
  if (outcomeUnknown !== undefined) ev.outcomeUnknown = outcomeUnknown;
  if (stopTooLateFlag !== undefined) {
    ev.stopTooLate = stopTooLateFlag;
    ev.stop_too_late = stopTooLateFlag;
  }
  const code: string | undefined = readOptionalString(raw.code);
  if (code !== undefined) ev.code = code;
  const reason: string | undefined = readOptionalString(raw.reason);
  if (reason !== undefined) ev.reason = reason;

  const nested: CloudDialogueApprovalPayload | null =
    raw.approval !== null && raw.approval !== undefined && typeof raw.approval === 'object'
      ? raw.approval
      : null;
  if (nested !== null) ev.approval = nested;

  const approvalId: string | undefined = readOptionalString(raw.approvalId) ?? readOptionalString(nested?.approvalId);
  if (approvalId !== undefined) ev.approvalId = approvalId;
  const toolCallId: string | undefined = readOptionalString(raw.toolCallId) ?? readOptionalString(nested?.toolCallId);
  if (toolCallId !== undefined) ev.toolCallId = toolCallId;
  const sessionKey: string | undefined = readOptionalString(raw.sessionKey) ?? readOptionalString(nested?.sessionKey);
  if (sessionKey !== undefined) ev.sessionKey = sessionKey;
  const tool: string | undefined = readOptionalString(raw.tool) ?? readOptionalString(nested?.tool);
  if (tool !== undefined) ev.tool = tool;
  const riskLevel: string | undefined = normalizeCloudDialogueRiskLevel(nested?.riskLevel) === 'L3'
    ? 'L3' : readOptionalString(raw.riskLevel) ?? readOptionalString(nested?.riskLevel);
  if (riskLevel !== undefined) ev.riskLevel = riskLevel;
  const targetDevice: string | undefined = readOptionalString(raw.targetDevice) ?? readOptionalString(nested?.targetDevice);
  if (targetDevice !== undefined) ev.targetDevice = targetDevice;
  const targetSummary: string | undefined = readOptionalString(raw.targetSummary) ?? readOptionalString(nested?.targetSummary);
  if (targetSummary !== undefined) ev.targetSummary = targetSummary;
  const diffPreview: string | undefined = readOptionalString(raw.diffPreview) ?? readOptionalString(nested?.diffPreview);
  if (diffPreview !== undefined) ev.diffPreview = diffPreview;

  const reqLocal: boolean | undefined =
    nested?.requiresLocalApproval === true ? true : readOptionalBoolean(raw.requiresLocalApproval) ?? readOptionalBoolean(nested?.requiresLocalApproval);
  if (reqLocal !== undefined) ev.requiresLocalApproval = reqLocal;
  const highRisk: boolean | undefined =
    nested?.highRisk === true ? true : readOptionalBoolean(raw.highRisk) ?? readOptionalBoolean(nested?.highRisk);
  if (highRisk !== undefined) ev.highRisk = highRisk;

  if (Array.isArray(raw.sourceRefs)) {
    ev.sourceRefs = raw.sourceRefs;
  } else if (Array.isArray(nested?.sourceRefs)) {
    ev.sourceRefs = nested.sourceRefs;
  }
  if (Array.isArray(raw.sourcePaths)) {
    ev.sourcePaths = raw.sourcePaths;
  } else if (Array.isArray(nested?.sourcePaths)) {
    ev.sourcePaths = nested.sourcePaths;
  }

  return ev;
};

export const extractCloudDialogueCard = (
  ev: CloudDialogueEvent,
  fallbackDevice: string,
  conversationId: string,
): CloudDialogueCardModel | null => {
  const chips: CloudDialogueSourceChip[] = extractCloudDialogueSources(ev.sourceRefs, ev.sourcePaths);
  const diffPreview: string = readTrimmedString(ev.diffPreview);
  const targetSummary: string = readTrimmedString(ev.targetSummary);
  const targetDevice: string = readTrimmedString(ev.targetDevice) || fallbackDevice.trim() || 'Mac';
  const riskLevel: CloudDialogueRiskLevel | null = normalizeCloudDialogueRiskLevel(
    ev.riskLevel,
    ev.requiresLocalApproval,
    ev.highRisk,
  );
  const hasApprovalSignal: boolean =
    ev.kind === 'approval_required'
    || ev.requiresLocalApproval === true
    || ev.approval !== null && ev.approval !== undefined
    || readTrimmedString(ev.approvalId).length > 0
    || readTrimmedString(ev.toolCallId).length > 0;
  const hasDiffSignal: boolean = chips.length > 0 || diffPreview.length > 0;

  if (!hasApprovalSignal && !hasDiffSignal) {
    return null;
  }

  const cardKind: CloudDialogueCardKind = hasApprovalSignal ? 'approval' : 'diff';
  const localOnly: boolean = cardKind === 'approval'
    ? isRemoteApprovalForbidden(riskLevel, ev.requiresLocalApproval, ev.highRisk, false)
    : false;
  const effectiveRisk: CloudDialogueRiskLevel | null =
    cardKind === 'approval' ? (riskLevel ?? (localOnly ? 'L3' : 'L2')) : riskLevel;
  const cardId: string = readTrimmedString(ev.approvalId)
    || readTrimmedString(ev.toolCallId)
    || (ev.id.length > 0 ? `card:${ev.id}` : `card:seq:${ev.seq}`);
  const title: string = targetSummary.length > 0
    ? targetSummary
    : (readTrimmedString(ev.tool).length > 0
      ? readTrimmedString(ev.tool)
      : (cardKind === 'approval' ? '云端操作审批单' : '变更差异预览'));

  const card: CloudDialogueCardModel = {
    cardId: cardId,
    cardKind: cardKind,
    workItemId: readTrimmedString(ev.workItemId),
    topicId: readTrimmedString(ev.topicId),
    conversationId: readTrimmedString(ev.conversationId) || conversationId.trim(),
    title: title,
    bodyText: ev.text.trim(),
    targetDevice: targetDevice,
    targetSummary: targetSummary,
    riskLevel: effectiveRisk,
    sourceChips: chips,
    diffPreview: diffPreview,
    requiresLocalApproval: localOnly,
    remoteApprovalBlockedReason: localOnly ? CLOUD_LOCAL_APPROVAL_NOTICE : '',
    approvalId: readTrimmedString(ev.approvalId),
    toolCallId: readTrimmedString(ev.toolCallId),
    sessionKey: readTrimmedString(ev.sessionKey),
    status: cardKind === 'approval' ? 'pending' : 'readonly',
    createdAt: typeof ev.createdAtMs === 'number' && Number.isFinite(ev.createdAtMs) && ev.createdAtMs > 0
      ? Math.floor(ev.createdAtMs)
      : Date.now(),
  };
  const epoch: number | undefined = readOptionalFiniteNumber(ev.epoch);
  if (epoch !== undefined) card.epoch = epoch;
  const executorKind: string | undefined = readOptionalString(ev.executorKind);
  if (executorKind !== undefined) card.executorKind = executorKind;
  const executorId: string | undefined = readOptionalString(ev.executorId);
  if (executorId !== undefined) card.executorId = executorId;
  const parentRunId: string | undefined = readOptionalString(ev.parentRunId);
  if (parentRunId !== undefined) card.parentRunId = parentRunId;
  return card;
};

export const lockCloudDialogueCardForLocalApproval = (
  card: CloudDialogueCardModel,
  reason: string = CLOUD_LOCAL_APPROVAL_NOTICE,
): CloudDialogueCardModel => {
  const locked: CloudDialogueCardModel = {
    cardId: card.cardId,
    cardKind: card.cardKind,
    workItemId: card.workItemId,
    topicId: card.topicId,
    conversationId: card.conversationId,
    title: card.title,
    bodyText: card.bodyText,
    targetDevice: card.targetDevice,
    targetSummary: card.targetSummary,
    riskLevel: card.riskLevel ?? 'L3',
    sourceChips: card.sourceChips.slice(),
    diffPreview: card.diffPreview,
    requiresLocalApproval: true,
    remoteBlockedBy403: true,
    remoteApprovalBlockedReason: reason.trim().length > 0 ? reason.trim() : CLOUD_LOCAL_APPROVAL_NOTICE,
    approvalId: card.approvalId,
    toolCallId: card.toolCallId,
    sessionKey: card.sessionKey,
    status: card.status,
    epoch: card.epoch,
    executorKind: card.executorKind,
    executorId: card.executorId,
    parentRunId: card.parentRunId,
    createdAt: card.createdAt,
  };
  return locked;
};

export const updateCloudDialogueCardStatus = (
  card: CloudDialogueCardModel,
  status: CloudDialogueCardStatus,
): CloudDialogueCardModel => {
  const next: CloudDialogueCardModel = {
    cardId: card.cardId,
    cardKind: card.cardKind,
    workItemId: card.workItemId,
    topicId: card.topicId,
    conversationId: card.conversationId,
    title: card.title,
    bodyText: card.bodyText,
    targetDevice: card.targetDevice,
    targetSummary: card.targetSummary,
    riskLevel: card.riskLevel,
    sourceChips: card.sourceChips.slice(),
    diffPreview: card.diffPreview,
    requiresLocalApproval: card.requiresLocalApproval,
    remoteApprovalBlockedReason: card.remoteApprovalBlockedReason,
    approvalId: card.approvalId,
    toolCallId: card.toolCallId,
    sessionKey: card.sessionKey,
    status: status,
    epoch: card.epoch,
    executorKind: card.executorKind,
    executorId: card.executorId,
    parentRunId: card.parentRunId,
    createdAt: card.createdAt,
  };
  return next;
};

export const buildCloudDialogueCardMetadata = (card: CloudDialogueCardModel, existing?: JsonObject): JsonObject => {
  const meta: JsonObject = { ...existing };
  meta[CLOUD_DIALOGUE_CARD_METADATA_KEY] = JSON.stringify(card);
  return meta;
};

export const readCloudDialogueCardFromMetadata = (metadata: JsonObject | null | undefined): CloudDialogueCardModel | null => {
  if (metadata === null || metadata === undefined) return null;
  const raw: Object | null | undefined = metadata[CLOUD_DIALOGUE_CARD_METADATA_KEY] as Object | null | undefined;
  if (typeof raw !== 'string' || raw.length === 0) return null;
  try {
    const parsed: Partial<CloudDialogueCardModel> = JSON.parse(raw) as Partial<CloudDialogueCardModel>;
    if (typeof parsed.cardId !== 'string' || parsed.cardId.length === 0) return null;
    const cardKind: CloudDialogueCardKind = parsed.cardKind === 'approval' ? 'approval' : 'diff';
    const riskLevel: CloudDialogueRiskLevel | null = normalizeCloudDialogueRiskLevel(
      parsed.riskLevel ?? null,
      parsed.requiresLocalApproval ?? null,
      null,
    );
    const localOnly: boolean = cardKind === 'approval'
      ? isRemoteApprovalForbidden(riskLevel, parsed.requiresLocalApproval ?? null, null, false)
      : false;
    const statusRaw: string = typeof parsed.status === 'string' ? parsed.status : 'readonly';
    const status: CloudDialogueCardStatus =
      statusRaw === 'pending' || statusRaw === 'approved' || statusRaw === 'rejected'
        || statusRaw === 'revision_requested' || statusRaw === 'readonly'
        ? statusRaw
        : (cardKind === 'approval' ? 'pending' : 'readonly');
    const chips: CloudDialogueSourceChip[] = Array.isArray(parsed.sourceChips)
      ? parsed.sourceChips.filter((c: CloudDialogueSourceChip): boolean =>
        c !== null && typeof c === 'object' && typeof c.path === 'string' && c.path.trim().length > 0)
      : [];
    const card: CloudDialogueCardModel = {
      cardId: parsed.cardId,
      cardKind: cardKind,
      workItemId: typeof parsed.workItemId === 'string' ? parsed.workItemId : '',
      topicId: typeof parsed.topicId === 'string' ? parsed.topicId : '',
      conversationId: typeof parsed.conversationId === 'string' ? parsed.conversationId : '',
      title: typeof parsed.title === 'string' ? parsed.title : '',
      bodyText: typeof parsed.bodyText === 'string' ? parsed.bodyText : '',
      targetDevice: typeof parsed.targetDevice === 'string' && parsed.targetDevice.length > 0 ? parsed.targetDevice : 'Mac',
      targetSummary: typeof parsed.targetSummary === 'string' ? parsed.targetSummary : '',
      riskLevel: riskLevel,
      sourceChips: chips,
      diffPreview: typeof parsed.diffPreview === 'string' ? parsed.diffPreview : '',
      requiresLocalApproval: localOnly,
      remoteApprovalBlockedReason: localOnly
        ? (typeof parsed.remoteApprovalBlockedReason === 'string' && parsed.remoteApprovalBlockedReason.length > 0
          ? parsed.remoteApprovalBlockedReason
          : CLOUD_LOCAL_APPROVAL_NOTICE)
        : '',
      approvalId: typeof parsed.approvalId === 'string' ? parsed.approvalId : '',
      toolCallId: typeof parsed.toolCallId === 'string' ? parsed.toolCallId : '',
      sessionKey: typeof parsed.sessionKey === 'string' ? parsed.sessionKey : '',
      status: status,
      epoch: readOptionalFiniteNumber(parsed.epoch),
      executorKind: readOptionalString(parsed.executorKind),
      executorId: readOptionalString(parsed.executorId),
      parentRunId: readOptionalString(parsed.parentRunId),
      createdAt: typeof parsed.createdAt === 'number' && Number.isFinite(parsed.createdAt) ? parsed.createdAt : 0,
    };
    return card;
  } catch (_e) {
    return null;
  }
};

export const isMacExecutorKind = (executorKind?: string | null): boolean => {
  if (typeof executorKind !== 'string') return false;
  const normalized: string = executorKind.trim().toLowerCase();
  if (normalized.length === 0) return false;
  return normalized === 'mac'
    || normalized === 'macos'
    || normalized === 'mac_gateway'
    || normalized === 'local_mac'
    || normalized.startsWith('mac_')
    || normalized.startsWith('mac-')
    || normalized.startsWith('mac:');
};

export const resolveAssistantMessageSource = (message: UIMessage): CloudExecutionTarget => {
  const modelId: string = (message.modelId ?? '').trim().toLowerCase();
  if (modelId === 'mac-gateway' || modelId === 'mac' || modelId.startsWith('mac:')) return 'mac';
  if (modelId === 'cloud-gateway' || modelId === 'cloud' || modelId.startsWith('cloud:')) return 'cloud';
  const id: string = message.id.trim().toLowerCase();
  if (id.startsWith('mac-')) return 'mac';
  if (id.startsWith('cloud-')) return 'cloud';
  return 'local';
};

export const assistantSourceLabel = (message: UIMessage): string => {
  const rawModelId: string = (message.modelId ?? '').trim();
  if (rawModelId.startsWith('device:')) {
    const devLabel: string = rawModelId.substring('device:'.length).trim();
    if (devLabel.length > 0) return devLabel;
  }
  const source: CloudExecutionTarget = resolveAssistantMessageSource(message);
  return source === 'cloud' ? '云端' : source === 'mac' ? 'Mac' : '';
};

export const formatAssistantSenderLabel = (displayName: string, message: UIMessage): string => {
  const base = displayName.trim() || 'Amber';
  const source = assistantSourceLabel(message);
  return source ? `${base}·${source}` : base;
};

export const resolveCloudComposerPlaceholder = (
  target: CloudExecutionTarget,
  hasFollowupTarget: boolean,
  localDefault: string = '输入消息…',
): string => {
  if (target === 'cloud') {
    return hasFollowupTarget ? '补充给 云端任务...' : '发消息给 云端...';
  }
  if (target === 'mac') {
    return hasFollowupTarget ? '补充给 Mac任务...' : '发消息给 Mac...';
  }
  return localDefault;
};

const shortModelDisplayName = (raw: string): string => {
  const trimmed: string = raw.trim();
  if (trimmed.length === 0) return '';
  const slashIdx: number = trimmed.lastIndexOf('/');
  const tail: string = slashIdx >= 0 ? trimmed.substring(slashIdx + 1).trim() : trimmed;
  return tail.length > 0 ? tail : trimmed;
};

export const formatTargetModelPillLabel = (
  target: CloudExecutionTarget,
  localModelLabel: string,
  cloudModelId: string,
  cloudLoading: boolean,
  macModelId: string = '',
): string => {
  if (target === 'cloud') {
    const cleanCloud: string = shortModelDisplayName(cloudModelId);
    if (cleanCloud.length > 0) return cleanCloud;
    return cloudLoading ? '云端模型…' : '未配置云端模型';
  }
  if (target === 'mac') {
    const cleanMac: string = shortModelDisplayName(macModelId);
    return cleanMac.length > 0 ? cleanMac : 'Mac 端模型';
  }
  const cleanLocal: string = shortModelDisplayName(localModelLabel);
  return cleanLocal.length > 0 ? cleanLocal : '选择模型';
};

interface IndexedCloudEvent {
  index: number;
  event: CloudDialogueEvent;
}

export const sortCloudDialogueEventsAscending = (items: CloudDialogueEvent[]): CloudDialogueEvent[] => {
  const indexed: IndexedCloudEvent[] = items.map(
    (raw: CloudDialogueEvent, index: number): IndexedCloudEvent => ({
      index,
      event: normalizeCloudDialogueEvent(raw),
    }),
  );
  indexed.sort((a: IndexedCloudEvent, b: IndexedCloudEvent): number => {
    if (a.event.seq !== b.event.seq) return a.event.seq - b.event.seq;
    return a.index - b.index;
  });
  return indexed.map((entry: IndexedCloudEvent): CloudDialogueEvent => entry.event);
};
