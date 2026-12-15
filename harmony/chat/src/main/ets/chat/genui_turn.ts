// genui_turn — Single-turn arbiter, deterministic direct-binding & 2520ce0a self-correction runtime
// 1:1 port of K/GenUiTurnArbiterAndDirectBinder.kt + IOSGenUIWave2Runtime.swift (amber-macos@63c4d354).
// Pure ArkTS, zero SDK deps.

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartText, UIMessagePartTool } from './message.ts';
import { makeUserMessage } from './message.ts';
import { utf8ByteLength } from './miniapp/miniapp_models.ts';
import {
  GENUI_MAX_NATIVE_BYTES,
  GENUI_MODE_NATIVE,
  GENUI_PROTOCOL_VERSION,
  GENUI_ROOT_NODE_ID,
  GENUI_SURFACE_METADATA_KEY,
  mergeGenUiSurfaceMetadata,
  readGenUiEventFromMetadata,
  readGenUiSurfaceRawFromMetadata,
  removeGenUiSurfaceMetadata,
  serializeGenUiSurfaceSnapshot,
} from './genui_contract.ts';
import type { GenUiEventReceipt, GenUiSurfaceSnapshot } from './genui_contract.ts';
import { validateAndAutoFixGenUi } from './genui_validator.ts';
import type { GenUiValidationOutcome } from './genui_validator.ts';
import {
  fromRenderLiveToolInput,
  fromRenderNativeToolInput,
  splitTopLevelGenUiFences,
  validatePersistedGenUiSurface,
} from './genui_reducer.ts';
import type { GenUiSplitTextSegment } from './genui_reducer.ts';
import { shouldOfferAutonomousNativeUi } from './genui_planner.ts';
import type { GenerativeUiSetting } from './genui_planner.ts';

export interface GenUiTurnOwnerKey {
  conversationId: string;
  branchNodeId: string;
  triggeringUserMessageId: string;
}

export type GenUiSurfaceSourceKind =
  | 'LIVE_WIDGET'
  | 'NATIVE_UI'
  | 'TOOL_DIRECT_BINDING'
  | 'REQUIRED_DELIVERY';

export const genUiSourcePriority = (kind: GenUiSurfaceSourceKind): number => {
  if (kind === 'REQUIRED_DELIVERY') return 4;
  if (kind === 'TOOL_DIRECT_BINDING') return 3;
  if (kind === 'NATIVE_UI') return 2;
  return 1;
};

export type GenUiTurnLockPhase = 'IDLE' | 'RESERVED' | 'SHOWN' | 'SEALED';

export interface GenUiTurnCheckpoint {
  owner: GenUiTurnOwnerKey;
  phase: GenUiTurnLockPhase;
  winnerKind: GenUiSurfaceSourceKind | null;
  winnerSourceId: string | null;
  surfaceId: string | null;
  revision: number;
  repairCount: number;
}

export interface GenUiArbitrationDecision {
  granted: boolean;
  held: boolean;
  alreadyHandled: boolean;
  reason: string;
  phase: GenUiTurnLockPhase;
  winnerKind: GenUiSurfaceSourceKind | null;
  surfaceId: string | null;
}

export const GENUI_ALREADY_HANDLED_TOOL_OUTPUT_JSON: string =
  '{"ok":true,"status":"already_handled","note":"This turn already has an active interactive surface; keep prose concise without rendering a second card."}';

export const GENUI_ALREADY_HANDLED_REASON: string =
  'already_handled: This turn already has an active interactive surface; keep prose concise without rendering a second card.';

export class GenUiTurnArbiter {
  readonly owner: GenUiTurnOwnerKey;
  private phase: GenUiTurnLockPhase;
  private winnerKind: GenUiSurfaceSourceKind | null;
  private winnerSourceId: string | null;
  private surfaceId: string | null;
  private revision: number;
  private repairCount: number;
  private pendingBusinessToolCount: number = 0;
  private degradedInPlace: boolean = false;

  constructor(owner: GenUiTurnOwnerKey, initialCheckpoint?: GenUiTurnCheckpoint | null) {
    this.owner = owner;
    this.phase = initialCheckpoint?.phase ?? 'IDLE';
    this.winnerKind = initialCheckpoint?.winnerKind ?? null;
    this.winnerSourceId = initialCheckpoint?.winnerSourceId ?? null;
    this.surfaceId = initialCheckpoint?.surfaceId ?? null;
    this.revision = initialCheckpoint?.revision ?? 0;
    this.repairCount = initialCheckpoint?.repairCount ?? 0;
  }

  checkpoint(): GenUiTurnCheckpoint {
    return {
      owner: this.owner,
      phase: this.phase,
      winnerKind: this.winnerKind,
      winnerSourceId: this.winnerSourceId,
      surfaceId: this.surfaceId,
      revision: this.revision,
      repairCount: this.repairCount,
    };
  }

  beginToolBatch(businessToolCount: number): void {
    this.pendingBusinessToolCount = Math.max(0, Math.trunc(businessToolCount));
  }

  markBusinessToolSettled(): void {
    if (this.pendingBusinessToolCount > 0) this.pendingBusinessToolCount--;
  }

  hasPendingBusinessTools(): boolean {
    return this.pendingBusinessToolCount > 0;
  }

  recordRepairAttempt(): void {
    this.repairCount++;
  }

