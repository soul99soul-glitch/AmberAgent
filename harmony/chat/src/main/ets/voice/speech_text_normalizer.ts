// speech_text_normalizer.ts — 统一口语文本净化与低延迟流式分句器（纯 ArkTS，零 SDK 依赖）
// 对齐 iOS SpeechTextNormalizer.swift：聊天朗读与语音通话共用同一套净化与分句规则。

import { stripAssistantBubbleSplitMarkers } from '../chat/assistant_bubble_split.ts';

export const CODE_BLOCK_SPOKEN_CUE: string = '代码片段我放在聊天记录里了。';
export const TABLE_SPOKEN_CUE: string = '表格内容我放在聊天记录里了。';
export const LINK_SPOKEN_CUE: string = '相关链接已放在记录里';

interface FenceHeader {
  char: string;
  count: number;
}

const leadingFence = (trimmed: string): FenceHeader | null => {
  if (trimmed.length < 3) return null;
  const first: string = trimmed.charAt(0);
  if (first !== '`' && first !== '~') return null;
  let count: number = 0;
  while (count < trimmed.length && trimmed.charAt(count) === first) {
    count++;
  }
  return count >= 3 ? { char: first, count: count } : null;
};

const isClosingFence = (trimmed: string, ch: string, minCount: number): boolean => {
  let count: number = 0;
  while (count < trimmed.length && trimmed.charAt(count) === ch) {
    count++;
  }
  if (count < minCount) return false;
  return trimmed.substring(count).trim().length === 0;
};

const replaceFencedCodeBlocks = (text: string): string => {
  const lines: string[] = text.split(/\r?\n/);
  const output: string[] = [];
  let inFence: boolean = false;
  let activeChar: string = '`';
  let activeCount: number = 3;

  for (let i: number = 0; i < lines.length; i++) {
    const line: string = lines[i];
    const trimmed: string = line.trim();
    if (!inFence) {
      const fence: FenceHeader | null = leadingFence(trimmed);
      if (fence !== null) {
        inFence = true;
        activeChar = fence.char;
        activeCount = fence.count;
        output.push(CODE_BLOCK_SPOKEN_CUE);
      } else {
        output.push(line);
      }
    } else if (isClosingFence(trimmed, activeChar, activeCount)) {
      inFence = false;
    }
  }
  return output.join('\n');
};

const isTableRow = (line: string): boolean => {
  const trimmed: string = line.trim();
  if (trimmed.indexOf('|') < 0) return false;
  const rawCells: string[] = trimmed.split('|');
  let nonEmpty: number = 0;
  for (let i: number = 0; i < rawCells.length; i++) {
    if (rawCells[i].trim().length > 0) nonEmpty++;
  }
  return nonEmpty >= 2;
};

const isTableSeparatorRow = (line: string): boolean => {
  const trimmed: string = line.trim();
  if (trimmed.indexOf('-') < 0 || trimmed.indexOf('|') < 0) return false;
  for (let i: number = 0; i < trimmed.length; i++) {
    const ch: string = trimmed.charAt(i);
    if (ch !== '|' && ch !== '-' && ch !== ':' && ch !== ' ' && ch !== '\t') {
      return false;
    }
  }
  return true;
};

const replaceMarkdownTables = (text: string): string => {
  const lines: string[] = text.split(/\r?\n/);
  const output: string[] = [];
  let index: number = 0;
  while (index < lines.length) {
    if (index + 1 < lines.length && isTableRow(lines[index]) && isTableSeparatorRow(lines[index + 1])) {
      output.push(TABLE_SPOKEN_CUE);
      index += 2;
      while (index < lines.length && isTableRow(lines[index])) {
        index++;
      }
    } else {
      output.push(lines[index]);
      index++;
    }
  }
  return output.join('\n');
};

const isHorizontalRule = (trimmed: string): boolean => {
  if (trimmed.length < 3) return false;
  const stripped: string = trimmed.replace(/ /g, '');
  if (stripped.length < 3) return false;
  const first: string = stripped.charAt(0);
  if (first !== '-' && first !== '*' && first !== '_') return false;
  for (let i: number = 0; i < stripped.length; i++) {
    if (stripped.charAt(i) !== first) return false;
  }
  return true;
};

const extractShortHost = (rawUrl: string): string => {
  const schemeIdx: number = rawUrl.indexOf('://');
  if (schemeIdx < 0) return '';
  const rest: string = rawUrl.substring(schemeIdx + 3);
  let end: number = rest.length;
  for (let i: number = 0; i < rest.length; i++) {
    const ch: string = rest.charAt(i);
    if (ch === '/' || ch === '?' || ch === '#' || ch === ':') {
      end = i;
      break;
    }
  }
  const host: string = rest.substring(0, end).toLowerCase();
  if (host.length === 0) return '';
  return host.startsWith('www.') ? host.substring(4) : host;
};

