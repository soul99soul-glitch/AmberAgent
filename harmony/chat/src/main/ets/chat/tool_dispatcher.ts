// tool_dispatcher — 工具执行调度器 + 调用 hooks + 失败归一(D-056)
//
// Android 基准:
//   - app/.../feature/runtime/AgentToolDispatcher.kt(全文 372 行)
//   - app/.../feature/runtime/ToolInvocationHooks.kt(全文 118 行)
//   - feature/runtime/api ToolFailure.kt(全文 33 行)
// 偏差登记:
//   - kotlinx Json → 原生 JSON;CancellationException → AbortError(err.name)
//   - ToolFailure.isRecoverableToolFailure:VirtualMachineError/ThreadDeath 无 JS
//     对应物,JS Error 恒 recoverable=true(结构与文案保持)
//   - coroutine async/awaitAll → Promise.all;日志经注入 log 回调(域层零平台依赖)

import type { JsonObject, JsonValue } from './json.ts';
import type { UIMessagePart, UIMessagePartText, UIMessagePartTool } from './message.ts';
import type { AgentTool } from './tool.ts';
import type { ToolInvocationPolicy } from './tool_policy.ts';
import { toolInvocationPolicyFromText } from './tool_policy.ts';
import type {
  PermissionDecision, PerToolPolicyOverride, ToolInvocationContext,
} from './tool_permission.ts';
import {
  PermissionDecisionResolver, permissionDecisionTraceToJson,
} from './tool_permission.ts';
import type { GenerationRetrySetting, GenerationRetryDecision } from './generation_retry.ts';
import { decideGenerationRetry, makeGenerationRetrySetting } from './generation_retry.ts';
import type { AbortSignalLike } from '@amber/deepread-domain';
import type { SecretToolInputRestore } from './tool_input_vault.ts';
import { captureSecretToolInput, clearSecretToolPart, restoreSecretToolInput } from './tool_input_vault.ts';

type BeforeSideEffect = (original: UIMessagePartTool, checked: UIMessagePartTool) => Promise<void>;

import { isSideEffectToolName } from './tool_safety_net.ts';
import type { CrossDeviceOutboundAuthorization } from './cross_device_tools.ts';
import {
  buildCrossDeviceOutboundAuthorizationFromTool,
} from './cross_device_tools.ts';
import type { RunExecutionObserver } from './plugins/observability.ts';
import { extractExecutionOutcomeFromToolPart } from './plugins/observability.ts';

const textPart = (text: string): UIMessagePartText => ({ type: 'text', text, metadata: null });

// 工具期收到插话改向时，同批尚未启动的旧工具填入合法配对结果，保持 tool_call / tool_result 协议合法。
export const buildSkippedReplanToolPart = (tool: UIMessagePartTool): UIMessagePartTool => {
  clearSecretToolPart(tool);
  return {
    ...tool,
    output: [textPart(JSON.stringify({
      status: 'not_sent',
      reason: 'replan_required',
      message: 'Skipped before execution because the user sent a new instruction; replan with the updated direction.',
    }))],
  };
};

// ===== ToolFailure(ToolFailure.kt 全文) =====

// sanitizedToolFailureMessage(:15-27):首个非空白行 trim take(360) → 去栈帧 →
//   压缩空白 → 空回退
export const sanitizedToolFailureMessage = (error: Error): string => {
  const lines: string[] = (error.message ?? '').split('\n');
  let raw: string | null = null;
  for (const line of lines) {
    if (line.trim().length > 0) {
      raw = line.trim().slice(0, 360);
      break;
    }
  }
  if (raw === null) {
    raw = error.name.length > 0 ? error.name : 'Tool execution failed';
  }
  const cleaned: string = raw
    .replace(/\bat\s+[\w.$]+\([^)]*\)/g, '')
    .replace(/\s+/g, ' ')
    .trim();
  return cleaned.length > 0 ? cleaned : 'Tool execution failed';
};

// isRecoverableToolFailure(:29-33):JS 无 VirtualMachineError/ThreadDeath → true
export const isRecoverableToolFailure = (_error: Error): boolean => true;

// toAgentToolFailurePayload(:9-13)
export const toAgentToolFailurePayload = (error: Error): JsonObject => ({
  status: 'failed',
  message: sanitizedToolFailureMessage(error),
  recoverable: isRecoverableToolFailure(error),
});

export const toAgentToolFailureJson = (error: Error): string =>
  JSON.stringify(toAgentToolFailurePayload(error));