  reserve(
    kind: GenUiSurfaceSourceKind,
    sourceId: string,
    candidateSurfaceId: string,
  ): GenUiArbitrationDecision {
    if (this.phase === 'SEALED') {
      return {
        granted: false, held: false, alreadyHandled: true,
        reason: 'turn_already_sealed', phase: this.phase,
        winnerKind: this.winnerKind, surfaceId: this.surfaceId,
      };
    }
    if (this.phase === 'SHOWN') {
      const isSameOwner: boolean = this.winnerSourceId === sourceId &&
        this.winnerKind === kind && !this.degradedInPlace;
      return {
        granted: isSameOwner, held: false, alreadyHandled: !isSameOwner,
        reason: isSameOwner ? 'same_winner_update' : 'turn_already_shown_by_winner',
        phase: this.phase, winnerKind: this.winnerKind, surfaceId: this.surfaceId,
      };
    }
    if ((kind === 'NATIVE_UI' || kind === 'LIVE_WIDGET') && this.pendingBusinessToolCount > 0) {
      return {
        granted: false, held: true, alreadyHandled: false,
        reason: 'held_pending_business_tool_adjudication',
        phase: this.phase, winnerKind: this.winnerKind, surfaceId: this.surfaceId,
      };
    }
    if (this.phase === 'RESERVED') {
      const currentPriority: number = this.winnerKind !== null ? genUiSourcePriority(this.winnerKind) : 0;
      if (this.winnerSourceId === sourceId && this.winnerKind === kind) {
        return {
          granted: true, held: false, alreadyHandled: false,
          reason: 'reservation_reconfirmed', phase: this.phase,
          winnerKind: this.winnerKind, surfaceId: this.surfaceId,
        };
      }
      if (genUiSourcePriority(kind) <= currentPriority) {
        return {
          granted: false, held: false, alreadyHandled: true,
          reason: 'lower_or_equal_priority_than_reserved', phase: this.phase,
          winnerKind: this.winnerKind, surfaceId: this.surfaceId,
        };
      }
    }
    this.phase = 'RESERVED';
    this.winnerKind = kind;
    this.winnerSourceId = sourceId;
    this.surfaceId = candidateSurfaceId;
    return {
      granted: true, held: false, alreadyHandled: false,
      reason: 'reserved', phase: this.phase,
      winnerKind: this.winnerKind, surfaceId: this.surfaceId,
    };
  }

  markShown(
    kind: GenUiSurfaceSourceKind,
    sourceId: string,
    shownSurfaceId: string,
    shownRevision: number = 1,
  ): GenUiArbitrationDecision {
    const check: GenUiArbitrationDecision = this.reserve(kind, sourceId, shownSurfaceId);
    if (!check.granted) return check;
    this.phase = 'SHOWN';
    this.winnerKind = kind;
    this.winnerSourceId = sourceId;
    this.surfaceId = shownSurfaceId;
    this.revision = shownRevision;
    return {
      granted: true, held: false, alreadyHandled: false,
      reason: 'shown', phase: this.phase,
      winnerKind: this.winnerKind, surfaceId: this.surfaceId,
    };
  }

  releaseOrDegrade(sourceId: string): GenUiTurnLockPhase {
    if (this.winnerSourceId !== sourceId) return this.phase;
    if (this.phase === 'RESERVED') {
      this.phase = 'IDLE';
      this.winnerKind = null;
      this.winnerSourceId = null;
      this.surfaceId = null;
    } else if (this.phase === 'SHOWN') {
      this.degradedInPlace = true;
      this.phase = 'SEALED';
    }
    return this.phase;
  }

  seal(sourceId?: string | null): GenUiTurnLockPhase {
    if (sourceId === undefined || sourceId === null || this.winnerSourceId === sourceId) {
      if (this.phase === 'SHOWN' || this.phase === 'RESERVED') {
        this.phase = 'SEALED';
      }
    }
    return this.phase;
  }
}

// ===== Deterministic Direct Binding (Contract W2 §直绑) =====

const SEARCH_FILTER_CUES: ReadonlyArray<string> = [
  '对比', '比较', '选', '筛选', '挑', '推荐', '哪个好', '哪家', '来源', '核对',
  'compare', 'choose', 'pick', 'filter', 'select', 'sources', 'which one',
];

const isJsonObj = (v: JsonValue | undefined): v is JsonObject =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v);

const strOrEmpty = (v: JsonValue | undefined): string =>
  typeof v === 'string' ? v.trim() : '';

const boolOrFalse = (v: JsonValue | undefined): boolean => v === true;

const finiteNumOrNull = (v: JsonValue | undefined): number | null =>
  typeof v === 'number' && Number.isFinite(v) ? v : null;

const extractHost = (url: string): string => {
  const afterScheme: string = url.includes('://') ? url.slice(url.indexOf('://') + 3) : url;
  const slashIdx: number = afterScheme.indexOf('/');
  const qIdx: number = afterScheme.indexOf('?');
  let cut: number = afterScheme.length;
  if (slashIdx >= 0 && slashIdx < cut) cut = slashIdx;
  if (qIdx >= 0 && qIdx < cut) cut = qIdx;
  const host: string = afterScheme.slice(0, cut);
  return host.length > 0 ? host : url;
};

export const isDirectBindableTool = (toolName: string, platform: string): boolean => {
  if (toolName === 'calendar_events_list') return platform === 'ios' || platform === 'harmony';
  if (toolName === 'plugin__apple_schedule__list_events') return platform === 'macos';
  if (toolName === 'todo_list') return platform === 'ios' || platform === 'macos' || platform === 'harmony';
  if (toolName === 'search_web') return platform === 'ios' || platform === 'macos' || platform === 'harmony';
  if (toolName === 'weather_read') return platform === 'ios' || platform === 'harmony';
  return false;
};

