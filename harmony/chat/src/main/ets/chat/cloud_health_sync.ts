// cloud_health_sync.ts — Track H-2: 跨端只读查询云端同步的健康汇总与明细（严格对齐 health-sync-contract-v1.md）
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、无对象解构、零 SDK 依赖。

import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart } from './message.ts';

export type CloudHealthDetailDomain =
  | 'sleep_stages'
  | 'heart_rate_series'
  | 'hrv_series'
  | 'workouts_detail'
  | 'vitals'
  | 'body_composition'
  | 'nutrition'
  | 'activity_hourly';

const CLOUD_HEALTH_DETAIL_DOMAIN_LIST: CloudHealthDetailDomain[] = [
  'sleep_stages',
  'heart_rate_series',
  'hrv_series',
  'workouts_detail',
  'vitals',
  'body_composition',
  'nutrition',
  'activity_hourly',
];

export const CLOUD_HEALTH_DETAIL_DOMAINS: readonly CloudHealthDetailDomain[] =
  Object.freeze(CLOUD_HEALTH_DETAIL_DOMAIN_LIST);

export const CLOUD_HEALTH_SUMMARY_MAX_DAYS: number = 90;
export const CLOUD_HEALTH_SUMMARY_DEFAULT_DAYS: number = 7;
export const CLOUD_HEALTH_DETAIL_MAX_SPAN_DAYS: number = 31;
export const CLOUD_HEALTH_DETAIL_DEFAULT_LIMIT: number = 50;
export const CLOUD_HEALTH_DETAIL_MAX_LIMIT: number = 200;

export interface CloudHealthSummaryQuery {
  days?: number;
  startDate?: string;
  endDate?: string;
  deviceId?: string;
  includeWorkouts?: boolean;
}

export interface CloudHealthDetailQuery {
  domain: CloudHealthDetailDomain;
  date?: string;
  startDate?: string;
  endDate?: string;
  workoutId?: string;
  deviceId?: string;
}

export interface CloudHealthReadPort {
  isCloudPaired: () => Promise<boolean>;
  getHealthSummary: (query: CloudHealthSummaryQuery) => Promise<JsonObject>;
  getHealthDetail: (query: CloudHealthDetailQuery) => Promise<JsonObject>;
}

const ISO_DATE_RE: RegExp = /^\d{4}-\d{2}-\d{2}$/;

export const isValidHealthDetailDomain = (raw: string): raw is CloudHealthDetailDomain => {
  for (let i: number = 0; i < CLOUD_HEALTH_DETAIL_DOMAINS.length; i++) {
    if (CLOUD_HEALTH_DETAIL_DOMAINS[i] === raw) return true;
  }
  return false;
};

export const isValidHealthDateString = (raw: string): boolean => {
  if (!ISO_DATE_RE.test(raw)) return false;
  const parts: string[] = raw.split('-');
  const year: number = Number(parts[0]);
  const month: number = Number(parts[1]);
  const day: number = Number(parts[2]);
  if (!Number.isInteger(year) || !Number.isInteger(month) || !Number.isInteger(day)) return false;
  if (month < 1 || month > 12 || day < 1 || day > 31) return false;
  const parsed: Date = new Date(Date.UTC(year, month - 1, day));
  return parsed.getUTCFullYear() === year
    && parsed.getUTCMonth() === month - 1
    && parsed.getUTCDate() === day;
};

const dateToUtcDayNumber = (dateStr: string): number => {
  const parts: string[] = dateStr.split('-');
  const ms: number = Date.UTC(Number(parts[0]), Number(parts[1]) - 1, Number(parts[2]));
  return Math.floor(ms / 86400000);
};