// A caller's explicit persistence barrier must stop execution, unlike observational hooks.
export class ToolInvocationBarrierError extends Error {
  constructor(message: string) { super(message); this.name = 'ToolInvocationBarrierError'; }
}

// ===== ToolInvocationHooks(ToolInvocationHooks.kt 全文) =====

export interface ToolInvocationRequest {
  tool: UIMessagePartTool;
  toolDef: AgentTool | null;
  parsedArgs: JsonValue | null;
  permissionDecision: PermissionDecision;
  invocationContext: ToolInvocationContext;
  startedAtMs: number;
}

export interface ToolInvocationResult {
  output: UIMessagePart[];
  metadata: JsonObject;
}

export interface ToolInvocationHook {
  before?: (request: ToolInvocationRequest) => Promise<ToolInvocationResult | null>;
  after?: (
    request: ToolInvocationRequest, result: ToolInvocationResult,
  ) => Promise<ToolInvocationResult>;
  onError?: (
    request: ToolInvocationRequest, error: Error,
  ) => Promise<ToolInvocationResult | null>;
}

// ToolTraceHook(:49-74):log 回调注入(Android Log.i 等价;域层零平台依赖)
export const createToolTraceHook = (
  log: (message: string) => void, nowMs: () => number = Date.now,
): ToolInvocationHook => ({
  before: (request: ToolInvocationRequest): Promise<ToolInvocationResult | null> => {
    log(`start ${request.tool.toolName} action=${request.permissionDecision.action}`);
    return Promise.resolve(null);
  },
  after: (
    request: ToolInvocationRequest, result: ToolInvocationResult,
  ): Promise<ToolInvocationResult> => {
    log(`success ${request.tool.toolName} durationMs=${nowMs() - request.startedAtMs}`);
    return Promise.resolve(result);
  },
  onError: (
    request: ToolInvocationRequest, error: Error,
  ): Promise<ToolInvocationResult | null> => {
    log(`failed ${request.tool.toolName} durationMs=${nowMs() - request.startedAtMs} error=${error.message}`);
    return Promise.resolve(null);
  },
});

// ToolArgumentValidationHook(:76-101)
const validationFailure = (
  request: ToolInvocationRequest, message: string,
): ToolInvocationResult => ({
  output: [textPart(JSON.stringify({
    status: 'failed',
    message,
    recoverable: false,
    permission_trace: permissionDecisionTraceToJson(request.permissionDecision.trace),
  }))],
  metadata: {},
});

export const createToolArgumentValidationHook = (): ToolInvocationHook => ({
  before: (request: ToolInvocationRequest): Promise<ToolInvocationResult | null> => {
    if (request.toolDef === null) {
      return Promise.resolve(validationFailure(request, `Tool ${request.tool.toolName} not found`));
    }
    if (request.parsedArgs === null) {
      return Promise.resolve(validationFailure(request, 'Tool arguments were not parsed'));
    }
    if (typeof request.parsedArgs !== 'object' || Array.isArray(request.parsedArgs)) {
      return Promise.resolve(validationFailure(request, 'Tool arguments must be a JSON object'));
    }
    return Promise.resolve(null);
  },
});

// ToolFailureNormalizeHook(:103-118)
export const createToolFailureNormalizeHook = (): ToolInvocationHook => ({
  onError: (request: ToolInvocationRequest, error: Error): Promise<ToolInvocationResult | null> => {
    const payload: JsonObject = toAgentToolFailurePayload(error);
    payload['permission_trace'] = permissionDecisionTraceToJson(request.permissionDecision.trace);
    return Promise.resolve({
      output: [textPart(JSON.stringify(payload))],
      metadata: {},
    });
  },
});

// defaultToolInvocationHooks(:43-47)
export const defaultToolInvocationHooks = (
  log: (message: string) => void = (): void => {},
): ToolInvocationHook[] => [
  createToolTraceHook(log),
  createToolArgumentValidationHook(),
  createToolFailureNormalizeHook(),
];

// ===== AgentToolDispatcher(AgentToolDispatcher.kt 全文) =====

export const TOOL_DISPLAY_METADATA_KEYS: string[] = ['display_title'];

// withoutToolDisplayMetadata(:357-361)
const withoutToolDisplayMetadata = (input: JsonValue): JsonValue => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return input;
  const obj: JsonObject = input as JsonObject;
  if (!Object.keys(obj).some((k: string): boolean => TOOL_DISPLAY_METADATA_KEYS.includes(k))) {
    return input;
  }
  const out: JsonObject = {};
  for (const k of Object.keys(obj)) {
    if (!TOOL_DISPLAY_METADATA_KEYS.includes(k)) out[k] = obj[k];
  }
  return out;
};