/**
 * Projects Harmony `search_web` output (`{ query, items: [{ title, url, text, ... }] }`)
 * into the contract's canonical `{ ok: true, query, results: [{ title, url, source, snippet }] }`.
 */
export const projectHarmonySearchOutput = (rawJson: string): string | null => {
  let parsed: JsonValue;
  try {
    parsed = JSON.parse(rawJson) as JsonValue;
  } catch (_err) {
    return null;
  }
  if (!isJsonObj(parsed)) return null;
  if (parsed['ok'] === false) return null;
  if (Array.isArray(parsed['results'])) {
    return rawJson;
  }
  const items: JsonValue | undefined = parsed['items'];
  if (!Array.isArray(items) || items.length === 0) return null;
  const results: JsonObject[] = [];
  for (const el of items) {
    if (!isJsonObj(el)) continue;
    const title: string = strOrEmpty(el['title']);
    const url: string = strOrEmpty(el['url']);
    if (title.length === 0 || url.length === 0) continue;
    const source: string = strOrEmpty(el['source']) || strOrEmpty(el['domain']) || extractHost(url);
    const snippet: string = strOrEmpty(el['snippet']) || strOrEmpty(el['text']) || strOrEmpty(el['description']);
    results.push({ title, url, source, snippet });
  }
  if (results.length === 0) return null;
  return JSON.stringify({
    ok: true,
    query: strOrEmpty(parsed['query']),
    results,
  });
};

const bindCalendarEvents = (
  root: JsonObject,
  surfaceId: string,
  sourceMessageId: string,
  sourceToolCallId: string,
): GenUiSurfaceSnapshot | null => {
  if (root['ok'] !== true) return null;
  const rawEvents: JsonValue | undefined = root['events'];
  if (!Array.isArray(rawEvents) || rawEvents.length === 0) return null;

  const normalizedEvents: JsonObject[] = [];
  const optionItems: JsonObject[] = [];
  const fallbackParts: string[] = [];
  const seenIds = new Set<string>();
  const limit: number = Math.min(12, rawEvents.length);

  for (let index: number = 0; index < limit; index++) {
    const el: JsonValue = rawEvents[index];
    if (!isJsonObj(el)) continue;
    const rawEventId: string = strOrEmpty(el['event_id']) || `ev_${index + 1}`;
    const title: string = strOrEmpty(el['title']);
    const startAt: string = strOrEmpty(el['start_at']);
    if (title.length === 0 || startAt.length === 0) continue;
    const endAt: string = strOrEmpty(el['end_at']) || startAt;
    const allDay: boolean = boolOrFalse(el['all_day']);
    const calendar: string = strOrEmpty(el['calendar']) || strOrEmpty(el['calendar_title']) || '日历';
    const timezone: string = strOrEmpty(el['timezone']);
    const uniqueId: string = seenIds.has(rawEventId) ? `${rawEventId}_${index}` : rawEventId;
    seenIds.add(uniqueId);

    const evObj: JsonObject = {
      event_id: uniqueId,
      title: title.slice(0, 120),
      start_at: startAt,
      end_at: endAt,
      all_day: allDay,
      source: calendar.slice(0, 40),
    };
    if (timezone.length > 0) evObj['timezone'] = timezone;
    normalizedEvents.push(evObj);
    optionItems.push({
      id: uniqueId,
      label: title.slice(0, 60),
      detail: allDay ? '全天' : startAt,
    });
    if (fallbackParts.length < 4) {
      fallbackParts.push(`${title}（${allDay ? '全天' : startAt}）`);
    }
  }
  if (normalizedEvents.length === 0) return null;

  return {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_NATIVE,
    revision: 1,
    sourceMessageId,
    sourceToolCallId,
    fallback: `共查到 ${normalizedEvents.length} 条日程：${fallbackParts.join('；')}。`,
    initialHeight: 280,
    root: GENUI_ROOT_NODE_ID,
    nodes: {
      root: {
        type: 'Card',
        title: '日程安排',
        subtitle: `共 ${normalizedEvents.length} 项（仅确认偏好，不会自动创建日历）`,
        children: ['schedule', 'focus', 'confirm'],
      },
      schedule: {
        type: 'Timeline',
        label: '时间轴',
        bind: '/data/events',
      },
      focus: {
        type: 'Checklist',
        label: '勾选需要协调或追问的日程',
        bind: '/data/selectedEvents',
        options: optionItems,
      },
      confirm: {
        type: 'ActionBar',
        label: '按所选继续安排',
        action: 'ask',
        fields: ['selectedEvents'],
      },
    },
    data: {
      events: normalizedEvents,
      selectedEvents: [],
    },
    computed: {},
    live: null,
  };
};

