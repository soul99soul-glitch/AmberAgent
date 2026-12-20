import { GenUiPreview } from './genui_preview.ts';
// tool_loop — agentic 工具循环(D-057)
//
// Android 基准: GenerationHandler.kt:161-391(generateText 主循环)
//   - pendingTools = 末条消息 canResumeExecution 工具(:164-166)
//   - 预算提示 + FINAL 隐藏工具(:169-186)
//   - 无 pending → 生成一步;新消息无工具调用 → break(:281-285)
//   - ASK 决策 → 置 Pending + permission_trace,emit,break 等用户(:288-339)
//   - resume 路径直接用 resumable 工具(:342-346)
//   - executeBatch → 空 break;结果**写回同一 assistant 消息**(不发 TOOL 消息,
//     :366-373)→ emit → steer 消息步间消费(:386-390)
//   - maxSteps = maxToolLoopSteps coerceIn(16, 8192)(ChatService:1349-1352,
//     默认 DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS=256,PreferencesStore.kt:268-270;
//     生产设置由 normalizeAgentToolLoopSteps 收敛到 128..8192)
// 偏差登记:
//   - ToolExposureState 懒暴露与 SpeculativeToolRunner 已接线(D-062/D-063;
//     toolsForStep/prefetchedTools 非空路径见下方实现)
//   - Android 每步 generateInternal 内部 prepareContext → 本实现每步调
//     deps.prepareContextMessages(同语义位置);budget 提示经 dynamic system 块
//     (buildSystemPromptParts:726-736 现存子集)
//   - 每步 finishedAt 戳(:275-278)未加 — 与既有单跑路径同(accumulator 语义),
//     登记 PARITY_DEBT

import type { Conversation, MessageNode } from './conversation.ts';
import { currentMessages, makeMessageNode, nodeCurrentMessage, toMessageNode } from './conversation.ts';
import type { MessageReplyTo, UIMessage, UIMessagePart, UIMessagePartTool } from './message.ts';
import { canToolResumeExecution, isToolExecuted, makeUIMessage, makeUserMessage } from './message.ts';
import { toolInvocationPolicyFromText } from './tool_policy.ts';
import { toolOutputJson } from './tool_activity.ts';
import { nowIso } from './ids.ts';
import { conversationHasPendingTools } from './tool_approval.ts';
import type { ChatStreamProvider, ChatTurnDeps } from './chat_turn.ts';
import { generateAssistantOnce, runAppendUserMessage, runChatTurn } from './chat_turn.ts';
import type { RegenerateDeps, RegenerateSeed } from './regenerate.ts';
import { prepareRegenerateSeed, runRegenerateAt } from './regenerate.ts';
import { assembleInternalMessages, buildToolSystemPrompt } from './context_assembly.ts';
import { fitMessagesToTokenBudget } from './context_compact.ts';
import type { TransformerContext } from './transformer_pipeline.ts';
import {
  applyInputTransformers, applyVisualTransformersStreamingTail,
} from './transformer_pipeline.ts';
import type { VisionFallbackHook } from './vision_fallback.ts';
import type { ChatModel, ChatToolDefinition } from './provider_model.ts';
import type { AgentTool } from './tool.ts';
import { toChatToolDefinition } from './tool.ts';
import type { GenerationRetrySetting } from './generation_retry.ts';
import { makeGenerationRetrySetting } from './generation_retry.ts';
import type { ToolInvocationContext } from './tool_permission.ts';
import { permissionDecisionTraceToJson } from './tool_permission.ts';
import type { PermissionDecision } from './tool_permission.ts';
import { mergeImmediateAckIntoAssistantMessage } from './persona_status.ts';
import {
  collectTurnTaintSourcesFromMessages,
  isUntrustedToolResult, TURN_TAINT_KEY,
} from './taint_gate.ts';
import type { AgentToolDispatcher, ToolBatchResultPair } from './tool_dispatcher.ts';
import {
  AgentToolDispatcher as DefaultDispatcher, buildSkippedReplanToolPart, defaultToolInvocationHooks,
} from './tool_dispatcher.ts';
import { normalizeProviderMessages } from './inbound_turn_triage.ts';
import type { AbortSignalLike } from '@amber/deepread-domain';
import { buildAgentLoopBudgetPrompt, agentLoopShouldHideTools } from './agent_loop_budget.ts';
import { captureSecretToolInput, clearSecretToolInput, clearSecretToolPart } from './tool_input_vault.ts';

import { recoverInterruptedSideEffectTools, withSideEffectStarted } from './tool_safety_net.ts';
import { tryBuildDeterministicScreenShortCircuit } from './screen_fast_path.ts';
import {
  RENDER_LIVE_WIDGET_TOOL_NAME,
  RENDER_NATIVE_UI_TOOL_NAME,
  isGenUiRenderToolName,
  readGenUiSurfaceRawFromMetadata,
} from './genui_contract.ts';
import type { GenerativeUiSetting } from './genui_planner.ts';
import { buildGenUiPlannerPrompt, shouldOfferAutonomousNativeUi } from './genui_planner.ts';
import {
  GenUiTurnArbiter,
  attachDirectBoundSurfaceIfEligible,
  executeRenderLiveWidgetToolCall,
  executeRenderNativeUiToolCall,
  finalizeAssistantGenUiFences,
  toolOutputSurfaceJson,
} from './genui_turn.ts';
import type { GenUiTurnOwnerKey } from './genui_turn.ts';

// ===== 环路守护(Android DefaultRunKernel duplicate_tool_call 对齐) =====
// 签名 = toolName+args JSON;出现次数:1 执行,2 跳过(structured reminder,
// 结果复用),≥3 停止本轮循环(写回 skipped 输出后 break,terminal 不伪装完成)。
// 观察类工具(读态随页面/文件/任务变化)豁免跨步重复(Android REPEATABLE_OBSERVATION_TOOLS);
// resume 路径(用户交互后重放)不经此守卫。
const GUARD_REPEATABLE_TOOLS: Set<string> = new Set([
  'tool_search', 'tools_list', 'tool_policy_explain', 'recipes_list', 'recipe_validate',
  'plugins_list', 'plugin_sdk', 'plugin_validate',
  'file_read', 'file_list', 'file_search',
  'terminal_job_wait', 'terminal_job_read', 'terminal_session_read',
  'terminal_mosh_session_read',
  'subagent_wait', 'subagent_read', 'model_council_wait', 'model_council_read',
  'js_cell_wait', 'webview_wait_for_load', 'webview_read', 'webview_find_text', 'webview_links',
  'wm_wait', 'wm_observe', 'wm_state', 'wm_extract', 'wm_get', 'wm_find', 'wm_network_inspect',
  'wm_screenshot', 'wm_visual_snapshot', 'wm_zcode_read',
]);

// 只读同参进展感知(去护栏共识 Q4):写操作/未知/第三方 MCP/包工具仍走上方 2 跳过、≥3 停止;
//   只读工具同参重复时看上次结果是否变化——变化即有进展照常执行;结果未变后的再次同参调用
//   只拒执该次并返回纠错(不杀同批与整轮),累计 READ_ONLY_NO_PROGRESS_STOP 次无进展才硬停。
const READ_ONLY_NO_PROGRESS_STOP: number = 5;
interface ReadOnlyProgress { lastOutput: string; noProgress: number }
const toolSignature = (tool: UIMessagePartTool): string => `${tool.toolName}::${JSON.stringify(tool.input)}`;

const withNoProgressOutput = (tool: UIMessagePartTool, noProgress: number): UIMessagePartTool => ({
  ...tool,
  output: [{
    type: 'text',
    text: JSON.stringify({
      status: 'skipped',
      reason: 'read_only_no_progress',
      no_progress: noProgress,
      message: 'This read-only call already ran with identical arguments and returned the same result; it was not run again. '
        + 'Use the earlier result, change the arguments, or try another approach.',
    }),
    metadata: null,
  }],
});

// 执行后记录只读调用的结果:与上次同参结果一致计一次无进展,否则清零。
const recordReadOnlyProgress = (
  results: UIMessagePartTool[], progress: Map<string, ReadOnlyProgress>,
  isReadOnly: (call: UIMessagePartTool) => boolean,
): void => {
  // 有写操作执行过,外部状态可能已变:只读进展记录作废,重新观察。
  if (results.some((result: UIMessagePartTool): boolean => !isReadOnly(result) && isToolExecuted(result))) {
    progress.clear();
  }
  for (const result of results) {
    if (!isReadOnly(result) || GUARD_REPEATABLE_TOOLS.has(result.toolName) || !isToolExecuted(result)) continue;
    const sig: string = toolSignature(result);
    const output: string = JSON.stringify(result.output);
    const prior: ReadOnlyProgress | undefined = progress.get(sig);
    progress.set(sig, prior !== undefined && prior.lastOutput === output
      ? { lastOutput: output, noProgress: prior.noProgress + 1 }
      : { lastOutput: output, noProgress: 0 });
  }
};

