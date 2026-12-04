// agent_soul — 跨端统一「形象人设」(AgentSoul)存储、快照历史、冲突备份与常驻自塑工具(C-SOUL-V1.1)
//
// 职责边界:
//   - 与底层诚实执行守则(DEFAULT_AGENT_SOUL_MARKDOWN / agents.md)严格解耦;
//   - 统一长度上限 64/200/32_000(userAddressing<=32, avatarPresetId<=48),clamp 只用于用户输入,
//     应用远端内容与读盘恢复一律不截断(不变量 I4);
//   - 按 gatewayId 持久化 syncedRevision(只存服务端值)、pendingPush、syncedGatewayId、
//     originGatewayId、conflictBackup(独立冲突备份槽,不被远端 history 覆盖);
//   - 提供常驻工具 agent_soul_get 与 agent_soul_update(无需审批、不可被 tool_search 隐藏);
//   - 提供与 amberd /v2/soul 对齐的纯状态合并函数(首次接入规则 + 409 冲突备份 + 防回环 I1)。

import type { JsonObject, JsonValue } from './json.ts';
import { newId } from './ids.ts';
import type { KeyValueStore } from './kv_store.ts';
import type { UIMessagePart } from './message.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';

export const AGENT_SOUL_STORAGE_KEY: string = 'agent_soul_store_v1';
export const DEFAULT_AGENT_SOUL_NAME: string = 'Amber';
export const MAX_AGENT_SOUL_HISTORY: number = 8;
export const MAX_AGENT_SOUL_NAME_CHARS: number = 64;
export const MAX_AGENT_SOUL_TAGLINE_CHARS: number = 200;
export const MAX_AGENT_SOUL_MARKDOWN_CHARS: number = 32000;
export const MAX_AGENT_SOUL_USER_ADDRESSING_CHARS: number = 32;
export const MAX_AGENT_SOUL_AVATAR_PRESET_CHARS: number = 48;

export const AGENT_SOUL_GET_TOOL_NAME: string = 'agent_soul_get';
export const AGENT_SOUL_UPDATE_TOOL_NAME: string = 'agent_soul_update';

export type AgentSoulConflictReason = 'conflict_409' | 'gateway_switch' | 'first_connect';

export interface AgentSoulHistoryEntry {
  id: string;
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing: string;
  avatarPresetId: string;
  updatedAtMs: number;
  source: string;
}

export interface AgentSoulDraft {
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing: string;
  avatarPresetId: string;
  isDefault: boolean;
  updatedAtMs: number;
  source: string;
  backedUpAtMs: number;
  reason: AgentSoulConflictReason;
}

export interface RemoteAgentSoulHistoryEntry {
  id?: string;
  displayName?: string;
  tagline?: string;
  soulMarkdown?: string;
  userAddressing?: string;
  avatarPresetId?: string;
  updatedAtMs?: number;
  source?: string;
}

export interface RemoteAgentSoulPayload {
  revision: number;
  updatedAtMs?: number;
  displayName?: string;
  tagline?: string;
  soulMarkdown?: string;
  userAddressing?: string;
  avatarPresetId?: string;
  isDefault?: boolean;
  source?: string;
  history?: RemoteAgentSoulHistoryEntry[];
}

export interface AgentSoulState {
  revision: number;
  updatedAtMs: number;
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing: string;
  avatarPresetId: string;
  isDefault: boolean;
  source: string;
  history: AgentSoulHistoryEntry[];
  /** 只存服务端 revision 值,本地编辑绝不修改(C-SOUL-V1.1) */
  syncedRevision: number;
  /** 兼容别名,始终与 syncedRevision 保持一致 */
  localLastSyncedRevision: number;
  /** 是否存在待推送到云端的本地变更 */
  pendingPush: boolean;
  /** 待推送本地变更的写入来源 */
  pendingPushSource: string;
  syncedGatewayId: string | null;
  originGatewayId: string | null;
  /** 独立冲突备份槽:409 冲突或跨网关/首次接入采用云端时暂存本机草稿,不被远端 history 覆盖 */
  conflictBackup: AgentSoulDraft | null;
}

export interface AgentSoulUpdatePatch {
  displayName?: string | null;
  tagline?: string | null;
  soulMarkdown?: string | null;
  userAddressing?: string | null;
  avatarPresetId?: string | null;
  source: string;
  nowMs?: number;
}

export interface AgentSoulMutationResult {
  state: AgentSoulState;
  changed: boolean;
}

export interface AgentSoulRemoteApplyResult {
  state: AgentSoulState;
  applied: boolean;
  shouldSeedRemote: boolean;
  conflictBackedUp: boolean;
}

export interface AgentSoulCoreToolsDeps {
  getState: () => Promise<AgentSoulState>;
  updateFromChat: (patch: AgentSoulUpdatePatch) => Promise<AgentSoulMutationResult>;
  resetFromChat: () => Promise<AgentSoulMutationResult>;
}

const stripControlSingleLine = (raw: string): string =>
  raw.replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, ' ').replace(/\s+/g, ' ').trim();

const clampChars = (text: string, maxChars: number): string => {
  if (text.length <= maxChars) return text;
  // CloudSoulStore 使用 Kotlin String.take，以 UTF-16 计数；边界处保留完整代理对。
  const lastUnit: number = text.charCodeAt(maxChars - 1);
  return text.slice(0, lastUnit >= 0xd800 && lastUnit <= 0xdbff ? maxChars - 1 : maxChars);
};

// 远端和本机存档保留原文。用户只改签名时，后续 PUT 也不能改写其他字段的空白。
const readSoulText = (value: string | undefined, fallback: string = ''): string =>
  typeof value === 'string' && value.length > 0 ? value : fallback;

// ===== 用户输入归一化(按统一上限 clamp: 64/200/32_000/32/48) =====

export const normalizeAgentSoulDisplayName = (raw: string): string => {
  const cleaned: string = stripControlSingleLine(raw);
  if (cleaned.length === 0) return DEFAULT_AGENT_SOUL_NAME;
  return clampChars(cleaned, MAX_AGENT_SOUL_NAME_CHARS);
};

export const normalizeAgentSoulTagline = (raw: string): string => {
  const cleaned: string = stripControlSingleLine(raw);
  if (cleaned.length === 0) return '';
  return clampChars(cleaned, MAX_AGENT_SOUL_TAGLINE_CHARS);
};

export const normalizeAgentSoulMarkdown = (raw: string): string => {
  const normalized: string = raw.replace(/\r\n/g, '\n').replace(/\r/g, '\n').trim();
  if (normalized.length === 0) return '';
  return clampChars(normalized, MAX_AGENT_SOUL_MARKDOWN_CHARS);
};

export const normalizeAgentSoulUserAddressing = (raw: string): string => {
  const cleaned: string = stripControlSingleLine(raw);
  if (cleaned.length === 0) return '';
  return clampChars(cleaned, MAX_AGENT_SOUL_USER_ADDRESSING_CHARS);
};