const bindTodoList = (
  root: JsonObject,
  surfaceId: string,
  sourceMessageId: string,
  sourceToolCallId: string,
): GenUiSurfaceSnapshot | null => {
  if (root['ok'] !== true) return null;
  const rawTodos: JsonValue | undefined = root['todos'];
  if (!Array.isArray(rawTodos) || rawTodos.length === 0) return null;

  const options: JsonObject[] = [];
  const preChecked: string[] = [];
  const fallbackTitles: string[] = [];
  const seenIds = new Set<string>();
  const limit: number = Math.min(15, rawTodos.length);

  for (let index: number = 0; index < limit; index++) {
    const el: JsonValue = rawTodos[index];
    if (!isJsonObj(el)) continue;
    const id: string = strOrEmpty(el['id']);
    const title: string = strOrEmpty(el['title']);
    if (id.length === 0 || title.length === 0) continue;
    const completed: boolean = boolOrFalse(el['completed']);
    const uniqueId: string = seenIds.has(id) ? `${id}_${index}` : id;
    seenIds.add(uniqueId);
    const opt: JsonObject = { id: uniqueId, label: title.slice(0, 80) };
    if (completed) opt['detail'] = '已完成';
    options.push(opt);
    if (completed) preChecked.push(uniqueId);
    if (fallbackTitles.length < 5) fallbackTitles.push(title.slice(0, 40));
  }
  if (options.length === 0) return null;

  return {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_NATIVE,
    revision: 1,
    sourceMessageId,
    sourceToolCallId,
    fallback: `共 ${options.length} 项待办：${fallbackTitles.join('、')}。`,
    initialHeight: 240,
    root: GENUI_ROOT_NODE_ID,
    nodes: {
      root: {
        type: 'Card',
        title: '待办清单',
        subtitle: '勾选仅修改本地草稿，确认后按原流程同步',
        children: ['todos', 'countMetric', 'submit'],
      },
      todos: {
        type: 'Checklist',
        label: '选择要处理的事项',
        bind: '/data/checkedTodos',
        options,
      },
      countMetric: {
        type: 'Metric',
        label: '已勾选',
        bind: '/computed/checkedCount',
        unit: '项',
      },
      submit: {
        type: 'ActionBar',
        label: '确认勾选并处理',
        action: 'submit',
        fields: ['checkedTodos'],
      },
    },
    data: {
      checkedTodos: preChecked,
    },
    computed: {
      checkedCount: {
        fn: 'count',
        args: [{ ref: '/data/checkedTodos' }],
      },
    },
    live: null,
  };
};

const bindSearchResults = (
  root: JsonObject,
  userPrompt: string,
  surfaceId: string,
  sourceMessageId: string,
  sourceToolCallId: string,
): GenUiSurfaceSnapshot | null => {
  if (root['ok'] !== true) return null;
  const rawResults: JsonValue | undefined = root['results'];
  if (!Array.isArray(rawResults)) return null;
  const lowerPrompt: string = userPrompt.toLowerCase();
  let needsFiltering: boolean = false;
  for (const cue of SEARCH_FILTER_CUES) {
    if (lowerPrompt.includes(cue)) {
      needsFiltering = true;
      break;
    }
  }
  if (!needsFiltering) return null;

  const options: JsonObject[] = [];
  const seenUrls = new Set<string>();
  const fallbackTitles: string[] = [];
  const limit: number = Math.min(8, rawResults.length);

  for (let index: number = 0; index < limit; index++) {
    const el: JsonValue = rawResults[index];
    if (!isJsonObj(el)) continue;
    const title: string = strOrEmpty(el['title']);
    const url: string = strOrEmpty(el['url']);
    if (title.length === 0 || (!url.startsWith('https://') && !url.startsWith('http://'))) continue;
    if (seenUrls.has(url)) continue;
    seenUrls.add(url);
    const source: string = strOrEmpty(el['source']) || extractHost(url);
    options.push({
      id: `src_${index + 1}`,
      label: title.slice(0, 72),
      detail: source.slice(0, 48),
      url,
    });
    if (fallbackTitles.length < 4) fallbackTitles.push(`${title}（${source}）`);
  }
  if (options.length < 2) return null;

  const query: string = strOrEmpty(root['query']);
  const fallback: string = query.length > 0
    ? `「${query}」找到 ${options.length} 个来源：${fallbackTitles.join('；')}。`
    : `找到 ${options.length} 个参考来源：${fallbackTitles.join('；')}。`;
  return {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_NATIVE,
    revision: 1,
    sourceMessageId,
    sourceToolCallId,
    fallback,
    initialHeight: 260,
    root: GENUI_ROOT_NODE_ID,
    nodes: {
      root: {
        type: 'Card',
        title: '筛选参考来源',
        subtitle: query.length > 0 ? `关键词：${query}` : '选择要深入对比的来源',
        children: ['sources', 'confirm'],
      },
      sources: {
        type: 'Checklist',
        label: '可选来源（点击链接交由宿主打开）',
        bind: '/data/selectedSources',
        options,
      },
      confirm: {
        type: 'ActionBar',
        label: '仅基于所选来源深入对比',
        action: 'ask',
        fields: ['selectedSources'],
      },
    },
    data: {
      selectedSources: [],
    },
    computed: {},
    live: null,
  };
};

