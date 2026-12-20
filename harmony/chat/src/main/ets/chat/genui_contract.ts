// genui_contract — Single source of truth for Amber GenUI 2.0 Native & Live protocol
// 1:1 port of K/GenUiNativeContract.kt (amber-macos@63c4d354). Pure ArkTS, zero SDK deps.

import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart } from './message.ts';

export const GENUI_PROTOCOL_VERSION: number = 2;
export const GENUI_MODE_NATIVE: string = 'native';
export const GENUI_MODE_LIVE: string = 'live';
export const GENUI_ROOT_NODE_ID: string = 'root';

export const GENUI_SURFACE_METADATA_KEY: string = 'amber.genui.surface';
export const GENUI_EVENT_METADATA_KEY: string = 'amber.genui.event';

export const RENDER_NATIVE_UI_TOOL_NAME: string = 'render_native_ui';
export const RENDER_LIVE_WIDGET_TOOL_NAME: string = 'render_live_widget';

export const GENUI_MAX_NODES: number = 160;
export const GENUI_MAX_DEPTH: number = 8;
export const GENUI_MAX_NATIVE_BYTES: number = 64 * 1024;
export const GENUI_MAX_LIVE_BYTES: number = 64 * 1024;
export const GENUI_DEFAULT_MAX_LIVE_CHARS: number = 28_000;
export const GENUI_MAX_LINE_BYTES: number = 16 * 1024;
export const GENUI_MAX_PATCH_OPS: number = 32;
export const GENUI_MAX_FORMULA_DEPTH: number = 6;
export const GENUI_MAX_FORMULA_OPS: number = 32;
export const GENUI_MAX_ID_LENGTH: number = 48;

export const GENUI_FORMULA_ERROR_DISPLAY_TEXT: string = '暂无法计算';

export const GENUI_FORBIDDEN_KEYS: ReadonlySet<string> = new Set<string>([
  '__proto__', 'constructor', 'prototype',
]);

export const GENUI_ALLOWED_FORMULA_FUNCTIONS: ReadonlySet<string> = new Set<string>([
  'add', 'sub', 'mul', 'div', 'min', 'max', 'round', 'count', 'if', 'eq',
  'neq', 'gt', 'gte', 'lt', 'lte', 'and', 'or', 'not', 'sum', 'avg', 'clamp', 'percent',
]);

export const GENUI_ALLOWED_ACTIONS: ReadonlySet<string> = new Set<string>([
  'submit', 'ask', 'reset',
]);

export const GENUI_ALLOWED_CHART_KINDS: ReadonlySet<string> = new Set<string>([
  'line', 'bar', 'area', 'donut', 'radar', 'sparkline',
]);

export const GENUI_ALLOWED_LIVE_RUNTIMES: ReadonlySet<string> = new Set<string>([
  'three', 'motion', 'lucide', 'vchart',
]);

export const GENUI_TONES = ['neutral', 'accent', 'positive', 'warning', 'danger'];
export const GENUI_EMPHASES = ['hero', 'title', 'body', 'caption'];
export const GENUI_VARIANTS = ['inline', 'surface', 'tinted', 'outline'];
export const GENUI_ICONS = ['spark', 'check', 'warning', 'info', 'trend_up', 'trend_down', 'calendar', 'clock',
  'wallet', 'heart', 'star', 'flame', 'bolt', 'map', 'book', 'list', 'sliders', 'chart', 'shield', 'tag'];

const VALID_ID_REGEX: RegExp = /^[A-Za-z][A-Za-z0-9_-]{0,47}$/;

export const isValidGenUiIdentifier = (id: string): boolean =>
  id.length >= 1 && id.length <= GENUI_MAX_ID_LENGTH &&
  !GENUI_FORBIDDEN_KEYS.has(id) && VALID_ID_REGEX.test(id);

export const isGenUiRenderToolName = (name: string): boolean =>
  name === RENDER_NATIVE_UI_TOOL_NAME || name === RENDER_LIVE_WIDGET_TOOL_NAME;

export type GenUiBindDirection = 'NONE' | 'READ_ONLY' | 'READ_WRITE';
export type GenUiPrimitiveCategory = 'CONTAINER' | 'DISPLAY' | 'INPUT' | 'ACTION';

export type GenUiPrimitiveWireName =
  | 'Card' | 'Stack' | 'Grid'
  | 'Text' | 'Metric' | 'ChartBasic' | 'CompareTable' | 'Timeline'
  | 'Picker' | 'Checklist' | 'Toggle' | 'Slider' | 'Input' | 'Date'
  | 'Tabs' | 'ActionBar'
  | 'Callout' | 'BadgeRow' | 'Progress' | 'Accordion' | 'FilterChips' | 'Stepper' | 'MediaImage';

export interface GenUiPrimitiveSpec {
  wireName: GenUiPrimitiveWireName;
  category: GenUiPrimitiveCategory;
  bindDirection: GenUiBindDirection;
  hasChildren: boolean;
}