export const normalizeAgentSoulAvatarPresetId = (raw: string): string => {
  const cleaned: string = stripControlSingleLine(raw);
  if (cleaned.length === 0) return '';
  return clampChars(cleaned, MAX_AGENT_SOUL_AVATAR_PRESET_CHARS);
};

// 两处人设表单都会回传未改字段，仅规范化实际修改的内容。
const changedInput = (input: string | null | undefined, current: string, normalize: (raw: string) => string): string =>
  typeof input === 'string' && input !== current ? normalize(input) : current;

export const computeIsAgentSoulDefault = (
  displayName: string,
  tagline: string,
  soulMarkdown: string,
  userAddressing: string = '',
  avatarPresetId: string = '',
): boolean =>
  displayName === DEFAULT_AGENT_SOUL_NAME
  && tagline.length === 0
  && soulMarkdown.length === 0
  && userAddressing.length === 0
  && avatarPresetId.length === 0;

export const defaultAgentSoulState = (): AgentSoulState => ({
  revision: 0,
  updatedAtMs: 0,
  displayName: DEFAULT_AGENT_SOUL_NAME,
  tagline: '',
  soulMarkdown: '',
  userAddressing: '',
  avatarPresetId: '',
  isDefault: true,
  source: 'default',
  history: [],
  syncedRevision: 0,
  localLastSyncedRevision: 0,
  pendingPush: false,
  pendingPushSource: 'harmony_ui',
  syncedGatewayId: null,
  originGatewayId: null,
  conflictBackup: null,
});

const cloneHistoryEntry = (entry: AgentSoulHistoryEntry): AgentSoulHistoryEntry => ({
  id: entry.id,
  displayName: entry.displayName,
  tagline: entry.tagline,
  soulMarkdown: entry.soulMarkdown,
  userAddressing: entry.userAddressing,
  avatarPresetId: entry.avatarPresetId,
  updatedAtMs: entry.updatedAtMs,
  source: entry.source,
});

const cloneDraft = (draft: AgentSoulDraft | null): AgentSoulDraft | null => {
  if (draft === null) return null;
  return {
    displayName: draft.displayName,
    tagline: draft.tagline,
    soulMarkdown: draft.soulMarkdown,
    userAddressing: draft.userAddressing,
    avatarPresetId: draft.avatarPresetId,
    isDefault: draft.isDefault,
    updatedAtMs: draft.updatedAtMs,
    source: draft.source,
    backedUpAtMs: draft.backedUpAtMs,
    reason: draft.reason,
  };
};

export const cloneAgentSoulState = (state: AgentSoulState): AgentSoulState => ({
  revision: state.revision,
  updatedAtMs: state.updatedAtMs,
  displayName: state.displayName,
  tagline: state.tagline,
  soulMarkdown: state.soulMarkdown,
  userAddressing: state.userAddressing,
  avatarPresetId: state.avatarPresetId,
  isDefault: state.isDefault,
  source: state.source,
  history: state.history.map(cloneHistoryEntry),
  syncedRevision: state.syncedRevision,
  localLastSyncedRevision: state.syncedRevision,
  pendingPush: state.pendingPush,
  pendingPushSource: state.pendingPushSource,
  syncedGatewayId: state.syncedGatewayId,
  originGatewayId: state.originGatewayId,
  conflictBackup: cloneDraft(state.conflictBackup),
});

interface PersonaContentTuple {
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing: string;
  avatarPresetId: string;
}

const samePersonaContent = (a: PersonaContentTuple, b: PersonaContentTuple): boolean =>
  a.displayName === b.displayName
  && a.tagline === b.tagline
  && a.soulMarkdown === b.soulMarkdown
  && a.userAddressing === b.userAddressing
  && a.avatarPresetId === b.avatarPresetId;

const buildConflictBackupFromState = (
  state: AgentSoulState,
  reason: AgentSoulConflictReason,
  nowMs?: number,
): AgentSoulDraft => ({
  displayName: state.displayName,
  tagline: state.tagline,
  soulMarkdown: state.soulMarkdown,
  userAddressing: state.userAddressing,
  avatarPresetId: state.avatarPresetId,
  isDefault: state.isDefault,
  updatedAtMs: state.updatedAtMs,
  source: state.source,
  backedUpAtMs: nowMs !== undefined ? Math.max(0, Math.floor(nowMs)) : Date.now(),
  reason,
});

const normalizeHistoryList = (
  rawList: RemoteAgentSoulHistoryEntry[] | AgentSoulHistoryEntry[] | null | undefined,
): AgentSoulHistoryEntry[] => {
  if (!Array.isArray(rawList)) return [];
  const result: AgentSoulHistoryEntry[] = [];
  for (const item of rawList) {
    if (item === null || item === undefined || typeof item !== 'object') continue;
    const displayName: string = readSoulText(item.displayName, DEFAULT_AGENT_SOUL_NAME);
    const tagline: string = readSoulText(item.tagline);
    const soulMarkdown: string = readSoulText(item.soulMarkdown);
    const userAddressing: string = readSoulText(item.userAddressing);
    const avatarPresetId: string = readSoulText(item.avatarPresetId);
    if (computeIsAgentSoulDefault(displayName, tagline, soulMarkdown, userAddressing, avatarPresetId)) continue;
    const candidate: PersonaContentTuple = {
      displayName, tagline, soulMarkdown, userAddressing, avatarPresetId,
    };
    const duplicate: boolean = result.some((existing: AgentSoulHistoryEntry): boolean =>
      samePersonaContent(existing, candidate));
    if (duplicate) continue;
    const updatedAtMs: number = typeof item.updatedAtMs === 'number' && Number.isFinite(item.updatedAtMs)
      ? Math.max(0, Math.floor(item.updatedAtMs))
      : 0;
    const id: string = typeof item.id === 'string' && item.id.trim().length > 0
      ? item.id.trim()
      : `soul-hist-${updatedAtMs}-${newId().slice(0, 8)}`;
    const source: string = typeof item.source === 'string' && item.source.trim().length > 0
      ? item.source.trim()
      : 'harmony_ui';
    result.push({
      id,
      displayName,
      tagline,
      soulMarkdown,
      userAddressing,
      avatarPresetId,
      updatedAtMs,
      source,
    });
    if (result.length >= MAX_AGENT_SOUL_HISTORY) break;
  }
  return result;
};

