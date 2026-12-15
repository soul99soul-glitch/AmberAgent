// cross_device_contract.ts — 跨设备统一合同（§2 新接口、§1 活动列表与 404 兼容降级）纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type { AmberRelayItemMeta } from './cloud_dialogue_contract.ts';
import { normalizeRelayItemMeta } from './cloud_dialogue_contract.ts';
import type { PendingApprovalItem, RawPendingApprovalItem } from './cross_device_approvals.ts';
import { normalizePendingApprovalItem, pendingApprovalSourceLabel } from './cross_device_approvals.ts';
import type { ConversationHandoffItem, RawConversationHandoffItem } from './conversation_handoff.ts';
import { normalizeConversationHandoffItem } from './conversation_handoff.ts';
import type { RemoteGatewaySlot } from './gateway_slots.ts';

// ── §2.1 客户端发起设备调用 (/v2/devices/{targetDeviceId}/calls) ──

export type CrossDeviceCallStatus = 'completed' | 'pending' | 'failed';

export interface CrossDeviceCallRequest {
  tool: string;
  arguments: JsonObject;
  waitSeconds?: number;
  conversationId?: string;
}

export interface CrossDeviceCallError {
  code: string;
  message: string;
}

export interface CrossDeviceCallResponse {
  callId: string;
  status: CrossDeviceCallStatus;
  result: JsonValue | null;
  error: CrossDeviceCallError | null;
}

export interface RawCrossDeviceCallError {
  code?: string;
  message?: string;
}

export interface RawCrossDeviceCallResponse {
  callId?: string;
  status?: string;
  result?: JsonValue;
  error?: RawCrossDeviceCallError | null;
}

export const normalizeCrossDeviceCallResponse = (
  raw: RawCrossDeviceCallResponse | null | undefined,
): CrossDeviceCallResponse | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const callId: string = typeof raw.callId === 'string' ? raw.callId.trim() : '';
  const statusRaw: string = typeof raw.status === 'string' ? raw.status.trim().toLowerCase() : '';
  if (statusRaw !== 'completed' && statusRaw !== 'pending' && statusRaw !== 'failed') return null;
  let error: CrossDeviceCallError | null = null;
  if (raw.error !== null && raw.error !== undefined && typeof raw.error === 'object') {
    const code: string = typeof raw.error.code === 'string' ? raw.error.code.trim() : 'call_failed';
    const message: string = typeof raw.error.message === 'string' && raw.error.message.trim().length > 0
      ? raw.error.message.trim()
      : '远程设备执行失败';
    error = { code, message };
  }
  return {
    callId,
    status: statusRaw,
    result: raw.result !== undefined ? raw.result : null,
    error,
  };
};

// ── §2.4 跨设备事件汇总 (/v2/cross-device/inbox) ──

export interface CrossDeviceCallReceipt {
  callId: string;
  targetDeviceId: string;
  targetDeviceName: string;
  tool: string;
  status: CrossDeviceCallStatus;
  result: JsonValue | null;
  error: CrossDeviceCallError | null;
  createdAtMs: number;
}

export interface RawCrossDeviceCallReceipt {
  callId?: string;
  targetDeviceId?: string;
  targetDeviceName?: string;
  tool?: string;
  status?: string;
  result?: JsonValue;
  error?: RawCrossDeviceCallError | null;
  createdAtMs?: number;
  createdAt?: number;
}

export interface RawCrossDeviceInboxResponse {
  now?: number;
  approvals?: RawPendingApprovalItem[];
  handoffs?: RawConversationHandoffItem[];
  relayItems?: Partial<AmberRelayItemMeta>[];
  callReceipts?: RawCrossDeviceCallReceipt[];
}

export interface CrossDeviceInboxResponse {
  now: number;
  approvals: PendingApprovalItem[];
  handoffs: ConversationHandoffItem[];
  relayItems: AmberRelayItemMeta[];
  callReceipts: CrossDeviceCallReceipt[];
}

