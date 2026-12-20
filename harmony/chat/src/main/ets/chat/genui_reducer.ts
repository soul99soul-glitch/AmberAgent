// genui_reducer — Streaming & incremental JSONL normalizer/reducer + tool/persisted entrypoints
// 1:1 port of K/GenUiNativeReducer.kt (GenUiStreamReducer + GenUiNativeBridge) (amber-macos@63c4d354).
// Pure ArkTS, zero SDK deps.

import type { JsonObject, JsonValue } from './json.ts';
import { utf8ByteLength } from './miniapp/miniapp_models.ts';
import {
  GENUI_ALLOWED_LIVE_RUNTIMES,
  GENUI_DEFAULT_MAX_LIVE_CHARS,
  GENUI_MAX_LINE_BYTES,
  GENUI_MAX_LIVE_BYTES,
  GENUI_MAX_NATIVE_BYTES,
  GENUI_MAX_NODES,
  GENUI_MAX_PATCH_OPS,
  GENUI_MODE_LIVE,
  GENUI_MODE_NATIVE,
  GENUI_PROTOCOL_VERSION,
  GENUI_ROOT_NODE_ID,
  RENDER_LIVE_WIDGET_TOP_LEVEL_KEYS,
  RENDER_NATIVE_UI_TOP_LEVEL_KEYS,
  isValidGenUiIdentifier,
  parseGenUiSurfaceSnapshot,
  serializeGenUiSurfaceSnapshot,
  validateGenUiFormula,
} from './genui_contract.ts';
import type { GenUiSurfaceSnapshot, GenUiValidationDiagnostics } from './genui_contract.ts';
import { checkGenUiJsonSafety, validateAndAutoFixGenUi } from './genui_validator.ts';
import type { GenUiValidationOutcome } from './genui_validator.ts';
import { scanTopLevelFences } from './genui_fence.ts';
import type { ScannedTopLevelFence } from './genui_fence.ts';

export type GenUiSurfaceLifecycle = 'IDLE' | 'OPEN' | 'SEALED' | 'FALLBACK' | 'REBUILD_REQUIRED';

export interface GenUiReducerState {
  lifecycle: GenUiSurfaceLifecycle;
  snapshot: GenUiSurfaceSnapshot | null;
  fallbackText: string;
  nextExpectedSeq: number;
  isSealed: boolean;
  needsFullRebuild: boolean;
  diagnostics: GenUiValidationDiagnostics;
}

export interface GenUiStreamReducerOptions {
  surfaceId: string;
  sourceMessageId?: string;
  sourceToolCallId?: string | null;
  revision?: number;
  honorIncomingSeq?: boolean;
  maxLiveChars?: number;
  allowLiveMode?: boolean;
}

export interface GenUiSplitTextSegment {
  text: string;
  surfaceJson: string | null;
}

const isJsonObj = (v: JsonValue | undefined): v is JsonObject =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v);

const strOrNull = (v: JsonValue | undefined): string | null =>
  typeof v === 'string' ? v : null;

const intOrNull = (v: JsonValue | undefined): number | null =>
  typeof v === 'number' && Number.isFinite(v) && Math.trunc(v) === v ? v : null;

const numOrNull = (v: JsonValue | undefined): number | null =>
  typeof v === 'number' && Number.isFinite(v) ? v : null;

const invalidLayoutHints = (obj: JsonObject): string[] => {
  const codes: string[] = [];
  if ('initialHeight' in obj && intOrNull(obj['initialHeight']) === null) codes.push('defaulted_initialHeight');
  if ('aspectRatio' in obj && numOrNull(obj['aspectRatio']) === null) codes.push('defaulted_aspectRatio');
  return codes;
};

const withLayoutDiagnostics = (result: GenUiValidationOutcome, obj: JsonObject): GenUiValidationOutcome => {
  const codes = invalidLayoutHints(obj);
  result.diagnostics.codes.push(...codes);
  result.diagnostics.fixCount += codes.length;
  return result;
};

const cloneRecordObj = (src: Record<string, JsonObject>): Record<string, JsonObject> => {
  const out: Record<string, JsonObject> = {};
  for (const k of Object.keys(src)) out[k] = src[k];
  return out;
};

const cloneRecordVal = (src: Record<string, JsonValue>): Record<string, JsonValue> => {
  const out: Record<string, JsonValue> = {};
  for (const k of Object.keys(src)) out[k] = src[k];
  return out;
};

