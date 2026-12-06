// AgentSoulSync — 跨端统一「形象人设」(C-SOUL-V1.1)串行双向同步协调器与响应式状态发布
//
// 铁律与职责:
//   - UI 响应式状态统一经 AppStorage(agentSoulDisplayName / agentSoulTagline / agentSoulUserAddressing /
//     agentSoulIsDefault / agentSoulRevision / agentSoulHasConflictBackup / agentSoulConflictBannerText /
//     agentSoulPendingPush / agentSoulAvatarPreset)发布,禁止 export let 承载 UI 状态;
//   - 唯一串行入口 reconcile(trigger, hint?):加互斥锁串行执行,避免 GET/PUT 并发踩踏;
//   - 本地编辑落盘置 pendingPush=true,防抖 1s 后调用 reconcile;网络错误保持 pendingPush 不丢稿;
//   - PUT /v2/soul 携带 baseRevision=syncedRevision:
//     200 → applyRemote(resp), pendingPush=false;
//     409 soul_revision_conflict → 本地草稿进独立 conflictBackup 槽,应用云端,pendingPush=false,轻量不打断提示;
//     400 → 清除 pendingPush 记日志防死循环;
//     401 / device_revoked → 走现有吊销逻辑;
//   - applyRemote 不截断、不置 pendingPush、不触发回环 PUT(不变量 I1 / I4);
//   - avatarPresetId 在本端不认识时显示默认头像('muse'),自定义图片与 sprite 仅本机保留不同步。

import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  AgentSoulDraft, AgentSoulState, AgentSoulUpdatePatch, AgentSoulMutationResult,
  AgentSoulRemoteApplyResult, RemoteAgentSoulPayload, KeyValueStore, PersonaStateAvatarMap,
} from '@amber/chat-domain';
import {
  AgentSoulStore, DEFAULT_AGENT_SOUL_NAME,
  createEmptyPersonaStateAvatarMap, hasAnyPersonaStateAvatar,
  normalizePersonaStateAvatarMap, serializePersonaStateAvatarMap,
} from '@amber/chat-domain';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';
import {
  MacGatewayClient, MacGatewayError, clearRevokedGatewayPairing, loadCloudPreferredGatewayConnection, sameApprovalPairing,
  type MacGatewayConnection, type CloudAgentSoulPayload,
  type CloudAgentSoulPutRequest, type CloudAgentSoulWriteSource,
} from './MacGatewayClient.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'AgentSoulSync';

export const APP_STORAGE_SOUL_DISPLAY_NAME: string = 'agentSoulDisplayName';
export const APP_STORAGE_SOUL_TAGLINE: string = 'agentSoulTagline';
export const APP_STORAGE_SOUL_USER_ADDRESSING: string = 'agentSoulUserAddressing';
export const APP_STORAGE_SOUL_IS_DEFAULT: string = 'agentSoulIsDefault';
export const APP_STORAGE_SOUL_REVISION: string = 'agentSoulRevision';
export const APP_STORAGE_SOUL_AVATAR_URI: string = 'agentSoulAvatarUri';
export const APP_STORAGE_SOUL_AVATAR_PRESET: string = 'agentSoulAvatarPreset';
export const APP_STORAGE_SOUL_AVATAR_SPRITE: string = 'agentSoulAvatarSpriteSheet';
export const APP_STORAGE_SOUL_STATE_AVATARS_JSON: string = 'agentSoulStateAvatarsJson';
export const APP_STORAGE_SOUL_HAS_CONFLICT_BACKUP: string = 'agentSoulHasConflictBackup';
export const APP_STORAGE_SOUL_CONFLICT_BANNER_TEXT: string = 'agentSoulConflictBannerText';
export const APP_STORAGE_SOUL_PENDING_PUSH: string = 'agentSoulPendingPush';

const AGENT_SOUL_AVATAR_PREFS_KEY: string = 'agent_soul_avatar_prefs_v1';
const DEFAULT_LOCAL_EDIT_DEBOUNCE_MS: number = 1000;

export type AgentSoulSyncTrigger =
  | 'launch'
  | 'foreground'
  | 'network_recovered'
  | 'revision_hint'
  | 'local_edit'
  | 'restore_backup'
  | 'pair'
  | 'before_message'
  | 'manual';

export interface AgentSoulAvatarPrefs {
  preset: string;
  customUri: string;
  spriteSheet: boolean;
  stateAvatars: PersonaStateAvatarMap;
}

const VALID_AVATAR_PRESETS: string[] = ['muse', 'fox', 'crystal', 'star', 'rocket', 'yinyang', 'alien', 'ghost'];