export const GENUI_PRIMITIVES: ReadonlyArray<GenUiPrimitiveSpec> = [
  { wireName: 'Card', category: 'CONTAINER', bindDirection: 'NONE', hasChildren: true },
  { wireName: 'Stack', category: 'CONTAINER', bindDirection: 'NONE', hasChildren: true },
  { wireName: 'Grid', category: 'CONTAINER', bindDirection: 'NONE', hasChildren: true },
  { wireName: 'Text', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'Metric', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'ChartBasic', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'CompareTable', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'Timeline', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'Picker', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Checklist', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Toggle', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Slider', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Input', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Date', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Tabs', category: 'CONTAINER', bindDirection: 'READ_WRITE', hasChildren: true },
  { wireName: 'ActionBar', category: 'ACTION', bindDirection: 'NONE', hasChildren: false },
  { wireName: 'Callout', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: true },
  { wireName: 'BadgeRow', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'Progress', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
  { wireName: 'Accordion', category: 'CONTAINER', bindDirection: 'NONE', hasChildren: true },
  { wireName: 'FilterChips', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'Stepper', category: 'INPUT', bindDirection: 'READ_WRITE', hasChildren: false },
  { wireName: 'MediaImage', category: 'DISPLAY', bindDirection: 'READ_ONLY', hasChildren: false },
];

const PRIMITIVE_BY_WIRE: Map<string, GenUiPrimitiveSpec> = new Map<string, GenUiPrimitiveSpec>(
  GENUI_PRIMITIVES.map((spec: GenUiPrimitiveSpec): [string, GenUiPrimitiveSpec] => [spec.wireName, spec]),
);

export const genUiPrimitiveFromWireName = (name: string | null | undefined): GenUiPrimitiveSpec | null => {
  if (name === null || name === undefined) return null;
  return PRIMITIVE_BY_WIRE.get(name) ?? null;
};

export const supportedGenUiRenderKeys = (): string[] =>
  GENUI_PRIMITIVES.map((spec: GenUiPrimitiveSpec): string => spec.wireName);

export const RENDER_NATIVE_UI_TOP_LEVEL_KEYS: ReadonlySet<string> = new Set<string>([
  'fallback', 'initialHeight', 'aspectRatio', 'nodes', 'data', 'computed',
]);

export const RENDER_LIVE_WIDGET_TOP_LEVEL_KEYS: ReadonlySet<string> = new Set<string>([
  'fallback', 'initialHeight', 'aspectRatio', 'html', 'runtime',
]);

const NATIVE_UI_SCHEMA_DESCRIPTION: string =
  'Render one native interactive decision/comparison/form card in the chat timeline.';

const LIVE_WIDGET_SCHEMA_DESCRIPTION: string =
  'Render one strictly offline interactive inline live widget (continuous simulation, canvas drag, or 3D) when native controls cannot express it.';

export const renderNativeUiInputSchema = (): InputSchemaObj => {
  const typeEnum: string[] = supportedGenUiRenderKeys();
  const nodeProperties: JsonObject = {
    id: { type: 'string' },
    type: { type: 'string', enum: typeEnum },
    title: { type: 'string' },
    subtitle: { type: 'string' },
    label: { type: 'string' },
    text: { type: 'string' },
    bind: {
      type: 'string',
      description: 'Editable controls bind to /data/<key>. Read-only displays can read /data/<key> or /computed/<key>. Example: Slider binds to /data/people; Metric displaying computed.total binds to /computed/total.',
    },
    children: {
      type: 'array',
      items: { type: 'string' },
    },
    columns: { type: 'integer', minimum: 1, maximum: 3 },
    axis: { type: 'string', enum: ['vertical', 'horizontal'] },
    format: { type: 'string' },
    unit: { type: 'string' },
    kind: { type: 'string', enum: Array.from(GENUI_ALLOWED_CHART_KINDS) },
    tone: { type: 'string', enum: GENUI_TONES },
    emphasis: { type: 'string', enum: GENUI_EMPHASES },
    variant: { type: 'string', enum: GENUI_VARIANTS },
    icon: { type: 'string', enum: GENUI_ICONS },
    visibleWhen: { description: 'Expression string or formula AST' },
    disabledWhen: { description: 'Expression string or formula AST' },
    showValues: { type: 'boolean' },
    defaultExpanded: { type: 'boolean' },
    multiSelect: { type: 'boolean' },
    style: { type: 'string', enum: ['bar', 'ring'] },
    mediaRef: { type: 'string', description: 'Only a host-provided local image token' },
    caption: { type: 'string' },
    aspectRatio: { type: 'number', minimum: 0.25, maximum: 4 },
    items: { type: 'array', items: { type: 'object', properties: {
      label: { type: 'string' }, tone: { type: 'string', enum: GENUI_TONES }, icon: { type: 'string', enum: GENUI_ICONS },
    }, required: ['label'] } },
    min: { type: 'number' },
    max: { type: 'number' },
    step: { type: 'number' },
    maxLength: { type: 'integer' },
    placeholder: { type: 'string' },
    action: { type: 'string', enum: ['submit', 'ask', 'reset'] },
    fields: {
      type: 'array',
      items: { type: 'string' },
    },
    options: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          id: { type: 'string' },
          label: { type: 'string' },
          detail: { type: 'string' }, icon: { type: 'string', enum: GENUI_ICONS },
        },
        required: ['id', 'label'],
      },
    },
    tabs: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          id: { type: 'string' },
          label: { type: 'string' },
          child: { type: 'string' },
        },
        required: ['id', 'label', 'child'],
      },
    },
  };
  const properties: JsonObject = {
    fallback: {
      type: 'string',
      minLength: 1,
      description: 'Concise, self-contained plain-text summary shown when the card is collapsed or unavailable.',
    },
    initialHeight: {
      type: 'integer',
      minimum: 80,
      maximum: 1200,
      description: 'Optional initial placeholder height in points.',
    },
    aspectRatio: {
      type: 'number',
      minimum: 0.25,
      maximum: 4.0,
      description: 'Optional width/height ratio hint.',
    },
    nodes: {
      type: 'array',
      minItems: 1,
      maxItems: GENUI_MAX_NODES,
      description: 'Flat list of UI nodes. Must contain a node with id="root".',
      items: {
        type: 'object',
        properties: nodeProperties,
        required: ['id', 'type'],
      },
    },
    data: {
      type: 'object',
      description: 'Initial validated data model keyed by ASCII identifier. Bound inputs write to /data/{key}.',
    },
    computed: {
      type: 'object',
      description: 'Expression (price * qty) or {fn,args}/{ref}. Functions ' + Array.from(GENUI_ALLOWED_FORMULA_FUNCTIONS).join(', '),
    },
  };
  const required: string[] = ['fallback', 'nodes', 'data'];
  const schema: InputSchemaObj = makeInputSchemaObj(properties, required);
  schema.jsonSchema = {
    type: 'object',
    properties,
    required,
    description: NATIVE_UI_SCHEMA_DESCRIPTION,
    additionalProperties: false,
  };
  return schema;
};

export const renderNativeUiToolSchemaJson = (): string => {
  const schema: InputSchemaObj = renderNativeUiInputSchema();
  return JSON.stringify(schema.jsonSchema ?? {
    type: 'object',
    properties: schema.properties,
    required: schema.required,
    description: NATIVE_UI_SCHEMA_DESCRIPTION,
    additionalProperties: false,
  });
};

export const renderLiveWidgetInputSchema = (): InputSchemaObj => {
  const properties: JsonObject = {
    fallback: {
      type: 'string',
      minLength: 1,
      description: 'Concise, self-contained plain-text summary shown when the live widget is frozen, disabled, or unavailable.',
    },
    initialHeight: {
      type: 'integer',
      minimum: 96,
      maximum: 720,
      description: 'Optional initial inline height in points (clamped to platform cap).',
    },
    aspectRatio: {
      type: 'number',
      minimum: 0.25,
      maximum: 4.0,
      description: 'Optional width/height ratio hint.',
    },
    html: {
      type: 'string',
      minLength: 1,
      description: 'Self-contained offline HTML/CSS/JS document using CSS theme vars (--bg,--fg,--surface,--primary) and .a-card/.a-fullscreen-only. Images only via /media/<mediaRef>. No remote URLs, fetch, iframes, or inline event attributes.',
    },
    runtime: {
      type: 'array',
      description: 'Optional local bundled runtimes required by the widget (e.g. ["three"]).',
      items: {
        type: 'string',
        enum: Array.from(GENUI_ALLOWED_LIVE_RUNTIMES),
      },
    },
  };
  const required: string[] = ['fallback', 'html'];
  const schema: InputSchemaObj = makeInputSchemaObj(properties, required);
  schema.jsonSchema = {
    type: 'object',
    properties,
    required,
    description: LIVE_WIDGET_SCHEMA_DESCRIPTION,
    additionalProperties: false,
  };
  return schema;
};

