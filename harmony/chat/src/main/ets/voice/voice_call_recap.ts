// voice_call_recap.ts — 挂断后全量通话纪要 + 顺口待办 + 长期事实提取与去重（纯 ArkTS，零 SDK 依赖）
// 原则：
// 1. 仅当通话有真实轮次（turnCount > 0）时产出纪要；无有效轮次返回空；
// 2. 常规通话（≤ 12,000 字）将整场完整转写喂给异步轻量辅助模型总结；超长通话按时间段自动分块摘要再汇总（Map-Reduce）；
// 3. 本地离线/降级兜底覆盖全通话头/中/尾均匀抽样，不再仅前 4 条截断；
// 4. 按通话轮数/时长动态调整要点条数（短通话 2–4 条、长通话 4–8 条），写入前标准化去重待办与长期事实。

import { isSensitiveMemoryContent } from '../chat/memory_prompt_builder.ts';
import type { VoiceCallTranscriptEntry } from './voice_call_record.ts';
import { computeVoiceCallTurnCount, formatVoiceCallEntryTime } from './voice_call_record.ts';
import { isExplicitStopCommand, isLightweightBackchannel } from './voice_call_state.ts';

export interface VoiceExtractedTodo {
  title: string;
  note: string;
}

export interface VoiceExtractedFact {
  content: string;
}

export interface VoiceCallRecapResult {
  hasMeaningfulContent: boolean;
  bullets: string[];
  extractedTodos: VoiceExtractedTodo[];
  extractedFacts: VoiceExtractedFact[];
}

export interface VoiceRecapBulletTarget {
  min: number;
  max: number;
}

export interface VoiceCallTranscriptChunk {
  index: number;
  total: number;
  startTime: string;
  endTime: string;
  text: string;
}

export interface VoiceCallRecapGenerateOptions {
  agentDisplayName?: string;
  durationSeconds?: number;
  generateText?: (prompt: string) => Promise<string>;
  singlePassMaxChars?: number;
  chunkMaxChars?: number;
}

export const VOICE_RECAP_SHORT_MIN_BULLETS: number = 2;
export const VOICE_RECAP_SHORT_MAX_BULLETS: number = 4;
export const VOICE_RECAP_LONG_MIN_BULLETS: number = 4;
export const VOICE_RECAP_LONG_MAX_BULLETS: number = 8;
export const VOICE_RECAP_MAX_BULLETS: number = VOICE_RECAP_LONG_MAX_BULLETS;
export const VOICE_RECAP_SINGLE_PASS_MAX_CHARS: number = 12000;
export const VOICE_RECAP_CHUNK_MAX_CHARS: number = 8000;
export const VOICE_RECAP_MAX_TODOS: number = 5;
export const VOICE_RECAP_MAX_FACTS: number = 5;

const HANGUP_PHRASES: string[] = [
  '挂了吧', '拜拜', '再见', '先这样', '先挂了', '挂断', '结束通话', '回头聊', 'bye', 'goodbye',
];

