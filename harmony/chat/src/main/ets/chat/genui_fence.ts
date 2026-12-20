// genui_fence — Shared strict CommonMark top-level fence classifier & streaming artifact triage
// Aligns with iOS GenUISegmentedFenceFilter.swift + IOSStreamingFrontendArtifact.classify (amber-macos@63c4d354).
// Pure ArkTS, zero SDK dependencies.

export type GenUiFenceTag = 'task-ui' | 'show-widget' | 'widget' | 'generative-ui' | 'genui';
export type GenUiFenceMarker = '`' | '~';
export type StreamingFrontendArtifact = 'presentation' | 'webpage' | 'miniApp';

export const GENUI_FENCE_TAGS: ReadonlyArray<GenUiFenceTag> = [
  'task-ui',
  'show-widget',
  'widget',
  'generative-ui',
  'genui',
];

export const STREAMING_FRONTEND_CLASSIFY_MAX_UTF8_BYTES: number = 8192;

export interface GenUiOpeningFence {
  marker: GenUiFenceMarker;
  runLength: number;
  genUITag: GenUiFenceTag | null;
  info: string;
}

export interface ActiveGenUiFence {
  tag: GenUiFenceTag;
  marker: GenUiFenceMarker;
  runLength: number;
  fenceStartUTF16: number;
  bodyStartUTF16: number;
  lastCompleteLineEndUTF16: number;
  streamsInlinePreview: boolean;
}

export interface ScannedTopLevelFence {
  marker: GenUiFenceMarker;
  runLength: number;
  info: string;
  genUITag: GenUiFenceTag | null;
  fenceStart: number;
  bodyStart: number;
  bodyEnd: number;
  fenceEnd: number;
  closed: boolean;
}

export const supportsInlineStreamingPreview = (tag: GenUiFenceTag): boolean => GENUI_FENCE_TAGS.includes(tag);

export const isGenUiFenceTag = (value: string): value is GenUiFenceTag =>
  value === 'task-ui' ||
  value === 'show-widget' ||
  value === 'widget' ||
  value === 'generative-ui' ||
  value === 'genui';

export const isLegacyWidgetFenceTag = (tag: GenUiFenceTag | null): boolean =>
  tag === 'show-widget' || tag === 'widget' || tag === 'generative-ui';

const dropUpToThreeLeadingSpaces = (line: string): string | null => {
  let idx: number = 0;
  let spaces: number = 0;
  while (idx < line.length) {
    const ch: string = line.charAt(idx);
    if (ch === ' ') {
      spaces++;
      if (spaces > 3) return null;
      idx++;
    } else if (ch === '\t') {
      return null;
    } else {
      break;
    }
  }
  return line.slice(idx);
};

export const trimHorizontalWhitespace = (slice: string): string => {
  let start: number = 0;
  let end: number = slice.length;
  while (start < end && (slice.charAt(start) === ' ' || slice.charAt(start) === '\t')) {
    start++;
  }
  while (end > start && (slice.charAt(end - 1) === ' ' || slice.charAt(end - 1) === '\t')) {
    end--;
  }
  return slice.slice(start, end);
};

const trimTrailingHorizontalWhitespace = (slice: string): string => {
  let end: number = slice.length;
  while (end > 0 && (slice.charAt(end - 1) === ' ' || slice.charAt(end - 1) === '\t')) {
    end--;
  }
  return slice.slice(0, end);
};

const countLeadingMarker = (text: string, marker: string): number => {
  let count: number = 0;
  while (count < text.length && text.charAt(count) === marker) {
    count++;
  }
  return count;
};

const isAllMarker = (text: string, marker: string): boolean => {
  if (text.length === 0) return false;
  for (let i: number = 0; i < text.length; i++) {
    if (text.charAt(i) !== marker) return false;
  }
  return true;
};

