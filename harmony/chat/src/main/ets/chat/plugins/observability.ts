import type { JsonObject, JsonValue } from '../json.ts';
import type { UIMessagePartTool, UIMessagePartText } from '../message.ts';
import type { AgentTool } from '../tool.ts';
import { normalizeWorkspacePath } from '../workspace.ts';
import type { InstalledPlugin } from './models.ts';

export const OBSERVABILITY_MAX_RECENT_CALLS: number = 300;
export const OBSERVABILITY_MAX_EVENTS: number = 150;
export const OBSERVABILITY_DEFAULT_HISTORY_LIMIT: number = 100;
export const OBSERVABILITY_MAX_HISTORY_LIMIT: number = 200;
export const OBSERVABILITY_DEFAULT_EVENTS_LIMIT: number = 50;

export type HostExecutionStatus = 'succeeded' | 'failed' | 'denied' | 'cancelled' | 'pending';
export type HostVerificationStatus = 'unverified' | 'verified' | 'verification_failed' | 'not_applicable';
export type HostRuntimeEventKind = 'approval' | 'plugin' | 'mcp' | 'cross_device' | 'lifecycle';

const WHITELISTED_EVENT_KINDS: ReadonlyArray<HostRuntimeEventKind> = [
  'approval', 'plugin', 'mcp', 'cross_device', 'lifecycle',
];

export interface HostExecutionHistoryRecord {
  callId: string;
  toolName: string;
  sequence: number;
  status: HostExecutionStatus;
  durationMs: number;
  errorCode: string | null;
  verificationStatus: HostVerificationStatus;
  verificationOf: string | null;
}

export interface HostPluginSummary {
  id: string;
  name: string;
  version: string;
  enabled: boolean;
  tools: string[];
  packageHash: string;
  errorCode: string | null;
}

export interface HostMetricsToolSummary {
  toolName: string;
  count: number;
  succeeded: number;
  failed: number;
  failureRate: number;
  avgDurationMs: number;
  p95DurationMs: number;
  topErrorCode: string | null;
}

export interface HostMetricsSnapshot {
  scope: 'current_task' | 'recent';
  windowCount: number;
  totalCalls: number;
  succeeded: number;
  failed: number;
  denied: number;
  cancelled: number;
  successRate: number;
  failureRate: number;
  avgDurationMs: number;
  p95DurationMs: number;
  byTool: HostMetricsToolSummary[];
}

export interface HostRuntimeEvent {
  ts: number;
  kind: HostRuntimeEventKind;
  target: string;
  outcome: string;
  code: string | null;
}

export interface HostCatalogEntry {
  name: string;
  description: string;
  parameters: JsonObject | null;
  required: string[];
  needsApproval: boolean;
  source: 'builtin' | 'plugin' | 'recipe' | 'mcp';
}

export interface RecordExecutionMetadataInput {
  callId: string;
  toolName: string;
  status: HostExecutionStatus;
  durationMs: number;
  errorCode: string | null;
  mutates: boolean;
  parsedArgs?: JsonValue | null;
  ts?: number;
}

interface InternalExecutionEntry {
  ts: number;
  record: HostExecutionHistoryRecord;
  /** Non-exposed internal target keys strictly for deterministic verification matching. */
  targetKeys: string[];
  /** Non-exposed internal verifier role strictly for deterministic verification matching. */
  verifierKind: 'none' | 'file' | 'plugin_test' | 'plugins_list' | 'plugin_invoke' | 'ui_readback';
  isUiMutating: boolean;
}

const READ_ONLY_TOOLS: ReadonlySet<string> = new Set([
  'file_read', 'file_list', 'file_search', 'tool_search', 'tools_list',
  'plugins_list', 'plugin_sdk', 'plugin_validate', 'recipes_list', 'recipe_validate',
  'runtime_status', 'agent_runtime_status', 'tool_policy_explain',
  'session_read', 'session_search', 'memory_search', 'episode_recall',
  'weather_read', 'get_current_location',
  'wm_state', 'wm_extract', 'wm_read_page', 'wm_find', 'wm_observe',
  'wm_screenshot', 'wm_visual_snapshot', 'wm_get', 'wm_tab_list',
  'screen_observe', 'screen_screenshot',
]);