export const resolveHarmonyAvatarPreset = (raw: string): string => {
  const trimmed: string = raw.trim();
  return VALID_AVATAR_PRESETS.indexOf(trimmed) >= 0 ? trimmed : 'muse';
};

export const formatSoulConflictBannerText = (backup: AgentSoulDraft | null): string => {
  if (backup === null) return '';
  const draftName: string = backup.displayName.trim().length > 0 ? backup.displayName.trim() : DEFAULT_AGENT_SOUL_NAME;
  if (backup.reason === 'conflict_409') {
    return `云端人设已在其他设备更新，本机草稿「${draftName}」已暂存，可一键恢复`;
  }
  return `已同步云端人设，原有人设「${draftName}」已暂存，可一键恢复`;
};

export const publishSoulAvatarPrefsToAppStorage = (prefs: AgentSoulAvatarPrefs): void => {
  try {
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_AVATAR_PRESET, resolveHarmonyAvatarPreset(prefs.preset));
    AppStorage.setOrCreate<boolean>(APP_STORAGE_SOUL_AVATAR_SPRITE, prefs.spriteSheet);
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_AVATAR_URI, prefs.customUri.trim());
    AppStorage.setOrCreate<string>(
      APP_STORAGE_SOUL_STATE_AVATARS_JSON,
      serializePersonaStateAvatarMap(prefs.stateAvatars),
    );
  } catch (_e) {
    // 非 ArkUI 测试环境忽略
  }
};

export const loadAgentSoulAvatarPrefs = async (): Promise<AgentSoulAvatarPrefs> => {
  let statePreset: string | null = null;
  try {
    const soulState: AgentSoulState = await getAgentSoulSynchronizer().getStore().load();
    if (soulState.avatarPresetId.length > 0 || soulState.syncedGatewayId !== null || soulState.syncedRevision > 0) {
      statePreset = soulState.avatarPresetId;
    }
  } catch (_e) {
    // 忽略读取异常
  }
  try {
    const kv: KeyValueStore = resolveChatKvStore();
    const raw: string | null = await kv.get(AGENT_SOUL_AVATAR_PREFS_KEY);
    if (raw !== null && raw.trim().length > 0) {
      const parsed = JSON.parse(raw) as Partial<AgentSoulAvatarPrefs>;
      const rawPreset: string = statePreset ?? (typeof parsed.preset === 'string' ? parsed.preset : 'muse');
      const prefs: AgentSoulAvatarPrefs = {
        preset: resolveHarmonyAvatarPreset(rawPreset),
        customUri: typeof parsed.customUri === 'string' ? parsed.customUri.trim() : '',
        spriteSheet: parsed.spriteSheet === true,
        stateAvatars: normalizePersonaStateAvatarMap(parsed.stateAvatars),
      };
      publishSoulAvatarPrefsToAppStorage(prefs);
      return prefs;
    }
  } catch (_e) {
    // 回退默认形象预设
  }
  const fallback: AgentSoulAvatarPrefs = {
    preset: resolveHarmonyAvatarPreset(statePreset ?? ''),
    customUri: '',
    spriteSheet: false,
    stateAvatars: createEmptyPersonaStateAvatarMap(),
  };
  publishSoulAvatarPrefsToAppStorage(fallback);
  return fallback;
};

export const saveAgentSoulAvatarPrefs = async (
  preset: string,
  customUri: string,
  spriteSheet: boolean = false,
  stateAvatars?: PersonaStateAvatarMap,
): Promise<AgentSoulAvatarPrefs> => {
  const normalizedPreset: string = resolveHarmonyAvatarPreset(preset);
  const trimmedUri: string = customUri.trim();
  const normalizedStateAvatars: PersonaStateAvatarMap = normalizePersonaStateAvatarMap(stateAvatars);
  const prefs: AgentSoulAvatarPrefs = {
    preset: normalizedPreset,
    customUri: trimmedUri,
    spriteSheet: spriteSheet && trimmedUri.length > 0,
    stateAvatars: normalizedStateAvatars,
  };
  const kv: KeyValueStore = resolveChatKvStore();
  await kv.put(AGENT_SOUL_AVATAR_PREFS_KEY, JSON.stringify(prefs));
  publishSoulAvatarPrefsToAppStorage(prefs);
  // 仅同步内置预设 id(默认 'muse' 对应协议空串 '');自定义图片、sprite 与分状态动图保持纯本机不同步
  if (trimmedUri.length === 0 && !hasAnyPersonaStateAvatar(normalizedStateAvatars)) {
    const syncPresetId: string = normalizedPreset === 'muse' ? '' : normalizedPreset;
    await getAgentSoulSynchronizer().updateLocalAndSync({
      avatarPresetId: syncPresetId,
      source: 'harmony_ui',
    }, 'harmony_ui');
  }
  return prefs;
};