const isAbortError = (e: unknown): boolean =>
  e instanceof Error && e.name === 'AbortError';

export type AutoApprovalReview = (part: UIMessagePartTool, decision: PermissionDecision,
  signal?: AbortSignalLike) => Promise<string[]>;

export interface AgentToolDispatcherDeps {
  conversationId?: string;
  autoApprovalReview?: AutoApprovalReview;
  resolver?: PermissionDecisionResolver;
  hooks?: ToolInvocationHook[];
  log?: (message: string) => void;
  nowMs?: () => number;
  sleep?: (ms: number) => Promise<void>;
  toolPolicyOverrides?: Record<string, PerToolPolicyOverride>;
  observability?: RunExecutionObserver;
}

// (input, result) 配对:input 为批次中的原 part 引用,是回写定位的唯一稳定键
// (空 toolCallId / 真子集批次下 id 与位置都无法区分;R08)。
export interface ToolBatchResultPair {
  input: UIMessagePartTool;
  result: UIMessagePartTool;
}

export class AgentToolDispatcher {
  private readonly conversationId?: string;
  private readonly resolver: PermissionDecisionResolver;
  private readonly autoApprovalReview: AutoApprovalReview | undefined;
  private readonly reviewedCalls: Map<string, Promise<string[]>> = new Map();
  private readonly hooks: ToolInvocationHook[];
  private readonly log: (message: string) => void;
  private readonly nowMs: () => number;
  private readonly sleep: (ms: number) => Promise<void>;
  private toolPolicyOverrides: Record<string, PerToolPolicyOverride> | undefined;
  private turnTaintSources: string[] = [];
  private observability: RunExecutionObserver | null;

  constructor(deps: AgentToolDispatcherDeps = {}) {
    this.conversationId = deps.conversationId;
    this.resolver = deps.resolver ?? new PermissionDecisionResolver();
    this.autoApprovalReview = deps.autoApprovalReview;
    this.hooks = deps.hooks ?? [];
    this.log = deps.log ?? ((): void => {});
    this.nowMs = deps.nowMs ?? Date.now;
    this.sleep = deps.sleep
      ?? ((ms: number): Promise<void> => new Promise((resolve): void => {
        setTimeout(resolve, ms);
      }));
    this.toolPolicyOverrides = deps.toolPolicyOverrides;
    this.observability = deps.observability ?? null;
  }

  public setObservability(observer: RunExecutionObserver | null): void {
    this.observability = observer;
  }

  public getObservability(): RunExecutionObserver | null {
    return this.observability;
  }

  public setToolPolicyOverrides(overrides: Record<string, PerToolPolicyOverride>): void {
    this.toolPolicyOverrides = overrides;
  }

  public setTurnTaintSources(sources: ReadonlyArray<string>): void {
    this.turnTaintSources = [];
    for (let i: number = 0; i < sources.length; i++) {
      this.addTurnTaintSource(sources[i]);
    }
  }

  public addTurnTaintSource(source: string): void {
    const clean: string = source.trim();
    if (clean.length > 0 && this.turnTaintSources.indexOf(clean) < 0) {
      this.turnTaintSources.push(clean);
    }
  }

  public isTurnTainted(): boolean {
    return this.turnTaintSources.length > 0;
  }

  public getTurnTaintSources(): ReadonlyArray<string> {
    return this.turnTaintSources.slice();
  }

  public shouldPauseForApproval(
    toolDef: AgentTool | null,
    tool: UIMessagePartTool,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
  ): boolean {
    return this.resolver.resolve(
      toolDef, tool, autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames,
      'normal', this.toolPolicyOverrides, this.turnTaintSources.length > 0, this.turnTaintSources,
    ).action === 'ask';
  }

  public resolveDecision(
    toolDef: AgentTool | null,
    tool: UIMessagePartTool,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal',
  ): PermissionDecision {
    return this.resolver.resolve(
      toolDef, tool, autoApproveTools, autoApproveHighRiskTools,
      autoApprovedToolNames, invocationContext, this.toolPolicyOverrides,
      this.turnTaintSources.length > 0, this.turnTaintSources,
    );
  }