interface ToolLoopGuardOutcome {
  toExecute: UIMessagePartTool[];
  skipped: ToolBatchResultPair[];
  stopped: boolean;
}

const withGuardOutput = (
  tool: UIMessagePartTool, occurrence: number, sameBatch: boolean,
): UIMessagePartTool => ({
  ...tool,
  output: [{
    type: 'text',
    text: JSON.stringify({
      status: 'skipped',
      reason: 'duplicate_tool_call',
      occurrence,
      message: sameBatch
        ? 'Duplicate tool call in the same step; the first occurrence is already executing — do not repeat it.'
        : 'This exact tool call already ran with identical arguments; the previous result is reused. Do not call it again with the same input.',
    }),
    metadata: null,
  }],
});

const classifyToolCallDuplicates = (
  tools: UIMessagePartTool[], executedSignatures: Map<string, number>,
  readOnlyProgress: Map<string, ReadOnlyProgress> = new Map(),
  isReadOnly: (call: UIMessagePartTool) => boolean = (): boolean => false,
): ToolLoopGuardOutcome => {
  const toExecute: UIMessagePartTool[] = [];
  const skipped: ToolBatchResultPair[] = [];
  let stopped: boolean = false;
  const batchSeen: Map<string, number> = new Map();
  const readBatchSeen: Set<string> = new Set();
  for (const tool of tools) {
    if (stopped) {
      const output: UIMessagePart = {
        type: 'text', metadata: null, text: JSON.stringify({ status: 'not_sent', reason: 'loop_stopped' }),
      };
      skipped.push({ input: tool, result: { ...tool, output: [output] } });
      continue;
    }
    const sig: string = toolSignature(tool);
    const repeatable: boolean = GUARD_REPEATABLE_TOOLS.has(tool.toolName);
    if (!repeatable && isReadOnly(tool)) {
      if (readBatchSeen.has(sig)) {
        skipped.push({ input: tool, result: withGuardOutput(tool, 2, true) });
        continue;
      }
      readBatchSeen.add(sig);
      const state: ReadOnlyProgress | undefined = readOnlyProgress.get(sig);
      if (state === undefined || state.noProgress === 0) {
        toExecute.push(tool);
      } else {
        state.noProgress += 1;
        skipped.push({ input: tool, result: withNoProgressOutput(tool, state.noProgress) });
        stopped = state.noProgress >= READ_ONLY_NO_PROGRESS_STOP;
      }
      continue;
    }
    const batchCount: number = batchSeen.get(sig) ?? 0;
    const prior: number = repeatable ? 0 : (executedSignatures.get(sig) ?? 0);
    const occurrence: number = prior + batchCount + 1;
    if (occurrence === 1) {
      batchSeen.set(sig, batchCount + 1);
      toExecute.push(tool);
    } else if (occurrence === 2) {
      batchSeen.set(sig, batchCount + 1);
      skipped.push({ input: tool, result: withGuardOutput(tool, 2, batchCount > 0) });
    } else {
      skipped.push({ input: tool, result: withGuardOutput(tool, occurrence, batchCount > 0) });
      stopped = true;
    }
  }
  // 签名表合并:批内所有出现(含 skipped/stopping)都计入,防下一步重复泛滥
  batchSeen.forEach((count: number, sig: string): void => {
    executedSignatures.set(sig, (executedSignatures.get(sig) ?? 0) + count);
  });
  return { toExecute, skipped, stopped };
};
import type { ToolExposureState } from './tool_exposure.ts';
import { createToolExposureState } from './tool_exposure.ts';
import type { SpeculativeToolRunner } from './speculative_tool_runner.ts';
import { createSpeculativeToolRunner } from './speculative_tool_runner.ts';
import type { JsonObject } from './json.ts';
import type { RecipeLoopAdapter } from './recipes/runner.ts';
import type { PluginLoopAdapter } from './plugins/ports.ts';
import { RunExecutionObserver, sharedRuntimeObservability } from './plugins/observability.ts';
import { executeRecipeBatch } from './recipe_loop.ts';
import { checkpointRegenerateConversation } from './stream_checkpoint.ts';

// ===== maxSteps 常量(PreferencesStore.kt:268-270) =====

// 内部硬下限保留 16：子代理/测试可直接用更小预算；设置页与生产配置只暴露 128+。
export const MIN_AGENT_TOOL_LOOP_STEPS: number = 16;
export const MAX_AGENT_TOOL_LOOP_STEPS: number = 8192;
export const DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS: number = 256;
// 设置页档位：覆盖低/中/高，5 段在窄屏仍可读；保存值按向上取档迁移，避免缩减已有预算。
// 偏差登记：Android 锚点仍为 512 / 64..512 档位；鸿蒙按 iOS 对齐到 8192 与 128..8192。
export const AGENT_TOOL_LOOP_STEP_OPTIONS: number[] = [128, 256, 512, 2048, 8192];

export const normalizeAgentToolLoopSteps = (value: number): number => {
  if (!Number.isFinite(value)) return DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS;
  const clamped: number = Math.min(
    Math.max(Math.floor(value), AGENT_TOOL_LOOP_STEP_OPTIONS[0]), MAX_AGENT_TOOL_LOOP_STEPS);
  for (const option of AGENT_TOOL_LOOP_STEP_OPTIONS) {
    if (option >= clamped) return option;
  }
  return MAX_AGENT_TOOL_LOOP_STEPS;
};

export interface ToolLoopExecutionStage {
  kind: 'thinking' | 'streaming' | 'executing_tools' | 'awaiting_approval';
  toolName?: string;
}

interface ScopedAbortController {
  signal: AbortSignalLike;
  abortLocal: () => void;
  dispose: () => void;
}

// 单步可抢占中止信号：父 signal 取消时透传；思考期插话仅中止当前过时模型请求，不取消外层任务。
const createScopedAbortSignal = (parent?: AbortSignalLike): ScopedAbortController => {
  let aborted: boolean = parent?.aborted === true;
  const listeners: Array<() => void> = [];
  const fire = (): void => {
    if (aborted) return;
    aborted = true;
    for (const listener of listeners.slice()) {
      try { listener(); } catch (_e) { /* Listener errors cannot block abort propagation. */ }
    }
  };
  const onParentAbort = (): void => { fire(); };
  if (parent !== undefined && !parent.aborted) {
    parent.addEventListener?.('abort', onParentAbort);
  }
  const signal: AbortSignalLike = {
    get aborted(): boolean { return aborted || parent?.aborted === true; },
    addEventListener: (type: 'abort', listener: () => void): void => {
      if (type !== 'abort') return;
      if (aborted || parent?.aborted === true) { listener(); return; }
      listeners.push(listener);
    },
    removeEventListener: (type: 'abort', listener: () => void): void => {
      if (type !== 'abort') return;
      const idx: number = listeners.indexOf(listener);
      if (idx >= 0) listeners.splice(idx, 1);
    },
  };
  return {
    signal,
    abortLocal: fire,
    dispose: (): void => {
      parent?.removeEventListener?.('abort', onParentAbort);
      listeners.length = 0;
    },
  };
};

// ===== ToolLoopOptions(ChatService:1330-1360 调用面) =====

export interface ToolLoopOptions {
  tools: AgentTool[];
  recipeAdapter?: RecipeLoopAdapter;
  pluginAdapter?: RecipeLoopAdapter;
  // E12:wm_run_goal 编排 adapter;同 RecipeExecutionPort 有序推进,不复制执行
  goalAdapter?: RecipeLoopAdapter;
  refreshTools?: () => Promise<AgentTool[]>;
  // Explicit page-launched package: execute/resume this part without requesting
  // model text, then return its persisted result or approval card.
  manualToolCallId?: string;
  // ChatService:1349-1352 coerceIn(16,8192);默认 256；生产设置走 normalizeAgentToolLoopSteps(128..8192)
  maxSteps?: number;
  // settings.agentRuntime.autoApproveAllToolCalls || conversation.autoApproveToolCalls
  autoApproveTools?: boolean;
  autoApproveHighRiskTools?: boolean;
  // trustedRunToolNames[conversationId](screen 会话信任集)
  autoApprovedToolNames?: string[];
  invocationContext?: ToolInvocationContext;
  dispatcher?: AgentToolDispatcher;
  observability?: RunExecutionObserver;
  // Capture invocation identity before approval is persisted. Continuation uses
  // the saved part metadata; a rebuilt factory must not replace that identity.
  captureInvocationMetadata?: (part: UIMessagePartTool) => JsonObject | null;
  // 工具执行重试(settings.agentRuntime.generationRetry 复用);默认禁用
  toolRetrySetting?: GenerationRetrySetting;
  // 每步 provider 工厂(步内工具集可能因预算隐藏而变化)
  makeProviderForStep: (stepTools: ChatToolDefinition[]) => ChatStreamProvider;
  // steer 消息步间消费(:386-390;Android session.dequeueSteerPendingUserMessages)
  consumeSteerMessages?: () => Promise<UIMessage[]>;
  // 即时插话感知：思考期抢占 + 工具期批内跳过未启动工具
  hasPendingSteer?: () => boolean;
  subscribeSteerSignal?: (onSteer: () => void) => () => void;
  onExecutionStageChange?: (stage: ToolLoopExecutionStage) => void;
  onStepPreempted?: () => void;
  // R3 并行即时应承旁路：首段主正文到达即取消在途旁路；Step 0 落库前合并已发出应承（仅作用于 Step 0，不改历史前缀）
  onMainVisibleBodyArrived?: () => void;
  consumeImmediateAck?: () => string | null;
  // D-063:推测执行(settings.agentRuntime.speculativeToolExecution,
  //   PreferencesStore.kt:226-229 默认 enabled=false/maxConcurrentTools=4);
  //   另需 assistant.streamOutput != false(GenerationHandler:187)
  speculativeEnabled?: boolean;
  speculativeMaxConcurrentTools?: number;
  // D-077a:tool system prompt 块(buildSystemPromptParts:739-741)所需模型;
  //   未提供 → 不产出 tool prompt 块(等价 Android tools 空列表)
  toolPromptModel?: ChatModel;
  // GenUI 2.0 single-turn arbitration, direct-binding & fence finalization
  genUiTurn?: GenUiToolLoopConfig;
}