export const renderLiveWidgetToolSchemaJson = (): string => {
  const schema: InputSchemaObj = renderLiveWidgetInputSchema();
  return JSON.stringify(schema.jsonSchema ?? {
    type: 'object',
    properties: schema.properties,
    required: schema.required,
    description: LIVE_WIDGET_SCHEMA_DESCRIPTION,
    additionalProperties: false,
  });
};

export const createRenderNativeUiToolDeclaration = (
  execute?: (input: JsonValue) => Promise<UIMessagePart[]>,
): AgentTool => makeAgentTool({
  name: RENDER_NATIVE_UI_TOOL_NAME,
  description: 'Render one native interactive decision, comparison, or parameter-tuning card inline in chat. Only use when the user benefits from choosing, comparing, or adjusting inputs; never use for casual chat, simple facts, or progress indicators.',
  parameters: (): InputSchemaObj => renderNativeUiInputSchema(),
  needsApproval: false,
  allowsAutoApproval: true,
  execute: execute ?? ((): Promise<UIMessagePart[]> => Promise.resolve([])),
});

export const createRenderLiveWidgetToolDeclaration = (
  execute?: (input: JsonValue) => Promise<UIMessagePart[]>,
): AgentTool => makeAgentTool({
  name: RENDER_LIVE_WIDGET_TOOL_NAME,
  description: 'Render one strictly offline inline interactive live widget (continuous curve, free dragging, physics simulator, or 3D) ONLY when native controls cannot express it. Never use for tables, basic charts, forms, or progress indicators.',
  parameters: (): InputSchemaObj => renderLiveWidgetInputSchema(),
  needsApproval: false,
  allowsAutoApproval: true,
  execute: execute ?? ((): Promise<UIMessagePart[]> => Promise.resolve([])),
});

export interface GenUiPromptGuidanceOptions {
  hasNativeTool: boolean;
  allowFenceFallback: boolean;
  hasLiveTool?: boolean;
  allowLiveFence?: boolean;
}

/**
 * Exact model-facing guidance derived from K/GenUiNativeContract.kt GenUiCatalog.buildPromptGuidance.
 */
export const buildGenUiPromptGuidance = (opts: GenUiPromptGuidanceOptions): string => {
  const hasNativeTool: boolean = opts.hasNativeTool;
  const allowFenceFallback: boolean = opts.allowFenceFallback;
  const hasLiveTool: boolean = opts.hasLiveTool ?? false;
  const allowLiveFence: boolean = opts.allowLiveFence ?? false;
  if (!hasNativeTool && !allowFenceFallback && !hasLiveTool && !allowLiveFence) return '';
  const primitiveList: string = supportedGenUiRenderKeys().join(', ');
  const lines: string[] = [
    '**Amber Native UI v2**',
    '先用一两句给出结论。闲聊和简单问题只用文字。已有工具结果能直接显示时，别再重抄一张卡。',
  ];
  if (hasNativeTool) {
    lines.push(`用户需要选择、比较、填参、多方案取舍或多段行程时，调用 \`${RENDER_NATIVE_UI_TOOL_NAME}\`。普通表和简单图优先原生。`);
  } else if (allowFenceFallback) {
    lines.push('用户需要选择、比较、填参、多方案取舍时，可用独占行 `genui` JSONL 围栏（首行 `{"v":2,"op":"open","mode":"native","fallback":"..."}`，后续 `patch` 仅操作 `/nodes/{id}`、`/data/{key}`、`/computed/{key}`，末行 `{"op":"seal"}`）。');
  }
  if (hasLiveTool) {
    lines.push(`表单、预算滑块和分栏选择，即使要求更精美，也优先用原生卡片。只有交互本身需要原生控件无法表达的高级图表、连续推演、自由拖动、物理模拟器或 3D，才用 \`${RENDER_LIVE_WIDGET_TOOL_NAME}\`（纯离线 HTML，严禁外网/CDN/inline 事件属性，可选本地 runtime: ["three"]）。`);
  } else if (allowLiveFence) {
    lines.push('只有高级图表、连续推演、自由拖动、模拟器或 3D 且原生控件无法表达时，可用 `genui` 围栏 `mode:"live"`（仅整项 `add /live/html` 与可选 `add /live/runtime`，末行 `seal`）。');
  }
  if (hasLiveTool || allowLiveFence) {
    lines.push('高级图表、物理或 3D 才用 Live。runtime 可选 three/motion/lucide/vchart。用 .a-shell .a-card .a-row .a-kpi .a-btn 和 .a-inline-only/.a-fullscreen-only 分层，图片仅 /media/<mediaRef>。');
  }
  lines.push('每轮最多选一个主交互面，绝不把等待进度做成卡。');
  if (hasNativeTool || allowFenceFallback) {
    lines.push(`可用原语（共 23 个）：${primitiveList}。根节点固定 id="root"，提供非空 fallback，ActionBar 仅允许 submit/ask/reset 并显式声明 fields。`);
    lines.push('可编辑控件写入 /data/<key>，只读公式结果从 /computed/<key> 读取。例如 Slider 绑定 /data/people，显示 computed.total 的 Metric 绑定 /computed/total。');
    lines.push('克制排版，只用 tone/emphasis/variant/icon 枚举。computed 和非根 visibleWhen/disabledWhen 支持 {fn,args}、{ref} 或表达式如 price * qty、qty >= 2。MediaImage.mediaRef 只用本轮图片令牌。');
  }
  if (hasNativeTool || hasLiveTool) {
    lines.push('工具返回失败时，按错误提示修正参数再调用。只有本次调用生成卡片后，才告诉用户卡片已生成。若本轮已有卡片，不要再生成第二张。');
  }
  return lines.join('\n').trim();
};

// ===== Wire Models =====

export interface GenUiSurfaceSnapshot {
  v: number;
  surfaceId: string;
  mode: string;
  revision: number;
  sourceMessageId: string;
  sourceToolCallId?: string | null;
  fallback: string;
  initialHeight?: number | null;
  aspectRatio?: number | null;
  root: string;
  nodes: Record<string, JsonObject>;
  data: Record<string, JsonValue>;
  computed: Record<string, JsonValue>;
  live?: JsonObject | null;
}

export interface GenUiEventReceipt {
  v: number;
  eventId: string;
  surfaceId: string;
  revision: number;
  sourceMessageId: string;
  action: string;
  values: Record<string, JsonValue>;
  derived: Record<string, JsonValue>;
}

export interface GenUiValidationDiagnostics {
  codes: string[];
  byteCount: number;
  fixCount: number;
  elapsedMs: number;
  detail?: string | null;
}

export interface GenUiEvaluationResult {
  values: Record<string, JsonValue>;
  errors: Record<string, string>;
  affectedComputedKeys: string[];
}