const MUTATING_FILE_TOOLS: ReadonlySet<string> = new Set([
  'file_write', 'file_edit', 'file_move', 'file_delete',
]);

const VERIFIER_FILE_TOOLS: ReadonlySet<string> = new Set([
  'file_read', 'file_list', 'file_search',
]);

const MUTATING_PLUGIN_TOOLS: ReadonlySet<string> = new Set([
  'plugin_import', 'plugin_enable', 'plugin_disable', 'plugin_delete', 'plugin_rollback', 'plugin_restore',
]);

const UI_MUTATING_TOOLS: ReadonlySet<string> = new Set([
  'wm_click', 'wm_type', 'wm_select', 'wm_keys', 'wm_open', 'wm_scroll', 'wm_act',
  'screen_tap', 'screen_type', 'screen_swipe', 'screen_press_key', 'screen_open_app',
]);

const UI_READBACK_TOOLS: ReadonlySet<string> = new Set([
  'wm_observe', 'wm_state', 'wm_read_page', 'wm_extract', 'wm_screenshot', 'wm_visual_snapshot',
  'screen_observe', 'screen_screenshot',
]);

const asObject = (value: JsonValue | null | undefined): JsonObject | null =>
  value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value)
    ? value as JsonObject : null;

const safeNormalizePathKey = (raw: JsonValue | undefined): string | null => {
  if (typeof raw !== 'string' || raw.trim().length === 0) return null;
  try {
    return normalizeWorkspacePath(raw);
  } catch {
    return null;
  }
};

const extractTargetKeys = (toolName: string, parsedArgs: JsonValue | null | undefined): string[] => {
  const obj: JsonObject | null = asObject(parsedArgs);
  const keys: string[] = [];
  if (MUTATING_FILE_TOOLS.has(toolName) || VERIFIER_FILE_TOOLS.has(toolName)) {
    if (obj !== null) {
      const p: string | null = safeNormalizePathKey(obj['path']);
      if (p !== null) keys.push(`file:${p}`);
      const target: string | null = safeNormalizePathKey(obj['target_path']);
      if (target !== null) keys.push(`file:${target}`);
      const source: string | null = safeNormalizePathKey(obj['source_path']);
      if (source !== null) keys.push(`file:${source}`);
      if (keys.length === 0 && (toolName === 'file_list' || toolName === 'file_search')) {
        keys.push('file:.');
      }
    }
    return keys;
  }
  if (toolName === 'plugin_validate' || toolName === 'plugin_import' || toolName === 'plugin_test') {
    if (obj !== null) {
      const dir: string | null = safeNormalizePathKey(obj['workspace_directory']);
      if (dir !== null) keys.push(`plugin_dir:${dir}`);
      const archive: string | null = safeNormalizePathKey(obj['archive_path']);
      if (archive !== null) keys.push(`plugin_dir:${archive}`);
      const idVal: JsonValue | undefined = obj['plugin_id'] ?? obj['id'];
      if (typeof idVal === 'string' && idVal.trim().length > 0) keys.push(`plugin_id:${idVal.trim()}`);
    }
    return keys;
  }
  if (MUTATING_PLUGIN_TOOLS.has(toolName)) {
    if (obj !== null && typeof obj['id'] === 'string' && obj['id'].trim().length > 0) {
      keys.push(`plugin_id:${obj['id'].trim()}`);
    }
    return keys;
  }
  if (toolName.startsWith('plugin__')) {
    const segments: string[] = toolName.split('__');
    if (segments.length >= 3 && segments[1].length > 0) {
      keys.push(`plugin_id:${segments[1]}`);
    }
  }
  return keys;
};

