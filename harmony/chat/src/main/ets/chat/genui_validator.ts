// genui_validator — Strict JSON safety scanner & deterministic validator/auto-fixer
// 1:1 port of K/GenUiNativeReducer.kt (GenUiJsonSafetyScanner + GenUiValidator) (amber-macos@63c4d354).
// Pure ArkTS, zero SDK deps.

import { compileGenUiExpression } from './genui_expression.ts';
import type { JsonObject, JsonValue } from './json.ts';
import { utf8ByteLength } from './miniapp/miniapp_models.ts';
import {
  GENUI_TONES, GENUI_EMPHASES, GENUI_VARIANTS, GENUI_ICONS,
  GENUI_ALLOWED_ACTIONS,
  GENUI_ALLOWED_CHART_KINDS,
  GENUI_ALLOWED_LIVE_RUNTIMES,
  GENUI_DEFAULT_MAX_LIVE_CHARS,
  GENUI_FORBIDDEN_KEYS,
  GENUI_MAX_DEPTH,
  GENUI_MAX_LIVE_BYTES,
  GENUI_MAX_NODES,
  GENUI_MODE_LIVE,
  GENUI_MODE_NATIVE,
  GENUI_PROTOCOL_VERSION,
  GENUI_ROOT_NODE_ID,
  genUiPrimitiveFromWireName,
  hasGenUiFormulaCycle,
  isValidGenUiIdentifier,
  validateGenUiFormula,
} from './genui_contract.ts';
import type {
  GenUiBindDirection,
  GenUiPrimitiveSpec,
  GenUiSurfaceSnapshot,
  GenUiValidationDiagnostics,
} from './genui_contract.ts';

export interface GenUiValidationOutcome {
  snapshot: GenUiSurfaceSnapshot | null;
  fallbackText: string;
  valid: boolean;
  degradedToFallback: boolean;
  diagnostics: GenUiValidationDiagnostics;
}

export const GENUI_MAX_JSON_NESTING: number = 24;

/**
 * Strict JSON duplicate-key, forbidden prototype key, and nesting scanner.
 * Runs BEFORE JSON.parse so duplicate keys, prototype pollution keys, or nesting > 24 are rejected.
 */
