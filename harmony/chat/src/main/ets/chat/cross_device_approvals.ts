// cross_device_approvals.ts — #3 Approve Anywhere 跨端统一待批收件箱与异地审批纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { RemoteGatewaySlot } from './gateway_slots.ts';
import type { AskUserQuestion } from './ask_user_questions.ts';
import type { PendingVoiceInteraction } from '../voice/voice_interactive_decision.ts';

export type PendingApprovalKind = 'tool_approval' | 'ask_user';
export type PendingApprovalRiskLevel = 'L1' | 'L2' | 'L3';
export type ApprovalResolveDecision = 'approve' | 'deny' | 'answer';
export type ApprovalResolveStatus =
  | 'approved'
  | 'denied'
  | 'rejected'
  | 'answered'
  | 'already_resolved'
  | 'pending'
  | 'waiting'
  | 'suspended'
  | 'awaiting_local_approval'
  | 'local_approval_required'
  | 'failed'
  | 'deferred'
  | 'remote_l3_suspended'
  | 'remote_l3_approval_suspended'
  | 'remote_approval_suspended'
  | 'expired';

export const isApprovalResolveWaitingOrSuspended = (
  status: string,
): boolean => {
  const norm: string = status.trim().toLowerCase();
  return norm === 'pending'
    || norm === 'waiting'
    || norm === 'suspended'
    || norm === 'awaiting_local_approval'
    || norm === 'local_approval_required'
    || norm === 'deferred'
    || norm === 'remote_l3_suspended'
    || norm === 'remote_l3_approval_suspended'
    || norm === 'remote_approval_suspended';
};

export const isApprovalResolveDeniedOrRejected = (status: string): boolean => {
  const norm: string = status.trim().toLowerCase();
  return norm === 'denied' || norm === 'rejected';
};

export interface PendingApprovalItem {
  id: string;
  kind: PendingApprovalKind;
  sessionId?: string;
  workItemId?: string;
  conversationId?: string;
  toolCallId: string;
  toolName: string;
  detail: string;
  highRisk: boolean;
  riskLevel: PendingApprovalRiskLevel;
  requiresLocalApproval: boolean;
  sourceDeviceId?: string;
  sourcePlatform?: string;
  question?: string;
  options?: string[];
  createdAtMs: number;
  expiresAtMs?: number;
  slot?: RemoteGatewaySlot;
  gatewayId?: string;
  pairedDeviceId?: string;
  localExpiresAtMs?: number;
}

export interface PendingApprovalsListResponse {
  items: PendingApprovalItem[];
  serverTimeMs: number;
}

export interface ApprovalResolveRequest {
  decision: ApprovalResolveDecision;
  answer?: string;
  reason?: string;
  actorDeviceId?: string;
  actorPlatform?: string;
  trustedForeground?: boolean;
  biometricVerified?: boolean;
}

export interface ApprovalResolveResponse {
  resolved: boolean;
  id: string;
  status: ApprovalResolveStatus;
}

export interface RawPendingApprovalItem {
  id?: string;
  kind?: string;
  sessionId?: string;
  workItemId?: string;
  conversationId?: string;
  toolCallId?: string;
  toolName?: string;
  detail?: string;
  highRisk?: boolean;
  riskLevel?: string;
  requiresLocalApproval?: boolean;
  sourceDeviceId?: string;
  sourcePlatform?: string;
  question?: string;
  options?: string[];
  createdAtMs?: number;
  expiresAtMs?: number;
}

export interface RawPendingApprovalsEnvelope {
  items?: RawPendingApprovalItem[];
  serverTimeMs?: number;
}

export interface RawApprovalResolveResponse {
  resolved?: boolean;
  id?: string;
  status?: string;
}

const trimOptionalString = (raw: string | undefined): string | undefined => {
  if (typeof raw !== 'string') return undefined;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : undefined;
};

const normalizeRiskLevel = (raw: string | undefined, highRisk: boolean, requiresLocal: boolean): PendingApprovalRiskLevel => {
  const upper: string = typeof raw === 'string' ? raw.trim().toUpperCase() : '';
  if (requiresLocal) return 'L3';
  if (highRisk) return 'L2';
  if (upper === 'L1' || upper === 'L2') return upper;
  return 'L3';
};