  public async resolveReviewedDecision(
    toolDef: AgentTool | null, tool: UIMessagePartTool, autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false, autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal', signal?: AbortSignalLike,
  ): Promise<PermissionDecision> {
    const decision = this.resolveDecision(toolDef, tool, autoApproveTools,
      autoApproveHighRiskTools, autoApprovedToolNames, invocationContext);
    const policy = decision.trace.policy;
    if (decision.action !== 'allow' || tool.approvalState.type !== 'auto'
      || this.autoApprovalReview === undefined || signal?.aborted
      || (policy?.mutates === false && policy.risk === 'normal')) return decision;
    const key = JSON.stringify([tool.toolCallId, tool.toolName, tool.input]);
    let review = this.reviewedCalls.get(key);
    if (review === undefined) {
      review = this.autoApprovalReview(tool, decision, signal).catch(() => [] as string[]);
      this.reviewedCalls.set(key, review);
    }
    const reasons = await review;
    if (signal?.aborted || reasons.length === 0) return decision;
    const reason = `智能风控复核已拦截（原因：${reasons.join('、')}），请人工确认后再继续。`;
    return { ...decision, action: 'ask', source: 'jev_auto_approval', reason,
      trace: { ...decision.trace, action: 'ask', source: 'jev_auto_approval', reason } };
  }

  // executeBatch(:63-117):prefetch 复用 → 并行(全部 canRunInParallel)或顺序 →
  //   按输入序重排,并以 (input,result) 配对返回。配对保留**输入 part 对象身份**:
  //   并行无 id 工具 toolCallId 同为 '' 或批次只是真子集时,调用方按身份回写,
  //   不按 '' / 位置游标猜(R08)。signal:abort 后不再启动新工具副作用。
  public async executeBatchPairs(
    tools: UIMessagePartTool[],
    toolDefinitions: Map<string, AgentTool>,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal',
    prefetchedTools: Map<string, UIMessagePartTool> = new Map<string, UIMessagePartTool>(),
    retrySetting: GenerationRetrySetting = makeGenerationRetrySetting({ enabled: false }),
    signal: AbortSignalLike | undefined = undefined,
    beforeSideEffect?: BeforeSideEffect,
    shouldSkipRemaining?: () => boolean,
  ): Promise<ToolBatchResultPair[]> {
    const isAborted = (): boolean => signal !== undefined && signal.aborted;
    const isReplanPending = (): boolean => shouldSkipRemaining !== undefined && shouldSkipRemaining();
    const reusedPairs: ToolBatchResultPair[] = [];
    const reusedInputs: Set<UIMessagePartTool> = new Set<UIMessagePartTool>();
    for (const tool of tools) {
      // prefetch 复用依赖 toolCallId;空 id 无法稳定命中,不复用
      if (tool.toolCallId.length === 0) continue;
      const prefetched: UIMessagePartTool | undefined = prefetchedTools.get(tool.toolCallId);
      if (prefetched !== undefined
        && prefetched.toolName === tool.toolName
        && prefetched.input === tool.input
        && prefetched.output.length > 0) {
        reusedPairs.push({ input: tool, result: prefetched });
        reusedInputs.add(tool);
      }
    }
    const remaining: UIMessagePartTool[] = tools.filter(
      (t: UIMessagePartTool): boolean => !reusedInputs.has(t));
    // (input, result) 按执行序配对;result=null(被跳过/abort)不产生对
    const executedPairs: ToolBatchResultPair[] = [];
    if (remaining.length > 0) {
      const runOne = async (tool: UIMessagePartTool): Promise<UIMessagePartTool | null> => {
        if (isAborted()) return null;
        if (isReplanPending()) return buildSkippedReplanToolPart(tool);
        try {
          return await this.execute(
            tool, toolDefinitions.get(tool.toolName) ?? null,
            autoApproveTools, autoApproveHighRiskTools, autoApprovedToolNames,
            invocationContext, retrySetting, signal, beforeSideEffect);
        } catch (e) {
          // abort 打断重试等待:丢弃该工具(保持未执行,留给停止收口),不外抛
          if (isAbortError(e) && isAborted()) return null;
          throw e;
        }
      };
      if (remaining.length > 1 && remaining.every(
        (t: UIMessagePartTool): boolean => this.canRunInParallel(t, toolDefinitions.get(t.toolName) ?? null))) {
        const results: (UIMessagePartTool | null)[] = await Promise.all(remaining.map(runOne));
        for (let i = 0; i < remaining.length; i++) {
          if (results[i] !== null) {
            executedPairs.push({ input: remaining[i], result: results[i] as UIMessagePartTool });
          }
        }
      } else {
        for (const tool of remaining) {
          if (isAborted()) break;
          if (isReplanPending()) {
            executedPairs.push({ input: tool, result: buildSkippedReplanToolPart(tool) });
            continue;
          }
          const result: UIMessagePartTool | null = await runOne(tool);
          if (result !== null) executedPairs.push({ input: tool, result });
          if (isAborted()) break;
        }
      }
    }
    // 按 tools 原序重排(reused/executed 均保持输入相对序,双游标即可)
    const out: ToolBatchResultPair[] = [];
    let reusedCursor = 0;
    let pairCursor = 0;
    for (const tool of tools) {
      if (reusedInputs.has(tool)) {
        if (reusedCursor < reusedPairs.length) {
          out.push(reusedPairs[reusedCursor]);
          reusedCursor++;
        }
        continue;
      }
      while (pairCursor < executedPairs.length && executedPairs[pairCursor].input !== tool) pairCursor++;
      if (pairCursor < executedPairs.length) {
        out.push(executedPairs[pairCursor]);
        pairCursor++;
      }
    }
    return out;
  }