const pushCurrentToHistory = (
  existingHistory: AgentSoulHistoryEntry[],
  current: AgentSoulState,
  excludeContent?: PersonaContentTuple,
): AgentSoulHistoryEntry[] => {
  const next: AgentSoulHistoryEntry[] = [];
  if (!current.isDefault) {
    const matchesExcluded: boolean = excludeContent !== undefined && samePersonaContent(current, excludeContent);
    if (!matchesExcluded) {
      const ts: number = current.updatedAtMs > 0 ? current.updatedAtMs : Date.now();
      next.push({
        id: `soul-hist-${ts}-${newId().slice(0, 8)}`,
        displayName: current.displayName,
        tagline: current.tagline,
        soulMarkdown: current.soulMarkdown,
        userAddressing: current.userAddressing,
        avatarPresetId: current.avatarPresetId,
        updatedAtMs: ts,
        source: current.source,
      });
    }
  }
  for (const entry of existingHistory) {
    if (next.length >= MAX_AGENT_SOUL_HISTORY) break;
    if (excludeContent !== undefined && samePersonaContent(entry, excludeContent)) {
      continue;
    }
    const dup: boolean = next.some((e: AgentSoulHistoryEntry): boolean => samePersonaContent(e, entry));
    if (!dup) next.push(cloneHistoryEntry(entry));
  }
  return next.slice(0, MAX_AGENT_SOUL_HISTORY);
};

interface PersistedAgentSoulDraftJson {
  displayName?: string;
  tagline?: string;
  soulMarkdown?: string;
  userAddressing?: string;
  avatarPresetId?: string;
  isDefault?: boolean;
  updatedAtMs?: number;
  source?: string;
  backedUpAtMs?: number;
  reason?: string;
}

interface PersistedAgentSoulJson {
  revision?: number;
  updatedAtMs?: number;
  displayName?: string;
  tagline?: string;
  soulMarkdown?: string;
  userAddressing?: string;
  avatarPresetId?: string;
  isDefault?: boolean;
  source?: string;
  history?: RemoteAgentSoulHistoryEntry[];
  syncedRevision?: number;
  localLastSyncedRevision?: number;
  pendingPush?: boolean;
  pendingPushSource?: string;
  syncedGatewayId?: string | null;
  originGatewayId?: string | null;
  conflictBackup?: PersistedAgentSoulDraftJson | null;
}

const normalizeGatewayId = (raw: string | null | undefined): string | null => {
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
};

const normalizeConflictReason = (raw: string | undefined): AgentSoulConflictReason => {
  if (raw === 'conflict_409' || raw === 'gateway_switch' || raw === 'first_connect') return raw;
  return 'conflict_409';
};

const parseConflictBackup = (raw: PersistedAgentSoulDraftJson | null | undefined): AgentSoulDraft | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const displayName: string = readSoulText(raw.displayName, DEFAULT_AGENT_SOUL_NAME);
  const tagline: string = readSoulText(raw.tagline);
  const soulMarkdown: string = readSoulText(raw.soulMarkdown);
  const userAddressing: string = readSoulText(raw.userAddressing);
  const avatarPresetId: string = readSoulText(raw.avatarPresetId);
  const isDefault: boolean = computeIsAgentSoulDefault(
    displayName, tagline, soulMarkdown, userAddressing, avatarPresetId,
  );
  const updatedAtMs: number = typeof raw.updatedAtMs === 'number' && Number.isFinite(raw.updatedAtMs)
    ? Math.max(0, Math.floor(raw.updatedAtMs))
    : 0;
  const backedUpAtMs: number = typeof raw.backedUpAtMs === 'number' && Number.isFinite(raw.backedUpAtMs)
    ? Math.max(0, Math.floor(raw.backedUpAtMs))
    : 0;
  const source: string = typeof raw.source === 'string' && raw.source.trim().length > 0
    ? raw.source.trim()
    : (isDefault ? 'default' : 'harmony_ui');
  return {
    displayName,
    tagline,
    soulMarkdown,
    userAddressing,
    avatarPresetId,
    isDefault,
    updatedAtMs,
    source,
    backedUpAtMs,
    reason: normalizeConflictReason(raw.reason),
  };
};

export const parseAgentSoulState = (raw: string | null): AgentSoulState => {
  if (raw === null || raw.trim().length === 0) return defaultAgentSoulState();
  try {
    const parsed: PersistedAgentSoulJson = JSON.parse(raw) as PersistedAgentSoulJson;
    if (parsed === null || typeof parsed !== 'object') return defaultAgentSoulState();
    // 读盘不截断,保留此前从远端同步下来的完整内容(不变量 I4)
    const displayName: string = readSoulText(parsed.displayName, DEFAULT_AGENT_SOUL_NAME);
    const tagline: string = readSoulText(parsed.tagline);
    const soulMarkdown: string = readSoulText(parsed.soulMarkdown);
    const userAddressing: string = readSoulText(parsed.userAddressing);
    const avatarPresetId: string = readSoulText(parsed.avatarPresetId);
    const isDefault: boolean = computeIsAgentSoulDefault(
      displayName, tagline, soulMarkdown, userAddressing, avatarPresetId,
    );
    const revision: number = typeof parsed.revision === 'number' && Number.isFinite(parsed.revision)
      ? Math.max(0, Math.floor(parsed.revision))
      : 0;
    const updatedAtMs: number = typeof parsed.updatedAtMs === 'number' && Number.isFinite(parsed.updatedAtMs)
      ? Math.max(0, Math.floor(parsed.updatedAtMs))
      : 0;
    let syncedRevision: number = revision;
    if (typeof parsed.syncedRevision === 'number' && Number.isFinite(parsed.syncedRevision)) {
      syncedRevision = Math.max(0, Math.floor(parsed.syncedRevision));
    } else if (typeof parsed.localLastSyncedRevision === 'number' && Number.isFinite(parsed.localLastSyncedRevision)) {
      syncedRevision = Math.max(0, Math.floor(parsed.localLastSyncedRevision));
    }
    const pendingPush: boolean = parsed.pendingPush === true;
    const pendingPushSource: string = typeof parsed.pendingPushSource === 'string'
      && parsed.pendingPushSource.trim().length > 0
      ? parsed.pendingPushSource.trim()
      : 'harmony_ui';
    const syncedGatewayId: string | null = normalizeGatewayId(parsed.syncedGatewayId);
    const originGatewayId: string | null = normalizeGatewayId(parsed.originGatewayId);
    const source: string = typeof parsed.source === 'string' && parsed.source.trim().length > 0
      ? parsed.source.trim()
      : (isDefault ? 'default' : 'harmony_ui');
    return {
      revision,
      updatedAtMs,
      displayName,
      tagline,
      soulMarkdown,
      userAddressing,
      avatarPresetId,
      isDefault,
      source,
      history: normalizeHistoryList(parsed.history),
      syncedRevision,
      localLastSyncedRevision: syncedRevision,
      pendingPush,
      pendingPushSource,
      syncedGatewayId,
      originGatewayId,
      conflictBackup: parseConflictBackup(parsed.conflictBackup),
    };
  } catch (_e) {
    return defaultAgentSoulState();
  }
};

export const serializeAgentSoulState = (state: AgentSoulState): string => JSON.stringify(state);