export const serializeGenUiSurfaceSnapshot = (snapshot: GenUiSurfaceSnapshot): string => {
  const out: Record<string, JsonValue> = {
    v: snapshot.v,
    surfaceId: snapshot.surfaceId,
    mode: snapshot.mode,
    revision: snapshot.revision,
    sourceMessageId: snapshot.sourceMessageId,
    fallback: snapshot.fallback,
    root: snapshot.root,
    nodes: snapshot.nodes,
    data: snapshot.data,
    computed: snapshot.computed,
  };
  if (snapshot.sourceToolCallId !== undefined && snapshot.sourceToolCallId !== null) {
    out['sourceToolCallId'] = snapshot.sourceToolCallId;
  }
  if (snapshot.initialHeight !== undefined && snapshot.initialHeight !== null) {
    out['initialHeight'] = snapshot.initialHeight;
  }
  if (snapshot.aspectRatio !== undefined && snapshot.aspectRatio !== null) {
    out['aspectRatio'] = snapshot.aspectRatio;
  }
  if (snapshot.live !== undefined && snapshot.live !== null) {
    out['live'] = snapshot.live;
  }
  return JSON.stringify(out);
};

const isJsonObject = (v: JsonValue | undefined): v is JsonObject =>
  v !== null && v !== undefined && typeof v === 'object' && !Array.isArray(v);

export const parseGenUiSurfaceSnapshotObject = (obj: JsonObject): GenUiSurfaceSnapshot | null => {
  const v: JsonValue | undefined = obj['v'];
  const surfaceId: JsonValue | undefined = obj['surfaceId'];
  const fallback: JsonValue | undefined = obj['fallback'];
  if (typeof v !== 'number' || typeof surfaceId !== 'string' || typeof fallback !== 'string') {
    return null;
  }
  const mode: string = typeof obj['mode'] === 'string' ? obj['mode'] : GENUI_MODE_NATIVE;
  const revision: number = typeof obj['revision'] === 'number' && Number.isFinite(obj['revision'])
    ? Math.trunc(obj['revision']) : 1;
  const sourceMessageId: string = typeof obj['sourceMessageId'] === 'string' ? obj['sourceMessageId'] : '';
  const sourceToolCallId: string | null = typeof obj['sourceToolCallId'] === 'string' ? obj['sourceToolCallId'] : null;
  const initialHeight: number | null = typeof obj['initialHeight'] === 'number' && Number.isFinite(obj['initialHeight'])
    ? Math.trunc(obj['initialHeight']) : null;
  const aspectRatio: number | null = typeof obj['aspectRatio'] === 'number' && Number.isFinite(obj['aspectRatio'])
    ? obj['aspectRatio'] : null;
  const root: string = typeof obj['root'] === 'string' ? obj['root'] : GENUI_ROOT_NODE_ID;

  const nodes: Record<string, JsonObject> = {};
  if (isJsonObject(obj['nodes'])) {
    const rawNodes: JsonObject = obj['nodes'];
    for (const key of Object.keys(rawNodes)) {
      const nodeVal: JsonValue | undefined = rawNodes[key];
      if (!isJsonObject(nodeVal)) return null;
      nodes[key] = nodeVal;
    }
  }
  const data: Record<string, JsonValue> = {};
  if (isJsonObject(obj['data'])) {
    const rawData: JsonObject = obj['data'];
    for (const key of Object.keys(rawData)) {
      data[key] = rawData[key];
    }
  }
  const computed: Record<string, JsonValue> = {};
  if (isJsonObject(obj['computed'])) {
    const rawComputed: JsonObject = obj['computed'];
    for (const key of Object.keys(rawComputed)) {
      computed[key] = rawComputed[key];
    }
  }
  const live: JsonObject | null = isJsonObject(obj['live']) ? obj['live'] : null;
  return {
    v: Math.trunc(v),
    surfaceId,
    mode,
    revision,
    sourceMessageId,
    sourceToolCallId,
    fallback,
    initialHeight,
    aspectRatio,
    root,
    nodes,
    data,
    computed,
    live,
  };
};

export const parseGenUiSurfaceSnapshot = (raw: string): GenUiSurfaceSnapshot | null => {
  try {
    const parsed: JsonValue = JSON.parse(raw) as JsonValue;
    if (!isJsonObject(parsed)) return null;
    return parseGenUiSurfaceSnapshotObject(parsed);
  } catch (_err) {
    return null;
  }
};

export const serializeGenUiEventReceipt = (receipt: GenUiEventReceipt): string =>
  JSON.stringify({
    v: receipt.v,
    eventId: receipt.eventId,
    surfaceId: receipt.surfaceId,
    revision: receipt.revision,
    sourceMessageId: receipt.sourceMessageId,
    action: receipt.action,
    values: receipt.values,
    derived: receipt.derived,
  });

export const parseGenUiEventReceiptObject = (obj: JsonObject): GenUiEventReceipt | null => {
  const v: JsonValue | undefined = obj['v'];
  const eventId: JsonValue | undefined = obj['eventId'];
  const surfaceId: JsonValue | undefined = obj['surfaceId'];
  const revision: JsonValue | undefined = obj['revision'];
  const sourceMessageId: JsonValue | undefined = obj['sourceMessageId'];
  const action: JsonValue | undefined = obj['action'];
  if (
    typeof v !== 'number' || typeof eventId !== 'string' || typeof surfaceId !== 'string' ||
    typeof revision !== 'number' || typeof sourceMessageId !== 'string' || typeof action !== 'string'
  ) {
    return null;
  }
  const values: Record<string, JsonValue> = {};
  if (isJsonObject(obj['values'])) {
    for (const key of Object.keys(obj['values'])) {
      values[key] = obj['values'][key];
    }
  }
  const derived: Record<string, JsonValue> = {};
  if (isJsonObject(obj['derived'])) {
    for (const key of Object.keys(obj['derived'])) {
      derived[key] = obj['derived'][key];
    }
  }
  return {
    v: Math.trunc(v),
    eventId,
    surfaceId,
    revision: Math.trunc(revision),
    sourceMessageId,
    action,
    values,
    derived,
  };
};

export const parseGenUiEventReceipt = (raw: string): GenUiEventReceipt | null => {
  try {
    const parsed: JsonValue = JSON.parse(raw) as JsonValue;
    if (!isJsonObject(parsed)) return null;
    return parseGenUiEventReceiptObject(parsed);
  } catch (_err) {
    return null;
  }
};

/**
 * Dual-reads `amber.genui.surface` from message part metadata: accepts canonical JSON string AND object.
 */
export const readGenUiSurfaceRawFromMetadata = (metadata: JsonObject | null | undefined): string | null => {
  if (metadata === null || metadata === undefined) return null;
  const raw: JsonValue | undefined = metadata[GENUI_SURFACE_METADATA_KEY];
  if (typeof raw === 'string') {
    const trimmed: string = raw.trim();
    return trimmed.length > 0 ? trimmed : null;
  }
  if (isJsonObject(raw)) {
    return JSON.stringify(raw);
  }
  return null;
};

/**
 * Dual-reads `amber.genui.event` from user message part metadata: accepts canonical JSON string AND object.
 */