  // 兼容形:只取结果(既有调用方/测试);写回路径请用 executeBatchPairs 保留输入身份。
  public async executeBatch(
    tools: UIMessagePartTool[],
    toolDefinitions: Map<string, AgentTool>,
    autoApproveTools: boolean,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal',
    prefetchedTools: Map<string, UIMessagePartTool> = new Map<string, UIMessagePartTool>(),
    retrySetting: GenerationRetrySetting = makeGenerationRetrySetting({ enabled: false }),
    signal: AbortSignalLike | undefined = undefined,
  ): Promise<UIMessagePartTool[]> {
    const pairs: ToolBatchResultPair[] = await this.executeBatchPairs(
      tools, toolDefinitions, autoApproveTools, autoApproveHighRiskTools,
      autoApprovedToolNames, invocationContext, prefetchedTools, retrySetting, signal);
    return pairs.map((pair: ToolBatchResultPair): UIMessagePartTool => pair.result);
  }

  // execute(:119-185):permission_trace 恒注入 metadata;approvalState 分支
  public async execute(
    tool: UIMessagePartTool,
    toolDef: AgentTool | null,
    autoApproveTools: boolean = false,
    autoApproveHighRiskTools: boolean = false,
    autoApprovedToolNames: string[] = [],
    invocationContext: ToolInvocationContext = 'normal',
    retrySetting: GenerationRetrySetting = makeGenerationRetrySetting({ enabled: false }),
    signal: AbortSignalLike | undefined = undefined,
    beforeSideEffect?: BeforeSideEffect,
  ): Promise<UIMessagePartTool | null> {
    if (signal !== undefined && signal.aborted) return null;
    const decision: PermissionDecision = await this.resolveReviewedDecision(
      toolDef, tool, autoApproveTools, autoApproveHighRiskTools,
      autoApprovedToolNames, invocationContext, signal);
    if (signal?.aborted) return null;
    const tracedTool: UIMessagePartTool = withPermissionTrace(
      tool, permissionDecisionTraceToJson(decision.trace));
    if (tool.approvalState.type === 'denied') {
      // 用户拒绝:该调用的暂存凭据不再需要,立刻擦除。
      clearSecretToolPart(tool);
      const reason: string = tool.approvalState.reason;
      this.observability?.recordEvent('approval', tool.toolName, 'denied', 'user_denied', this.nowMs());
      this.observability?.recordExecution({
        callId: tool.toolCallId,
        toolName: tool.toolName,
        status: 'denied',
        durationMs: 0,
        errorCode: 'denied',
        mutates: decision.trace.policy?.mutates === true,
        ts: this.nowMs(),
      });
      return {
        ...tracedTool,
        output: [textPart(JSON.stringify({
          status: 'denied',
          message: `Tool execution denied by user. Reason: ${reason.trim().length > 0 ? reason : 'No reason provided'}`,
          permission_trace: permissionDecisionTraceToJson(decision.trace),
        }))],
      };
    }
    if (tool.approvalState.type === 'answered') {
      this.observability?.recordExecution({
        callId: tool.toolCallId,
        toolName: tool.toolName,
        status: 'succeeded',
        durationMs: 0,
        errorCode: null,
        mutates: false,
        ts: this.nowMs(),
      });
      return { ...tracedTool, output: [textPart(tool.approvalState.answer)] };
    }
    if (tool.approvalState.type === 'pending') {
      return null;
    }
    if (decision.action === 'deny') {
      clearSecretToolPart(tool);
      this.observability?.recordEvent('approval', tool.toolName, 'denied', 'policy_denied', this.nowMs());
      this.observability?.recordExecution({
        callId: tool.toolCallId,
        toolName: tool.toolName,
        status: 'denied',
        durationMs: 0,
        errorCode: 'policy_denied',
        mutates: decision.trace.policy?.mutates === true,
        ts: this.nowMs(),
      });
      return {
        ...tracedTool,
        output: [textPart(JSON.stringify({
          status: 'failed',
          message: decision.reason,
          recoverable: false,
          permission_trace: permissionDecisionTraceToJson(decision.trace),
        }))],
      };
    }
    if (decision.action === 'ask') return { ...tracedTool, approvalState: { type: 'pending' } };
    if (tool.approvalState.type === 'approved') {
      this.observability?.recordEvent('approval', tool.toolName, 'approved', null, this.nowMs());
    }
    return this.executeWithHooks(tracedTool, toolDef, decision, invocationContext, retrySetting, signal,
      beforeSideEffect !== undefined ? (checked: UIMessagePartTool): Promise<void> => beforeSideEffect(tool, checked) : undefined);
  }