const bindWeather = (
  root: JsonObject,
  surfaceId: string,
  sourceMessageId: string,
  sourceToolCallId: string,
): GenUiSurfaceSnapshot | null => {
  if (root['ok'] !== true) return null;
  const location: string = strOrEmpty(root['location']);
  const observedAt: string = strOrEmpty(root['observed_at']);
  const forecast: JsonValue | undefined = root['forecast'];
  const attributionObj: JsonValue | undefined = root['attribution'];
  if (location.length === 0 || observedAt.length === 0 || !Array.isArray(forecast) || forecast.length < 2) {
    return null;
  }
  if (!isJsonObj(attributionObj)) return null;
  const serviceName: string = strOrEmpty(attributionObj['service']);
  if (serviceName.length === 0) return null;
  const legalText: string = strOrEmpty(attributionObj['legal_text']);

  const rainPoints: JsonObject[] = [];
  const dayOptions: JsonObject[] = [];
  const compareRows: JsonObject[] = [];
  let firstDayId: string | null = null;
  const limit: number = Math.min(7, forecast.length);

  for (let index: number = 0; index < limit; index++) {
    const el: JsonValue = forecast[index];
    if (!isJsonObj(el)) continue;
    const rawDate: string = strOrEmpty(el['date']);
    if (rawDate.length === 0) continue;
    const shortDate: string = rawDate.slice(0, 10);
    const condition: string = strOrEmpty(el['condition']);
    const high: number | null = finiteNumOrNull(el['high_celsius']);
    const low: number | null = finiteNumOrNull(el['low_celsius']);
    const rain: number | null = finiteNumOrNull(el['precipitation_chance_percent']);
    if (high === null || low === null || rain === null || rain < 0 || rain > 100) continue;
    const dayId: string = `day_${index + 1}`;
    if (firstDayId === null) firstDayId = dayId;
    const md: string = shortDate.length >= 5 ? shortDate.slice(shortDate.length - 5) : shortDate;

    rainPoints.push({ x: md, y: Math.round(rain) });
    dayOptions.push({
      id: dayId,
      label: md,
      detail: `${condition} ${Math.round(low)}°~${Math.round(high)}° · 降水 ${Math.round(rain)}%`,
    });
    compareRows.push({
      日期: shortDate,
      天气: condition.length > 0 ? condition : '—',
      气温: `${Math.round(low)}° / ${Math.round(high)}°C`,
      降水概率: `${Math.round(rain)}%`,
    });
  }
  if (rainPoints.length < 2 || firstDayId === null) return null;

  const currentTemp: number | null = finiteNumOrNull(root['temperature_celsius']);
  const currentCondition: string = strOrEmpty(root['condition']);
  const attributionLine: string =
    `数据来源：${serviceName}${legalText.length > 0 ? ` · ${legalText}` : ''}（观测时间 ${observedAt.slice(0, 16)}）`;
  const tempText: string = currentTemp !== null ? `${Math.round(currentTemp)}°C` : '';
  const fallback: string = `${location} 天气（${currentCondition} ${tempText}），未来 ${rainPoints.length} 天预报。${attributionLine}`;

  return {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_NATIVE,
    revision: 1,
    sourceMessageId,
    sourceToolCallId,
    fallback,
    initialHeight: 320,
    root: GENUI_ROOT_NODE_ID,
    nodes: {
      root: {
        type: 'Card',
        title: `${location} 多日天气与降雨对比`,
        subtitle: currentCondition.length > 0 ? currentCondition : '实时观测',
        children: ['tempMetric', 'rainBar', 'dayPicker', 'table', 'attribution', 'askDay'],
      },
      tempMetric: {
        type: 'Metric',
        label: '当前气温',
        bind: '/data/currentTemp',
        unit: '°C',
      },
      rainBar: {
        type: 'ChartBasic',
        label: '未来降水概率（%）',
        kind: 'bar',
        bind: '/data/rainChart',
      },
      dayPicker: {
        type: 'Picker',
        label: '选择关注日期',
        bind: '/data/selectedDay',
        options: dayOptions,
      },
      table: {
        type: 'CompareTable',
        label: '逐日对比',
        bind: '/data/forecastTable',
      },
      attribution: {
        type: 'Text',
        style: 'muted',
        text: attributionLine,
      },
      askDay: {
        type: 'ActionBar',
        label: '按所选日期给出出行建议',
        action: 'ask',
        fields: ['selectedDay'],
      },
    },
    data: {
      currentTemp: currentTemp !== null ? Math.round(currentTemp) : 0,
      rainChart: rainPoints,
      forecastTable: {
        columns: ['日期', '天气', '气温', '降水概率'],
        rows: compareRows,
      },
      selectedDay: firstDayId,
    },
    computed: {},
    live: null,
  };
};

export const bindDirectGenUiToolResult = (
  toolName: string,
  platform: string,
  rawJsonOutput: string,
  userPrompt: string,
  surfaceId: string,
  sourceMessageId: string,
  sourceToolCallId: string,
  enabled: boolean = true,
): GenUiSurfaceSnapshot | null => {
  if (!enabled || !isDirectBindableTool(toolName, platform)) return null;
  let normalizedInput: string = rawJsonOutput.trim();
  if (normalizedInput.length === 0) return null;
  if (toolName === 'search_web') {
    const projected: string | null = projectHarmonySearchOutput(normalizedInput);
    if (projected === null) return null;
    normalizedInput = projected;
  }
  let parsed: JsonValue;
  try {
    parsed = JSON.parse(normalizedInput) as JsonValue;
  } catch (_err) {
    return null;
  }
  if (!isJsonObj(parsed)) return null;

  let candidate: GenUiSurfaceSnapshot | null = null;
  if (toolName === 'calendar_events_list' || toolName === 'plugin__apple_schedule__list_events') {
    candidate = bindCalendarEvents(parsed, surfaceId, sourceMessageId, sourceToolCallId);
  } else if (toolName === 'todo_list') {
    candidate = bindTodoList(parsed, surfaceId, sourceMessageId, sourceToolCallId);
  } else if (toolName === 'search_web') {
    candidate = bindSearchResults(parsed, userPrompt, surfaceId, sourceMessageId, sourceToolCallId);
  } else if (toolName === 'weather_read') {
    candidate = bindWeather(parsed, surfaceId, sourceMessageId, sourceToolCallId);
  }
  if (candidate === null) return null;
  const validated: GenUiValidationOutcome = validateAndAutoFixGenUi(candidate, true);
  return validated.valid ? validated.snapshot : null;
};

