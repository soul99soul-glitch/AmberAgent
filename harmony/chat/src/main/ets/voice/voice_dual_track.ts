// voice_dual_track.ts — 「口播摘要 + 屏幕图文」双轨交付纯逻辑（纯 ArkTS，零 SDK 依赖）
// 完整图文、链接、代码块与 Markdown 列表保留在对话流中；
// 回传语音侧的内容剥离排版符号与冗长细节，仅提炼 1–2 句自然口播结论，并在有屏幕富内容时提醒用户查看对话。

import { stripAssistantBubbleSplitMarkers } from '../chat/assistant_bubble_split.ts';
import {
  CODE_BLOCK_SPOKEN_CUE,
  LINK_SPOKEN_CUE,
  TABLE_SPOKEN_CUE,
  normalizeForSpeech,
} from './speech_text_normalizer.ts';

export const VOICE_DUAL_TRACK_DEFAULT_MAX_CHARS: number = 130;

export interface VoiceDualTrackSummary {
  spokenSummary: string;
  hasRichScreenContent: boolean;
  hasCodeOrTable: boolean;
  hasLinks: boolean;
  hasImages: boolean;
  hasLongList: boolean;
}

const FENCED_CODE_RE: RegExp = /^\s*(?:`{3,}|~{3,})/m;
const MARKDOWN_IMAGE_RE: RegExp = /!\[[^\]]*\]\([^)]+\)/g;
const MARKDOWN_LINK_RE: RegExp = /\[([^\]]+)\]\(([^)]+)\)/g;
const RAW_URL_RE: RegExp = /(?:https?:\/\/|www\.)[^\s)<>，。！？；、]+/gi;
const TABLE_SEP_RE: RegExp = /^[^\n]*\|[^\n]*\r?\n[ \t|:]*-+[-: \t]*\|[-|: \t]*$/m;
const LIST_LINE_RE: RegExp = /^\s*(?:[-*+•]|\d+[.)、])\s+/;

const countListLines = (text: string): number => {
  const lines: string[] = text.split(/\r?\n/);
  let count: number = 0;
  for (let i: number = 0; i < lines.length; i++) {
    if (LIST_LINE_RE.test(lines[i])) count++;
  }
  return count;
};

const stripRichBlocksForSummary = (raw: string): string => {
  let cleaned: string = stripAssistantBubbleSplitMarkers(raw, false);
  // Remove markdown image syntax completely
  cleaned = cleaned.replace(MARKDOWN_IMAGE_RE, ' ');
  // Replace markdown links with link text only
  cleaned = cleaned.replace(MARKDOWN_LINK_RE, '$1');
  // Remove raw URLs
  cleaned = cleaned.replace(RAW_URL_RE, ' ');

  // Keep table separators and fences intact so the normalizer can remove each complete block.
  cleaned = normalizeForSpeech(cleaned);
  // Remove any placeholder cues injected by normalizer so we append a single unified natural cue
  cleaned = cleaned
    .split(CODE_BLOCK_SPOKEN_CUE).join(' ')
    .split(TABLE_SPOKEN_CUE).join(' ')
    .split(LINK_SPOKEN_CUE).join(' ')
    .replace(/[\r\n]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  return cleaned;
};

const splitIntoSpokenSentences = (text: string): string[] => {
  if (text.length === 0) return [];
  const sentences: string[] = [];
  let start: number = 0;
  for (let i: number = 0; i < text.length; i++) {
    const ch: string = text.charAt(i);
    const isTerminal: boolean = ch === '。' || ch === '！' || ch === '？'
      || ch === '!' || ch === '?'
      || (ch === '.' && (i + 1 >= text.length || text.charAt(i + 1) === ' '));
    if (isTerminal) {
      const seg: string = text.substring(start, i + 1).trim();
      if (seg.length > 0) sentences.push(seg);
      start = i + 1;
    }
  }
  if (start < text.length) {
    const tail: string = text.substring(start).trim();
    if (tail.length > 0) sentences.push(tail);
  }
  return sentences;
};

const clipToCharLimit = (text: string, maxChars: number): string => {
  const chars: string[] = Array.from(text.trim());
  if (chars.length <= maxChars) return text.trim();
  const sliced: string = chars.slice(0, maxChars - 1).join('').trim();
  const cleanTail: string = sliced.replace(/[，,、；;：:\s]+$/, '');
  return `${cleanTail}。`;
};

const alreadyMentionsScreenRecord = (text: string): boolean => {
  return text.indexOf('对话里') >= 0
    || text.indexOf('发到对话') >= 0
    || text.indexOf('聊天记录') >= 0
    || text.indexOf('文字记录') >= 0
    || text.indexOf('发在屏幕') >= 0
    || text.indexOf('发给你了') >= 0;
};

export interface VoiceSummaryOptions {
  speakFullProse?: boolean;
  streaming?: boolean;
  producedVisibleTimelineReply?: boolean;
}

export const buildVoiceDualTrackSummary = (
  rawText: string,
  maxChars: number = VOICE_DUAL_TRACK_DEFAULT_MAX_CHARS,
  options: VoiceSummaryOptions = {},
): VoiceDualTrackSummary => {
  const limit: number = Math.max(1, Math.floor(maxChars));
  const trimmed: string = rawText.trim();
  if (trimmed.length === 0) {
    return {
      spokenSummary: '',
      hasRichScreenContent: false,
      hasCodeOrTable: false,
      hasLinks: false,
      hasImages: false,
      hasLongList: false,
    };
  }

  const hasCode: boolean = FENCED_CODE_RE.test(trimmed);
  const hasTable: boolean = TABLE_SEP_RE.test(trimmed);
  const hasCodeOrTable: boolean = hasCode || hasTable;
  const hasImages: boolean = MARKDOWN_IMAGE_RE.test(trimmed);
  MARKDOWN_IMAGE_RE.lastIndex = 0;
  const hasLinks: boolean = MARKDOWN_LINK_RE.test(trimmed) || RAW_URL_RE.test(trimmed);
  MARKDOWN_LINK_RE.lastIndex = 0;
  RAW_URL_RE.lastIndex = 0;
  const hasLongList: boolean = countListLines(trimmed) >= 3;
  const hasHeading: boolean = /^ {0,3}#{1,6}\s+/m.test(trimmed);
  const hasRichScreenContent: boolean = hasCodeOrTable || hasLinks || hasImages || hasLongList || hasHeading;
  const plain: string = stripRichBlocksForSummary(trimmed);
  if (options.streaming) {
    // An unfinished link label or emphasis span can change the normalized lead on the next delta.
    const first = splitIntoSpokenSentences(plain)[0] ?? '';
    const lead = !hasRichScreenContent && first.length <= limit && !/[\[*_]/.test(first)
      && /[。！？!?]$/.test(first) ? first : '';
    return { spokenSummary: lead, hasRichScreenContent, hasCodeOrTable, hasLinks, hasImages, hasLongList };
  }
  if (!hasRichScreenContent && options.speakFullProse !== false) {
    return { spokenSummary: plain, hasRichScreenContent, hasCodeOrTable, hasLinks, hasImages, hasLongList };
  }

  const sentences: string[] = splitIntoSpokenSentences(plain);
  const chosen: string[] = [];
  let charBudget: number = 0;
  const maxSentences: number = hasRichScreenContent ? 1 : 2;

  for (let i: number = 0; i < sentences.length && chosen.length < maxSentences; i++) {
    const sentence: string = sentences[i];
    const len: number = Array.from(sentence).length;
    if (chosen.length === 0) {
      chosen.push(len > limit ? clipToCharLimit(sentence, limit) : sentence);
      charBudget += Array.from(chosen[0]).length;
    } else if (charBudget + len + 1 <= limit) {
      chosen.push(sentence);
      charBudget += len;
    } else {
      break;
    }
  }

  let spoken: string = chosen.join(' ').trim();
  if (hasRichScreenContent && options.producedVisibleTimelineReply === true && !alreadyMentionsScreenRecord(spoken)) {
    const cue: string = hasCode ? '完整代码我发在对话里了。'
      : (hasLinks ? '具体链接和详情我发在对话里了。' : '完整内容我发在对话里了。');
    const needsSep: boolean = spoken.length > 0
      && !spoken.endsWith('。') && !spoken.endsWith('！') && !spoken.endsWith('？')
      && !spoken.endsWith('.') && !spoken.endsWith('!') && !spoken.endsWith('?');
    spoken = needsSep ? `${spoken}。${cue}` : `${spoken}${cue}`;
  }

  return {
    spokenSummary: spoken || '内容已整理好。',
    hasRichScreenContent: hasRichScreenContent,
    hasCodeOrTable: hasCodeOrTable,
    hasLinks: hasLinks,
    hasImages: hasImages,
    hasLongList: hasLongList,
  };
};

export const formatDelegationOutcomeForRealtime = (
  rawOutcome: string,
  extraNotices: string[] = [],
  maxChars: number = VOICE_DUAL_TRACK_DEFAULT_MAX_CHARS,
  options: VoiceSummaryOptions = {},
): string => {
  const dual: VoiceDualTrackSummary = buildVoiceDualTrackSummary(rawOutcome, maxChars, options);
  const parts: string[] = [];
  if (dual.spokenSummary.length > 0) {
    parts.push(dual.spokenSummary);
  }
  for (let i: number = 0; i < extraNotices.length; i++) {
    const note: string = stripRichBlocksForSummary(extraNotices[i]);
    if (note.length > 0) parts.push(note);
  }
  if (parts.length === 0) {
    return '主脑已完成处理，但没有返回额外文本。';
  }
  const style: string = dual.hasRichScreenContent || options.speakFullProse === false
    ? '请用 1–2 句自然口语直接转述' : '请完整自然转述口语正文';
  return `【主脑核实结论（${style}，不要念符号或链接）】\n${parts.join('\n')}`;
};
