// proactive_contract.ts — 心跳间隔、克制配额与自动表情设置契约（纯 ArkTS）
// 对齐服务端 GET /v2/proactive/summary 与 PATCH /v2/proactive/restraint

export const HEARTBEAT_INTERVAL_PRESETS: ReadonlyArray<number> = [0, 15, 30, 60, 120, 240];
export const HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES: number = 30;
export const HEARTBEAT_MIN_ACTIVE_INTERVAL_MINUTES: number = 15;
export const HEARTBEAT_MAX_INTERVAL_MINUTES: number = 1440;
export const HEARTBEAT_MAX_DIGS_PER_DAY_MAX: number = 48;
export const HEARTBEAT_MAX_TOKENS_PER_DAY_MAX: number = 500000;
export const HEARTBEAT_MAX_DELIVERIES_PER_DAY_MAX: number = 5;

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
  raw: Partial<ProactiveRestraintSnapshot> | null | undefined,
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
    autoReactionsEnabled: src.autoReactionsEnabled === true,
    autoReactionsSupportedByServer: typeof src.autoReactionsEnabled === 'boolean',
  };
};

export interface RawProactiveSummaryPayload {
  restraint?: Partial<ProactiveRestraintSnapshot>;
  monitors?: Object[];
  webhooks?: Object[];
  wakeups?: Object[];
  recentRuns?: Object[];
}