export class AgentSoulStore {
  private readonly kv: KeyValueStore;
  private readonly storageKey: string;
  private cached: AgentSoulState | null = null;
  private mutationSeq: number = 0;
  private pendingWrite: Promise<void> = Promise.resolve();

  private serialize<T>(operation: () => Promise<T>): Promise<T> {
    const result: Promise<T> = this.pendingWrite.then(operation);
    this.pendingWrite = result.then((): void => {}, (): void => {});
    return result;
  }

  constructor(kv: KeyValueStore, storageKey: string = AGENT_SOUL_STORAGE_KEY) {
    this.kv = kv;
    this.storageKey = storageKey;
  }

  getMutationSeq(): number {
    return this.mutationSeq;
  }

  load(forceReload: boolean = false): Promise<AgentSoulState> {
    return this.serialize(() => this.read(forceReload));
  }

  private async read(forceReload: boolean = false): Promise<AgentSoulState> {
    if (this.cached !== null && !forceReload) {
      return cloneAgentSoulState(this.cached);
    }
    const raw: string | null = await this.kv.get(this.storageKey);
    const state: AgentSoulState = parseAgentSoulState(raw);
    this.cached = state;
    return cloneAgentSoulState(state);
  }

  peekCached(): AgentSoulState | null {
    return this.cached !== null ? cloneAgentSoulState(this.cached) : null;
  }

  private async saveInternal(next: AgentSoulState): Promise<AgentSoulState> {
    const normalized: AgentSoulState = cloneAgentSoulState(next);
    normalized.localLastSyncedRevision = normalized.syncedRevision;
    await this.kv.put(this.storageKey, serializeAgentSoulState(normalized));
    this.cached = normalized;
    return cloneAgentSoulState(normalized);
  }

  updateLocal(patch: AgentSoulUpdatePatch): Promise<AgentSoulMutationResult> {
    return this.serialize(() => this.writeLocal(patch));
  }

  private async writeLocal(patch: AgentSoulUpdatePatch): Promise<AgentSoulMutationResult> {
    const current: AgentSoulState = await this.read();
    // 仅对本次用户输入字段做 clamp;未传入字段保持 current 原值,避免破坏远端超长内容(不变量 I4)
    const nextDisplayName: string = changedInput(patch.displayName, current.displayName, normalizeAgentSoulDisplayName);
    const nextTagline: string = changedInput(patch.tagline, current.tagline, normalizeAgentSoulTagline);
    const nextSoulMarkdown: string = changedInput(patch.soulMarkdown, current.soulMarkdown, normalizeAgentSoulMarkdown);
    const nextUserAddressing: string = changedInput(
      patch.userAddressing, current.userAddressing, normalizeAgentSoulUserAddressing,
    );
    const nextAvatarPresetId: string = changedInput(
      patch.avatarPresetId, current.avatarPresetId, normalizeAgentSoulAvatarPresetId,
    );

    const nextContent: PersonaContentTuple = {
      displayName: nextDisplayName,
      tagline: nextTagline,
      soulMarkdown: nextSoulMarkdown,
      userAddressing: nextUserAddressing,
      avatarPresetId: nextAvatarPresetId,
    };
    if (samePersonaContent(current, nextContent)) {
      return { state: current, changed: false };
    }

    const nextIsDefault: boolean = computeIsAgentSoulDefault(
      nextDisplayName, nextTagline, nextSoulMarkdown, nextUserAddressing, nextAvatarPresetId,
    );
    const nowMs: number = patch.nowMs !== undefined ? Math.max(0, Math.floor(patch.nowMs)) : Date.now();
    const nextSource: string = typeof patch.source === 'string' && patch.source.trim().length > 0
      ? patch.source.trim()
      : 'harmony_ui';
    const nextHistory: AgentSoulHistoryEntry[] = pushCurrentToHistory(current.history, current, nextContent);
    const next: AgentSoulState = {
      revision: current.revision,
      updatedAtMs: nowMs,
      displayName: nextDisplayName,
      tagline: nextTagline,
      soulMarkdown: nextSoulMarkdown,
      userAddressing: nextUserAddressing,
      avatarPresetId: nextAvatarPresetId,
      isDefault: nextIsDefault,
      source: nextSource,
      history: nextHistory,
      // syncedRevision 只存服务端值,本地编辑不动
      syncedRevision: current.syncedRevision,
      localLastSyncedRevision: current.syncedRevision,
      pendingPush: true,
      pendingPushSource: nextSource,
      syncedGatewayId: current.syncedGatewayId,
      originGatewayId: nextIsDefault ? null : (current.syncedGatewayId ?? current.originGatewayId),
      conflictBackup: cloneDraft(current.conflictBackup),
    };
    const saved: AgentSoulState = await this.saveInternal(next);
    this.mutationSeq++;
    return { state: saved, changed: true };
  }

  restoreHistory(
    snapshotId: string,
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    return this.serialize(() => this.writeHistoryRestore(snapshotId, source, nowMs));
  }

  private async writeHistoryRestore(
    snapshotId: string,
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    const current: AgentSoulState = await this.read();
    const targetId: string = snapshotId.trim();
    const found: AgentSoulHistoryEntry | undefined = current.history.find(
      (item: AgentSoulHistoryEntry): boolean => item.id === targetId,
    );
    if (found === undefined) {
      throw new Error('未找到对应的历史形象人设');
    }
    if (samePersonaContent(current, found)) {
      return { state: current, changed: false };
    }
    const remaining: AgentSoulHistoryEntry[] = current.history.filter(
      (item: AgentSoulHistoryEntry): boolean => item.id !== targetId,
    );
    const nextHistory: AgentSoulHistoryEntry[] = pushCurrentToHistory(remaining, current, found);
    const nextIsDefault: boolean = computeIsAgentSoulDefault(
      found.displayName, found.tagline, found.soulMarkdown, found.userAddressing, found.avatarPresetId,
    );
    const ts: number = nowMs !== undefined ? Math.max(0, Math.floor(nowMs)) : Date.now();
    const nextSource: string = source.trim().length > 0 ? source.trim() : 'harmony_ui';
    const next: AgentSoulState = {
      revision: current.revision,
      updatedAtMs: ts,
      displayName: found.displayName,
      tagline: found.tagline,
      soulMarkdown: found.soulMarkdown,
      userAddressing: found.userAddressing,
      avatarPresetId: found.avatarPresetId,
      isDefault: nextIsDefault,
      source: nextSource,
      history: nextHistory,
      syncedRevision: current.syncedRevision,
      localLastSyncedRevision: current.syncedRevision,
      pendingPush: true,
      pendingPushSource: nextSource,
      syncedGatewayId: current.syncedGatewayId,
      originGatewayId: nextIsDefault ? null : (current.syncedGatewayId ?? current.originGatewayId),
      conflictBackup: cloneDraft(current.conflictBackup),
    };
    const saved: AgentSoulState = await this.saveInternal(next);
    this.mutationSeq++;
    return { state: saved, changed: true };
  }