const TODO_PATTERNS: RegExp[] = [
  /^(?:(?:请|麻烦你|顺便)\s*)?(?:提醒我|记得|别忘了|不要忘了|帮我记一下要?|待办[：:]?\s*|回头要?|等会儿要?|明天要?|今晚要?|下午要?|待会儿要?)([^。！？!?\n]{3,60})/,
  /^(?:please\s+)?(?:remind me to|todo[:\s]+|don't forget to)\s*([^.!?\n]{3,80})/i,
];

const FACT_PATTERNS: RegExp[] = [
  /^(?:(?:请)?记住)?(?:以后都|我平时|我习惯|我喜欢|我不喜欢|我讨厌|我住在|我的生日是?)[^。！？!?\n]{2,56}/,
  /^(?:(?:请)?记住)?(?:我在[^，。！？]{1,12}工作|我对[^，。！？]{1,12}过敏)/,
];

const isSensitiveRecapText = (text: string): boolean =>
  isSensitiveMemoryContent(text) ||
  /验证码|口令|私钥|api[ _-]?key|access[ _-]?token|bearer\s|verification[ _-]?code|otp\b/i.test(text);

const normalizeKey = (raw: string): string => {
  return raw
    .trim()
    .toLowerCase()
    .replace(/[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+/g, '');
};

const clipText = (raw: string, maxChars: number): string => {
  const collapsed: string = raw.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  const chars: string[] = Array.from(collapsed);
  if (chars.length <= maxChars) return collapsed;
  return `${chars.slice(0, Math.max(1, maxChars - 1)).join('')}…`;
};

const isFillerOrHangup = (text: string): boolean => {
  const trimmed: string = text.trim();
  if (trimmed.length < 2) return true;
  if (isLightweightBackchannel(trimmed) || isExplicitStopCommand(trimmed)) return true;
  const compact: string = normalizeKey(trimmed);
  for (let i: number = 0; i < HANGUP_PHRASES.length; i++) {
    if (compact === normalizeKey(HANGUP_PHRASES[i])) return true;
  }
  return false;
};

const cleanTodoCandidate = (raw: string): string => {
  let cleaned: string = raw
    .replace(/^[，,、：:\s]+/, '')
    .replace(/[，,、；;：:\s]+$/, '')
    .replace(/^(?:一下|去|把|给|一下去)/, '')
    .trim();
  if (cleaned.endsWith('一下')) {
    cleaned = cleaned.substring(0, cleaned.length - 2).trim();
  }
  return clipText(cleaned, 48);
};

const cleanFactCandidate = (fullClause: string): string => {
  const trimmed: string = fullClause
    .replace(/^[，,、：:\s]+/, '')
    .replace(/[，,、；;：:\s]+$/, '')
    .replace(/^(?:请)?记住/, '')
    .trim();
  return clipText(trimmed, 72);
};

const splitClauses = (text: string): string[] => {
  const parts: string[] = text.split(/[。！？!?\n]+/);
  const out: string[] = [];
  for (let i: number = 0; i < parts.length; i++) {
    const trimmed: string = parts[i].trim();
    if (trimmed.length > 0) out.push(trimmed);
  }
  return out;
};

export const resolveVoiceRecapBulletTarget = (
  turnCount: number,
  durationSeconds: number = 0,
): VoiceRecapBulletTarget => {
  const safeTurns: number = Math.max(0, Math.floor(turnCount));
  const safeDuration: number = Math.max(0, Math.floor(durationSeconds));
  if (safeTurns >= 10 || safeDuration >= 360) {
    return { min: VOICE_RECAP_LONG_MIN_BULLETS, max: VOICE_RECAP_LONG_MAX_BULLETS };
  }
  if (safeTurns >= 6 || safeDuration >= 180) {
    return { min: 3, max: 6 };
  }
  return { min: VOICE_RECAP_SHORT_MIN_BULLETS, max: VOICE_RECAP_SHORT_MAX_BULLETS };
};

const formatSingleTranscriptLine = (
  entry: VoiceCallTranscriptEntry,
  agentName: string,
): string => {
  const clean: string = entry.text.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (clean.length === 0) return '';
  const speaker: string = entry.role === 'user' ? '用户' : agentName;
  const ts: string = formatVoiceCallEntryTime(entry.createdAt);
  return ts.length > 0 ? `[${ts}] ${speaker}：${clean}` : `${speaker}：${clean}`;
};

export const formatVoiceCallTranscriptForRecap = (
  entries: VoiceCallTranscriptEntry[],
  agentDisplayName: string = 'Amber',
): string => {
  const agentName: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const lines: string[] = [];
  for (let i: number = 0; i < entries.length; i++) {
    const line: string = formatSingleTranscriptLine(entries[i], agentName);
    if (line.length > 0) lines.push(line);
  }
  return lines.join('\n');
};

interface RawTranscriptChunk {
  startTime: string;
  endTime: string;
  lines: string[];
}

interface ExtractedTodosAndFacts {
  todos: VoiceExtractedTodo[];
  facts: VoiceExtractedFact[];
}

export const chunkVoiceCallTranscriptEntries = (
  entries: VoiceCallTranscriptEntry[],
  agentDisplayName: string = 'Amber',
  maxChunkChars: number = VOICE_RECAP_CHUNK_MAX_CHARS,
): VoiceCallTranscriptChunk[] => {
  const agentName: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const limit: number = Math.max(500, Math.floor(maxChunkChars));
  const rawChunks: RawTranscriptChunk[] = [];
  let currentLines: string[] = [];
  let currentChars: number = 0;
  let currentStart: string = '';
  let currentEnd: string = '';

  const flushCurrent = (): void => {
    if (currentLines.length === 0) return;
    rawChunks.push({
      startTime: currentStart,
      endTime: currentEnd,
      lines: currentLines,
    });
    currentLines = [];
    currentChars = 0;
    currentStart = '';
    currentEnd = '';
  };

  for (let i: number = 0; i < entries.length; i++) {
    const entry: VoiceCallTranscriptEntry = entries[i];
    const formatted: string = formatSingleTranscriptLine(entry, agentName);
    if (formatted.length === 0) continue;
    const ts: string = formatVoiceCallEntryTime(entry.createdAt);

    // If a single line exceeds limit, split it into bounded segments without losing content.
    if (formatted.length > limit) {
      flushCurrent();
      let offset: number = 0;
      while (offset < formatted.length) {
        const piece: string = formatted.substring(offset, Math.min(formatted.length, offset + limit));
        rawChunks.push({
          startTime: ts,
          endTime: ts,
          lines: [piece],
        });
        offset += limit;
      }
      continue;
    }

    const projected: number = currentChars === 0 ? formatted.length : (currentChars + 1 + formatted.length);
    if (currentLines.length > 0 && projected > limit) {
      flushCurrent();
    }
    if (currentStart.length === 0 && ts.length > 0) currentStart = ts;
    if (ts.length > 0) currentEnd = ts;
    currentLines.push(formatted);
    currentChars = currentChars === 0 ? formatted.length : (currentChars + 1 + formatted.length);
  }
  flushCurrent();

  const total: number = rawChunks.length;
  const out: VoiceCallTranscriptChunk[] = [];
  for (let i: number = 0; i < total; i++) {
    const item = rawChunks[i];
    out.push({
      index: i + 1,
      total: total,
      startTime: item.startTime,
      endTime: item.endTime,
      text: item.lines.join('\n'),
    });
  }
  return out;
};

const extractDeterministicTodosAndFacts = (
  meaningful: VoiceCallTranscriptEntry[],
): ExtractedTodosAndFacts => {
  const todos: VoiceExtractedTodo[] = [];
  const todoKeys: Set<string> = new Set<string>();
  const facts: VoiceExtractedFact[] = [];
  const factKeys: Set<string> = new Set<string>();

  for (let i: number = 0; i < meaningful.length; i++) {
    const entry: VoiceCallTranscriptEntry = meaningful[i];
    if (entry.role !== 'user') continue;
    const clauses: string[] = splitClauses(entry.text);
    for (let cIdx: number = 0; cIdx < clauses.length; cIdx++) {
      const clause: string = clauses[cIdx];
      if (todos.length < VOICE_RECAP_MAX_TODOS) {
        for (let pIdx: number = 0; pIdx < TODO_PATTERNS.length; pIdx++) {
          const m: RegExpMatchArray | null = clause.match(TODO_PATTERNS[pIdx]);
          if (m !== null && m[1] !== undefined) {
            const title: string = cleanTodoCandidate(m[1]);
            const key: string = normalizeKey(title);
            if (title.length >= 3 && key.length >= 3 && !todoKeys.has(key)) {
              todoKeys.add(key);
              todos.push({
                title: title,
                note: `语音通话顺口提及：${clipText(clause, 100)}`,
              });
              break;
            }
          }
        }
      }

      if (facts.length < VOICE_RECAP_MAX_FACTS) {
        for (let fIdx: number = 0; fIdx < FACT_PATTERNS.length; fIdx++) {
          const fm: RegExpMatchArray | null = clause.match(FACT_PATTERNS[fIdx]);
          if (fm !== null && fm[0] !== undefined) {
            const content: string = cleanFactCandidate(fm[0]);
            const key: string = normalizeKey(content);
            if (content.length >= 5 && key.length >= 4 && !factKeys.has(key)) {
              factKeys.add(key);
              facts.push({ content: content });
              break;
            }
          }
        }
      }
    }
  }
  return { todos: todos, facts: facts };
};

// Uniformly pick `count` indices spanning [0, length - 1] so head, middle, and tail are always covered.
const selectUniformSampleIndices = (length: number, count: number): number[] => {
  if (length <= 0 || count <= 0) return [];
  if (length <= count) {
    const all: number[] = [];
    for (let i: number = 0; i < length; i++) all.push(i);
    return all;
  }
  if (count === 1) return [0];
  const out: number[] = [];
  const used: Set<number> = new Set<number>();
  for (let slot: number = 0; slot < count; slot++) {
    const idx: number = Math.round((slot * (length - 1)) / (count - 1));
    if (!used.has(idx)) {
      used.add(idx);
      out.push(idx);
    }
  }
  return out;
};

interface SpokenBeat {
  userText: string;
  assistantText: string;
  positionRatio: number;
}

const groupMeaningfulBeats = (meaningful: VoiceCallTranscriptEntry[]): SpokenBeat[] => {
  const beats: SpokenBeat[] = [];
  const total: number = Math.max(1, meaningful.length - 1);
  let i: number = 0;
  while (i < meaningful.length) {
    const cur: VoiceCallTranscriptEntry = meaningful[i];
    if (cur.role === 'user') {
      let userText: string = cur.text;
      let assistantText: string = '';
      let j: number = i + 1;
      while (j < meaningful.length && meaningful[j].role === 'user') {
        if (meaningful[j].text.length > userText.length) {
          userText = meaningful[j].text;
        }
        j++;
      }
      while (j < meaningful.length && meaningful[j].role === 'assistant') {
        assistantText = meaningful[j].text;
        j++;
      }
      beats.push({
        userText: userText,
        assistantText: assistantText,
        positionRatio: i / total,
      });
      i = j;
    } else {
      beats.push({
        userText: '',
        assistantText: cur.text,
        positionRatio: i / total,
      });
      i++;
    }
  }
  return beats;
};

const stageLabelForRatio = (ratio: number, isFirst: boolean, isLast: boolean): string => {
  if (isFirst) return '开场主题';
  if (isLast) return '收尾进展';
  if (ratio < 0.4) return '前段讨论';
  if (ratio <= 0.72) return '中段推进';
  return '后段讨论';
};

export const extractVoiceCallRecap = (
  entries: VoiceCallTranscriptEntry[],
  agentDisplayName: string = 'Amber',
  durationSeconds: number = 0,
): VoiceCallRecapResult => {
  const empty: VoiceCallRecapResult = {
    hasMeaningfulContent: false,
    bullets: [],
    extractedTodos: [],
    extractedFacts: [],
  };
  if (entries.length === 0) return empty;
  const turnCount: number = computeVoiceCallTurnCount(entries);
  if (turnCount <= 0) return empty;

  const meaningful: VoiceCallTranscriptEntry[] = [];
  for (let i: number = 0; i < entries.length; i++) {
    if (!isFillerOrHangup(entries[i].text) && !isSensitiveRecapText(entries[i].text)) {
      meaningful.push(entries[i]);
    }
  }
  if (!meaningful.some((entry: VoiceCallTranscriptEntry): boolean => entry.role === 'user')) return empty;

  const agentName: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';
  const extracted = extractDeterministicTodosAndFacts(meaningful);
  const todos: VoiceExtractedTodo[] = extracted.todos;
  const facts: VoiceExtractedFact[] = extracted.facts;
  const target: VoiceRecapBulletTarget = resolveVoiceRecapBulletTarget(turnCount, durationSeconds);

  const bullets: string[] = [];
  const bulletKeys: Set<string> = new Set<string>();

  const pushBullet = (text: string): void => {
    if (bullets.length >= target.max) return;
    const cleaned: string = clipText(text, 76);
    const key: string = normalizeKey(cleaned);
    if (cleaned.length < 3 || bulletKeys.has(key)) return;
    bulletKeys.add(key);
    bullets.push(cleaned);
  };

  // Reserve 1 slot for explicit todo/fact highlight if available and target allows
  const hasHighlight: boolean = todos.length > 0 || facts.length > 0;
  const beats: SpokenBeat[] = groupMeaningfulBeats(meaningful);

  if (beats.length <= 2) {
    // Short 1-2 beat call: cover opening ask, assistant conclusion, second beat, and todo/fact
    if (beats.length > 0 && beats[0].userText.length > 0) {
      pushBullet(`讨论主题：${clipText(beats[0].userText, 56)}`);
    }
    for (let i: number = meaningful.length - 1; i >= 0; i--) {
      if (meaningful[i].role === 'assistant') {
        pushBullet(`${agentName} 结论：${clipText(meaningful[i].text, 56)}`);
        break;
      }
    }
    if (beats.length > 1 && beats[1].userText.length > 0) {
      pushBullet(`补充交流：${clipText(beats[1].userText, 56)}`);
    }
  } else {
    // Multi-turn call: uniformly sample beats across head, middle, and tail
    const beatSlots: number = Math.max(
      2,
      Math.min(beats.length, hasHighlight ? target.max - 1 : target.max),
    );
    const sampleIndices: number[] = selectUniformSampleIndices(beats.length, beatSlots);
    for (let s: number = 0; s < sampleIndices.length; s++) {
      const bIdx: number = sampleIndices[s];
      const beat: SpokenBeat = beats[bIdx];
      const isFirst: boolean = s === 0;
      const isLast: boolean = s === sampleIndices.length - 1;
      const stage: string = stageLabelForRatio(beat.positionRatio, isFirst, isLast);
      if (beat.userText.length > 0 && beat.assistantText.length > 0) {
        if (isLast) {
          pushBullet(`${stage}：${clipText(beat.userText, 28)}；${agentName}：${clipText(beat.assistantText, 30)}`);
        } else {
          pushBullet(`${stage}：${clipText(beat.userText, 48)}`);
        }
      } else if (beat.userText.length > 0) {
        pushBullet(`${stage}：${clipText(beat.userText, 56)}`);
      } else if (beat.assistantText.length > 0) {
        pushBullet(`${stage}（${agentName}）：${clipText(beat.assistantText, 52)}`);
      }
    }
    // Ensure final substantive assistant conclusion is covered if space remains
    if (bullets.length < target.max) {
      for (let i: number = meaningful.length - 1; i >= 0; i--) {
        if (meaningful[i].role === 'assistant') {
          pushBullet(`${agentName} 收尾：${clipText(meaningful[i].text, 56)}`);
          break;
        }
      }
    }
  }

  if (todos.length > 0 && bullets.length < target.max) {
    pushBullet(`顺口待办：${todos[0].title}`);
  } else if (facts.length > 0 && bullets.length < target.max) {
    pushBullet(`记录偏好：${facts[0].content}`);
  }

  // Ensure at least 1 bullet when meaningful entries exist
  if (bullets.length === 0) {
    const first: VoiceCallTranscriptEntry = meaningful[0];
    const who: string = first.role === 'user' ? '我' : agentName;
    pushBullet(`${who}：${clipText(first.text, 56)}`);
  }

  return {
    hasMeaningfulContent: true,
    bullets: bullets,
    extractedTodos: todos,
    extractedFacts: facts,
  };
};

const stripBulletPrefix = (line: string): string => {
  return line
    .trim()
    .replace(/^(?:[-*•·]+|\d+[.)、])\s*/, '')
    .trim();
};

export interface ParsedVoiceRecapLlmOutput {
  bullets: string[];
  todos: VoiceExtractedTodo[];
  facts: VoiceExtractedFact[];
}

export const parseVoiceCallRecapLlmOutput = (
  raw: string,
  maxBullets: number = VOICE_RECAP_MAX_BULLETS,
): ParsedVoiceRecapLlmOutput => {
  const limit: number = Math.max(1, Math.min(VOICE_RECAP_LONG_MAX_BULLETS, Math.floor(maxBullets)));
  const bullets: string[] = [];
  const bulletKeys: Set<string> = new Set<string>();
  const todos: VoiceExtractedTodo[] = [];
  const facts: VoiceExtractedFact[] = [];

  const pushBullet = (candidate: string): void => {
    if (bullets.length >= limit || isSensitiveRecapText(candidate)) return;
    const cleaned: string = clipText(stripBulletPrefix(candidate), 88);
    const key: string = normalizeKey(cleaned);
    if (cleaned.length < 3 || bulletKeys.has(key)) return;
    bulletKeys.add(key);
    bullets.push(cleaned);
  };

  const trimmed: string = raw.trim();
  if (trimmed.length === 0) {
    return { bullets: [], todos: [], facts: [] };
  }

  // Try JSON payload first: {"bullets": [...], "todos": [...], "facts": [...]}
  const startBrace: number = trimmed.indexOf('{');
  const endBrace: number = trimmed.lastIndexOf('}');
  if (startBrace >= 0 && endBrace > startBrace) {
    try {
      const parsed = JSON.parse(trimmed.substring(startBrace, endBrace + 1)) as Record<string, Object>;
      if (parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const rawBullets = parsed['bullets'];
        if (Array.isArray(rawBullets)) {
          for (let i: number = 0; i < rawBullets.length; i++) {
            const item = rawBullets[i];
            if (typeof item === 'string') pushBullet(item as string);
          }
        }
        const rawTodos = parsed['todos'];
        if (Array.isArray(rawTodos)) {
          for (let i: number = 0; i < rawTodos.length && todos.length < VOICE_RECAP_MAX_TODOS; i++) {
            const item = rawTodos[i];
            if (typeof item === 'string' && !isSensitiveRecapText(item)) {
              const title: string = cleanTodoCandidate(item as string);
              if (title.length >= 3) todos.push({ title: title, note: '语音通话纪要提取' });
            } else if (item !== null && typeof item === 'object') {
              const obj = item as Record<string, Object>;
              const titleRaw: string = typeof obj['title'] === 'string' ? obj['title'] as string : '';
              const noteRaw: string = typeof obj['note'] === 'string' ? obj['note'] as string : '';
              if (isSensitiveRecapText(titleRaw) || isSensitiveRecapText(noteRaw)) continue;
              const title: string = cleanTodoCandidate(titleRaw);
              if (title.length >= 3) {
                todos.push({
                  title: title,
                  note: noteRaw.trim().length > 0 ? clipText(noteRaw, 100) : '语音通话纪要提取',
                });
              }
            }
          }
        }
        const rawFacts = parsed['facts'];
        if (Array.isArray(rawFacts)) {
          for (let i: number = 0; i < rawFacts.length && facts.length < VOICE_RECAP_MAX_FACTS; i++) {
            const item = rawFacts[i];
            if (typeof item === 'string' && !isSensitiveRecapText(item)) {
              const content: string = clipText(item as string, 72);
              if (content.length >= 5) facts.push({ content: content });
            } else if (item !== null && typeof item === 'object') {
              const obj = item as Record<string, Object>;
              const contentRaw: string = typeof obj['content'] === 'string' ? obj['content'] as string : '';
              if (isSensitiveRecapText(contentRaw)) continue;
              const content: string = clipText(contentRaw, 72);
              if (content.length >= 5) facts.push({ content: content });
            }
          }
        }
        return { bullets: bullets, todos: todos, facts: facts };
      }
    } catch (_e) {
      return { bullets: [], todos: [], facts: [] };
    }
  }

  // Fallback: plain bullet / numbered lines
  const lines: string[] = trimmed.split(/\r?\n/);
  for (let i: number = 0; i < lines.length; i++) {
    const line: string = lines[i].trim();
    if (!/^(?:[-*•·]+|\d+[.)、])\s*/.test(line)) continue;
    pushBullet(line);
  }
  return { bullets: bullets, todos: todos, facts: facts };
};