const stripSeqKey = (obj: JsonObject): string => {
  const withoutSeq: JsonObject = {};
  for (const k of Object.keys(obj)) {
    if (k !== 'seq') withoutSeq[k] = obj[k];
  }
  return JSON.stringify(withoutSeq);
};

export class GenUiStreamReducer {
  private readonly surfaceId: string;
  private readonly sourceMessageId: string;
  private readonly sourceToolCallId: string | null;
  private readonly revision: number;
  private readonly honorIncomingSeq: boolean;
  private readonly maxLiveChars: number;
  private readonly allowLiveMode: boolean;

  private rawAccumulatedText: string = '';
  private processedOffset: number = 0;
  private totalBytes: number = 0;

  private lifecycle: GenUiSurfaceLifecycle = 'IDLE';
  private nextSeq: number = 0;
  private acceptedBySeq: Map<number, string> = new Map<number, string>();

  private mode: string = GENUI_MODE_NATIVE;
  private fallback: string = '';
  private initialHeight: number | null = null;
  private aspectRatio: number | null = null;
  private nodes: Record<string, JsonObject> = {};
  private data: Record<string, JsonValue> = {};
  private computed: Record<string, JsonValue> = {};
  private live: Record<string, JsonValue> = {};
  private publishedSnapshot: GenUiSurfaceSnapshot | null = null;
  private diagnosticCodes: string[] = [];
  private fixCount: number = 0;

  constructor(opts: GenUiStreamReducerOptions) {
    this.surfaceId = opts.surfaceId;
    this.sourceMessageId = opts.sourceMessageId ?? '';
    this.sourceToolCallId = opts.sourceToolCallId ?? null;
    this.revision = opts.revision ?? 1;
    this.honorIncomingSeq = opts.honorIncomingSeq ?? false;
    this.maxLiveChars = opts.maxLiveChars ?? GENUI_DEFAULT_MAX_LIVE_CHARS;
    this.allowLiveMode = opts.allowLiveMode ?? true;
  }

  currentState(): GenUiReducerState {
    return {
      lifecycle: this.lifecycle,
      snapshot: this.publishedSnapshot,
      fallbackText: this.fallback.trim().length > 0 ? this.fallback : '界面暂不可用。',
      nextExpectedSeq: this.nextSeq,
      isSealed: this.lifecycle === 'SEALED',
      needsFullRebuild: this.lifecycle === 'REBUILD_REQUIRED',
      diagnostics: {
        codes: this.diagnosticCodes.slice(),
        byteCount: this.totalBytes,
        fixCount: this.fixCount,
        elapsedMs: 0,
        detail: null,
      },
    };
  }

  feedChunk(chunk: string): GenUiReducerState {
    if (chunk.length === 0) return this.currentState();
    return this.feedCumulativeText(this.rawAccumulatedText + chunk);
  }

  feedCumulativeText(cumulativeRaw: string): GenUiReducerState {
    const normalized: string = this.normalizeNewlinesAndBom(cumulativeRaw);
    if (normalized === this.rawAccumulatedText) {
      return this.currentState();
    }
    if (!normalized.startsWith(this.rawAccumulatedText)) {
      this.resetInternal();
      this.diagnosticCodes.push('prefix_rewrite_rebuild');
    }
    this.rawAccumulatedText = normalized;
    this.processAvailableCompleteLines();
    return this.currentState();
  }

  finish(succeeded: boolean): GenUiReducerState {
    if (!succeeded) {
      this.lifecycle = 'FALLBACK';
      this.publishedSnapshot = null;
      this.diagnosticCodes.push('stream_aborted_fallback');
      return this.currentState();
    }
    if (this.processedOffset < this.rawAccumulatedText.length && this.lifecycle !== 'REBUILD_REQUIRED') {
      const remainder: string = this.rawAccumulatedText.slice(this.processedOffset);
      this.processedOffset = this.rawAccumulatedText.length;
      this.applyLine(remainder, false);
    }
    if (this.lifecycle !== 'SEALED' || this.publishedSnapshot === null) {
      this.lifecycle = 'FALLBACK';
      this.publishedSnapshot = null;
      this.diagnosticCodes.push('unsealed_stream_fallback');
    }
    return this.currentState();
  }

  rebuildFromFullText(fullText: string, succeeded: boolean = true): GenUiReducerState {
    this.resetInternal();
    this.feedCumulativeText(fullText);
    return this.finish(succeeded);
  }