  // executeWithHooks(:187-239)
  private async executeWithHooks(
    tool: UIMessagePartTool,
    toolDef: AgentTool | null,
    decision: PermissionDecision,
    invocationContext: ToolInvocationContext,
    retrySetting: GenerationRetrySetting,
    signal: AbortSignalLike | undefined = undefined,
    beforeSideEffect?: (checked: UIMessagePartTool) => Promise<void>,
  ): Promise<UIMessagePartTool> {
    // Direct dispatch/resume must use the same safe input boundary as generation and storage.
    tool = { ...tool, input: captureSecretToolInput(tool.toolName, tool.toolCallId, tool.input).input };
    let request: ToolInvocationRequest = {
      tool,
      toolDef,
      parsedArgs: null,
      permissionDecision: decision,
      invocationContext,
      startedAtMs: this.nowMs(),
    };
    try {
      const parsed: JsonValue = JSON.parse(
        tool.input.trim().length === 0 ? '{}' : tool.input) as JsonValue;
      const rawArgs: JsonValue = withoutToolDisplayMetadata(parsed);
      // 持久化的 input 只有 `***`:真实凭据从进程内暂存按 toolCallId 取回(取出即删)。
      // 暂存丢失(冷启动 / 已消费)时 fail-closed,绝不把占位符交给工具。
      const restored: SecretToolInputRestore =
        restoreSecretToolInput(tool.toolName, tool.toolCallId, rawArgs);
      if (!restored.ok) {
        return {
          ...tool,
          output: [textPart(JSON.stringify({
            status: 'failed', error_code: restored.code, recoverable: true,
            message: 'The credential for this call is no longer available in this process. '
              + 'Ask the user for the password or private key again and issue a new call.',
            permission_trace: permissionDecisionTraceToJson(decision.trace),
          }))],
        };
      }
      const args: JsonValue = restored.args;
      request = { ...request, parsedArgs: args };
      const beforeResult: ToolInvocationResult | null = await this.runBeforeHooks(request);
      if (beforeResult !== null) {
        const finalBefore: UIMessagePartTool = withHookMetadata({ ...tool, output: beforeResult.output }, beforeResult.metadata);
        const beforeOutcome = extractExecutionOutcomeFromToolPart(finalBefore);
        this.observability?.recordExecution({
          callId: tool.toolCallId,
          toolName: tool.toolName,
          status: beforeOutcome.status,
          durationMs: Math.max(0, this.nowMs() - request.startedAtMs),
          errorCode: beforeOutcome.errorCode,
          mutates: decision.trace.policy?.mutates === true,
          parsedArgs: request.parsedArgs,
          ts: this.nowMs(),
        });
        return finalBefore;
      }
      if (toolDef === null) {
        throw new Error(`Tool ${tool.toolName} not found`);
      }
      const resolved: AgentTool = toolDef;
      const argKeys: string = typeof args === 'object' && args !== null && !Array.isArray(args)
        ? Object.keys(args as JsonObject).join(',')
        : '';
      this.log(`execute: ${resolved.name} argKeys=${argKeys}`);
      // Council seats persist their own scoped STARTED record in the before hook.
      if (invocationContext !== 'model_council' && beforeSideEffect !== undefined &&
        (decision.trace.policy?.mutates === true || isSideEffectToolName(resolved.name))) {
        try {
          await beforeSideEffect(tool);
        } catch (_e) {
          throw new ToolInvocationBarrierError('无法保存工具执行检查点，操作未启动');
        }
      }
      const outboundAuthorized: boolean = tool.approvalState.type === 'approved'
        || (decision.action === 'allow'
          && decision.source === 'settings_unattended'
          && invocationContext === 'normal');
      const outboundAuth: CrossDeviceOutboundAuthorization | null = outboundAuthorized
        ? buildCrossDeviceOutboundAuthorizationFromTool(resolved.name, args, this.conversationId)
        : null;
      const executed: UIMessagePartTool = await this.executeResolvedToolWithRetry(
        tool, resolved, retrySetting,
        (): Promise<UIMessagePart[]> => resolved.execute(args, signal, outboundAuth ?? undefined),
        signal);
      const hooked: ToolInvocationResult = await this.runAfterHooks(
        request, { output: executed.output, metadata: {} });
      const finalExecuted: UIMessagePartTool = withHookMetadata({ ...executed, output: hooked.output }, hooked.metadata);
      const outcome = extractExecutionOutcomeFromToolPart(finalExecuted);
      const extraKeys: string[] = outcome.pluginId !== undefined ? [`plugin_id:${outcome.pluginId}`] : [];
      this.observability?.recordExecution({
        callId: tool.toolCallId,
        toolName: tool.toolName,
        status: outcome.status,
        durationMs: Math.max(0, this.nowMs() - request.startedAtMs),
        errorCode: outcome.errorCode,
        mutates: decision.trace.policy?.mutates === true,
        parsedArgs: request.parsedArgs,
        ts: this.nowMs(),
      }, extraKeys);
      return finalExecuted;
    } catch (e) {
      if (isAbortError(e)) {
        this.observability?.recordExecution({
          callId: tool.toolCallId,
          toolName: tool.toolName,
          status: 'cancelled',
          durationMs: Math.max(0, this.nowMs() - request.startedAtMs),
          errorCode: 'cancelled',
          mutates: decision.trace.policy?.mutates === true,
          parsedArgs: request.parsedArgs,
          ts: this.nowMs(),
        });
        throw e;
      }
      if (e instanceof ToolInvocationBarrierError) throw e;
      const error: Error = e instanceof Error ? e : new Error(String(e));
      this.log(`execute failed for ${tool.toolName}: ${error.message}`);
      const hooked: ToolInvocationResult | null = await this.runErrorHooks(request, error);
      const errCode: string = (error as { code?: string }).code ?? 'tool_error';
      this.observability?.recordExecution({
        callId: tool.toolCallId,
        toolName: tool.toolName,
        status: 'failed',
        durationMs: Math.max(0, this.nowMs() - request.startedAtMs),
        errorCode: errCode,
        mutates: decision.trace.policy?.mutates === true,
        parsedArgs: request.parsedArgs,
        ts: this.nowMs(),
      });
      if (hooked !== null) {
        return withHookMetadata({ ...tool, output: hooked.output }, hooked.metadata);
      }
      const payload: JsonObject = toAgentToolFailurePayload(error);
      payload['permission_trace'] = permissionDecisionTraceToJson(decision.trace);
      return { ...tool, output: [textPart(JSON.stringify(payload))] };
    }
  }

