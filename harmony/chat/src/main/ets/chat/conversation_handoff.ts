// conversation_handoff.ts — #7 一键对话接力（Conversation Handoff）纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、零 SDK 依赖。

import type { AmberRelayTargetPlatform } from './cloud_dialogue_contract.ts';
import type { RemoteGatewaySlot } from './gateway_slots.ts';
import type { UIMessage } from './message.ts';
import { toText } from './message.ts';

export const HANDOFF_MAX_RECENT_MESSAGES: number = 6;
export const HANDOFF_MAX_SUMMARY_CHARS: number = 600;
export const HANDOFF_MAX_MESSAGE_CHARS: number = 400;

export type HandoffHost = 'cloud' | 'mac' | 'local';

export interface HandoffRecentMessage {
  role: string;
  text: string;
}

export interface ConversationHandoffCreateRequest {
  conversationId?: string;
  workItemId?: string;
  host: HandoffHost;
  title?: string;
  summary: string;
  recentMessages?: HandoffRecentMessage[];
  targetDeviceId?: string;
  targetPlatform?: AmberRelayTargetPlatform;
}

export interface ConversationHandoffItem {
  id: string;
  conversationId?: string;
  workItemId?: string;
  host: HandoffHost;
  title?: string;
  summary: string;
  recentMessages: HandoffRecentMessage[];
  sourceDeviceId: string;
  sourceDeviceName: string;
  sourcePlatform: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  createdAtMs: number;
  expiresAtMs: number;
  slot?: RemoteGatewaySlot;
  gatewayId?: string;
  pairedDeviceId?: string;
  localExpiresAtMs?: number;
}

export interface ConversationHandoffListResponse {
  items: ConversationHandoffItem[];
  serverTimeMs: number;
}

export interface ConversationHandoffDeleteResponse {
  deleted: boolean;
  id: string;
}

export interface RawHandoffRecentMessage {
  role?: string;
  text?: string;
}

export interface RawConversationHandoffItem {
  id?: string;
  conversationId?: string;
  workItemId?: string;
  host?: string;
  title?: string;
  summary?: string;
  recentMessages?: RawHandoffRecentMessage[];
  sourceDeviceId?: string;
  sourceDeviceName?: string;
  sourcePlatform?: string;
  targetDeviceId?: string;
  targetPlatform?: string;
  createdAtMs?: number;
  expiresAtMs?: number;
}

export interface RawConversationHandoffListResponse {
  items?: RawConversationHandoffItem[];
  serverTimeMs?: number;
}

export interface RawConversationHandoffDeleteResponse {
  deleted?: boolean;
  id?: string;
}

const trimOptional = (raw: string | undefined): string | undefined => {
  if (typeof raw !== 'string') return undefined;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
};

const clipText = (raw: string, maxChars: number): string => {
  const clean: string = raw.trim();
  if (clean.length <= maxChars) return clean;
  return `${clean.substring(0, Math.max(1, maxChars - 1)).trimEnd()}…`;
};

export const normalizeHandoffRecentMessages = (
  raw: RawHandoffRecentMessage[] | undefined,
): HandoffRecentMessage[] => {
  if (!Array.isArray(raw)) return [];
  const out: HandoffRecentMessage[] = [];
  for (let i: number = 0; i < raw.length && out.length < HANDOFF_MAX_RECENT_MESSAGES; i++) {
    const entry: RawHandoffRecentMessage = raw[i];
    if (entry === null || entry === undefined || typeof entry !== 'object') continue;
    const role: string = typeof entry.role === 'string' && entry.role.trim().length > 0
      ? entry.role.trim().toLowerCase()
      : 'user';
    const text: string = typeof entry.text === 'string' ? clipText(entry.text, HANDOFF_MAX_MESSAGE_CHARS) : '';
    if (text.length === 0) continue;
    out.push({ role, text });
  }
  return out;
};

export const normalizeConversationHandoffItem = (
  raw: RawConversationHandoffItem | null | undefined,
  slot?: RemoteGatewaySlot,
): ConversationHandoffItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' ? raw.id.trim() : '';
  const summary: string = typeof raw.summary === 'string' ? clipText(raw.summary, HANDOFF_MAX_SUMMARY_CHARS) : '';
  const host: string = typeof raw.host === 'string' ? raw.host.trim().toLowerCase() : '';
  if (id.length === 0 || summary.length === 0 || (host !== 'cloud' && host !== 'mac' && host !== 'local')) return null;
  if (typeof raw.expiresAtMs !== 'number' || !Number.isFinite(raw.expiresAtMs) || raw.expiresAtMs <= 0) return null;

  const item: ConversationHandoffItem = {
    id,
    host,
    summary,
    recentMessages: normalizeHandoffRecentMessages(raw.recentMessages),
    sourceDeviceId: typeof raw.sourceDeviceId === 'string' ? raw.sourceDeviceId.trim() : '',
    sourceDeviceName: typeof raw.sourceDeviceName === 'string' && raw.sourceDeviceName.trim().length > 0
      ? raw.sourceDeviceName.trim()
      : '其他设备',
    sourcePlatform: typeof raw.sourcePlatform === 'string' && raw.sourcePlatform.trim().length > 0
      ? raw.sourcePlatform.trim().toLowerCase()
      : 'unknown',
    createdAtMs: typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs) && raw.createdAtMs >= 0
      ? Math.floor(raw.createdAtMs) : 0,
    expiresAtMs: Math.floor(raw.expiresAtMs),
  };
  const convId: string | undefined = trimOptional(raw.conversationId);
  if (convId !== undefined) item.conversationId = convId;
  const workItemId: string | undefined = trimOptional(raw.workItemId);
  if (workItemId !== undefined) item.workItemId = workItemId;
  const title: string | undefined = trimOptional(raw.title);
  if (title !== undefined) item.title = title;
  const targetDeviceId: string | undefined = trimOptional(raw.targetDeviceId);
  if (targetDeviceId !== undefined) item.targetDeviceId = targetDeviceId;
  const targetPlatform: string | undefined = trimOptional(raw.targetPlatform);
  if (targetPlatform !== undefined) item.targetPlatform = targetPlatform.toLowerCase();
  if (slot !== undefined) item.slot = slot;
  return item;
};