export const normalizeCrossDeviceCallReceipt = (
  raw: RawCrossDeviceCallReceipt | null | undefined,
): CrossDeviceCallReceipt | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const base: CrossDeviceCallResponse | null = normalizeCrossDeviceCallResponse(raw);
  if (base === null || base.callId.length === 0) return null;
  const tsRaw: number | undefined = raw.createdAtMs ?? raw.createdAt;
  const createdAtMs: number = typeof tsRaw === 'number' && Number.isFinite(tsRaw) && tsRaw > 0
    ? Math.floor(tsRaw)
    : Date.now();
  return {
    callId: base.callId,
    targetDeviceId: typeof raw.targetDeviceId === 'string' ? raw.targetDeviceId.trim() : '',
    targetDeviceName: typeof raw.targetDeviceName === 'string' && raw.targetDeviceName.trim().length > 0
      ? raw.targetDeviceName.trim()
      : '远端设备',
    tool: typeof raw.tool === 'string' ? raw.tool.trim() : '',
    status: base.status,
    result: base.result,
    error: base.error,
    createdAtMs,
  };
};

export const normalizeCrossDeviceInboxResponse = (
  raw: RawCrossDeviceInboxResponse | null | undefined,
  slot: RemoteGatewaySlot = 'cloud',
): CrossDeviceInboxResponse => {
  if (raw === null || raw === undefined || typeof raw !== 'object') {
    return { now: 0, approvals: [], handoffs: [], relayItems: [], callReceipts: [] };
  }
  const now: number = typeof raw.now === 'number' && Number.isFinite(raw.now) && raw.now >= 0
    ? Math.floor(raw.now)
    : 0;
  const approvals: PendingApprovalItem[] = [];
  const seenApprovals: Set<string> = new Set<string>();
  if (Array.isArray(raw.approvals)) {
    for (let i: number = 0; i < raw.approvals.length; i++) {
      const item: PendingApprovalItem | null = normalizePendingApprovalItem(raw.approvals[i], slot);
      if (item !== null && !seenApprovals.has(item.id)) {
        seenApprovals.add(item.id);
        approvals.push(item);
      }
    }
  }
  const handoffs: ConversationHandoffItem[] = [];
  const seenHandoffs: Set<string> = new Set<string>();
  if (Array.isArray(raw.handoffs)) {
    for (let i: number = 0; i < raw.handoffs.length; i++) {
      const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(raw.handoffs[i], slot);
      if (item !== null && !seenHandoffs.has(item.id)) {
        seenHandoffs.add(item.id);
        handoffs.push(item);
      }
    }
  }
  const relayItems: AmberRelayItemMeta[] = [];
  const seenRelays: Set<string> = new Set<string>();
  if (Array.isArray(raw.relayItems)) {
    for (let i: number = 0; i < raw.relayItems.length; i++) {
      const item: AmberRelayItemMeta | null = normalizeRelayItemMeta(raw.relayItems[i]);
      if (item !== null && !seenRelays.has(item.id)) {
        seenRelays.add(item.id);
        relayItems.push(item);
      }
    }
  }
  const callReceipts: CrossDeviceCallReceipt[] = [];
  const seenCalls: Set<string> = new Set<string>();
  if (Array.isArray(raw.callReceipts)) {
    for (let i: number = 0; i < raw.callReceipts.length; i++) {
      const item: CrossDeviceCallReceipt | null = normalizeCrossDeviceCallReceipt(raw.callReceipts[i]);
      const dedupeKey: string = item !== null ? `${item.callId}:${item.status}` : '';
      if (item !== null && !seenCalls.has(dedupeKey)) {
        seenCalls.add(dedupeKey);
        callReceipts.push(item);
      }
    }
  }
  return { now, approvals, handoffs, relayItems, callReceipts };
};

/**
 * 按事件 ID 跨轮询去重：云端 /v2/cross-device/inbox 会重放游标所在那一毫秒内的事件，
 * 客户端据此丢弃已处理过的重复事件，同时允许同一 callId 的状态跃迁（pending -> completed/failed）。
 */
export class CrossDeviceInboxDeduper {
  private maxEntries: number;
  private seenKeys: string[] = [];
  private seenSet: Set<string> = new Set<string>();

  constructor(maxEntries: number = 512, seenKeys: string[] = []) {
    this.maxEntries = Math.max(32, Math.floor(maxEntries));
    for (const key of seenKeys.slice(-this.maxEntries)) this.remember(key);
  }

  eventKeys(): string[] {
    return this.seenKeys.slice();
  }

  reset(): void {
    this.seenKeys = [];
    this.seenSet.clear();
  }

