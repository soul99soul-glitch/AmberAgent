// inbound_turn_triage — 运行期自然语言即时插话快通道分流、秒级状态/确认回复与原位回执元数据
// 对齐 iOS ChatInboundTurnTriage.swift + ChatInboundFollowups.swift

import type { JsonObject } from './json.ts';
import type { UIMessage, UIMessagePart, UIMessagePartText } from './message.ts';
import { makeUIMessage } from './message.ts';
import { isVoiceCallSummaryMessage } from '../voice/voice_call_record.ts';

export type InboundTurnRoute = 'stop' | 'status' | 'steer' | 'independent';

export interface InboundTurnTriage {
  route: InboundTurnRoute;
  stopAll: boolean;
}

export interface FastLocalTriageResult {
  decided: boolean;
  route: InboundTurnRoute;
  stopAll: boolean;
}

export type FollowupReceiptState = 'queued' | 'applied' | 'not_applied';

export interface FollowupReceiptInfo {
  state: FollowupReceiptState;
  followupId: string;
  runId: string;
}

export type InterjectionKind = 'ack' | 'status' | 'stop';

export type ActiveTaskPhaseKind = 'queued' | 'thinking' | 'streaming' | 'executing_tools' | 'awaiting_approval';

export interface ActiveTaskStatusSummary {
  taskId: string;
  title: string;
  phase: ActiveTaskPhaseKind;
  stageText: string;
  activeToolName: string;
  elapsedSeconds: number;
  activeTaskCount: number;
}

export interface LiveInterjectionDecision {
  route: InboundTurnRoute;
  stopAll: boolean;
  replyText: string;
  source: 'local_fast' | 'llm_fast' | 'local_fallback';
}

export interface FastInterjectionClassifier {
  classify(prompt: string, timeoutMs: number): Promise<string>;
}

export interface ResolveLiveInterjectionInput {
  rawText: string;
  hasAttachments: boolean;
  hasExplicitTarget?: boolean;
  summary: ActiveTaskStatusSummary;
  classifier?: FastInterjectionClassifier | null;
  timeoutMs?: number;
}

export const CHAT_FOLLOWUP_STATE_KEY: string = 'chat_followup_state';
export const CHAT_FOLLOWUP_ID_KEY: string = 'chat_followup_id';
export const CHAT_FOLLOWUP_RUN_ID_KEY: string = 'chat_followup_run_id';
export const CHAT_INTERJECTION_KIND_KEY: string = 'chat_interjection_kind';

export const FAST_INTERJECTION_TIMEOUT_MS: number = 1600;
export const FAST_INTERJECTION_MAX_TOKENS: number = 160;

const STOP_ALL_PHRASES: string[] = [
  '全部停下', '全部停止', '停止所有任务', '暂停所有任务', '全停', 'stop all', 'cancel all',
];

const STOP_PHRASES: string[] = [
  '停', '停止', '停一下', '先停', '先停一下', '别做了', '不用做了',
  '暂停', '暂停一下', '取消', '取消当前任务', 'stop', 'pause', 'cancel',
];

const STATUS_PHRASES: string[] = [
  '进度', '现在到哪了', '现在进展到哪一步了', '进展如何', '现在怎么样了', '做到哪了',
  '怎么了', '咋了', '卡住了吗', '卡住了', '还在跑吗', '还在运行吗', '还没好吗',
  '好了吗', '还要多久', '在干嘛', '在做什么', '状态',
  'status', 'progress', 'stuck', 'whats going on', "what's going on", 'are you stuck',
];

const INDEPENDENT_PREFIXES: string[] = [
  '另一个问题', '独立问题', '新任务', '新问题', '另外帮我', '换个话题', '另开一个任务',
  'new task:', 'new task ',
];

const STEER_PREFIXES: string[] = [
  '补充', '请改成', '改成', '顺便', '把刚才', '继续', '结合这张', '换成', '不要用', '改为',
];

const STATUS_FALLBACK_PATTERN: RegExp =
  /(进度|进展|做到哪|到哪了|卡住|怎么了|咋了|还没好|还在跑|还在运行|在干嘛|在做什么|还要多久|好了吗|status|progress|stuck)/i;

const STEER_ACTION_PATTERN: RegExp =
  /(改成|改为|换成|补充|加上|去掉|不要|别用|只看|优先|顺便|顺带|帮我改|请用|用.+替代)/;