// ===== Tool Execution & 2520ce0a Self-Correction Formatting =====

export interface GenUiToolExecutionResult {
  ok: boolean;
  outputParts: UIMessagePart[];
  failureReason: string | null;
}

export const formatGenUiToolFailureReason = (outcome: GenUiValidationOutcome): string => {
  const codesText: string = outcome.diagnostics.codes.length > 0
    ? outcome.diagnostics.codes.join(', ')
    : 'invalid_surface';
  const detail: string = outcome.diagnostics.detail !== undefined && outcome.diagnostics.detail !== null &&
    outcome.diagnostics.detail.trim().length > 0
    ? outcome.diagnostics.detail.trim()
    : 'Check node types, bindings (/data/<key> for editable fields, /computed/<key> for formulas), and ActionBar fields, then call again.';
  return `${codesText}: ${detail}`;
};

const failedToolPart = (message: string): UIMessagePartText => ({
  type: 'text',
  text: JSON.stringify({
    status: 'failed',
    message,
    recoverable: true,
  }),
  metadata: null,
});

const serializeRenderToolSurface = (
  snapshot: GenUiSurfaceSnapshot, toolCallId: string, arbiter: GenUiTurnArbiter | null,
): string | GenUiToolExecutionResult => {
  const json: string = serializeGenUiSurfaceSnapshot(snapshot);
  if (utf8ByteLength(json) <= GENUI_MAX_NATIVE_BYTES) return json;
  arbiter?.releaseOrDegrade(toolCallId);
  const reason: string = 'total_bytes_exceeded: Reduce the card data or HTML so the saved surface fits 64 KiB.';
  return { ok: false, outputParts: [failedToolPart(reason)], failureReason: reason };
};

export const executeRenderNativeUiToolCall = (
  argumentsJson: string,
  toolCallId: string,
  sourceMessageId: string,
  setting: GenerativeUiSetting,
  arbiter: GenUiTurnArbiter | null,
): GenUiToolExecutionResult => {
  if (!setting.enabled || !setting.enableSemanticGeneration) {
    const msg: string = 'disabled: Native UI generation is disabled in settings.';
    return { ok: false, outputParts: [failedToolPart(msg)], failureReason: msg };
  }
  const surfaceId: string = `native_${toolCallId}`;
  if (arbiter !== null) {
    const decision: GenUiArbitrationDecision = arbiter.reserve('NATIVE_UI', toolCallId, surfaceId);
    if (decision.alreadyHandled) {
      return { ok: false, outputParts: [failedToolPart(GENUI_ALREADY_HANDLED_REASON)], failureReason: GENUI_ALREADY_HANDLED_REASON };
    }
    if (!decision.granted) {
      const msg: string = 'deferred: Another interactive card is being prepared for this turn.';
      return { ok: false, outputParts: [failedToolPart(msg)], failureReason: msg };
    }
  }
  const outcome: GenUiValidationOutcome = fromRenderNativeToolInput(
    argumentsJson, surfaceId, sourceMessageId, toolCallId, 1,
  );
  if (!outcome.valid || outcome.snapshot === null) {
    arbiter?.releaseOrDegrade(toolCallId);
    const reason: string = formatGenUiToolFailureReason(outcome);
    return { ok: false, outputParts: [failedToolPart(reason)], failureReason: reason };
  }
  const surfaceJson: string | GenUiToolExecutionResult =
    serializeRenderToolSurface(outcome.snapshot, toolCallId, arbiter);
  if (typeof surfaceJson !== 'string') return surfaceJson;
  arbiter?.markShown('NATIVE_UI', toolCallId, outcome.snapshot.surfaceId, outcome.snapshot.revision);
  const summaryPart: UIMessagePartText = {
    type: 'text',
    text: outcome.snapshot.fallback,
    metadata: mergeGenUiSurfaceMetadata(null, surfaceJson),
  };
  return { ok: true, outputParts: [summaryPart], failureReason: null };
};