const buildSinglePassRecapPrompt = (
  transcript: string,
  target: VoiceRecapBulletTarget,
  durationSeconds: number,
): string => {
  const durationHint: string = durationSeconds > 0 ? `（通话约 ${Math.max(1, Math.round(durationSeconds / 60))} 分钟）` : '';
  return [
    `请根据以下整场语音通话的完整转写${durationHint}，生成覆盖通话开头、中段和结尾的精炼中文纪要，切勿只总结最后几轮。`,
    `要求：`,
    `1. 输出严格合法的 JSON，不要附加 Markdown 代码块或多余说明：{"bullets":["..."],"todos":["..."],"facts":["..."]}`,
    `2. bullets 输出 ${target.min} 到 ${target.max} 条，按时间顺序完整涵盖整通电话讨论的关键主题、决定和结论，每条简洁自然、不超过 50 字。`,
    `3. todos 仅提取用户明确说要做的待办（无则输出空数组 []）；facts 仅提取用户明确提到的长期个人偏好/事实（无则输出空数组 []）。`,
    ``,
    `<voice_transcript>`,
    transcript,
    `</voice_transcript>`,
  ].join('\n');
};

const buildChunkMapRecapPrompt = (chunk: VoiceCallTranscriptChunk): string => {
  const timeRange: string = chunk.startTime.length > 0 && chunk.endTime.length > 0
    ? `（时间段 ${chunk.startTime}–${chunk.endTime}）`
    : '';
  return [
    `这是一场较长语音通话的第 ${chunk.index}/${chunk.total} 段转写${timeRange}。`,
    `请提取本段中讨论的核心主题、关键决定、重要结论，以及用户明确提及的待办或个人事实，输出 2–4 条简洁中文要点（不要编造，不要丢掉本段重点）。`,
    ``,
    `<segment_${chunk.index}>`,
    chunk.text,
    `</segment_${chunk.index}>`,
  ].join('\n');
};