  private remember(key: string): boolean {
    if (this.seenSet.has(key)) return false;
    this.seenSet.add(key);
    this.seenKeys.push(key);
    while (this.seenKeys.length > this.maxEntries) {
      const oldest: string | undefined = this.seenKeys.shift();
      if (oldest !== undefined) this.seenSet.delete(oldest);
    }
    return true;
  }

  filterNewEvents(inbox: CrossDeviceInboxResponse): CrossDeviceInboxResponse {
    const approvals: PendingApprovalItem[] = [];
    for (let i: number = 0; i < inbox.approvals.length; i++) {
      const a: PendingApprovalItem = inbox.approvals[i];
      if (this.remember(`approval:${a.slot ?? 'cloud'}:${a.id}`)) approvals.push(a);
    }
    const handoffs: ConversationHandoffItem[] = [];
    for (let i: number = 0; i < inbox.handoffs.length; i++) {
      const h: ConversationHandoffItem = inbox.handoffs[i];
      if (this.remember(`handoff:${h.id}`)) handoffs.push(h);
    }
    const relayItems: AmberRelayItemMeta[] = [];
    for (let i: number = 0; i < inbox.relayItems.length; i++) {
      const r: AmberRelayItemMeta = inbox.relayItems[i];
      if (this.remember(`relay:${r.id}`)) relayItems.push(r);
    }
    const callReceipts: CrossDeviceCallReceipt[] = [];
    for (let i: number = 0; i < inbox.callReceipts.length; i++) {
      const c: CrossDeviceCallReceipt = inbox.callReceipts[i];
      if (this.remember(`call:${c.callId}:${c.status}`)) callReceipts.push(c);
    }
    return {
      now: inbox.now,
      approvals,
      handoffs,
      relayItems,
      callReceipts,
    };
  }
}

// ── 404 兼容降级状态模型（云端旧版本返回 404 时隐藏对应按钮、不报错） ──

export type CrossDeviceApiFeature =
  | 'inbox'
  | 'deviceCalls'
  | 'screenPeek'
  | 'handoff'
  | 'relay'
  | 'sse'
  | 'lanTicket'
  | 'screenRecord';

export interface CrossDeviceApiSupportState {
  inbox: boolean;
  deviceCalls: boolean;
  screenPeek: boolean;
  handoff: boolean;
  relay: boolean;
  sse: boolean;
  lanTicket: boolean;
  screenRecord: boolean;
}

export const defaultCrossDeviceApiSupport = (): CrossDeviceApiSupportState => ({
  inbox: true,
  deviceCalls: true,
  screenPeek: true,
  handoff: true,
  relay: true,
  sse: true,
  lanTicket: true,
  screenRecord: true,
});

export const isCrossDeviceEndpointUnsupportedStatus = (statusCode: number): boolean =>
  statusCode === 404 || statusCode === 405 || statusCode === 501;

export const markCrossDeviceFeatureUnsupported = (
  state: CrossDeviceApiSupportState,
  feature: CrossDeviceApiFeature,
): CrossDeviceApiSupportState => ({
  inbox: feature === 'inbox' ? false : state.inbox,
  deviceCalls: feature === 'deviceCalls' ? false : state.deviceCalls,
  screenPeek: feature === 'screenPeek' ? false : state.screenPeek,
  handoff: feature === 'handoff' ? false : state.handoff,
  relay: feature === 'relay' ? false : state.relay,
  sse: feature === 'sse' ? false : state.sse,
  lanTicket: feature === 'lanTicket' ? false : state.lanTicket,
  screenRecord: feature === 'screenRecord' ? false : state.screenRecord,
});

// ── 设备能力判断与人话展示 ──

export const deviceSupportsScreenPeek = (
  capabilities: ReadonlyArray<string>,
  apiSupport: CrossDeviceApiSupportState,
): boolean => {
  if (!apiSupport.screenPeek) return false;
  for (let i: number = 0; i < capabilities.length; i++) {
    const cap: string = capabilities[i].trim();
    if (cap === 'screen.snapshot' || cap === 'android_virtual_screen_screenshot' || cap === 'screen_peek') {
      return true;
    }
  }
  return false;
};

export const deviceSupportsScreenRecord = (
  capabilities: ReadonlyArray<string>,
  apiSupport: CrossDeviceApiSupportState,
): boolean => {
  if (!apiSupport.screenRecord || !apiSupport.deviceCalls) return false;
  for (let i: number = 0; i < capabilities.length; i++) {
    const cap: string = capabilities[i].trim();
    if (cap === 'screen.record') {
      return true;
    }
  }
  return false;
};