export const normalizePendingApprovalItem = (
  raw: RawPendingApprovalItem | null | undefined,
  slot?: RemoteGatewaySlot,
): PendingApprovalItem | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' ? raw.id.trim() : '';
  if (id.length === 0) return null;
  const kindRaw: string = typeof raw.kind === 'string' ? raw.kind.trim().toLowerCase() : '';
  if (kindRaw !== 'ask_user' && kindRaw !== 'tool_approval') return null;
  const kind: PendingApprovalKind = kindRaw;
  const toolCallId: string = typeof raw.toolCallId === 'string' && raw.toolCallId.trim().length > 0
    ? raw.toolCallId.trim()
    : id;
  const toolName: string = typeof raw.toolName === 'string' && raw.toolName.trim().length > 0
    ? raw.toolName.trim()
    : (kind === 'ask_user' ? 'ask_user' : 'unknown_tool');
  const detail: string = typeof raw.detail === 'string' ? raw.detail.trim() : '';
  const requiresLocalApproval: boolean = raw.requiresLocalApproval === true
    || (typeof raw.riskLevel === 'string' && raw.riskLevel.trim().toUpperCase() === 'L3');
  const highRisk: boolean = raw.highRisk === true || requiresLocalApproval;
  const riskLevel: PendingApprovalRiskLevel = normalizeRiskLevel(raw.riskLevel, highRisk, requiresLocalApproval);
  const createdAtMs: number = typeof raw.createdAtMs === 'number' && Number.isFinite(raw.createdAtMs) && raw.createdAtMs >= 0
    ? Math.floor(raw.createdAtMs)
    : 0;

  const item: PendingApprovalItem = {
    id,
    kind,
    toolCallId,
    toolName,
    detail,
    highRisk,
    riskLevel,
    requiresLocalApproval,
    createdAtMs,
  };

  const sessionId: string | undefined = trimOptionalString(raw.sessionId);
  if (sessionId !== undefined) item.sessionId = sessionId;
  const workItemId: string | undefined = trimOptionalString(raw.workItemId);
  if (workItemId !== undefined) item.workItemId = workItemId;
  const conversationId: string | undefined = trimOptionalString(raw.conversationId);
  if (conversationId !== undefined) item.conversationId = conversationId;
  const sourceDeviceId: string | undefined = trimOptionalString(raw.sourceDeviceId);
  if (sourceDeviceId !== undefined) item.sourceDeviceId = sourceDeviceId;
  const sourcePlatform: string | undefined = trimOptionalString(raw.sourcePlatform);
  if (sourcePlatform !== undefined) item.sourcePlatform = sourcePlatform.toLowerCase();
  const question: string | undefined = trimOptionalString(raw.question);
  if (question !== undefined) item.question = question;
  if (Array.isArray(raw.options)) {
    const cleanOpts: string[] = [];
    for (let i: number = 0; i < raw.options.length; i++) {
      const opt: string = typeof raw.options[i] === 'string' ? raw.options[i].trim() : '';
      if (opt.length > 0) cleanOpts.push(opt);
    }
    if (cleanOpts.length > 0) item.options = cleanOpts;
  }
  if (typeof raw.expiresAtMs === 'number' && Number.isFinite(raw.expiresAtMs) && raw.expiresAtMs > 0) {
    item.expiresAtMs = Math.floor(raw.expiresAtMs);
  }
  if (slot !== undefined) item.slot = slot;
  return item;
};

export const normalizePendingApprovalsResponse = (
  raw: RawPendingApprovalsEnvelope | RawPendingApprovalItem[] | null | undefined,
  slot?: RemoteGatewaySlot,
): PendingApprovalsListResponse => {
  if (raw === null || raw === undefined) {
    return { items: [], serverTimeMs: 0 };
  }
  let list: RawPendingApprovalItem[] = [];
  let serverTimeMs: number = 0;
  if (Array.isArray(raw)) {
    list = raw;
  } else if (typeof raw === 'object') {
    const env: RawPendingApprovalsEnvelope = raw as RawPendingApprovalsEnvelope;
    if (Array.isArray(env.items)) list = env.items;
    if (typeof env.serverTimeMs === 'number' && Number.isFinite(env.serverTimeMs) && env.serverTimeMs >= 0) {
      serverTimeMs = Math.floor(env.serverTimeMs);
    }
  }
  const items: PendingApprovalItem[] = [];
  for (let i: number = 0; i < list.length; i++) {
    const item: PendingApprovalItem | null = normalizePendingApprovalItem(list[i], slot);
    if (item !== null) items.push(item);
  }
  return { items, serverTimeMs };
};