export const readGenUiEventFromMetadata = (metadata: JsonObject | null | undefined): GenUiEventReceipt | null => {
  if (metadata === null || metadata === undefined) return null;
  const raw: JsonValue | undefined = metadata[GENUI_EVENT_METADATA_KEY];
  if (typeof raw === 'string') {
    return parseGenUiEventReceipt(raw);
  }
  if (isJsonObject(raw)) {
    return parseGenUiEventReceiptObject(raw);
  }
  return null;
};

export const mergeGenUiSurfaceMetadata = (
  existing: JsonObject | null,
  surfaceJson: string,
): JsonObject => {
  const next: JsonObject = {};
  if (existing !== null) {
    for (const key of Object.keys(existing)) {
      next[key] = existing[key];
    }
  }
  next[GENUI_SURFACE_METADATA_KEY] = surfaceJson;
  return next;
};

export const removeGenUiSurfaceMetadata = (existing: JsonObject | null): JsonObject | null => {
  if (existing === null || existing[GENUI_SURFACE_METADATA_KEY] === undefined) return existing;
  const next: JsonObject = {};
  let count: number = 0;
  for (const key of Object.keys(existing)) {
    if (key === GENUI_SURFACE_METADATA_KEY) continue;
    next[key] = existing[key];
    count++;
  }
  return count > 0 ? next : null;
};

// ===== Formula Engine (1:1 port of K/GenUiNativeContract.kt GenUiFormulaEngine) =====

interface FormulaAnalysis {
  dependencies: string[];
  opCount: number;
  maxDepth: number;
  error: string | null;
}

const MAX_SAFE_INTEGER_VALUE: number = 9_007_199_254_740_991;

const isValidRefPath = (path: string): boolean => {
  const parts: string[] = path.split('/');
  if (parts.length !== 3 || parts[0].length !== 0) return false;
  const root: string = parts[1];
  const key: string = parts[2];
  return (root === 'data' || root === 'computed') && isValidGenUiIdentifier(key);
};

const isValidFormulaArity = (fn: string, count: number): boolean => {
  if (['neq', 'gt', 'gte', 'lt', 'lte', 'percent'].includes(fn)) return count === 2;
  if (['and', 'or', 'sum', 'avg'].includes(fn)) return count >= 1;
  if (fn === 'not') return count === 1;
  if (fn === 'clamp') return count === 3;
  if (fn === 'add' || fn === 'mul' || fn === 'min' || fn === 'max') return count >= 1;
  if (fn === 'sub' || fn === 'div' || fn === 'eq') return count === 2;
  if (fn === 'round') return count >= 1 && count <= 2;
  if (fn === 'count') return count === 1;
  if (fn === 'if') return count === 3;
  return false;
};

const analyzeFormula = (expr: JsonValue, depth: number): FormulaAnalysis => {
  if (depth > GENUI_MAX_FORMULA_DEPTH) {
    return { dependencies: [], opCount: 0, maxDepth: depth, error: 'formula_depth_exceeded' };
  }
  if (expr === null) {
    return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_null_literal' };
  }
  if (typeof expr === 'number') {
    if (!Number.isFinite(expr)) {
      return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_non_finite_constant' };
    }
    return { dependencies: [], opCount: 1, maxDepth: depth, error: null };
  }
  if (typeof expr === 'boolean' || typeof expr === 'string') {
    return { dependencies: [], opCount: 1, maxDepth: depth, error: null };
  }
  if (Array.isArray(expr)) {
    return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_array_not_allowed' };
  }
  const obj: JsonObject = expr;
  const keys: string[] = Object.keys(obj);
  const refVal: JsonValue | undefined = obj['ref'];
  const fnVal: JsonValue | undefined = obj['fn'];
  if (typeof refVal === 'string' && keys.length === 1) {
    if (!isValidRefPath(refVal)) {
      return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_invalid_ref' };
    }
    return { dependencies: [refVal], opCount: 1, maxDepth: depth, error: null };
  }
  if (typeof fnVal === 'string') {
    if (!GENUI_ALLOWED_FORMULA_FUNCTIONS.has(fnVal)) {
      return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_unknown_fn' };
    }
    for (const k of keys) {
      if (k !== 'fn' && k !== 'args') {
        return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_invalid_keys' };
      }
    }
    const argsVal: JsonValue | undefined = obj['args'];
    if (!Array.isArray(argsVal)) {
      return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_missing_args' };
    }
    if (!isValidFormulaArity(fnVal, argsVal.length)) {
      return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_invalid_arity' };
    }
    const depSet = new Set<string>();
    let totalOps: number = 1;
    let maxD: number = depth;
    for (const arg of argsVal) {
      const sub: FormulaAnalysis = analyzeFormula(arg, depth + 1);
      if (sub.error !== null) return sub;
      for (const d of sub.dependencies) depSet.add(d);
      totalOps += sub.opCount;
      if (sub.maxDepth > maxD) maxD = sub.maxDepth;
      if (totalOps > GENUI_MAX_FORMULA_OPS) {
        return { dependencies: Array.from(depSet), opCount: totalOps, maxDepth: maxD, error: 'formula_ops_exceeded' };
      }
    }
    return { dependencies: Array.from(depSet), opCount: totalOps, maxDepth: maxD, error: null };
  }
  return { dependencies: [], opCount: 1, maxDepth: depth, error: 'formula_invalid_node' };
};

interface TopologicalResult {
  order: string[];
  cyclic: Set<string>;
}

const topologicalOrder = (
  keys: string[],
  computedDeps: Map<string, Set<string>>,
): TopologicalResult => {
  const keySet = new Set<string>(keys);
  const inDegree = new Map<string, number>();
  const dependents = new Map<string, string[]>();
  for (const k of keys) {
    inDegree.set(k, 0);
    dependents.set(k, []);
  }
  for (const k of keys) {
    const deps: Set<string> | undefined = computedDeps.get(k);
    if (deps !== undefined) {
      deps.forEach((dep: string): void => {
        if (keySet.has(dep)) {
          inDegree.set(k, (inDegree.get(k) ?? 0) + 1);
          dependents.get(dep)?.push(k);
        }
      });
    }
  }
  const queue: string[] = [];
  for (const k of keys) {
    if ((inDegree.get(k) ?? 0) === 0) queue.push(k);
  }
  const order: string[] = [];
  let head: number = 0;
  while (head < queue.length) {
    const current: string = queue[head++];
    order.push(current);
    const nexts: string[] = dependents.get(current) ?? [];
    for (const next of nexts) {
      const updated: number = (inDegree.get(next) ?? 0) - 1;
      inDegree.set(next, updated);
      if (updated === 0) queue.push(next);
    }
  }
  const orderSet = new Set<string>(order);
  const cyclic = new Set<string>();
  for (const k of keys) {
    if (!orderSet.has(k)) cyclic.add(k);
  }
  return { order, cyclic };
};

const normalizeNumber = (value: number): number | null => {
  if (!Number.isFinite(value) || Math.abs(value) > MAX_SAFE_INTEGER_VALUE) return null;
  if (Object.is(value, -0)) return 0;
  return value;
};