export const parseGenUiOpeningFence = (rawLine: string): GenUiOpeningFence | null => {
  const afterIndent: string | null = dropUpToThreeLeadingSpaces(rawLine);
  if (afterIndent === null || afterIndent.length < 3) return null;
  const first: string = afterIndent.charAt(0);
  if (first !== '`' && first !== '~') return null;
  const marker: GenUiFenceMarker = first === '`' ? '`' : '~';
  const runLength: number = countLeadingMarker(afterIndent, marker);
  if (runLength < 3) return null;
  const infoSlice: string = afterIndent.slice(runLength);
  // CommonMark: backtick fence info strings cannot contain backtick characters.
  if (marker === '`' && infoSlice.includes('`')) {
    return null;
  }
  const info: string = trimHorizontalWhitespace(infoSlice);
  const genUITag: GenUiFenceTag | null = isGenUiFenceTag(info) ? info : null;
  return { marker, runLength, genUITag, info };
};

export const isGenUiClosingFence = (
  rawLine: string,
  marker: GenUiFenceMarker,
  minLength: number,
): boolean => {
  const afterIndent: string | null = dropUpToThreeLeadingSpaces(rawLine);
  if (afterIndent === null || afterIndent.length < minLength) return false;
  if (afterIndent.charAt(0) !== marker) return false;
  const runLength: number = countLeadingMarker(afterIndent, marker);
  if (runLength < minLength) return false;
  return trimHorizontalWhitespace(afterIndent.slice(runLength)).length === 0;
};

export const mayStartGenUiFence = (line: string): boolean => {
  const body: string | null = dropUpToThreeLeadingSpaces(line);
  if (body === null || body.length === 0) return false;
  const marker: string = body.charAt(0);
  if (marker !== '`' && marker !== '~') return false;
  return isAllMarker(body, marker) || parseGenUiOpeningFence(line) !== null;
};

export const trailingLineMayBecomeClosingFence = (
  rawLine: string,
  marker: GenUiFenceMarker,
): boolean => {
  const afterIndent: string | null = dropUpToThreeLeadingSpaces(rawLine);
  if (afterIndent === null) return false;
  const trimmedEnd: string = trimTrailingHorizontalWhitespace(afterIndent);
  if (trimmedEnd.length === 0) return true;
  return isAllMarker(trimmedEnd, marker);
};

interface HtmlBlockRule {
  start: string;
  end: string;
}

const RAW_HTML_BLOCK_RULES: ReadonlyArray<HtmlBlockRule> = [
  { start: '<!--', end: '-->' },
  { start: '<script', end: '</script>' },
  { start: '<pre', end: '</pre>' },
  { start: '<style', end: '</style>' },
  { start: '<textarea', end: '</textarea>' },
];

const CONTAINER_HTML_TAGS: ReadonlyArray<string> = [
  'div', 'table', 'section', 'article', 'details', 'figure',
  'ul', 'ol', 'li', 'p', 'html', 'head', 'body',
];