  private async runBeforeHooks(request: ToolInvocationRequest): Promise<ToolInvocationResult | null> {
    for (const hook of this.hooks) {
      if (hook.before === undefined) continue;
      const result: ToolInvocationResult | null = await this.runHook(
        'before', request.tool.toolName, () => (hook.before as NonNullable<typeof hook.before>)(request));
      if (result !== null) return result;
    }
    return null;
  }

  private async runAfterHooks(
    request: ToolInvocationRequest, initial: ToolInvocationResult,
  ): Promise<ToolInvocationResult> {
    let result: ToolInvocationResult = initial;
    for (const hook of this.hooks) {
      if (hook.after === undefined) continue;
      const next: ToolInvocationResult | null = await this.runHook(
        'after', request.tool.toolName,
        () => (hook.after as NonNullable<typeof hook.after>)(request, result));
      if (next !== null) result = next;
    }
    return result;
  }

  private async runErrorHooks(
    request: ToolInvocationRequest, error: Error,
  ): Promise<ToolInvocationResult | null> {
    for (const hook of this.hooks) {
      if (hook.onError === undefined) continue;
      const result: ToolInvocationResult | null = await this.runHook(
        'onError', request.tool.toolName,
        () => (hook.onError as NonNullable<typeof hook.onError>)(request, error));
      if (result !== null) return result;
    }
    return null;
  }

  // runHook(:277-287):hook 异常吞掉(AbortError 除外)并记录
  private async runHook<T>(
    phase: string, toolName: string,
    block: () => Promise<T>,
  ): Promise<T | null> {
    try {
      return await block();
    } catch (e) {
      if (isAbortError(e) || e instanceof ToolInvocationBarrierError) throw e;
      const error: Error = e instanceof Error ? e : new Error(String(e));
      this.log(`tool hook ${phase} failed for ${toolName}: ${error.message}`);
      return null;
    }
  }