export const normalizeApprovalResolveResponse = (
  raw: RawApprovalResolveResponse | null | undefined,
  fallbackId: string,
): ApprovalResolveResponse | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const id: string = typeof raw.id === 'string' ? raw.id.trim() : '';
  if (id !== fallbackId.trim()) return null;
  const statusRaw: string = typeof raw.status === 'string' ? raw.status.trim().toLowerCase() : '';
  const isWaitingStatus: boolean = isApprovalResolveWaitingOrSuspended(statusRaw);
  const isTerminalStatus: boolean = statusRaw === 'approved'
    || statusRaw === 'denied'
    || statusRaw === 'rejected'
    || statusRaw === 'answered'
    || statusRaw === 'already_resolved'
    || statusRaw === 'expired'
    || statusRaw === 'failed';
  if (!isWaitingStatus && (!isTerminalStatus || (raw.resolved !== true && statusRaw !== 'expired' && statusRaw !== 'failed'))) {
    return null;
  }
  return {
    resolved: raw.resolved === true && !isWaitingStatus,
    id,
    status: statusRaw as ApprovalResolveStatus,
  };
};

export const isPendingApprovalExpired = (item: PendingApprovalItem, nowMs: number): boolean => {
  if (item.localExpiresAtMs !== undefined) return nowMs >= item.localExpiresAtMs;
  if (item.expiresAtMs === undefined || item.expiresAtMs <= 0) return false;
  return nowMs >= item.expiresAtMs;
};

/**
 * 收件箱未做前台生物识别，高风险审批留给具备认证的确认入口。
 */
export const canApprovePendingRemotely = (item: PendingApprovalItem): boolean => {
  if (item.kind === 'ask_user') return true;
  return !item.requiresLocalApproval && !item.highRisk && item.riskLevel !== 'L3';
};

/**
 * D6 拍板（2026-12-04）：在「已配对原生 App + 前台解锁 + 生物识别」三个条件同时满足时，
 * 允许远程批准 L1、L2 以及 requiresLocalApproval=true 的 Mac 本机 L3 操作。
 */
export const canApprovePendingWithBiometrics = (item: PendingApprovalItem): boolean => {
  if (item.kind === 'ask_user') return true;
  return item.kind === 'tool_approval';
};

export const needsBiometricForPendingApproval = (item: PendingApprovalItem): boolean => {
  if (item.kind !== 'tool_approval') return false;
  return item.highRisk || item.requiresLocalApproval || item.riskLevel === 'L2' || item.riskLevel === 'L3';
};

/**
 * 语音通话口头批准边界：高风险、需本机审批或非 L1 一律禁止口头放行，只允许口头拒绝或引导屏幕确认。
 */
export const canApprovePendingByVoice = (item: PendingApprovalItem): boolean => {
  if (item.kind === 'ask_user') return true;
  if (item.requiresLocalApproval || item.highRisk || item.riskLevel !== 'L1') return false;
  return true;
};

export const buildApprovalResolveRequest = (
  decision: ApprovalResolveDecision,
  actorDeviceId?: string,
  answer?: string,
  reason?: string,
  trustedBiometric: boolean = false,
): ApprovalResolveRequest => {
  const req: ApprovalResolveRequest = {
    decision,
    actorPlatform: 'harmony',
  };
  const cleanActor: string | undefined = trimOptionalString(actorDeviceId);
  if (cleanActor !== undefined) req.actorDeviceId = cleanActor;
  if (decision === 'answer') {
    const cleanAnswer: string | undefined = trimOptionalString(answer);
    if (cleanAnswer !== undefined) req.answer = cleanAnswer;
  }
  const cleanReason: string | undefined = trimOptionalString(reason);
  if (cleanReason !== undefined) req.reason = cleanReason;
  if (decision === 'approve' && trustedBiometric) {
    req.trustedForeground = true;
    req.biometricVerified = true;
  }
  return req;
};