const isAsciiLetter = (ch: string): boolean =>
  (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');

const isAsciiDigit = (ch: string): boolean => ch >= '0' && ch <= '9';

/**
 * Tracks Markdown containers whose contents must stay ordinary text.
 * Call only outside fenced blocks so lines inside code examples never alter context.
 */
export class GenUiBlockContext {
  private inMath: boolean = false;
  private htmlEnd: string | null = null;
  private listIndent: number | null = null;

  reset(): void {
    this.inMath = false;
    this.htmlEnd = null;
    this.listIndent = null;
  }

  isTopLevel(line: string): boolean {
    let indent: number = 0;
    while (indent < line.length && line.charAt(indent) === ' ') {
      indent++;
    }
    const body: string = line.slice(indent);
    if (this.htmlEnd !== null) {
      if (body.toLowerCase().includes(this.htmlEnd)) {
        this.htmlEnd = null;
      }
      return false;
    }
    if (this.inMath || body.startsWith('$$')) {
      if (body.startsWith('$$') && (body.length < 4 || !body.endsWith('$$'))) {
        this.inMath = !this.inMath;
      }
      return false;
    }
    if (this.listIndent !== null) {
      if (body.length === 0 || indent >= this.listIndent) {
        return false;
      }
      this.listIndent = null;
    }
    if (indent >= 4 || body.startsWith('\t') || body.startsWith('>')) {
      return false;
    }
    if (body.startsWith('<')) {
      const lower: string = body.toLowerCase();
      for (const rule of RAW_HTML_BLOCK_RULES) {
        if (lower.startsWith(rule.start)) {
          if (!lower.includes(rule.end)) {
            this.htmlEnd = rule.end;
          }
          return false;
        }
      }
      let nameEnd: number = 1;
      while (nameEnd < lower.length && isAsciiLetter(lower.charAt(nameEnd))) {
        nameEnd++;
      }
      const tagName: string = lower.slice(1, nameEnd);
      if (tagName.length > 0 && CONTAINER_HTML_TAGS.includes(tagName) && !lower.includes(`</${tagName}>`)) {
        this.htmlEnd = `</${tagName}>`;
        return false;
      }
    }
    let numberLen: number = 0;
    while (numberLen < body.length && isAsciiDigit(body.charAt(numberLen))) {
      numberLen++;
    }
    const marker: string = numberLen < body.length ? body.charAt(numberLen) : '';
    const markerLength: number = numberLen + 1;
    const isUnordered: boolean = numberLen === 0 && (marker === '-' || marker === '+' || marker === '*');
    const isOrdered: boolean = numberLen >= 1 && numberLen <= 9 && (marker === '.' || marker === ')');
    if ((isUnordered || isOrdered) && markerLength < body.length && body.charAt(markerLength) === ' ') {
      this.listIndent = indent + markerLength + 1;
    }
    return true;
  }
}

interface LineSpan {
  start: number;
  contentEnd: number;
  nextStart: number;
  hasLineBreak: boolean;
}

const nextLineSpan = (text: string, start: number): LineSpan => {
  let contentEnd: number = start;
  while (contentEnd < text.length) {
    const ch: string = text.charAt(contentEnd);
    if (ch === '\n' || ch === '\r') break;
    contentEnd++;
  }
  if (contentEnd >= text.length) {
    return { start, contentEnd, nextStart: text.length, hasLineBreak: false };
  }
  const ch: string = text.charAt(contentEnd);
  if (ch === '\r' && contentEnd + 1 < text.length && text.charAt(contentEnd + 1) === '\n') {
    return { start, contentEnd, nextStart: contentEnd + 2, hasLineBreak: true };
  }
  return { start, contentEnd, nextStart: contentEnd + 1, hasLineBreak: true };
};

/**
 * Scans all top-level fenced blocks with strict CommonMark & BlockContext rules.
 * Outer code fences swallow nested fences so examples never trigger GenUI/widget parsing.
 */
export const scanTopLevelFences = (text: string): ScannedTopLevelFence[] => {
  const fences: ScannedTopLevelFence[] = [];
  const context = new GenUiBlockContext();
  let open: GenUiOpeningFence | null = null;
  let openStart: number = 0;
  let bodyStart: number = 0;
  let cursor: number = 0;

  while (cursor < text.length) {
    const span: LineSpan = nextLineSpan(text, cursor);
    const line: string = text.slice(span.start, span.contentEnd);
    if (open !== null) {
      if (isGenUiClosingFence(line, open.marker, open.runLength)) {
        fences.push({
          marker: open.marker,
          runLength: open.runLength,
          info: open.info,
          genUITag: open.genUITag,
          fenceStart: openStart,
          bodyStart,
          bodyEnd: span.start,
          fenceEnd: span.nextStart,
          closed: true,
        });
        open = null;
      }
    } else if (context.isTopLevel(line)) {
      const opening: GenUiOpeningFence | null = parseGenUiOpeningFence(line);
      if (opening !== null && span.hasLineBreak) {
        open = opening;
        openStart = span.start;
        bodyStart = span.nextStart;
      }
    }
    cursor = span.nextStart;
  }

  if (open !== null) {
    fences.push({
      marker: open.marker,
      runLength: open.runLength,
      info: open.info,
      genUITag: open.genUITag,
      fenceStart: openStart,
      bodyStart,
      bodyEnd: text.length,
      fenceEnd: text.length,
      closed: false,
    });
  }
  return fences;
};

/**
 * Keeps source offsets and persisted Markdown intact while isolating `genui` blocks
 * when the v2 renderer is unavailable or streaming before seal.
 */
export const displayGenUiFallbackText = (text: string, streaming: boolean): string => {
  if (!text.includes('genui')) return text;
  let output: string = '';
  let copyFrom: number = 0;
  let cursor: number = 0;
  let open: GenUiOpeningFence | null = null;
  const context = new GenUiBlockContext();

  while (cursor < text.length) {
    const span: LineSpan = nextLineSpan(text, cursor);
    const line: string = text.slice(span.start, span.contentEnd);
    if (open !== null) {
      if (isGenUiClosingFence(line, open.marker, open.runLength) && (span.hasLineBreak || !streaming)) {
        const closedTag: GenUiFenceTag | null = open.genUITag;
        open = null;
        if (closedTag === 'genui') {
          output += '界面暂不可用。\n\n';
          copyFrom = span.nextStart;
        }
      }
    } else if (context.isTopLevel(line)) {
      const opening: GenUiOpeningFence | null = parseGenUiOpeningFence(line);
      if (opening !== null && span.hasLineBreak) {
        open = opening;
        if (opening.genUITag === 'genui') {
          output += text.slice(copyFrom, span.start);
          copyFrom = text.length;
        }
      }
    }
    cursor = span.nextStart;
  }
  if (open !== null && open.genUITag === 'genui' && !streaming) {
    output += '界面暂不可用。';
  }
  return output + text.slice(copyFrom);
};

/**
 * Returns UTF-8 byte-capped prefix without splitting surrogate pairs or multi-byte code points.
 */
export const utf8Prefix = (text: string, maxBytes: number): string => {
  if (maxBytes <= 0 || text.length === 0) return '';
  let bytes: number = 0;
  let i: number = 0;
  while (i < text.length) {
    const code: number = text.charCodeAt(i);
    let stepChars: number = 1;
    let charBytes: number = 1;
    if (code < 0x80) {
      charBytes = 1;
    } else if (code < 0x800) {
      charBytes = 2;
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next: number = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        stepChars = 2;
        charBytes = 4;
      } else {
        charBytes = 3;
      }
    } else {
      charBytes = 3;
    }
    if (bytes + charBytes > maxBytes) break;
    bytes += charBytes;
    i += stepChars;
  }
  return i === text.length ? text : text.slice(0, i);
};