const utcDayNumberToDate = (dayNum: number): string => {
  const d: Date = new Date(dayNum * 86400000);
  const y: string = String(d.getUTCFullYear()).padStart(4, '0');
  const m: string = String(d.getUTCMonth() + 1).padStart(2, '0');
  const day: string = String(d.getUTCDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
};

export const clampHealthDetailDateRange = (
  startDate?: string,
  endDate?: string,
): { startDate?: string; endDate?: string; clamped: boolean } => {
  if (startDate === undefined || endDate === undefined
    || !isValidHealthDateString(startDate) || !isValidHealthDateString(endDate)) {
    return { startDate, endDate, clamped: false };
  }
  const startNum: number = dateToUtcDayNumber(startDate);
  const endNum: number = dateToUtcDayNumber(endDate);
  if (endNum < startNum) {
    return clampHealthDetailDateRange(endDate, startDate);
  }
  const spanDays: number = endNum - startNum + 1;
  if (spanDays <= CLOUD_HEALTH_DETAIL_MAX_SPAN_DAYS) {
    return { startDate, endDate, clamped: false };
  }
  const clampedStart: string = utcDayNumberToDate(endNum - (CLOUD_HEALTH_DETAIL_MAX_SPAN_DAYS - 1));
  return { startDate: clampedStart, endDate, clamped: true };
};

export const buildCloudHealthSummaryPath = (query: CloudHealthSummaryQuery): string => {
  const params: string[] = [];
  let startDate: string | undefined = query.startDate;
  let endDate: string | undefined = query.endDate;
  if (startDate !== undefined && endDate !== undefined
    && isValidHealthDateString(startDate) && isValidHealthDateString(endDate)
    && endDate < startDate) {
    const swapped: string = startDate;
    startDate = endDate;
    endDate = swapped;
  }
  const hasRange: boolean = (startDate !== undefined && startDate.length > 0)
    || (endDate !== undefined && endDate.length > 0);
  if (hasRange) {
    if (startDate !== undefined && startDate.length > 0) {
      params.push(`startDate=${encodeURIComponent(startDate)}`);
    }
    if (endDate !== undefined && endDate.length > 0) {
      params.push(`endDate=${encodeURIComponent(endDate)}`);
    }
  } else {
    const rawDays: number = typeof query.days === 'number' && Number.isFinite(query.days)
      ? Math.round(query.days)
      : CLOUD_HEALTH_SUMMARY_DEFAULT_DAYS;
    const clampedDays: number = Math.max(1, Math.min(CLOUD_HEALTH_SUMMARY_MAX_DAYS, rawDays));
    params.push(`days=${clampedDays}`);
  }
  if (query.deviceId !== undefined && query.deviceId.trim().length > 0) {
    params.push(`deviceId=${encodeURIComponent(query.deviceId.trim())}`);
  }
  if (query.includeWorkouts === false) {
    params.push('includeWorkouts=false');
  } else {
    params.push('includeWorkouts=true');
  }
  return params.length > 0 ? `/v2/health/summary?${params.join('&')}` : '/v2/health/summary';
};

export const buildCloudHealthDetailPath = (query: CloudHealthDetailQuery): string => {
  const params: string[] = [`domain=${encodeURIComponent(query.domain)}`];
  const hasRange: boolean = (query.startDate !== undefined && query.startDate.length > 0)
    || (query.endDate !== undefined && query.endDate.length > 0);
  if (hasRange) {
    const range = clampHealthDetailDateRange(query.startDate, query.endDate);
    if (range.startDate !== undefined && range.startDate.length > 0) {
      params.push(`startDate=${encodeURIComponent(range.startDate)}`);
    }
    if (range.endDate !== undefined && range.endDate.length > 0) {
      params.push(`endDate=${encodeURIComponent(range.endDate)}`);
    }
  } else if (query.date !== undefined && query.date.length > 0) {
    params.push(`date=${encodeURIComponent(query.date)}`);
  }
  if (query.workoutId !== undefined && query.workoutId.trim().length > 0) {
    params.push(`workoutId=${encodeURIComponent(query.workoutId.trim())}`);
  }
  if (query.deviceId !== undefined && query.deviceId.trim().length > 0) {
    params.push(`deviceId=${encodeURIComponent(query.deviceId.trim())}`);
  }
  return `/v2/health/detail?${params.join('&')}`;
};

const asInputObject = (input: JsonValue): JsonObject => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return {};
  return input as JsonObject;
};

const readStringArg = (obj: JsonObject, key: string): string | undefined => {
  const val: JsonValue | undefined = obj[key];
  if (typeof val !== 'string') return undefined;
  const trimmed: string = val.trim();
  return trimmed.length > 0 ? trimmed : undefined;
};