const classifyVerifierKind = (toolName: string): InternalExecutionEntry['verifierKind'] => {
  if (VERIFIER_FILE_TOOLS.has(toolName)) return 'file';
  if (toolName === 'plugin_test') return 'plugin_test';
  if (toolName === 'plugins_list') return 'plugins_list';
  if (toolName.startsWith('plugin__')) return 'plugin_invoke';
  if (UI_READBACK_TOOLS.has(toolName)) return 'ui_readback';
  return 'none';
};

const fileKeyMatches = (verifierKey: string, mutatorKey: string, allowParentDir: boolean): boolean => {
  if (!verifierKey.startsWith('file:') || !mutatorKey.startsWith('file:')) return false;
  const vPath: string = verifierKey.slice(5);
  const mPath: string = mutatorKey.slice(5);
  if (vPath === mPath) return true;
  if (!allowParentDir) return false;
  if (vPath === '.') return true;
  return mPath.startsWith(`${vPath}/`);
};

const sanitizeIdentifier = (raw: string): string => {
  let clean: string = raw.trim();
  const queryIdx: number = clean.indexOf('?');
  if (queryIdx >= 0) clean = clean.slice(0, queryIdx);
  const hashIdx: number = clean.indexOf('#');
  if (hashIdx >= 0) clean = clean.slice(0, hashIdx);
  clean = clean.replace(/[\r\n\t]+/g, ' ').trim();
  return clean.length > 120 ? clean.slice(0, 120) : clean;
};

const sanitizeShortCode = (raw: string | null | undefined): string | null => {
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  if (trimmed.length === 0) return null;
  const clean: string = trimmed.replace(/[^a-zA-Z0-9_.:-]/g, '_').slice(0, 64);
  return clean.length > 0 ? clean : null;
};

const round4 = (value: number): number => Math.round(value * 10000) / 10000;

const computeP95 = (durations: number[]): number => {
  if (durations.length === 0) return 0;
  const sorted: number[] = durations.slice().sort((a: number, b: number): number => a - b);
  const index: number = Math.min(sorted.length - 1, Math.max(0, Math.ceil(sorted.length * 0.95) - 1));
  return Math.round(sorted[index]);
};

