// voice_call_recap.ts — 挂断后通话纪要卡 + 顺口待办 + 长期事实轻量提取与去重（纯 ArkTS，零 SDK 依赖）
// 原则：
// 1. 仅当通话有真实轮次（turnCount > 0）时产出纪要；无有效轮次返回空；
// 2. 生成 2–4 条精炼可读纪要，供 VoiceCallSummaryCard 折叠展示；
// 3. 轻量规则提取明确提到的待办与长期事实，写入前与现有本地列表做标准化去重，避免重复写入。

import type { VoiceCallTranscriptEntry } from './voice_call_record.ts';
import { computeVoiceCallTurnCount } from './voice_call_record.ts';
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

export const VOICE_RECAP_MAX_BULLETS: number = 4;
export const VOICE_RECAP_MAX_TODOS: number = 3;
export const VOICE_RECAP_MAX_FACTS: number = 3;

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

export const extractVoiceCallRecap = (
  entries: VoiceCallTranscriptEntry[],
  agentDisplayName: string = 'Amber',
): VoiceCallRecapResult => {
  const empty: VoiceCallRecapResult = {
    hasMeaningfulContent: false,
    bullets: [],
    extractedTodos: [],
    extractedFacts: [],
  };
  if (entries.length === 0) return empty;
  if (computeVoiceCallTurnCount(entries) <= 0) return empty;

  const meaningful: VoiceCallTranscriptEntry[] = [];
  for (let i: number = 0; i < entries.length; i++) {
    if (!isFillerOrHangup(entries[i].text)) {
      meaningful.push(entries[i]);
    }
  }
  if (!meaningful.some((entry: VoiceCallTranscriptEntry): boolean => entry.role === 'user')) return empty;

  const agentName: string = agentDisplayName.trim().length > 0 ? agentDisplayName.trim() : 'Amber';

  // 1. Extract explicit spoken todos & long-term facts from user turns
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

  // 2. Build 2-4 crisp recap bullets covering user asks, assistant conclusions, and extracted actions
  const bullets: string[] = [];
  const bulletKeys: Set<string> = new Set<string>();

  const pushBullet = (text: string): void => {
    if (bullets.length >= VOICE_RECAP_MAX_BULLETS) return;
    const cleaned: string = clipText(text, 56);
    const key: string = normalizeKey(cleaned);
    if (cleaned.length < 3 || bulletKeys.has(key)) return;
    bulletKeys.add(key);
    bullets.push(cleaned);
  };

  // First meaningful user topic
  for (let i: number = 0; i < meaningful.length; i++) {
    if (meaningful[i].role === 'user') {
      pushBullet(`讨论主题：${clipText(meaningful[i].text, 44)}`);
      break;
    }
  }

  // Latest substantive assistant conclusion
  for (let i: number = meaningful.length - 1; i >= 0; i--) {
    if (meaningful[i].role === 'assistant') {
      pushBullet(`${agentName} 结论：${clipText(meaningful[i].text, 44)}`);
      break;
    }
  }

  // Additional distinct user point if conversation had multiple user turns
  let userCount: number = 0;
  for (let i: number = 0; i < meaningful.length; i++) {
    if (meaningful[i].role === 'user') {
      userCount++;
      if (userCount === 2) {
        pushBullet(`补充交流：${clipText(meaningful[i].text, 44)}`);
        break;
      }
    }
  }

  // Highlight extracted todo / fact if room left
  if (todos.length > 0 && bullets.length < VOICE_RECAP_MAX_BULLETS) {
    pushBullet(`顺口待办：${todos[0].title}`);
  } else if (facts.length > 0 && bullets.length < VOICE_RECAP_MAX_BULLETS) {
    pushBullet(`记录偏好：${facts[0].content}`);
  }

  // Ensure at least 1 bullet when meaningful entries exist
  if (bullets.length === 0) {
    const first: VoiceCallTranscriptEntry = meaningful[0];
    const who: string = first.role === 'user' ? '我' : agentName;
    pushBullet(`${who}：${clipText(first.text, 46)}`);
  }

  return {
    hasMeaningfulContent: true,
    bullets: bullets,
    extractedTodos: todos,
    extractedFacts: facts,
  };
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