const buildChunkReduceRecapPrompt = (
  segmentSummaries: string[],
  target: VoiceRecapBulletTarget,
  durationSeconds: number,
): string => {
  const durationHint: string = durationSeconds > 0 ? `（通话约 ${Math.max(1, Math.round(durationSeconds / 60))} 分钟）` : '';
  return [
    `以下是一场完整语音通话按时间顺序分段的摘要${durationHint}。请将全部分段合并为一份覆盖整场通话头、中、尾的最终纪要，不能遗漏前段或中段重点。`,
    `要求：`,
    `1. 输出严格合法的 JSON，不要附加 Markdown 代码块或多余说明：{"bullets":["..."],"todos":["..."],"facts":["..."]}`,
    `2. bullets 输出 ${target.min} 到 ${target.max} 条，按时间脉络去重整合，每条简洁清晰、不超过 50 字。`,
    `3. todos 仅保留用户明确提到的待办（无则 []）；facts 仅保留长期个人偏好/事实（无则 []）。`,
    ``,
    `<segment_summaries>`,
    segmentSummaries.join('\n\n'),
    `</segment_summaries>`,
  ].join('\n');
};

const mergeExtractedTodos = (
  primary: VoiceExtractedTodo[],
  secondary: VoiceExtractedTodo[],
): VoiceExtractedTodo[] => {
  const out: VoiceExtractedTodo[] = [];
  const seen: string[] = [];
  const combined: VoiceExtractedTodo[] = primary.concat(secondary);
  for (let i: number = 0; i < combined.length && out.length < VOICE_RECAP_MAX_TODOS; i++) {
    const unique: VoiceExtractedTodo[] = deduplicateVoiceTodos([combined[i]], seen);
    if (unique.length > 0) {
      out.push(unique[0]);
      seen.push(unique[0].title);
    }
  }
  return out;
};

