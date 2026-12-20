// voice_reading.ts — 语音通话中 .md / .txt 分段朗读状态机、Markdown 清洗切块、指令解析与安全边界
// 对齐 iOS VoiceReading.swift 与跨端合同 §4。纯 ArkTS/TS，零 SDK 依赖。

export type VoiceReadingState = 'idle' | 'reading' | 'pausedForChat' | 'completed';
export type VoiceReadingCommand = 'resume' | 'repeatChunk' | 'skip' | 'stop';

export interface VoiceReadingAttachmentRef {
  name: string;
  preview: string;
  path: string | null;
}

const READABLE_TEXT_EXTENSIONS: ReadonlyArray<string> = ['md', 'markdown', 'txt'];

const SENTENCE_TERMINATORS: string = '。！？!?；;…';
const CLOSING_PUNCTUATION: string = '。！？!?…」』”’）';

const RESUME_COMMANDS: ReadonlyArray<string> = ['继续念', '继续读', '接着念', '接着读', '继续朗读'];
const REPEAT_COMMANDS: ReadonlyArray<string> = ['重念这段', '重读这段', '再念一遍', '再读一遍'];
const SKIP_COMMANDS: ReadonlyArray<string> = ['下一段', '跳过', '跳过这段'];
const STOP_COMMANDS: ReadonlyArray<string> = ['停止朗读', '别念了', '别读了', '停止阅读'];
const RECALL_KEYWORDS: ReadonlyArray<string> = ['刚发', '刚才', '小说', '文档', '文件'];

export const isVoiceReadableTextFileName = (fileName: string): boolean => {
  const dot: number = fileName.lastIndexOf('.');
  if (dot < 0 || dot >= fileName.length - 1) return false;
  const ext: string = fileName.slice(dot + 1).toLowerCase();
  return READABLE_TEXT_EXTENSIONS.includes(ext);
};

export const stripVoiceReadingExtension = (fileName: string): string => {
  const trimmed: string = fileName.trim();
  const dot: number = trimmed.lastIndexOf('.');
  if (dot <= 0) return trimmed.length > 0 ? trimmed : '文档';
  const base: string = trimmed.slice(0, dot).trim();
  return base.length > 0 ? base : '文档';
};