export interface GenUiToolLoopConfig {
  setting: GenerativeUiSetting;
  platform: string;
  owner: GenUiTurnOwnerKey;
  arbiter?: GenUiTurnArbiter;
  allowsNativeFence?: boolean;
  modelSupportsTools?: boolean;
  allowLiveTool?: boolean;
  media?: {
    references: (messages: UIMessage[]) => string[];
    bind: (source: string) => void;
  };
  allowLiveFence?: boolean;
}

const appendNode = (conv: Conversation, msg: UIMessage): Conversation => ({
  ...conv,
  messageNodes: [...conv.messageNodes, toMessageNode(msg)],
  updateAt: nowIso(),
});

// 末条消息整体替换(accumulator snapshot 全量语义:生成步可能把
//   新内容就地合并进末条 assistant 消息 — Android messages 是 List,
//   snapshot 直接覆盖末元素;本实现按节点写回)
const rewriteLastMessage = (conv: Conversation, newMsg: UIMessage): Conversation => {
  const nodes: MessageNode[] = conv.messageNodes;
  if (nodes.length === 0) return conv;
  const lastNode: MessageNode = nodes[nodes.length - 1];
  const newNode: MessageNode = {
    ...lastNode,
    messages: lastNode.messages.map(
      (m: UIMessage, i: number): UIMessage => (i === lastNode.selectIndex ? newMsg : m)),
  };
  return {
    ...conv,
    messageNodes: [...nodes.slice(0, nodes.length - 1), newNode],
    updateAt: nowIso(),
  };
};

// 结果/审批态写回末条 assistant 消息(:366-373;非工具 part 不动)。
// 定位严格按 (input,result) 配对里的**输入 part 对象身份** — executeBatchPairs
// 保留原引用,审批 map 也以原 part 为 input。空 toolCallId 或批次只是真子集时,
// 不得用 '' 等价或位置游标猜,否则会把结果写到同 blank 的另一个工具上(R08)。
// 身份失配(理论上不发生)时,仅当该 part 非空 id 在本次批次内唯一才回退命中;
// 已执行 part 不参与回退。后到补全的真实 toolCallId 由 provider merge 保留,
// result 沿用 input 的 id,不在此重写(R08 "保留后到真实id merge")。
const rewriteLastMessageTools = (
  conv: Conversation, pairs: ToolBatchResultPair[],
): Conversation => {
  const nodes: MessageNode[] = conv.messageNodes;
  if (nodes.length === 0) return conv;
  const cur: UIMessage = nodeCurrentMessage(nodes[nodes.length - 1]);
  const byIdentity: Map<UIMessagePartTool, UIMessagePartTool> =
    new Map<UIMessagePartTool, UIMessagePartTool>();
  const idCounts: Map<string, number> = new Map<string, number>();
  for (const pair of pairs) {
    byIdentity.set(pair.input, pair.result);
    if (pair.input.toolCallId.length > 0) {
      idCounts.set(pair.input.toolCallId, (idCounts.get(pair.input.toolCallId) ?? 0) + 1);
    }
  }
  const byUniqueId: Map<string, UIMessagePartTool> = new Map<string, UIMessagePartTool>();
  for (const pair of pairs) {
    const id: string = pair.input.toolCallId;
    if (id.length > 0 && idCounts.get(id) === 1) byUniqueId.set(id, pair.result);
  }
  let changed: boolean = false;
  const parts: UIMessagePart[] = cur.parts.map((p: UIMessagePart): UIMessagePart => {
    if (p.type !== 'tool') return p;
    const tp: UIMessagePartTool = p as UIMessagePartTool;
    const direct: UIMessagePartTool | undefined = byIdentity.get(tp);
    if (direct !== undefined) {
      if (direct !== tp) changed = true;
      return direct;
    }
    if (!isToolExecuted(tp) && tp.toolCallId.length > 0) {
      const byId: UIMessagePartTool | undefined = byUniqueId.get(tp.toolCallId);
      if (byId !== undefined) {
        changed = true;
        return byId;
      }
    }
    return p;
  });
  if (!changed) return conv;
  return rewriteLastMessage(conv, { ...cur, parts });
};

const emitSnapshot = (conv: Conversation, deps: ChatTurnDeps, ctx: TransformerContext): void => {
  if (deps.onUpdate !== undefined) {
    deps.onUpdate(applyVisualTransformersStreamingTail(
      currentMessages(conv), deps.outputTransformers, ctx));
  }
};

// ===== 主循环(:161-391) =====
// mainClamp=true preserves the main-agent 16..8192 clamp. Subagent
// invocation context selects the same core with the exact requested step budget.
const mergeSteerMessages = (conv: Conversation, messages: UIMessage[]): Conversation => {
  for (const m of messages) {
    const existingIdx: number = conv.messageNodes.findIndex(
      (node): boolean => node.messages.some((msg: UIMessage): boolean => msg.id === m.id),
    );
    if (existingIdx >= 0) {
      const targetNode = conv.messageNodes[existingIdx];
      const nextNodes = conv.messageNodes.slice();
      nextNodes[existingIdx] = makeMessageNode([m], 0, targetNode.id);
      conv = { ...conv, messageNodes: nextNodes };
    } else {
      conv = appendNode(conv, m);
    }
  }
  return conv;
};