  applyNormalizedLine(line: string): GenUiReducerState {
    const cleaned: string = this.normalizeNewlinesAndBom(line).replace(/\n+$/, '');
    if (cleaned.trim().length > 0) {
      this.applyLine(cleaned, false);
    }
    return this.currentState();
  }

  private resetInternal(): void {
    this.rawAccumulatedText = '';
    this.processedOffset = 0;
    this.totalBytes = 0;
    this.lifecycle = 'IDLE';
    this.nextSeq = 0;
    this.acceptedBySeq.clear();
    this.mode = GENUI_MODE_NATIVE;
    this.fallback = '';
    this.initialHeight = null;
    this.aspectRatio = null;
    this.nodes = {};
    this.data = {};
    this.computed = {};
    this.live = {};
    this.publishedSnapshot = null;
    this.diagnosticCodes = [];
    this.fixCount = 0;
  }

  private normalizeNewlinesAndBom(input: string): string {
    let text: string = input;
    if (text.startsWith('\uFEFF')) {
      text = text.slice(1);
    }
    return text.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  }

  private processAvailableCompleteLines(): void {
    while (this.processedOffset < this.rawAccumulatedText.length) {
      const newlineIdx: number = this.rawAccumulatedText.indexOf('\n', this.processedOffset);
      if (newlineIdx < 0) break;
      const line: string = this.rawAccumulatedText.slice(this.processedOffset, newlineIdx);
      this.processedOffset = newlineIdx + 1;
      this.applyLine(line, true);
    }
  }

  private requireRebuild(code: string): void {
    this.lifecycle = 'REBUILD_REQUIRED';
    this.diagnosticCodes.push(code);
  }