const buildMetricsSnapshot = (
  scope: 'current_task' | 'recent',
  entries: ReadonlyArray<InternalExecutionEntry>,
  sinceMs?: number,
): HostMetricsSnapshot => {
  const filtered: InternalExecutionEntry[] = typeof sinceMs === 'number' && Number.isFinite(sinceMs)
    ? entries.filter((e: InternalExecutionEntry): boolean => e.ts >= sinceMs)
    : entries.slice();
  const totalCalls: number = filtered.length;
  let succeeded: number = 0;
  let failed: number = 0;
  let denied: number = 0;
  let cancelled: number = 0;
  let durationSum: number = 0;
  const allDurations: number[] = [];

  interface ToolAcc {
    count: number;
    succeeded: number;
    failed: number;
    durationSum: number;
    durations: number[];
    errorCounts: Map<string, number>;
  }
  const toolMap: Map<string, ToolAcc> = new Map();

  for (const entry of filtered) {
    const rec: HostExecutionHistoryRecord = entry.record;
    if (rec.status === 'succeeded') succeeded++;
    else if (rec.status === 'failed') failed++;
    else if (rec.status === 'denied') denied++;
    else if (rec.status === 'cancelled') cancelled++;
    const dur: number = Math.max(0, Math.round(rec.durationMs));
    durationSum += dur;
    allDurations.push(dur);

    let acc: ToolAcc | undefined = toolMap.get(rec.toolName);
    if (acc === undefined) {
      acc = { count: 0, succeeded: 0, failed: 0, durationSum: 0, durations: [], errorCounts: new Map() };
      toolMap.set(rec.toolName, acc);
    }
    acc.count++;
    if (rec.status === 'succeeded') acc.succeeded++;
    else if (rec.status === 'failed') acc.failed++;
    acc.durationSum += dur;
    acc.durations.push(dur);
    if (rec.errorCode !== null) {
      acc.errorCounts.set(rec.errorCode, (acc.errorCounts.get(rec.errorCode) ?? 0) + 1);
    }
  }

  const byTool: HostMetricsToolSummary[] = [];
  toolMap.forEach((acc: ToolAcc, toolName: string): void => {
    let topErrorCode: string | null = null;
    let topErrorCount: number = 0;
    acc.errorCounts.forEach((cnt: number, code: string): void => {
      if (cnt > topErrorCount || (cnt === topErrorCount && (topErrorCode === null || code < topErrorCode))) {
        topErrorCount = cnt;
        topErrorCode = code;
      }
    });
    byTool.push({
      toolName,
      count: acc.count,
      succeeded: acc.succeeded,
      failed: acc.failed,
      failureRate: acc.count > 0 ? round4(acc.failed / acc.count) : 0,
      avgDurationMs: acc.count > 0 ? Math.round(acc.durationSum / acc.count) : 0,
      p95DurationMs: computeP95(acc.durations),
      topErrorCode,
    });
  });
  byTool.sort((a: HostMetricsToolSummary, b: HostMetricsToolSummary): number =>
    b.count !== a.count ? b.count - a.count : (a.toolName < b.toolName ? -1 : a.toolName > b.toolName ? 1 : 0));

  return {
    scope,
    windowCount: totalCalls,
    totalCalls,
    succeeded,
    failed,
    denied,
    cancelled,
    successRate: totalCalls > 0 ? round4(succeeded / totalCalls) : 0,
    failureRate: totalCalls > 0 ? round4(failed / totalCalls) : 0,
    avgDurationMs: totalCalls > 0 ? Math.round(durationSum / totalCalls) : 0,
    p95DurationMs: computeP95(allDurations),
    byTool,
  };
};

export const extractExecutionOutcomeFromToolPart = (
  part: UIMessagePartTool,
): { status: HostExecutionStatus; errorCode: string | null; pluginId?: string } => {
  if (part.approvalState.type === 'denied') {
    return { status: 'denied', errorCode: 'denied' };
  }
  if (part.approvalState.type === 'pending' && part.output.length === 0) {
    return { status: 'pending', errorCode: null };
  }
  const text: string = part.output
    .filter((p): p is UIMessagePartText => p.type === 'text')
    .map((p: UIMessagePartText): string => p.text)
    .join('\n')
    .trim();
  if (text.length === 0) {
    return { status: 'succeeded', errorCode: null };
  }
  try {
    const parsed: JsonValue = JSON.parse(text) as JsonValue;
    const obj: JsonObject | null = asObject(parsed);
    if (obj !== null) {
      const rawStatus: string = typeof obj['status'] === 'string' ? obj['status'].toLowerCase() : '';
      const rawCode: string | null = sanitizeShortCode(
        typeof obj['error_code'] === 'string' ? obj['error_code']
          : typeof obj['reason'] === 'string' && rawStatus !== 'succeeded' ? obj['reason'] : null,
      );
      const pluginId: string | undefined = typeof obj['plugin_id'] === 'string' && obj['plugin_id'].trim().length > 0
        ? obj['plugin_id'].trim() : undefined;
      if (rawStatus === 'denied') return { status: 'denied', errorCode: rawCode ?? 'denied', pluginId };
      if (rawStatus === 'cancelled' || rawStatus === 'interrupted') {
        return { status: 'cancelled', errorCode: rawCode ?? 'cancelled', pluginId };
      }
      if (rawStatus === 'failed' || rawStatus === 'timed_out' || rawStatus === 'outcome_unknown'
        || rawStatus === 'test_failed' || obj['ok'] === false) {
        return { status: 'failed', errorCode: rawCode ?? (rawStatus.length > 0 ? rawStatus : 'failed'), pluginId };
      }
      return { status: 'succeeded', errorCode: null, pluginId };
    }
  } catch {
    // Plain non-JSON text output indicates a completed tool call.
  }
  return { status: 'succeeded', errorCode: null };
};