const runToolLoopCore = async (
  conversation: Conversation, deps: ChatTurnDeps, loop: ToolLoopOptions,
  mainClamp: boolean, internalRequest: string = '',
): Promise<Conversation> => {
  let conv: Conversation = conversation;
  const recovered: Conversation = recoverInterruptedSideEffectTools(conv, false);
  if (recovered !== conv) {
    conv = recovered;
    await deps.store.save(conv);
  }
  if (internalRequest.length > 0) {
    const lastNode = conv.messageNodes[conv.messageNodes.length - 1];
    const unfinishedTail = lastNode !== undefined && nodeCurrentMessage(lastNode).parts.some(
      part => part.type === 'tool' && !isToolExecuted(part));
    if (unfinishedTail || conversationHasPendingTools(conv)) {
      throw new Error('上一项工具操作尚未处理完，请先查看聊天记录中的工具卡片。');
    }
  }
  const hiddenRequest: UIMessage | null = internalRequest.length > 0 ? makeUserMessage(internalRequest) : null;
  const initialMessageCount: number = hiddenRequest === null ? 0 : currentMessages(conv).length;
  const rawSteps: number = loop.maxSteps ?? DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS;
  // 环路守护状态(本轮 run 级;签名表跨步累积)
  const executedSignatures: Map<string, number> = new Map();
  const readOnlyProgress: Map<string, ReadOnlyProgress> = new Map();
  let guardStopped: boolean = false;
  let acknowledgeAsyncDispatch: boolean = false;
  const maxSteps: number = mainClamp
    ? Math.min(Math.max(rawSteps, MIN_AGENT_TOOL_LOOP_STEPS), MAX_AGENT_TOOL_LOOP_STEPS)
    : Math.max(rawSteps, 0);
  const dispatcher: AgentToolDispatcher = loop.dispatcher
    ?? new DefaultDispatcher({ hooks: defaultToolInvocationHooks() });
  // A dispatcher can outlive a run. Only an explicitly supplied run observer may span continuations.
  dispatcher.setObservability(loop.observability ?? new RunExecutionObserver(sharedRuntimeObservability));
  let autoApproveHighRiskTools: boolean = loop.autoApproveHighRiskTools ?? false;
  let autoApproveTools: boolean = (loop.autoApproveTools ?? false) || autoApproveHighRiskTools;
  const autoApprovedToolNames: string[] = loop.autoApprovedToolNames ?? [];
  const invocationContext: ToolInvocationContext = loop.invocationContext ?? 'normal';
  const toolRetry: GenerationRetrySetting = loop.toolRetrySetting
    ?? makeGenerationRetrySetting({ enabled: false });
  const ctx: TransformerContext = { assistant: deps.assistant, processingStatus: deps.onRetryStatus };
  // D-062:懒暴露状态(GenerationHandler:159 — 循环开始前 from(tools))
  const toolExposure: ToolExposureState = createToolExposureState(loop.tools);
  let currentTools: AgentTool[] = loop.tools;
  let preemptCount: number = 0;
  const genUiCfg: GenUiToolLoopConfig | undefined = loop.genUiTurn;
  const genUiArbiter: GenUiTurnArbiter | null = genUiCfg !== undefined
    ? (genUiCfg.arbiter ?? new GenUiTurnArbiter(genUiCfg.owner))
    : null;
  const genUiBaselineIds: Set<string> = new Set<string>(
    currentMessages(conv).map((m: UIMessage): string => m.id),
  );
  const initialMessages: UIMessage[] = currentMessages(conv);
  if (genUiArbiter !== null) {
    for (let i: number = initialMessages.length - 1; i >= 0 && initialMessages[i].role !== 'user'; i--) {
      const message: UIMessage = initialMessages[i];
      if (message.role === 'assistant' && message.parts.some((part: UIMessagePart): boolean =>
        (part.type === 'text' && readGenUiSurfaceRawFromMetadata(part.metadata) !== null) ||
        (part.type === 'tool' && toolOutputSurfaceJson(part) !== null))) {
        genUiArbiter.markShown('NATIVE_UI', message.id, message.id);
        genUiArbiter.seal();
        break;
      }
    }
  }
  let completedFenceStep: boolean = false;
  dispatcher.setTurnTaintSources(collectTurnTaintSourcesFromMessages(initialMessages));
  // 插话与被打断的生成属于同一轮。审批后会从最新 user 消息重建来源。
  const mergeSteers = (steers: UIMessage[]): Conversation => {
    for (const source of collectTurnTaintSourcesFromMessages(steers, 0)) {
      dispatcher.addTurnTaintSource(source);
    }
    if (!dispatcher.isTurnTainted()) return mergeSteerMessages(conv, steers);
    const marked = steers.map((message: UIMessage): UIMessage => {
      const parts = message.parts.slice();
      if (parts.length > 0) {
        parts[0] = { ...parts[0], metadata: { ...parts[0].metadata, [TURN_TAINT_KEY]: true } };
      }
      return { ...message, parts };
    });
    return mergeSteerMessages(conv, marked);
  };

  for (let stepIndex = 0; stepIndex < maxSteps; stepIndex++) {
    if (deps.abortSignal !== undefined && deps.abortSignal.aborted) break;
    if (guardStopped) break;
    if (!acknowledgeAsyncDispatch && loop.manualToolCallId === undefined
      && loop.hasPendingSteer?.() === true && loop.consumeSteerMessages !== undefined) {
      const earlySteers: UIMessage[] = await loop.consumeSteerMessages();
      if (earlySteers.length > 0) {
        conv = mergeSteers(earlySteers);
        await deps.store.save(conv);
        emitSnapshot(conv, deps, ctx);
      }
    }
    if (!acknowledgeAsyncDispatch && loop.refreshTools !== undefined) {
      currentTools = await loop.refreshTools();
      toolExposure.replaceTools(currentTools);
      autoApproveHighRiskTools = loop.autoApproveHighRiskTools ?? false;
      autoApproveTools = (loop.autoApproveTools ?? false) || autoApproveHighRiskTools;
    }
    const recipeAdapter: RecipeLoopAdapter | undefined = loop.recipeAdapter;
    const pluginAdapter: PluginLoopAdapter | undefined = loop.pluginAdapter;
    const goalAdapter: RecipeLoopAdapter | undefined = loop.goalAdapter;
    const supportsPackage = (name: string): boolean => recipeAdapter?.supports(name) === true
      || pluginAdapter?.supports(name) === true || goalAdapter?.supports(name) === true;
    const baseMessages: UIMessage[] = currentMessages(conv);
    const lastMsg: UIMessage | undefined = baseMessages.length > 0
      ? baseMessages[baseMessages.length - 1]
      : undefined;
    // pendingTools(:164-166):末条消息 canResumeExecution 工具
    const manualPart: UIMessagePartTool | undefined = lastMsg?.parts.find(
      (part: UIMessagePart): boolean => part.type === 'tool'
        && (part as UIMessagePartTool).toolCallId === loop.manualToolCallId) as UIMessagePartTool | undefined;
    if (loop.manualToolCallId !== undefined && (manualPart === undefined
      || !((recipeAdapter?.supports(manualPart.toolName) === true && manualPart.metadata?.['recipe_manual'] === true)
        || (pluginAdapter?.supports(manualPart.toolName) === true && manualPart.metadata?.['plugin_manual'] === true)))) {
      throw new Error('Manual Recipe call is missing its persisted parent.');
    }
    if (manualPart !== undefined && (isToolExecuted(manualPart)
      || manualPart.approvalState.type === 'pending')) break;
    let recipeBatch: boolean = lastMsg !== undefined
      && lastMsg.parts.some((part: UIMessagePart): boolean =>
        part.type === 'tool' && supportsPackage((part as UIMessagePartTool).toolName));
    let pendingTools: UIMessagePartTool[] = lastMsg !== undefined
      ? lastMsg.parts.filter((p: UIMessagePart): boolean =>
        p.type === 'tool' && (canToolResumeExecution(p as UIMessagePartTool)
          || (loop.manualToolCallId !== undefined && (p as UIMessagePartTool).toolCallId === loop.manualToolCallId
            && (p as UIMessagePartTool).approvalState.type === 'auto'))) as UIMessagePartTool[]
      : [];
    if (recipeBatch && pendingTools.length > 0 && lastMsg !== undefined) {
      pendingTools = lastMsg.parts.filter((part: UIMessagePart): boolean =>
        part.type === 'tool' && !isToolExecuted(part as UIMessagePartTool)) as UIMessagePartTool[];
    }
    const hasResumableTools: boolean = pendingTools.length > 0;
    if (recipeBatch && !hasResumableTools && lastMsg !== undefined
      && lastMsg.parts.some((part: UIMessagePart): boolean => part.type === 'tool'
        && (part as UIMessagePartTool).approvalState.type === 'pending')) break;
    // D-062(:167):待恢复 pending 工具强制暴露(先于 toolsForStep)
    toolExposure.exposeToolNames(
      pendingTools.map((t: UIMessagePartTool): string => t.toolName));
    const budgetPrompt: string = buildAgentLoopBudgetPrompt(stepIndex, maxSteps);
    const hideTools: boolean = acknowledgeAsyncDispatch
      || agentLoopShouldHideTools(stepIndex, maxSteps, hasResumableTools);
    // toolsInternal(:177-186):预算 FINAL 且无 resumable → 空;
    //   D-062 否则 toolsForStep()(懒模式 = 常驻+已暴露子集)
    const stepTools: AgentTool[] = hideTools || (genUiCfg?.modelSupportsTools === false && !hasResumableTools)
      ? [] : toolExposure.toolsForStep();
    const stepDefsMap = new Map<string, AgentTool>(
      stepTools.map((t: AgentTool): [string, AgentTool] => [t.name, t]));
    // 只放宽已暴露的只读查询。剪贴板、HTTP 等工具必须按实际参数区分读写。
    const isReadOnlyTool = (call: UIMessagePartTool): boolean => {
      const name: string = call.toolName;
      const def: AgentTool | undefined = stepDefsMap.get(name);
      if (def === undefined || name.startsWith('mcp') || supportsPackage(name)) return false;
      const query = /(^|_)(read|list|search|lookup|query|status|get|info|find|latest|recall)(_|$)/.test(name)
        || ['scrape_web', 'http_request', 'clipboard_tool', 'wm_signed_fetch', 'wm_act', 'device_call'].includes(name);
      return query && toolInvocationPolicyFromText(def, call.input).tier === 'L0';
    };
    const stepAllowsFence: boolean = genUiCfg !== undefined && genUiCfg.allowsNativeFence === true &&
      genUiCfg.modelSupportsTools === false && stepTools.length === 0 && !acknowledgeAsyncDispatch &&
      shouldOfferAutonomousNativeUi(genUiCfg.setting, baseMessages, genUiArbiter?.checkpoint().phase === 'SEALED');
    const genUiPrompt: string = genUiCfg === undefined ? '' : buildGenUiPlannerPrompt({
      setting: genUiCfg.setting,
      messages: baseMessages,
      media: genUiCfg.media,
      hasImageGenTool: stepDefsMap.has('generate_image'),
      hasNativeUiTool: stepDefsMap.has(RENDER_NATIVE_UI_TOOL_NAME),
      hasLiveWidgetTool: stepDefsMap.has(RENDER_LIVE_WIDGET_TOOL_NAME),
      hasCompetingPrimarySurface: genUiArbiter?.checkpoint().phase === 'SEALED' ||
        genUiArbiter?.checkpoint().phase === 'SHOWN',
      allowGenUiFence: stepAllowsFence,
      allowLiveFence: stepAllowsFence && genUiCfg.allowLiveFence === true,
    });
    // D-063(:187-197):每步推测执行器 — enabled && streamOutput;
    //   maxConcurrentTools 默认 4(PreferencesStore.kt:228)
    const speculativeRunner: SpeculativeToolRunner | null =
      (loop.speculativeEnabled ?? false) && deps.assistant.streamOutput !== false
        ? createSpeculativeToolRunner({
          dispatcher,
          maxConcurrentTools: loop.speculativeMaxConcurrentTools ?? 4,
          invocationContext,
        })
        : null;

    let toolsToProcess: UIMessagePartTool[];
    let guardSkippedAll: boolean = false;

    // 有 approved/denied 工具待处理时跳过生成(:200-201)
    if (acknowledgeAsyncDispatch || !hasResumableTools) {
      // 生成一步(每步 prepareContext,对齐 Android generateInternal 内部位置)
      // 空 parts 消息不进上下文(分支再生流式尾占位,runRegenerateAt:124-129 同构);
      // 同时规范同角色相邻消息与瞬时 ack，确保发往 provider 的 role 严格交替。
      const contextInput: UIMessage[] = hiddenRequest === null ? normalizeProviderMessages(baseMessages)
        : [...baseMessages.slice(0, initialMessageCount), hiddenRequest, ...baseMessages.slice(initialMessageCount)]
          .filter((message): boolean => message.parts.length > 0);
      const prepared: UIMessage[] = deps.prepareContextMessages !== undefined
        ? await deps.prepareContextMessages(contextInput)
        : contextInput;
      // Preserve episode boundary IDs during preparation, then join adjacent provider roles.
      const preparedMessages: UIMessage[] = hiddenRequest === null ? prepared : normalizeProviderMessages(prepared);
      // D-077a:tool system prompt 块(每步重算,buildSystemPromptParts:739-741;
      //   工具集 = 本步暴露子集,与发往 provider 的 stepDefs 同口径)
      const toolPrompt: string = loop.toolPromptModel !== undefined
        ? buildToolSystemPrompt(stepTools, loop.toolPromptModel, preparedMessages)
        : '';
      const assembledBase: UIMessage[] = assembleInternalMessages({
        messages: preparedMessages,
        assistant: deps.assistant,
        agentSoul: deps.agentSoul ?? '',
        // D-077b:Android 动态块序 memory → loopBudget → generativeUi → recentChats
        //   (:726-736);D-085b memory 前置,budget 居中,deps 供给(recentChats)随后
        extraSystemBlocks: [
          ...(deps.memorySystemBlocks !== undefined ? await deps.memorySystemBlocks() : []),
          ...(budgetPrompt.length > 0 ? [budgetPrompt] : []),
          ...(acknowledgeAsyncDispatch ? [
            'Briefly acknowledge the accepted background assignments in the user’s language and your usual voice. '
            + 'Say what you handed off and that you will return with the results. Then end the reply.',
          ] : []),
          ...(genUiPrompt.length > 0 ? [genUiPrompt] : []),
          ...(deps.extraSystemBlocks !== undefined ? await deps.extraSystemBlocks() : []),
        ],
        toolPrompt,
        contextMessageSize: deps.prepareContextMessages !== undefined
          ? 0
          : (deps.contextMessageSize ?? 0),
      });
      // 工具 prompt 和物化后的文档/OCR/模板一起进入最终预算。
      const prepareInternalMessages = async (forceImageToText: boolean = false): Promise<UIMessage[]> => {
        const transformed: UIMessage[] = await applyInputTransformers(
          assembledBase, deps.inputTransformers, forceImageToText ? { ...ctx, forceImageToText: true } : ctx);
        return deps.finalTokenBudget !== undefined
          ? fitMessagesToTokenBudget(transformed, deps.finalTokenBudget) : transformed;
      };
      const internalMessages: UIMessage[] = await prepareInternalMessages();
      const visionFallback: VisionFallbackHook | undefined =
        deps.modelSupportsImageInput === undefined ? undefined : {
          modelSupportsImageInput: deps.modelSupportsImageInput,
          rebuildInternalMessages: (): Promise<UIMessage[]> => prepareInternalMessages(true),
        };
      const stepProvider: ChatStreamProvider = loop.makeProviderForStep(
        stepTools.map((t: AgentTool): ChatToolDefinition => toChatToolDefinition(t)));
      // 思考/流式期可抢占：模型生成尚未启动不可逆工具，收到 steer 即刻中止本次过时请求、
      // 撤回未提交草稿，并带上新补充立刻重新规划。
      const canPreemptStep: boolean = !acknowledgeAsyncDispatch
        && loop.manualToolCallId === undefined
        && loop.consumeSteerMessages !== undefined
        && (loop.subscribeSteerSignal !== undefined || loop.hasPendingSteer !== undefined);
      const stepAbort: ScopedAbortController = createScopedAbortSignal(deps.abortSignal);
      let preemptedForSteer: boolean = false;
      let streamedTextSeen: boolean = false;
      const triggerSteerPreempt = (): void => {
        if (deps.abortSignal?.aborted || preemptedForSteer) return;
        preemptedForSteer = true;
        stepAbort.abortLocal();
      };
      const unsubSteer: () => void = canPreemptStep && loop.subscribeSteerSignal !== undefined
        ? loop.subscribeSteerSignal(triggerSteerPreempt)
        : (): void => {};
      if (canPreemptStep && loop.hasPendingSteer?.() === true) {
        triggerSteerPreempt();
      }
      loop.onExecutionStageChange?.({ kind: 'thinking' });
      // D-063(:519-526/:540-543):raw 快照 → 推测观察(末条消息工具 × 暴露 defs)
      const preview = new GenUiPreview();
      const previewTool = genUiCfg !== undefined && stepDefsMap.has(RENDER_NATIVE_UI_TOOL_NAME) &&
        shouldOfferAutonomousNativeUi(genUiCfg.setting, baseMessages);
      const previewAllowed = (previewTool || stepAllowsFence) && genUiArbiter?.checkpoint().phase === 'IDLE';
      const stepDeps: ChatTurnDeps = {
        ...deps,
        abortSignal: stepAbort.signal,
        onUpdate: deps.onUpdate === undefined ? undefined : (msgs: UIMessage[]): void => {
          if (preemptedForSteer) return;
          if (!streamedTextSeen && msgs.length > 0) {
            const tail: UIMessage = msgs[msgs.length - 1];
            if (tail.role === 'assistant' && tail.parts.some((p: UIMessagePart): boolean =>
              p.type === 'text' && p.text.trim().length > 0)) {
              streamedTextSeen = true;
              loop.onMainVisibleBodyArrived?.();
              loop.onExecutionStageChange?.({ kind: 'streaming' });
            }
          }
          const currentTail = msgs[msgs.length - 1];
          if (currentTail?.role === 'assistant') genUiCfg?.media?.bind(currentTail.id);
          deps.onUpdate?.(previewAllowed ? preview.project(msgs, stepAllowsFence, previewTool) : msgs);
        },
        onRawFlushSnapshot: (msgs: UIMessage[]): void => {
          if (preemptedForSteer) return;
          if (deps.onRawFlushSnapshot !== undefined) deps.onRawFlushSnapshot(msgs);
          if (speculativeRunner !== null) {
            const last: UIMessage | undefined = msgs.length > 0
              ? msgs[msgs.length - 1]
              : undefined;
            const observed: UIMessagePartTool[] = last !== undefined
              ? last.parts.filter((p: UIMessagePart): boolean =>
                p.type === 'tool') as UIMessagePartTool[]
              : [];
            speculativeRunner.observe(observed, stepDefsMap);
          }
        },
      };
      const needsFreshAssistantSlot: boolean = internalRequest.length > 0
        && baseMessages.length === initialMessageCount
        && (baseMessages.length === 0 || baseMessages[baseMessages.length - 1].role === 'assistant');
      const streamSeed: UIMessage[] = needsFreshAssistantSlot
        ? baseMessages.concat(makeUIMessage('assistant', []))
        : baseMessages;
      let finalMessages: UIMessage[] = streamSeed;
      try {
        if (!preemptedForSteer) {
          finalMessages = await generateAssistantOnce(
            streamSeed, internalMessages, stepDeps, stepProvider, visionFallback);
        }
      } catch (stepErr) {
        if (!preemptedForSteer || deps.abortSignal?.aborted) {
          throw stepErr;
        }
      } finally {
        unsubSteer();
        stepAbort.dispose();
      }
      if (preemptedForSteer && !(deps.abortSignal !== undefined && deps.abortSignal.aborted)) {
        // 撤回未提交草稿：不写回 finalMessages，先回退视图再吸收新插话重新推理
        loop.onStepPreempted?.();
        emitSnapshot(conv, deps, ctx);
        if (loop.consumeSteerMessages !== undefined) {
          const preemptSteers: UIMessage[] = await loop.consumeSteerMessages();
          if (preemptSteers.length > 0) {
            conv = mergeSteers(preemptSteers);
            await deps.store.save(conv);
            emitSnapshot(conv, deps, ctx);
          }
        }
        if (preemptCount < 16) {
          preemptCount++;
          stepIndex--;
        }
        continue;
      }
      // Android messages = accumulator.snapshot() 全量覆盖:末条 base 消息
      //   (assistant 工具消息)可能被就地合并进新内容(text/tool 续写同一消息);
      //   引用不等 → 节点写回;新增消息 → 追加入列
      const tail = finalMessages[finalMessages.length - 1];
      if (tail?.role === 'assistant') genUiCfg?.media?.bind(tail.id);
      const lastBase: UIMessage | undefined = baseMessages.length > 0
        ? baseMessages[baseMessages.length - 1] : undefined;
      const mergedLast: UIMessage | undefined = baseMessages.length > 0
        ? finalMessages[baseMessages.length - 1] : undefined;
      const redactGeneratedMessage = (msg: UIMessage): UIMessage => {
        let redactedChanged: boolean = false;
        const parts: UIMessagePart[] = msg.parts.map((p: UIMessagePart): UIMessagePart => {
          if (p.type !== 'tool' || isToolExecuted(p as UIMessagePartTool)) return p;
          const tp: UIMessagePartTool = p as UIMessagePartTool;
          const captured: { input: string; captured: boolean } =
            captureSecretToolInput(tp.toolName, tp.toolCallId, tp.input);
          if (captured.input === tp.input) return p;
          redactedChanged = true;
          return { ...tp, input: captured.input };
        });
        return redactedChanged ? { ...msg, parts } : msg;
      };
      const replacedLast: boolean = lastBase !== undefined && mergedLast !== undefined && mergedLast !== lastBase;
      const emittedAck: string | null = stepIndex === 0 && loop.consumeImmediateAck !== undefined
        ? loop.consumeImmediateAck()
        : null;
      let ackMerged: boolean = false;
      if (replacedLast && mergedLast !== undefined) {
        let nextMerged: UIMessage = redactGeneratedMessage(mergedLast);
        if (emittedAck !== null && emittedAck.trim().length > 0 && nextMerged.role === 'assistant') {
          nextMerged = mergeImmediateAckIntoAssistantMessage(emittedAck, nextMerged);
          ackMerged = true;
        }
        conv = rewriteLastMessage(conv, nextMerged);
      }
      const generated: UIMessage[] = finalMessages.slice(baseMessages.length);
      let appendedAny: boolean = false;
      for (const msg of generated) {
        if (internalRequest.length > 0 && msg.parts.length === 0) continue;
        let nextMsg: UIMessage = redactGeneratedMessage(msg);
        if (!ackMerged && emittedAck !== null && emittedAck.trim().length > 0 && nextMsg.role === 'assistant') {
          nextMsg = mergeImmediateAckIntoAssistantMessage(emittedAck, nextMsg);
          ackMerged = true;
        }
        conv = appendNode(conv, nextMsg);
        appendedAny = true;
      }
      if (replacedLast || appendedAny) {
        await deps.store.save(conv);
      }
      if (acknowledgeAsyncDispatch || (deps.abortSignal !== undefined && deps.abortSignal.aborted)) break;
      if (!replacedLast && !appendedAny) break;

      const stepMessages: UIMessage[] = currentMessages(conv);
      if (stepMessages.length === 0) break;
      const newLast: UIMessage = stepMessages[stepMessages.length - 1];
      const tools: UIMessagePartTool[] = newLast.parts.filter((p: UIMessagePart): boolean =>
        p.type === 'tool' && !isToolExecuted(p as UIMessagePartTool)) as UIMessagePartTool[];
      if (tools.length === 0) {
        // 无工具调用（或总结轮）结束前检查步间追问/steer，确保总结轮也能消费追问
        if (!(deps.abortSignal !== undefined && deps.abortSignal.aborted)
          && loop.manualToolCallId === undefined
          && loop.consumeSteerMessages !== undefined) {
          const tailSteers: UIMessage[] = await loop.consumeSteerMessages();
          if (tailSteers.length > 0) {
            conv = mergeSteers(tailSteers);
            await deps.store.save(conv);
            emitSnapshot(conv, deps, ctx);
            continue;
          }
        }
        // 无工具调用且无待消费追问 → 结束(:281-285)
        completedFenceStep = stepAllowsFence;
        break;
      }
      recipeBatch = newLast.parts.some(
        (part: UIMessagePart): boolean => part.type === 'tool'
          && supportsPackage((part as UIMessagePartTool).toolName));

      // 审批决策(:287-339):ASK → 置 Pending + permission_trace
      let hasPendingApproval: boolean = false;
      let changed: boolean = false;
      const updatedTools: UIMessagePartTool[] = [];
      for (const tool of tools) {
        if (recipeBatch) { updatedTools.push(tool); continue; }
        let invocation: UIMessagePartTool = tool;
        // 凭据只写不读:真实参数进进程内暂存表,内存/RDB/屏障都只看到占位符。
        // 必须在审批决策前完成,否则 pending 落盘仍带明文。
        const captured: { input: string; captured: boolean } =
          captureSecretToolInput(tool.toolName, tool.toolCallId, tool.input);
        if (captured.input !== tool.input) {
          invocation = { ...invocation, input: captured.input };
          changed = true;
        }
        if (loop.captureInvocationMetadata !== undefined && tool.approvalState.type === 'auto') {
          const captured: JsonObject | null = loop.captureInvocationMetadata(invocation);
          if (captured !== null) {
            invocation = { ...invocation, metadata: { ...(invocation.metadata ?? {}), ...captured } };
            changed = true;
          }
        }
        const toolDef: AgentTool | null = stepDefsMap.get(tool.toolName) ?? null;
        const decision: PermissionDecision = await dispatcher.resolveReviewedDecision(
          toolDef, invocation, autoApproveTools, autoApproveHighRiskTools,
          autoApprovedToolNames, invocationContext, deps.abortSignal);
        if (decision.action === 'ask') {
          hasPendingApproval = true;
          changed = true;
          const metadata: JsonObject = invocation.metadata !== null ? { ...invocation.metadata } : {};
          metadata['permission_trace'] = permissionDecisionTraceToJson(decision.trace);
          updatedTools.push({ ...invocation, approvalState: { type: 'pending' }, metadata });
          continue;
        }
        if (tool.approvalState.type === 'pending') hasPendingApproval = true;
        updatedTools.push(invocation);
      }
      if (deps.abortSignal?.aborted) break;

      if (changed) {
        // approval 写回同样按输入身份:tools[i] 是消息里的原 part,updatedTools[i]
        //   是改写后结果(未变则同一引用),空 id 也不互相命中(R08)。
        const approvalPairs: ToolBatchResultPair[] = tools.map(
          (tool: UIMessagePartTool, i: number): ToolBatchResultPair =>
            ({ input: tool, result: updatedTools[i] }));
        conv = rewriteLastMessageTools(conv, approvalPairs);
        await deps.store.save(conv);
        emitSnapshot(conv, deps, ctx);
      }
      // 有待审批 → break 等用户(:335-339)
      if (hasPendingApproval) {
        loop.onExecutionStageChange?.({ kind: 'awaiting_approval' });
        break;
      }
      toolsToProcess = updatedTools;
      // 环路守护:分类本步工具调用(1 执行 / 2 跳过 / ≥3 停止);
      //   跳过与停止项的结果已内嵌 skipped 输出,直接写回不执行
      const guardOutcome: ToolLoopGuardOutcome =
        classifyToolCallDuplicates(toolsToProcess, executedSignatures, readOnlyProgress, isReadOnlyTool);
      toolsToProcess = guardOutcome.toExecute;
      if (guardOutcome.skipped.length > 0) {
        for (const pair of guardOutcome.skipped) clearSecretToolPart(pair.input);
        conv = rewriteLastMessageTools(conv, guardOutcome.skipped);
        await deps.store.save(conv);
        emitSnapshot(conv, deps, ctx);
        guardStopped = guardOutcome.stopped;
        guardSkippedAll = toolsToProcess.length === 0 && !guardStopped;
      }
    } else {
      // resume 路径(:342-346):用户交互后用 resumable 工具直接执行
      toolsToProcess = pendingTools;
    }

    // 执行(approved 执行/denied 处理)(:348-358)
    // abort 到达后不再执行任何工具副作用；未执行工具留给页面 stop 收口。
    if (deps.abortSignal !== undefined && deps.abortSignal.aborted) break;
    // 若在审批/生成边界尚未启动任何工具时已收到改向插话：全部标记 not_sent / replan_required
    // 保持 tool call / result 配对合法，随即把补充折入下一轮重规划。
    if (!recipeBatch && loop.manualToolCallId === undefined
      && loop.hasPendingSteer?.() === true && loop.consumeSteerMessages !== undefined) {
      const skippedPairs: ToolBatchResultPair[] = toolsToProcess.map(
        (tool: UIMessagePartTool): ToolBatchResultPair => ({
          input: tool,
          result: buildSkippedReplanToolPart(tool),
        }),
      );
      if (skippedPairs.length > 0) {
        conv = rewriteLastMessageTools(conv, skippedPairs);
        await deps.store.save(conv);
        emitSnapshot(conv, deps, ctx);
      }
      const boundarySteers: UIMessage[] = await loop.consumeSteerMessages();
      if (boundarySteers.length > 0) {
        conv = mergeSteers(boundarySteers);
        await deps.store.save(conv);
        emitSnapshot(conv, deps, ctx);
      }
      continue;
    }
    loop.onExecutionStageChange?.({
      kind: 'executing_tools',
      toolName: toolsToProcess.length > 0 ? toolsToProcess[0].toolName : undefined,
    });
    let executedPairs: ToolBatchResultPair[];
    const startedTools: Map<UIMessagePartTool, UIMessagePartTool> = new Map<UIMessagePartTool, UIMessagePartTool>();
    if (recipeBatch) {
      const batch = await executeRecipeBatch(toolsToProcess, {
        adapter: recipeAdapter, pluginAdapter, goalAdapter, tools: currentTools, dispatcher,
        autoApproveTools, autoApproveHighRiskTools, invocationContext,
        autoApprovedToolNames, toolRetry,
        capture: loop.captureInvocationMetadata,
        signal: deps.abortSignal,
        save: async (previous: UIMessagePartTool, next: UIMessagePartTool): Promise<void> => {
          conv = rewriteLastMessageTools(conv, [{ input: previous, result: next }]);
          await deps.store.save(conv);
          emitSnapshot(conv, deps, ctx);
        },
      });
      executedPairs = batch.pairs;
      if (batch.paused) break;
    } else {
    const prefetchedTools: Map<string, UIMessagePartTool> = speculativeRunner !== null
      ? await speculativeRunner.reusableResults(toolsToProcess)
      : new Map<string, UIMessagePartTool>();
    if (deps.abortSignal !== undefined && deps.abortSignal.aborted) break;
    const activeLastMsg: UIMessage | undefined = conv.messageNodes.length > 0
      ? nodeCurrentMessage(conv.messageNodes[conv.messageNodes.length - 1])
      : undefined;
    const sourceMessageId: string = activeLastMsg?.id ?? '';
    const latestUserPrompt: string = ((): string => {
      const msgs: UIMessage[] = currentMessages(conv);
      for (let i: number = msgs.length - 1; i >= 0; i--) {
        if (msgs[i].role === 'user') {
          return msgs[i].parts
            .filter((p: UIMessagePart): boolean => p.type === 'text')
            .map((p: UIMessagePart): string => (p as { text: string }).text)
            .join('\n')
            .trim();
        }
      }
      return '';
    })();

    if (genUiCfg !== undefined && genUiArbiter !== null) {
      const businessTools: UIMessagePartTool[] = [];
      const renderTools: UIMessagePartTool[] = [];
      for (const tool of toolsToProcess) {
        if (isGenUiRenderToolName(tool.toolName)) renderTools.push(tool);
        else businessTools.push(tool);
      }
      genUiArbiter.beginToolBatch(businessTools.length);
      const resultByInput: Map<UIMessagePartTool, ToolBatchResultPair> =
        new Map<UIMessagePartTool, ToolBatchResultPair>();

      if (businessTools.length > 0) {
        const businessPairs: ToolBatchResultPair[] = await dispatcher.executeBatchPairs(
          businessTools, stepDefsMap,
          autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames,
          invocationContext, prefetchedTools, toolRetry, deps.abortSignal,
          async (original: UIMessagePartTool, checked: UIMessagePartTool): Promise<void> => {
            const started: UIMessagePartTool = withSideEffectStarted(checked);
            startedTools.set(original, started);
            conv = rewriteLastMessageTools(conv, [{ input: original, result: started }]);
            await deps.store.save(conv);
            emitSnapshot(conv, deps, ctx);
          },
          loop.hasPendingSteer);
        for (const pair of businessPairs) {
          let settledResult: UIMessagePartTool = pair.result;
          const localTool: AgentTool | undefined = stepDefsMap.get(settledResult.toolName);
          if (isToolExecuted(settledResult) && localTool !== undefined && localTool.mcpTarget === undefined &&
            localTool.pluginEnvelope === undefined && localTool.recipeEnvelope === undefined) {
            const firstText: UIMessagePart | undefined = settledResult.output.find(
              (p: UIMessagePart): boolean => p.type === 'text',
            );
            const rawJson: string = firstText !== undefined && firstText.type === 'text' ? firstText.text : '';
            if (rawJson.length > 0) {
              const attached: UIMessagePart[] = attachDirectBoundSurfaceIfEligible(
                settledResult.toolName,
                genUiCfg.platform,
                rawJson,
                latestUserPrompt,
                settledResult.output,
                settledResult.toolCallId,
                sourceMessageId,
                genUiCfg.setting,
                genUiArbiter,
              );
              if (attached !== settledResult.output) {
                settledResult = { ...settledResult, output: attached };
              }
            }
          }
          genUiArbiter.markBusinessToolSettled();
          resultByInput.set(pair.input, { input: pair.input, result: settledResult });
        }
      }

      // Native takes priority over Live within one batch. Results still use the original tool order.
      renderTools.sort((a: UIMessagePartTool, b: UIMessagePartTool): number =>
        Number(a.toolName === RENDER_LIVE_WIDGET_TOOL_NAME) - Number(b.toolName === RENDER_LIVE_WIDGET_TOOL_NAME));
      for (const renderTool of renderTools) {
        const eligible: boolean = stepDefsMap.has(renderTool.toolName) &&
          shouldOfferAutonomousNativeUi(genUiCfg.setting, currentMessages(conv));
        const renderSetting: GenerativeUiSetting = eligible ? genUiCfg.setting :
          { ...genUiCfg.setting, enableSemanticGeneration: false };
        const execOutcome = renderTool.toolName === RENDER_LIVE_WIDGET_TOOL_NAME
          ? executeRenderLiveWidgetToolCall(
            renderTool.input,
            renderTool.toolCallId,
            sourceMessageId,
            renderSetting,
            genUiArbiter,
            genUiCfg.allowLiveTool ?? false,
          )
          : executeRenderNativeUiToolCall(
            renderTool.input,
            renderTool.toolCallId,
            sourceMessageId,
            renderSetting,
            genUiArbiter,
          );
        const resultTool: UIMessagePartTool = {
          ...renderTool,
          output: execOutcome.outputParts,
        };
        resultByInput.set(renderTool, { input: renderTool, result: resultTool });
      }

      executedPairs = [];
      for (const tool of toolsToProcess) {
        const pair: ToolBatchResultPair | undefined = resultByInput.get(tool);
        if (pair !== undefined) executedPairs.push(pair);
      }
    } else {
      executedPairs = await dispatcher.executeBatchPairs(
        toolsToProcess, stepDefsMap,
        autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames,
        invocationContext, prefetchedTools, toolRetry, deps.abortSignal,
        async (original: UIMessagePartTool, checked: UIMessagePartTool): Promise<void> => {
          const started: UIMessagePartTool = withSideEffectStarted(checked);
          startedTools.set(original, started);
          conv = rewriteLastMessageTools(conv, [{ input: original, result: started }]);
          await deps.store.save(conv);
          emitSnapshot(conv, deps, ctx);
        },
        loop.hasPendingSteer);
    }
    }
    if (executedPairs.length === 0) {
      // 本步调用全被守卫拒执(未硬停):继续下一步,让模型读到纠错结果再决定
      if (guardSkippedAll) continue;
      // 全部 pending 无结果(:360-363)
      break;
    }
    recordReadOnlyProgress(executedPairs.map((pair: ToolBatchResultPair): UIMessagePartTool => pair.result),
      readOnlyProgress, isReadOnlyTool);
    // D-062(:364):tool_search expanded_tools 步间暴露(先于写回)
    toolExposure.observeExecutedTools(
      executedPairs.map((pair: ToolBatchResultPair): UIMessagePartTool => pair.result));
    // Q2 确定性 taint 追踪：本轮任意外部不可信来源工具产出结果后，标记本轮为 tainted。
    for (let i: number = 0; i < executedPairs.length; i++) {
      const executedTool: UIMessagePartTool = executedPairs[i].result;
      if (isUntrustedToolResult(executedTool)) {
        dispatcher.addTurnTaintSource(executedTool.toolName);
      }
    }

    // 写回同一 assistant 消息(:366-373;按输入 part 身份定位)
    if (!recipeBatch) {
      conv = rewriteLastMessageTools(conv, executedPairs.map((pair: ToolBatchResultPair): ToolBatchResultPair =>
        ({ input: startedTools.get(pair.input) ?? pair.input, result: pair.result })));
      await deps.store.save(conv);
      emitSnapshot(conv, deps, ctx);
    }
    // 已执行 / 被拒绝 / 取消的调用不再需要凭据:立刻擦除,避免暂存长期驻留。
    for (const pair of executedPairs) {
      const state: string = pair.result.approvalState.type;
      if (isToolExecuted(pair.result) || state === 'denied' || state === 'cancelled') {
        clearSecretToolInput(pair.input.toolCallId);
        clearSecretToolPart(pair.input);
        clearSecretToolPart(pair.result);
      }
    }
    if (loop.manualToolCallId !== undefined || guardStopped) break;
    acknowledgeAsyncDispatch = executedPairs.some((pair: ToolBatchResultPair): boolean =>
      pair.result.toolName === 'subagent_start' && toolOutputJson(pair.result)['status'] === 'dispatched');
    if (acknowledgeAsyncDispatch) continue;

    // steer 消息步间消费(:386-390)
    const steerMessages: UIMessage[] = loop.consumeSteerMessages !== undefined
      ? await loop.consumeSteerMessages()
      : [];
    if (steerMessages.length > 0) {
      conv = mergeSteers(steerMessages);
      await deps.store.save(conv);
      emitSnapshot(conv, deps, ctx);
    } else if (stepIndex === 0 && !recipeBatch && loop.manualToolCallId === undefined) {
      const executedResults: UIMessagePartTool[] = executedPairs.map(
        (pair: ToolBatchResultPair): UIMessagePartTool => pair.result,
      );
      const shortCircuitText: string | null = tryBuildDeterministicScreenShortCircuit(
        currentMessages(conv),
        executedResults,
      );
      if (shortCircuitText !== null && conv.messageNodes.length > 0) {
        const lastAssistant: UIMessage = nodeCurrentMessage(conv.messageNodes[conv.messageNodes.length - 1]);
        if (lastAssistant.role === 'assistant') {
          const updatedParts: UIMessagePart[] = lastAssistant.parts.concat([
            { type: 'text', text: shortCircuitText, metadata: null },
          ]);
          conv = rewriteLastMessage(conv, { ...lastAssistant, parts: updatedParts });
          await deps.store.save(conv);
          emitSnapshot(conv, deps, ctx);
          break;
        }
      }
    }
  }
  if (genUiCfg !== undefined && genUiArbiter !== null) {
    const succeeded: boolean = deps.abortSignal?.aborted !== true;
    const curMessages: UIMessage[] = currentMessages(conv);
    const finalized: UIMessage[] = finalizeAssistantGenUiFences(
      curMessages,
      genUiBaselineIds,
      succeeded,
      genUiCfg.setting,
      completedFenceStep,
      genUiCfg.allowLiveFence ?? false,
    );
    let anyChanged: boolean = false;
    const nextNodes: MessageNode[] = conv.messageNodes.map((node: MessageNode, idx: number): MessageNode => {
      const updatedMsg: UIMessage | undefined = finalized[idx];
      if (updatedMsg === undefined || updatedMsg === nodeCurrentMessage(node)) return node;
      anyChanged = true;
      return {
        ...node,
        messages: node.messages.map((m: UIMessage, mi: number): UIMessage =>
          mi === node.selectIndex ? updatedMsg : m),
      };
    });
    if (anyChanged) {
      conv = { ...conv, messageNodes: nextNodes, updateAt: nowIso() };
      await deps.store.save(conv);
      emitSnapshot(conv, deps, ctx);
    }
    genUiArbiter.seal();
  }
  return conv;
};