/**
 * Matches IOSGenerativeWidgetParser.streamingWidgetBody(in:):
 * finds the first top-level show-widget / widget / generative-ui fence and returns the text after its opening line.
 */
export const extractStreamingWidgetBody = (prefix: string): string | null => {
  if (!prefix.includes('widget') && !prefix.includes('generative-ui')) return null;
  const context = new GenUiBlockContext();
  let ordinaryFence: GenUiOpeningFence | null = null;
  let cursor: number = 0;
  while (cursor < prefix.length) {
    const span: LineSpan = nextLineSpan(prefix, cursor);
    const line: string = prefix.slice(span.start, span.contentEnd);
    if (ordinaryFence !== null) {
      if (isGenUiClosingFence(line, ordinaryFence.marker, ordinaryFence.runLength)) {
        ordinaryFence = null;
      }
    } else if (context.isTopLevel(line)) {
      const opening: GenUiOpeningFence | null = parseGenUiOpeningFence(line);
      if (opening !== null) {
        if (isLegacyWidgetFenceTag(opening.genUITag)) {
          return prefix.slice(span.nextStart);
        }
        ordinaryFence = opening;
      }
    }
    cursor = span.nextStart;
  }
  return null;
};

const extractLowercaseRendererField = (lowerBody: string): string | null => {
  const keyIndex: number = lowerBody.indexOf('"renderer"');
  if (keyIndex < 0) return null;
  let cursor: number = keyIndex + '"renderer"'.length;
  while (cursor < lowerBody.length && /\s/.test(lowerBody.charAt(cursor))) cursor++;
  if (cursor >= lowerBody.length || lowerBody.charAt(cursor) !== ':') return null;
  cursor++;
  while (cursor < lowerBody.length && /\s/.test(lowerBody.charAt(cursor))) cursor++;
  if (cursor >= lowerBody.length || lowerBody.charAt(cursor) !== '"') return null;
  cursor++;
  const endQuote: number = lowerBody.indexOf('"', cursor);
  if (endQuote < 0) return null;
  return lowerBody.slice(cursor, endQuote);
};