// IEEE 754 round-half-to-even ("半数取偶"), matching Kotlin kotlin.math.round(Double).
const roundHalfToEven = (x: number): number => {
  const floorVal: number = Math.floor(x);
  const diff: number = x - floorVal;
  if (diff < 0.5) return floorVal;
  if (diff > 0.5) return floorVal + 1;
  return floorVal % 2 === 0 ? floorVal : floorVal + 1;
};

const deepJsonEquals = (a: JsonValue, b: JsonValue): boolean => {
  if (typeof a === 'number' && typeof b === 'number') {
    return Math.abs(a - b) < 1e-9;
  }
  if (a === b) return true;
  if (a === null || b === null || typeof a !== typeof b) return false;
  if (Array.isArray(a) && Array.isArray(b)) {
    if (a.length !== b.length) return false;
    for (let i: number = 0; i < a.length; i++) {
      if (!deepJsonEquals(a[i], b[i])) return false;
    }
    return true;
  }
  if (isJsonObject(a) && isJsonObject(b)) {
    const ka: string[] = Object.keys(a);
    const kb: string[] = Object.keys(b);
    if (ka.length !== kb.length) return false;
    for (const k of ka) {
      if (!(k in b) || !deepJsonEquals(a[k], b[k])) return false;
    }
    return true;
  }
  return false;
};

const resolveFormulaRef = (
  path: string,
  data: Record<string, JsonValue>,
  computedValues: Record<string, JsonValue>,
  computedErrors: Record<string, string>,
): JsonValue | undefined => {
  if (path.startsWith('/data/')) {
    const key: string = path.slice('/data/'.length);
    if (!Object.prototype.hasOwnProperty.call(data, key)) return undefined;
    const raw: JsonValue = data[key];
    if (raw === null) return null;
    if (typeof raw === 'number') {
      const normalized: number | null = normalizeNumber(raw);
      return normalized === null ? undefined : normalized;
    }
    return raw;
  }
  if (path.startsWith('/computed/')) {
    const key: string = path.slice('/computed/'.length);
    if (key in computedErrors || !Object.prototype.hasOwnProperty.call(computedValues, key)) return undefined;
    return computedValues[key];
  }
  return undefined;
};

const evalFormulaNumber = (
  expr: JsonValue,
  data: Record<string, JsonValue>,
  computedValues: Record<string, JsonValue>,
  computedErrors: Record<string, string>,
): number | null => {
  const val: JsonValue | undefined = evalFormulaNode(expr, data, computedValues, computedErrors);
  if (typeof val !== 'number' || !Number.isFinite(val)) return null;
  return val;
};

const evalFormulaNode = (
  expr: JsonValue,
  data: Record<string, JsonValue>,
  computedValues: Record<string, JsonValue>,
  computedErrors: Record<string, string>,
): JsonValue | undefined => {
  if (expr === null) return undefined;
  if (typeof expr === 'number') {
    const normalized: number | null = normalizeNumber(expr);
    return normalized === null ? undefined : normalized;
  }
  if (typeof expr === 'boolean' || typeof expr === 'string') {
    return expr;
  }
  if (!isJsonObject(expr)) return undefined;
  const refVal: JsonValue | undefined = expr['ref'];
  if (typeof refVal === 'string') {
    return resolveFormulaRef(refVal, data, computedValues, computedErrors);
  }
  const fnVal: JsonValue | undefined = expr['fn'];
  const argsVal: JsonValue | undefined = expr['args'];
  if (typeof fnVal !== 'string' || !Array.isArray(argsVal)) return undefined;

  switch (fnVal) {
    case 'add': {
      let sum: number = 0;
      for (const arg of argsVal) {
        const v: number | null = evalFormulaNumber(arg, data, computedValues, computedErrors);
        if (v === null) return undefined;
        sum += v;
        if (Math.abs(sum) > MAX_SAFE_INTEGER_VALUE) return undefined;
      }
      const norm: number | null = normalizeNumber(sum);
      return norm === null ? undefined : norm;
    }
    case 'sub': {
      const a: number | null = evalFormulaNumber(argsVal[0], data, computedValues, computedErrors);
      const b: number | null = evalFormulaNumber(argsVal[1], data, computedValues, computedErrors);
      if (a === null || b === null) return undefined;
      const norm: number | null = normalizeNumber(a - b);
      return norm === null ? undefined : norm;
    }
    case 'mul': {
      let prod: number = 1;
      for (const arg of argsVal) {
        const v: number | null = evalFormulaNumber(arg, data, computedValues, computedErrors);
        if (v === null) return undefined;
        prod *= v;
        if (Math.abs(prod) > MAX_SAFE_INTEGER_VALUE) return undefined;
      }
      const norm: number | null = normalizeNumber(prod);
      return norm === null ? undefined : norm;
    }
    case 'div': {
      const a: number | null = evalFormulaNumber(argsVal[0], data, computedValues, computedErrors);
      const b: number | null = evalFormulaNumber(argsVal[1], data, computedValues, computedErrors);
      if (a === null || b === null || b === 0) return undefined;
      const norm: number | null = normalizeNumber(a / b);
      return norm === null ? undefined : norm;
    }
    case 'min': {
      let best: number | null = null;
      for (const arg of argsVal) {
        const v: number | null = evalFormulaNumber(arg, data, computedValues, computedErrors);
        if (v === null) return undefined;
        best = best === null ? v : Math.min(best, v);
      }
      if (best === null) return undefined;
      const norm: number | null = normalizeNumber(best);
      return norm === null ? undefined : norm;
    }
    case 'max': {
      let best: number | null = null;
      for (const arg of argsVal) {
        const v: number | null = evalFormulaNumber(arg, data, computedValues, computedErrors);
        if (v === null) return undefined;
        best = best === null ? v : Math.max(best, v);
      }
      if (best === null) return undefined;
      const norm: number | null = normalizeNumber(best);
      return norm === null ? undefined : norm;
    }
    case 'round': {
      const v: number | null = evalFormulaNumber(argsVal[0], data, computedValues, computedErrors);
      if (v === null) return undefined;
      let digits: number = 0;
      if (argsVal.length === 2) {
        const d: number | null = evalFormulaNumber(argsVal[1], data, computedValues, computedErrors);
        if (d === null) return undefined;
        digits = Math.min(6, Math.max(0, Math.trunc(d)));
      }
      const factor: number = Math.pow(10, digits);
      const scaled: number = v * factor;
      if (!Number.isFinite(scaled)) return undefined;
      const norm: number | null = normalizeNumber(roundHalfToEven(scaled) / factor);
      return norm === null ? undefined : norm;
    }
    case 'count': {
      const target: JsonValue | undefined = evalFormulaNode(argsVal[0], data, computedValues, computedErrors);
      if (target === undefined || target === null) return undefined;
      if (Array.isArray(target)) return target.length;
      if (typeof target === 'string') return target.length;
      if (isJsonObject(target)) return Object.keys(target).length;
      return undefined;
    }
    case 'not':
    case 'and':
    case 'or': {
      for (const arg of argsVal) {
        const value = evalFormulaNode(arg, data, computedValues, computedErrors);
        if (value === undefined) return undefined;
        if (fnVal === 'not') return !value;
        if (Boolean(value) === (fnVal === 'or')) return Boolean(value);
      }
      return fnVal === 'and';
    }
    case 'gt':
    case 'gte':
    case 'lt':
    case 'lte':
    case 'clamp':
    case 'percent':
    case 'sum':
    case 'avg': {
      const values = argsVal.map((arg: JsonValue) => evalFormulaNode(arg, data, computedValues, computedErrors));
      const numbers = values.length === 1 && Array.isArray(values[0]) ? values[0] : values;
      let sum = 0;
      for (const value of numbers) {
        if (typeof value !== 'number' || normalizeNumber(value) === null) return undefined;
        sum += value;
      }
      if (fnVal === 'sum') return normalizeNumber(sum) ?? undefined;
      if (fnVal === 'avg') return normalizeNumber(sum / numbers.length) ?? undefined;
      const a = numbers[0] as number;
      const b = numbers[1] as number;
      if (fnVal === 'gt') return a > b;
      if (fnVal === 'gte') return a >= b;
      if (fnVal === 'lt') return a < b;
      if (fnVal === 'lte') return a <= b;
      if (fnVal === 'percent') return b === 0 ? 0 : normalizeNumber(a / b * 100) ?? undefined;
      const hi = numbers[2] as number;
      return b > hi ? undefined : Math.min(hi, Math.max(b, a));
    }
    case 'neq':
    case 'eq': {
      const a: JsonValue | undefined = evalFormulaNode(argsVal[0], data, computedValues, computedErrors);
      const b: JsonValue | undefined = evalFormulaNode(argsVal[1], data, computedValues, computedErrors);
      if (a === undefined || b === undefined) return undefined;
      return fnVal === 'eq' ? deepJsonEquals(a, b) : !deepJsonEquals(a, b);
    }
    case 'if': {
      const cond: JsonValue | undefined = evalFormulaNode(argsVal[0], data, computedValues, computedErrors);
      if (typeof cond !== 'boolean') return undefined;
      // Short-circuit: only evaluate the selected branch.
      return evalFormulaNode(cond ? argsVal[1] : argsVal[2], data, computedValues, computedErrors);
    }
    default:
      return undefined;
  }
};

