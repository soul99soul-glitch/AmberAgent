// proactive_contract.ts — 心跳间隔、克制配额与自动表情设置契约（纯 ArkTS）
// 对齐服务端 GET /v2/proactive/summary 与 PATCH /v2/proactive/restraint

export const HEARTBEAT_INTERVAL_PRESETS: ReadonlyArray<number> = [0, 15, 30, 60, 120, 240];
export const HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES: number = 30;
export const HEARTBEAT_MIN_ACTIVE_INTERVAL_MINUTES: number = 15;
export const HEARTBEAT_MAX_INTERVAL_MINUTES: number = 1440;
export const HEARTBEAT_MAX_DIGS_PER_DAY_MAX: number = 48;
export const HEARTBEAT_MAX_TOKENS_PER_DAY_MAX: number = 500000;
export const HEARTBEAT_MAX_DELIVERIES_PER_DAY_MAX: number = 5;
export const AUTO_REACTIONS_PREF_KEY: string = 'proactive_auto_reactions_enabled_v1';

export interface ProactiveMutedTopicDto {
  topicKey: string;
  untilEpochMs: number;
}

export interface ProactiveRestraintSnapshot {
  quietHoursEnabled: boolean;
  quietHoursStart: string;
  quietHoursEnd: string;
  zoneId: string;
  dailyMaxPushes: number;
  pushesToday: number;
  remainingToday: number;
  bufferedPulseCount: number;
  mutedTopicsCount: number;
  pulseEnabled: boolean;
  pulseTime: string;
  commitmentExtractionEnabled: boolean;
  mutedTopics: ProactiveMutedTopicDto[];
  heartbeatIntervalMinutes: number;
  heartbeatMaxDigsPerDay: number;
  heartbeatMaxTokensPerDay: number;
  heartbeatMaxDeliveriesPerDay: number;
  heartbeatDigsToday: number;
  heartbeatTokensUsedToday: number;
  heartbeatTokensReservedToday: number;
  heartbeatDeliveriesToday: number;
  heartbeatLastCheckAtMs: number | null;
  heartbeatNextEligibleAtMs: number | null;
  heartbeatConfigVersion: number;
  autoReactionsEnabled: boolean;
  autoReactionsSupportedByServer: boolean;
}

export interface ProactiveSummaryDto {
  restraint: ProactiveRestraintSnapshot;
  monitorsCount: number;
  webhooksCount: number;
  wakeupsCount: number;
  recentRunsCount: number;
}

export interface ProactiveRestraintDraft {
  quietHoursEnabled?: boolean;
  quietHoursStart?: string;
  quietHoursEnd?: string;
  heartbeatIntervalMinutes?: number;
  heartbeatMaxDigsPerDay?: number;
  heartbeatMaxTokensPerDay?: number;
  heartbeatMaxDeliveriesPerDay?: number;
  autoReactionsEnabled?: boolean;
}

export interface ProactiveRestraintPatchPayload {
  quietHoursEnabled?: boolean;
  quietHoursStart?: string;
  quietHoursEnd?: string;
  heartbeatIntervalMinutes?: number;
  heartbeatMaxDigsPerDay?: number;
  heartbeatMaxTokensPerDay?: number;
  heartbeatMaxDeliveriesPerDay?: number;
  autoReactionsEnabled?: boolean;
}

export interface ProactiveRestraintPatchBuildResult {
  ok: boolean;
  patch: ProactiveRestraintPatchPayload;
  changedKeys: string[];
  error?: string;
}

export interface HeartbeatIntervalValidation {
  ok: boolean;
  value?: number;
  error?: string;
}

export interface ProactiveFeedbackResultDto {
  ok: boolean;
  action: string;
  applied: boolean;
  wakeupId?: string;
  mutedUntilEpochMs?: number;
}

const HH_MM_REGEX: RegExp = /^([01]\d|2[0-3]):[0-5]\d$/;
const STRICT_INT_STRING_REGEX: RegExp = /^-?\d+$/;