export class RuntimeObservabilityStore {
  private readonly recentRing: InternalExecutionEntry[] = [];
  private readonly eventsRing: HostRuntimeEvent[] = [];

  recordRecent(entry: InternalExecutionEntry): void {
    this.recentRing.push(entry);
    if (this.recentRing.length > OBSERVABILITY_MAX_RECENT_CALLS) {
      this.recentRing.splice(0, this.recentRing.length - OBSERVABILITY_MAX_RECENT_CALLS);
    }
  }

  recordEvent(
    kind: HostRuntimeEventKind,
    target: string,
    outcome: string,
    code: string | null = null,
    ts: number = Date.now(),
  ): void {
    if (!WHITELISTED_EVENT_KINDS.includes(kind)) return;
    const cleanTarget: string = sanitizeIdentifier(target);
    const cleanOutcome: string = sanitizeIdentifier(outcome).slice(0, 48);
    if (cleanTarget.length === 0 || cleanOutcome.length === 0) return;
    this.eventsRing.push({
      ts: Math.trunc(ts),
      kind,
      target: cleanTarget,
      outcome: cleanOutcome,
      code: sanitizeShortCode(code),
    });
    if (this.eventsRing.length > OBSERVABILITY_MAX_EVENTS) {
      this.eventsRing.splice(0, this.eventsRing.length - OBSERVABILITY_MAX_EVENTS);
    }
  }

  recentMetrics(sinceMs?: number): HostMetricsSnapshot {
    return buildMetricsSnapshot('recent', this.recentRing, sinceMs);
  }

  events(options?: { limit?: number; kind?: string; sinceMs?: number }): HostRuntimeEvent[] {
    const rawLimit: number = typeof options?.limit === 'number' && Number.isFinite(options.limit)
      ? Math.trunc(options.limit) : OBSERVABILITY_DEFAULT_EVENTS_LIMIT;
    const limit: number = Math.min(Math.max(rawLimit, 1), OBSERVABILITY_MAX_EVENTS);
    const kindFilter: string | null = typeof options?.kind === 'string' && options.kind.trim().length > 0
      ? options.kind.trim() : null;
    if (kindFilter !== null && !WHITELISTED_EVENT_KINDS.includes(kindFilter as HostRuntimeEventKind)) {
      return [];
    }
    const sinceMs: number | null = typeof options?.sinceMs === 'number' && Number.isFinite(options.sinceMs)
      ? options.sinceMs : null;
    const matched: HostRuntimeEvent[] = this.eventsRing.filter((event: HostRuntimeEvent): boolean => {
      if (kindFilter !== null && event.kind !== kindFilter) return false;
      if (sinceMs !== null && event.ts < sinceMs) return false;
      return true;
    });
    const sliced: HostRuntimeEvent[] = matched.length > limit ? matched.slice(matched.length - limit) : matched;
    return sliced.map((e: HostRuntimeEvent): HostRuntimeEvent => ({
      ts: e.ts, kind: e.kind, target: e.target, outcome: e.outcome, code: e.code,
    }));
  }

  clear(): void {
    this.recentRing.length = 0;
    this.eventsRing.length = 0;
  }
}

export const sharedRuntimeObservability: RuntimeObservabilityStore = new RuntimeObservabilityStore();

export class RunExecutionObserver {
  private readonly entries: InternalExecutionEntry[] = [];
  private sequence: number = 0;
  private readonly globalStore: RuntimeObservabilityStore;

  constructor(globalStore: RuntimeObservabilityStore = sharedRuntimeObservability) {
    this.globalStore = globalStore;
  }