export const runAgenticToolLoop = async (
  conversation: Conversation, deps: ChatTurnDeps, loop: ToolLoopOptions,
): Promise<Conversation> => runToolLoopCore(
  conversation, deps, loop, loop.invocationContext !== 'subagent');

// The loop sees only this branch's prefix. Every durable save projects it back
// onto the original conversation, including alternatives and later messages.
const runToolLoopAtBranch = async (
  conversation: Conversation, nodeId: string, working: Conversation,
  deps: ChatTurnDeps, loop: ToolLoopOptions,
): Promise<Conversation> => {
  const nodeIndex: number = conversation.messageNodes.findIndex((node): boolean => node.id === nodeId);
  const project = (snapshot: Conversation): Conversation => {
    const messages: UIMessage[] = currentMessages(snapshot);
    if (messages[nodeIndex]?.parts.length === 0) return conversation;
    return checkpointRegenerateConversation(conversation, nodeId, messages);
  };
  const out: Conversation = await runAgenticToolLoop(working, {
    ...deps, store: { save: (snapshot: Conversation): Promise<void> => deps.store.save(project(snapshot)) },
  }, loop);
  const merged: Conversation = project(out);
  await deps.store.save(merged);
  return merged;
};

// ===== 入口:带工具循环的发送(runChatTurn 同序:user 先落库再循环) =====