export const deviceSupportsSendFile = (apiSupport: CrossDeviceApiSupportState): boolean =>
  apiSupport.relay;

export const deviceSupportsHandoff = (apiSupport: CrossDeviceApiSupportState): boolean =>
  apiSupport.handoff;

export const humanCapabilityLabel = (capability: string): string => {
  const clean: string = capability.trim();
  if (clean === 'device_wake') return '唤醒设备';
  if (clean === 'device_status') return '设备状态';
  if (clean === 'device_clipboard_read' || clean === 'device_clipboard_write') return '跨端剪贴板';
  if (clean === 'device_media_search' || clean === 'device_media_latest' || clean === 'device_media_read') return 'Amber 图片';
  if (clean === 'screen.snapshot' || clean === 'android_virtual_screen_screenshot') return '查看屏幕';
  if (clean === 'screen.record') return '录制屏幕';
  if (clean === 'android_virtual_screen_run') return '虚拟屏操作';
  if (clean === 'mac_run_task') return '执行电脑任务';
  if (clean === 'mac_schedule_control') return '定时任务管理';
  if (clean === 'mac_open_url') return '打开网页';
  return '其他能力';
};

export const humanPlatformLabel = (platform: string): string => {
  const lower: string = platform.trim().toLowerCase();
  if (lower === 'macos') return 'Mac';
  if (lower === 'ios') return 'iPhone';
  if (lower === 'android') return 'Android';
  if (lower === 'harmony') return '鸿蒙';
  return '其他设备';
};

// ── §1 最近跨设备活动（最多 5 条，合并审批 / 接力 / 快传 / 设备调用） ──

export type CrossDeviceActivityKind = 'approval' | 'handoff' | 'relay' | 'call';

export interface CrossDeviceActivityItem {
  id: string;
  kind: CrossDeviceActivityKind;
  title: string;
  subtitle: string;
  createdAtMs: number;
}

export const buildRecentCrossDeviceActivities = (
  approvals: PendingApprovalItem[],
  handoffs: ConversationHandoffItem[],
  relayItems: AmberRelayItemMeta[],
  callReceipts: CrossDeviceCallReceipt[],
  limit: number = 5,
): CrossDeviceActivityItem[] => {
  const items: CrossDeviceActivityItem[] = [];
  for (let i: number = 0; i < approvals.length; i++) {
    const a: PendingApprovalItem = approvals[i];
    items.push({
      id: `approval:${a.id}`,
      kind: 'approval',
      title: `审批 · ${pendingApprovalSourceLabel(a)}`,
      subtitle: a.question ?? (a.detail || a.toolName),
      createdAtMs: a.createdAtMs,
    });
  }
  for (let i: number = 0; i < handoffs.length; i++) {
    const h: ConversationHandoffItem = handoffs[i];
    items.push({
      id: `handoff:${h.id}`,
      kind: 'handoff',
      title: `接力 · 来自 ${h.sourceDeviceName}`,
      subtitle: h.summary,
      createdAtMs: h.createdAtMs,
    });
  }
  for (let i: number = 0; i < relayItems.length; i++) {
    const r: AmberRelayItemMeta = relayItems[i];
    const label: string = r.filename ?? r.textPreview ?? (r.kind === 'image' ? '图片' : '文件');
    items.push({
      id: `relay:${r.id}`,
      kind: 'relay',
      title: `快传 · 来自 ${r.sourceDeviceName}`,
      subtitle: label,
      createdAtMs: r.createdAtMs,
    });
  }
  for (let i: number = 0; i < callReceipts.length; i++) {
    const c: CrossDeviceCallReceipt = callReceipts[i];
    const statusLabel: string = c.status === 'completed' ? '已完成' : (c.status === 'failed' ? '未完成' : '处理中');
    items.push({
      id: `call:${c.callId}`,
      kind: 'call',
      title: `调用 · ${c.targetDeviceName}`,
      subtitle: `${humanCapabilityLabel(c.tool || '远程能力')} · ${statusLabel}`,
      createdAtMs: c.createdAtMs,
    });
  }
  items.sort((a: CrossDeviceActivityItem, b: CrossDeviceActivityItem): number => b.createdAtMs - a.createdAtMs);
  return items.slice(0, Math.max(1, limit));
};