  private applyLine(rawLine: string, hasNewline: boolean): void {
    if (this.lifecycle === 'REBUILD_REQUIRED') return;
    const lineBytes: number = utf8ByteLength(rawLine);
    const lineLimit: number = this.mode === GENUI_MODE_LIVE ? GENUI_MAX_LIVE_BYTES : GENUI_MAX_LINE_BYTES;
    const totalLimit: number = this.mode === GENUI_MODE_LIVE ? GENUI_MAX_LIVE_BYTES : GENUI_MAX_NATIVE_BYTES;
    if (lineBytes > lineLimit) {
      this.requireRebuild('line_bytes_exceeded');
      return;
    }
    this.totalBytes += lineBytes + (hasNewline ? 1 : 0);
    if (this.totalBytes > totalLimit) {
      this.requireRebuild('total_bytes_exceeded');
      return;
    }
    const line: string = rawLine.trim();
    if (line.length === 0) return;

    const scanErr: string | null = checkGenUiJsonSafety(line);
    if (scanErr !== null) {
      if (scanErr === 'duplicate_json_key' || scanErr === 'forbidden_prototype_key') {
        this.diagnosticCodes.push(scanErr);
      } else {
        this.requireRebuild(scanErr);
      }
      return;
    }

    let parsed: JsonValue;
    try {
      parsed = JSON.parse(line) as JsonValue;
    } catch (_err) {
      this.requireRebuild('invalid_json_object');
      return;
    }
    if (!isJsonObj(parsed)) {
      this.requireRebuild('invalid_json_object');
      return;
    }
    const obj: JsonObject = parsed;

    let effectiveSeq: number;
    const canonicalBody: string = stripSeqKey(obj);
    if (this.honorIncomingSeq) {
      const incomingSeq: number | null = intOrNull(obj['seq']);
      if (incomingSeq === null) {
        this.requireRebuild('invalid_seq');
        return;
      }
      const previous: string | undefined = this.acceptedBySeq.get(incomingSeq);
      if (previous !== undefined) {
        if (previous === canonicalBody) {
          this.diagnosticCodes.push('ignored_duplicate_seq');
          return;
        }
        this.requireRebuild('seq_conflict_rebuild_required');
        return;
      }
      if (incomingSeq !== this.nextSeq) {
        this.requireRebuild('seq_gap_rebuild_required');
        return;
      }
      effectiveSeq = incomingSeq;
    } else {
      effectiveSeq = this.nextSeq;
    }

    if (this.lifecycle === 'SEALED') {
      this.diagnosticCodes.push('patch_after_seal_rejected');
      return;
    }

    const op: string | null = strOrNull(obj['op']);
    if (op === null) {
      this.diagnosticCodes.push('missing_op');
      return;
    }

    if (op === 'open') {
      if (this.lifecycle !== 'IDLE') {
        this.diagnosticCodes.push('duplicate_open_rejected');
        return;
      }
      const version: number | null = intOrNull(obj['v']);
      if (version !== GENUI_PROTOCOL_VERSION) {
        this.diagnosticCodes.push('unsupported_version');
        return;
      }
      const openMode: string | null = strOrNull(obj['mode']);
      const supported: boolean = openMode === GENUI_MODE_NATIVE ||
        (openMode === GENUI_MODE_LIVE && this.allowLiveMode);
      if (!supported || openMode === null) {
        this.diagnosticCodes.push(openMode === GENUI_MODE_LIVE ? 'live_mode_disabled' : 'unsupported_mode');
        return;
      }
      const openFallback: string = (strOrNull(obj['fallback']) ?? '').trim();
      if (openFallback.length === 0) {
        this.diagnosticCodes.push('missing_fallback');
        return;
      }
      const rootOverride: string | null = strOrNull(obj['root']);
      if (rootOverride !== null && rootOverride !== GENUI_ROOT_NODE_ID) {
        this.diagnosticCodes.push('invalid_root_id');
        return;
      }
      this.mode = openMode;
      this.fallback = openFallback;
      const hints = invalidLayoutHints(obj);
      this.diagnosticCodes.push(...hints);
      this.fixCount += hints.length;
      this.initialHeight = intOrNull(obj['initialHeight']);
      this.aspectRatio = numOrNull(obj['aspectRatio']);
      this.nodes = {};
      this.data = {};
      this.computed = {};
      this.live = {};
      this.lifecycle = 'OPEN';
      this.acceptedBySeq.set(effectiveSeq, canonicalBody);
      this.nextSeq = effectiveSeq + 1;
      this.publishedSnapshot = this.buildWorkingSnapshot(
        this.nodes,
        this.data,
        this.computed,
        this.mode === GENUI_MODE_LIVE ? {} : null,
      );
      return;
    }

    if (op === 'patch') {
      if (this.lifecycle !== 'OPEN') {
        this.diagnosticCodes.push('patch_before_open_rejected');
        return;
      }
      const opsArray: JsonValue | undefined = obj['ops'];
      if (!Array.isArray(opsArray)) {
        this.diagnosticCodes.push('missing_patch_ops');
        return;
      }
      if (opsArray.length === 0 || opsArray.length > GENUI_MAX_PATCH_OPS) {
        this.diagnosticCodes.push('patch_ops_limit_violated');
        return;
      }
      if (this.mode === GENUI_MODE_LIVE) {
        const draftLive: Record<string, JsonValue> = cloneRecordVal(this.live);
        for (const opEl of opsArray) {
          if (!isJsonObj(opEl)) {
            this.diagnosticCodes.push('invalid_patch_entry');
            return;
          }
          const patchErr: string | null = this.applyLivePatchOp(opEl, draftLive);
          if (patchErr !== null) {
            this.diagnosticCodes.push(patchErr);
            return;
          }
        }
        this.live = draftLive;
        this.publishedSnapshot = this.buildWorkingSnapshot({}, {}, {}, {});
        this.acceptedBySeq.set(effectiveSeq, canonicalBody);
        this.nextSeq = effectiveSeq + 1;
        return;
      }

      const draftNodes: Record<string, JsonObject> = cloneRecordObj(this.nodes);
      const draftData: Record<string, JsonValue> = cloneRecordVal(this.data);
      const draftComputed: Record<string, JsonValue> = cloneRecordVal(this.computed);

      for (const opEl of opsArray) {
        if (!isJsonObj(opEl)) {
          this.diagnosticCodes.push('invalid_patch_entry');
          return;
        }
        const patchErr: string | null = this.applySinglePatchOp(opEl, draftNodes, draftData, draftComputed);
        if (patchErr !== null) {
          this.diagnosticCodes.push(patchErr);
          return;
        }
      }

      const candidate: GenUiSurfaceSnapshot = this.buildWorkingSnapshot(draftNodes, draftData, draftComputed, null);
      const validation: GenUiValidationOutcome = validateAndAutoFixGenUi(
        candidate, false, this.totalBytes, this.maxLiveChars,
      );
      if (!validation.valid || validation.snapshot === null) {
        for (const c of validation.diagnostics.codes) this.diagnosticCodes.push(c);
        return;
      }
      // Retain unresolved references and expressions until their targets arrive.
      this.nodes = draftNodes;
      this.data = draftData;
      this.computed = draftComputed;
      this.publishedSnapshot = validation.snapshot;
      this.fixCount += validation.diagnostics.fixCount;
      this.acceptedBySeq.set(effectiveSeq, canonicalBody);
      this.nextSeq = effectiveSeq + 1;
      return;
    }

    if (op === 'seal') {
      if (this.lifecycle !== 'OPEN') {
        this.diagnosticCodes.push('seal_before_open_rejected');
        return;
      }
      const candidate: GenUiSurfaceSnapshot = this.buildWorkingSnapshot(
        this.nodes,
        this.data,
        this.computed,
        this.mode === GENUI_MODE_LIVE ? this.live : null,
      );
      const validation: GenUiValidationOutcome = validateAndAutoFixGenUi(
        candidate, true, this.totalBytes, this.maxLiveChars,
      );
      this.acceptedBySeq.set(effectiveSeq, canonicalBody);
      this.nextSeq = effectiveSeq + 1;
      this.fixCount += validation.diagnostics.fixCount;
      for (const c of validation.diagnostics.codes) this.diagnosticCodes.push(c);
      if (validation.valid && validation.snapshot !== null) {
        this.nodes = cloneRecordObj(validation.snapshot.nodes);
        this.data = cloneRecordVal(validation.snapshot.data);
        this.computed = cloneRecordVal(validation.snapshot.computed);
        this.live = validation.snapshot.live !== undefined && validation.snapshot.live !== null
          ? cloneRecordVal(validation.snapshot.live) : {};
        this.publishedSnapshot = validation.snapshot;
        this.lifecycle = 'SEALED';
      } else {
        this.publishedSnapshot = null;
        this.lifecycle = 'FALLBACK';
      }
      return;
    }

    this.diagnosticCodes.push('unknown_op');
  }