const nonNegInt = (raw: number | null | undefined, fallback: number): number => {
  if (typeof raw !== 'number' || !Number.isFinite(raw) || raw < 0) return fallback;
  return Math.floor(raw);
};

const isStrictInt = (raw: number | undefined): boolean =>
  typeof raw === 'number' && Number.isFinite(raw) && Math.floor(raw) === raw;

export const validateHeartbeatIntervalInput = (raw: string | number): HeartbeatIntervalValidation => {
  let num: number;
  if (typeof raw === 'number') {
    if (!Number.isFinite(raw) || Math.floor(raw) !== raw) {
      return { ok: false, error: '心跳间隔必须为整数（0 或 15–1440 分钟）' };
    }
    num = raw;
  } else {
    const trimmed: string = raw.trim();
    if (trimmed.length === 0 || !STRICT_INT_STRING_REGEX.test(trimmed)) {
      return { ok: false, error: '心跳间隔必须为整数（0 或 15–1440 分钟）' };
    }
    num = Number.parseInt(trimmed, 10);
  }
  if (num === 0) return { ok: true, value: 0 };
  if (num < HEARTBEAT_MIN_ACTIVE_INTERVAL_MINUTES || num > HEARTBEAT_MAX_INTERVAL_MINUTES) {
    return {
      ok: false,
      error: `心跳间隔必须为 0（关闭）或 ${HEARTBEAT_MIN_ACTIVE_INTERVAL_MINUTES}–${HEARTBEAT_MAX_INTERVAL_MINUTES} 分钟`,
    };
  }
  return { ok: true, value: num };
};

export const normalizeProactiveRestraintSnapshot = (
  raw: Partial<ProactiveRestraintSnapshot> & { agentReactionsEnabled?: boolean } | null | undefined,
  localAutoReactionsFallback: boolean = true,
): ProactiveRestraintSnapshot => {
  const src = raw ?? {};
  const muted: ProactiveMutedTopicDto[] = Array.isArray(src.mutedTopics)
    ? src.mutedTopics
      .filter((m: ProactiveMutedTopicDto): boolean =>
        m !== null && typeof m === 'object' && typeof m.topicKey === 'string' && m.topicKey.trim().length > 0)
      .map((m: ProactiveMutedTopicDto): ProactiveMutedTopicDto => ({
        topicKey: m.topicKey.trim(),
        untilEpochMs: nonNegInt(m.untilEpochMs, 0),
      }))
    : [];
  const hasServerAutoReact: boolean = typeof src.autoReactionsEnabled === 'boolean'
    || typeof src.agentReactionsEnabled === 'boolean';
  const autoReactionsEnabled: boolean = typeof src.autoReactionsEnabled === 'boolean'
    ? src.autoReactionsEnabled
    : (typeof src.agentReactionsEnabled === 'boolean' ? src.agentReactionsEnabled : localAutoReactionsFallback);
  return {
    quietHoursEnabled: typeof src.quietHoursEnabled === 'boolean' ? src.quietHoursEnabled : true,
    quietHoursStart: typeof src.quietHoursStart === 'string' && HH_MM_REGEX.test(src.quietHoursStart.trim())
      ? src.quietHoursStart.trim() : '23:00',
    quietHoursEnd: typeof src.quietHoursEnd === 'string' && HH_MM_REGEX.test(src.quietHoursEnd.trim())
      ? src.quietHoursEnd.trim() : '08:00',
    zoneId: typeof src.zoneId === 'string' && src.zoneId.trim().length > 0 ? src.zoneId.trim() : 'Asia/Shanghai',
    dailyMaxPushes: nonNegInt(src.dailyMaxPushes, 5),
    pushesToday: nonNegInt(src.pushesToday, 0),
    remainingToday: nonNegInt(src.remainingToday, 5),
    bufferedPulseCount: nonNegInt(src.bufferedPulseCount, 0),
    mutedTopicsCount: nonNegInt(src.mutedTopicsCount, muted.length),
    pulseEnabled: typeof src.pulseEnabled === 'boolean' ? src.pulseEnabled : true,
    pulseTime: typeof src.pulseTime === 'string' && HH_MM_REGEX.test(src.pulseTime.trim())
      ? src.pulseTime.trim() : '08:30',
    commitmentExtractionEnabled: typeof src.commitmentExtractionEnabled === 'boolean'
      ? src.commitmentExtractionEnabled : true,
    mutedTopics: muted,
    heartbeatIntervalMinutes: nonNegInt(src.heartbeatIntervalMinutes, 0),
    heartbeatMaxDigsPerDay: nonNegInt(src.heartbeatMaxDigsPerDay, 8),
    heartbeatMaxTokensPerDay: nonNegInt(src.heartbeatMaxTokensPerDay, 60000),
    heartbeatMaxDeliveriesPerDay: nonNegInt(src.heartbeatMaxDeliveriesPerDay, 2),
    heartbeatDigsToday: nonNegInt(src.heartbeatDigsToday, 0),
    heartbeatTokensUsedToday: nonNegInt(src.heartbeatTokensUsedToday, 0),
    heartbeatTokensReservedToday: nonNegInt(src.heartbeatTokensReservedToday, 0),
    heartbeatDeliveriesToday: nonNegInt(src.heartbeatDeliveriesToday, 0),
    heartbeatLastCheckAtMs: typeof src.heartbeatLastCheckAtMs === 'number' && Number.isFinite(src.heartbeatLastCheckAtMs)
      ? Math.floor(src.heartbeatLastCheckAtMs) : null,
    heartbeatNextEligibleAtMs: typeof src.heartbeatNextEligibleAtMs === 'number' && Number.isFinite(src.heartbeatNextEligibleAtMs)
      ? Math.floor(src.heartbeatNextEligibleAtMs) : null,
    heartbeatConfigVersion: nonNegInt(src.heartbeatConfigVersion, 0),
    autoReactionsEnabled,
    autoReactionsSupportedByServer: hasServerAutoReact,
  };
};