const normalizeForTriage = (raw: string): string =>
  raw.trim().replace(/[。.!！?？]+$/g, '').trim().toLowerCase();

// 零延迟本地快通道：仅放行明确停止、显式定向目标与显式独立新任务前缀；
// 其余运行中消息（含“怎么了”“卡住了吗”及补充/改向）进入轻量快速辅助请求，超时/离线再回退本地。
export const classifyInboundTurnFastLocal = (
  rawText: string,
  hasAttachments: boolean = false,
  hasExplicitTarget: boolean = false,
): FastLocalTriageResult => {
  const normalized: string = normalizeForTriage(rawText);
  if (!hasAttachments && normalized.length > 0) {
    if (STOP_ALL_PHRASES.includes(normalized)) {
      return { decided: true, route: 'stop', stopAll: true };
    }
    if (STOP_PHRASES.includes(normalized)) {
      return { decided: true, route: 'stop', stopAll: false };
    }
  }
  if (hasExplicitTarget) {
    return { decided: true, route: 'steer', stopAll: false };
  }
  if (INDEPENDENT_PREFIXES.some((prefix: string): boolean => normalized.startsWith(prefix))) {
    return { decided: true, route: 'independent', stopAll: false };
  }
  return { decided: false, route: 'steer', stopAll: false };
};

export const triageInboundTurn = (
  rawText: string,
  hasAttachments: boolean = false,
  hasExplicitTarget: boolean = false,
): InboundTurnTriage => {
  const fast: FastLocalTriageResult = classifyInboundTurnFastLocal(
    rawText, hasAttachments, hasExplicitTarget,
  );
  if (fast.decided) {
    return { route: fast.route, stopAll: fast.stopAll };
  }
  const normalized: string = normalizeForTriage(rawText);
  if (!hasAttachments && normalized.length > 0) {
    if (STATUS_PHRASES.includes(normalized)) {
      return { route: 'status', stopAll: false };
    }
    if (normalized.length <= 28 && STATUS_FALLBACK_PATTERN.test(normalized)
      && !STEER_ACTION_PATTERN.test(normalized)) {
      return { route: 'status', stopAll: false };
    }
  }
  if (STEER_PREFIXES.some((prefix: string): boolean => normalized.startsWith(prefix))) {
    return { route: 'steer', stopAll: false };
  }
  // 灰区保守归入当前任务补充（STEER），避免无端中断或拆散主上下文
  return { route: 'steer', stopAll: false };
};

const formatElapsedBrief = (elapsedSeconds: number): string => {
  const sec: number = Math.max(0, Math.floor(elapsedSeconds));
  if (sec < 2) return '';
  if (sec < 60) return `已运行 ${sec} 秒`;
  const min: number = Math.floor(sec / 60);
  const rem: number = sec % 60;
  return rem > 0 ? `已运行 ${min} 分 ${rem} 秒` : `已运行 ${min} 分钟`;
};

const describeActiveStage = (summary: ActiveTaskStatusSummary): string => {
  const stage: string = summary.stageText.trim();
  if (summary.phase === 'queued') return stage.length > 0 ? stage : '等待执行槽位';
  if (summary.phase === 'awaiting_approval') return stage.length > 0 ? stage : '等待你的操作确认';
  if (summary.phase === 'executing_tools') {
    if (stage.length > 0) return stage;
    return summary.activeToolName.length > 0 ? `正在执行 ${summary.activeToolName}` : '正在执行工具';
  }
  if (summary.phase === 'streaming') return stage.length > 0 ? stage : '正在生成回复';
  return stage.length > 0 ? stage : '正在思考分析';
};

