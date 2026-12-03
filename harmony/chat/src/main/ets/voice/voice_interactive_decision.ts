// voice_interactive_decision.ts — 语音通话期间口头审批与 ask_user 口头回答纯逻辑（纯 ArkTS，零 SDK 依赖）
// 原则：
// 1. 仅对高置信度口头同意/拒绝/选择/回答做出动作，模糊词（如“嗯”“再想想”）一律不触发；
// 2. 高风险/破坏性/强制人工审批工具绝不口头批准，仅允许口头拒绝或引导屏幕确认；
// 3. 通过 VoiceInteractionTracker 对已播报与已提交的 toolCallId+locator 做幂等去重，与屏幕按钮并发安全。

import type { Conversation, MessageNode } from '../chat/conversation.ts';
import { nodeCurrentMessage } from '../chat/conversation.ts';
import type { JsonObject, JsonValue } from '../chat/json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartTool } from '../chat/message.ts';
import { isToolPending, toolInputAsJson } from '../chat/message.ts';
import type { ToolApprovalPartLocator } from '../chat/tool_approval.ts';
import type { AskUserQuestion } from '../chat/ask_user_questions.ts';
import { buildAskUserAnswerPayload, parseAskUserQuestions } from '../chat/ask_user_questions.ts';
import { ASK_USER_TOOL_NAME } from '../chat/tool_permission.ts';
import type { ToolRisk } from '../chat/tool_policy.ts';
import { toolAlwaysAsk, toolCategory, toolMutatesState, toolRiskProfile } from '../chat/tool_policy.ts';
import { isExplicitStopCommand, isLightweightBackchannel } from './voice_call_state.ts';

export type PendingVoiceInteractionKind = 'approval' | 'ask_user';

export interface PendingVoiceInteraction {
  kind: PendingVoiceInteractionKind;
  key: string;
  toolCallId: string;
  toolName: string;
  locator: ToolApprovalPartLocator;
  risk: ToolRisk;
  highRiskBlocked: boolean;
  summary: string;
  questions: AskUserQuestion[];
}

export type VoiceInteractionDecisionKind =
  'approve' | 'deny' | 'answer' | 'needs_screen_confirmation' | 'none';

export interface VoiceInteractionDecision {
  kind: VoiceInteractionDecisionKind;
  answerPayload: string;
  reason: string;
  spokenReply: string;
}

const HIGH_RISK_BLOCKED_CATEGORIES: string[] = [
  'terminal', 'screen',
];

const DESTRUCTIVE_NAME_TOKENS: string[] = [
  'delete', 'remove', 'rm', 'destroy', 'drop', 'wipe', 'format', 'purge',
  'reset', 'kill', 'shutdown', 'reboot', 'ssh', 'shell', 'exec', 'bash',
  'payment', 'transfer', 'send_email', 'publish',
];

const DESTRUCTIVE_INPUT_PATTERN: RegExp =
  /\b(rm\s+-rf|rm\s+-r|sudo\s+|mkfs|dd\s+if=|drop\s+table|truncate\s+table|delete\s+from|git\s+push\s+--force|git\s+reset\s+--hard|chmod\s+777)\b/i;

const APPROVE_EXACT_PHRASES: string[] = [
  '同意', '同意执行', '我同意', '批准', '批准执行', '我批准', '允许', '允许执行',
  '确认', '确认执行', '放行', '准了', '可以执行', '执行吧', '好的执行吧',
  '好执行吧', '同意吧', '批准吧', '通过', '确认通过',
  'approve', 'approved', 'allow', 'confirm', 'yes approve', 'yes go ahead', 'go ahead',
];

const DENY_EXACT_PHRASES: string[] = [
  '拒绝', '不同意', '不批准', '不允许', '不要', '别执行', '不要执行', '不许',
  '取消', '取消执行', '算了', '别做', '不要做', '否决', '不行', '不可以', '不通过',
  'deny', 'denied', 'reject', 'cancel', 'no', 'nope', 'dont', 'do not', 'stop',
];

const AMBIGUOUS_HEDGE_TOKENS: string[] = [
  '想想', '再想想', '考虑', '等等', '等一下', '不确定', '或者', '还是', '可能',
  '应该', '也许', '大概', '看看', '让我看', '等我看', '先看看', 'maybe', 'wait', 'not sure',
];