export const executeRenderLiveWidgetToolCall = (
  argumentsJson: string,
  toolCallId: string,
  sourceMessageId: string,
  setting: GenerativeUiSetting,
  arbiter: GenUiTurnArbiter | null,
  liveAllowedByGate: boolean = true,
): GenUiToolExecutionResult => {
  if (!liveAllowedByGate || !setting.enabled || !setting.enableSemanticGeneration || !setting.enableLiveWidgets) {
    const msg: string = 'disabled: Inline live widgets are disabled in settings.';
    return { ok: false, outputParts: [failedToolPart(msg)], failureReason: msg };
  }
  const surfaceId: string = `live_${toolCallId}`;
  if (arbiter !== null) {
    const decision: GenUiArbitrationDecision = arbiter.reserve('LIVE_WIDGET', toolCallId, surfaceId);
    if (decision.alreadyHandled) {
      return { ok: false, outputParts: [failedToolPart(GENUI_ALREADY_HANDLED_REASON)], failureReason: GENUI_ALREADY_HANDLED_REASON };
    }
    if (!decision.granted) {
      const msg: string = 'deferred: Another interactive card is being prepared for this turn.';
      return { ok: false, outputParts: [failedToolPart(msg)], failureReason: msg };
    }
  }
  const outcome: GenUiValidationOutcome = fromRenderLiveToolInput(
    argumentsJson, surfaceId, sourceMessageId, toolCallId, 1, setting.maxWidgetCodeChars,
  );
  if (!outcome.valid || outcome.snapshot === null) {
    arbiter?.releaseOrDegrade(toolCallId);
    const reason: string = formatGenUiToolFailureReason(outcome);
    return { ok: false, outputParts: [failedToolPart(reason)], failureReason: reason };
  }
  const surfaceJson: string | GenUiToolExecutionResult =
    serializeRenderToolSurface(outcome.snapshot, toolCallId, arbiter);
  if (typeof surfaceJson !== 'string') return surfaceJson;
  arbiter?.markShown('LIVE_WIDGET', toolCallId, outcome.snapshot.surfaceId, outcome.snapshot.revision);
  const summaryPart: UIMessagePartText = {
    type: 'text',
    text: outcome.snapshot.fallback,
    metadata: mergeGenUiSurfaceMetadata(null, surfaceJson),
  };
  return { ok: true, outputParts: [summaryPart], failureReason: null };
};

/**
 * Merges `amber.genui.surface` metadata onto the first Text part of a trusted local business tool's output
 * without disturbing original prose, media parts, or toolCallId.
 */
export const attachDirectBoundSurfaceIfEligible = (
  toolName: string,
  platform: string,
  rawStructuredJson: string,
  userPrompt: string,
  existingParts: UIMessagePart[],
  toolCallId: string,
  sourceMessageId: string,
  setting: GenerativeUiSetting,
  arbiter: GenUiTurnArbiter | null,
): UIMessagePart[] => {
  if (!setting.enabled || !setting.enableToolDirectBinding) return existingParts;
  if (!isDirectBindableTool(toolName, platform)) return existingParts;

  // Share the turn's intent rules while keeping direct binding independent of semantic generation.
  const intentSetting: GenerativeUiSetting = setting.enableSemanticGeneration
    ? setting
    : { ...setting, enableSemanticGeneration: true };
  const fakeUserMsg: UIMessage = makeUserMessage(userPrompt);
  if (!shouldOfferAutonomousNativeUi(intentSetting, [fakeUserMsg], false)) {
    return existingParts;
  }

  const surfaceId: string = `bind_${toolCallId}`;
  const surface: GenUiSurfaceSnapshot | null = bindDirectGenUiToolResult(
    toolName, platform, rawStructuredJson, userPrompt, surfaceId, sourceMessageId, toolCallId, true,
  );
  if (surface === null) return existingParts;
  const surfaceJson: string = serializeGenUiSurfaceSnapshot(surface);
  if (utf8ByteLength(surfaceJson) > GENUI_MAX_NATIVE_BYTES) return existingParts;

  if (arbiter !== null) {
    const decision: GenUiArbitrationDecision = arbiter.markShown(
      'TOOL_DIRECT_BINDING', toolCallId, surface.surfaceId, surface.revision,
    );
    if (!decision.granted) return existingParts;
  }

  const textIdx: number = existingParts.findIndex((p: UIMessagePart): boolean => p.type === 'text');
  if (textIdx >= 0) {
    const original: UIMessagePartText = existingParts[textIdx] as UIMessagePartText;
    const next: UIMessagePart[] = existingParts.slice();
    next[textIdx] = {
      type: 'text',
      text: original.text,
      metadata: mergeGenUiSurfaceMetadata(original.metadata, surfaceJson),
    };
    return next;
  }
  const fallbackPart: UIMessagePartText = {
    type: 'text',
    text: surface.fallback,
    metadata: mergeGenUiSurfaceMetadata(null, surfaceJson),
  };
  return existingParts.concat([fallbackPart]);
};

export const toolOutputSurfaceJson = (tool: UIMessagePartTool): string | null => {
  for (const out of tool.output) {
    if (out.type === 'text') {
      const raw: string | null = readGenUiSurfaceRawFromMetadata(out.metadata);
      if (raw !== null) return raw;
    }
  }
  return null;
};

/**
 * Finalizes top-level `genui` fences in new assistant messages into ordered
 * `[beforeText, Text(fallback, metadata["amber.genui.surface"]), afterText]`.
 */