const readNumberArg = (obj: JsonObject, key: string): number | undefined => {
  const val: JsonValue | undefined = obj[key];
  if (typeof val === 'number' && Number.isFinite(val)) return val;
  if (typeof val === 'string' && val.trim().length > 0) {
    const parsed: number = Number(val.trim());
    if (Number.isFinite(parsed)) return parsed;
  }
  return undefined;
};

const readBooleanArg = (obj: JsonObject, key: string, defaultValue: boolean): boolean => {
  const val: JsonValue | undefined = obj[key];
  if (typeof val === 'boolean') return val;
  if (typeof val === 'string') {
    const lower: string = val.trim().toLowerCase();
    if (lower === 'true') return true;
    if (lower === 'false') return false;
  }
  return defaultValue;
};

const textPart = (payload: JsonValue): UIMessagePart => ({
  type: 'text',
  text: JSON.stringify(payload),
  metadata: null,
});

interface StatusCodeErrorLike {
  statusCode?: number;
}

const isUnsupportedStatusError = (err: Error): boolean => {
  const candidate: StatusCodeErrorLike = err as StatusCodeErrorLike;
  return candidate.statusCode === 404 || candidate.statusCode === 405 || candidate.statusCode === 501;
};

const readArrayField = (obj: JsonObject, key: string): JsonValue[] => {
  const val: JsonValue | undefined = obj[key];
  return Array.isArray(val) ? val : [];
};

const copyResponseFields = (src: JsonObject, target: JsonObject): void => {
  const keys: string[] = Object.keys(src);
  for (let i: number = 0; i < keys.length; i++) {
    const key: string = keys[i];
    if (key === 'ok' || key === 'tool') continue;
    target[key] = src[key];
  }
};