export const genUiCondition = (
  expr: JsonValue | undefined, data: JsonObject, values: JsonObject, errors: Record<string, string>, fallback: boolean,
): boolean => {
  if (expr === undefined || validateGenUiFormula(expr) !== null) return fallback;
  const result = evalFormulaNode(expr, data, values, errors);
  return result === undefined ? fallback : Boolean(result);
};

export const validateGenUiFormula = (expr: JsonValue): string | null =>
  analyzeFormula(expr, 1).error;

export const hasGenUiFormulaCycle = (computed: Record<string, JsonValue>): boolean => {
  const keys: string[] = Object.keys(computed);
  const deps = new Map<string, Set<string>>();
  for (const key of keys) {
    const analysis: FormulaAnalysis = analyzeFormula(computed[key], 1);
    const cDeps = new Set<string>();
    for (const ref of analysis.dependencies) {
      if (ref.startsWith('/computed/')) {
        cDeps.add(ref.slice('/computed/'.length));
      }
    }
    deps.set(key, cDeps);
  }
  return topologicalOrder(keys, deps).cyclic.size > 0;
};

export const getGenUiFormulaDataDependencies = (
  computed: Record<string, JsonValue>,
  targetKey: string,
): Set<string> => {
  const visitedComputed = new Set<string>();
  const dataKeys = new Set<string>();
  const walk = (key: string): void => {
    if (visitedComputed.has(key) || !(key in computed)) return;
    visitedComputed.add(key);
    const analysis: FormulaAnalysis = analyzeFormula(computed[key], 1);
    for (const ref of analysis.dependencies) {
      if (ref.startsWith('/data/')) {
        dataKeys.add(ref.slice('/data/'.length));
      } else if (ref.startsWith('/computed/')) {
        walk(ref.slice('/computed/'.length));
      }
    }
  };
  walk(targetKey);
  return dataKeys;
};

export const evaluateGenUiFormulas = (
  data: Record<string, JsonValue>,
  computed: Record<string, JsonValue>,
  previousValues: Record<string, JsonValue> = {},
  previousErrors: Record<string, string> = {},
  changedDataKeys: ReadonlySet<string> | null = null,
): GenUiEvaluationResult => {
  const keys: string[] = Object.keys(computed);
  if (keys.length === 0) {
    return { values: {}, errors: {}, affectedComputedKeys: [] };
  }

  const analyses = new Map<string, FormulaAnalysis>();
  const computedDeps = new Map<string, Set<string>>();
  const reverseDataDeps = new Map<string, Set<string>>();
  const reverseComputedDeps = new Map<string, Set<string>>();

  for (const key of keys) {
    const analysis: FormulaAnalysis = analyzeFormula(computed[key], 1);
    analyses.set(key, analysis);
    const cDeps = new Set<string>();
    for (const ref of analysis.dependencies) {
      if (ref.startsWith('/data/')) {
        const dataKey: string = ref.slice('/data/'.length);
        let set: Set<string> | undefined = reverseDataDeps.get(dataKey);
        if (set === undefined) {
          set = new Set<string>();
          reverseDataDeps.set(dataKey, set);
        }
        set.add(key);
      } else if (ref.startsWith('/computed/')) {
        const depKey: string = ref.slice('/computed/'.length);
        cDeps.add(depKey);
        let set: Set<string> | undefined = reverseComputedDeps.get(depKey);
        if (set === undefined) {
          set = new Set<string>();
          reverseComputedDeps.set(depKey, set);
        }
        set.add(key);
      }
    }
    computedDeps.set(key, cDeps);
  }

  const topo: TopologicalResult = topologicalOrder(keys, computedDeps);
  const keysToEvaluate = new Set<string>();
  if (changedDataKeys === null) {
    for (const k of keys) keysToEvaluate.add(k);
  } else {
    const queue: string[] = [];
    changedDataKeys.forEach((dataKey: string): void => {
      const targets: Set<string> | undefined = reverseDataDeps.get(dataKey);
      if (targets !== undefined) {
        targets.forEach((t: string): void => {
          if (!keysToEvaluate.has(t)) {
            keysToEvaluate.add(t);
            queue.push(t);
          }
        });
      }
    });
    topo.cyclic.forEach((cyclic: string): void => {
      if (!keysToEvaluate.has(cyclic)) {
        keysToEvaluate.add(cyclic);
        queue.push(cyclic);
      }
    });
    let head: number = 0;
    while (head < queue.length) {
      const cur: string = queue[head++];
      const deps: Set<string> | undefined = reverseComputedDeps.get(cur);
      if (deps !== undefined) {
        deps.forEach((dependent: string): void => {
          if (!keysToEvaluate.has(dependent)) {
            keysToEvaluate.add(dependent);
            queue.push(dependent);
          }
        });
      }
    }
  }

  const outValues: Record<string, JsonValue> = {};
  const outErrors: Record<string, string> = {};
  for (const k of keys) {
    if (k in previousValues) outValues[k] = previousValues[k];
    if (k in previousErrors) outErrors[k] = previousErrors[k];
  }

  const evaluatedOrder: string[] = [];
  for (const key of topo.order) {
    if (!keysToEvaluate.has(key)) continue;
    evaluatedOrder.push(key);
    const analysis: FormulaAnalysis | undefined = analyses.get(key);
    if (analysis !== undefined && analysis.error !== null) {
      delete outValues[key];
      outErrors[key] = GENUI_FORMULA_ERROR_DISPLAY_TEXT;
      continue;
    }
    const evalValue: JsonValue | undefined = evalFormulaNode(computed[key], data, outValues, outErrors);
    if (evalValue === undefined) {
      delete outValues[key];
      outErrors[key] = GENUI_FORMULA_ERROR_DISPLAY_TEXT;
    } else {
      delete outErrors[key];
      outValues[key] = evalValue;
    }
  }

  topo.cyclic.forEach((cyclic: string): void => {
    if (keysToEvaluate.has(cyclic) || !(cyclic in outErrors)) {
      delete outValues[cyclic];
      outErrors[cyclic] = GENUI_FORMULA_ERROR_DISPLAY_TEXT;
      if (!evaluatedOrder.includes(cyclic)) evaluatedOrder.push(cyclic);
    }
  });

  return {
    values: outValues,
    errors: outErrors,
    affectedComputedKeys: evaluatedOrder,
  };
};