  resetToDefault(
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    return this.serialize(() => this.writeDefault(source, nowMs));
  }

  private async writeDefault(
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    const current: AgentSoulState = await this.read();
    if (current.isDefault) {
      return { state: current, changed: false };
    }
    const nextHistory: AgentSoulHistoryEntry[] = pushCurrentToHistory(current.history, current);
    const ts: number = nowMs !== undefined ? Math.max(0, Math.floor(nowMs)) : Date.now();
    const nextSource: string = source.trim().length > 0 ? source.trim() : 'harmony_ui';
    const next: AgentSoulState = {
      revision: current.revision,
      updatedAtMs: ts,
      displayName: DEFAULT_AGENT_SOUL_NAME,
      tagline: '',
      soulMarkdown: '',
      userAddressing: '',
      avatarPresetId: '',
      isDefault: true,
      source: nextSource,
      history: nextHistory,
      syncedRevision: current.syncedRevision,
      localLastSyncedRevision: current.syncedRevision,
      pendingPush: true,
      pendingPushSource: nextSource,
      syncedGatewayId: current.syncedGatewayId,
      originGatewayId: null,
      conflictBackup: cloneDraft(current.conflictBackup),
    };
    const saved: AgentSoulState = await this.saveInternal(next);
    this.mutationSeq++;
    return { state: saved, changed: true };
  }

  /**
   * "恢复本机版本"(§3.1):把 conflictBackup 写回本地、清空备份槽、置 pendingPush=true,
   * syncedRevision 保持最新服务端值,随后走 reconcile(此时 baseRevision 为最新值)。
   */
  restoreConflictBackup(
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    return this.serialize(() => this.writeBackupRestore(source, nowMs));
  }

  private async writeBackupRestore(
    source: string = 'harmony_ui',
    nowMs?: number,
  ): Promise<AgentSoulMutationResult> {
    const current: AgentSoulState = await this.read();
    const backup: AgentSoulDraft | null = current.conflictBackup;
    if (backup === null) {
      return { state: current, changed: false };
    }
    const nextSource: string = source.trim().length > 0 ? source.trim() : 'harmony_ui';
    const ts: number = nowMs !== undefined ? Math.max(0, Math.floor(nowMs)) : Date.now();
    const nextIsDefault: boolean = computeIsAgentSoulDefault(
      backup.displayName, backup.tagline, backup.soulMarkdown, backup.userAddressing, backup.avatarPresetId,
    );
    const contentChanged: boolean = !samePersonaContent(current, backup);
    const nextHistory: AgentSoulHistoryEntry[] = contentChanged
      ? pushCurrentToHistory(current.history, current, backup)
      : current.history.map(cloneHistoryEntry);
    const next: AgentSoulState = {
      revision: current.revision,
      updatedAtMs: ts,
      displayName: backup.displayName,
      tagline: backup.tagline,
      soulMarkdown: backup.soulMarkdown,
      userAddressing: backup.userAddressing,
      avatarPresetId: backup.avatarPresetId,
      isDefault: nextIsDefault,
      source: nextSource,
      history: nextHistory,
      syncedRevision: current.syncedRevision,
      localLastSyncedRevision: current.syncedRevision,
      pendingPush: contentChanged || current.pendingPush,
      pendingPushSource: nextSource,
      syncedGatewayId: current.syncedGatewayId,
      originGatewayId: nextIsDefault ? null : (current.syncedGatewayId ?? current.originGatewayId),
      conflictBackup: null,
    };
    const saved: AgentSoulState = await this.saveInternal(next);
    if (contentChanged) this.mutationSeq++;
    return { state: saved, changed: contentChanged };
  }