export interface SoulGatewayClientLike {
  getSoul(): Promise<CloudAgentSoulPayload>;
  putSoul(req: CloudAgentSoulPutRequest): Promise<CloudAgentSoulPayload>;
}

export interface AgentSoulCloudSyncDeps {
  store: AgentSoulStore;
  loadConnection: () => Promise<MacGatewayConnection | null>;
  clientFactory: (connection: MacGatewayConnection) => SoulGatewayClientLike;
  onStatePublished?: (state: AgentSoulState) => void;
  onGatewayRevoked?: (connection: MacGatewayConnection, err: MacGatewayError) => Promise<void>;
  localEditDebounceMs?: number;
}

export const publishAgentSoulToAppStorage = (state: AgentSoulState): void => {
  try {
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_DISPLAY_NAME, state.displayName || DEFAULT_AGENT_SOUL_NAME);
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_TAGLINE, state.tagline);
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_USER_ADDRESSING, state.userAddressing);
    AppStorage.setOrCreate<boolean>(APP_STORAGE_SOUL_IS_DEFAULT, state.isDefault);
    // avatarPresetId 在本端不认识时显示默认头像('muse');不改动本机 customUri/sprite
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_AVATAR_PRESET, resolveHarmonyAvatarPreset(state.avatarPresetId));
    AppStorage.setOrCreate<boolean>(APP_STORAGE_SOUL_HAS_CONFLICT_BACKUP, state.conflictBackup !== null);
    AppStorage.setOrCreate<string>(APP_STORAGE_SOUL_CONFLICT_BANNER_TEXT, formatSoulConflictBannerText(state.conflictBackup));
    AppStorage.setOrCreate<boolean>(APP_STORAGE_SOUL_PENDING_PUSH, state.pendingPush);
    const prevTick: number = AppStorage.get<number>(APP_STORAGE_SOUL_REVISION) ?? 0;
    AppStorage.setOrCreate<number>(APP_STORAGE_SOUL_REVISION, prevTick + 1);
  } catch (_e) {
    // 非 ArkUI 测试宿主环境无 AppStorage 时静默忽略
  }
};

const toRemotePayload = (raw: CloudAgentSoulPayload): RemoteAgentSoulPayload => {
  const payload: RemoteAgentSoulPayload = {
    revision: raw.revision,
    updatedAtMs: raw.updatedAtMs,
    displayName: raw.displayName,
    tagline: raw.tagline,
    soulMarkdown: raw.soulMarkdown,
    userAddressing: raw.userAddressing,
    avatarPresetId: raw.avatarPresetId,
    isDefault: raw.isDefault,
    source: raw.source,
    history: Array.isArray(raw.history) ? raw.history : [],
  };
  return payload;
};

const normalizeWriteSource = (raw: string): CloudAgentSoulWriteSource =>
  raw === 'harmony_chat' ? 'harmony_chat' : 'harmony_ui';

const isAuthRevokedError = (err: Error): boolean =>
  err instanceof MacGatewayError
  && (err.kind === 'unauthorized' || err.statusCode === 401
    || (err.statusCode === 403 && err.errorCode === 'device_revoked'));

interface QueuedReconcileRequest {
  epoch: number;
  hint?: number;
  explicitConn?: MacGatewayConnection | null;
  requireRemote?: boolean;
}

export class AgentSoulCloudSynchronizer {
  private readonly deps: AgentSoulCloudSyncDeps;
  private readonly debounceMs: number;
  private activeReconcile: Promise<AgentSoulState> | null = null;
  private queuedRequest: QueuedReconcileRequest | null = null;
  private queuedResolvers: Array<(result: Promise<AgentSoulState>) => void> = [];
  private debounceTimer: number = -1;
  private pairingEpoch: number = 0;

  constructor(deps: AgentSoulCloudSyncDeps) {
    this.deps = deps;
    const configured: number | undefined = deps.localEditDebounceMs;
    this.debounceMs = configured !== undefined && Number.isFinite(configured) && configured >= 0
      ? Math.floor(configured)
      : DEFAULT_LOCAL_EDIT_DEBOUNCE_MS;
  }

  getStore(): AgentSoulStore {
    return this.deps.store;
  }