  private applySinglePatchOp(
    patchObj: JsonObject,
    draftNodes: Record<string, JsonObject>,
    draftData: Record<string, JsonValue>,
    draftComputed: Record<string, JsonValue>,
  ): string | null {
    const op: string | null = strOrNull(patchObj['op']);
    if (op !== 'add' && op !== 'replace' && op !== 'remove') return 'invalid_patch_op';
    const path: string | null = strOrNull(patchObj['path']);
    if (path === null) return 'missing_patch_path';
    const segments: string[] = path.split('/');
    if (segments.length !== 3 || segments[0].length !== 0) return 'invalid_patch_path_depth';
    const bucket: string = segments[1];
    const key: string = segments[2];
    if (!isValidGenUiIdentifier(key)) return 'invalid_patch_key';
    const value: JsonValue | undefined = patchObj['value'];
    if (op !== 'remove' && value === undefined) return 'missing_patch_value';

    if (bucket === 'nodes') {
      if (op === 'add') {
        if (key in draftNodes) return 'duplicate_node_id';
        if (!isJsonObj(value)) return 'node_value_must_be_object';
        if (Object.keys(draftNodes).length >= GENUI_MAX_NODES) return 'max_nodes_exceeded';
        draftNodes[key] = value;
        return null;
      }
      if (op === 'replace') {
        const existing: JsonObject | undefined = draftNodes[key];
        if (existing === undefined) return 'replace_missing_node';
        if (!isJsonObj(value)) return 'node_value_must_be_object';
        if (strOrNull(existing['type']) !== strOrNull(value['type'])) return 'node_type_swap_forbidden';
        draftNodes[key] = value;
        return null;
      }
      if (!(key in draftNodes)) return 'remove_missing_node';
      if (key === GENUI_ROOT_NODE_ID) return 'cannot_remove_root';
      delete draftNodes[key];
      return null;
    }

    if (bucket === 'data') {
      if (op === 'add') {
        draftData[key] = value as JsonValue;
        return null;
      }
      if (op === 'replace') {
        if (!(key in draftData)) return 'replace_missing_data';
        draftData[key] = value as JsonValue;
        return null;
      }
      if (!(key in draftData)) return 'remove_missing_data';
      delete draftData[key];
      return null;
    }

    if (bucket === 'computed') {
      if (op === 'add') {
        const err: string | null = validateGenUiFormula(value as JsonValue);
        if (err !== null) return err;
        draftComputed[key] = value as JsonValue;
        return null;
      }
      if (op === 'replace') {
        if (!(key in draftComputed)) return 'replace_missing_computed';
        const err: string | null = validateGenUiFormula(value as JsonValue);
        if (err !== null) return err;
        draftComputed[key] = value as JsonValue;
        return null;
      }
      if (!(key in draftComputed)) return 'remove_missing_computed';
      delete draftComputed[key];
      return null;
    }

    return 'invalid_patch_bucket';
  }