export const normalizeConversationHandoffListResponse = (
  raw: RawConversationHandoffListResponse | null | undefined,
  slot?: RemoteGatewaySlot,
): ConversationHandoffListResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { items: [], serverTimeMs: 0 };
  }
  const items: ConversationHandoffItem[] = [];
  if (Array.isArray(raw.items)) {
    for (let i: number = 0; i < raw.items.length; i++) {
      const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(raw.items[i], slot);
      if (item !== null) items.push(item);
    }
  }
  const serverTimeMs: number = typeof raw.serverTimeMs === 'number' && Number.isFinite(raw.serverTimeMs) && raw.serverTimeMs >= 0
    ? Math.floor(raw.serverTimeMs) : 0;
  return { items, serverTimeMs };
};

export const validateHandoffCreateRequest = (req: ConversationHandoffCreateRequest): string | null => {
  if (req.host !== 'cloud' && req.host !== 'mac' && req.host !== 'local') {
    return '无效的对话宿主类型';
  }
  if (typeof req.summary !== 'string' || req.summary.trim().length === 0) {
    return '接力摘要不能为空';
  }
  return null;
};

export const buildHandoffCreateRequestFromMessages = (
  conversationId: string,
  title: string,
  host: HandoffHost,
  messages: UIMessage[],
  workItemId?: string,
  targetPlatform?: AmberRelayTargetPlatform,
  targetDeviceId?: string,
): ConversationHandoffCreateRequest => {
  const recent: HandoffRecentMessage[] = [];
  const startIdx: number = Math.max(0, messages.length - HANDOFF_MAX_RECENT_MESSAGES);
  for (let i: number = startIdx; i < messages.length; i++) {
    const m: UIMessage = messages[i];
    if (m.role !== 'user' && m.role !== 'assistant') continue;
    const text: string = clipText(toText(m), HANDOFF_MAX_MESSAGE_CHARS);
    if (text.length === 0) continue;
    recent.push({ role: m.role, text });
  }
  const cleanTitle: string = clipText(title, 160) || '当前对话';
  let summary: string = cleanTitle;
  if (recent.length > 0) {
    const lastText: string = recent[recent.length - 1].text.replace(/\s+/g, ' ');
    summary = clipText(`${cleanTitle}：${lastText}`, HANDOFF_MAX_SUMMARY_CHARS);
  }
  const req: ConversationHandoffCreateRequest = {
    host,
    title: cleanTitle,
    summary,
  };
  if (conversationId.trim().length > 0) req.conversationId = conversationId.trim();
  if (workItemId !== undefined && workItemId.trim().length > 0) req.workItemId = workItemId.trim();
  if (recent.length > 0) req.recentMessages = recent;
  if (targetPlatform !== undefined) req.targetPlatform = targetPlatform;
  if (targetDeviceId !== undefined && targetDeviceId.trim().length > 0) req.targetDeviceId = targetDeviceId.trim();
  return req;
};

export const pickLatestIncomingHandoff = (
  items: ConversationHandoffItem[],
  selfDeviceIds: string[],
  nowMs: number,
  dismissedIds: Set<string>,
): ConversationHandoffItem | null => {
  let latest: ConversationHandoffItem | null = null;
  for (let i: number = 0; i < items.length; i++) {
    const item: ConversationHandoffItem = items[i];
    if (dismissedIds.has(item.id)) continue;
    if (nowMs >= (item.localExpiresAtMs ?? item.expiresAtMs)) continue;
    if (item.sourceDeviceId.length > 0 && selfDeviceIds.indexOf(item.sourceDeviceId) >= 0) continue;
    if (item.targetDeviceId !== undefined) {
      if (item.pairedDeviceId !== undefined
        ? item.targetDeviceId !== item.pairedDeviceId : selfDeviceIds.indexOf(item.targetDeviceId) < 0) continue;
    } else if (item.targetPlatform !== undefined && item.targetPlatform !== 'harmony') {
      continue;
    }
    if (latest === null || item.createdAtMs > latest.createdAtMs) {
      latest = item;
    }
  }
  return latest;
};

export const buildHandoffContinuationDraft = (item: ConversationHandoffItem): string => {
  const lines: string[] = [];
  const titleLabel: string = item.title !== undefined && item.title.length > 0 ? `「${item.title}」` : '这段对话';
  lines.push(`继续来自 ${item.sourceDeviceName} 的${titleLabel}：`);
  lines.push(item.summary);
  if (item.recentMessages.length > 0) {
    const tail: HandoffRecentMessage[] = item.recentMessages.slice(Math.max(0, item.recentMessages.length - 3));
    lines.push('');
    for (let i: number = 0; i < tail.length; i++) {
      if (tail[i].role !== 'user' && tail[i].role !== 'assistant') continue;
      const prefix: string = tail[i].role === 'assistant' ? 'Amber' : '我';
      lines.push(`${prefix}：${tail[i].text}`);
    }
  }
  return lines.join('\n');
};