  private publish(state: AgentSoulState): void {
    publishAgentSoulToAppStorage(state);
    if (this.deps.onStatePublished !== undefined) {
      this.deps.onStatePublished(state);
    }
  }

  private clearDebounceTimer(): void {
    if (this.debounceTimer !== -1) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = -1;
    }
  }

  private scheduleLocalEditReconcile(): void {
    this.clearDebounceTimer();
    if (this.debounceMs === 0) {
      this.reconcile('local_edit').catch((): void => {});
      return;
    }
    this.debounceTimer = setTimeout((): void => {
      this.debounceTimer = -1;
      this.reconcile('local_edit').catch((): void => {});
    }, this.debounceMs);
  }

  async hydrateLocal(forceReload: boolean = false): Promise<AgentSoulState> {
    const state: AgentSoulState = await this.deps.store.load(forceReload);
    this.publish(state);
    return state;
  }

  private async resolveConnection(
    explicitConn?: MacGatewayConnection | null,
  ): Promise<MacGatewayConnection | null> {
    if (explicitConn !== undefined) return explicitConn;
    try {
      return await this.deps.loadConnection();
    } catch (_e) {
      return null;
    }
  }

  async handleGatewayUnpaired(previousGatewayId?: string): Promise<AgentSoulState> {
    this.pairingEpoch++;
    this.clearDebounceTimer();
    const state: AgentSoulState = await this.deps.store.handleGatewayUnpaired(previousGatewayId);
    this.publish(state);
    return state;
  }

  private async handleRevoked(conn: MacGatewayConnection, err: MacGatewayError, epoch: number): Promise<AgentSoulState> {
    if (epoch !== this.pairingEpoch) return await this.deps.store.load();
    hilog.warn(DOMAIN, TAG, 'gateway auth revoked (%{public}d): %{public}s', err.statusCode, err.message);
    if (this.deps.onGatewayRevoked !== undefined) {
      try {
        await this.deps.onGatewayRevoked(conn, err);
      } catch (_e) {
        // 清理失败不阻断本地解绑
      }
    }
    return await this.handleGatewayUnpaired(conn.gatewayId);
  }

  /**
   * 唯一串行同步入口 reconcile(trigger, hint?)（加互斥锁串行执行，§3.1）。
   */
  async reconcile(
    trigger: AgentSoulSyncTrigger,
    hint?: number,
    explicitConn?: MacGatewayConnection | null,
    requireRemote: boolean = false,
  ): Promise<AgentSoulState> {
    // 显式触发 reconcile 时立即吸收尚未触发的本地防抖定时器
    if (trigger !== 'local_edit') {
      this.clearDebounceTimer();
    }
    const normalizedHint: number | undefined = typeof hint === 'number' && Number.isFinite(hint)
      ? Math.max(0, Math.floor(hint))
      : undefined;

    if (this.activeReconcile !== null) {
      // 合并排队中的下一轮请求,保证严格串行不并发踩踏
      const nextQueued: QueuedReconcileRequest = {
        epoch: this.pairingEpoch,
        hint: normalizedHint,
        explicitConn: explicitConn !== undefined || this.queuedRequest?.epoch !== this.pairingEpoch
          ? explicitConn : this.queuedRequest.explicitConn,
        requireRemote: requireRemote || this.queuedRequest?.requireRemote === true,
      };
      this.queuedRequest = nextQueued;
      return await new Promise<AgentSoulState>((resolve): void => {
        this.queuedResolvers.push(resolve);
      });
    }

    this.activeReconcile = this.drainReconcileLoop({
      epoch: this.pairingEpoch,
      hint: normalizedHint,
      explicitConn,
      requireRemote,
    });
    return this.activeReconcile;
  }

  private async drainReconcileLoop(initial: QueuedReconcileRequest): Promise<AgentSoulState> {
    const first: Promise<AgentSoulState> = this.executeReconcileOnce(initial);
    let active: Promise<AgentSoulState> = first;
    try {
      while (true) {
        // 各轮的结果或错误由调用方接收；前一轮失败也必须处理已排队的请求。
        try { await active; } catch (_e) {}
        if (this.queuedRequest === null) break;
        const next: QueuedReconcileRequest = this.queuedRequest;
        this.queuedRequest = null;
        const resolvers = this.queuedResolvers;
        this.queuedResolvers = [];
        active = this.executeReconcileOnce(next);
        for (const resolve of resolvers) resolve(active);
      }
    } finally {
      this.activeReconcile = null;
    }
    return first;
  }

  async reconcileBeforeMessage(): Promise<void> {
    if (this.activeReconcile !== null) {
      // The connection callback already started reconciliation, including any queued rounds.
      await this.activeReconcile;
      if (this.debounceTimer === -1) return;
    }
    if (this.deps.store.peekCached()?.pendingPush === true) {
      await this.reconcile('before_message');
    }
  }

  private async executeReconcileOnce(request: QueuedReconcileRequest): Promise<AgentSoulState> {
    const epoch: number = request.epoch;
    const requireRemote: boolean = request.requireRemote === true;
    if (epoch !== this.pairingEpoch) {
      if (requireRemote) throw new Error('人设配对已变更');
      return this.deps.store.load();
    }
    const conn: MacGatewayConnection | null = await this.resolveConnection(request.explicitConn);
    const seqBefore: number = this.deps.store.getMutationSeq();
    const local: AgentSoulState = await this.deps.store.load();
    if (requireRemote && (conn === null || epoch !== this.pairingEpoch)) throw new Error('人设同步连接不可用');
    if (epoch !== this.pairingEpoch) return local;
    if (conn === null) {
      this.publish(local);
      return local;
    }
    const hint: number | undefined = request.hint;

    const boundToCurrentGateway: boolean = local.syncedGatewayId === conn.gatewayId;
    const fromOtherGateway: boolean = !local.isDefault
      && local.originGatewayId !== null
      && local.originGatewayId !== conn.gatewayId;

    // 已绑定当前网关且存在 pendingPush(且并非来自别的网关的人设):优先执行 PUT(baseRevision=syncedRevision)
    if (boundToCurrentGateway && local.pendingPush && !fromOtherGateway) {
      return await this.pushPendingState(local, local.syncedRevision, conn, epoch, seqBefore, requireRemote);
    }

    // 稳态短路:已绑定当前网关、无 pendingPush 且 hint == syncedRevision → 0 请求直接结束
    if (boundToCurrentGateway && !local.pendingPush && hint !== undefined && hint === local.syncedRevision) {
      return local;
    }

    // 其余情况(首次接入、切网关、冷启动/前台拉取、hint != syncedRevision):执行 GET /v2/soul 并套首次接入规则
    return await this.pullAndApply(conn, epoch, seqBefore, requireRemote);
  }

  private async pushPendingState(
    local: AgentSoulState,
    baseRevision: number,
    conn: MacGatewayConnection,
    epoch: number,
    seqBefore: number,
    requireRemote: boolean,
  ): Promise<AgentSoulState> {
    const client: SoulGatewayClientLike = this.deps.clientFactory(conn);
    const req: CloudAgentSoulPutRequest = {
      displayName: local.displayName,
      tagline: local.tagline,
      soulMarkdown: local.soulMarkdown,
      isDefault: local.isDefault,
      updatedAtMs: local.updatedAtMs > 0 ? local.updatedAtMs : Date.now(),
      source: normalizeWriteSource(local.pendingPushSource || local.source),
      baseRevision,
      userAddressing: local.userAddressing,
      avatarPresetId: local.avatarPresetId,
    };
    try {
      const remote: CloudAgentSoulPayload = await client.putSoul(req);
      if (epoch !== this.pairingEpoch) {
        if (requireRemote) throw new Error('人设配对已变更');
        return await this.deps.store.load();
      }
      const synced: AgentSoulState = await this.deps.store.markSyncedFromPut(
        toRemotePayload(remote),
        conn.gatewayId,
        seqBefore,
      );
      this.publish(synced);
      // 若 PUT 飞行期间又有新的本地编辑,keep pending 并排队再推一次
      if (synced.pendingPush && this.queuedRequest === null && epoch === this.pairingEpoch) {
        this.queuedRequest = { epoch, explicitConn: conn };
      }
      return synced;
    } catch (e) {
      const err: Error = e as Error;
      if (epoch !== this.pairingEpoch) {
        if (requireRemote) throw err;
        return await this.deps.store.load();
      }

      // 409 soul_revision_conflict: 本地草稿入 conflictBackup 独立槽,应用云端,清 pending,不自动重推
      if (err instanceof MacGatewayError && err.isSoulRevisionConflict) {
        let remoteCurrent: CloudAgentSoulPayload | undefined = err.soulConflictCurrent;
        if (remoteCurrent === undefined) {
          try {
            remoteCurrent = await client.getSoul();
          } catch (_fetchErr) {
            // 取不到 current 时保持 pendingPush 留待下次重调
            hilog.warn(DOMAIN, TAG, 'PUT /v2/soul 409 without current body and fallback GET failed');
            if (requireRemote) throw err;
            return await this.deps.store.load();
          }
        }
        if (epoch !== this.pairingEpoch) return await this.deps.store.load();
        const resolved: AgentSoulState = await this.deps.store.applyConflictFromPut(
          toRemotePayload(remoteCurrent),
          conn.gatewayId,
        );
        this.publish(resolved);
        return resolved;
      }

      // Permission errors do not revoke a pairing unless the server says so.
      if (isAuthRevokedError(err)) {
        const state: AgentSoulState = await this.handleRevoked(conn, err as MacGatewayError, epoch);
        if (requireRemote) throw err;
        return state;
      }

      // 400: 清除 pendingPush 并记日志,防止死循环
      if (err instanceof MacGatewayError && err.statusCode === 400) {
        hilog.warn(DOMAIN, TAG, 'PUT /v2/soul rejected with 400 (%{public}s); clearing pendingPush', err.errorCode || err.message);
        const cleared: AgentSoulState = await this.deps.store.clearPendingPush(seqBefore);
        this.publish(cleared);
        if (requireRemote) throw err;
        return cleared;
      }

      // 404: 旧版网关无 /v2/soul,静默降级为纯本地模式
      if (err instanceof MacGatewayError && err.statusCode === 404) {
        hilog.info(DOMAIN, TAG, 'PUT /v2/soul returned 404; degraded to local-only');
        if (requireRemote) throw err;
        return await this.deps.store.load();
      }

      // 网络错误 / 5xx: 保持 pendingPush=true,下次切前台或网络恢复自动补推,绝不丢稿
      const kept: AgentSoulState = await this.deps.store.markPendingPush();
      this.publish(kept);
      hilog.warn(DOMAIN, TAG, 'PUT /v2/soul failed (pendingPush retained): %{public}s', err.message);
      if (requireRemote) throw err;
      return kept;
    }
  }

  private async pullAndApply(
    conn: MacGatewayConnection,
    epoch: number,
    seqBefore: number,
    requireRemote: boolean,
  ): Promise<AgentSoulState> {
    const local: AgentSoulState = await this.deps.store.load();
    if (epoch !== this.pairingEpoch) return local;
    this.publish(local);
    try {
      const client: SoulGatewayClientLike = this.deps.clientFactory(conn);
      const remoteRaw: CloudAgentSoulPayload = await client.getSoul();
      if (epoch !== this.pairingEpoch) {
        if (requireRemote) throw new Error('人设配对已变更');
        return await this.deps.store.load();
      }

      // 若 GET 飞行期间本地发生了新编辑,绝不覆盖本地草稿,转交 pendingPush 推送
      if (this.deps.store.getMutationSeq() !== seqBefore) {
        const latestSeq: number = this.deps.store.getMutationSeq();
        const latestLocal: AgentSoulState = await this.deps.store.load();
        if (epoch !== this.pairingEpoch) return latestLocal;
        if (latestLocal.pendingPush && latestLocal.syncedGatewayId === conn.gatewayId) {
          return this.pushPendingState(
            latestLocal,
            latestLocal.syncedRevision,
            conn,
            epoch,
            latestSeq,
            requireRemote,
          );
        }
        return latestLocal;
      }

      const remotePayload: RemoteAgentSoulPayload = toRemotePayload(remoteRaw);
      const remoteRev: number = typeof remotePayload.revision === 'number' && Number.isFinite(remotePayload.revision)
        ? Math.max(0, Math.floor(remotePayload.revision))
        : 0;

      // 已绑定当前网关且非首次接入,若 remote.revision == syncedRevision ，无需覆盖或重复播种
      if (
        local.syncedGatewayId === conn.gatewayId
        && remoteRev === local.syncedRevision
        && !local.pendingPush
      ) {
        return local;
      }

      const applyRes: AgentSoulRemoteApplyResult = await this.deps.store.applyRemoteSoul(
        remotePayload,
        conn.gatewayId,
        seqBefore,
      );
      if (epoch !== this.pairingEpoch) return await this.deps.store.load();

      if (applyRes.shouldSeedRemote) {
        // 首次接入规则 1: 云端 rev==0 & 本机自定义 & origin 为空或等于当前网关 → PUT(baseRevision=0) 写种子
        const seedSeq: number = this.deps.store.getMutationSeq();
        const seed: AgentSoulState = await this.deps.store.prepareForGateway(conn.gatewayId, true);
        if (epoch !== this.pairingEpoch) return this.deps.store.load();
        return this.pushPendingState(seed, 0, conn, epoch, seedSeq, requireRemote);
      }

      if (applyRes.applied || applyRes.conflictBackedUp) {
        // 远端版本更新了本地存储:仅发布 UI 状态,严禁回环触发 PUT(不变量 I1)
        this.publish(applyRes.state);
      }
      return applyRes.state;
    } catch (e) {
      const err: Error = e as Error;
      if (epoch !== this.pairingEpoch) {
        if (requireRemote) throw err;
        return await this.deps.store.load();
      }
      if (isAuthRevokedError(err)) {
        const state: AgentSoulState = await this.handleRevoked(conn, err as MacGatewayError, epoch);
        if (requireRemote) throw err;
        return state;
      }
      if (err instanceof MacGatewayError && err.statusCode === 404) {
        hilog.info(DOMAIN, TAG, 'remote /v2/soul returned 404; staying local-only');
      } else {
        hilog.warn(DOMAIN, TAG, 'reconcile GET /v2/soul skipped: %{public}s', err.message);
      }
      if (requireRemote) throw err;
      return local;
    }
  }

  async syncFromCloudOnce(explicitConn?: MacGatewayConnection | null): Promise<AgentSoulState> {
    return await this.reconcile('manual', undefined, explicitConn);
  }

  async observeRemoteSoulRevision(
    soulRevision: number | undefined,
    explicitConn?: MacGatewayConnection | null,
  ): Promise<void> {
    if (typeof soulRevision !== 'number' || !Number.isFinite(soulRevision)) return;
    const rev: number = Math.max(0, Math.floor(soulRevision));
    await this.reconcile('revision_hint', rev, explicitConn);
  }

  async notifyNetworkRecovered(explicitConn?: MacGatewayConnection | null): Promise<AgentSoulState> {
    const local: AgentSoulState = await this.deps.store.load();
    if (!local.pendingPush) return local;
    return await this.reconcile('network_recovered', undefined, explicitConn);
  }

  async updateLocalAndSync(
    patch: AgentSoulUpdatePatch,
    syncSource: CloudAgentSoulWriteSource,
  ): Promise<AgentSoulMutationResult> {
    const normalizedPatch: AgentSoulUpdatePatch = {
      displayName: patch.displayName,
      tagline: patch.tagline,
      soulMarkdown: patch.soulMarkdown,
      userAddressing: patch.userAddressing,
      avatarPresetId: patch.avatarPresetId,
      source: syncSource,
      nowMs: patch.nowMs,
    };
    const res: AgentSoulMutationResult = await this.deps.store.updateLocal(normalizedPatch);
    this.publish(res.state);
    if (res.changed) {
      this.scheduleLocalEditReconcile();
    }
    return res;
  }

  async restoreHistoryAndSync(
    snapshotId: string,
    syncSource: CloudAgentSoulWriteSource = 'harmony_ui',
  ): Promise<AgentSoulMutationResult> {
    const res: AgentSoulMutationResult = await this.deps.store.restoreHistory(snapshotId, syncSource);
    this.publish(res.state);
    if (res.changed) {
      this.scheduleLocalEditReconcile();
    }
    return res;
  }

  async resetToDefaultAndSync(
    syncSource: CloudAgentSoulWriteSource = 'harmony_ui',
  ): Promise<AgentSoulMutationResult> {
    const res: AgentSoulMutationResult = await this.deps.store.resetToDefault(syncSource);
    this.publish(res.state);
    if (res.changed) {
      this.scheduleLocalEditReconcile();
    }
    return res;
  }

  /**
   * "恢复本机版本"(§3.1):把 conflictBackup 写回本地、置 pendingPush、立即走 reconcile(baseRevision 为最新值)。
   */
  async restoreConflictBackupAndSync(
    syncSource: CloudAgentSoulWriteSource = 'harmony_ui',
    explicitConn?: MacGatewayConnection | null,
  ): Promise<AgentSoulMutationResult> {
    const res: AgentSoulMutationResult = await this.deps.store.restoreConflictBackup(syncSource);
    this.publish(res.state);
    if (res.changed) {
      const reconciled: AgentSoulState = await this.reconcile('restore_backup', undefined, explicitConn);
      return { state: reconciled, changed: true };
    }
    return res;
  }

  async dismissConflictBackup(): Promise<AgentSoulState> {
    const state: AgentSoulState = await this.deps.store.dismissConflictBackup();
    this.publish(state);
    return state;
  }
}