const trimReadingCommand = (raw: string): string => {
  return raw
    .trim()
    .replace(/^[\s.,!?;:'"~`()\[\]{}<>«»「」『』【】（）《》“”‘’，。！？；：、…—\-·]+|[\s.,!?;:'"~`()\[\]{}<>«»「」『』【】（）《》“”‘’，。！？；：、…—\-·]+$/g, '');
};

export const parseVoiceReadingCommand = (text: string): VoiceReadingCommand | null => {
  const normalized: string = trimReadingCommand(text);
  if (normalized.length === 0) return null;
  if (RESUME_COMMANDS.includes(normalized)) return 'resume';
  if (REPEAT_COMMANDS.includes(normalized)) return 'repeatChunk';
  if (SKIP_COMMANDS.includes(normalized)) return 'skip';
  if (STOP_COMMANDS.includes(normalized)) return 'stop';
  return null;
};

export const isVoiceReadingRecallRequest = (text: string): boolean => {
  const trimmed: string = text.trim();
  if (trimmed.length === 0 || trimmed.length >= 100) return false;
  if (!trimmed.includes('念') && !trimmed.includes('读')) return false;
  return RECALL_KEYWORDS.some((kw: string): boolean => trimmed.includes(kw));
};

export const extractLongTextReadingRequest = (text: string): string | null => {
  const trimmed: string = text.trim();
  if (trimmed.length < 200) return null;
  let sepIndex: number = -1;
  for (let i: number = 0; i < Math.min(trimmed.length, 40); i++) {
    const ch: string = trimmed.charAt(i);
    if (ch === '：' || ch === ':' || ch === '\n') {
      sepIndex = i;
      break;
    }
  }
  if (sepIndex < 0) return null;
  const header: string = trimmed.slice(0, sepIndex);
  if (!header.includes('读') && !header.includes('念')) return null;
  const body: string = trimmed.slice(sepIndex + 1).trim();
  return body.length > 0 ? body : null;
};

export const extractVoiceReadingAttachmentFromText = (text: string): VoiceReadingAttachmentRef | null => {
  const headerMarker: string = '[文件上下文]\n来源文件：';
  const bodyMarker: string = '\n内容：\n';
  const endMarker: string = '\n[/文件上下文]';
  const headerStart: number = text.indexOf(headerMarker);
  if (headerStart < 0) return null;
  const headerEnd: number = headerStart + headerMarker.length;
  const bodyStart: number = text.indexOf(bodyMarker, headerEnd);
  if (bodyStart < 0) return null;
  const bodyContentStart: number = bodyStart + bodyMarker.length;
  const endStart: number = text.lastIndexOf(endMarker);
  if (endStart < bodyContentStart) return null;
  const fields: string[] = text.slice(headerEnd, bodyStart).split('\n');
  const name: string = (fields[0] ?? '').trim();
  if (!isVoiceReadableTextFileName(name)) return null;
  let path: string | null = null;
  const pathPrefix: string = '原始文件路径：';
  for (const field of fields) {
    if (field.startsWith(pathPrefix)) {
      const candidate: string = field.slice(pathPrefix.length).trim();
      path = candidate.length > 0 ? candidate : null;
      break;
    }
  }
  const preview: string = text.slice(bodyContentStart, endStart);
  return { name, preview, path };
};

/**
 * Security boundary for full-file reload: ONLY allows files strictly inside the app's
 * preserved selected-attachment upload directory (canonical path without traversal).
 * Never accepts arbitrary paths parsed from chat text.
 */
export const isPathWithinPreservedAttachmentDir = (
  canonicalFilePath: string,
  canonicalAllowedRoot: string,
): boolean => {
  if (canonicalFilePath.length === 0 || canonicalAllowedRoot.length === 0) return false;
  if (canonicalFilePath.includes('\0') || canonicalAllowedRoot.includes('\0')) return false;
  const normRoot: string = canonicalAllowedRoot.replace(/\/+$/, '');
  const normFile: string = canonicalFilePath.replace(/\/+$/, '');
  if (!normRoot.startsWith('/') || !normFile.startsWith('/')) return false;
  const fileSegments: string[] = normFile.split('/');
  for (const seg of fileSegments) {
    if (seg === '..' || seg === '.') return false;
  }
  if (!normFile.startsWith(`${normRoot}/`)) return false;
  const remainder: string = normFile.slice(normRoot.length + 1);
  return remainder.length > 0;
};

export const splitMarkdownForVoiceReading = (markdown: string): string[] => {
  let text: string = markdown.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  text = text.replace(/^[ \t]*(?:[-*_][ \t]*){3,}$/gm, '');
  text = text.replace(/^[ \t]*(?:>[ \t]*)*(?:#{1,6}[ \t]+)?(?:(?:[-*+])[ \t]+)?/gm, '');
  text = text.replace(/!?\[([^\]]*)\]\([^)]+\)/g, '$1');
  text = text.replace(/[`*_]+/g, '');

  const chunks: string[] = [];
  let chunk: string = '';
  let chunkChars: number = 0;

  const flush = (): void => {
    const value: string = chunk.trim();
    if (value.length > 0) chunks.push(value);
    chunk = '';
    chunkChars = 0;
  };

  const add = (sentence: string, sentenceChars: number): void => {
    if (sentenceChars === 0) return;
    if (chunkChars + sentenceChars > 600) flush();
    chunk += sentence;
    chunkChars += sentenceChars;
  };

  const lines: string[] = text.split('\n');
  for (const line of lines) {
    const paragraph: string = line.trim();
    if (paragraph.length === 0) continue;
    if (chunkChars > 0) {
      chunk += '\n\n';
      chunkChars += 2;
    }
    const chars: string[] = Array.from(paragraph);
    let sentence: string = '';
    let sentenceChars: number = 0;
    let lastChar: string = '';
    let pendingSplit: boolean = false;
    for (let i: number = 0; i < chars.length; i++) {
      const ch: string = chars[i];
      const isWhitespace: boolean = /^\s$/.test(ch);
      const isClosing: boolean = CLOSING_PUNCTUATION.includes(ch);
      if (sentenceChars > 0 && !isClosing && (pendingSplit || (lastChar === '.' && isWhitespace))) {
        add(sentence, sentenceChars);
        sentence = '';
        sentenceChars = 0;
        pendingSplit = false;
      }
      sentence += ch;
      sentenceChars += 1;
      lastChar = ch;
      if (SENTENCE_TERMINATORS.includes(ch)) {
        pendingSplit = true;
      } else if (!isClosing) {
        pendingSplit = false;
      }
    }
    add(sentence, sentenceChars);
    if (chunkChars >= 400) flush();
  }
  flush();
  return chunks;
};

export class VoiceReading {
  title: string = '';
  chunks: string[] = [];
  currentIndex: number = 0;
  state: VoiceReadingState = 'idle';

  current(): string | null {
    return this.state === 'reading' && this.currentIndex >= 0 && this.currentIndex < this.chunks.length
      ? this.chunks[this.currentIndex] : null;
  }

  progress(): string | null {
    if (this.state === 'idle' || this.chunks.length === 0) return null;
    const hint: string = this.state === 'reading'
      ? '随时插话可暂停'
      : (this.state === 'completed' ? '已读完' : '已暂停');
    return `朗读《${this.title}》${this.currentIndex + 1}/${this.chunks.length} · ${hint}`;
  }

  reset(): void {
    this.title = '';
    this.chunks = [];
    this.currentIndex = 0;
    this.state = 'idle';
  }

  start(title: string, chunks: string[]): void {
    this.reset();
    if (chunks.length === 0) return;
    this.title = title;
    this.chunks = chunks.slice();
    this.currentIndex = 0;
    this.state = 'reading';
  }

  pause(): void {
    if (this.state === 'reading') {
      this.state = 'pausedForChat';
    }
  }

  apply(command: VoiceReadingCommand): void {
    if (this.chunks.length === 0) return;
    if (command === 'stop') {
      this.reset();
      return;
    }
    if (command === 'resume' || command === 'repeatChunk') {
      this.state = 'reading';
      return;
    }
    if (command === 'skip') {
      if (this.currentIndex + 1 >= this.chunks.length) {
        this.state = 'completed';
      } else {
        this.currentIndex += 1;
        this.state = 'reading';
      }
    }
  }
}