export const validateApprovalResolveAction = (
  item: PendingApprovalItem,
  decision: ApprovalResolveDecision,
  answer?: string,
  biometricVerified: boolean = false,
): string | null => {
  if (decision === 'approve') {
    if (item.kind !== 'tool_approval') return '该待办需要作答，请填写或选择回复';
    if (!biometricVerified && !canApprovePendingRemotely(item)) {
      return '此高风险操作需要前台生物识别确认';
    }
    return null;
  }
  if (decision === 'answer') {
    if (item.kind !== 'ask_user') return '工具审批不支持作答，请选择批准或拒绝';
    if (answer === undefined || answer.trim().length === 0) return '回答内容不能为空';
    return null;
  }
  return null;
};

export const mergeDualSlotPendingApprovals = (
  cloudItems: PendingApprovalItem[],
  macItems: PendingApprovalItem[],
  nowMs: number,
): PendingApprovalItem[] => {
  const seen: Map<string, PendingApprovalItem> = new Map<string, PendingApprovalItem>();
  const combined: PendingApprovalItem[] = cloudItems.concat(macItems);
  for (let i: number = 0; i < combined.length; i++) {
    const item: PendingApprovalItem = combined[i];
    if (isPendingApprovalExpired(item, nowMs)) continue;
    const existing: PendingApprovalItem | undefined = seen.get(item.id);
    // When both hosts publish the same approval, keep the more restrictive card and its origin.
    if (existing === undefined
      || (existing.riskLevel !== 'L3' && item.riskLevel === 'L3')
      || (canApprovePendingRemotely(existing) && !canApprovePendingRemotely(item))
      || (canApprovePendingByVoice(existing) && !canApprovePendingByVoice(item))) {
      seen.set(item.id, item);
    }
  }
  const out: PendingApprovalItem[] = Array.from(seen.values());
  out.sort((a: PendingApprovalItem, b: PendingApprovalItem): number => b.createdAtMs - a.createdAtMs);
  return out;
};

export const pendingApprovalSourceLabel = (item: PendingApprovalItem): string => {
  const platform: string = (item.sourcePlatform ?? '').trim().toLowerCase();
  if (platform === 'macos') return 'Mac';
  if (platform === 'ios') return 'iPhone';
  if (platform === 'android') return 'Android';
  if (platform === 'harmony') return '鸿蒙';
  if (item.slot === 'mac') return 'Mac';
  return '云端';
};

/**
 * 将远端跨端待批项投影为语音通话交互模型，复用口头决议解析与高风险拦截。
 */
export const pendingApprovalToVoiceInteraction = (item: PendingApprovalItem): PendingVoiceInteraction => {
  const key: string = `remote-approval:${item.slot ?? 'cloud'}:${item.id}`;
  if (item.kind === 'ask_user') {
    const opts: string[] = item.options !== undefined ? item.options.slice() : [];
    const questionText: string = (item.question ?? item.detail).trim() || '请确认你的选择';
    const q: AskUserQuestion = {
      id: item.id,
      question: questionText,
      selectionType: opts.length > 0 ? 'single' : 'text',
      options: opts,
    };
    return {
      kind: 'ask_user',
      key,
      toolCallId: item.toolCallId,
      toolName: item.toolName,
      locator: { messageId: item.id, partIndex: 0 },
      risk: 'normal',
      highRiskBlocked: false,
      summary: questionText,
      questions: [q],
    };
  }
  const blocked: boolean = !canApprovePendingByVoice(item);
  const summary: string = item.detail.length > 0
    ? `${item.toolName}（${item.detail.length > 60 ? `${item.detail.substring(0, 60)}…` : item.detail}）`
    : item.toolName;
  return {
    kind: 'approval',
    key,
    toolCallId: item.toolCallId,
    toolName: item.toolName,
    locator: { messageId: item.id, partIndex: 0 },
    risk: blocked ? 'high' : 'normal',
    highRiskBlocked: blocked,
    summary,
    questions: [],
  };
};