const stripFirstLineAndLeadingWhitespace = (text: string): string => {
  const span: LineSpan = nextLineSpan(text, 0);
  return text.slice(span.nextStart).trimStart();
};

const hasStandaloneHtmlDocCue = (text: string): boolean => {
  const lower: string = text.toLowerCase();
  return lower.includes('<!doctype html') || lower.includes('<html');
};

/**
 * Exact cross-platform port of IOSStreamingFrontendArtifact.classify(_:hint:).
 * Scans at most the first 8192 UTF-8 bytes to classify a streaming frontend artifact into
 * 'presentation' | 'webpage' | 'miniApp' | null without granting install/storage/run rights.
 */
export const classifyStreamingFrontendArtifact = (
  text: string,
  hint: StreamingFrontendArtifact | null = null,
): StreamingFrontendArtifact | null => {
  const prefix: string = utf8Prefix(text, STREAMING_FRONTEND_CLASSIFY_MAX_UTF8_BYTES);
  const widgetBody: string | null = extractStreamingWidgetBody(prefix);
  if (widgetBody !== null) {
    const body: string = widgetBody.toLowerCase();
    const renderer: string | null = extractLowercaseRendererField(body);
    if (renderer === 'slides') return 'presentation';
    if (renderer !== null && renderer !== 'full_html' && renderer !== 'guizang_html') {
      return null;
    }

    const html: string = body.split('\\"').join('"');
    const hasDeckMarker: boolean =
      html.includes('<div id="deck"') ||
      html.includes('<section class="slide') ||
      html.includes('<div class="slides"') ||
      html.includes('"ppt-skill"');
    if (hasDeckMarker) return 'presentation';
    if (renderer !== null || (body.includes('"spec"') && body.includes('"html"'))) {
      return hint === 'presentation' ? 'presentation' : 'webpage';
    }
    return null;
  }

  const opening: string = prefix.trimStart();
  if (opening.length === 0) return null;
  const firstSpan: LineSpan = nextLineSpan(opening, 0);
  const firstLine: string = opening.slice(0, firstSpan.contentEnd).toLowerCase();
  const isJson: boolean = opening.startsWith('{') ||
    ((firstLine === '```json' || firstLine === '~~~json') &&
      stripFirstLineAndLeadingWhitespace(opening).startsWith('{'));
  if (isJson && (hint === 'miniApp' ||
    (opening.includes('"html"') && opening.includes('"title"') && opening.includes('"description"')))) {
    return 'miniApp';
  }
  if (hint === 'miniApp') {
    if (firstLine.startsWith('<!doctype html') || firstLine.startsWith('<html') ||
      ((firstLine === '```html' || firstLine === '~~~html') && hasStandaloneHtmlDocCue(prefix))) {
      return 'miniApp';
    }
  }
  return null;
};

export const streamingFrontendArtifactTitle = (
  artifact: StreamingFrontendArtifact,
  generating: boolean,
  showingCode: boolean = false,
): string => {
  if (artifact === 'presentation') {
    return showingCode
      ? (generating ? '正在生成 PPT 代码' : 'PPT 代码')
      : (generating ? '正在生成 PPT' : 'PPT');
  }
  if (artifact === 'webpage') {
    return showingCode
      ? (generating ? '正在生成网页代码' : '网页代码')
      : (generating ? '正在生成交互网页' : '交互网页');
  }
  return showingCode
    ? (generating ? '正在生成前端代码' : '小应用代码')
    : (generating ? '正在生成小应用' : '小应用');
};

