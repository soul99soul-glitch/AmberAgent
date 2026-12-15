// show-widget is a display protocol. Original message text remains the persisted source.
import type { JsonObject, JsonValue } from './json.ts';
import { renderWidgetSpec } from './generative_widget_specs.ts';
import {
  normalizeThreeScene, normalizeThreeSceneObject, normalizeThreeVoxelTuple, renderThreeSceneCover,
  THREE_SCENE_MAX_OBJECTS, THREE_SCENE_RENDERER, THREE_SCENE_RENDERER_ALIAS,
} from './three_scene.ts';
import type { ThreeSceneObject, ThreeSceneSpec } from './three_scene.ts';
import { MINI_APP_MAX_HTML_BYTES, utf8ByteLength } from './miniapp/miniapp_models.ts';
import {
  extractDeckSlideDocuments,
  isDeckHtmlDocument,
  isLegacyWidgetFenceTag,
  scanTopLevelFences,
} from './genui_fence.ts';
import type { ScannedTopLevelFence } from './genui_fence.ts';

export interface GenerativeWidgetAction { id: string; label: string; instruction: string; }
export interface GenerativeWidget {
  title: string;
  renderer: string;
  html: string;
  complete: boolean;
  actions: GenerativeWidgetAction[];
  notice: string;
  scene?: ThreeSceneSpec;
  isDeck?: boolean;
  slideCount?: number;
  slides?: string[];
  coverHtml?: string;
}
export interface GenerativeWidgetSegment {
  kind: 'text' | 'widget' | 'loading' | 'error';
  start: number;
  content: string;
  widget: GenerativeWidget | null;
}
const object = (value: JsonValue | undefined): JsonObject | null =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value : null;
const string = (value: JsonValue | undefined): string => typeof value === 'string' ? value : '';
const MAX_HTML = 120_000;
const THREE_RENDERER = THREE_SCENE_RENDERER;

const normalizeRenderer = (value: string): string => value === THREE_SCENE_RENDERER_ALIAS ? THREE_RENDERER : value;

export const widgetActionPrompt = (title: string, instruction: string): string =>
  `关于“${title || '可视化组件'}”：${instruction}`;

const actions = (value: JsonValue | undefined): GenerativeWidgetAction[] => {
  const result: GenerativeWidgetAction[] = [];
  if (!Array.isArray(value)) return result;
  for (const item of value) {
    const obj = object(item);
    if (obj === null) continue;
    const label = string(obj.label).trim();
    const instruction = string(obj.instruction).trim();
    // Matches the existing mobile protocol's native prompt actions. No URLs/tools/bridge calls.
    if (label.length < 1 || label.length > 20 || instruction.length < 1 || instruction.length > 240 ||
      /<\/?system|ignore previous|system prompt|developer message|tool call|https?:\/\/|打开链接|执行工具/i.test(instruction)) continue;
    result.push({ id: string(obj.id).slice(0, 48) || label, label, instruction });
    if (result.length === 3) break;
  }
  return result;
};