const mergeExtractedFacts = (
  primary: VoiceExtractedFact[],
  secondary: VoiceExtractedFact[],
): VoiceExtractedFact[] => {
  const out: VoiceExtractedFact[] = [];
  const seen: string[] = [];
  const combined: VoiceExtractedFact[] = primary.concat(secondary);
  for (let i: number = 0; i < combined.length && out.length < VOICE_RECAP_MAX_FACTS; i++) {
    const unique: VoiceExtractedFact[] = deduplicateVoiceFacts([combined[i]], seen);
    if (unique.length > 0) {
      out.push(unique[0]);
      seen.push(unique[0].content);
    }
  }
  return out;
};

export const generateVoiceCallRecap = async (
  entries: VoiceCallTranscriptEntry[],
  options: VoiceCallRecapGenerateOptions = {},
): Promise<VoiceCallRecapResult> => {
  const agentName: string = options.agentDisplayName !== undefined && options.agentDisplayName.trim().length > 0
    ? options.agentDisplayName.trim() : 'Amber';
  const durationSeconds: number = options.durationSeconds ?? 0;
  const fallback: VoiceCallRecapResult = extractVoiceCallRecap(entries, agentName, durationSeconds);
  if (!fallback.hasMeaningfulContent) return fallback;
  if (options.generateText === undefined) return fallback;

  const turnCount: number = computeVoiceCallTurnCount(entries);
  const target: VoiceRecapBulletTarget = resolveVoiceRecapBulletTarget(turnCount, durationSeconds);
  const singlePassLimit: number = options.singlePassMaxChars ?? VOICE_RECAP_SINGLE_PASS_MAX_CHARS;
  const chunkLimit: number = options.chunkMaxChars ?? VOICE_RECAP_CHUNK_MAX_CHARS;
  const safeEntries: VoiceCallTranscriptEntry[] = entries.filter(
    (entry: VoiceCallTranscriptEntry): boolean => !isSensitiveRecapText(entry.text),
  );
  const fullTranscript: string = formatVoiceCallTranscriptForRecap(safeEntries, agentName);
  if (fullTranscript.length === 0) return fallback;

  try {
    let rawFinal: string = '';
    if (fullTranscript.length <= singlePassLimit) {
      const prompt: string = buildSinglePassRecapPrompt(fullTranscript, target, durationSeconds);
      rawFinal = await options.generateText(prompt);
    } else {
      const chunks: VoiceCallTranscriptChunk[] = chunkVoiceCallTranscriptEntries(safeEntries, agentName, chunkLimit);
      const segmentSummaries: string[] = [];
      for (let i: number = 0; i < chunks.length; i++) {
        const chunk: VoiceCallTranscriptChunk = chunks[i];
        const segRaw: string = await options.generateText(buildChunkMapRecapPrompt(chunk));
        const segment: ParsedVoiceRecapLlmOutput = parseVoiceCallRecapLlmOutput(segRaw, 4);
        // An empty or malformed map response leaves a gap in the call; use the full-call fallback.
        if (segment.bullets.length === 0) return fallback;
        const rangeTag: string = chunk.startTime.length > 0 && chunk.endTime.length > 0
          ? ` (${chunk.startTime}-${chunk.endTime})` : '';
        segmentSummaries.push(`第 ${chunk.index}/${chunk.total} 段${rangeTag}：\n${segment.bullets.join('\n')}`);
      }
      if (segmentSummaries.length === 0) return fallback;
      rawFinal = await options.generateText(buildChunkReduceRecapPrompt(segmentSummaries, target, durationSeconds));
    }

    const parsed: ParsedVoiceRecapLlmOutput = parseVoiceCallRecapLlmOutput(rawFinal, target.max);
    if (parsed.bullets.length === 0) return fallback;

    return {
      hasMeaningfulContent: true,
      bullets: parsed.bullets,
      extractedTodos: mergeExtractedTodos(fallback.extractedTodos, parsed.todos),
      extractedFacts: mergeExtractedFacts(fallback.extractedFacts, parsed.facts),
    };
  } catch (_err) {
    // Silent degradation to local head/mid/tail uniform sampling fallback
    return fallback;
  }
};