export const normalizeProactiveSummary = (
  raw: RawProactiveSummaryPayload | null | undefined,
): ProactiveSummaryDto | null => {
  if (raw === null || raw === undefined || raw.restraint === undefined || raw.restraint === null
    || !isStrictInt(raw.restraint.heartbeatIntervalMinutes)) {
    return null;
  }
  return {
    restraint: normalizeProactiveRestraintSnapshot(raw.restraint),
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

  if (draft.autoReactionsEnabled !== undefined && !current.autoReactionsSupportedByServer) {
    return { ok: false, patch: {}, changedKeys: [], error: '当前网关不支持设置自动表情' };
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

// ===== 便签墙与主动提醒过期 / 近重复事件去重契约（对齐 Android ce9d207e1 + iOS 93b12c98 + Cloud 888a876f）=====

export const NOTES_WALL_INSIGHT_RETENTION_MS: number = 72 * 3_600_000;
export const NOTES_WALL_PREP_CARD_TTL_MS: number = 2 * 3_600_000;
export const NOTES_WALL_CLOUD_MAX_AGE_MS: number = 7 * 86_400_000;
export const NOTES_WALL_MAX_GRID_NOTES: number = 12;

export interface ProactiveEventMetaLike {
  sourceLabel?: string | null;
  category?: string | null;
  topicKey?: string | null;
  expiresAtMs?: number | null;
}

export interface ProactiveDedupCandidate {
  title: string;
  body: string;
  topicKey?: string | null;
  dedupKey?: string | null;
  sourceLabel?: string | null;
  category?: string | null;
  isSchedule?: boolean;
}

const COUNTDOWN_MINUTES_RE: RegExp = /(?:约\s*)?(\d{1,3})\s*分钟后(?:开始)?/;
const COUNTDOWN_TITLE_TAIL_RE: RegExp = /\s*(?:\d{1,3}\s*分钟后开始|即将开始|马上开始).*$/;
const SCHEDULE_BODY_TIME_RE: RegExp = /将在\s*\d{1,2}:\d{2}.*$/;
const DATE_MONTH_DAY_RE: RegExp = /(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]/g;
const DATE_DAY_ONLY_RE: RegExp = /(?:^|[^\d])(\d{1,2})\s*[日号]/g;
const WEEKDAY_RE: RegExp = /(?:周|星期|礼拜)([一二三四五六日天])/g;
const ASCII_WORD_RE: RegExp = /[a-z0-9]{2,}/g;
const CJK_RUN_RE: RegExp = /[\u4E00-\u9FFF]{2,}/g;
const NON_ALNUM_CJK_RE: RegExp = /[^\u4E00-\u9FFFa-zA-Z0-9]+/g;

const INSIGHT_SOURCE_LABELS: ReadonlyArray<string> = ['洞察留言', '主动关怀'];
const INSIGHT_CATEGORIES: ReadonlyArray<string> = [
  'PROACTIVE_INSIGHT',
  'INSIGHT_CHECKIN',
  'CARE_CHECKIN',
  'INSIGHT',
  'CARE',
];
const SCHEDULE_SOURCE_LABELS: ReadonlyArray<string> = ['日程提醒', '日程冲突', '会前准备', '约定提醒'];
const SCHEDULE_CATEGORIES: ReadonlyArray<string> = ['CALENDAR', 'SCHEDULE', 'PREP', 'COMMITMENT', 'REMINDER'];

export const RECOGNIZED_PROACTIVE_SOURCE_LABELS: ReadonlyArray<string> = [
  '洞察留言',
  '主动关怀',
  '待办提醒',
  '日程提醒',
  '日程冲突',
  '会前准备',
  '约定提醒',
  '网页监控',
  '邮件跟进',
  '晨报',
  '自设提醒',
];

const CONVERSATIONAL_FILLERS: ReadonlyArray<string> = [
  '就剩两天了', '就剩一天了', '头天晚上', '可甭忘了', '可别忘了', '别耽误了',
  '今儿个', '今黑儿', '甭忘了', '别忘了', '别耽误', '有两样', '这几样',
  '宝宝', '恁那', '甭忘', '别忘', '还得', '这周', '本周', '今晚', '明晚',
  '今早', '明早', '两样', '几样', '记得', '提醒', '注意', '千万', '不要',
  '可别', '可甭', '一下', '一点', '咧', '啊', '呢', '吧', '呀', '嘛', '哈',
];

const GENERIC_CJK_STOP_BIGRAMS: Set<string> = new Set<string>([
  '今天', '明天', '昨天', '晚上', '下午', '上午', '早上', '凌晨', '时候', '时间',
  '东西', '事情', '情况', '方面', '下来', '起来', '出去', '回来', '还有', '还是',
  '就是', '这个', '那个', '这些', '那些', '可以', '已经', '应该', '容易', '比较',
  '可能', '目前', '现在', '最近', '准备', '安排', '开始', '结束', '分钟', '小时',
  '两场', '一遍', '再来', '连着', '怕是', '后半', '半夜', '往后', '见着', '摆出',
  '出来', '别漏', '揣上', '剩下', '两天', '一天', '有点', '一些', '一个', '一样',
  '消息', '动态', '留言', '发现', '提醒', '建议', '关注', '留意',
]);

interface TokenSpan {
  start: number;
  end: number;
}

const trimStr = (raw: string | null | undefined): string => (typeof raw === 'string' ? raw.trim() : '');

export const isInsightProactiveMeta = (meta: ProactiveEventMetaLike | null | undefined): boolean => {
  if (meta === null || meta === undefined) return false;
  const label: string = trimStr(meta.sourceLabel);
  if (label.length > 0 && INSIGHT_SOURCE_LABELS.indexOf(label) >= 0) return true;
  const category: string = trimStr(meta.category).toUpperCase();
  if (category.length > 0 && INSIGHT_CATEGORIES.indexOf(category) >= 0) return true;
  const topic: string = trimStr(meta.topicKey).toLowerCase();
  return topic.startsWith('insight:') || topic.startsWith('care:');
};

export const isScheduleProactiveMeta = (
  meta: ProactiveEventMetaLike | null | undefined,
  title: string = '',
  body: string = '',
): boolean => {
  if (meta !== null && meta !== undefined) {
    const topic: string = trimStr(meta.topicKey).toLowerCase();
    if (topic.startsWith('prep:event:') || topic.startsWith('calendar:')
      || topic.startsWith('schedule:') || topic.startsWith('reminder:')) {
      return true;
    }
    const label: string = trimStr(meta.sourceLabel);
    if (label.length > 0 && SCHEDULE_SOURCE_LABELS.indexOf(label) >= 0) return true;
    const category: string = trimStr(meta.category).toUpperCase();
    if (category.length > 0 && SCHEDULE_CATEGORIES.indexOf(category) >= 0) return true;
  }
  return COUNTDOWN_MINUTES_RE.test(title) || COUNTDOWN_MINUTES_RE.test(body);
};

export const isCountdownPrepProactive = (
  meta: ProactiveEventMetaLike | null | undefined,
  cleanTitle: string,
  cleanBody: string,
): boolean => {
  const topic: string = trimStr(meta?.topicKey).toLowerCase();
  if (topic.startsWith('prep:event:')) return true;
  return COUNTDOWN_MINUTES_RE.test(cleanTitle) || COUNTDOWN_MINUTES_RE.test(cleanBody);
};

export const extractCountdownMinutes = (title: string, body: string): number | null => {
  const m: RegExpExecArray | null = COUNTDOWN_MINUTES_RE.exec(title) ?? COUNTDOWN_MINUTES_RE.exec(body);
  if (m === null || m.length < 2) return null;
  const parsed: number = Number.parseInt(m[1], 10);
  return Number.isFinite(parsed) ? parsed : null;
};

export const isProactiveCardExpired = (
  meta: ProactiveEventMetaLike | null | undefined,
  cleanTitle: string,
  cleanBody: string,
  createdAtMs: number,
  nowMs: number,
  allowAgeExpiry: boolean = true,
): boolean => {
  if (!Number.isFinite(nowMs) || nowMs <= 0) return false;
  const rawExp: number | null | undefined = meta?.expiresAtMs;
  const expiresAtMs: number | null = typeof rawExp === 'number' && Number.isFinite(rawExp) && rawExp > 0
    ? Math.floor(rawExp)
    : null;

  if (isInsightProactiveMeta(meta)) {
    const floorExpiry: number | null = allowAgeExpiry && createdAtMs > 0
      ? createdAtMs + NOTES_WALL_INSIGHT_RETENTION_MS
      : null;
    let effectiveExpiry: number | null = null;
    if (expiresAtMs !== null && floorExpiry !== null) {
      effectiveExpiry = Math.max(expiresAtMs, floorExpiry);
    } else if (expiresAtMs !== null) {
      effectiveExpiry = expiresAtMs;
    } else {
      effectiveExpiry = floorExpiry;
    }
    if (effectiveExpiry !== null && nowMs >= effectiveExpiry) return true;
    return allowAgeExpiry && createdAtMs > 0 && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS;
  }

  if (isCountdownPrepProactive(meta, cleanTitle, cleanBody)) {
    if (expiresAtMs !== null && nowMs >= expiresAtMs) return true;
    if (allowAgeExpiry && createdAtMs > 0) {
      const countdownMin: number | null = extractCountdownMinutes(cleanTitle, cleanBody);
      let ttlMs: number = NOTES_WALL_PREP_CARD_TTL_MS;
      if (countdownMin !== null) {
        const rawTtl: number = (Math.max(0, countdownMin) + 15) * 60_000;
        ttlMs = Math.min(NOTES_WALL_PREP_CARD_TTL_MS, Math.max(30 * 60_000, rawTtl));
      }
      if (nowMs >= createdAtMs + ttlMs) return true;
    }
    return allowAgeExpiry && createdAtMs > 0 && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS;
  }

  if (expiresAtMs !== null && nowMs >= expiresAtMs) return true;
  return allowAgeExpiry && createdAtMs > 0 && nowMs > createdAtMs + NOTES_WALL_CLOUD_MAX_AGE_MS;
};

const stripConversationalFillers = (raw: string): string => {
  let text: string = raw;
  for (let i: number = 0; i < CONVERSATIONAL_FILLERS.length; i++) {
    const filler: string = CONVERSATIONAL_FILLERS[i];
    if (text.includes(filler)) {
      text = text.split(filler).join(' ');
    }
  }
  return text;
};

const extractDayAnchors = (raw: string): Set<string> => {
  const anchors: Set<string> = new Set<string>();
  const mdRe: RegExp = new RegExp(DATE_MONTH_DAY_RE.source, 'g');
  let mdMatch: RegExpExecArray | null = mdRe.exec(raw);
  while (mdMatch !== null) {
    const month: number = Number.parseInt(mdMatch[1], 10);
    const day: number = Number.parseInt(mdMatch[2], 10);
    if (month >= 1 && month <= 12 && day >= 1 && day <= 31) {
      anchors.add(`m:${month}-${day}`);
      anchors.add(`d:${day}`);
    }
    mdMatch = mdRe.exec(raw);
  }
  const dayRe: RegExp = new RegExp(DATE_DAY_ONLY_RE.source, 'g');
  let dayMatch: RegExpExecArray | null = dayRe.exec(raw);
  while (dayMatch !== null) {
    const day: number = Number.parseInt(dayMatch[1], 10);
    if (day >= 1 && day <= 31) {
      anchors.add(`d:${day}`);
    }
    dayMatch = dayRe.exec(raw);
  }
  const wkRe: RegExp = new RegExp(WEEKDAY_RE.source, 'g');
  let wkMatch: RegExpExecArray | null = wkRe.exec(raw);
  while (wkMatch !== null) {
    const rawDay: string = wkMatch[1];
    const normalized: string = rawDay === '天' ? '日' : rawDay;
    anchors.add(`w:${normalized}`);
    wkMatch = wkRe.exec(raw);
  }
  return anchors;
};

const stripDayAnchorWords = (raw: string): string => raw
  .replace(DATE_MONTH_DAY_RE, ' ')
  .replace(DATE_DAY_ONLY_RE, ' ')
  .replace(WEEKDAY_RE, ' ');

const normalizeCompactProactiveTitle = (raw: string): string =>
  stripConversationalFillers(raw).toLowerCase().replace(NON_ALNUM_CJK_RE, '');

const normalizeScheduleTitleCore = (raw: string): string => {
  const noTail: string = raw
    .replace(COUNTDOWN_TITLE_TAIL_RE, '')
    .replace(SCHEDULE_BODY_TIME_RE, '');
  return noTail.toLowerCase().replace(NON_ALNUM_CJK_RE, '');
};

const extractSalientTokens = (raw: string, dropDayAnchors: boolean = false): Set<string> => {
  let cleaned: string = stripConversationalFillers(raw);
  if (dropDayAnchors) {
    cleaned = stripDayAnchorWords(cleaned);
  }
  const tokens: Set<string> = new Set<string>();
  const lower: string = cleaned.toLowerCase();
  const asciiRe: RegExp = new RegExp(ASCII_WORD_RE.source, 'g');
  let asciiMatch: RegExpExecArray | null = asciiRe.exec(lower);
  while (asciiMatch !== null) {
    tokens.add(asciiMatch[0]);
    asciiMatch = asciiRe.exec(lower);
  }
  const cjkRe: RegExp = new RegExp(CJK_RUN_RE.source, 'g');
  let cjkMatch: RegExpExecArray | null = cjkRe.exec(cleaned);
  while (cjkMatch !== null) {
    const run: string = cjkMatch[0];
    for (let i: number = 0; i < run.length - 1; i++) {
      const bigram: string = run.substring(i, i + 2);
      if (!GENERIC_CJK_STOP_BIGRAMS.has(bigram)) {
        tokens.add(bigram);
      }
    }
    cjkMatch = cjkRe.exec(cleaned);
  }
  return tokens;
};

const setIntersection = (a: Set<string>, b: Set<string>): Set<string> => {
  const out: Set<string> = new Set<string>();
  a.forEach((token: string): void => {
    if (b.has(token)) out.add(token);
  });
  return out;
};

const diceCoefficient = (a: Set<string>, b: Set<string>): number => {
  if (a.size === 0 || b.size === 0) return 0;
  let count: number = 0;
  a.forEach((token: string): void => {
    if (b.has(token)) count++;
  });
  return (2.0 * count) / (a.size + b.size);
};

const countNonOverlappingSharedTokens = (sharedTokens: Set<string>, sourceText: string): number => {
  if (sharedTokens.size === 0) return 0;
  const lower: string = sourceText.toLowerCase();
  const ordered: string[] = Array.from(sharedTokens).sort((x: string, y: string): number => y.length - x.length);
  const spans: TokenSpan[] = [];
  for (let i: number = 0; i < ordered.length; i++) {
    const token: string = ordered[i];
    let idx: number = lower.indexOf(token);
    while (idx >= 0) {
      const start: number = idx;
      const end: number = idx + token.length - 1;
      let overlaps: boolean = false;
      for (let j: number = 0; j < spans.length; j++) {
        if (spans[j].start <= end && start <= spans[j].end) {
          overlaps = true;
          break;
        }
      }
      if (!overlaps) {
        spans.push({ start, end });
        break;
      }
      idx = lower.indexOf(token, idx + 1);
    }
  }
  return spans.length;
};

const commonPrefixLength = (a: string, b: string): number => {
  const limit: number = Math.min(a.length, b.length);
  let i: number = 0;
  while (i < limit && a.charAt(i) === b.charAt(i)) i++;
  return i;
};

/**
 * 判断两条主动提醒 / 洞察留言 / 便签条目是否描述同一事件或近重复内容。
 * 对齐 Android `isNearDuplicateNotesWallEntry` 与 Cloud `ProactiveInsightCheckinSource` 近期事件去重。
 */
export const isNearDuplicateProactiveEvent = (
  existing: ProactiveDedupCandidate,
  candidate: ProactiveDedupCandidate,
): boolean => {
  const existingTopic: string = trimStr(existing.topicKey).toLowerCase();
  const candidateTopic: string = trimStr(candidate.topicKey).toLowerCase();
  if (existingTopic.length > 0 && existingTopic === candidateTopic) return true;

  const existingDedup: string = trimStr(existing.dedupKey).toLowerCase();
  const candidateDedup: string = trimStr(candidate.dedupKey).toLowerCase();
  if (existingDedup.length > 0 && existingDedup === candidateDedup) return true;
  if (existingDedup.length > 0 && existingDedup === candidateTopic) return true;
  if (candidateDedup.length > 0 && candidateDedup === existingTopic) return true;

  // Schedule / countdown meeting reminder core-title dedup
  const bothSchedule: boolean = existing.isSchedule === true && candidate.isSchedule === true;
  if (bothSchedule) {
    const coreA: string = normalizeScheduleTitleCore(existing.title);
    const coreB: string = normalizeScheduleTitleCore(candidate.title);
    if (coreA.length > 0 && coreB.length > 0) {
      if (coreA === coreB) return true;
      const shorter: number = Math.min(coreA.length, coreB.length);
      if (shorter >= 5 && (coreA.includes(coreB) || coreB.includes(coreA))) return true;
      if (diceCoefficient(extractSalientTokens(coreA), extractSalientTokens(coreB)) >= 0.70) return true;
    }
  }

  const normTitleA: string = normalizeCompactProactiveTitle(existing.title);
  const normTitleB: string = normalizeCompactProactiveTitle(candidate.title);
  if (normTitleA.length > 0 && normTitleB.length > 0) {
    if (normTitleA === normTitleB) return true;
    const minLen: number = Math.min(normTitleA.length, normTitleB.length);
    if (minLen >= 4 && (normTitleA.includes(normTitleB) || normTitleB.includes(normTitleA))) return true;
  }

  const titleTokensA: Set<string> = extractSalientTokens(existing.title, true);
  const titleTokensB: Set<string> = extractSalientTokens(candidate.title, true);
  if (diceCoefficient(titleTokensA, titleTokensB) >= 0.55) return true;

  const fullTextA: string = `${existing.title} ${existing.body}`;
  const fullTextB: string = `${candidate.title} ${candidate.body}`;
  const fullTokensA: Set<string> = extractSalientTokens(fullTextA, true);
  const fullTokensB: Set<string> = extractSalientTokens(fullTextB, true);
  if (fullTokensA.size === 0 || fullTokensB.size === 0) return false;

  const fullIntersection: Set<string> = setIntersection(fullTokensA, fullTokensB);
  const fullDice: number = (2.0 * fullIntersection.size) / (fullTokensA.size + fullTokensB.size);
  const minFullTokens: number = Math.min(fullTokensA.size, fullTokensB.size);
  const fullOverlap: number = fullIntersection.size / minFullTokens;
  const titlePrefix: number = commonPrefixLength(normTitleA, normTitleB);

  if (titlePrefix >= 4 && (fullDice >= 0.20 || fullOverlap >= 0.26)) return true;
  if (fullDice >= 0.34) return true;
  if (minFullTokens >= 8 && fullOverlap >= 0.42) return true;

  const sharedTitleTokens: Set<string> = setIntersection(titleTokensA, titleTokensB);
  const sharedTitleNonOverlapping: number = countNonOverlappingSharedTokens(sharedTitleTokens, existing.title);

  // Date / weekday anchors (e.g. "13号" / "周日") + shared salient topic entity
  const anchorsA: Set<string> = extractDayAnchors(fullTextA);
  const anchorsB: Set<string> = extractDayAnchors(fullTextB);
  let sharesDayAnchor: boolean = false;
  anchorsA.forEach((anchor: string): void => {
    if (anchorsB.has(anchor)) sharesDayAnchor = true;
  });
  if (sharesDayAnchor) {
    if (sharedTitleTokens.size > 0) return true;
    let titleMeetsBody: boolean = false;
    titleTokensA.forEach((tok: string): void => {
      if (fullTokensB.has(tok)) titleMeetsBody = true;
    });
    if (!titleMeetsBody) {
      titleTokensB.forEach((tok: string): void => {
        if (fullTokensA.has(tok)) titleMeetsBody = true;
      });
    }
    if (titleMeetsBody && countNonOverlappingSharedTokens(fullIntersection, fullTextA) >= 2) return true;
    if (fullDice >= 0.18 || fullOverlap >= 0.24) return true;
  }

  // Without identical day anchor: two distinct shared title entities, or shared title entity backed by body entities
  if (sharedTitleNonOverlapping >= 2) return true;
  if (sharedTitleTokens.size > 0 && countNonOverlappingSharedTokens(fullIntersection, fullTextA) >= 2) return true;
  return false;
};