const isEmojiCodePoint = (cp: number): boolean => {
  if (cp === 0xFE0F || cp === 0x200D || cp === 0x20E3) return true;
  if (cp >= 0x1F000 && cp <= 0x1FAFF) return true;
  if (cp >= 0x2600 && cp <= 0x27BF) return true;
  if (cp >= 0x2300 && cp <= 0x23FF) return true;
  if (cp >= 0x2B00 && cp <= 0x2BFF) return true;
  if (cp >= 0xFE00 && cp <= 0xFE0F) return true;
  return false;
};

const stripEmoji = (text: string): string => {
  let out: string = '';
  let i: number = 0;
  while (i < text.length) {
    const cp: number | undefined = text.codePointAt(i);
    if (cp === undefined) break;
    const step: number = cp > 0xFFFF ? 2 : 1;
    if (!isEmojiCodePoint(cp)) {
      out += text.substring(i, i + step);
    }
    i += step;
  }
  return out;
};

const collapseWhitespace = (text: string): string => {
  const lines: string[] = text.split(/\r?\n/);
  const merged: string[] = [];
  let lastWasEmpty: boolean = false;
  for (let i: number = 0; i < lines.length; i++) {
    const collapsed: string = lines[i].replace(/[ \t]{2,}/g, ' ').trim();
    if (collapsed.length === 0) {
      if (!lastWasEmpty && merged.length > 0) {
        merged.push('');
      }
      lastWasEmpty = true;
    } else {
      merged.push(collapsed);
      lastWasEmpty = false;
    }
  }
  return merged.join('\n');
};

const INTERNAL_STATUS_LINE_RE: RegExp =
  /^(?:[•·.\s]*)(?:正在思考(?:\s*[·•:\-—]\s*.*|分析)?|思考中|正在调用(?:\s+[\w.-]+|工具处理)?|正在执行工具|正在整理回复|正在生成回复|正在由\s*amber\s*主脑处理任务)(?:[.…!！。]*)$/i;

/**
 * 判断单行文本是否属于内部状态提示（如「正在思考 · xxx」「正在调用 <tool>」），
 * 防止状态占位文案误入 TTS 被朗读。
 */
export const isInternalVoiceStatusLine = (line: string): boolean => {
  const trimmed: string = line.trim();
  if (trimmed.length === 0 || trimmed.length > 64) return false;
  return INTERNAL_STATUS_LINE_RE.test(trimmed);
};

export const normalizeForSpeech = (raw: string): string => {
  let text: string = stripAssistantBubbleSplitMarkers(raw, true);
  if (text.trim().length === 0) return '';

  // 1. Replace fenced code blocks
  text = replaceFencedCodeBlocks(text);

  // 2. Replace Markdown tables
  text = replaceMarkdownTables(text);

  // 3. Markdown images: ![alt](url)
  text = text.replace(/!\[([^\]]*)\]\([^)]+\)/g, (_m: string, altRaw: string): string => {
    const alt: string = altRaw.trim();
    return alt.length === 0 || alt.length > 24 ? ' ' : ` ${alt} `;
  });

  // 4. Markdown links: [label](url) -> label
  text = text.replace(/\[([^\]]+)\]\((?:https?:\/\/[^)\s]+|[^)\s]+)\)/g, (_m: string, label: string): string => label);

  // 5. Raw URLs -> short domain or natural spoken placeholder
  text = text.replace(/https?:\/\/[^\s)\]>，。！？；：、]+/g, (full: string): string => {
    if (full.length >= 28) return LINK_SPOKEN_CUE;
    const host: string = extractShortHost(full);
    return host.length > 0 ? host : LINK_SPOKEN_CUE;
  });

  // 6. Strip inline code backticks
  text = text.replace(/`/g, '');

  // 7. Strip simple HTML tags
  text = text.replace(/<\/?[a-zA-Z][a-zA-Z0-9_-]*(?:\s[^>]*)?\/?>/g, ' ');

  // 8. Strip line-level Markdown syntax
  const lines: string[] = text.split(/\r?\n/);
  const cleanedLines: string[] = [];
  for (let i: number = 0; i < lines.length; i++) {
    const line: string = lines[i];
    const trimmed: string = line.trim();
    if (isHorizontalRule(trimmed) || isInternalVoiceStatusLine(trimmed)) {
      cleanedLines.push('');
      continue;
    }
    let current: string = line;
    current = current.replace(/^\s{0,3}#{1,6}\s+/, '');
    current = current.replace(/^\s*(?:>\s?)+/, '');
    current = current.replace(/^\s*[-*+]\s+/, '');
    current = current.replace(/^\s*\d+[.)]\s+/, '');
    cleanedLines.push(current);
  }
  text = cleanedLines.join('\n');

  // 9. Strip emphasis / strikethrough markers
  text = text.replace(/\*\*/g, '').replace(/__/g, '').replace(/~~/g, '');
  text = text.replace(/(^|[^\w])\*([^*\n]+)\*(?!\w)/g, '$1$2');
  text = text.replace(/(^|[^\w])_([^_\n]+)_(?!\w)/g, '$1$2');

  // 10. Remove emoji scalars
  text = stripEmoji(text);

  // 11. Collapse whitespace preserving paragraph breaks
  text = collapseWhitespace(text);
  return text.trim();
};

// ===== Low-latency streaming sentence chunker for TTS =====

export const STREAMING_TTS_FIRST_CHUNK_MIN_CHARS: number = 6;
export const STREAMING_TTS_FIRST_CHUNK_CLAUSE_THRESHOLD: number = 18;
export const STREAMING_TTS_SUBSEQUENT_MIN_CHARS: number = 20;
export const STREAMING_TTS_SUBSEQUENT_MAX_CHARS: number = 60;

const SENTENCE_END_CHARS: string = '。！？!?\n';
const CLAUSE_BOUNDARY_CHARS: string = '，、；,;：:';

const isDigitChar = (ch: string): boolean => ch >= '0' && ch <= '9';

const isDecimalDot = (buffer: string, idx: number): boolean => {
  if (buffer.charAt(idx) !== '.') return false;
  if (idx <= 0 || idx + 1 >= buffer.length) return false;
  return isDigitChar(buffer.charAt(idx - 1)) && isDigitChar(buffer.charAt(idx + 1));
};

const countCodeFenceLines = (text: string): number => {
  const lines: string[] = text.split(/\r?\n/);
  let count: number = 0;
  for (let i: number = 0; i < lines.length; i++) {
    if (lines[i].trim().startsWith('```')) count++;
  }
  return count;
};