export const deduplicateVoiceTodos = (
  candidates: VoiceExtractedTodo[],
  existingTitles: string[],
): VoiceExtractedTodo[] => {
  const existingKeys: Set<string> = new Set<string>();
  for (let i: number = 0; i < existingTitles.length; i++) {
    const k: string = normalizeKey(existingTitles[i]);
    if (k.length > 0) existingKeys.add(k);
  }
  const unique: VoiceExtractedTodo[] = [];
  for (let i: number = 0; i < candidates.length; i++) {
    const k: string = normalizeKey(candidates[i].title);
    if (k.length === 0 || existingKeys.has(k)) continue;
    let duplicate: boolean = false;
    existingKeys.forEach((existing: string): void => {
      if (existing.length >= 4 && k.length >= 4 && (existing.indexOf(k) >= 0 || k.indexOf(existing) >= 0)) {
        duplicate = true;
      }
    });
    if (duplicate) continue;
    existingKeys.add(k);
    unique.push(candidates[i]);
  }
  return unique;
};

export const deduplicateVoiceFacts = (
  candidates: VoiceExtractedFact[],
  existingContents: string[],
): VoiceExtractedFact[] => {
  const existingKeys: Set<string> = new Set<string>();
  for (let i: number = 0; i < existingContents.length; i++) {
    const k: string = normalizeKey(existingContents[i]);
    if (k.length > 0) existingKeys.add(k);
  }
  const unique: VoiceExtractedFact[] = [];
  for (let i: number = 0; i < candidates.length; i++) {
    const k: string = normalizeKey(candidates[i].content);
    if (k.length === 0 || existingKeys.has(k)) continue;
    let duplicate: boolean = false;
    existingKeys.forEach((existing: string): void => {
      if (existing.length >= 5 && k.length >= 5 && (existing.indexOf(k) >= 0 || k.indexOf(existing) >= 0)) {
        duplicate = true;
      }
    });
    if (duplicate) continue;
    existingKeys.add(k);
    unique.push(candidates[i]);
  }
  return unique;
};