export const buildLocalInterjectionReply = (
  route: InboundTurnRoute,
  stopAll: boolean,
  summary: ActiveTaskStatusSummary,
): string => {
  if (route === 'stop') {
    return stopAll ? '已停止全部任务。' : '已停止当前任务。';
  }
  if (route === 'independent') {
    return '';
  }
  if (route === 'status') {
    const stage: string = describeActiveStage(summary);
    const elapsed: string = formatElapsedBrief(summary.elapsedSeconds);
    const titlePart: string = summary.title.trim().length > 0 ? `「${summary.title.trim()}」` : '当前任务';
    const toolPart: string = summary.phase === 'executing_tools'
      && summary.activeToolName.trim().length > 0
      && !stage.includes(summary.activeToolName.trim())
      ? `（${summary.activeToolName.trim()}）`
      : '';
    const timePart: string = elapsed.length > 0 ? `，${elapsed}` : '';
    const extraTasks: string = summary.activeTaskCount > 1
      ? `（另有 ${summary.activeTaskCount - 1} 个并行任务）`
      : '';
    return `${titlePart}${stage}${toolPart}${timePart}${extraTasks}，我会继续推进，完成后第一时间回复你。`;
  }
  if (summary.phase === 'executing_tools') {
    return '收到，等当前工具步骤安全完成后，我会立刻按你的新要求调整计划。';
  }
  return '收到，我会立刻按你的新要求调整方向并重新整理。';
};

export const buildFastInterjectionPrompt = (
  rawText: string,
  hasAttachments: boolean,
  summary: ActiveTaskStatusSummary,
): string => {
  const stage: string = describeActiveStage(summary);
  const elapsed: string = `${Math.max(0, Math.floor(summary.elapsedSeconds))}s`;
  const toolLine: string = summary.activeToolName.trim().length > 0 ? summary.activeToolName.trim() : '无';
  return [
    '你是实时对话路由助手。当前有一个任务正在后台执行，用户刚发来一条插话，请判断意图并给出极简自然回复。',
    '只输出严格 JSON，不要输出任何额外文字或代码块：',
    '{"route":"status|steer|independent|stop","stop_all":false,"reply":"1-2句简短中文回复，不超过70字"}',
    '分类规则：',
    '- status：询问进度/状况（如“怎么了”“卡住了吗”“做到哪了”）。reply 如实播报下方真实阶段、工具与耗时，不编造进展，说明任务仍在继续。',
    '- steer：补充要求、改方向、纠偏、附带新资料，或承接上一句的短续话（如连续呼唤角色后说“哄我”）。reply 简短确认“收到”并说明将如何调整计划（若正在执行工具则说明等当前工具完成后立刻调整）。',
    '- independent：与当前任务无关的新问题/新任务。reply 留空字符串 ""。',
    '- stop：要求停止当前任务或全部任务（stop_all=true）。reply 简短确认停止。',
    `当前任务：${summary.title || '当前任务'}`,
    `当前阶段：${summary.phase}（${stage}）`,
    `当前工具：${toolLine}`,
    `已耗时：${elapsed}`,
    `并发活跃任务数：${Math.max(1, summary.activeTaskCount)}`,
    `用户是否附带图片/文件：${hasAttachments ? '是' : '否'}`,
    `用户插话：${rawText.trim() || '（仅附件）'}`,
  ].join('\n');
};

const extractJsonCandidate = (raw: string): string => {
  const trimmed: string = raw.trim();
  const fenced: RegExpMatchArray | null = trimmed.match(/```(?:json)?\s*([\s\S]*?)```/i);
  const candidate: string = fenced !== null ? fenced[1].trim() : trimmed;
  const start: number = candidate.indexOf('{');
  const end: number = candidate.lastIndexOf('}');
  if (start >= 0 && end > start) return candidate.slice(start, end + 1);
  return candidate;
};

const sanitizeInstantReply = (raw: string): string => {
  const collapsed: string = raw.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim();
  if (collapsed.length <= 160) return collapsed;
  return `${collapsed.slice(0, 159)}…`;
};

export const parseFastInterjectionResponse = (
  rawResponse: string,
  summary: ActiveTaskStatusSummary,
): LiveInterjectionDecision | null => {
  if (rawResponse.trim().length === 0) return null;
  try {
    const parsed: JsonObject = JSON.parse(extractJsonCandidate(rawResponse)) as JsonObject;
    const rawRoute = parsed['route'];
    if (rawRoute !== 'status' && rawRoute !== 'steer' && rawRoute !== 'independent' && rawRoute !== 'stop') {
      return null;
    }
    const stopAll: boolean = rawRoute === 'stop' && parsed['stop_all'] === true;
    const rawReply = typeof parsed['reply'] === 'string' ? sanitizeInstantReply(parsed['reply']) : '';
    const replyText: string = rawRoute === 'independent'
      ? ''
      : (rawReply.length > 0 ? rawReply : buildLocalInterjectionReply(rawRoute, stopAll, summary));
    return {
      route: rawRoute,
      stopAll,
      replyText,
      source: 'llm_fast',
    };
  } catch (_e) {
    return null;
  }
};