let singletonSync: AgentSoulCloudSynchronizer | null = null;
let singletonKvRef: KeyValueStore | null = null;

export const getAgentSoulSynchronizer = (): AgentSoulCloudSynchronizer => {
  const kv: KeyValueStore = resolveChatKvStore();
  if (singletonSync === null || singletonKvRef !== kv) {
    singletonKvRef = kv;
    singletonSync = new AgentSoulCloudSynchronizer({
      store: new AgentSoulStore(kv),
      loadConnection: (): Promise<MacGatewayConnection | null> => loadCloudPreferredGatewayConnection(resolveChatKvStore()),
      clientFactory: (c: MacGatewayConnection): SoulGatewayClientLike => MacGatewayClient.of(c),
      onGatewayRevoked: async (conn: MacGatewayConnection, _err: MacGatewayError): Promise<void> => {
        await clearRevokedGatewayPairing(kv, conn);
      },
    });
  }
  return singletonSync;
};

export const loadAgentSoulState = (forceReload: boolean = false): Promise<AgentSoulState> =>
  getAgentSoulSynchronizer().getStore().load(forceReload);

export const hydrateAgentSoulOnForeground = (): void => {
  const sync: AgentSoulCloudSynchronizer = getAgentSoulSynchronizer();
  loadAgentSoulAvatarPrefs().catch((): void => {});
  sync.hydrateLocal().then((): Promise<AgentSoulState> => sync.reconcile('foreground')).catch((): void => {});
};