/**
 * Strict top-level check for whether assistant text contains any GenUI/widget/declared-content fence.
 * Replaces naive substring checks so nested code examples never trigger widget mode.
 */
export const hasTopLevelGenUiOrWidgetFence = (text: string): boolean => {
  if (!text.includes('```') && !text.includes('~~~')) return false;
  const fences: ScannedTopLevelFence[] = scanTopLevelFences(text);
  for (const fence of fences) {
    if (fence.genUITag !== null) return true;
    const head: string = fence.info.split(/[\t ]+/)[0]?.toLowerCase() ?? '';
    if (head === 'amber-ui' || head === 'amber-svg' || head === 'amber-three') return true;
  }
  return false;
};

/**
 * Strips top-level GenUI/widget fences (show-widget, widget, generative-ui, task-ui, genui)
 * so MiniApp detectors never misclassify PPTs, widgets, or GenUI cards as standalone MiniApps.
 */
export const stripTopLevelGenUiFences = (text: string): string => {
  if (!text.includes('```') && !text.includes('~~~')) return text;
  const fences: ScannedTopLevelFence[] = scanTopLevelFences(text);
  let output: string = '';
  let cursor: number = 0;
  let removed: boolean = false;
  for (const fence of fences) {
    if (fence.genUITag !== null) {
      output += text.slice(cursor, fence.fenceStart);
      cursor = fence.fenceEnd;
      removed = true;
    }
  }
  if (!removed) return text;
  output += text.slice(cursor);
  return output;
};

/**
 * Detects whether an HTML string represents a multi-slide presentation deck.
 */
export const isDeckHtmlDocument = (html: string): boolean => {
  const lower: string = html.toLowerCase();
  return lower.includes('<div id="deck"') ||
    lower.includes("<div id='deck'") ||
    lower.includes('<section class="slide') ||
    lower.includes("<section class='slide") ||
    lower.includes('<div class="slides"') ||
    lower.includes("<div class='slides'") ||
    /<\s*(?:section|article|div)\b[^>]*\bdata-slide(?:\s|=|>)/i.test(html);
};

/**
 * Extracts individual slide HTML snippets from a deck document for safe offline paging.
 * Preserves any `<style>...</style>` blocks from the source deck so each slide renders faithfully.
 */
export const extractDeckSlideDocuments = (html: string): string[] => {
  const styleMatches: RegExpMatchArray | null = html.match(/<style\b[^>]*>[\s\S]*?<\/style\s*>/gi);
  const styles: string = styleMatches !== null ? styleMatches.join('\n') : '';
  const slides: string[] = [];

  // Prefer <section ... class="...slide..."> or <section ... data-slide ...>
  const sectionPattern: RegExp = /<section\b[^>]*>[\s\S]*?<\/section\s*>/gi;
  let match: RegExpExecArray | null = sectionPattern.exec(html);
  const isRevealContainer: boolean = /<div\b[^>]*class\s*=\s*["'][^"']*\bslides\b[^"']*["']/i.test(html);
  while (match !== null) {
    const snippet: string = match[0];
    const openTagEnd: number = snippet.indexOf('>');
    const openTag: string = openTagEnd > 0 ? snippet.slice(0, openTagEnd + 1) : '';
    const isSlideTag: boolean = isRevealContainer ||
      /\bclass\s*=\s*(?:"[^"]*\bslide\b[^"]*"|'[^']*\bslide\b[^']*'|[^\s>]*\bslide\b[^\s>]*)/i.test(openTag) ||
      /\bdata-slide(?:\s|=|>)/i.test(openTag);
    if (isSlideTag) {
      slides.push(styles.length > 0 ? `${styles}\n${snippet}` : snippet);
      if (slides.length >= 24) break;
    }
    match = sectionPattern.exec(html);
  }
  return slides;
};