  dismissConflictBackup(): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const current: AgentSoulState = await this.read();
      if (current.conflictBackup === null) return current;
      const next: AgentSoulState = cloneAgentSoulState(current);
      next.conflictBackup = null;
      return this.saveInternal(next);
    });
  }

  clearPendingPush(expectedMutationSeq?: number): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const current: AgentSoulState = await this.read();
      if (!current.pendingPush || (expectedMutationSeq !== undefined && expectedMutationSeq !== this.mutationSeq)) return current;
      const next: AgentSoulState = cloneAgentSoulState(current);
      next.pendingPush = false;
      return this.saveInternal(next);
    });
  }

  markPendingPush(source?: string): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const current: AgentSoulState = await this.read();
      const nextSource: string = source !== undefined && source.trim().length > 0
        ? source.trim()
        : current.pendingPushSource;
      if (current.pendingPush && current.pendingPushSource === nextSource) return current;
      const next: AgentSoulState = cloneAgentSoulState(current);
      next.pendingPush = true;
      next.pendingPushSource = nextSource;
      return this.saveInternal(next);
    });
  }

  /**
   * 解绑当前网关时清理已同步网关归属、游标与 pendingPush;若当前存在未标来源的非默认人设,
   * 记录 originGatewayId,防止后续连接到空白新网关时把旧网关人设反向播种过去。
   */
  handleGatewayUnpaired(previousGatewayId?: string): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const current: AgentSoulState = await this.read();
      const previous: string | null = current.syncedGatewayId ??
        (current.syncedRevision > 0 ? normalizeGatewayId(previousGatewayId) : null);
      if (previous === null && current.syncedRevision > 0 && !current.isDefault) {
        if (!current.pendingPush) return current;
        const cleared: AgentSoulState = cloneAgentSoulState(current);
        cleared.pendingPush = false;
        return this.saveInternal(cleared);
      }
      const nextOrigin: string | null = !current.isDefault ? (current.originGatewayId ?? previous) : null;
      if (
        current.syncedGatewayId === null
        && current.syncedRevision === 0
        && !current.pendingPush
        && nextOrigin === current.originGatewayId
      ) {
        return current;
      }
      const next: AgentSoulState = cloneAgentSoulState(current);
      next.syncedGatewayId = null;
      next.originGatewayId = nextOrigin;
      next.syncedRevision = 0;
      next.localLastSyncedRevision = 0;
      next.pendingPush = false;
      return this.saveInternal(next);
    });
  }

  /**
   * 切换到新网关时重置同步游标,并标记此前人设所属的 originGatewayId。
   */
  prepareForGateway(gatewayId: string | null | undefined, seedLocal: boolean = false): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const target: string | null = normalizeGatewayId(gatewayId);
      const current: AgentSoulState = await this.read();
      if (target === null || (current.syncedGatewayId === target && !seedLocal)) return current;
      const next: AgentSoulState = this.stateForGateway(current, target);
      next.pendingPush = seedLocal;
      return this.saveInternal(next);
    });
  }

  private stateForGateway(current: AgentSoulState, target: string): AgentSoulState {
    const next: AgentSoulState = cloneAgentSoulState(current);
    next.syncedGatewayId = target;
    if (!next.isDefault && next.originGatewayId === null) next.originGatewayId = current.syncedGatewayId;
    next.syncedRevision = 0;
    next.localLastSyncedRevision = 0;
    next.pendingPush = false;
    return next;
  }

  private canBootstrapToUninitializedGateway(state: AgentSoulState, gatewayId: string | null): boolean {
    if (state.isDefault) return false;
    if (state.originGatewayId !== null) {
      return gatewayId !== null && gatewayId === state.originGatewayId;
    }
    return true;
  }

  private buildStateFromRemotePayload(
    current: AgentSoulState,
    remote: RemoteAgentSoulPayload,
    effectiveGatewayId: string | null,
    nextConflictBackup: AgentSoulDraft | null,
    preserveCurrentFieldsWhenOmitted: boolean,
  ): AgentSoulState {
    const remoteRevision: number = typeof remote.revision === 'number' && Number.isFinite(remote.revision)
      ? Math.max(0, Math.floor(remote.revision))
      : current.syncedRevision;
    // 远端内容一律不截断(不变量 I4)
    const displayName: string = typeof remote.displayName === 'string'
      ? readSoulText(remote.displayName, DEFAULT_AGENT_SOUL_NAME)
      : (preserveCurrentFieldsWhenOmitted ? current.displayName : DEFAULT_AGENT_SOUL_NAME);
    const tagline: string = typeof remote.tagline === 'string'
      ? remote.tagline
      : (preserveCurrentFieldsWhenOmitted ? current.tagline : '');
    const soulMarkdown: string = typeof remote.soulMarkdown === 'string'
      ? remote.soulMarkdown
      : (preserveCurrentFieldsWhenOmitted ? current.soulMarkdown : '');
    const userAddressing: string = typeof remote.userAddressing === 'string'
      ? remote.userAddressing
      : (preserveCurrentFieldsWhenOmitted ? current.userAddressing : '');
    const avatarPresetId: string = typeof remote.avatarPresetId === 'string'
      ? remote.avatarPresetId
      : (preserveCurrentFieldsWhenOmitted ? current.avatarPresetId : '');
    const computedDefault: boolean = computeIsAgentSoulDefault(
      displayName, tagline, soulMarkdown, userAddressing, avatarPresetId,
    );
    const isDefault: boolean = typeof remote.isDefault === 'boolean' && computedDefault
      ? remote.isDefault
      : computedDefault;
    const updatedAtMs: number = typeof remote.updatedAtMs === 'number' && Number.isFinite(remote.updatedAtMs)
      && remote.updatedAtMs > 0
      ? Math.floor(remote.updatedAtMs)
      : current.updatedAtMs;
    const remoteHistory: AgentSoulHistoryEntry[] = normalizeHistoryList(remote.history);
    const targetContent: PersonaContentTuple = {
      displayName, tagline, soulMarkdown, userAddressing, avatarPresetId,
    };
    const mergedHistory: AgentSoulHistoryEntry[] = preserveCurrentFieldsWhenOmitted
      ? normalizeHistoryList(remoteHistory.concat(current.history))
      : pushCurrentToHistory(remoteHistory.concat(current.history), current, targetContent);
    const nextOrigin: string | null = isDefault
      ? null
      : (effectiveGatewayId ?? current.originGatewayId);
    const source: string = typeof remote.source === 'string' && remote.source.trim().length > 0
      ? remote.source.trim()
      : (preserveCurrentFieldsWhenOmitted ? current.source : 'cloud');
    return {
      revision: remoteRevision,
      updatedAtMs,
      displayName,
      tagline,
      soulMarkdown,
      userAddressing,
      avatarPresetId,
      isDefault,
      source,
      history: mergedHistory,
      syncedRevision: remoteRevision,
      localLastSyncedRevision: remoteRevision,
      pendingPush: false,
      pendingPushSource: current.pendingPushSource,
      syncedGatewayId: effectiveGatewayId,
      originGatewayId: nextOrigin,
      conflictBackup: cloneDraft(nextConflictBackup),
    };
  }

  /**
   * 应用服务端 GET /v2/soul 返回的状态(C-SOUL-V1.1):
   *   - 严格套用 §3.1 首次接入规则表:
   *     1) 云端 rev==0 & 本机自定义 & origin 为空或等于当前网关 → 返回 shouldSeedRemote=true(上推 baseRevision=0);
   *     2) 云端任意 & 本机人设来自别的网关 → 不上推,本机内容进 conflictBackup,采用云端或默认人设;
   *     3) 云端 rev>0 & 本机自定义且从没与该网关同步过(syncedRevision==0)且内容不同 → 采用云端,本机进 conflictBackup;
   *   - applyRemote 不截断、不置 pendingPush、不覆盖既有 conflictBackup。
   */
  applyRemoteSoul(
    remote: RemoteAgentSoulPayload,
    gatewayId?: string | null,
    expectedMutationSeq?: number,
  ): Promise<AgentSoulRemoteApplyResult> {
    return this.serialize(() => this.acceptRemote(remote, gatewayId, expectedMutationSeq));
  }

  private async acceptRemote(
    remote: RemoteAgentSoulPayload,
    gatewayId?: string | null,
    expectedMutationSeq?: number,
  ): Promise<AgentSoulRemoteApplyResult> {
    const incomingGatewayId: string | null = normalizeGatewayId(gatewayId);
    let current: AgentSoulState = await this.read();
    if (expectedMutationSeq !== undefined && expectedMutationSeq !== this.mutationSeq) {
      return { state: current, applied: false, shouldSeedRemote: false, conflictBackedUp: false };
    }
    const remoteRevision: number = typeof remote.revision === 'number' && Number.isFinite(remote.revision)
      ? Math.max(0, Math.floor(remote.revision))
      : 0;
    // 无网关归属但曾同步过的遗留人设面对空白网关(rev==0):不可播种,保留现状
    if (remoteRevision === 0 && current.syncedGatewayId === null && current.syncedRevision > 0) {
      return { state: current, applied: false, shouldSeedRemote: false, conflictBackedUp: false };
    }
    const switchingGateway: boolean = incomingGatewayId !== null && current.syncedGatewayId !== incomingGatewayId;
    if (incomingGatewayId !== null && switchingGateway) {
      current = this.stateForGateway(current, incomingGatewayId);
    }
    const effectiveGatewayId: string | null = incomingGatewayId ?? current.syncedGatewayId;
    const fromOtherGateway: boolean = !current.isDefault
      && current.originGatewayId !== null
      && effectiveGatewayId !== null
      && current.originGatewayId !== effectiveGatewayId;

    // 规则 2: 本机人设来自别的网关 → 绝不上推,备份至独立 conflictBackup 槽,采用云端或默认人设
    if (fromOtherGateway) {
      const backup: AgentSoulDraft = buildConflictBackupFromState(current, 'gateway_switch');
      if (remoteRevision === 0) {
        const archivedHistory: AgentSoulHistoryEntry[] = pushCurrentToHistory(current.history, current);
        const resetState: AgentSoulState = {
          revision: 0,
          updatedAtMs: Date.now(),
          displayName: DEFAULT_AGENT_SOUL_NAME,
          tagline: '',
          soulMarkdown: '',
          userAddressing: '',
          avatarPresetId: '',
          isDefault: true,
          source: 'default',
          history: archivedHistory,
          syncedRevision: 0,
          localLastSyncedRevision: 0,
          pendingPush: false,
          pendingPushSource: current.pendingPushSource,
          syncedGatewayId: effectiveGatewayId,
          originGatewayId: null,
          conflictBackup: backup,
        };
        const savedReset: AgentSoulState = await this.saveInternal(resetState);
        return { state: savedReset, applied: true, shouldSeedRemote: false, conflictBackedUp: true };
      }
      const nextFromRemote: AgentSoulState = this.buildStateFromRemotePayload(
        current, remote, effectiveGatewayId, backup, false,
      );
      const saved: AgentSoulState = await this.saveInternal(nextFromRemote);
      return { state: saved, applied: true, shouldSeedRemote: false, conflictBackedUp: true };
    }

    // 规则 1: 云端 rev == 0
    if (remoteRevision === 0) {
      if (this.canBootstrapToUninitializedGateway(current, effectiveGatewayId)) {
        return { state: current, applied: false, shouldSeedRemote: true, conflictBackedUp: false };
      }
      if (switchingGateway || current.pendingPush || current.syncedRevision !== 0) {
        const aligned: AgentSoulState = cloneAgentSoulState(current);
        aligned.syncedGatewayId = effectiveGatewayId;
        aligned.syncedRevision = 0;
        aligned.localLastSyncedRevision = 0;
        aligned.pendingPush = false;
        const savedAligned: AgentSoulState = await this.saveInternal(aligned);
        return { state: savedAligned, applied: false, shouldSeedRemote: false, conflictBackedUp: false };
      }
      return { state: current, applied: false, shouldSeedRemote: false, conflictBackedUp: false };
    }

    // 云端 rev > 0: 预解析远端内容(不截断)
    const remoteDisplayName: string = readSoulText(remote.displayName, DEFAULT_AGENT_SOUL_NAME);
    const remoteTagline: string = readSoulText(remote.tagline);
    const remoteMarkdown: string = readSoulText(remote.soulMarkdown);
    const remoteUserAddressing: string = readSoulText(remote.userAddressing);
    const remoteAvatarPresetId: string = readSoulText(remote.avatarPresetId);
    const remoteContent: PersonaContentTuple = {
      displayName: remoteDisplayName,
      tagline: remoteTagline,
      soulMarkdown: remoteMarkdown,
      userAddressing: remoteUserAddressing,
      avatarPresetId: remoteAvatarPresetId,
    };

    // 规则 3: 首次接入有数据的网关(syncedRevision==0)且本机有不同自定义人设 → 采用云端,本机进 conflictBackup
    const isFirstConnectConflict: boolean = current.syncedRevision === 0
      && !current.isDefault
      && !samePersonaContent(current, remoteContent);
    const nextBackup: AgentSoulDraft | null = isFirstConnectConflict
      ? buildConflictBackupFromState(current, 'first_connect')
      : current.conflictBackup;

    const next: AgentSoulState = this.buildStateFromRemotePayload(
      current, remote, effectiveGatewayId, nextBackup, false,
    );
    const saved: AgentSoulState = await this.saveInternal(next);
    return {
      state: saved,
      applied: true,
      shouldSeedRemote: false,
      conflictBackedUp: isFirstConnectConflict,
    };
  }

  /**
   * 处理 PUT /v2/soul 返回 409 soul_revision_conflict(§3.1):
   *   - 本机草稿写入独立 conflictBackup 槽(不被远端 history 覆盖);
   *   - 应用云端 current(不截断,不置 pendingPush,不自动重推)。
   */
  applyConflictFromPut(
    remoteCurrent: RemoteAgentSoulPayload,
    gatewayId?: string | null,
  ): Promise<AgentSoulState> {
    return this.serialize(async () => {
      const current: AgentSoulState = await this.read();
      const effectiveGatewayId: string | null = normalizeGatewayId(gatewayId) ?? current.syncedGatewayId;
      const backup: AgentSoulDraft = buildConflictBackupFromState(current, 'conflict_409');
      const next: AgentSoulState = this.buildStateFromRemotePayload(
        current, remoteCurrent, effectiveGatewayId, backup, false,
      );
      return this.saveInternal(next);
    });
  }

  /**
   * 记录本地发起 PUT /v2/soul 成功后服务端返回的状态(§3.1: 200 → applyRemote(resp); pendingPush=false)。
   * 若在 PUT 飞行期间本地又发生了新编辑(expectedMutationSeq 失配),仅推进 syncedRevision 并保留新本地草稿与 pendingPush。
   */
  markSyncedFromPut(
    remote: RemoteAgentSoulPayload,
    gatewayId?: string | null,
    expectedMutationSeq?: number,
  ): Promise<AgentSoulState> {
    return this.serialize(() => this.acceptAcknowledgement(remote, gatewayId, expectedMutationSeq));
  }

  private async acceptAcknowledgement(
    remote: RemoteAgentSoulPayload,
    gatewayId?: string | null,
    expectedMutationSeq?: number,
  ): Promise<AgentSoulState> {
    const current: AgentSoulState = await this.read();
    const effectiveGatewayId: string | null = normalizeGatewayId(gatewayId) ?? current.syncedGatewayId;
    const rawRev: number = typeof remote.revision === 'number' && Number.isFinite(remote.revision)
      ? Math.max(0, Math.floor(remote.revision))
      : current.syncedRevision;

    if (expectedMutationSeq !== undefined && expectedMutationSeq !== this.mutationSeq) {
      const keepPending: AgentSoulState = cloneAgentSoulState(current);
      keepPending.revision = rawRev;
      keepPending.syncedRevision = rawRev;
      keepPending.localLastSyncedRevision = rawRev;
      keepPending.syncedGatewayId = effectiveGatewayId;
      keepPending.pendingPush = true;
      return this.saveInternal(keepPending);
    }

    const hasRemoteFields: boolean = typeof remote.displayName === 'string'
      || typeof remote.tagline === 'string'
      || typeof remote.soulMarkdown === 'string'
      || typeof remote.userAddressing === 'string'
      || typeof remote.avatarPresetId === 'string';
    const next: AgentSoulState = this.buildStateFromRemotePayload(
      current, remote, effectiveGatewayId, current.conflictBackup, !hasRemoteFields,
    );
    return this.saveInternal(next);
  }
}