  recordExecution(input: RecordExecutionMetadataInput, extraTargetKeys: string[] = []): HostExecutionHistoryRecord {
    const seq: number = ++this.sequence;
    const targetKeys: string[] = extractTargetKeys(input.toolName, input.parsedArgs);
    for (const key of extraTargetKeys) {
      if (key.length > 0 && !targetKeys.includes(key)) targetKeys.push(key);
    }
    const verifierKind: InternalExecutionEntry['verifierKind'] = classifyVerifierKind(input.toolName);
    const isReadOnly: boolean = READ_ONLY_TOOLS.has(input.toolName) || !input.mutates;
    const initialVerificationStatus: HostVerificationStatus = isReadOnly ? 'not_applicable' : 'unverified';
    const record: HostExecutionHistoryRecord = {
      callId: input.callId,
      toolName: input.toolName,
      sequence: seq,
      status: input.status,
      durationMs: Math.max(0, Math.round(input.durationMs)),
      errorCode: sanitizeShortCode(input.errorCode),
      verificationStatus: initialVerificationStatus,
      verificationOf: null,
    };

    // Honest deterministic verification matching strictly within current_task.
    if (verifierKind !== 'none' && (input.status === 'succeeded' || input.status === 'failed')) {
      const targetEntry: InternalExecutionEntry | null = this.findVerificationTarget(
        input.toolName, verifierKind, targetKeys,
      );
      if (targetEntry !== null) {
        record.verificationOf = targetEntry.record.callId;
        targetEntry.record.verificationStatus = input.status === 'succeeded' ? 'verified' : 'verification_failed';
      }
    }

    const internal: InternalExecutionEntry = {
      ts: Math.trunc(input.ts ?? Date.now()),
      record,
      targetKeys,
      verifierKind,
      isUiMutating: UI_MUTATING_TOOLS.has(input.toolName),
    };
    this.entries.push(internal);
    if (this.entries.length > OBSERVABILITY_MAX_RECENT_CALLS) {
      this.entries.splice(0, this.entries.length - OBSERVABILITY_MAX_RECENT_CALLS);
    }
    this.globalStore.recordRecent(internal);
    return { ...record };
  }

  private findVerificationTarget(
    verifierToolName: string,
    verifierKind: InternalExecutionEntry['verifierKind'],
    verifierKeys: string[],
  ): InternalExecutionEntry | null {
    for (let i: number = this.entries.length - 1; i >= 0; i--) {
      const candidate: InternalExecutionEntry = this.entries[i];
      if (candidate.record.status !== 'succeeded') continue;
      if (verifierKind === 'file') {
        if (!MUTATING_FILE_TOOLS.has(candidate.record.toolName)) continue;
        const allowParent: boolean = verifierToolName === 'file_list' || verifierToolName === 'file_search';
        if (verifierKeys.some((vk: string): boolean =>
          candidate.targetKeys.some((ck: string): boolean => fileKeyMatches(vk, ck, allowParent)))) {
          return candidate;
        }
      } else if (verifierKind === 'plugin_test') {
        if (candidate.record.toolName !== 'plugin_import' && candidate.record.toolName !== 'plugin_validate') continue;
        if (verifierKeys.some((vk: string): boolean => candidate.targetKeys.includes(vk))) {
          return candidate;
        }
      } else if (verifierKind === 'plugins_list') {
        if (MUTATING_PLUGIN_TOOLS.has(candidate.record.toolName) && candidate.record.verificationStatus === 'unverified') {
          return candidate;
        }
      } else if (verifierKind === 'plugin_invoke') {
        if ((candidate.record.toolName === 'plugin_import' || candidate.record.toolName === 'plugin_enable')
          && verifierKeys.some((vk: string): boolean => candidate.targetKeys.includes(vk))) {
          return candidate;
        }
      } else if (verifierKind === 'ui_readback') {
        if (candidate.isUiMutating && candidate.record.verificationStatus === 'unverified') {
          return candidate;
        }
      }
    }
    return null;
  }