  // executeResolvedToolWithRetry(:289-318);signal abort 时以 AbortError 结束重试等待
  private async executeResolvedToolWithRetry(
    tool: UIMessagePartTool,
    toolDef: AgentTool,
    retrySetting: GenerationRetrySetting,
    execute: () => Promise<UIMessagePart[]>,
    signal: AbortSignalLike | undefined = undefined,
  ): Promise<UIMessagePartTool> {
    const retryable: boolean = this.canRetrySafely(tool, toolDef, retrySetting);
    let retryAttempt: number = 1;
    while (true) {
      try {
        return { ...tool, output: await execute() };
      } catch (e) {
        if (isAbortError(e) || e instanceof ToolInvocationBarrierError) throw e;
        const error: Error = e instanceof Error ? e : new Error(String(e));
        const decision: GenerationRetryDecision = decideGenerationRetry(
          error, retryAttempt, retrySetting);
        if (!retryable || !decision.retryable) throw error;
        this.log(
          `execute: retry ${tool.toolName} ${retryAttempt}/${retrySetting.maxRetries} after ${decision.delayMs}ms (${decision.category})`);
        await this.abortableSleep(decision.delayMs, signal);
        retryAttempt++;
      }
    }
  }

  // abort 可打断的重试等待:signal 带 listener 时即刻打断;否则睡完检查
  private async abortableSleep(ms: number, signal: AbortSignalLike | undefined): Promise<void> {
    if (signal !== undefined && !signal.aborted
      && typeof signal.addEventListener === 'function') {
      await new Promise<void>((resolve, reject): void => {
        const onAbort = (): void => {
          cleanup();
          const err: Error = new Error('aborted');
          err.name = 'AbortError';
          reject(err);
        };
        const onTimeout = (): void => {
          cleanup();
          resolve();
        };
        const cleanup = (): void => {
          signal.removeEventListener?.('abort', onAbort);
          clearTimeout(timer);
        };
        const timer: ReturnType<typeof setTimeout> = setTimeout(onTimeout, ms);
        // AbortSignalLike 的 addEventListener 仅两参(abort 事件本身至多触发一次,无需 once)
        signal.addEventListener?.('abort', onAbort);
      });
    } else if (signal === undefined || !signal.aborted) {
      await this.sleep(ms);
    }
    if (signal !== undefined && signal.aborted) {
      const err: Error = new Error('aborted');
      err.name = 'AbortError';
      throw err;
    }
  }

  // canRunInParallel(:320-328)
  private canRunInParallel(tool: UIMessagePartTool, toolDef: AgentTool | null): boolean {
    if (tool.approvalState.type !== 'auto') return false;
    if (toolDef === null) return false;
    const policy: ToolInvocationPolicy = toolInvocationPolicyFromText(toolDef, tool.input);
    return policy.concurrencySafe
      && !policy.mutates
      && !policy.needsApproval
      && policy.risk === 'normal'
      && policy.parallelGroup !== null;
  }

  // canRetrySafely(:330-342)
  private canRetrySafely(
    tool: UIMessagePartTool, toolDef: AgentTool, retrySetting: GenerationRetrySetting,
  ): boolean {
    if (!retrySetting.enabled) return false;
    if (tool.approvalState.type !== 'auto') return false;
    const policy: ToolInvocationPolicy = toolInvocationPolicyFromText(toolDef, tool.input);
    return policy.concurrencySafe
      && !policy.mutates
      && !policy.needsApproval
      && policy.risk === 'normal';
  }
}

// withPermissionTrace(:344-348)
export const withPermissionTrace = (
  tool: UIMessagePartTool, trace: JsonObject,
): UIMessagePartTool => {
  const existing: JsonObject = tool.metadata !== null ? { ...tool.metadata } : {};
  existing['permission_trace'] = trace;
  return { ...tool, metadata: existing };
};

// withHookMetadata(:350-355)
export const withHookMetadata = (
  tool: UIMessagePartTool, hookMetadata: JsonObject,
): UIMessagePartTool => {
  if (Object.keys(hookMetadata).length === 0) return tool;
  const existing: JsonObject = tool.metadata !== null ? { ...tool.metadata } : {};
  for (const k of Object.keys(hookMetadata)) existing[k] = hookMetadata[k];
  return { ...tool, metadata: existing };
};