export const finalizeAssistantGenUiFences = (
  messages: UIMessage[],
  baselineMessageIds: ReadonlySet<string>,
  succeeded: boolean,
  setting: GenerativeUiSetting,
  allowsNativeFence: boolean,
  allowLiveFence: boolean = false,
): UIMessage[] => {
  let allowSurface: boolean = succeeded && allowsNativeFence && setting.enabled && setting.enableSemanticGeneration;
  if (allowSurface) {
    for (const msg of messages) {
      if (msg.role !== 'assistant' || baselineMessageIds.has(msg.id)) continue;
      for (const part of msg.parts) {
        if (part.type === 'tool' && toolOutputSurfaceJson(part) !== null) {
          allowSurface = false;
          break;
        }
        if (part.type === 'text' && readGenUiSurfaceRawFromMetadata(part.metadata) !== null) {
          allowSurface = false;
          break;
        }
      }
      if (!allowSurface) break;
    }
  }

  return messages.map((msg: UIMessage): UIMessage => {
    if (msg.role !== 'assistant' || baselineMessageIds.has(msg.id)) return msg;
    let changed: boolean = false;
    let partCounter: number = 0;
    const nextParts: UIMessagePart[] = [];

    for (const part of msg.parts) {
      if (!succeeded && part.type === 'tool' && toolOutputSurfaceJson(part) !== null) {
        const cleanedOutput: UIMessagePart[] = part.output.map((out: UIMessagePart): UIMessagePart => {
          if (out.type === 'text' && readGenUiSurfaceRawFromMetadata(out.metadata) !== null) {
            return { type: 'text', text: out.text, metadata: removeGenUiSurfaceMetadata(out.metadata) };
          }
          return out;
        });
        nextParts.push({ ...part, output: cleanedOutput });
        changed = true;
        continue;
      }
      if (!succeeded && part.type === 'text' && readGenUiSurfaceRawFromMetadata(part.metadata) !== null) {
        nextParts.push({ type: 'text', text: part.text, metadata: removeGenUiSurfaceMetadata(part.metadata) });
        changed = true;
        continue;
      }
      if (part.type === 'text' && part.text.includes('genui')) {
        partCounter++;
        const shortId: string = msg.id.replace(/-/g, '').slice(0, 8) || 'msg';
        const prefix: string = `fence_${shortId}_p${partCounter}`;
        const split: GenUiSplitTextSegment[] = splitTopLevelGenUiFences(
          part.text,
          prefix,
          msg.id,
          succeeded && allowSurface,
          setting.maxWidgetCodeChars,
          allowLiveFence && setting.enableLiveWidgets,
        );
        if (split.length > 1 || split[0]?.surfaceJson !== null || split[0]?.text !== part.text) {
          changed = true;
          for (const seg of split) {
            if (seg.surfaceJson !== null && allowSurface) {
              allowSurface = false;
              nextParts.push({
                type: 'text',
                text: seg.text,
                metadata: mergeGenUiSurfaceMetadata(part.metadata, seg.surfaceJson),
              });
            } else {
              nextParts.push({ type: 'text', text: seg.text, metadata: part.metadata });
            }
          }
          continue;
        }
      }
      nextParts.push(part);
    }
    return changed ? { ...msg, parts: nextParts } : msg;
  });
};

/**
 * Matches user receipts along the current branch STRICTLY AFTER `sourceMessageId`.
 */
export const findMatchingGenUiReceipts = (
  branchMessages: ReadonlyArray<UIMessage>,
  sourceMessageId: string,
  surfaceId: string,
  revision: number,
): GenUiEventReceipt[] => {
  const sourceIdx: number = branchMessages.findIndex((m: UIMessage): boolean => m.id === sourceMessageId);
  if (sourceIdx < 0) return [];
  const receipts: GenUiEventReceipt[] = [];
  for (let i: number = sourceIdx + 1; i < branchMessages.length; i++) {
    const msg: UIMessage = branchMessages[i];
    if (msg.role !== 'user') continue;
    for (const part of msg.parts) {
      if (part.type !== 'text') continue;
      const receipt: GenUiEventReceipt | null = readGenUiEventFromMetadata(part.metadata);
      if (
        receipt !== null &&
        receipt.sourceMessageId === sourceMessageId &&
        receipt.surfaceId === surfaceId &&
        receipt.revision === revision
      ) {
        receipts.push(receipt);
      }
    }
  }
  return receipts;
};

/** Recheck the selected branch and the persisted card's action before appending a receipt. */
export const canSubmitGenUiReceipt = (
  branch: ReadonlyArray<UIMessage>, receipt: GenUiEventReceipt,
): boolean => {
  const source: UIMessage | undefined = branch.find((msg: UIMessage): boolean =>
    msg.role === 'assistant' && msg.id === receipt.sourceMessageId);
  if (source === undefined) return false;
  const receipts: GenUiEventReceipt[] = findMatchingGenUiReceipts(
    branch, source.id, receipt.surfaceId, receipt.revision,
  );
  if (receipts.some((old: GenUiEventReceipt): boolean =>
    old.eventId === receipt.eventId || (receipt.action === 'submit' && old.action === 'submit'))) return false;

  for (const part of source.parts) {
    const raw: string | null = part.type === 'text' ? readGenUiSurfaceRawFromMetadata(part.metadata)
      : part.type === 'tool' ? toolOutputSurfaceJson(part) : null;
    if (raw === null) continue;
    const result: GenUiValidationOutcome = validatePersistedGenUiSurface(raw);
    const card: GenUiSurfaceSnapshot | null = result.snapshot;
    if (!result.valid || card === null || card.mode !== GENUI_MODE_NATIVE ||
      card.sourceMessageId !== source.id || card.surfaceId !== receipt.surfaceId ||
      card.revision !== receipt.revision ||
      (part.type === 'tool' && card.sourceToolCallId !== part.toolCallId)) continue;
    const fields: string[] = Object.keys(receipt.values);
    return Object.values(card.nodes).some((node: JsonObject): boolean =>
      node['type'] === 'ActionBar' && node['action'] === receipt.action &&
      Array.isArray(node['fields']) && fields.every((key: string): boolean =>
        (node['fields'] as JsonValue[]).includes(key)));
  }
  return false;
};

export const GENUI_SURFACE_KEY_EXPORT: string = GENUI_SURFACE_METADATA_KEY;