export const checkGenUiJsonSafety = (raw: string): string | null => {
  let i: number = 0;
  const n: number = raw.length;
  let unsafeKeyError: string | null = null;

  const skipWs = (): void => {
    while (i < n) {
      const c: string = raw.charAt(i);
      if (c === ' ' || c === '\t' || c === '\n' || c === '\r') i++;
      else break;
    }
  };

  const readString = (): string | null => {
    if (i >= n || raw.charAt(i) !== '"') return null;
    i++;
    let out: string = '';
    while (i < n) {
      const c: string = raw.charAt(i++);
      if (c === '"') return out;
      if (c === '\\') {
        if (i >= n) return null;
        const esc: string = raw.charAt(i++);
        if (esc === '"' || esc === '\\' || esc === '/') out += esc;
        else if (esc === 'b') out += '\b';
        else if (esc === 'f') out += '\f';
        else if (esc === 'n') out += '\n';
        else if (esc === 'r') out += '\r';
        else if (esc === 't') out += '\t';
        else if (esc === 'u') {
          if (i + 4 > n) return null;
          const hex: string = raw.slice(i, i + 4);
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) return null;
          out += String.fromCharCode(parseInt(hex, 16));
          i += 4;
        } else {
          return null;
        }
      } else if (c.charCodeAt(0) < 0x20) {
        return null;
      } else {
        out += c;
      }
    }
    return null;
  };

  const parseValue = (depth: number): string | null => {
    if (depth > GENUI_MAX_JSON_NESTING) return 'json_nesting_exceeded';
    skipWs();
    if (i >= n) return 'json_unexpected_eof';
    const ch: string = raw.charAt(i);
    if (ch === '{') {
      i++;
      skipWs();
      const seenKeys = new Set<string>();
      if (i < n && raw.charAt(i) === '}') {
        i++;
        return null;
      }
      while (true) {
        skipWs();
        const key: string | null = readString();
        if (key === null) return 'json_invalid_key';
        if (GENUI_FORBIDDEN_KEYS.has(key) && unsafeKeyError === null) {
          unsafeKeyError = 'forbidden_prototype_key';
        }
        if (seenKeys.has(key) && unsafeKeyError === null) {
          unsafeKeyError = 'duplicate_json_key';
        }
        seenKeys.add(key);
        skipWs();
        if (i >= n || raw.charAt(i) !== ':') return 'json_expected_colon';
        i++;
        const err: string | null = parseValue(depth + 1);
        if (err !== null) return err;
        skipWs();
        if (i >= n) return 'json_unexpected_eof';
        const sep: string = raw.charAt(i);
        if (sep === ',') {
          i++;
        } else if (sep === '}') {
          i++;
          return null;
        } else {
          return 'json_expected_comma_or_brace';
        }
      }
    }
    if (ch === '[') {
      i++;
      skipWs();
      if (i < n && raw.charAt(i) === ']') {
        i++;
        return null;
      }
      while (true) {
        const err: string | null = parseValue(depth + 1);
        if (err !== null) return err;
        skipWs();
        if (i >= n) return 'json_unexpected_eof';
        const sep: string = raw.charAt(i);
        if (sep === ',') {
          i++;
        } else if (sep === ']') {
          i++;
          return null;
        } else {
          return 'json_expected_comma_or_bracket';
        }
      }
    }
    if (ch === '"') {
      return readString() !== null ? null : 'json_invalid_string';
    }
    if (ch === 't') {
      if (raw.startsWith('true', i)) { i += 4; return null; }
      return 'json_invalid_literal';
    }
    if (ch === 'f') {
      if (raw.startsWith('false', i)) { i += 5; return null; }
      return 'json_invalid_literal';
    }
    if (ch === 'n') {
      if (raw.startsWith('null', i)) { i += 4; return null; }
      return 'json_invalid_literal';
    }
    if (ch === '-' || (ch >= '0' && ch <= '9')) {
      const start: number = i;
      if (raw.charAt(i) === '-') i++;
      if (i >= n || raw.charAt(i) < '0' || raw.charAt(i) > '9') return 'json_invalid_number';
      if (raw.charAt(i) === '0') {
        i++;
      } else {
        while (i < n && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') i++;
      }
      if (i < n && raw.charAt(i) === '.') {
        i++;
        if (i >= n || raw.charAt(i) < '0' || raw.charAt(i) > '9') return 'json_invalid_number';
        while (i < n && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') i++;
      }
      if (i < n && (raw.charAt(i) === 'e' || raw.charAt(i) === 'E')) {
        i++;
        if (i < n && (raw.charAt(i) === '+' || raw.charAt(i) === '-')) i++;
        if (i >= n || raw.charAt(i) < '0' || raw.charAt(i) > '9') return 'json_invalid_number';
        while (i < n && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') i++;
      }
      const token: string = raw.slice(start, i);
      const d: number = Number(token);
      return Number.isFinite(d) ? null : 'json_non_finite_number';
    }
    return 'json_unexpected_token';
  };

  const err: string | null = parseValue(0);
  if (err !== null) return err;
  skipWs();
  return i === n ? unsafeKeyError : 'json_trailing_content';
};

// ===== GenUiValidator =====

const FORBIDDEN_PERMISSION_FIELDS: ReadonlySet<string> = new Set<string>([
  'permission', 'permissions', 'privilege', 'privileges',
  'script', 'eval', 'javascript', 'autoExecute', 'bypassApproval',
]);

interface LivePatternRule {
  regex: RegExp;
  code: string;
}

const LIVE_FORBIDDEN_PATTERNS: ReadonlyArray<LivePatternRule> = [
  { regex: /\bsendBeacon\b|@import\b/i, code: 'live_forbidden_network' },
  { regex: /file:\/\//i, code: 'live_forbidden_file_scheme' },
  { regex: /content:\/\//i, code: 'live_forbidden_content_scheme' },
  { regex: /intent:\/\//i, code: 'live_forbidden_intent_scheme' },
  { regex: /amber-full-html-resource:\/\//i, code: 'live_forbidden_remote_proxy' },
  { regex: /\bwindow\.open\s*\(/i, code: 'live_forbidden_popup' },
  { regex: /\btarget\s*=\s*["']_blank["']/i, code: 'live_forbidden_new_window' },
  { regex: /<a\b[^>]*\bdownload(?:\s|=|>)/i, code: 'live_forbidden_download' },
  { regex: /<iframe\b|<object\b|<embed\b|<base\b/i, code: 'live_forbidden_embed_or_base' },
  { regex: /<form\b|<input\b[^>]*\btype\s*=\s*["']file["']/i, code: 'live_forbidden_form' },
  { regex: /<meta\b[^>]*http-equiv\s*=\s*["']?refresh\b/i, code: 'live_forbidden_meta_refresh' },
  { regex: /\bfetch\s*\(/i, code: 'live_forbidden_fetch' },
  { regex: /\bXMLHttpRequest\b/i, code: 'live_forbidden_xhr' },
  { regex: /\bWebSocket\s*\(/i, code: 'live_forbidden_websocket' },
  { regex: /\bEventSource\s*\(/i, code: 'live_forbidden_eventsource' },
  { regex: /\bnavigator\.serviceWorker\b/i, code: 'live_forbidden_service_worker' },
  { regex: /\bnavigator\.geolocation\b/i, code: 'live_forbidden_geolocation' },
  { regex: /\bgetUserMedia\s*\(/i, code: 'live_forbidden_media_capture' },
  { regex: /\bNotification\.requestPermission\b/i, code: 'live_forbidden_notification' },
  { regex: /\bmodulepreload\b/i, code: 'live_forbidden_modulepreload' },
  { regex: /\bjavascript\s*:/i, code: 'live_forbidden_javascript_url' },
  { regex: /<[a-zA-Z][^>]*\s+on[a-zA-Z]{2,24}\s*=/i, code: 'live_forbidden_inline_event_attr' },
];

const LIVE_REMOTE_URL_REGEX: RegExp =
  /(?:https?|wss?|ftp):\/\/(?!amberagent\.local\/(?:full-html|guizang|runtime)\/(?:motion|lucide|three|vchart)\.min\.js\b)[^\s"'<>`)]+/i;

const isJsonObj = (v: JsonValue | undefined): v is JsonObject =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v);

const strOrNull = (v: JsonValue | undefined): string | null =>
  typeof v === 'string' ? v : null;

const numOrNull = (v: JsonValue | undefined): number | null =>
  typeof v === 'number' && Number.isFinite(v) ? v : null;

const intOrNull = (v: JsonValue | undefined): number | null =>
  typeof v === 'number' && Number.isFinite(v) && Math.trunc(v) === v ? v : null;

const isValidDataPath = (path: string): boolean => {
  if (!path.startsWith('/data/')) return false;
  const rest: string = path.slice('/data/'.length);
  return !rest.includes('/') && isValidGenUiIdentifier(rest);
};

const isValidComputedPath = (path: string): boolean => {
  if (!path.startsWith('/computed/')) return false;
  const rest: string = path.slice('/computed/'.length);
  return !rest.includes('/') && isValidGenUiIdentifier(rest);
};

const bindingErrorDetail = (
  code: string | undefined,
  nodeId: string,
  node: JsonObject,
  direction: GenUiBindDirection,
): string | null => {
  let explanation: string;
  if (code === 'ambiguous_bound_reference') {
    explanation = 'The key exists in both data and computed. Use an explicit binding.';
  } else if (code === 'missing_bound_reference') {
    explanation = 'The binding does not resolve to a declared key.';
  } else if (code === 'invalid_bind_path') {
    explanation = 'The binding path is invalid.';
  } else if (code === 'missing_required_bind') {
    explanation = 'The node needs a binding.';
  } else {
    return null;
  }
  const rawBind: string | null = strOrNull(node['bind']);
  const path: string | null = rawBind !== null ? rawBind.slice(0, 96) : null;
  const target: string = path === null ? `nodes.${nodeId}.bind` : `nodes.${nodeId}.bind ("${path}")`;
  let hint: string;
  if (direction === 'READ_WRITE') {
    hint = 'Use /data/<key> for an editable field.';
  } else if (direction === 'READ_ONLY') {
    hint = 'Use /data/<key> for a value or /computed/<key> for a formula result.';
  } else {
    hint = 'Remove bind from this node.';
  }
  return `${target}: ${explanation} ${hint}`;
};

const summarizeChartData = (
  label: string | null,
  bind: string | null,
  data: Record<string, JsonValue>,
): string => {
  const trimmedLabel: string = label !== null ? label.trim() : '';
  const prefix: string = trimmedLabel.length > 0 ? `${trimmedLabel}：` : '数据摘要：';
  if (bind === null || !bind.startsWith('/data/')) return `${prefix}暂无有效数据`;
  const raw: JsonValue | undefined = data[bind.slice('/data/'.length)];
  if (!Array.isArray(raw) || raw.length === 0) return `${prefix}暂无有效数据`;
  const items: string[] = [];
  for (let idx: number = 0; idx < Math.min(6, raw.length); idx++) {
    const el: JsonValue = raw[idx];
    if (!isJsonObj(el)) continue;
    const xVal: JsonValue | undefined = el['x'] !== undefined ? el['x'] : el['label'];
    const yVal: JsonValue | undefined = el['y'] !== undefined ? el['y'] : el['value'];
    if ((typeof xVal !== 'string' && typeof xVal !== 'number') ||
      (typeof yVal !== 'string' && typeof yVal !== 'number')) continue;
    items.push(`${String(xVal)} ${String(yVal)}`);
  }
  return items.length === 0 ? `${prefix}暂无有效数据` : prefix + items.join(' · ');
};

const childIdsOf = (node: JsonObject): string[] => {
  const spec: GenUiPrimitiveSpec | null = genUiPrimitiveFromWireName(strOrNull(node['type']));
  const out: string[] = [];
  if (spec !== null && spec.wireName === 'Tabs') {
    const tabs: JsonValue | undefined = node['tabs'];
    if (Array.isArray(tabs)) {
      for (const tab of tabs) {
        if (isJsonObj(tab)) {
          const child: string | null = strOrNull(tab['child']);
          if (child !== null) out.push(child);
        }
      }
    }
  } else {
    const children: JsonValue | undefined = node['children'];
    if (Array.isArray(children)) {
      for (const child of children) {
        if (typeof child === 'string') out.push(child);
      }
    }
  }
  return out;
};

const replaceChildren = (
  node: JsonObject,
  dedupedChildren: string[],
  existingNodeIds: Set<string>,
  isSealed: boolean,
): JsonObject => {
  const entries: JsonObject = {};
  for (const k of Object.keys(node)) entries[k] = node[k];
  const spec: GenUiPrimitiveSpec | null = genUiPrimitiveFromWireName(strOrNull(node['type']));
  if (spec !== null && spec.wireName === 'Tabs') {
    const allowed = new Set<string>(dedupedChildren);
    const seen = new Set<string>();
    const filtered: JsonValue[] = [];
    const tabs: JsonValue | undefined = node['tabs'];
    if (Array.isArray(tabs)) {
      for (const el of tabs) {
        if (!isJsonObj(el)) continue;
        const child: string | null = strOrNull(el['child']);
        if (child !== null && allowed.has(child) && (!isSealed || existingNodeIds.has(child)) && !seen.has(child)) {
          seen.add(child);
          filtered.push(el);
        }
      }
    }
    entries['tabs'] = filtered;
  } else {
    entries['children'] = dedupedChildren;
  }
  return entries;
};

const degrade = (
  fallback: string,
  codes: string[],
  byteCount: number,
  fixCount: number,
  elapsedMs: number,
  detail: string | null = null,
): GenUiValidationOutcome => ({
  snapshot: null,
  fallbackText: fallback,
  valid: false,
  degradedToFallback: true,
  diagnostics: { codes, byteCount, fixCount, elapsedMs, detail },
});

const normalizeVisuals = (node: JsonObject, codes: string[], fix: () => void): void => {
  const check = (key: string, allowed: string[], fallback?: string): void => {
    if (!(key in node) || allowed.includes(strOrNull(node[key]) ?? '')) return;
    if (fallback === undefined) delete node[key];
    else node[key] = fallback;
    codes.push('defaulted_' + key);
    fix();
  };
  check('tone', GENUI_TONES, 'neutral');
  check('emphasis', GENUI_EMPHASES, 'body');
  check('variant', GENUI_VARIANTS, 'surface');
  check('icon', GENUI_ICONS);
  if ('aspectRatio' in node) {
    const ratio = numOrNull(node['aspectRatio']);
    if (ratio === null || ratio < 0.25 || ratio > 4) {
      delete node['aspectRatio'];
      codes.push('defaulted_aspectRatio');
      fix();
    }
  }
};

const normalizeNode = (
  primitive: GenUiPrimitiveSpec,
  rawNode: JsonObject,
  data: Record<string, JsonValue>,
  computed: Record<string, JsonValue>,
  isSealed: boolean,
  codes: string[],
  onFix: () => void,
): JsonObject | null => {
  const entries: JsonObject = {};
  for (const k of Object.keys(rawNode)) {
    if (k === 'id') {
      onFix();
      continue;
    }
    entries[k] = rawNode[k];
  }

  normalizeVisuals(entries, codes, onFix);
  if (!primitive.hasChildren) delete entries['children'];
  for (const key of ['options', 'items']) {
    const list = entries[key];
    if (Array.isArray(list)) entries[key] = list.map((item: JsonValue): JsonValue => {
      if (!isJsonObj(item)) return item;
      const copy = { ...item };
      normalizeVisuals(copy, codes, onFix);
      return copy;
    });
  }
  let bind: string | null = strOrNull(entries['bind']);
  if (bind !== null && primitive.bindDirection !== 'NONE') {
    const key: string = bind.startsWith('/data/') ? bind.slice('/data/'.length) : bind;
    if (isValidGenUiIdentifier(key)) {
      const bare: boolean = bind === key;
      const inData: boolean = Object.prototype.hasOwnProperty.call(data, key);
      const inComputed: boolean = Object.prototype.hasOwnProperty.call(computed, key);
      if (bare && inData && inComputed) {
        codes.push('ambiguous_bound_reference');
        return null;
      }
      let normalized: string = bind;
      if (bare && inData) {
        normalized = `/data/${key}`;
      } else if (!inData && inComputed && primitive.bindDirection === 'READ_ONLY') {
        normalized = `/computed/${key}`;
      }
      if (normalized !== bind) {
        entries['bind'] = normalized;
        bind = normalized;
        onFix();
      }
    }
  }

  if (bind !== null) {
    let validBind: boolean = false;
    if (primitive.bindDirection === 'READ_WRITE') {
      validBind = isValidDataPath(bind);
    } else if (primitive.bindDirection === 'READ_ONLY') {
      validBind = isValidDataPath(bind) || isValidComputedPath(bind);
    }
    if (!validBind) {
      codes.push('invalid_bind_path');
      return null;
    }
    if (!isSealed && primitive.category === 'INPUT' && !Object.prototype.hasOwnProperty.call(data, bind.slice(6))) {
      return null;
    }
    if (isSealed) {
      const exists: boolean = bind.startsWith('/data/')
        ? Object.prototype.hasOwnProperty.call(data, bind.slice('/data/'.length))
        : bind.startsWith('/computed/')
          ? Object.prototype.hasOwnProperty.call(computed, bind.slice('/computed/'.length))
          : false;
      if (!exists) {
        if (primitive.wireName === 'ChartBasic') {
          const label: string = (strOrNull(entries['label']) ?? '').trim();
          codes.push('degraded_chart_to_text');
          onFix();
          return {
            ...entries, type: 'Text',
            text: label.length > 0 ? `${label}：暂无图表数据` : '暂无图表数据',
          };
        }
        if (primitive.category === 'INPUT' ||
          primitive.wireName === 'Metric' || primitive.wireName === 'Progress' ||
          primitive.wireName === 'CompareTable' ||
          primitive.wireName === 'Timeline') {
          codes.push('missing_bound_reference');
          return null;
        }
      }
    }
  } else if (primitive.category === 'INPUT' || (isSealed && (
    primitive.wireName === 'Metric' || primitive.wireName === 'Progress' ||
    primitive.wireName === 'ChartBasic' ||
    primitive.wireName === 'CompareTable' ||
    primitive.wireName === 'Timeline'
  ))) {
    codes.push('missing_required_bind');
    return null;
  }

  switch (primitive.wireName) {
    case 'Callout':
      if (bind === null && !strOrNull(entries['title']) && !strOrNull(entries['text']) && !childIdsOf(entries).length) return null;
      break;
    case 'Accordion':
      if (!strOrNull(entries['title'])?.trim()) return null;
      break;
    case 'BadgeRow':
      if (!bind && (!Array.isArray(entries['items']) || !entries['items'].some((item: JsonValue): boolean =>
        typeof item === 'string' || (isJsonObj(item) && !!strOrNull(item['label'])?.trim())))) return null;
      break;
    case 'MediaImage':
      if (!bind && !/^[A-Za-z0-9_-]{1,128}$/.test(strOrNull(entries['mediaRef']) ?? '')) {
        codes.push('invalid_media_ref');
        const caption = strOrNull(entries['caption']);
        if (!caption) return null;
        entries['type'] = 'Text';
        entries['text'] = caption;
        delete entries['mediaRef'];
        onFix();
      }
      break;
    case 'Progress':
      if ((numOrNull(entries['max']) ?? 0) <= 0) entries['max'] = 100;
      if (entries['style'] !== 'ring') entries['style'] = 'bar';
      break;
    case 'Text':
      if (!bind && !strOrNull(entries['text'])?.trim()) return null;
      break;
    case 'Grid': {
      const cols: number | null = intOrNull(entries['columns']);
      if (cols === null) {
        if ('columns' in entries) codes.push('defaulted_columns');
        entries['columns'] = 2;
        onFix();
      } else if (cols < 1 || cols > 3) {
        entries['columns'] = Math.min(3, Math.max(1, cols));
        codes.push('clamped_grid_columns');
        onFix();
      }
      break;
    }
    case 'Stack': {
      const axis: string | null = strOrNull(entries['axis']);
      if (axis === null || (axis !== 'vertical' && axis !== 'horizontal')) {
        entries['axis'] = 'vertical';
        if (axis !== null) codes.push('defaulted_stack_axis');
        onFix();
      }
      break;
    }
    case 'Stepper':
    case 'Slider': {
      if (primitive.wireName === 'Stepper') {
        if (isSealed && bind && numOrNull(data[bind.slice(6)]) === null) return null;
        if (entries['step'] === undefined) entries['step'] = 1;
      }
      const minVal: number | null = numOrNull(entries['min']);
      const maxVal: number | null = numOrNull(entries['max']);
      const stepVal: JsonValue | undefined = entries['step'];
      if (minVal === null || maxVal === null || maxVal <= minVal) {
        codes.push('invalid_slider_range');
        return null;
      }
      if (stepVal !== undefined) {
        const s: number | null = numOrNull(stepVal);
        if (s === null || s <= 0) {
          codes.push('invalid_slider_step');
          return null;
        }
      }
      break;
    }
    case 'FilterChips':
    case 'Picker':
    case 'Checklist': {
      if (isSealed && primitive.wireName === 'FilterChips' && bind) {
        const selected = data[bind.slice(6)];
        if (entries['multiSelect'] === true
          ? !Array.isArray(selected) || selected.some((v: JsonValue): boolean => typeof v !== 'string')
          : typeof selected !== 'string') return null;
      }
      const options: JsonValue | undefined = entries['options'];
      if (!Array.isArray(options) || options.length === 0) {
        codes.push('missing_options');
        return null;
      }
      const seenOptionIds = new Set<string>();
      for (const opt of options) {
        if (!isJsonObj(opt)) {
          codes.push('invalid_option_entry');
          return null;
        }
        const optId: string = (strOrNull(opt['id']) ?? '').trim();
        const optLabel: string = (strOrNull(opt['label']) ?? '').trim();
        if (optId.length === 0 || optLabel.length === 0 || seenOptionIds.has(optId)) {
          codes.push('invalid_option_entry');
          return null;
        }
        seenOptionIds.add(optId);
      }
      break;
    }
    case 'ChartBasic': {
      const kind: string | null = strOrNull(entries['kind']);
      if (!kind || !GENUI_ALLOWED_CHART_KINDS.has(kind)) {
        if ('kind' in entries) codes.push('defaulted_kind');
        entries['kind'] = 'bar';
        onFix();
      }
      if (isSealed && bind !== null && bind.startsWith('/data/')) {
        const points: JsonValue | undefined = data[bind.slice('/data/'.length)];
        const validPoints: boolean = Array.isArray(points) && points.length > 0 && points.every((pt: JsonValue): boolean => {
          if (!isJsonObj(pt)) return false;
          const yVal: number | null = numOrNull(pt['y']) ?? numOrNull(pt['value']);
          return yVal !== null;
        });
        if (!validPoints) {
          const summary: string = summarizeChartData(strOrNull(entries['label']), bind, data);
          codes.push('degraded_chart_to_text');
          onFix();
          return { ...entries, type: 'Text', text: summary };
        }
      }
      break;
    }
    case 'Tabs': {
      const tabs: JsonValue | undefined = entries['tabs'];
      if (!Array.isArray(tabs) || tabs.length === 0) {
        codes.push('missing_tabs');
        return null;
      }
      for (const tab of tabs) {
        if (!isJsonObj(tab)) {
          codes.push('invalid_tab_entry');
          return null;
        }
        const tabId: string = (strOrNull(tab['id']) ?? '').trim();
        const tabLabel: string = (strOrNull(tab['label']) ?? '').trim();
        const child: string = (strOrNull(tab['child']) ?? '').trim();
        if (tabId.length === 0 || tabLabel.length === 0 || !isValidGenUiIdentifier(child)) {
          codes.push('invalid_tab_entry');
          return null;
        }
      }
      break;
    }
    case 'ActionBar': {
      const fields = entries['fields'];
      if (isSealed && entries['action'] !== 'reset' && (!Array.isArray(fields) ||
        fields.some((f: JsonValue): boolean => typeof f !== 'string' || !Object.prototype.hasOwnProperty.call(data, f)))) {
        codes.push('invalid_action_field');
        return null;
      }
      const action: string | null = strOrNull(entries['action']);
      if (action === null || !GENUI_ALLOWED_ACTIONS.has(action)) {
        codes.push('invalid_action_type');
        return null;
      }
      const label: string = (strOrNull(entries['label']) ?? '').trim();
      if (label.length === 0) {
        codes.push('missing_action_label');
        return null;
      }
      break;
    }
    default:
      break;
  }

  return entries;
};

const validateLiveSnapshot = (
  snapshot: GenUiSurfaceSnapshot,
  fallback: string,
  isSealed: boolean,
  byteCount: number,
  maxLiveChars: number,
  startedAt: number,
): GenUiValidationOutcome => {
  const elapsed = (): number => Math.max(0, Date.now() - startedAt);
  const codes: string[] = [];
  let fixCount: number = 0;
  const effectiveCharCap: number = Math.min(GENUI_MAX_LIVE_BYTES, Math.max(1000, Math.trunc(maxLiveChars)));
  const clampedHeight: number | null = snapshot.initialHeight !== undefined && snapshot.initialHeight !== null && Number.isFinite(snapshot.initialHeight)
    ? Math.min(720, Math.max(96, Math.trunc(snapshot.initialHeight)))
    : null;
  const clampedRatio: number | null = snapshot.aspectRatio !== undefined && snapshot.aspectRatio !== null &&
    Number.isFinite(snapshot.aspectRatio) && snapshot.aspectRatio >= 0.25 && snapshot.aspectRatio <= 4.0
    ? snapshot.aspectRatio
    : null;
  if (snapshot.initialHeight != null && snapshot.initialHeight !== clampedHeight) { codes.push('clamped_initialHeight'); fixCount++; }
  if (snapshot.aspectRatio != null && snapshot.aspectRatio !== clampedRatio) { codes.push('defaulted_aspectRatio'); fixCount++; }

  if (!isSealed) {
    const skeleton: GenUiSurfaceSnapshot = {
      ...snapshot,
      fallback,
      initialHeight: clampedHeight,
      aspectRatio: clampedRatio,
      nodes: {},
      data: {},
      computed: {},
      live: {},
    };
    return {
      snapshot: skeleton,
      fallbackText: fallback,
      valid: true,
      degradedToFallback: false,
      diagnostics: { codes, byteCount, fixCount, elapsedMs: elapsed(), detail: null },
    };
  }

  const liveObj: JsonObject | null | undefined = snapshot.live;
  if (liveObj === null || liveObj === undefined) {
    return degrade(fallback, ['missing_live_payload'], byteCount, fixCount, elapsed());
  }
  for (const k of Object.keys(liveObj)) {
    if (k !== 'html' && k !== 'runtime') {
      return degrade(fallback, ['invalid_live_keys'], byteCount, fixCount, elapsed());
    }
  }
  const rawHtml: string = (strOrNull(liveObj['html']) ?? '').trim();
  if (rawHtml.length === 0) {
    return degrade(fallback, ['missing_live_html'], byteCount, fixCount, elapsed());
  }
  const htmlBytes: number = utf8ByteLength(rawHtml);
  if (rawHtml.length > effectiveCharCap) {
    return degrade(fallback, ['live_html_chars_exceeded'], Math.max(byteCount, htmlBytes), fixCount, elapsed());
  }
  if (htmlBytes > GENUI_MAX_LIVE_BYTES) {
    return degrade(fallback, ['live_html_bytes_exceeded'], htmlBytes, fixCount, elapsed());
  }

  const runtimes: string[] = [];
  if ('runtime' in liveObj) {
    const rtArray: JsonValue = liveObj['runtime'];
    if (!Array.isArray(rtArray)) {
      return degrade(fallback, ['invalid_live_runtime'], Math.max(byteCount, htmlBytes), fixCount, elapsed());
    }
    const seen = new Set<string>();
    for (const el of rtArray) {
      if (typeof el !== 'string') {
        return degrade(fallback, ['invalid_live_runtime_item'], Math.max(byteCount, htmlBytes), fixCount, elapsed());
      }
      const rt: string = el.trim().toLowerCase();
      if (!GENUI_ALLOWED_LIVE_RUNTIMES.has(rt)) {
        return degrade(fallback, ['unsupported_live_runtime'], Math.max(byteCount, htmlBytes), fixCount, elapsed());
      }
      if (!seen.has(rt)) {
        seen.add(rt);
        runtimes.push(rt);
      } else {
        codes.push('deduplicated_live_runtime');
        fixCount++;
      }
    }
  }

  for (const rule of LIVE_FORBIDDEN_PATTERNS) {
    if (rule.regex.test(rawHtml)) {
      return degrade(fallback, [rule.code], Math.max(byteCount, htmlBytes), fixCount, elapsed());
    }
  }
  if (LIVE_REMOTE_URL_REGEX.test(rawHtml)) {
    return degrade(fallback, ['live_forbidden_remote_url'], Math.max(byteCount, htmlBytes), fixCount, elapsed());
  }

  const canonicalLive: JsonObject = { html: rawHtml };
  if (runtimes.length > 0) {
    canonicalLive['runtime'] = runtimes;
  }
  const finalSnapshot: GenUiSurfaceSnapshot = {
    ...snapshot,
    mode: GENUI_MODE_LIVE,
    fallback,
    initialHeight: clampedHeight,
    aspectRatio: clampedRatio,
    nodes: {},
    data: {},
    computed: {},
    live: canonicalLive,
  };
  return {
    snapshot: finalSnapshot,
    fallbackText: fallback,
    valid: true,
    degradedToFallback: false,
    diagnostics: {
      codes,
      byteCount: Math.max(byteCount, htmlBytes),
      fixCount,
      elapsedMs: elapsed(),
      detail: null,
    },
  };
};

export const validateAndAutoFixGenUi = (
  snapshot: GenUiSurfaceSnapshot,
  isSealed: boolean,
  byteCount: number = 0,
  maxLiveChars: number = GENUI_DEFAULT_MAX_LIVE_CHARS,
  persisted: boolean = false,
): GenUiValidationOutcome => {
  const startedAt: number = Date.now();
  const elapsed = (): number => Math.max(0, Date.now() - startedAt);
  const codes: string[] = [];
  let fixCount: number = 0;

  const fallback: string = snapshot.fallback.trim();
  if (fallback.length === 0) {
    return degrade('界面暂不可用。', ['missing_fallback'], byteCount, 0, elapsed());
  }
  if (snapshot.v !== GENUI_PROTOCOL_VERSION) {
    return degrade(fallback, ['unsupported_version'], byteCount, 0, elapsed());
  }
  if (snapshot.mode === GENUI_MODE_LIVE) {
    return validateLiveSnapshot(snapshot, fallback, isSealed, byteCount, maxLiveChars, startedAt);
  }
  if (snapshot.mode !== GENUI_MODE_NATIVE) {
    return degrade(fallback, ['unsupported_mode'], byteCount, 0, elapsed());
  }
  if (snapshot.root !== GENUI_ROOT_NODE_ID) {
    return degrade(fallback, ['invalid_root_id'], byteCount, 0, elapsed());
  }
  const nodeKeys: string[] = Object.keys(snapshot.nodes);
  if (nodeKeys.length > GENUI_MAX_NODES) {
    return degrade(fallback, ['max_nodes_exceeded'], byteCount, 0, elapsed());
  }

  for (const key of Object.keys(snapshot.data)) {
    if (!isValidGenUiIdentifier(key) || FORBIDDEN_PERMISSION_FIELDS.has(key)) {
      return degrade(fallback, ['invalid_data_key'], byteCount, fixCount, elapsed());
    }
  }
  const computed: JsonObject = { ...snapshot.computed };
  for (const key of Object.keys(snapshot.computed)) {
    if (!isValidGenUiIdentifier(key) || FORBIDDEN_PERMISSION_FIELDS.has(key)) {
      return degrade(fallback, ['invalid_computed_key'], byteCount, fixCount, elapsed());
    }
    const raw = snapshot.computed[key];
    if (typeof raw === 'string' && !persisted) {
      computed[key] = compileGenUiExpression(raw, snapshot.data, snapshot.computed);
      if (computed[key] === null) {
        codes.push('invalid_expression');
        fixCount++;
      }
      continue;
    }
    if (persisted && raw === null) continue;
    const err: string | null = validateGenUiFormula(raw);
    if (err !== null) {
      if (err === 'formula_depth_exceeded' || err === 'formula_ops_exceeded') {
        return degrade(fallback, [err], byteCount, fixCount, elapsed());
      }
      computed[key] = null;
      codes.push(err);
      fixCount++;
    }
  }
  snapshot = { ...snapshot, computed };
  if (hasGenUiFormulaCycle(snapshot.computed)) {
    return degrade(fallback, ['computed_cycle'], byteCount, fixCount, elapsed());
  }

  const cleanedNodes: Record<string, JsonObject> = {};
  let missingMetricDetail: string | null = null;
  for (const nodeId of nodeKeys) {
    const rawNode: JsonObject = { ...snapshot.nodes[nodeId] };
    if (!isValidGenUiIdentifier(nodeId)) {
      return degrade(fallback, ['invalid_node_id'], byteCount, fixCount, elapsed());
    }
    for (const k of Object.keys(rawNode)) {
      if (GENUI_FORBIDDEN_KEYS.has(k) || FORBIDDEN_PERMISSION_FIELDS.has(k)) {
        return degrade(fallback, ['forbidden_node_field'], byteCount, fixCount, elapsed());
      }
    }
    const typeStr: string | null = strOrNull(rawNode['type']);
    let primitive: GenUiPrimitiveSpec | null = genUiPrimitiveFromWireName(typeStr);
    if (primitive === null) {
      if (nodeId === snapshot.root) return degrade(fallback, ['unknown_node_type'], byteCount, fixCount, elapsed());
      const hasInputMarkers: boolean = 'bind' in rawNode || 'action' in rawNode ||
        'options' in rawNode || 'min' in rawNode || 'max' in rawNode;
      const plainText: string = (strOrNull(rawNode['text']) ?? strOrNull(rawNode['label']) ?? '').trim();
      if (!hasInputMarkers && plainText.length > 0) {
        primitive = genUiPrimitiveFromWireName('Text')!;
        rawNode['type'] = 'Text';
        rawNode['text'] = plainText;
        codes.push('converted_unknown_display_to_text');
        fixCount++;
      } else {
        codes.push('pruned_unknown_node');
        fixCount++;
        continue;
      }
    }
    for (const key of ['visibleWhen', 'disabledWhen']) {
      if (!(key in rawNode)) continue;
      const raw = rawNode[key];
      const expr = !persisted && typeof raw === 'string' ? compileGenUiExpression(raw, snapshot.data, computed) : raw;
      if (nodeId === snapshot.root || validateGenUiFormula(expr) !== null) {
        delete rawNode[key];
        codes.push('defaulted_' + key);
        fixCount++;
      } else rawNode[key] = expr;
    }
    const before = codes.length;
    const normalized: JsonObject | null = normalizeNode(
      primitive,
      rawNode,
      snapshot.data,
      snapshot.computed,
      isSealed,
      codes,
      (): void => { fixCount++; },
    );
    if (normalized === null) {
      if (nodeId !== snapshot.root) {
        if (primitive.wireName === 'Metric' && codes.slice(before).includes('missing_bound_reference')) {
          missingMetricDetail = bindingErrorDetail('missing_bound_reference', nodeId, rawNode, primitive.bindDirection);
        }
        codes.push('pruned_invalid_node');
        fixCount++;
        continue;
      }
      const failCodes: string[] = codes.length > 0 ? codes : ['invalid_node'];
      return degrade(
        fallback,
        failCodes,
        byteCount,
        fixCount,
        elapsed(),
        bindingErrorDetail(failCodes[failCodes.length - 1], nodeId, rawNode, primitive.bindDirection),
      );
    }
    cleanedNodes[nodeId] = normalized;
  }

  const rootNode: JsonObject | undefined = cleanedNodes[GENUI_ROOT_NODE_ID];
  if (rootNode === undefined) {
    if (isSealed) {
      return degrade(fallback, ['missing_root'], byteCount, fixCount, elapsed());
    }
    return {
      snapshot: { ...snapshot, fallback, nodes: cleanedNodes },
      fallbackText: fallback,
      valid: true,
      degradedToFallback: false,
      diagnostics: { codes, byteCount, fixCount, elapsedMs: elapsed(), detail: null },
    };
  }

  // Tree invariants: single parent, acyclic, depth <= 8, child dedup, missing ref pruning on seal
  const parentOf = new Map<string, string>();
  const visiting = new Set<string>();
  const reachable = new Set<string>();
  const existingKeys = new Set<string>(Object.keys(cleanedNodes));

  const traverse = (nodeId: string, depth: number): string | null => {
    if (depth > GENUI_MAX_DEPTH) return 'max_depth_exceeded';
    if (visiting.has(nodeId)) return 'tree_cycle_detected';
    visiting.add(nodeId);
    reachable.add(nodeId);
    const node: JsonObject | undefined = cleanedNodes[nodeId];
    if (node !== undefined) {
      const rawChildren: string[] = childIdsOf(node);
      const deduped: string[] = [];
      const seenLocal = new Set<string>();
      let mutated: boolean = false;
      for (const childId of rawChildren) {
        if (!isValidGenUiIdentifier(childId) || !existingKeys.has(childId)) {
          if (isSealed) {
            codes.push('pruned_missing_child_ref');
            fixCount++;
          }
          mutated = true;
          continue;
        }
        if (seenLocal.has(childId)) {
          codes.push('deduplicated_child_ref');
          fixCount++;
          mutated = true;
          continue;
        }
        seenLocal.add(childId);
        const existingParent: string | undefined = parentOf.get(childId);
        if (existingParent !== undefined && existingParent !== nodeId) {
          return 'dual_parent_detected';
        }
        parentOf.set(childId, nodeId);
        const subErr: string | null = traverse(childId, depth + 1);
        if (subErr !== null) return subErr;
        if (existingKeys.has(childId)) deduped.push(childId);
        else mutated = true;
      }
      if (mutated) {
        const repaired: JsonObject = replaceChildren(node, deduped, existingKeys, isSealed);
        cleanedNodes[nodeId] = repaired;
      }
      if (isSealed && nodeId !== snapshot.root && !deduped.length &&
        (['Stack', 'Grid', 'Tabs'].includes(strOrNull(node['type']) ?? '') ||
          (node['type'] === 'Card' && !strOrNull(node['title']) && !strOrNull(node['subtitle'])))) {
        existingKeys.delete(nodeId);
        reachable.delete(nodeId);
      }
    }
    visiting.delete(nodeId);
    return null;
  };

  const treeErr: string | null = traverse(GENUI_ROOT_NODE_ID, 1);
  if (treeErr !== null) {
    return degrade(fallback, [...codes, treeErr], byteCount, fixCount, elapsed());
  }

  let finalNodes: Record<string, JsonObject>;
  if (isSealed) {
    finalNodes = {};
    for (const id of Object.keys(cleanedNodes)) {
      if (reachable.has(id)) {
        finalNodes[id] = cleanedNodes[id];
      } else {
        codes.push('pruned_orphan_node');
        fixCount++;
      }
    }
  } else {
    finalNodes = cleanedNodes;
  }

  if (isSealed) {
    // Keep the v2 tool's same-turn correction when a calculator would only show inputs.
    if (missingMetricDetail && Object.keys(computed).length && !Object.values(finalNodes).some((n: JsonObject) =>
      genUiPrimitiveFromWireName(strOrNull(n['type']))?.category === 'DISPLAY') &&
      Object.values(finalNodes).some((n: JsonObject) =>
        genUiPrimitiveFromWireName(strOrNull(n['type']))?.category === 'INPUT')) {
      return degrade(fallback, ['missing_bound_reference'], byteCount, fixCount, elapsed(), missingMetricDetail);
    }
    const finalRoot: JsonObject | undefined = finalNodes[GENUI_ROOT_NODE_ID];
    const rootSpec: GenUiPrimitiveSpec | null = finalRoot !== undefined
      ? genUiPrimitiveFromWireName(strOrNull(finalRoot['type']))
      : null;
    if (rootSpec !== null && rootSpec.category === 'CONTAINER' && finalRoot !== undefined) {
      const rootChildren: string[] = childIdsOf(finalRoot);
      const rootTitle: string = (strOrNull(finalRoot['title']) ?? '').trim();
      if (rootChildren.length === 0 && rootTitle.length === 0) {
        return degrade(fallback, [...codes, 'empty_root_container'], byteCount, fixCount, elapsed());
      }
    }
  }

  const clampedHeight: number | null = snapshot.initialHeight !== undefined && snapshot.initialHeight !== null && Number.isFinite(snapshot.initialHeight)
    ? Math.min(1200, Math.max(80, Math.trunc(snapshot.initialHeight)))
    : null;
  const clampedRatio: number | null = snapshot.aspectRatio !== undefined && snapshot.aspectRatio !== null &&
    Number.isFinite(snapshot.aspectRatio) && snapshot.aspectRatio >= 0.25 && snapshot.aspectRatio <= 4.0
    ? snapshot.aspectRatio
    : null;

  if (snapshot.initialHeight != null && snapshot.initialHeight !== clampedHeight) { codes.push('clamped_initialHeight'); fixCount++; }
  if (snapshot.aspectRatio != null && snapshot.aspectRatio !== clampedRatio) { codes.push('defaulted_aspectRatio'); fixCount++; }
  const finalSnapshot: GenUiSurfaceSnapshot = {
    ...snapshot,
    fallback,
    initialHeight: clampedHeight,
    aspectRatio: clampedRatio,
    nodes: finalNodes,
  };
  return {
    snapshot: finalSnapshot,
    fallbackText: fallback,
    valid: true,
    degradedToFallback: false,
    diagnostics: { codes, byteCount, fixCount, elapsedMs: elapsed(), detail: null },
  };
};