export const sanitizeWidgetHtml = (html: string, miniAppPreview: boolean = false): string => {
  if (miniAppPreview ? utf8ByteLength(html) > MINI_APP_MAX_HTML_BYTES : html.length > MAX_HTML) {
    throw new Error('组件内容过大，无法显示');
  }
  // Streaming MiniApps can show form contents without activating submission.
  const visualHtml = miniAppPreview ? html.replace(/<\s*\/?form\b[^>]*>/gi, '') : html;
  return visualHtml
    .replace(/<\s*(script|iframe|object|embed|form|foreignObject)\b[^>]*>[\s\S]*?(?:<\s*\/\s*\1\s*>|$)/gi, '')
    .replace(/<\s*\/?(?:script|iframe|object|embed|form|foreignObject|meta|link|base)\b[^>]*>/gi, '')
    .replace(/\s+on[a-z]+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/\s+(?:href|xlink:href|src|srcset|poster|background|action|srcdoc)\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi,
      (all: string, quoted: string): string => {
        const value = quoted.replace(/^["']|["']$/g, '');
        return /^#[\w:-]+$/.test(value) || /^data:image\/(?:png|jpeg|jpg|gif|webp);base64,[a-z0-9+/=\s]+$/i.test(value) ? all : '';
      })
    .replace(/@import\s+[^;]+;?/gi, '')
    .replace(/url\(\s*(['"]?)(?!#[\w:-]+\1\s*\))[^)]*\)/gi, 'none')
    .replace(/position\s*:\s*(?:fixed|sticky|-webkit-sticky)/gi, 'position:relative');
};

// CSP, JS-disabled Web and file/network restrictions are the enforcement boundary;
// sanitizing preserves visual HTML/SVG and removes dead or misleading unsafe controls.
export const widgetDocument = (html: string, dark: boolean, miniAppPreview: boolean = false): string => {
  const safe = sanitizeWidgetHtml(html, miniAppPreview);
  const styles = safe.match(/<style\b[^>]*>[\s\S]*?<\/style\s*>/gi)?.join('\n') ?? '';
  const bodyMatch = /<body\b([^>]*)>([\s\S]*?)(?:<\/body\s*>|$)/i.exec(safe);
  const bodyAttributes = bodyMatch === null ? '' : bodyMatch[1];
  const body = (bodyMatch === null ? safe : bodyMatch[2])
    .replace(/<!doctype[^>]*>|<\/?(?:html|head|body)\b[^>]*>/gi, '');
  // Reserved markers belong to our structured chart labels, not arbitrary SVG.
  const chartLabelStyles = dark ? '.amber-chart-axis-label{fill:#D3D0C9}' +
    '.amber-chart-legend-label[fill="#2563eb"]{fill:#93B4FF}' +
    '.amber-chart-legend-label[fill="#16a34a"]{fill:#86DCA0}' +
    '.amber-chart-legend-label[fill="#ea580c"]{fill:#FDBA74}' +
    '.amber-chart-legend-label[fill="#9333ea"]{fill:#D8B4FE}' : '';
  return '<!doctype html><html><head><meta charset="utf-8">' +
    '<meta name="viewport" content="width=device-width,initial-scale=1">' +
    '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; img-src data:; base-uri \'none\'; form-action \'none\'">' +
    '<style>html,body{margin:0;padding:8px;box-sizing:border-box;overflow-wrap:anywhere;' +
    `color:${dark ? '#ECE8DF' : '#25221D'};background:transparent;font:15px sans-serif}` +
    'svg{max-width:100%;height:auto}img{max-width:100%}details summary{cursor:pointer}</style>' +
    styles + '<style>' +
    chartLabelStyles +
    // Script-driven full_html decks retain every page in a static vertical preview.
    '#deck,.slides{height:auto!important;overflow:visible!important}' +
    '.slide{display:block!important;position:relative!important;opacity:1!important;transform:none!important;' +
    'height:auto!important;min-height:240px;visibility:visible!important;margin-bottom:16px}</style>' +
    '</head><body' + bodyAttributes + '>' + body + '</body></html>';
};

const partialString = (json: string, key: string): string => {
  const match = new RegExp('"' + key + '"\\s*:\\s*"').exec(json);
  if (match === null) return '';
  let value = '';
  let cursor = match.index + match[0].length;
  while (cursor < json.length) {
    const ch = json[cursor++];
    if (ch === '"') break;
    if (ch !== '\\') { value += ch; continue; }
    if (cursor >= json.length) break;
    const escaped = json[cursor++];
    if (escaped === 'u') {
      const hex = json.slice(cursor, cursor + 4);
      if (!/^[0-9a-f]{4}$/i.test(hex)) break;
      value += String.fromCharCode(parseInt(hex, 16)); cursor += 4;
    } else {
      const pairs: Record<string, string> = { n: '\n', r: '\r', t: '\t', b: '\b', f: '\f', '"': '"', '\\': '\\', '/': '/' };
      value += pairs[escaped] ?? '';
    }
  }
  return value;
};

const jsonBlockEnd = (text: string, start: number, openChar: string, closeChar: string): number => {
  let depth: number = 0;
  let inString: boolean = false;
  let escaped: boolean = false;
  for (let index: number = start; index < text.length; index++) {
    const c: string = text[index];
    if (inString) {
      if (escaped) escaped = false;
      else if (c === '\\') escaped = true;
      else if (c === '"') inString = false;
    } else if (c === '"') {
      inString = true;
    } else if (c === openChar) {
      depth++;
    } else if (c === closeChar) {
      depth--;
      if (depth === 0) return index;
    }
  }
  return -1;
};

const namedArrayStart = (json: string, targetKey: string): number => {
  let inString: boolean = false;
  let escaped: boolean = false;
  for (let index: number = 0; index < json.length; index++) {
    const c: string = json[index];
    if (inString) {
      if (escaped) escaped = false;
      else if (c === '\\') escaped = true;
      else if (c === '"') inString = false;
      continue;
    }
    if (c !== '"') continue;
    const keyStart: number = index + 1;
    let keyEnd: number = keyStart;
    let keyEscaped: boolean = false;
    for (; keyEnd < json.length; keyEnd++) {
      const keyChar: string = json[keyEnd];
      if (keyEscaped) keyEscaped = false;
      else if (keyChar === '\\') keyEscaped = true;
      else if (keyChar === '"') break;
    }
    if (keyEnd >= json.length || json.slice(keyStart, keyEnd) !== targetKey) {
      index = keyEnd;
      continue;
    }
    let cursor: number = keyEnd + 1;
    while (cursor < json.length && /\s/.test(json[cursor])) cursor++;
    if (json[cursor] !== ':') { index = keyEnd; continue; }
    cursor++;
    while (cursor < json.length && /\s/.test(json[cursor])) cursor++;
    if (json[cursor] === '[') return cursor;
    index = keyEnd;
  }
  return -1;
};

// A streamed object is eligible only after its own closing brace/bracket arrived.
// The surrounding scene/array may still be incomplete.
export const completedThreeObjects = (json: string): ThreeSceneObject[] => {
  const objects: ThreeSceneObject[] = [];
  const ids = new Set<string>();
  const arrayStart: number = namedArrayStart(json, 'objects');
  if (arrayStart >= 0) {
    let cursor: number = arrayStart + 1;
    while (cursor < json.length) {
      while (cursor < json.length && /[\s,]/.test(json[cursor])) cursor++;
      if (cursor >= json.length || json[cursor] !== '{') break;
      const end: number = jsonBlockEnd(json, cursor, '{', '}');
      if (end < 0) break;
      try {
        const parsed: JsonValue = JSON.parse(json.slice(cursor, end + 1)) as JsonValue;
        const item: ThreeSceneObject | null = normalizeThreeSceneObject(parsed);
        if (item !== null && !ids.has(item.id)) {
          ids.add(item.id);
          objects.push(item);
        }
      } catch (_error) {
        // Keep scanning later complete entries; malformed/incomplete data never renders.
      }
      cursor = end + 1;
      if (objects.length >= THREE_SCENE_MAX_OBJECTS) break;
    }
  }
  const voxelsStart: number = namedArrayStart(json, 'voxels');
  if (voxelsStart >= 0 && objects.length < THREE_SCENE_MAX_OBJECTS) {
    let cursor: number = voxelsStart + 1;
    let voxelIndex: number = 0;
    while (cursor < json.length) {
      while (cursor < json.length && /[\s,]/.test(json[cursor])) cursor++;
      if (cursor >= json.length || json[cursor] !== '[') break;
      const end: number = jsonBlockEnd(json, cursor, '[', ']');
      if (end < 0) break;
      try {
        const parsed: JsonValue = JSON.parse(json.slice(cursor, end + 1)) as JsonValue;
        const item: ThreeSceneObject | null = normalizeThreeVoxelTuple(parsed, voxelIndex);
        voxelIndex++;
        if (item !== null && !ids.has(item.id)) {
          ids.add(item.id);
          objects.push(item);
        }
      } catch (_error) {
        voxelIndex++;
      }
      cursor = end + 1;
      if (objects.length >= THREE_SCENE_MAX_OBJECTS) break;
    }
  }
  return objects;
};

const threeSceneFromPartial = (json: string): ThreeSceneSpec | null => {
  const objects: ThreeSceneObject[] = completedThreeObjects(json);
  return objects.length > 0 ? { objects } : null;
};

const threePlaceholder = (title: string): GenerativeWidget => ({
  title: title || '3D 场景',
  renderer: THREE_RENDERER,
  html: renderThreeSceneCover({ objects: [] }),
  complete: false,
  actions: [],
  notice: '正在接收 3D 对象…',
});

const parseWidget = (raw: string, complete: boolean): GenerativeWidget => {
  const parsed = object(JSON.parse(raw) as JsonValue);
  if (parsed === null) throw new Error('组件 JSON 需要是对象');
  const spec = object(parsed.spec);
  const hasThreeArrays: boolean = Array.isArray(spec?.objects) || Array.isArray(spec?.voxels) ||
    Array.isArray(parsed.objects) || Array.isArray(parsed.voxels);
  const renderer = normalizeRenderer(
    string(parsed.renderer).toLowerCase() || (hasThreeArrays ? THREE_RENDERER : 'html'),
  );
  const code = string(parsed.widget_code);
  let html = code;
  let notice = '';
  let scene: ThreeSceneSpec | undefined;
  let isDeck: boolean = false;
  let slides: string[] | undefined;
  let coverHtml: string | undefined;
  if (renderer === THREE_RENDERER) {
    scene = normalizeThreeScene(parsed.spec ?? parsed) ?? undefined;
    if (scene === undefined) throw new Error('3D 场景结构无效或超出限制');
    html = renderThreeSceneCover(scene);
    notice = '拖动旋转 · 双指缩放';
  } else if (renderer === 'full_html' || renderer === 'guizang_html') {
    html = string(spec?.html);
    const sourceTag: string = string(spec?.source).toLowerCase();
    isDeck = isDeckHtmlDocument(html) || sourceTag === 'ppt-skill';
    if (isDeck) {
      const extracted: string[] = extractDeckSlideDocuments(html);
      if (extracted.length > 0) slides = extracted;
    }
    if (code.trim().length > 0 && /<\s*(?:svg|div|section)\b/i.test(code)) {
      try {
        coverHtml = sanitizeWidgetHtml(code);
      } catch (_err) {
        coverHtml = undefined;
      }
    }
    notice = isDeck && slides !== undefined && slides.length > 0
      ? `演示文稿 · 共 ${slides.length} 页（离线安全翻页）`
      : '静态预览，脚本和外部资源不执行';
  } else if (renderer !== 'html' && renderer !== 'svg') {
    const rendered = renderWidgetSpec(renderer, parsed.spec ?? parsed);
    if (rendered !== null) {
      html = rendered;
      if (renderer === 'slides') {
        isDeck = true;
        const extracted: string[] = extractDeckSlideDocuments(html);
        if (extracted.length > 0) slides = extracted;
        notice = slides !== undefined && slides.length > 0
          ? `幻灯片 · 共 ${slides.length} 页（离线安全翻页）`
          : '幻灯片静态内容预览';
      } else {
        notice = renderer === 'vchart' ? '图表静态预览' : '';
      }
    }
    else if (html.length > 0) notice = `${renderer} 静态封面预览`;
    else throw new Error(`当前无法显示 ${renderer} 的此种结构，请使用 SVG 或静态 HTML`);
  }
  if (!/<\s*(?:svg|div|section|article|table|ul|ol|p|figure|main|aside|header|footer|html|details)\b/i.test(html)) {
    throw new Error('组件没有可显示的 HTML 或 SVG 内容');
  }
  sanitizeWidgetHtml(html);
  const result: GenerativeWidget = {
    title: string(parsed.title).trim().slice(0, 100) || (isDeck ? '演示文稿' : '可视化组件'),
    renderer,
    html,
    complete,
    actions: complete ? actions(parsed.actions) : [],
    notice,
    scene,
  };
  if (isDeck) {
    result.isDeck = true;
    result.slideCount = slides !== undefined ? slides.length : 0;
    if (slides !== undefined) result.slides = slides;
    if (coverHtml !== undefined) result.coverHtml = coverHtml;
  }
  return result;
};

const recoverSvgWidget = (raw: string, complete: boolean): GenerativeWidget | null => {
  const renderer = partialString(raw, 'renderer').toLowerCase();
  if (renderer !== '' && renderer !== 'svg' && renderer !== 'html') return null;
  const html = partialString(raw, 'widget_code').trim();
  if (html.length > MAX_HTML || !/^<svg\b[^>]*>/i.test(html)) return null;
  // Recover display markup only; malformed JSON never supplies native actions.
  return { title: partialString(raw, 'title').trim().slice(0, 100) || '可视化组件', renderer: 'svg',
    html: sanitizeWidgetHtml(html), complete, actions: [],
    notice: /<\/svg\s*>\s*$/i.test(html) ? '组件 JSON 格式异常，显示已收到的 SVG 内容' :
      'SVG 内容不完整，显示已收到的部分，请重新生成' };
};

export const parseGenerativeWidgets = (content: string, streaming: boolean): GenerativeWidgetSegment[] => {
  const segments: GenerativeWidgetSegment[] = [];
  const fences: ScannedTopLevelFence[] = scanTopLevelFences(content);
  let textStart: number = 0;
  for (const fence of fences) {
    if (!isLegacyWidgetFenceTag(fence.genUITag)) {
      continue;
    }
    if (fence.fenceStart > textStart) {
      segments.push({ kind: 'text', start: textStart,
        content: content.slice(textStart, fence.fenceStart), widget: null });
    }
    const body: string = content.slice(fence.bodyStart, fence.bodyEnd).trim();
    const closed: boolean = fence.closed;
    try {
      segments.push({ kind: 'widget', start: fence.fenceStart, content: '',
        widget: parseWidget(body, closed || !streaming) });
    } catch (error) {
      const recovered: GenerativeWidget | null = error instanceof SyntaxError && (!streaming || closed)
        ? recoverSvgWidget(body, closed || !streaming) : null;
      if (recovered !== null) {
        segments.push({ kind: 'widget', start: fence.fenceStart, content: '', widget: recovered });
      } else if (streaming && !closed) {
        const html: string = partialString(body, 'widget_code');
        const rawRenderer: string = normalizeRenderer(partialString(body, 'renderer').toLowerCase());
        const renderer: string = rawRenderer === '' && (namedArrayStart(body, 'objects') >= 0 || namedArrayStart(body, 'voxels') >= 0)
          ? THREE_RENDERER : rawRenderer;
        if (renderer === THREE_RENDERER) {
          const scene: ThreeSceneSpec | null = threeSceneFromPartial(body);
          if (scene !== null) {
            segments.push({ kind: 'widget', start: fence.fenceStart, content: '',
              widget: { title: partialString(body, 'title') || '3D 场景', renderer,
                html: renderThreeSceneCover(scene), complete: false, actions: [],
                notice: '拖动旋转 · 双指缩放', scene } });
          } else {
            segments.push({ kind: 'loading', start: fence.fenceStart, content: '',
              widget: threePlaceholder(partialString(body, 'title')) });
          }
        } else if (renderer === 'full_html' || renderer === 'guizang_html' || renderer === 'slides') {
          // Unfinished deck/webpage only exposes safe static SVG cover (when complete) or progress placeholder.
          const isDeck: boolean = renderer === 'slides' || isDeckHtmlDocument(body.split('\\"').join('"')) ||
            body.toLowerCase().includes('"ppt-skill"');
          const safeCover: string = html.length > 0 && html.length <= MAX_HTML &&
            /^<svg\b[^>]*>[\s\S]*<\/svg\s*>$/i.test(html.trim()) ? sanitizeWidgetHtml(html.trim()) : '';
          segments.push({
            kind: safeCover.length > 0 ? 'widget' : 'loading',
            start: fence.fenceStart,
            content: '',
            widget: {
              title: partialString(body, 'title') || (isDeck ? '正在生成演示文稿' : '正在生成交互网页'),
              renderer,
              html: safeCover,
              complete: false,
              actions: [],
              notice: isDeck ? '正在生成演示文稿，完成后可展开翻页…' : '正在生成网页预览…',
              isDeck,
              coverHtml: safeCover.length > 0 ? safeCover : undefined,
            },
          });
        } else {
          const usable: boolean = html.length >= 40 && html.length <= MAX_HTML && /<\s*(?:svg|div|section|p)\b/i.test(html);
          segments.push({ kind: usable ? 'widget' : 'loading', start: fence.fenceStart, content: '',
            widget: { title: partialString(body, 'title') || '可视化组件', renderer: renderer || 'html',
              html: usable ? html : '', complete: false, actions: [], notice: '' } });
        }
      } else {
        segments.push({ kind: 'error', start: fence.fenceStart, content: (error as Error).message, widget: null });
      }
    }
    textStart = fence.fenceEnd;
  }
  if (textStart < content.length) {
    segments.push({ kind: 'text', start: textStart, content: content.slice(textStart), widget: null });
  }
  return segments.length === 0 ? [{ kind: 'text', start: 0, content, widget: null }] : segments;
};