export const resolveLiveInterjection = async (
  input: ResolveLiveInterjectionInput,
): Promise<LiveInterjectionDecision> => {
  const hasExplicitTarget: boolean = input.hasExplicitTarget === true;
  const fast: FastLocalTriageResult = classifyInboundTurnFastLocal(
    input.rawText, input.hasAttachments, hasExplicitTarget,
  );
  if (fast.decided) {
    const silentSteer: boolean = fast.route === 'steer' && input.summary.phase !== 'executing_tools';
    return {
      route: fast.route,
      stopAll: fast.stopAll,
      replyText: silentSteer ? '' : buildLocalInterjectionReply(fast.route, fast.stopAll, input.summary),
      source: 'local_fast',
    };
  }

  // 无真实工具执行（纯聊天/等待首字/思考/流式）时，非显式停止/独立任务的普通连发直接静默 steer，不插机器人分流/模板气泡。
  if (input.summary.phase !== 'executing_tools') {
    return {
      route: 'steer',
      stopAll: false,
      replyText: '',
      source: 'local_fast',
    };
  }

  const fallbackTriage: InboundTurnTriage = triageInboundTurn(
    input.rawText, input.hasAttachments, hasExplicitTarget,
  );
  const fallbackDecision = (): LiveInterjectionDecision => ({
    route: fallbackTriage.route,
    stopAll: fallbackTriage.stopAll,
    replyText: buildLocalInterjectionReply(fallbackTriage.route, fallbackTriage.stopAll, input.summary),
    source: 'local_fallback',
  });

  const classifier: FastInterjectionClassifier | null | undefined = input.classifier;
  if (classifier === null || classifier === undefined) {
    return fallbackDecision();
  }

  const timeoutMs: number = Math.max(100, input.timeoutMs ?? FAST_INTERJECTION_TIMEOUT_MS);
  const prompt: string = buildFastInterjectionPrompt(input.rawText, input.hasAttachments, input.summary);
  let timer: ReturnType<typeof setTimeout> | null = null;
  try {
    const raw: string | null = await Promise.race<string | null>([
      classifier.classify(prompt, timeoutMs).then((text: string): string => text),
      new Promise<null>((resolve): void => {
        timer = setTimeout((): void => { resolve(null); }, timeoutMs);
      }),
    ]);
    if (raw === null) return fallbackDecision();
    return parseFastInterjectionResponse(raw, input.summary) ?? fallbackDecision();
  } catch (_e) {
    return fallbackDecision();
  } finally {
    if (timer !== null) clearTimeout(timer);
  }
};

export const withFollowupReceiptMetadata = (
  parts: UIMessagePart[],
  state: FollowupReceiptState,
  followupId: string,
  runId: string = '',
): UIMessagePart[] => {
  const receiptMeta: JsonObject = {
    [CHAT_FOLLOWUP_STATE_KEY]: state,
    [CHAT_FOLLOWUP_ID_KEY]: followupId,
    [CHAT_FOLLOWUP_RUN_ID_KEY]: runId,
  };
  let tagged: boolean = false;
  const nextParts: UIMessagePart[] = parts.map((part: UIMessagePart): UIMessagePart => {
    if (!tagged && part.type === 'text') {
      tagged = true;
      const textPart: UIMessagePartText = part as UIMessagePartText;
      return {
        type: 'text',
        text: textPart.text,
        metadata: { ...(textPart.metadata ?? {}), ...receiptMeta },
      };
    }
    return part;
  });
  if (!tagged) {
    return [{ type: 'text', text: '', metadata: receiptMeta }, ...nextParts];
  }
  return nextParts;
};

export const readFollowupReceipt = (message: UIMessage): FollowupReceiptInfo | null => {
  for (const part of message.parts) {
    if (part.type !== 'text' || part.metadata === null) continue;
    const rawState = part.metadata[CHAT_FOLLOWUP_STATE_KEY];
    if (rawState !== 'queued' && rawState !== 'applied' && rawState !== 'not_applied') continue;
    const rawId = part.metadata[CHAT_FOLLOWUP_ID_KEY];
    const rawRun = part.metadata[CHAT_FOLLOWUP_RUN_ID_KEY];
    return {
      state: rawState,
      followupId: typeof rawId === 'string' ? rawId : '',
      runId: typeof rawRun === 'string' ? rawRun : '',
    };
  }
  return null;
};