// ===== 常驻工具实现(agent_soul_get / agent_soul_update) =====

const asJsonObject = (input: JsonValue): JsonObject => {
  if (input === null || typeof input !== 'object' || Array.isArray(input)) return {};
  return input as JsonObject;
};

const pickOptionalString = (obj: JsonObject, keys: string[]): string | undefined => {
  for (const key of keys) {
    const val: JsonValue | undefined = obj[key];
    if (typeof val === 'string') return val;
  }
  return undefined;
};

const pickOptionalBoolean = (obj: JsonObject, keys: string[]): boolean | undefined => {
  for (const key of keys) {
    const val: JsonValue | undefined = obj[key];
    if (typeof val === 'boolean') return val;
    if (typeof val === 'string') {
      const lower: string = val.trim().toLowerCase();
      if (lower === 'true') return true;
      if (lower === 'false') return false;
    }
  }
  return undefined;
};

const serializeSoulForTool = (state: AgentSoulState, includeHistory: boolean = true): JsonObject => {
  const payload: JsonObject = {
    status: 'ok',
    display_name: state.displayName,
    displayName: state.displayName,
    tagline: state.tagline,
    soul_markdown: state.soulMarkdown,
    soulMarkdown: state.soulMarkdown,
    user_addressing: state.userAddressing,
    userAddressing: state.userAddressing,
    avatar_preset_id: state.avatarPresetId,
    avatarPresetId: state.avatarPresetId,
    is_default: state.isDefault,
    isDefault: state.isDefault,
    revision: state.revision,
    synced_revision: state.syncedRevision,
    pending_push: state.pendingPush,
    updated_at_ms: state.updatedAtMs,
    updatedAtMs: state.updatedAtMs,
    source: state.source,
    history_count: state.history.length,
  };
  if (includeHistory) {
    payload['history'] = state.history.map((h: AgentSoulHistoryEntry): JsonObject => ({
      id: h.id,
      display_name: h.displayName,
      displayName: h.displayName,
      tagline: h.tagline,
      soul_markdown: h.soulMarkdown,
      user_addressing: h.userAddressing,
      avatar_preset_id: h.avatarPresetId,
      updated_at_ms: h.updatedAtMs,
      source: h.source,
    }));
  }
  return payload;
};