export const runChatTurnWithTools = async (
  conversation: Conversation, userInput: string | UIMessagePart[],
  deps: ChatTurnDeps, loop: ToolLoopOptions,
  replyTo?: MessageReplyTo,
): Promise<Conversation> => {
  // 空工具集且未接入 steer 消费 → 单跑(chat_turn 行为逐字节一致)
  if (loop.tools.length === 0 && loop.consumeSteerMessages === undefined && loop.genUiTurn === undefined) {
    return runChatTurn(conversation, userInput, deps, replyTo);
  }
  // user 消息入列 + 持久化(D-051 runAppendUserMessage 同语义;
  //   空输入 no-op 引用原样返回)
  const conv: Conversation = await runAppendUserMessage(conversation, userInput, deps.store, replyTo);
  if (conv === conversation) {
    return conversation;
  }
  return runAgenticToolLoop(conv, deps, loop);
};

// ===== 入口:极速语音主脑委派(隐藏触发,不向可见聊天流插入合成 user 气泡,完整保留工具循环) =====
export const runVoiceDelegationWithTools = async (
  conversation: Conversation, delegationPrompt: string,
  deps: ChatTurnDeps, loop: ToolLoopOptions,
): Promise<Conversation> => {
  const trimmed: string = delegationPrompt.trim();
  if (trimmed.length === 0) {
    return conversation;
  }
  return runToolLoopCore(conversation, deps, loop, loop.invocationContext !== 'subagent', trimmed);
};