export const notifyAgentSoulNetworkRecovered = (): void => {
  getAgentSoulSynchronizer().notifyNetworkRecovered().catch((): void => {});
};

export const syncAgentSoulFromCloud = (
  conn?: MacGatewayConnection | null,
  trigger: AgentSoulSyncTrigger = 'manual',
): void => {
  const sync: AgentSoulCloudSynchronizer = getAgentSoulSynchronizer();
  if (conn === undefined) {
    sync.reconcile(trigger).catch((): void => {});
  } else if (conn !== null) {
    loadCloudPreferredGatewayConnection(resolveChatKvStore()).then((current: MacGatewayConnection | null): void => {
      if (sameApprovalPairing(current, conn)) sync.reconcile(trigger, undefined, conn).catch((): void => {});
    }).catch((): void => {});
  }
};

export const handleAgentSoulGatewayUnpaired = (previousGatewayId?: string): Promise<AgentSoulState> =>
  getAgentSoulSynchronizer().handleGatewayUnpaired(previousGatewayId);

export const observeGatewaySoulRevision = (
  soulRevision: number | undefined,
  conn?: MacGatewayConnection | null,
): void => {
  if (conn === undefined) {
    getAgentSoulSynchronizer().observeRemoteSoulRevision(soulRevision).catch((): void => {});
  } else if (conn !== null) {
    loadCloudPreferredGatewayConnection(resolveChatKvStore()).then((current: MacGatewayConnection | null): void => {
      if (sameApprovalPairing(current, conn)) {
        getAgentSoulSynchronizer().observeRemoteSoulRevision(soulRevision, conn).catch((): void => {});
      }
    }).catch((): void => {});
  }
};