  private applyLivePatchOp(
    patchObj: JsonObject,
    draftLive: Record<string, JsonValue>,
  ): string | null {
    const op: string | null = strOrNull(patchObj['op']);
    if (op !== 'add') return 'live_patch_only_allows_add';
    const path: string | null = strOrNull(patchObj['path']);
    if (path === null) return 'missing_patch_path';
    const value: JsonValue | undefined = patchObj['value'];
    if (value === undefined) return 'missing_patch_value';
    if (path === '/live/html') {
      if ('html' in draftLive) return 'duplicate_live_html';
      if (typeof value !== 'string') return 'live_html_must_be_string';
      if (value.trim().length === 0) return 'missing_live_html';
      draftLive['html'] = value;
      return null;
    }
    if (path === '/live/runtime') {
      if ('runtime' in draftLive) return 'duplicate_live_runtime';
      if (!Array.isArray(value)) return 'live_runtime_must_be_array';
      for (const el of value) {
        if (typeof el !== 'string') return 'invalid_live_runtime_item';
        const rt: string = el.trim().toLowerCase();
        if (!GENUI_ALLOWED_LIVE_RUNTIMES.has(rt)) return 'unsupported_live_runtime';
      }
      draftLive['runtime'] = value;
      return null;
    }
    return 'invalid_live_patch_path';
  }

  private buildWorkingSnapshot(
    currentNodes: Record<string, JsonObject>,
    currentData: Record<string, JsonValue>,
    currentComputed: Record<string, JsonValue>,
    currentLive: Record<string, JsonValue> | null,
  ): GenUiSurfaceSnapshot {
    return {
      v: GENUI_PROTOCOL_VERSION,
      surfaceId: this.surfaceId,
      mode: this.mode,
      revision: this.revision,
      sourceMessageId: this.sourceMessageId,
      sourceToolCallId: this.sourceToolCallId,
      fallback: this.fallback,
      initialHeight: this.initialHeight,
      aspectRatio: this.aspectRatio,
      root: GENUI_ROOT_NODE_ID,
      nodes: cloneRecordObj(currentNodes),
      data: cloneRecordVal(currentData),
      computed: cloneRecordVal(currentComputed),
      live: currentLive !== null ? cloneRecordVal(currentLive) : null,
    };
  }
}

// ===== Tool & Persistence Normalization Helpers =====