export interface RawProactiveSummaryPayload {
  restraint?: Partial<ProactiveRestraintSnapshot> & { agentReactionsEnabled?: boolean };
  monitors?: Object[];
  webhooks?: Object[];
  wakeups?: Object[];
  recentRuns?: Object[];
}

export const normalizeProactiveSummary = (
  raw: RawProactiveSummaryPayload | null | undefined,
  localAutoReactionsFallback: boolean = true,
): ProactiveSummaryDto | null => {
  if (raw === null || raw === undefined || raw.restraint === undefined || raw.restraint === null) {
    return null;
  }
  return {
    restraint: normalizeProactiveRestraintSnapshot(raw.restraint, localAutoReactionsFallback),
    monitorsCount: Array.isArray(raw.monitors) ? raw.monitors.length : 0,
    webhooksCount: Array.isArray(raw.webhooks) ? raw.webhooks.length : 0,
    wakeupsCount: Array.isArray(raw.wakeups) ? raw.wakeups.length : 0,
    recentRunsCount: Array.isArray(raw.recentRuns) ? raw.recentRuns.length : 0,
  };
};

export const buildProactiveRestraintPatch = (
  current: ProactiveRestraintSnapshot,
  draft: ProactiveRestraintDraft,
): ProactiveRestraintPatchBuildResult => {
  const patch: ProactiveRestraintPatchPayload = {};
  const changedKeys: string[] = [];

  if (draft.heartbeatIntervalMinutes !== undefined) {
    const check = validateHeartbeatIntervalInput(draft.heartbeatIntervalMinutes);
    if (!check.ok || check.value === undefined) {
      return { ok: false, patch: {}, changedKeys: [], error: check.error };
    }
    if (check.value !== current.heartbeatIntervalMinutes) {
      patch.heartbeatIntervalMinutes = check.value;
      changedKeys.push('heartbeatIntervalMinutes');
    }
  }

  if (draft.heartbeatMaxDigsPerDay !== undefined) {
    if (!isStrictInt(draft.heartbeatMaxDigsPerDay)
      || draft.heartbeatMaxDigsPerDay < 0
      || draft.heartbeatMaxDigsPerDay > HEARTBEAT_MAX_DIGS_PER_DAY_MAX) {
      return {
        ok: false, patch: {}, changedKeys: [],
        error: `每日检查上限必须为 0–${HEARTBEAT_MAX_DIGS_PER_DAY_MAX} 的整数`,
      };
    }
    if (draft.heartbeatMaxDigsPerDay !== current.heartbeatMaxDigsPerDay) {
      patch.heartbeatMaxDigsPerDay = draft.heartbeatMaxDigsPerDay;
      changedKeys.push('heartbeatMaxDigsPerDay');
    }
  }

  if (draft.heartbeatMaxTokensPerDay !== undefined) {
    if (!isStrictInt(draft.heartbeatMaxTokensPerDay)
      || draft.heartbeatMaxTokensPerDay < 0
      || draft.heartbeatMaxTokensPerDay > HEARTBEAT_MAX_TOKENS_PER_DAY_MAX) {
      return {
        ok: false, patch: {}, changedKeys: [],
        error: `每日 Token 上限必须为 0–${HEARTBEAT_MAX_TOKENS_PER_DAY_MAX} 的整数`,
      };
    }
    if (draft.heartbeatMaxTokensPerDay !== current.heartbeatMaxTokensPerDay) {
      patch.heartbeatMaxTokensPerDay = draft.heartbeatMaxTokensPerDay;
      changedKeys.push('heartbeatMaxTokensPerDay');
    }
  }

  if (draft.heartbeatMaxDeliveriesPerDay !== undefined) {
    if (!isStrictInt(draft.heartbeatMaxDeliveriesPerDay)
      || draft.heartbeatMaxDeliveriesPerDay < 0
      || draft.heartbeatMaxDeliveriesPerDay > HEARTBEAT_MAX_DELIVERIES_PER_DAY_MAX) {
      return {
        ok: false, patch: {}, changedKeys: [],
        error: `每日补充上限必须为 0–${HEARTBEAT_MAX_DELIVERIES_PER_DAY_MAX} 的整数`,
      };
    }
    if (draft.heartbeatMaxDeliveriesPerDay !== current.heartbeatMaxDeliveriesPerDay) {
      patch.heartbeatMaxDeliveriesPerDay = draft.heartbeatMaxDeliveriesPerDay;
      changedKeys.push('heartbeatMaxDeliveriesPerDay');
    }
  }

  if (draft.quietHoursEnabled !== undefined && draft.quietHoursEnabled !== current.quietHoursEnabled) {
    patch.quietHoursEnabled = draft.quietHoursEnabled;
    changedKeys.push('quietHoursEnabled');
  }

  if (draft.quietHoursStart !== undefined) {
    const start: string = draft.quietHoursStart.trim();
    if (!HH_MM_REGEX.test(start)) {
      return { ok: false, patch: {}, changedKeys: [], error: '静默开始时间须为 HH:mm 格式' };
    }
    if (start !== current.quietHoursStart) {
      patch.quietHoursStart = start;
      changedKeys.push('quietHoursStart');
    }
  }

  if (draft.quietHoursEnd !== undefined) {
    const end: string = draft.quietHoursEnd.trim();
    if (!HH_MM_REGEX.test(end)) {
      return { ok: false, patch: {}, changedKeys: [], error: '静默结束时间须为 HH:mm 格式' };
    }
    if (end !== current.quietHoursEnd) {
      patch.quietHoursEnd = end;
      changedKeys.push('quietHoursEnd');
    }
  }

  if (draft.autoReactionsEnabled !== undefined && draft.autoReactionsEnabled !== current.autoReactionsEnabled) {
    patch.autoReactionsEnabled = draft.autoReactionsEnabled;
    changedKeys.push('autoReactionsEnabled');
  }

  return { ok: true, patch, changedKeys };
};

export const formatHeartbeatIntervalLabel = (minutes: number): string => {
  if (minutes <= 0) return '关闭';
  if (minutes === HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES) return `${minutes} 分钟（推荐）`;
  if (minutes >= 60 && minutes % 60 === 0) return `${minutes / 60} 小时`;
  return `${minutes} 分钟`;
};