export const withInterjectionMetadata = (
  parts: UIMessagePart[],
  kind: InterjectionKind,
): UIMessagePart[] => {
  const meta: JsonObject = { [CHAT_INTERJECTION_KIND_KEY]: kind };
  let tagged: boolean = false;
  const nextParts: UIMessagePart[] = parts.map((part: UIMessagePart): UIMessagePart => {
    if (!tagged && part.type === 'text') {
      tagged = true;
      const textPart: UIMessagePartText = part as UIMessagePartText;
      return {
        type: 'text',
        text: textPart.text,
        metadata: { ...(textPart.metadata ?? {}), ...meta },
      };
    }
    return part;
  });
  if (!tagged) {
    return [{ type: 'text', text: '', metadata: meta }, ...nextParts];
  }
  return nextParts;
};

export const readInterjectionKind = (message: UIMessage): InterjectionKind | null => {
  for (const part of message.parts) {
    if (part.type !== 'text' || part.metadata === null) continue;
    const raw = part.metadata[CHAT_INTERJECTION_KIND_KEY];
    if (raw === 'ack' || raw === 'status' || raw === 'stop') return raw;
  }
  return null;
};

const messageHasToolParts = (message: UIMessage): boolean =>
  message.parts.some((part: UIMessagePart): boolean => part.type === 'tool');

const mergePlainMessageParts = (left: UIMessagePart[], right: UIMessagePart[]): UIMessagePart[] => {
  const merged: UIMessagePart[] = left.slice();
  for (const part of right) {
    if (part.type === 'text' && merged.length > 0 && merged[merged.length - 1].type === 'text') {
      const prev: UIMessagePartText = merged[merged.length - 1] as UIMessagePartText;
      const joined: string = prev.text.trim().length > 0 && part.text.trim().length > 0
        ? `${prev.text}\n\n${part.text}`
        : (prev.text.length > 0 ? prev.text : part.text);
      merged[merged.length - 1] = {
        type: 'text',
        text: joined,
        metadata: prev.metadata ?? part.metadata,
      };
    } else {
      merged.push(part);
    }
  }
  return merged;
};

// 规范发往 provider 的消息序列，避免即时插话/思考期抢占/即时确认气泡导致同角色连续消息破坏协议交替。
// 绝不改写含工具调用的消息，以保持 tool_call / tool_result 严格配对。
export const normalizeProviderMessages = (messages: UIMessage[]): UIMessage[] => {
  const nonEmpty: UIMessage[] = messages.filter((m: UIMessage): boolean =>
    m.parts.length > 0 && !isVoiceCallSummaryMessage(m));
  const filtered: UIMessage[] = [];
  for (let i: number = 0; i < nonEmpty.length; i++) {
    const current: UIMessage = nonEmpty[i];
    const next: UIMessage | undefined = i + 1 < nonEmpty.length ? nonEmpty[i + 1] : undefined;
    // 紧跟真实助手回复之前的瞬时“收到”确认气泡不进入 provider 上下文，避免重复 assistant 轮次
    if (current.role === 'assistant' && readInterjectionKind(current) === 'ack'
      && !messageHasToolParts(current) && next !== undefined && next.role === 'assistant') {
      continue;
    }
    filtered.push(current);
  }
  const out: UIMessage[] = [];
  for (const msg of filtered) {
    if (out.length === 0 || msg.role === 'system' || msg.role === 'tool') {
      out.push(msg);
      continue;
    }
    const prev: UIMessage = out[out.length - 1];
    if (prev.role === msg.role && (msg.role === 'user' || msg.role === 'assistant')
      && !messageHasToolParts(prev) && !messageHasToolParts(msg)) {
      out[out.length - 1] = makeUIMessage(prev.role, mergePlainMessageParts(prev.parts, msg.parts), {
        id: msg.id,
        createdAt: prev.createdAt,
        finishedAt: msg.finishedAt,
        modelId: msg.modelId ?? prev.modelId,
        usage: msg.usage ?? prev.usage,
        annotations: prev.annotations.concat(msg.annotations),
      });
      continue;
    }
    out.push(msg);
  }
  return out;
};