// ===== Event Confirmation / Receipt Filtering (Contract W2 §零 DDL、历史与提交) =====

export interface GenUiSubmissionPayload {
  summaryText: string;
  receipt: GenUiEventReceipt;
  receiptJson: string;
}

/**
 * Computes visible `/data/{key}` bindings for interactive inputs (excluding Tabs & static Text)
 * and visible `/computed/{key}` bindings so `submit`/`ask` only emit allowed fields & derived values.
 */
export const collectVisibleGenUiBindings = (
  snapshot: GenUiSurfaceSnapshot,
  draft: JsonObject = snapshot.data,
  result: GenUiEvaluationResult = evaluateGenUiFormulas(draft, snapshot.computed),
): { visibleInputDataKeys: Set<string>; visibleComputedKeys: Set<string> } => {
  const visibleInputDataKeys = new Set<string>();
  const visibleComputedKeys = new Set<string>();
  const visited = new Set<string>();

  const walk = (nodeId: string): void => {
    if (visited.has(nodeId)) return;
    visited.add(nodeId);
    const node: JsonObject | undefined = snapshot.nodes[nodeId];
    if (node === undefined || !genUiCondition(node['visibleWhen'], draft, result.values, result.errors, true)) return;
    const typeName: string = typeof node['type'] === 'string' ? node['type'] : '';
    const spec: GenUiPrimitiveSpec | null = genUiPrimitiveFromWireName(typeName);
    const bind: string | null = typeof node['bind'] === 'string' ? node['bind'] : null;

    if (spec !== null) {
      if (spec.category === 'INPUT' && bind !== null && bind.startsWith('/data/')) {
        visibleInputDataKeys.add(bind.slice('/data/'.length));
      } else if (spec.category === 'DISPLAY' && bind !== null && bind.startsWith('/computed/')) {
        visibleComputedKeys.add(bind.slice('/computed/'.length));
      }
      if (spec.wireName === 'Tabs' && Array.isArray(node['tabs'])) {
        for (const tab of node['tabs']) {
          if (isJsonObject(tab) && typeof tab['child'] === 'string') {
            walk(tab['child']);
          }
        }
      } else if (Array.isArray(node['children'])) {
        for (const child of node['children']) {
          if (typeof child === 'string') walk(child);
        }
      }
    }
  };
  walk(snapshot.root);
  return { visibleInputDataKeys, visibleComputedKeys };
};

export const buildGenUiEventSubmission = (
  snapshot: GenUiSurfaceSnapshot,
  action: 'submit' | 'ask',
  actionLabel: string,
  declaredFields: string[],
  draftData: Record<string, JsonValue>,
  evalResult: GenUiEvaluationResult,
  eventId: string,
): GenUiSubmissionPayload | null => {
  const { visibleInputDataKeys, visibleComputedKeys } = collectVisibleGenUiBindings(snapshot, draftData, evalResult);

  // Check if any displayed computed key has an error -> block confirmation
  let blockedByFormulaError: boolean = false;
  visibleComputedKeys.forEach((ck: string): void => {
    if (ck in evalResult.errors) blockedByFormulaError = true;
  });
  if (blockedByFormulaError) return null;

  const allowedFields = new Set<string>();
  const values: Record<string, JsonValue> = {};
  for (const field of declaredFields) {
    if (visibleInputDataKeys.has(field) && field in draftData) {
      allowedFields.add(field);
      values[field] = draftData[field];
    }
  }

  // Excluded data keys: any data key NOT in allowedFields (e.g. non-submitted or hidden/Tabs keys)
  const excludedDataKeys = new Set<string>();
  for (const dk of Object.keys(snapshot.data)) {
    if (!allowedFields.has(dk)) excludedDataKeys.add(dk);
  }

  const derived: Record<string, JsonValue> = {};
  visibleComputedKeys.forEach((ck: string): void => {
    if (!(ck in evalResult.values)) return;
    const deps: Set<string> = getGenUiFormulaDataDependencies(snapshot.computed, ck);
    let dependsOnExcluded: boolean = false;
    deps.forEach((dk: string): void => {
      if (excludedDataKeys.has(dk)) dependsOnExcluded = true;
    });
    if (!dependsOnExcluded) {
      derived[ck] = evalResult.values[ck];
    }
  });

  const summaryParts: string[] = [];
  for (const key of Object.keys(values)) {
    const val: JsonValue = values[key];
    const display: string = Array.isArray(val) ? val.map((v: JsonValue): string => String(v)).join('、') : String(val);
    summaryParts.push(`${key}: ${display}`);
  }
  for (const key of Object.keys(derived)) {
    summaryParts.push(`${key}: ${String(derived[key])}`);
  }
  const summaryText: string = summaryParts.length > 0
    ? `${actionLabel}（${summaryParts.join('；')}）`
    : actionLabel;

  const receipt: GenUiEventReceipt = {
    v: GENUI_PROTOCOL_VERSION,
    eventId,
    surfaceId: snapshot.surfaceId,
    revision: snapshot.revision,
    sourceMessageId: snapshot.sourceMessageId,
    action,
    values,
    derived,
  };
  return {
    summaryText,
    receipt,
    receiptJson: serializeGenUiEventReceipt(receipt),
  };
};