export const fromRenderNativeToolInput = (
  toolInputJson: string,
  surfaceId: string,
  sourceMessageId: string = '',
  sourceToolCallId: string | null = null,
  revision: number = 1,
  sealed: boolean = true,
): GenUiValidationOutcome => {
  const raw: string = toolInputJson.trim();
  const byteCount: number = utf8ByteLength(raw);
  if (byteCount > GENUI_MAX_NATIVE_BYTES) {
    return {
      snapshot: null,
      fallbackText: '界面数据超出限制。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['total_bytes_exceeded'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const scanErr: string | null = checkGenUiJsonSafety(raw);
  if (scanErr !== null) {
    return {
      snapshot: null,
      fallbackText: '界面数据格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: [scanErr], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  let parsed: JsonValue;
  try {
    parsed = JSON.parse(raw) as JsonValue;
  } catch (_err) {
    return {
      snapshot: null,
      fallbackText: '界面数据格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_tool_json'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  if (!isJsonObj(parsed)) {
    return {
      snapshot: null,
      fallbackText: '界面数据格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_tool_json'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const obj: JsonObject = parsed;
  const fallback: string = (strOrNull(obj['fallback']) ?? '').trim();
  const safeFallback: string = fallback.length > 0 ? fallback : '界面暂不可用。';
  const nodesVal: JsonValue | undefined = obj['nodes'];
  const dataVal: JsonValue | undefined = !sealed && !('data' in obj) ? {} : obj['data'];
  const computedVal: JsonValue | undefined = obj['computed'];
  const initialHeight: number | null = intOrNull(obj['initialHeight']);
  const aspectRatio: number | null = numOrNull(obj['aspectRatio']);

  let hasUnknownTopKey: boolean = false;
  for (const k of Object.keys(obj)) {
    if (!RENDER_NATIVE_UI_TOP_LEVEL_KEYS.has(k)) {
      hasUnknownTopKey = true;
      break;
    }
  }
  if (
    (sealed && fallback.length === 0) ||
    !Array.isArray(nodesVal) || nodesVal.length > GENUI_MAX_NODES ||
    !isJsonObj(dataVal) ||
    hasUnknownTopKey ||
    ('computed' in obj && !isJsonObj(computedVal))
  ) {
    return {
      snapshot: null,
      fallbackText: safeFallback,
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_tool_fields'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }

  const nodesMap: Record<string, JsonObject> = {};
  let pruned = 0;
  for (const el of nodesVal) {
    const nodeId = isJsonObj(el) ? strOrNull(el['id']) : null;
    if (!isJsonObj(el) || !nodeId || !isValidGenUiIdentifier(nodeId)) {
      pruned++;
      continue;
    }
    if (nodeId in nodesMap) {
      return {
        snapshot: null,
        fallbackText: safeFallback,
        valid: false,
        degradedToFallback: true,
        diagnostics: { codes: ['duplicate_or_invalid_node_id'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
      };
    }
    const stripped: JsonObject = {};
    for (const k of Object.keys(el)) {
      if (k !== 'id') stripped[k] = el[k];
    }
    nodesMap[nodeId] = stripped;
  }

  const snapshot: GenUiSurfaceSnapshot = {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_NATIVE,
    revision,
    sourceMessageId,
    sourceToolCallId,
    fallback: safeFallback,
    initialHeight,
    aspectRatio,
    root: GENUI_ROOT_NODE_ID,
    nodes: nodesMap,
    data: cloneRecordVal(dataVal),
    computed: isJsonObj(computedVal) ? cloneRecordVal(computedVal) : {},
    live: null,
  };
  const result = validateAndAutoFixGenUi(snapshot, sealed, byteCount);
  if (pruned) {
    result.diagnostics.codes.push('pruned_invalid_node');
    result.diagnostics.fixCount += pruned;
  }
  return withLayoutDiagnostics(result, obj);
};

export const fromRenderLiveToolInput = (
  toolInputJson: string,
  surfaceId: string,
  sourceMessageId: string = '',
  sourceToolCallId: string | null = null,
  revision: number = 1,
  maxLiveChars: number = GENUI_DEFAULT_MAX_LIVE_CHARS,
): GenUiValidationOutcome => {
  const raw: string = toolInputJson.trim();
  const byteCount: number = utf8ByteLength(raw);
  if (byteCount > GENUI_MAX_LIVE_BYTES) {
    return {
      snapshot: null,
      fallbackText: '实时交互页面超出 64 KiB 限制。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['live_total_bytes_exceeded'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const scanErr: string | null = checkGenUiJsonSafety(raw);
  if (scanErr !== null) {
    return {
      snapshot: null,
      fallbackText: '实时交互页面格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: [scanErr], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  let parsed: JsonValue;
  try {
    parsed = JSON.parse(raw) as JsonValue;
  } catch (_err) {
    return {
      snapshot: null,
      fallbackText: '实时交互页面格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_tool_json'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  if (!isJsonObj(parsed)) {
    return {
      snapshot: null,
      fallbackText: '实时交互页面格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_tool_json'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const obj: JsonObject = parsed;
  const fallback: string = (strOrNull(obj['fallback']) ?? '').trim();
  const safeFallback: string = fallback.length > 0 ? fallback : '实时交互页面暂不可用。';
  const html: string = (strOrNull(obj['html']) ?? '').trim();
  const runtimeVal: JsonValue | undefined = obj['runtime'];
  const initialHeight: number | null = intOrNull(obj['initialHeight']);
  const aspectRatio: number | null = numOrNull(obj['aspectRatio']);

  let hasUnknownTopKey: boolean = false;
  for (const k of Object.keys(obj)) {
    if (!RENDER_LIVE_WIDGET_TOP_LEVEL_KEYS.has(k)) {
      hasUnknownTopKey = true;
      break;
    }
  }
  if (
    fallback.length === 0 ||
    html.length === 0 ||
    hasUnknownTopKey ||
    ('runtime' in obj && !Array.isArray(runtimeVal))
  ) {
    return {
      snapshot: null,
      fallbackText: safeFallback,
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_live_tool_fields'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const liveObj: JsonObject = { html };
  if (Array.isArray(runtimeVal)) {
    liveObj['runtime'] = runtimeVal;
  }
  const snapshot: GenUiSurfaceSnapshot = {
    v: GENUI_PROTOCOL_VERSION,
    surfaceId,
    mode: GENUI_MODE_LIVE,
    revision,
    sourceMessageId,
    sourceToolCallId,
    fallback,
    initialHeight,
    aspectRatio,
    root: GENUI_ROOT_NODE_ID,
    nodes: {},
    data: {},
    computed: {},
    live: liveObj,
  };
  return withLayoutDiagnostics(validateAndAutoFixGenUi(snapshot, true, byteCount, maxLiveChars), obj);
};

export const validatePersistedGenUiSurface = (
  surfaceJson: string,
  maxLiveChars: number = GENUI_DEFAULT_MAX_LIVE_CHARS,
  preview: boolean = false,
): GenUiValidationOutcome => {
  const byteCount: number = utf8ByteLength(surfaceJson);
  if (byteCount > GENUI_MAX_NATIVE_BYTES) {
    return {
      snapshot: null,
      fallbackText: '界面数据超出限制。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['total_bytes_exceeded'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const scanErr: string | null = checkGenUiJsonSafety(surfaceJson);
  if (scanErr !== null) {
    return {
      snapshot: null,
      fallbackText: '界面数据格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: [scanErr], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  const parsed: GenUiSurfaceSnapshot | null = parseGenUiSurfaceSnapshot(surfaceJson);
  if (parsed === null) {
    return {
      snapshot: null,
      fallbackText: '界面数据格式无效。',
      valid: false,
      degradedToFallback: true,
      diagnostics: { codes: ['invalid_surface_json'], byteCount, fixCount: 0, elapsedMs: 0, detail: null },
    };
  }
  return validateAndAutoFixGenUi(parsed, !preview, byteCount, maxLiveChars, true);
};

/**
 * Splits assistant Markdown containing top-level `genui` fences into ordered persistence segments:
 * beforeText, Text(fallback, surfaceJson), afterText.
 */
export const splitTopLevelGenUiFences = (
  markdown: string,
  surfaceIdPrefix: string,
  sourceMessageId: string,
  succeeded: boolean = true,
  maxLiveChars: number = GENUI_DEFAULT_MAX_LIVE_CHARS,
  allowLiveMode: boolean = true,
): GenUiSplitTextSegment[] => {
  if (!markdown.includes('genui')) {
    return [{ text: markdown, surfaceJson: null }];
  }
  const fences: ScannedTopLevelFence[] = scanTopLevelFences(markdown);
  const out: GenUiSplitTextSegment[] = [];
  let textStart: number = 0;
  let fenceIndex: number = 0;

  const pushProse = (slice: string): void => {
    const trimmed: string = slice.replace(/^\n+|\n+$/g, '');
    if (trimmed.length > 0) {
      out.push({ text: trimmed, surfaceJson: null });
    }
  };

  for (const fence of fences) {
    if (fence.genUITag !== 'genui') continue;
    pushProse(markdown.slice(textStart, fence.fenceStart));
    fenceIndex++;
    const body: string = markdown.slice(fence.bodyStart, fence.bodyEnd);
    const reducer = new GenUiStreamReducer({
      surfaceId: `${surfaceIdPrefix}_${fenceIndex}`,
      sourceMessageId,
      revision: 1,
      maxLiveChars,
      allowLiveMode,
    });
    reducer.feedCumulativeText(body);
    const state: GenUiReducerState = reducer.finish(succeeded && fence.closed);
    if (succeeded && fence.closed && state.isSealed && state.snapshot !== null) {
      const surfaceJson: string = serializeGenUiSurfaceSnapshot(state.snapshot);
      out.push({
        text: state.snapshot.fallback,
        surfaceJson: utf8ByteLength(surfaceJson) <= GENUI_MAX_NATIVE_BYTES ? surfaceJson : null,
      });
    } else {
      out.push({ text: state.fallbackText, surfaceJson: null });
    }
    textStart = fence.fenceEnd;
  }

  if (fenceIndex === 0) {
    return [{ text: markdown, surfaceJson: null }];
  }
  pushProse(markdown.slice(textStart));
  return out.length === 0 ? [{ text: markdown, surfaceJson: null }] : out;
};