  executionHistory(options?: { scope?: string; limit?: number }): HostExecutionHistoryRecord[] {
    const rawLimit: number = typeof options?.limit === 'number' && Number.isFinite(options.limit)
      ? Math.trunc(options.limit) : OBSERVABILITY_DEFAULT_HISTORY_LIMIT;
    const limit: number = Math.min(Math.max(rawLimit, 1), OBSERVABILITY_MAX_HISTORY_LIMIT);
    const sliced: InternalExecutionEntry[] = this.entries.length > limit
      ? this.entries.slice(this.entries.length - limit) : this.entries;
    return sliced.map((entry: InternalExecutionEntry): HostExecutionHistoryRecord => ({
      callId: entry.record.callId,
      toolName: entry.record.toolName,
      sequence: entry.record.sequence,
      status: entry.record.status,
      durationMs: entry.record.durationMs,
      errorCode: entry.record.errorCode,
      verificationStatus: entry.record.verificationStatus,
      verificationOf: entry.record.verificationOf,
    }));
  }

  metrics(options?: { sinceMs?: number; scope?: string }): HostMetricsSnapshot {
    const scope: 'current_task' | 'recent' = options?.scope === 'current_task' ? 'current_task' : 'recent';
    if (scope === 'current_task') {
      return buildMetricsSnapshot('current_task', this.entries, options?.sinceMs);
    }
    return this.globalStore.recentMetrics(options?.sinceMs);
  }

  events(options?: { limit?: number; kind?: string; sinceMs?: number }): HostRuntimeEvent[] {
    return this.globalStore.events(options);
  }

  recordEvent(
    kind: HostRuntimeEventKind,
    target: string,
    outcome: string,
    code: string | null = null,
    ts: number = Date.now(),
  ): void {
    this.globalStore.recordEvent(kind, target, outcome, code, ts);
  }
}

export const buildHostPluginsSnapshot = (installed: ReadonlyArray<InstalledPlugin>): HostPluginSummary[] => {
  return installed
    .slice()
    .sort((a: InstalledPlugin, b: InstalledPlugin): number => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
    .map((entry: InstalledPlugin): HostPluginSummary => ({
      id: entry.id,
      name: entry.package?.manifest.name ?? entry.id,
      version: entry.package?.manifest.version ?? '',
      enabled: entry.enabled,
      tools: entry.package?.tools.map((t): string => t.toolId) ?? [],
      packageHash: entry.currentHash ?? '',
      errorCode: entry.errorCode,
    }));
};

export const buildHostCatalogSnapshot = (tools: ReadonlyArray<AgentTool>): HostCatalogEntry[] => {
  const seen: Set<string> = new Set();
  const entries: HostCatalogEntry[] = [];
  const sorted: AgentTool[] = tools.slice().sort((a: AgentTool, b: AgentTool): number =>
    a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
  for (const tool of sorted) {
    if (seen.has(tool.name)) continue;
    seen.add(tool.name);
    const schemaObj = tool.parameters();
    let parameters: JsonObject | null = null;
    let required: string[] = [];
    if (schemaObj !== null) {
      const serialized: JsonObject = {
        type: 'object',
        properties: JSON.parse(JSON.stringify(schemaObj.properties)) as JsonObject,
      };
      if (schemaObj.required !== null) {
        required = schemaObj.required.slice();
        serialized['required'] = required;
      }
      parameters = serialized;
    }
    const source: HostCatalogEntry['source'] = tool.mcpTarget !== undefined || tool.name.startsWith('mcp__')
      ? 'mcp'
      : (tool.pluginEnvelope !== undefined || tool.name.startsWith('plugin__'))
        ? 'plugin'
        : (tool.recipeEnvelope !== undefined || tool.name.startsWith('recipe__'))
          ? 'recipe'
          : 'builtin';
    entries.push({
      name: tool.name,
      description: tool.description,
      parameters,
      required,
      needsApproval: tool.needsApproval || source === 'mcp',
      source,
    });
  }
  return entries;
};