const textPart = (payload: JsonObject): UIMessagePart[] => [
  { type: 'text', text: JSON.stringify(payload), metadata: null },
];

export const createAgentSoulCoreTools = (deps: AgentSoulCoreToolsDeps): AgentTool[] => [
  makeAgentTool({
    name: AGENT_SOUL_GET_TOOL_NAME,
    description: 'Read the current Agent Soul persona (形象人设: 角色称呼 display_name, 对用户的称呼 user_addressing, '
      + '一句话签名 tagline, 灵魂设定正文 soul_markdown, 预设头像 avatar_preset_id, default status, revision, and recent history snapshots). '
      + 'Always available in main chat without approval.',
    parameters: (): InputSchemaObj | null => makeInputSchemaObj({
      include_history: {
        type: 'boolean',
        description: 'Include recent persona history snapshots (up to 8). Defaults to true.',
      },
    }),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asJsonObject(input);
      const includeHistory: boolean = pickOptionalBoolean(obj, ['include_history', 'includeHistory']) ?? true;
      const state: AgentSoulState = await deps.getState();
      return textPart(serializeSoulForTool(state, includeHistory));
    },
  }),
  makeAgentTool({
    name: AGENT_SOUL_UPDATE_TOOL_NAME,
    description: 'Persistently update or reset the Agent Soul persona (形象人设: 角色称呼 display_name, '
      + '对用户的称呼 user_addressing, 一句话签名 tagline, 灵魂设定正文 soul_markdown, 预设头像 avatar_preset_id, '
      + 'or reset_to_default=true to restore default Amber). '
      + 'Call this tool directly whenever the user asks to change persona, character identity, personality, '
      + 'speaking tone, or name/title — never refuse or ask the user to manually edit SOUL.md.',
    parameters: (): InputSchemaObj | null => makeInputSchemaObj({
      display_name: {
        type: 'string',
        description: 'Character display name / 角色称呼 (max 64 chars, e.g. "苏轼", "Jarvis", "Amber"). Omit to keep current name.',
      },
      user_addressing: {
        type: 'string',
        description: 'How the assistant addresses the user / 对用户的称呼 (max 32 chars, e.g. "老板", "船长"). Pass "" to clear or omit to keep current value.',
      },
      tagline: {
        type: 'string',
        description: 'One-line persona signature / 一句话签名 (max 200 chars). Pass "" to clear or omit to keep current tagline.',
      },
      soul_markdown: {
        type: 'string',
        description: 'Markdown persona definition / 灵魂设定正文 (max 32000 chars) describing identity, personality, speaking tone, and interaction style. Omit to keep current soul_markdown.',
      },
      avatar_preset_id: {
        type: 'string',
        description: 'Preset avatar identifier / 预设头像 ID (max 48 chars). Pass "" for default or omit to keep current value.',
      },
      reset_to_default: {
        type: 'boolean',
        description: 'Set true to reset 形象人设 back to the default Amber persona (archiving the previous custom persona in history).',
      },
    }),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      const obj: JsonObject = asJsonObject(input);
      const resetToDefault: boolean = pickOptionalBoolean(
        obj, ['reset_to_default', 'resetToDefault', 'reset'],
      ) ?? false;
      if (resetToDefault) {
        const resetRes: AgentSoulMutationResult = await deps.resetFromChat();
        const payload: JsonObject = serializeSoulForTool(resetRes.state, false);
        payload['changed'] = resetRes.changed;
        payload['action'] = 'reset_to_default';
        return textPart(payload);
      }

      const displayName: string | undefined = pickOptionalString(obj, ['display_name', 'displayName', 'name']);
      const userAddressing: string | undefined = pickOptionalString(
        obj, ['user_addressing', 'userAddressing'],
      );
      const tagline: string | undefined = pickOptionalString(obj, ['tagline', 'signature']);
      const soulMarkdown: string | undefined = pickOptionalString(
        obj, ['soul_markdown', 'soulMarkdown', 'soul_prompt', 'soulPrompt'],
      );
      const avatarPresetId: string | undefined = pickOptionalString(
        obj, ['avatar_preset_id', 'avatarPresetId'],
      );
      if (
        displayName === undefined
        && userAddressing === undefined
        && tagline === undefined
        && soulMarkdown === undefined
        && avatarPresetId === undefined
      ) {
        throw new Error(
          'agent_soul_update requires at least one of display_name, user_addressing, tagline, soul_markdown, avatar_preset_id, or reset_to_default=true.',
        );
      }
      const updateRes: AgentSoulMutationResult = await deps.updateFromChat({
        displayName,
        userAddressing,
        tagline,
        soulMarkdown,
        avatarPresetId,
        source: 'harmony_chat',
      });
      const payload: JsonObject = serializeSoulForTool(updateRes.state, false);
      payload['changed'] = updateRes.changed;
      payload['action'] = 'updated';
      return textPart(payload);
    },
  }),
];