const normalizeSpokenPhrase = (raw: string): string => {
  return raw
    .trim()
    .toLowerCase()
    .replace(/[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+/g, ' ')
    .trim();
};

const compactSpokenPhrase = (raw: string): string => {
  return raw
    .trim()
    .toLowerCase()
    .replace(/[\s.,!?;:'"~`()\[\]{}，。！？；：、…—\-·]+/g, '');
};

const containsAnyToken = (haystack: string, tokens: string[]): boolean => {
  for (let i: number = 0; i < tokens.length; i++) {
    if (haystack.indexOf(tokens[i]) >= 0) return true;
  }
  return false;
};

export const isVoiceApprovalHighRiskBlocked = (
  toolName: string,
  inputJson: string,
  parsedInput: JsonValue | null = null,
  metadata: JsonObject | null = null,
): boolean => {
  // The pending part records the policy for this invocation, including dynamic and mandatory gates.
  const trace: JsonValue | undefined = metadata?.['permission_trace'];
  if (trace === null || trace === undefined || typeof trace !== 'object' || Array.isArray(trace)
    || trace['tool_name'] !== toolName || trace['action'] !== 'ask' || trace['source'] !== 'ui') return true;
  const policy: JsonValue = trace['policy'];
  if (policy === null || policy === undefined || typeof policy !== 'object' || Array.isArray(policy)
    || policy['mandatory_approval'] !== false || policy['always_ask'] !== false
    || (policy['risk'] !== 'normal' && !(policy['risk'] === 'sensitive' && policy['mutates'] === false))) return true;
  if (metadata?.['plugin_v1'] !== undefined || metadata?.['recipe_v1'] !== undefined
    || metadata?.['goal_v1'] !== undefined) return true;

  const lowerName: string = toolName.trim().toLowerCase();
  const risk: ToolRisk = toolRiskProfile(toolName).risk;
  if (risk === 'high') return true;
  if (toolAlwaysAsk(toolName, parsedInput)) return true;

  const category: string = toolCategory(toolName);
  const mutates: boolean = toolMutatesState(toolName);
  if (HIGH_RISK_BLOCKED_CATEGORIES.indexOf(category) >= 0) return true;
  if ((category === 'system' || category === 'cloud') && mutates) return true;

  for (let i: number = 0; i < DESTRUCTIVE_NAME_TOKENS.length; i++) {
    if (lowerName.indexOf(DESTRUCTIVE_NAME_TOKENS[i]) >= 0) return true;
  }
  if (DESTRUCTIVE_INPUT_PATTERN.test(inputJson)) return true;

  // Mutating sensitive tools also stay screen-only for safety
  if (risk === 'sensitive' && mutates) return true;
  return false;
};

const summarizeToolApproval = (part: UIMessagePartTool): string => {
  const name: string = part.toolName.trim();
  const rawInput: string = part.input.trim();
  if (rawInput.length > 0 && rawInput !== '{}') {
    const brief: string = rawInput.replace(/[\r\n\t]+/g, ' ').replace(/\s+/g, ' ').trim();
    const clipped: string = brief.length > 60 ? `${brief.substring(0, 60)}…` : brief;
    return `${name}（${clipped}）`;
  }
  return name;
};

export const collectPendingVoiceInteractions = (
  conversation: Conversation | null,
): PendingVoiceInteraction[] => {
  if (conversation === null || conversation.messageNodes.length === 0) return [];
  const results: PendingVoiceInteraction[] = [];
  const nodes: MessageNode[] = conversation.messageNodes;
  for (let nIdx: number = 0; nIdx < nodes.length; nIdx++) {
    const msg: UIMessage = nodeCurrentMessage(nodes[nIdx]);
    if (msg.role !== 'assistant') continue;
    for (let pIdx: number = 0; pIdx < msg.parts.length; pIdx++) {
      const part: UIMessagePart = msg.parts[pIdx];
      if (part.type !== 'tool') continue;
      const toolPart: UIMessagePartTool = part as UIMessagePartTool;
      if (!isToolPending(toolPart)) continue;
      const locator: ToolApprovalPartLocator = { messageId: msg.id, partIndex: pIdx };
      const key: string = JSON.stringify([msg.id, String(pIdx), toolPart.toolCallId, toolPart.toolName, toolPart.input]);
      if (toolPart.toolName === ASK_USER_TOOL_NAME) {
        const questions: AskUserQuestion[] = parseAskUserQuestions(toolPart.input);
        const firstQuestion: string = questions.length > 0 ? questions[0].question.trim() : '请回答一个问题';
        results.push({
          kind: 'ask_user',
          key: key,
          toolCallId: toolPart.toolCallId,
          toolName: toolPart.toolName,
          locator: locator,
          risk: 'normal',
          highRiskBlocked: false,
          summary: firstQuestion,
          questions: questions,
        });
      } else {
        const inputJson: string = toolPart.input;
        const parsedInput: JsonValue = toolInputAsJson(toolPart);
        const risk: ToolRisk = toolRiskProfile(toolPart.toolName).risk;
        const blocked: boolean = isVoiceApprovalHighRiskBlocked(
          toolPart.toolName, inputJson, parsedInput, toolPart.metadata);
        results.push({
          kind: 'approval',
          key: key,
          toolCallId: toolPart.toolCallId,
          toolName: toolPart.toolName,
          locator: locator,
          risk: risk,
          highRiskBlocked: blocked,
          summary: summarizeToolApproval(toolPart),
          questions: [],
        });
      }
    }
  }
  return results;
};

export const buildVoiceInteractionPrompt = (interaction: PendingVoiceInteraction): string => {
  if (interaction.kind === 'approval') {
    if (interaction.highRiskBlocked) {
      return `【待屏幕确认】主脑请求执行高风险操作 ${interaction.toolName}。为保障安全，不能口头放行；请简短告诉用户查看屏幕点击确认，或者直接口头说“拒绝”取消它。`;
    }
    return `【待口头确认】主脑请求执行工具 ${interaction.toolName}。请用 1 句简短口语询问用户是否同意执行，用户可以直接口头说“同意”或“拒绝”，也可以在屏幕点击按钮。`;
  }

  if (interaction.questions.length !== 1 || interaction.questions[0].id.length === 0) {
    return '【待用户选择】请简短提醒用户在屏幕上查看并回答主脑的问题。';
  }
  const q: AskUserQuestion = interaction.questions[0];
  const questionText: string = q.question.trim().length > 0 ? q.question.trim() : '请确认你的选择';
  if (q.options.length > 0) {
    const labeled: string[] = [];
    const maxOptions: number = Math.min(q.options.length, 5);
    for (let i: number = 0; i < maxOptions; i++) {
      labeled.push(`第${i + 1}项：${q.options[i]}`);
    }
    return `【待用户选择】主脑提问：${questionText} 选项有：${labeled.join('；')}。请用 1–2 句自然口语念出问题和选项，等待用户口头选第几项或说出答案。`;
  }
  return `【待用户回答】主脑提问：${questionText}。请用 1 句自然口语转达这个问题，等待用户口头回答。`;
};

export const buildVoiceInteractionSpokenLine = (interaction: PendingVoiceInteraction): string => {
  if (interaction.kind === 'approval') {
    if (interaction.highRiskBlocked) {
      return `有个风险较高的操作 ${interaction.toolName} 需要确认，安全起见请在屏幕上点一下，或者说拒绝取消。`;
    }
    return `需要你确认一下执行 ${interaction.toolName}，同意的话直接说同意，不行就说拒绝。`;
  }
  if (interaction.questions.length !== 1 || interaction.questions[0].id.length === 0) {
    return '有问题需要你确认，打开屏幕就能查看并回答。';
  }
  const q: AskUserQuestion = interaction.questions[0];
  const base: string = q.question.trim().length > 0 ? q.question.trim() : '请确认你的选择';
  if (q.options.length > 0) {
    const opts: string[] = [];
    const maxOptions: number = Math.min(q.options.length, 4);
    for (let i: number = 0; i < maxOptions; i++) {
      opts.push(`第${i + 1}个是${q.options[i]}`);
    }
    return `${base} ${opts.join('，')}，你选哪个？`;
  }
  return base;
};

const parseOrdinalChoiceIndex = (utterance: string, optionCount: number): number => {
  if (optionCount <= 0) return -1;
  const compact: string = compactSpokenPhrase(utterance);
  if (compact.length === 0) return -1;

  // Explicit Chinese ordinals: 第1 / 第一个 / 选一 / 选1 / 第2项 / 第二个 / 选B
  const zhNumMap: Record<string, number> = {
    '1': 0, '一': 0, '①': 0, 'a': 0,
    '2': 1, '二': 1, '两': 1, '②': 1, 'b': 1,
    '3': 2, '三': 2, '③': 2, 'c': 2,
    '4': 3, '四': 3, '④': 3, 'd': 3,
    '5': 4, '五': 4, '⑤': 4, 'e': 4,
    '6': 5, '六': 5, '⑥': 5, 'f': 5,
  };

  if (/^(?:选|就选)?最后(?:一个|一项)?(?:吧)?$/.test(compact)) {
    return optionCount - 1;
  }

  const zhPattern: RegExp =
    /^(?:(?:我选|选|选择|要|用|就选|那就)?第?|option|choice|number)([1-6一二两三四五六①-⑥a-f])(?:个|项|种|条|号)?(?:吧)?$/;
  const m1: RegExpMatchArray | null = compact.match(zhPattern);
  if (m1 !== null && m1[1] !== undefined) {
    const idx: number | undefined = zhNumMap[m1[1].toLowerCase()];
    if (idx !== undefined && idx >= 0 && idx < optionCount) {
      return idx;
    }
  }

  const enOrdinals: string[] = ['first', 'second', 'third', 'fourth', 'fifth', 'sixth'];
  const normalized: string = normalizeSpokenPhrase(utterance);
  for (let i: number = 0; i < enOrdinals.length && i < optionCount; i++) {
    if (normalized === enOrdinals[i] || normalized === `the ${enOrdinals[i]}`
      || normalized === `the ${enOrdinals[i]} one`) return i;
  }

  // Standalone single digit / letter like "1" or "A" or "二"
  if (compact.length <= 2) {
    const direct: number | undefined = zhNumMap[compact];
    if (direct !== undefined && direct >= 0 && direct < optionCount) {
      return direct;
    }
  }
  return -1;
};

const matchOption = (utterance: string, options: string[]): string | null => {
  const compact: string = compactSpokenPhrase(utterance);
  if (compact.length === 0) return null;
  const label: string = compact.replace(/^(?:我想选|我选|就选|就用|那就|选择|选|用|要)/, '')
    .replace(/(?:吧|就好|就行)$/, '');
  const exact: string[] = options.filter((option: string): boolean => {
    const normalized: string = compactSpokenPhrase(option);
    return normalized.length > 0 && (normalized === compact || normalized === label);
  });
  if (exact.length > 0) return exact.length === 1 ? exact[0] : null;
  const ordinal: number = parseOrdinalChoiceIndex(utterance, options.length);
  return ordinal >= 0 ? options[ordinal] : null;
};

const matchOptionsByContent = (utterance: string, options: string[], multi: boolean): string[] => {
  const exact: string | null = matchOption(utterance, options);
  if (exact !== null) return [exact];
  if (!multi) return [];

  const picked: string[] = [];
  const tokens: string[] = utterance.split(/[和与跟、,，+及]|\s+and\s+/i);
  for (let i: number = 0; i < tokens.length; i++) {
    const option: string | null = matchOption(tokens[i], options);
    if (option === null) return [];
    if (!picked.includes(option)) picked.push(option);
  }
  return picked;
};

const resolveApprovalDecision = (
  utterance: string,
  interaction: PendingVoiceInteraction,
): VoiceInteractionDecision => {
  const none: VoiceInteractionDecision = { kind: 'none', answerPayload: '', reason: '', spokenReply: '' };
  const trimmed: string = utterance.trim();
  if (trimmed.length === 0 || trimmed.length > 28) return none;
  if (isLightweightBackchannel(trimmed)) return none;

  const compact: string = compactSpokenPhrase(trimmed);
  const normalized: string = normalizeSpokenPhrase(trimmed);
  if (compact.length === 0) return none;

  // Reject uncertain or hedged statements
  if (containsAnyToken(compact, AMBIGUOUS_HEDGE_TOKENS)) return none;

  // Explicit deny check first (always safe, including high-risk)
  if (DENY_EXACT_PHRASES.indexOf(compact) >= 0
    || DENY_EXACT_PHRASES.indexOf(normalized) >= 0) {
    return {
      kind: 'deny',
      answerPayload: '',
      reason: '用户口头拒绝执行',
      spokenReply: '好的，已经帮你拒绝并取消这次操作了。',
    };
  }

  // Negation guard before checking approval
  if (compact.indexOf('不') >= 0 || compact.indexOf('别') >= 0 || normalized.indexOf('not ') >= 0) {
    return none;
  }

  const isApprove: boolean = APPROVE_EXACT_PHRASES.indexOf(compact) >= 0
    || APPROVE_EXACT_PHRASES.indexOf(normalized) >= 0
    || compact === '同意执行'
    || compact === '批准执行';

  if (!isApprove) return none;

  if (interaction.highRiskBlocked) {
    return {
      kind: 'needs_screen_confirmation',
      answerPayload: '',
      reason: '高风险操作仅限屏幕确认',
      spokenReply: '这个操作风险较高，安全起见不能口头放行，请直接在屏幕上点击确认。',
    };
  }

  return {
    kind: 'approve',
    answerPayload: '',
    reason: '用户口头同意',
    spokenReply: '好的，已同意，继续帮你执行。',
  };
};

const resolveAskUserDecision = (
  utterance: string,
  interaction: PendingVoiceInteraction,
): VoiceInteractionDecision => {
  const none: VoiceInteractionDecision = { kind: 'none', answerPayload: '', reason: '', spokenReply: '' };
  const trimmed: string = utterance.trim();
  if (trimmed.length === 0) return none;
  if (isLightweightBackchannel(trimmed)) return none;

  const compact: string = compactSpokenPhrase(trimmed);
  if (compact.length === 0) return none;
  if (containsAnyToken(compact, AMBIGUOUS_HEDGE_TOKENS) && trimmed.length <= 10) return none;

  // Allow explicit cancel to deny ask_user cleanly
  if (compact === '取消提问' || compact === '算了不答了' || compact === '不用了算了') {
    return {
      kind: 'deny',
      answerPayload: '',
      reason: '用户口头取消回答',
      spokenReply: '好的，先取消这个问题。',
    };
  }

  const questions: AskUserQuestion[] = interaction.questions;
  if (questions.length !== 1 || questions[0].id.length === 0) return none;

  const q: AskUserQuestion = questions[0];
  const answers: Record<string, string> = {};
  const multiAnswers: Record<string, string[]> = {};

  if (q.selectionType === 'multi' && q.options.length > 0) {
    const picked: string[] = matchOptionsByContent(trimmed, q.options, true);
    if (picked.length === 0) return none;
    multiAnswers[q.id] = picked;
    return {
      kind: 'answer',
      answerPayload: buildAskUserAnswerPayload(questions, answers, multiAnswers),
      reason: '用户口头多选',
      spokenReply: `好的，帮你选了${picked.join('和')}，继续处理。`,
    };
  }

  if (q.selectionType === 'single' && q.options.length > 0) {
    const picked: string[] = matchOptionsByContent(trimmed, q.options, false);
    if (picked.length === 0) return none;
    answers[q.id] = picked[0];
    return {
      kind: 'answer',
      answerPayload: buildAskUserAnswerPayload(questions, answers, multiAnswers),
      reason: '用户口头单选',
      spokenReply: `好的，选了「${picked[0]}」，继续帮你处理。`,
    };
  }

  // Free text question: accept non-trivial spoken answer (not pure stop word)
  if (q.selectionType !== 'text') return none;
  if (isExplicitStopCommand(trimmed)) return none;
  if (trimmed.length < 2) return none;
  answers[q.id] = trimmed;
  return {
    kind: 'answer',
    answerPayload: buildAskUserAnswerPayload(questions, answers, multiAnswers),
    reason: '用户口头回答',
    spokenReply: '收到，已经按你的意思继续处理了。',
  };
};

export const resolveSpokenInteractionDecision = (
  utterance: string,
  interaction: PendingVoiceInteraction,
): VoiceInteractionDecision => {
  if (interaction.kind === 'approval') {
    return resolveApprovalDecision(utterance, interaction);
  }
  return resolveAskUserDecision(utterance, interaction);
};

// Idempotent tracker to avoid duplicate voice prompts or duplicate verdict submissions
export class VoiceInteractionTracker {
  private readonly promptedKeys: Set<string> = new Set<string>();
  private readonly resolvedKeys: Set<string> = new Set<string>();

  markPromptedIfNew(key: string): boolean {
    if (key.length === 0 || this.promptedKeys.has(key) || this.resolvedKeys.has(key)) return false;
    this.promptedKeys.add(key);
    return true;
  }

  tryClaimResolution(key: string): boolean {
    if (key.length === 0 || this.resolvedKeys.has(key)) return false;
    this.resolvedKeys.add(key);
    return true;
  }

  releaseResolution(key: string): void {
    this.resolvedKeys.delete(key);
  }

  isResolved(key: string): boolean {
    return this.resolvedKeys.has(key);
  }

  pruneActiveKeys(activeKeys: string[]): void {
    const activeSet: Set<string> = new Set<string>(activeKeys);
    const promptedArr: string[] = Array.from(this.promptedKeys);
    for (let i: number = 0; i < promptedArr.length; i++) {
      if (!activeSet.has(promptedArr[i])) {
        this.promptedKeys.delete(promptedArr[i]);
      }
    }
    const resolvedArr: string[] = Array.from(this.resolvedKeys);
    for (let i: number = 0; i < resolvedArr.length; i++) {
      if (!activeSet.has(resolvedArr[i])) {
        this.resolvedKeys.delete(resolvedArr[i]);
      }
    }
  }

  reset(): void {
    this.promptedKeys.clear();
    this.resolvedKeys.clear();
  }
}