// ===== 入口:审批后续跑(ChatService.handleToolApproval → handleMessageComplete 语义) =====
// 不追加 user 消息,直接以当前会话进循环;末条 assistant 的 approved/denied
//   工具(canResumeExecution)走 resume 路径
export const runToolLoopContinuation = async (
  conversation: Conversation, deps: ChatTurnDeps, loop: ToolLoopOptions,
  targetNodeId: string = '',
): Promise<Conversation> => {
  if (loop.tools.length === 0) {
    return conversation;
  }
  if (targetNodeId.length > 0) {
    const index: number = conversation.messageNodes.findIndex((node): boolean => node.id === targetNodeId);
    if (index < 0) throw new Error(`runToolLoopContinuation: node not found: ${targetNodeId}`);
    if (index < conversation.messageNodes.length - 1) {
      return runToolLoopAtBranch(conversation, targetNodeId, {
        ...conversation, messageNodes: conversation.messageNodes.slice(0, index + 1),
      }, deps, loop);
    }
  }
  return runAgenticToolLoop(conversation, deps, loop);
};

// ===== 入口:分支再生 + 工具循环(ChatService.regenerateAtMessage:1078-1118) =====
// user 节点:截断先持久化(prepareRegenerateSeed),生成节点自然追加 — 与
//   runAgenticToolLoop 直跑同构
// assistant 节点:基底 = 目标节点之前;追加空 assistant 占位节点作流式尾
//   (runRegenerateAt:124-129 占位同构 — 否则新流会被 accumulator 并入基底
//   末条 assistant),循环产出合入占位节点;完成后占位消息并入目标节点
//   alternatives(分支追加不覆盖,selectIndex 指向新分支),其余生成节点
//   (steer 等)插入目标之后
// 中途与最终保存均投影成完整分支形态,失败或进程退出也保留旧分支与后续节点。
export const runRegenerateAtWithTools = async (
  conversation: Conversation, nodeId: string, deps: RegenerateDeps, loop: ToolLoopOptions,
): Promise<Conversation> => {
  if (loop.tools.length === 0) {
    return runRegenerateAt(conversation, nodeId, deps);
  }
  const seedInfo: RegenerateSeed = await prepareRegenerateSeed(conversation, nodeId, deps.store);
  if (seedInfo.isUserNode) {
    return runAgenticToolLoop(seedInfo.seed, deps, loop);
  }
  const placeholder: MessageNode = toMessageNode(makeUIMessage('assistant', []));
  const working: Conversation = {
    ...seedInfo.seed,
    messageNodes: [...seedInfo.seed.messageNodes, placeholder],
    updateAt: nowIso(),
  };
  return runToolLoopAtBranch(conversation, nodeId, working, deps, loop);
};