const closingFenceEndIndex = (text: string): number => {
  const firstFence: number = text.indexOf('```');
  if (firstFence < 0) return -1;
  const firstNl: number = text.indexOf('\n', firstFence + 3);
  if (firstNl < 0) return -1;
  const secondFence: number = text.indexOf('```', firstNl + 1);
  if (secondFence < 0) return -1;
  const endNl: number = text.indexOf('\n', secondFence + 3);
  return endNl >= 0 ? endNl + 1 : text.length;
};

const hasIncompleteSplitTagSuffix = (text: string): boolean => {
  const openIdx: number = text.lastIndexOf('<');
  if (openIdx < 0) return false;
  const suffix: string = text.substring(openIdx);
  if (suffix.indexOf('>') >= 0) return false;
  return '<amber-split/>'.startsWith(suffix.toLowerCase());
};

export class StreamingSentenceChunker {
  private rawBuffer: string = '';
  private hasEmittedFirstChunk: boolean = false;
  private insideFence: boolean = false;
  private emittedFenceCue: boolean = false;

  reset(): void {
    this.rawBuffer = '';
    this.hasEmittedFirstChunk = false;
    this.insideFence = false;
    this.emittedFenceCue = false;
  }

  append(delta: string): string[] {
    if (delta.length === 0) return [];
    this.rawBuffer += delta;
    return this.drainReadyChunks();
  }

  finish(): string[] {
    const emitted: string[] = this.drainReadyChunks();
    const cleaned: string = normalizeForSpeech(this.rawBuffer);
    this.rawBuffer = '';
    this.insideFence = false;
    this.emittedFenceCue = false;
    if (cleaned.length > 0) {
      this.hasEmittedFirstChunk = true;
      emitted.push(cleaned);
    }
    return emitted;
  }

  private drainReadyChunks(): string[] {
    const chunks: string[] = [];

    const fenceCount: number = countCodeFenceLines(this.rawBuffer);
    if (fenceCount % 2 === 1) {
      this.insideFence = true;
      const fenceIdx: number = this.rawBuffer.indexOf('```');
      if (fenceIdx >= 0) {
        const beforeFence: string = this.rawBuffer.substring(0, fenceIdx);
        const normalizedBefore: string = normalizeForSpeech(beforeFence);
        if (normalizedBefore.length > 0) {
          chunks.push(normalizedBefore);
          this.hasEmittedFirstChunk = true;
        }
        this.rawBuffer = this.rawBuffer.substring(fenceIdx);
      }
      if (!this.emittedFenceCue) {
        this.emittedFenceCue = true;
        chunks.push(CODE_BLOCK_SPOKEN_CUE);
        this.hasEmittedFirstChunk = true;
      }
      return chunks;
    } else if (this.insideFence) {
      const closeEnd: number = closingFenceEndIndex(this.rawBuffer);
      if (closeEnd >= 0) {
        this.rawBuffer = this.rawBuffer.substring(closeEnd);
        this.insideFence = false;
        this.emittedFenceCue = false;
      }
    }

    if (hasIncompleteSplitTagSuffix(this.rawBuffer)) {
      return chunks;
    }

    let cutIdx: number = this.nextCutIndex(this.rawBuffer);
    while (cutIdx > 0) {
      const candidate: string = this.rawBuffer.substring(0, cutIdx);
      this.rawBuffer = this.rawBuffer.substring(cutIdx);
      const normalized: string = normalizeForSpeech(candidate);
      if (normalized.length > 0) {
        chunks.push(normalized);
        this.hasEmittedFirstChunk = true;
      }
      cutIdx = this.nextCutIndex(this.rawBuffer);
    }
    return chunks;
  }