export const createCloudHealthTools = (port: CloudHealthReadPort): AgentTool[] => {
  const healthSummaryReadTool: AgentTool = makeAgentTool({
    name: 'health_summary_read',
    description:
      '只读查询云端跨端同步的每日健康汇总（来自已配对 iPhone HealthKit 同步的活动、心率/体征、睡眠、体成分/营养与体能训练摘要，云端缓存 90 天）。云端无数据或未开启同步时会如实返回空状态，严禁编造任何数值，健康数据不作医学诊断。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      days: {
        type: 'number',
        description: '可选：查询最近天数（1–90，默认 7）；传入 start_date 或 end_date 时忽略此字段',
      },
      start_date: {
        type: 'string',
        description: '可选：起始日期（YYYY-MM-DD）',
      },
      end_date: {
        type: 'string',
        description: '可选：结束日期（YYYY-MM-DD）',
      },
      include_workouts: {
        type: 'boolean',
        description: '可选：是否包含每日训练摘要列表，默认 true',
      },
      device_id: {
        type: 'string',
        description: '可选：指定来源设备 deviceId；省略时返回已配对设备的最新合并视图',
      },
    }, []),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [textPart({
          ok: false,
          tool: 'health_summary_read',
          error: {
            code: 'cloud_not_paired',
            message: '尚未连接 Amber 云端，无法读取跨端同步的健康数据。请先在「设置 › Amber 多终端 › 云端」完成配对，并在 iPhone 端开启健康数据同步。',
          },
        })];
      }
      const obj: JsonObject = asInputObject(input);
      const startDate: string | undefined = readStringArg(obj, 'start_date') ?? readStringArg(obj, 'startDate');
      const endDate: string | undefined = readStringArg(obj, 'end_date') ?? readStringArg(obj, 'endDate');
      if (startDate !== undefined && !isValidHealthDateString(startDate)) {
        return [textPart({
          ok: false,
          tool: 'health_summary_read',
          error: { code: 'invalid_date', message: 'start_date 格式无效，请使用 YYYY-MM-DD。' },
        })];
      }
      if (endDate !== undefined && !isValidHealthDateString(endDate)) {
        return [textPart({
          ok: false,
          tool: 'health_summary_read',
          error: { code: 'invalid_date', message: 'end_date 格式无效，请使用 YYYY-MM-DD。' },
        })];
      }
      const rawDays: number | undefined = readNumberArg(obj, 'days');
      const query: CloudHealthSummaryQuery = {
        days: rawDays !== undefined
          ? Math.max(1, Math.min(CLOUD_HEALTH_SUMMARY_MAX_DAYS, Math.round(rawDays)))
          : CLOUD_HEALTH_SUMMARY_DEFAULT_DAYS,
        startDate,
        endDate,
        deviceId: readStringArg(obj, 'device_id') ?? readStringArg(obj, 'deviceId'),
        includeWorkouts: readBooleanArg(obj, 'include_workouts',
          readBooleanArg(obj, 'includeWorkouts', true)),
      };
      try {
        const resp: JsonObject = await port.getHealthSummary(query);
        const daysArr: JsonValue[] = readArrayField(resp, 'days');
        const sourceDevices: JsonValue[] = readArrayField(resp, 'sourceDevices');
        const hasData: boolean = daysArr.length > 0;
        const out: JsonObject = {
          ok: true,
          tool: 'health_summary_read',
          privacy: 'user_authorized_health_data',
          hasData,
        };
        copyResponseFields(resp, out);
        if (!hasData) {
          out['message'] = sourceDevices.length === 0
            ? '云端暂无任何已同步的健康数据（可能未在 iPhone 端开启「健康数据云端同步」）。请如实告知用户，不要编造数值。'
            : '所选日期范围内云端暂无健康汇总记录。请如实告知用户，不要编造数值。';
        }
        return [textPart(out)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (isUnsupportedStatusError(err)) {
          return [textPart({
            ok: false,
            tool: 'health_summary_read',
            error: {
              code: 'unsupported',
              message: '当前连接的云端版本暂未开启健康同步接口（/v2/health/summary）。',
            },
          })];
        }
        return [textPart({
          ok: false,
          tool: 'health_summary_read',
          error: {
            code: 'health_summary_read_failed',
            message: err.message || '读取云端健康汇总失败，请稍后重试。',
          },
        })];
      }
    },
  });

  const healthDetailReadTool: AgentTool = makeAgentTool({
    name: 'health_detail_read',
    description:
      '只读查询云端跨端同步的指定健康领域明细（云端缓存 30 天，单次跨度最多 31 天）。支持 8 个标准域：sleep_stages、heart_rate_series、hrv_series、workouts_detail、vitals、body_composition、nutrition、activity_hourly。无数据或未开启同步时如实返回空结果，严禁编造。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      domain: {
        type: 'string',
        description:
          '必填：健康明细域，必须为 sleep_stages / heart_rate_series / hrv_series / workouts_detail / vitals / body_composition / nutrition / activity_hourly 之一',
        enum: [
          'sleep_stages',
          'heart_rate_series',
          'hrv_series',
          'workouts_detail',
          'vitals',
          'body_composition',
          'nutrition',
          'activity_hourly',
        ],
      },
      date: {
        type: 'string',
        description: '可选：单日日期（YYYY-MM-DD）；省略 date/start_date/end_date 时默认今天',
      },
      start_date: {
        type: 'string',
        description: '可选：起始日期（YYYY-MM-DD，单次跨度最多 31 天）',
      },
      end_date: {
        type: 'string',
        description: '可选：结束日期（YYYY-MM-DD，单次跨度最多 31 天）',
      },
      workout_id: {
        type: 'string',
        description: '可选：按训练 ID 过滤 workouts_detail',
      },
      limit: {
        type: 'number',
        description: '可选：返回分片条数上限（1–200，默认 50）',
      },
      device_id: {
        type: 'string',
        description: '可选：指定来源设备 deviceId',
      },
    }, ['domain']),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isCloudPaired())) {
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: {
            code: 'cloud_not_paired',
            message: '尚未连接 Amber 云端，无法读取跨端同步的健康明细。请先在「设置 › Amber 多终端 › 云端」完成配对，并在 iPhone 端开启健康数据同步。',
          },
        })];
      }
      const obj: JsonObject = asInputObject(input);
      const domainRaw: string | undefined = readStringArg(obj, 'domain');
      if (domainRaw === undefined || !isValidHealthDetailDomain(domainRaw)) {
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: {
            code: 'invalid_domain',
            message: `domain 无效，必须为以下之一：${CLOUD_HEALTH_DETAIL_DOMAINS.join(', ')}`,
          },
        })];
      }
      const dateStr: string | undefined = readStringArg(obj, 'date');
      const startDate: string | undefined = readStringArg(obj, 'start_date') ?? readStringArg(obj, 'startDate');
      const endDate: string | undefined = readStringArg(obj, 'end_date') ?? readStringArg(obj, 'endDate');
      if (dateStr !== undefined && !isValidHealthDateString(dateStr)) {
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: { code: 'invalid_date', message: 'date 格式无效，请使用 YYYY-MM-DD。' },
        })];
      }
      if (startDate !== undefined && !isValidHealthDateString(startDate)) {
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: { code: 'invalid_date', message: 'start_date 格式无效，请使用 YYYY-MM-DD。' },
        })];
      }
      if (endDate !== undefined && !isValidHealthDateString(endDate)) {
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: { code: 'invalid_date', message: 'end_date 格式无效，请使用 YYYY-MM-DD。' },
        })];
      }
      const clampedRange = clampHealthDetailDateRange(startDate, endDate);
      const rawLimit: number | undefined = readNumberArg(obj, 'limit');
      const limit: number = rawLimit !== undefined
        ? Math.max(1, Math.min(CLOUD_HEALTH_DETAIL_MAX_LIMIT, Math.round(rawLimit)))
        : CLOUD_HEALTH_DETAIL_DEFAULT_LIMIT;
      const query: CloudHealthDetailQuery = {
        domain: domainRaw,
        date: clampedRange.startDate === undefined && clampedRange.endDate === undefined ? dateStr : undefined,
        startDate: clampedRange.startDate,
        endDate: clampedRange.endDate,
        workoutId: readStringArg(obj, 'workout_id') ?? readStringArg(obj, 'workoutId'),
        deviceId: readStringArg(obj, 'device_id') ?? readStringArg(obj, 'deviceId'),
      };
      try {
        const resp: JsonObject = await port.getHealthDetail(query);
        const rawItems: JsonValue[] = readArrayField(resp, 'items');
        const items: JsonValue[] = rawItems.length > limit ? rawItems.slice(0, limit) : rawItems;
        const sourceDevices: JsonValue[] = readArrayField(resp, 'sourceDevices');
        const hasData: boolean = items.length > 0;
        const out: JsonObject = {
          ok: true,
          tool: 'health_detail_read',
          privacy: 'user_authorized_health_data',
          hasData,
        };
        copyResponseFields(resp, out);
        out['items'] = items;
        if (rawItems.length > limit) {
          out['truncated'] = true;
          out['totalItems'] = rawItems.length;
        }
        if (clampedRange.clamped) {
          out['rangeClampedToMaxDays'] = CLOUD_HEALTH_DETAIL_MAX_SPAN_DAYS;
        }
        if (!hasData) {
          out['message'] = sourceDevices.length === 0
            ? '云端暂无已同步的健康明细数据（可能未在 iPhone 端开启「健康数据云端同步」）。请如实告知用户，不要编造数值。'
            : `所选日期范围内云端暂无 ${domainRaw} 明细记录（云端明细缓存窗口为 30 天）。请如实告知用户，不要编造数值。`;
        }
        return [textPart(out)];
      } catch (e) {
        const err: Error = e instanceof Error ? e : new Error(String(e));
        if (isUnsupportedStatusError(err)) {
          return [textPart({
            ok: false,
            tool: 'health_detail_read',
            error: {
              code: 'unsupported',
              message: '当前连接的云端版本暂未开启健康明细接口（/v2/health/detail）。',
            },
          })];
        }
        return [textPart({
          ok: false,
          tool: 'health_detail_read',
          error: {
            code: 'health_detail_read_failed',
            message: err.message || '读取云端健康明细失败，请稍后重试。',
          },
        })];
      }
    },
  });

  return [healthSummaryReadTool, healthDetailReadTool];
};