export const updateAgentSoulFromUi = (
  displayName: string,
  tagline: string,
  soulMarkdown: string | undefined,
  userAddressing?: string,
  avatarPresetId?: string,
): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().updateLocalAndSync({
    displayName,
    tagline,
    soulMarkdown,
    userAddressing,
    avatarPresetId,
    source: 'harmony_ui',
  }, 'harmony_ui');

export const restoreAgentSoulSnapshotFromUi = (snapshotId: string): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().restoreHistoryAndSync(snapshotId, 'harmony_ui');

export const resetAgentSoulFromUi = (): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().resetToDefaultAndSync('harmony_ui');

export const restoreAgentSoulConflictBackupFromUi = (): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().restoreConflictBackupAndSync('harmony_ui');

export const dismissAgentSoulConflictBackupFromUi = (): Promise<AgentSoulState> =>
  getAgentSoulSynchronizer().dismissConflictBackup();

export const updateAgentSoulFromChat = (patch: AgentSoulUpdatePatch): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().updateLocalAndSync({
    displayName: patch.displayName,
    tagline: patch.tagline,
    soulMarkdown: patch.soulMarkdown,
    userAddressing: patch.userAddressing,
    avatarPresetId: patch.avatarPresetId,
    source: 'harmony_chat',
    nowMs: patch.nowMs,
  }, 'harmony_chat');

export const resetAgentSoulFromChat = (): Promise<AgentSoulMutationResult> =>
  getAgentSoulSynchronizer().resetToDefaultAndSync('harmony_chat');