  private nextCutIndex(buffer: string): number {
    if (buffer.length === 0) return -1;
    const normalizedLen: number = normalizeForSpeech(buffer).length;
    if (normalizedLen <= 0) return -1;

    if (!this.hasEmittedFirstChunk) {
      const sentenceCut: number = this.firstBoundaryIndex(
        buffer, SENTENCE_END_CHARS, STREAMING_TTS_FIRST_CHUNK_MIN_CHARS);
      if (sentenceCut > 0) return sentenceCut;

      if (normalizedLen > STREAMING_TTS_FIRST_CHUNK_CLAUSE_THRESHOLD) {
        const clauseCut: number = this.firstBoundaryIndex(
          buffer, CLAUSE_BOUNDARY_CHARS, STREAMING_TTS_FIRST_CHUNK_MIN_CHARS);
        if (clauseCut > 0) return clauseCut;
        if (normalizedLen >= 42) {
          return this.softCutIndex(buffer, 36);
        }
      }
      return -1;
    }

    const sentenceCut: number = this.firstBoundaryIndex(
      buffer, SENTENCE_END_CHARS, STREAMING_TTS_SUBSEQUENT_MIN_CHARS);
    if (sentenceCut > 0) return sentenceCut;

    const paraIdx: number = buffer.indexOf('\n\n');
    if (paraIdx >= 0) {
      const prefix: string = buffer.substring(0, paraIdx + 2);
      if (normalizeForSpeech(prefix).length >= STREAMING_TTS_FIRST_CHUNK_MIN_CHARS) {
        return paraIdx + 2;
      }
    }

    if (normalizedLen > STREAMING_TTS_SUBSEQUENT_MAX_CHARS) {
      const clauseCut: number = this.lastBoundaryIndex(
        buffer, CLAUSE_BOUNDARY_CHARS,
        STREAMING_TTS_SUBSEQUENT_MIN_CHARS, STREAMING_TTS_SUBSEQUENT_MAX_CHARS);
      if (clauseCut > 0) return clauseCut;
      return this.softCutIndex(buffer, STREAMING_TTS_SUBSEQUENT_MAX_CHARS);
    }
    return -1;
  }

  private firstBoundaryIndex(buffer: string, delimiters: string, minNormalizedChars: number): number {
    for (let i: number = 0; i < buffer.length; i++) {
      const ch: string = buffer.charAt(i);
      if (delimiters.indexOf(ch) >= 0 && !isDecimalDot(buffer, i)) {
        const prefix: string = buffer.substring(0, i + 1);
        if (normalizeForSpeech(prefix).length >= minNormalizedChars) {
          return i + 1;
        }
      }
    }
    return -1;
  }

  private lastBoundaryIndex(
    buffer: string, delimiters: string, minNormalizedChars: number, maxNormalizedChars: number,
  ): number {
    let best: number = -1;
    for (let i: number = 0; i < buffer.length; i++) {
      const ch: string = buffer.charAt(i);
      if (delimiters.indexOf(ch) >= 0) {
        const len: number = normalizeForSpeech(buffer.substring(0, i + 1)).length;
        if (len >= minNormalizedChars && len <= maxNormalizedChars) {
          best = i + 1;
        } else if (len > maxNormalizedChars) {
          break;
        }
      }
    }
    return best;
  }

  private softCutIndex(buffer: string, maxChars: number): number {
    let count: number = 0;
    let lastSpace: number = -1;
    let idx: number = 0;
    while (idx < buffer.length && count < maxChars) {
      const cp: number | undefined = buffer.codePointAt(idx);
      const step: number = cp !== undefined && cp > 0xFFFF ? 2 : 1;
      const ch: string = buffer.charAt(idx);
      if (ch === ' ' || ch === '\t' || ch === '\n') {
        lastSpace = idx + step;
      }
      idx += step;
      count++;
    }
    if (lastSpace > 0 && count >= 12) return lastSpace;
    return idx < buffer.length ? idx : -1;
  }
}
