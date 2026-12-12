import type { Context } from '@kit.AbilityKit';
import type {
  ActiveTaskPhaseKind, ActiveTaskStatusSummary,
  Conversation, MessageNode, UIMessage, UIMessagePart, MessageReplyTo,
  UIMessagePartTool, KeyValueStore,
  ChatTurnDeps, ToolLoopExecutionStage, ToolLoopOptions, ChatKernelHost, SandboxActivityUiState,
  FastInterjectionClassifier, LiveInterjectionDecision, PersonaStatusRequest,
} from '@amber/chat-domain';
import {
  newId, nowIso, currentMessages, makeUIMessage, cloneUIMessageWithParts, makeMessageNode, toMessageNode,
  patchConversation, applyStopGeneration, createChatKernelHost, runAgenticToolLoop,
  conversationHasPendingTools, applyUserInputRegexes, finishReasoning, finishPendingTools,
  cancelToolByUser, toText, withFollowupReceiptMetadata, withInterjectionMetadata,
  markInterruptedSideEffectToolsUnknown, humanToolActivityPhrase, humanToolTitle,
  classifyInboundTurnFastLocal, resolveLiveInterjection, buildLocalInterjectionReply,
  stripAssistantBubbleSplitMarkers,
  type FollowupReceiptState,
} from '@amber/chat-domain';
import { refreshPersonaStatus } from './ConversationRunAuxiliary.ets';
import { EntryAbortController } from './EntryAbortController.ets';
import { beginConversationRun } from './ConversationRunGuard.ets';
import { reportGenerationProgress } from './BackgroundGenerationKeepAlive.ets';
import { GenerationProgressTracker } from './GenerationProgressTracker.ets';
import { recordSpecialistBotReply } from './SpecialistBotRuntime.ets';
import {
  ConversationRunService, DetachedConversationContext,
  type DetachedTaskHooks, type PreparedConversationSeed, type ConversationRunSnapshot,
} from './ConversationRunService.ets';
import {
  formatCloudInputStateBadge, sanitizeSingleLineProgress, shortWorkItemId,
} from './chat/ChatCloudDialogueSession.ets';

export const LOCAL_ASYNC_TASKS_KEY: string = 'local_async_tasks_state_v1';
export const DEFAULT_MAX_CONCURRENT_LOCAL_TASKS: number = 3;
const MAX_STORED_LOCAL_TASKS: number = 40;
const MAX_STORED_LOCAL_INPUTS: number = 80;
const STREAM_WRITE_THROTTLE_MS: number = 120;

export type LocalTaskStatus = 'queued' | 'running' | 'completed' | 'failed' | 'cancelled' | 'interrupted';
export type LocalTaskInputState = 'received' | 'consumed' | 'cancelled';

export interface LocalTaskRecord {
  taskId: string;
  conversationId: string;
  title: string;
  userNodeId: string;
  assistantNodeId: string;
  assistantMessageId: string;
  status: LocalTaskStatus;
  progressText: string;
  stopRequested: boolean;
  resultText: string;
  createdAt: number;
  updatedAt: number;
}

export interface LocalTaskInputRecord {
  requestId: string;
  taskId: string;
  conversationId: string;
  kind: 'message' | 'followup' | 'stop';
  text: string;
  state: LocalTaskInputState;
  messageId: string;
  updatedAt: number;
}

interface PersistedLocalAsyncState {
  tasks: LocalTaskRecord[];
  inputs: LocalTaskInputRecord[];
}

export interface ExistingUserMessageAnchor {
  userNodeId: string;
  userMessageId: string;
  insertAfterNodeId?: string;
}

export interface LiveInterjectionSubmitOptions {
  fallbackConversation?: Conversation | null;
  explicitTargetTaskId?: string;
  onUserMessagePersisted?: () => void;
  timeoutMs?: number;
  replyTo?: MessageReplyTo;
}

export interface LiveInterjectionResult {
  route: 'new_task' | 'stop' | 'status' | 'steer' | 'independent';
  decision: LiveInterjectionDecision | null;
  taskId: string;
}

interface PendingFollowupPayload {
  requestId: string;
  parts: UIMessagePart[];
  text: string;
  userNodeId: string;
  userMessageId: string;
  anchorNodeId: string;
}

interface ConsumedFollowupBundle {
  messages: UIMessage[];
  anchorNodeId: string;
}

interface ActiveLocalTaskExecution {
  taskId: string;
  conversationId: string;
  controller: EntryAbortController;
  kernel: ChatKernelHost | null;
  tracker: GenerationProgressTracker;
  startedAt: number;
  stageKind: ActiveTaskPhaseKind;
  activeToolName: string;
  steerListeners: Array<() => void>;
  draftWithdrawn: boolean;
  personaStatus: PersonaStatusRequest | null;
  refreshPersona: ((parts: UIMessagePart[]) => void) | null;
  releaseGuard: () => void;
  unsubscribeActivity: (() => void) | null;
  done: Promise<void>;
  resolveDone: () => void;
}

const summarizeTaskTitle = (rawText: string, parts: UIMessagePart[]): string => {
  const cleaned: string = sanitizeSingleLineProgress(rawText);
  if (cleaned.length > 0) return cleaned.length <= 26 ? cleaned : `${cleaned.substring(0, 25)}…`;
  const hasImage: boolean = parts.some((p: UIMessagePart): boolean => p.type === 'image');
  const hasDoc: boolean = parts.some((p: UIMessagePart): boolean => p.type === 'document');
  if (hasImage && hasDoc) return '图文与文件提问';
  if (hasImage) return '图片提问';
  if (hasDoc) return '文件提问';
  return '新提问';
};

const formatLocalFollowupUserText = (text: string, state: LocalTaskInputState, taskId: string): string => {
  const targetLabel: string = taskId.length > 0 ? ` · 任务 ${shortWorkItemId(taskId)}` : '';
  return `[补充说明${targetLabel}]\n${text}\n\n— ${formatCloudInputStateBadge('followup', state, taskId)}`;
};

const insertNodesAfterId = (
  conversation: Conversation, anchorNodeId: string, toInsert: MessageNode[],
): Conversation => {
  const nodes: MessageNode[] = conversation.messageNodes.slice();
  const idx: number = anchorNodeId.length > 0
    ? nodes.findIndex((node: MessageNode): boolean => node.id === anchorNodeId)
    : -1;
  if (idx >= 0) {
    nodes.splice(idx + 1, 0, ...toInsert);
  } else {
    for (const item of toInsert) nodes.push(item);
  }
  return patchConversation(conversation, { messageNodes: nodes, updateAt: nowIso() });
};

const replaceNodeMessageById = (
  conversation: Conversation, nodeId: string, replacement: UIMessage,
): Conversation => {
  const nextNodes: MessageNode[] = conversation.messageNodes.map((node: MessageNode): MessageNode => {
    if (node.id !== nodeId) return node;
    const msgs: UIMessage[] = node.messages.map((msg: UIMessage, idx: number): UIMessage =>
      idx === node.selectIndex ? replacement : msg);
    return makeMessageNode(msgs, node.selectIndex, node.id);
  });
  return patchConversation(conversation, { messageNodes: nextNodes, updateAt: nowIso() });
};

const updateFollowupReceiptById = (
  conversation: Conversation,
  messageId: string,
  receiptState: FollowupReceiptState,
  followupId: string,
  taskId: string,
): Conversation => {
  if (messageId.length === 0) return conversation;
  let changed: boolean = false;
  const nextNodes: MessageNode[] = conversation.messageNodes.map((node: MessageNode): MessageNode => {
    let nodeChanged: boolean = false;
    const msgs: UIMessage[] = node.messages.map((msg: UIMessage): UIMessage => {
      if (msg.id !== messageId) return msg;
      nodeChanged = true; changed = true;
      const nextParts: UIMessagePart[] = withFollowupReceiptMetadata(
        msg.parts, receiptState, followupId, taskId,
      );
      return cloneUIMessageWithParts(msg, nextParts);
    });
    return nodeChanged ? makeMessageNode(msgs, node.selectIndex, node.id) : node;
  });
  return changed ? patchConversation(conversation, { messageNodes: nextNodes, updateAt: nowIso() }) : conversation;
};

const combineTaskGeneratedAssistantMessage = (
  assistantMessageId: string, generatedMessages: UIMessage[], fallbackText: string, finished: boolean,
): UIMessage => {
  const assistantMessages: UIMessage[] = generatedMessages.filter(
    (msg: UIMessage): boolean => msg.role === 'assistant');
  if (assistantMessages.length === 0) {
    const emptyParts: UIMessagePart[] = fallbackText.length > 0
      ? [{ type: 'text', text: fallbackText, metadata: null }]
      : [];
    return makeUIMessage('assistant', emptyParts, {
      id: assistantMessageId, finishedAt: finished ? nowIso() : null,
    });
  }
  const combinedParts: UIMessagePart[] = [];
  for (const msg of assistantMessages) {
    for (const part of msg.parts) combinedParts.push(part);
  }
  const lastMsg: UIMessage = assistantMessages[assistantMessages.length - 1];
  const fallbackParts: UIMessagePart[] = fallbackText.length > 0
    ? [{ type: 'text', text: fallbackText, metadata: null }]
    : [];
  const base: UIMessage = makeUIMessage(
    'assistant',
    combinedParts.length > 0 ? combinedParts : fallbackParts,
    {
      id: assistantMessageId, createdAt: assistantMessages[0].createdAt,
      finishedAt: finished ? (lastMsg.finishedAt ?? nowIso()) : null,
      modelId: lastMsg.modelId, usage: lastMsg.usage, annotations: lastMsg.annotations,
    },
  );
  return finished ? finishReasoning(base) : base;
};

const summarizeStreamingProgress = (generatedMessages: UIMessage[]): string => {
  const assistants: UIMessage[] = generatedMessages.filter((m: UIMessage): boolean => m.role === 'assistant');
  if (assistants.length === 0) return '正在思考';
  const last: UIMessage = assistants[assistants.length - 1];
  for (let i: number = last.parts.length - 1; i >= 0; i--) {
    const part: UIMessagePart = last.parts[i];
    if (part.type === 'tool') {
      const toolPart: UIMessagePartTool = part as UIMessagePartTool;
      if (toolPart.output.length === 0) {
        return sanitizeSingleLineProgress(humanToolActivityPhrase(toolPart));
      }
    }
  }
  const textContent: string = toText(last).trim();
  if (textContent.length > 0) return '正在回复';
  for (let i: number = last.parts.length - 1; i >= 0; i--) {
    const part: UIMessagePart = last.parts[i];
    if (part.type === 'reasoning') return '正在思考';
  }
  return '正在思考';
};

export class ConversationTaskRunner {
  private readonly runService: ConversationRunService;
  private readonly kvStore: KeyValueStore;
  private readonly maxConcurrentTasks: number;
  private tasks: LocalTaskRecord[] = [];
  private inputs: LocalTaskInputRecord[] = [];
  private readonly initialTaskParts: Map<string, UIMessagePart[]> = new Map<string, UIMessagePart[]>();
  private readonly pendingFollowups: Map<string, PendingFollowupPayload[]> = new Map<string, PendingFollowupPayload[]>();
  private readonly activeExecutions: Map<string, ActiveLocalTaskExecution> = new Map<string, ActiveLocalTaskExecution>();
  private readonly taskDonePromises: Map<string, Promise<void>> = new Map<string, Promise<void>>();
  private readonly taskDoneResolvers: Map<string, () => void> = new Map<string, () => void>();
  private readonly listeners: Array<() => void> = [];
  private hydratePromise: Promise<void> | null = null;
  private hydrated: boolean = false;
  private scheduling: boolean = false;

  constructor(
    runService: ConversationRunService,
    maxConcurrentTasks: number = DEFAULT_MAX_CONCURRENT_LOCAL_TASKS,
  ) {
    this.runService = runService;
    this.kvStore = runService.getStorage().kv;
    this.maxConcurrentTasks = Math.max(1, maxConcurrentTasks);
    this.runService.setExternalActiveConversations((): string[] => this.activeConversationIds());
  }

  subscribe(listener: () => void): () => void {
    this.listeners.push(listener);
    return (): void => {
      const idx: number = this.listeners.indexOf(listener);
      if (idx >= 0) this.listeners.splice(idx, 1);
    };
  }

  private emit(): void {
    this.runService.notifyExternalStateChange();
    for (const listener of this.listeners.slice()) {
      try { listener(); } catch (_e) {}
    }
  }

  private readonly pendingAdmissions: Map<string, string> = new Map<string, string>();

  activeConversationIds(): string[] {
    const running: Set<string> = new Set<string>(this.pendingAdmissions.values());
    for (const execution of this.activeExecutions.values()) running.add(execution.conversationId);
    const ids: string[] = Array.from(running);
    for (const task of this.tasks) {
      if ((task.status === 'running' || task.status === 'queued') && ids.indexOf(task.conversationId) < 0) {
        ids.push(task.conversationId);
      }
    }
    return ids;
  }

  runningTaskCount(): number { return this.activeExecutions.size; }

  queuedTaskCount(): number {
    let count: number = 0;
    for (const task of this.tasks) if (task.status === 'queued') count++;
    return count;
  }

  tasksForConversation(conversationId: string): LocalTaskRecord[] {
    return this.tasks.filter((t: LocalTaskRecord): boolean => t.conversationId === conversationId);
  }

  recentTasks(limit: number = 24): LocalTaskRecord[] {
    const cap: number = Math.max(1, limit);
    return this.tasks.slice().sort(
      (a: LocalTaskRecord, b: LocalTaskRecord): number => b.updatedAt - a.updatedAt,
    ).slice(0, cap);
  }

  activeAndQueuedTasksForConversation(conversationId: string): LocalTaskRecord[] {
    return this.tasks.filter((t: LocalTaskRecord): boolean =>
      t.conversationId === conversationId && (t.status === 'running' || t.status === 'queued'));
  }

  getActiveTaskSummary(conversationId: string, preferredTaskId: string = ''): ActiveTaskStatusSummary | null {
    const activeTasks: LocalTaskRecord[] = this.activeAndQueuedTasksForConversation(conversationId);
    if (activeTasks.length === 0) return null;
    let focused: LocalTaskRecord | undefined = preferredTaskId.length > 0
      ? activeTasks.find((t: LocalTaskRecord): boolean => t.taskId === preferredTaskId)
      : undefined;
    if (focused === undefined) {
      const runningOnly: LocalTaskRecord[] = activeTasks.filter((t: LocalTaskRecord): boolean => t.status === 'running');
      focused = runningOnly.length > 0 ? runningOnly[runningOnly.length - 1] : activeTasks[activeTasks.length - 1];
    }
    const exec: ActiveLocalTaskExecution | undefined = this.activeExecutions.get(focused.taskId);
    const phase: ActiveTaskPhaseKind = focused.status === 'queued'
      ? 'queued'
      : (exec !== undefined ? exec.stageKind : 'thinking');
    const startedAt: number = exec !== undefined ? exec.startedAt : focused.createdAt;
    return {
      taskId: focused.taskId,
      title: focused.title,
      phase,
      stageText: focused.progressText,
      activeToolName: exec !== undefined ? exec.activeToolName : '',
      elapsedSeconds: Math.max(0, Math.floor((Date.now() - startedAt) / 1000)),
      activeTaskCount: activeTasks.length,
    };
  }

  personaHeadlines(conversationId: string): Map<string, string> {
    const headlines: Map<string, string> = new Map<string, string>();
    for (const task of this.tasks) {
      if (task.conversationId !== conversationId || task.status !== 'running' || task.stopRequested) continue;
      const headline: string = this.activeExecutions.get(task.taskId)?.personaStatus?.headline ?? '';
      if (headline.length > 0) headlines.set(task.assistantMessageId, headline);
    }
    return headlines;
  }

  private notifySteerSignal(taskId: string, parts: UIMessagePart[]): void {
    const active: ActiveLocalTaskExecution | undefined = this.activeExecutions.get(taskId);
    if (active === undefined || active.controller.signal.aborted) return;
    active.refreshPersona?.(parts);
    for (const listener of active.steerListeners.slice()) {
      try { listener(); } catch (_e) { /* Listener isolation. */ }
    }
  }

  inputsForConversation(conversationId: string): LocalTaskInputRecord[] {
    return this.inputs.filter((i: LocalTaskInputRecord): boolean => i.conversationId === conversationId);
  }

  waitForTask(taskId: string): Promise<void> {
    return this.taskDonePromises.get(taskId) ?? Promise.resolve();
  }

  async ensureHydrated(): Promise<void> {
    if (this.hydrated) return;
    if (this.hydratePromise !== null) return await this.hydratePromise;
    this.hydratePromise = this.hydrateAndRecoverInternal();
    try { await this.hydratePromise; } finally { this.hydratePromise = null; }
  }

  private async hydrateAndRecoverInternal(): Promise<void> {
    try {
      const raw: string | null = await this.kvStore.get(LOCAL_ASYNC_TASKS_KEY);
      if (raw !== null && raw.trim().length > 0) {
        const parsed: PersistedLocalAsyncState = JSON.parse(raw) as PersistedLocalAsyncState;
        const loadedTasks: LocalTaskRecord[] = Array.isArray(parsed.tasks) ? parsed.tasks : [];
        const loadedInputs: LocalTaskInputRecord[] = Array.isArray(parsed.inputs) ? parsed.inputs : [];
        const interruptedTasks: LocalTaskRecord[] = [];
        const cancelledInputsByConv: Map<string, LocalTaskInputRecord[]> = new Map<string, LocalTaskInputRecord[]>();
        const now: number = Date.now();
        for (const task of loadedTasks) {
          if (task.status === 'running' || task.status === 'queued') {
            task.status = 'interrupted';
            task.stopRequested = false;
            task.progressText = '任务因应用退出已中断 [interrupted]';
            task.updatedAt = now;
            interruptedTasks.push(task);
          }
          this.tasks.push(task);
        }
        for (const input of loadedInputs) {
          if (input.state === 'received') {
            input.state = 'cancelled';
            input.updatedAt = now;
            const list: LocalTaskInputRecord[] = cancelledInputsByConv.get(input.conversationId) ?? [];
            list.push(input);
            cancelledInputsByConv.set(input.conversationId, list);
          }
          this.inputs.push(input);
        }
        for (const task of interruptedTasks) {
          await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation => {
            let nextConv: Conversation = applyStopGeneration(latest, nowIso(), task.assistantNodeId) ?? latest;
            const node: MessageNode | undefined = nextConv.messageNodes.find(
              (n: MessageNode): boolean => n.id === task.assistantNodeId);
            if (node !== undefined) {
              const cur: UIMessage = node.messages[node.selectIndex];
              const existingText: string = toText(cur).trim();
              const interruptedNote: string = '[任务因应用退出已中断]';
              const placeholderOnly: boolean = cur.parts.length === 0 || (
                cur.parts.length === 1 && cur.parts[0].type === 'text' &&
                (existingText.length === 0 || existingText.startsWith('[正在'))
              );
              const nextMsg: UIMessage = placeholderOnly
                ? makeUIMessage('assistant', [{ type: 'text', text: interruptedNote, metadata: null }], {
                  id: cur.id, createdAt: cur.createdAt, finishedAt: nowIso(),
                })
                : finishPendingTools(
                  finishReasoning(markInterruptedSideEffectToolsUnknown(makeUIMessage('assistant', cur.parts.concat([
                    { type: 'text', text: `\n\n${interruptedNote}`, metadata: null },
                  ]), {
                    id: cur.id, createdAt: cur.createdAt, finishedAt: nowIso(),
                    modelId: cur.modelId, usage: cur.usage, annotations: cur.annotations,
                  })).message),
                  cancelToolByUser,
                );
              nextConv = replaceNodeMessageById(nextConv, task.assistantNodeId, nextMsg);
            }
            const cancelledInputs: LocalTaskInputRecord[] = cancelledInputsByConv.get(task.conversationId) ?? [];
            for (const inp of cancelledInputs) {
              if (inp.kind === 'followup' && inp.messageId.length > 0) {
                nextConv = updateFollowupReceiptById(
                  nextConv, inp.messageId, 'not_applied', inp.requestId, inp.taskId);
              }
            }
            return nextConv;
          }).catch((): null => null);
        }
        if (interruptedTasks.length > 0 || cancelledInputsByConv.size > 0) await this.persistState();
      }
    } catch (_e) { /* Ignore corrupt persistence snapshot */ }
    this.hydrated = true;
    this.emit();
  }

  private async persistState(): Promise<void> {
    const payload: PersistedLocalAsyncState = {
      tasks: this.tasks.slice(-MAX_STORED_LOCAL_TASKS),
      inputs: this.inputs.slice(-MAX_STORED_LOCAL_INPUTS),
    };
    await this.kvStore.put(LOCAL_ASYNC_TASKS_KEY, JSON.stringify(payload)).catch((): void => {});
  }

  private registerTaskPromise(taskId: string): void {
    let resolver: () => void = (): void => {};
    const promise: Promise<void> = new Promise<void>((resolve): void => { resolver = resolve; });
    this.taskDonePromises.set(taskId, promise);
    this.taskDoneResolvers.set(taskId, resolver);
  }

  private resolveTaskPromise(taskId: string): void {
    const resolver: (() => void) | undefined = this.taskDoneResolvers.get(taskId);
    if (resolver !== undefined) {
      this.taskDoneResolvers.delete(taskId);
      resolver();
    }
  }

  async submitQuestion(
    conversationId: string,
    parts: UIMessagePart[],
    rawText: string,
    fallbackConversation: Conversation | null = null,
    existingAnchor: ExistingUserMessageAnchor | null = null,
    replyTo?: MessageReplyTo,
  ): Promise<LocalTaskRecord> {
    const taskId: string = newId();
    this.pendingAdmissions.set(taskId, conversationId);
    try {
      await this.ensureHydrated();
      await this.runService.waitForSubAgentWakeup(conversationId);
      return await this.admitQuestion(taskId, conversationId, parts, rawText, fallbackConversation, existingAnchor, replyTo);
    } finally {
      this.pendingAdmissions.delete(taskId);
      this.emit();
    }
  }

  private async admitQuestion(
    taskId: string, conversationId: string, parts: UIMessagePart[], rawText: string,
    fallbackConversation: Conversation | null,
    existingAnchor: ExistingUserMessageAnchor | null = null,
    replyTo?: MessageReplyTo,
  ): Promise<LocalTaskRecord> {
    const repo = this.runService.getStorage().repository;
    if (fallbackConversation !== null && fallbackConversation.id === conversationId) {
      const existing: Conversation | null = await repo.getById(conversationId);
      if (existing === null) await repo.save(fallbackConversation);
    }
    const requestId: string = newId();
    const now: number = Date.now();
    const title: string = summarizeTaskTitle(rawText, parts);
    const willQueue: boolean = this.runningTaskCount() >= this.maxConcurrentTasks;
    const initialStatus: LocalTaskStatus = willQueue ? 'queued' : 'running';
    const initialProgress: string = willQueue ? '排队等待并发槽位 [queued]' : '正在思考';

    const userMsg: UIMessage = existingAnchor !== null
      ? makeUIMessage('user', parts, { id: existingAnchor.userMessageId, replyTo })
      : makeUIMessage('user', parts, { replyTo });
    const userNode: MessageNode = existingAnchor !== null
      ? makeMessageNode([userMsg], 0, existingAnchor.userNodeId)
      : toMessageNode(userMsg);
    const assistantMsg: UIMessage = makeUIMessage('assistant', []);
    const assistantNode: MessageNode = toMessageNode(assistantMsg);

    this.registerTaskPromise(taskId);
    this.initialTaskParts.set(taskId, parts.slice());

    const task: LocalTaskRecord = {
      taskId, conversationId, title,
      userNodeId: userNode.id, assistantNodeId: assistantNode.id, assistantMessageId: assistantMsg.id,
      status: initialStatus, progressText: initialProgress, stopRequested: false,
      resultText: '', createdAt: now, updatedAt: now,
    };
    const inputRecord: LocalTaskInputRecord = {
      requestId, taskId, conversationId,
      kind: 'message',
      text: rawText.trim().length > 0 ? rawText.trim() : title,
      state: willQueue ? 'received' : 'consumed',
      messageId: userMsg.id,
      updatedAt: now,
    };

    if (existingAnchor !== null) {
      const anchorAfter: string = existingAnchor.insertAfterNodeId ?? existingAnchor.userNodeId;
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        insertNodesAfterId(latest, anchorAfter, [assistantNode]));
    } else {
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        patchConversation(latest, {
          messageNodes: latest.messageNodes.concat([userNode, assistantNode]),
          updateAt: nowIso(),
        }));
    }

    this.tasks.push(task);
    this.inputs.push(inputRecord);
    if (this.tasks.length > MAX_STORED_LOCAL_TASKS) {
      this.tasks = this.tasks.slice(this.tasks.length - MAX_STORED_LOCAL_TASKS);
    }
    if (this.inputs.length > MAX_STORED_LOCAL_INPUTS) {
      this.inputs = this.inputs.slice(this.inputs.length - MAX_STORED_LOCAL_INPUTS);
    }
    await this.persistState();
    this.emit();
    this.scheduleNext();
    return task;
  }

  private async launchTerminalBoundaryContinuation(
    conversationId: string,
    parts: UIMessagePart[],
    cleanText: string,
    anchor: ExistingUserMessageAnchor,
    followupRecord: LocalTaskInputRecord | null = null,
    targetTaskId: string = '',
  ): Promise<LocalTaskRecord> {
    if (followupRecord !== null) {
      followupRecord.state = 'consumed';
      followupRecord.updatedAt = Date.now();
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        updateFollowupReceiptById(latest, followupRecord.messageId, 'applied', followupRecord.requestId, targetTaskId),
      ).catch((): null => null);
    }
    return await this.submitQuestion(conversationId, parts, cleanText, null, anchor);
  }

  async submitLiveInterjection(
    conversationId: string,
    parts: UIMessagePart[],
    rawText: string,
    options: LiveInterjectionSubmitOptions = {},
  ): Promise<LiveInterjectionResult> {
    await this.ensureHydrated();
    const fallbackConversation: Conversation | null = options.fallbackConversation ?? null;
    const explicitTargetTaskId: string = options.explicitTargetTaskId?.trim() ?? '';
    const cleanText: string = rawText.trim();
    const baseParts: UIMessagePart[] = parts.length > 0
      ? parts.slice()
      : [{ type: 'text', text: cleanText, metadata: null }];
    const hasAttachments: boolean = baseParts.some((p: UIMessagePart): boolean => p.type !== 'text');
    const activeLocal: LocalTaskRecord[] = this.activeAndQueuedTasksForConversation(conversationId);

    if (activeLocal.length === 0) {
      const created: LocalTaskRecord = await this.submitQuestion(
        conversationId, baseParts, cleanText, fallbackConversation, null, options.replyTo);
      options.onUserMessagePersisted?.();
      return { route: 'new_task', decision: null, taskId: created.taskId };
    }

    const runningOnly: LocalTaskRecord[] = activeLocal.filter((t: LocalTaskRecord): boolean => t.status === 'running');
    const focusedTask: LocalTaskRecord = (explicitTargetTaskId.length > 0
      ? activeLocal.find((t: LocalTaskRecord): boolean => t.taskId === explicitTargetTaskId)
      : undefined) ?? (runningOnly.length > 0 ? runningOnly[runningOnly.length - 1] : activeLocal[activeLocal.length - 1]);
    const hasExplicitTarget: boolean = explicitTargetTaskId.length > 0;
    const fastLocal = classifyInboundTurnFastLocal(cleanText, hasAttachments, hasExplicitTarget);

    // 1. 明确停止 / 显式独立新任务前缀：零延迟本地直通
    if (fastLocal.decided && fastLocal.route === 'stop') {
      const targets: LocalTaskRecord[] = fastLocal.stopAll ? activeLocal : [focusedTask];
      let stoppedCount: number = 0;
      for (const item of targets) {
        if (await this.stopTask(conversationId, item.taskId)) stoppedCount++;
      }
      const replyText: string = stoppedCount === 0
        ? '任务已结束。'
        : (fastLocal.stopAll ? '已停止全部任务。' : '已停止当前任务。');
      const userMsg: UIMessage = makeUIMessage('user', baseParts, { replyTo: options.replyTo });
      const replyMsg: UIMessage = makeUIMessage(
        'assistant',
        withInterjectionMetadata([{ type: 'text', text: replyText, metadata: null }], 'stop'),
        { finishedAt: nowIso() },
      );
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        patchConversation(latest, {
          messageNodes: latest.messageNodes.concat([toMessageNode(userMsg), toMessageNode(replyMsg)]),
          updateAt: nowIso(),
        }));
      options.onUserMessagePersisted?.();
      this.emit();
      return {
        route: 'stop',
        decision: { route: 'stop', stopAll: fastLocal.stopAll, replyText, source: 'local_fast' },
        taskId: focusedTask.taskId,
      };
    }

    if (fastLocal.decided && fastLocal.route === 'independent') {
      const created: LocalTaskRecord = await this.submitQuestion(
        conversationId, baseParts, cleanText, fallbackConversation, null, options.replyTo);
      options.onUserMessagePersisted?.();
      return {
        route: 'independent',
        decision: { route: 'independent', stopAll: false, replyText: '', source: 'local_fast' },
        taskId: created.taskId,
      };
    }

    // 2. 其余运行中消息：立即上屏并清空输入框，再并行/轻量快通道分流（1.6s 超时回退本地）
    const repo = this.runService.getStorage().repository;
    if (fallbackConversation !== null && fallbackConversation.id === conversationId) {
      const existing: Conversation | null = await repo.getById(conversationId);
      if (existing === null) await repo.save(fallbackConversation);
    }
    const userMsg: UIMessage = makeUIMessage('user', baseParts, { replyTo: options.replyTo });
    const userNode: MessageNode = toMessageNode(userMsg);
    const persisted: Conversation | null = await this.runService.mutateStoredConversation(
      conversationId,
      (latest: Conversation): Conversation => patchConversation(latest, {
        messageNodes: latest.messageNodes.concat([userNode]),
        updateAt: nowIso(),
      }),
    );
    if (persisted === null) throw new Error('会话已不存在，无法发送消息');
    options.onUserMessagePersisted?.();

    const summary: ActiveTaskStatusSummary = this.getActiveTaskSummary(conversationId, focusedTask.taskId) ?? {
      taskId: focusedTask.taskId,
      title: focusedTask.title,
      phase: 'thinking',
      stageText: focusedTask.progressText || '正在处理中',
      activeToolName: '',
      elapsedSeconds: Math.max(0, Math.floor((Date.now() - focusedTask.createdAt) / 1000)),
      activeTaskCount: activeLocal.length,
    };
    const execution = this.runService.getExecution();
    const classifier: FastInterjectionClassifier | null = execution.classifyLiveInterjection !== undefined
      ? {
        classify: (prompt: string, timeoutMs: number): Promise<string> =>
          execution.classifyLiveInterjection!(conversationId, prompt, timeoutMs),
      }
      : null;

    const decision: LiveInterjectionDecision = await resolveLiveInterjection({
      rawText: cleanText,
      hasAttachments,
      hasExplicitTarget,
      summary,
      classifier,
      timeoutMs: options.timeoutMs,
    });

    if (decision.route === 'status') {
      const latestSummary: ActiveTaskStatusSummary | null = this.getActiveTaskSummary(conversationId, focusedTask.taskId);
      const replyText: string = decision.replyText.length > 0
        ? decision.replyText
        : buildLocalInterjectionReply('status', false, latestSummary ?? summary);
      const statusMsg: UIMessage = makeUIMessage(
        'assistant',
        withInterjectionMetadata([{ type: 'text', text: replyText, metadata: null }], 'status'),
        { finishedAt: nowIso() },
      );
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        insertNodesAfterId(latest, userNode.id, [toMessageNode(statusMsg)]));
      this.emit();
      return { route: 'status', decision, taskId: focusedTask.taskId };
    }

    if (decision.route === 'stop') {
      const currentActive: LocalTaskRecord[] = this.activeAndQueuedTasksForConversation(conversationId);
      const targets: LocalTaskRecord[] = decision.stopAll ? currentActive : [focusedTask];
      let stoppedCount: number = 0;
      for (const item of targets) {
        if (await this.stopTask(conversationId, item.taskId)) stoppedCount++;
      }
      const replyText: string = stoppedCount === 0
        ? '任务已结束。'
        : (decision.replyText.length > 0
          ? decision.replyText
          : (decision.stopAll ? '已停止全部任务。' : '已停止当前任务。'));
      const stopMsg: UIMessage = makeUIMessage(
        'assistant',
        withInterjectionMetadata([{ type: 'text', text: replyText, metadata: null }], 'stop'),
        { finishedAt: nowIso() },
      );
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        insertNodesAfterId(latest, userNode.id, [toMessageNode(stopMsg)]));
      this.emit();
      return { route: 'stop', decision, taskId: focusedTask.taskId };
    }

    if (decision.route === 'independent') {
      const created: LocalTaskRecord = await this.submitQuestion(
        conversationId, baseParts, cleanText, fallbackConversation,
        { userNodeId: userNode.id, userMessageId: userMsg.id },
      );
      return { route: 'independent', decision, taskId: created.taskId };
    }

    // decision.route === 'steer'：仅在确实有工具执行且有确认文案时才落盘 ack 气泡；
    // 纯聊天/无工具运行期静默 steer，不插机器人模板气泡，由单行活人状态词与角色正文自然衔接。
    const requestId: string = newId();
    const shouldEmitAck: boolean = summary.phase === 'executing_tools' && decision.replyText.length > 0;
    const ackNode: MessageNode | null = shouldEmitAck
      ? toMessageNode(makeUIMessage(
        'assistant',
        withInterjectionMetadata([{ type: 'text', text: decision.replyText, metadata: null }], 'ack'),
        { finishedAt: nowIso() },
      ))
      : null;
    const anchorNodeId: string = ackNode !== null ? ackNode.id : userNode.id;
    await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation => {
      let nextConv: Conversation = updateFollowupReceiptById(
        latest, userMsg.id, 'queued', requestId, focusedTask.taskId);
      if (ackNode !== null) {
        nextConv = insertNodesAfterId(nextConv, userNode.id, [ackNode]);
      }
      return nextConv;
    });

    const now: number = Date.now();
    const inputRecord: LocalTaskInputRecord = {
      requestId, taskId: focusedTask.taskId, conversationId,
      kind: 'followup', text: cleanText, state: 'received',
      messageId: userMsg.id, updatedAt: now,
    };
    this.inputs.push(inputRecord);

    if (focusedTask.stopRequested) {
      inputRecord.state = 'cancelled';
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        updateFollowupReceiptById(latest, userMsg.id, 'not_applied', requestId, focusedTask.taskId));
      await this.persistState();
      this.emit();
      return { route: 'steer', decision, taskId: focusedTask.taskId };
    }

    if (focusedTask.status !== 'running' && focusedTask.status !== 'queued') {
      // 终态边界：原任务在快通道分流窗口内恰好结束 → 自动续答，绝不丢用户输入
      const continued: LocalTaskRecord = await this.launchTerminalBoundaryContinuation(
        conversationId,
        baseParts,
        cleanText,
        { userNodeId: userNode.id, userMessageId: userMsg.id, insertAfterNodeId: anchorNodeId },
        inputRecord,
        focusedTask.taskId,
      );
      await this.persistState();
      this.emit();
      return { route: 'steer', decision, taskId: continued.taskId };
    }

    const queue: PendingFollowupPayload[] = this.pendingFollowups.get(focusedTask.taskId) ?? [];
    queue.push({
      requestId,
      parts: baseParts,
      text: cleanText,
      userNodeId: userNode.id,
      userMessageId: userMsg.id,
      anchorNodeId,
    });
    this.pendingFollowups.set(focusedTask.taskId, queue);
    focusedTask.progressText = sanitizeSingleLineProgress('已收到补充，正在调整计划…');
    focusedTask.updatedAt = now;
    await this.persistState();
    this.emit();
    this.notifySteerSignal(focusedTask.taskId, baseParts);
    return { route: 'steer', decision, taskId: focusedTask.taskId };
  }

  async submitFollowup(
    conversationId: string,
    targetTaskId: string,
    parts: UIMessagePart[],
    text: string,
    replyTo?: MessageReplyTo,
  ): Promise<LocalTaskInputRecord> {
    await this.ensureHydrated();
    const task: LocalTaskRecord | undefined = this.tasks.find(
      (t: LocalTaskRecord): boolean => t.taskId === targetTaskId && t.conversationId === conversationId);
    if (task === undefined || task.stopRequested) {
      throw new Error('目标任务已结束或正在停止，无法追加补充说明');
    }
    const requestId: string = newId();
    const now: number = Date.now();
    const cleanText: string = text.trim();
    const baseParts: UIMessagePart[] = parts.length > 0
      ? parts.slice()
      : [{ type: 'text', text: cleanText, metadata: null }];
    const userDisplayMsg: UIMessage = makeUIMessage(
      'user',
      withFollowupReceiptMetadata(baseParts, 'queued', requestId, targetTaskId),
      { replyTo },
    );
    const userNode: MessageNode = toMessageNode(userDisplayMsg);

    const stored: Conversation | null = await this.runService.mutateStoredConversation(
      conversationId, (latest: Conversation): Conversation =>
        patchConversation(latest, { messageNodes: latest.messageNodes.concat([userNode]), updateAt: nowIso() }));
    if (stored === null) throw new Error('会话已不存在，无法追加补充说明');

    const inputRecord: LocalTaskInputRecord = {
      requestId, taskId: targetTaskId, conversationId,
      kind: 'followup', text: cleanText, state: 'received',
      messageId: userDisplayMsg.id, updatedAt: now,
    };
    this.inputs.push(inputRecord);
    if (task.stopRequested) {
      inputRecord.state = 'cancelled';
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation =>
        updateFollowupReceiptById(latest, inputRecord.messageId, 'not_applied', requestId, targetTaskId));
    } else if (task.status !== 'running' && task.status !== 'queued') {
      // 终态边界自动续答：目标任务刚好自然结束，复用稳定 userMessageId 发起续答
      await this.launchTerminalBoundaryContinuation(
        conversationId,
        baseParts,
        cleanText,
        { userNodeId: userNode.id, userMessageId: userDisplayMsg.id },
        inputRecord,
        targetTaskId,
      );
    } else {
      const queue: PendingFollowupPayload[] = this.pendingFollowups.get(targetTaskId) ?? [];
      queue.push({
        requestId,
        parts: baseParts,
        text: cleanText,
        userNodeId: userNode.id,
        userMessageId: userDisplayMsg.id,
        anchorNodeId: userNode.id,
      });
      this.pendingFollowups.set(targetTaskId, queue);
      task.progressText = sanitizeSingleLineProgress('已收到补充说明，正在调整计划…');
      task.updatedAt = now;
      this.notifySteerSignal(targetTaskId, baseParts);
    }
    await this.persistState();
    this.emit();
    return inputRecord;
  }

  async stopTask(conversationId: string, taskId: string): Promise<boolean> {
    await this.ensureHydrated();
    const task: LocalTaskRecord | undefined = this.tasks.find(
      (t: LocalTaskRecord): boolean => t.taskId === taskId && t.conversationId === conversationId);
    if (task === undefined || (task.status !== 'running' && task.status !== 'queued')) return false;
    const now: number = Date.now();
    task.stopRequested = true;
    this.activeExecutions.get(taskId)?.personaStatus?.dispose();
    task.updatedAt = now;

    const cancelledFollowups: LocalTaskInputRecord[] = [];
    for (const inp of this.inputs) {
      if (inp.taskId === taskId && inp.state === 'received') {
        inp.state = 'cancelled';
        inp.updatedAt = now;
        if (inp.kind === 'followup') cancelledFollowups.push(inp);
      }
    }
    this.pendingFollowups.delete(taskId);
    this.inputs.push({
      requestId: newId(), taskId, conversationId, kind: 'stop',
      text: '[停止任务]', state: 'consumed', messageId: '', updatedAt: now,
    });

    if (task.status === 'queued') {
      task.status = 'cancelled';
      task.progressText = '已取消排队';
      this.initialTaskParts.delete(taskId);
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation => {
        let nextConv: Conversation = replaceNodeMessageById(
          latest, task.assistantNodeId,
          makeUIMessage('assistant', [{ type: 'text', text: '[任务已取消]', metadata: null }], {
            id: task.assistantMessageId, finishedAt: nowIso(),
          }),
        );
        for (const f of cancelledFollowups) {
          nextConv = updateFollowupReceiptById(nextConv, f.messageId, 'not_applied', f.requestId, taskId);
        }
        return nextConv;
      }).catch((): null => null);
      await this.persistState();
      this.emit();
      this.resolveTaskPromise(taskId);
      this.scheduleNext();
      return true;
    }

    task.progressText = '正在停止该任务…';
    if (cancelledFollowups.length > 0) {
      await this.runService.mutateStoredConversation(conversationId, (latest: Conversation): Conversation => {
        let nextConv: Conversation = latest;
        for (const f of cancelledFollowups) {
          nextConv = updateFollowupReceiptById(nextConv, f.messageId, 'not_applied', f.requestId, taskId);
        }
        return nextConv;
      }).catch((): null => null);
    }
    const active: ActiveLocalTaskExecution | undefined = this.activeExecutions.get(taskId);
    if (active !== undefined) {
      active.kernel?.cancel('user');
      active.controller.abort();
    }
    await this.persistState();
    this.emit();
    return true;
  }

  private scheduleNext(): void {
    if (this.scheduling) return;
    this.scheduling = true;
    try {
      while (this.activeExecutions.size < this.maxConcurrentTasks) {
        const nextTask: LocalTaskRecord | undefined = this.tasks.find((t: LocalTaskRecord): boolean =>
          (t.status === 'queued' || (t.status === 'running' && !this.activeExecutions.has(t.taskId)))
          && !t.stopRequested);
        if (nextTask === undefined) break;
        const now: number = Date.now();
        if (nextTask.status === 'queued') {
          nextTask.status = 'running';
          nextTask.progressText = '正在准备上下文…';
          nextTask.updatedAt = now;
          for (const inp of this.inputs) {
            if (inp.taskId === nextTask.taskId && inp.kind === 'message' && inp.state === 'received') {
              inp.state = 'consumed';
              inp.updatedAt = now;
            }
          }
        }
        this.launchTaskExecution(nextTask);
      }
    } finally {
      this.scheduling = false;
    }
  }

  private reportTaskKeepAlive(active: ActiveLocalTaskExecution, title: string, generationActive: boolean): void {
    const context: Context | undefined = AppStorage.get<Context>('abilityContext');
    if (context === undefined) return;
    const totals = active.tracker.totals();
    reportGenerationProgress(context, {
      source: 'chat', runId: active.taskId, generationActive,
      receivedChars: totals.chars, receivedBytes: totals.bytes,
      conversationId: active.conversationId, title,
    });
  }

  private launchTaskExecution(task: LocalTaskRecord): void {
    const releaseGuard: () => void = beginConversationRun(task.conversationId);
    const controller: EntryAbortController = new EntryAbortController();
    let resolveDone: () => void = (): void => {};
    const done: Promise<void> = new Promise<void>((resolve): void => { resolveDone = resolve; });
    const active: ActiveLocalTaskExecution = {
      taskId: task.taskId, conversationId: task.conversationId, controller, kernel: null,
      tracker: new GenerationProgressTracker(),
      startedAt: Date.now(), stageKind: 'thinking', activeToolName: '', steerListeners: [], draftWithdrawn: false,
      personaStatus: null, refreshPersona: null, releaseGuard, unsubscribeActivity: null, done, resolveDone,
    };
    this.activeExecutions.set(task.taskId, active);
    this.reportTaskKeepAlive(active, task.title, true);
    this.emit();

    this.executeTask(task, active).finally((): void => {
      if (active.unsubscribeActivity !== null) {
        active.unsubscribeActivity();
        active.unsubscribeActivity = null;
      }
      active.personaStatus?.dispose();
      active.steerListeners.length = 0;
      this.reportTaskKeepAlive(active, task.title, false);
      this.activeExecutions.delete(task.taskId);
      this.initialTaskParts.delete(task.taskId);
      this.pendingFollowups.delete(task.taskId);
      active.releaseGuard();
      active.resolveDone();
      this.resolveTaskPromise(task.taskId);
      this.emit();
      this.scheduleNext();
    });
  }

  private buildIsolatedWorkingConversation(
    canonical: Conversation, task: LocalTaskRecord, acceptedUserParts: UIMessagePart[],
  ): Conversation {
    const otherIncompleteAssistantNodeIds: Set<string> = new Set<string>();
    for (const candidate of this.tasks) {
      if (candidate.taskId !== task.taskId && candidate.conversationId === task.conversationId &&
        (candidate.status === 'running' || candidate.status === 'queued')) {
        otherIncompleteAssistantNodeIds.add(candidate.assistantNodeId);
      }
    }
    const prefixNodes: MessageNode[] = [];
    for (const node of canonical.messageNodes) {
      if (node.id === task.userNodeId) {
        const cur: UIMessage = node.messages[node.selectIndex];
        const updatedUser: UIMessage = makeUIMessage('user', acceptedUserParts, {
          id: cur.id, createdAt: cur.createdAt,
        });
        prefixNodes.push(makeMessageNode([updatedUser], 0, node.id));
        break;
      }
      if (node.id === task.assistantNodeId || otherIncompleteAssistantNodeIds.has(node.id)) continue;
      prefixNodes.push(node);
    }
    return patchConversation(canonical, { messageNodes: prefixNodes });
  }

  private async consumeFollowupsForTask(
    task: LocalTaskRecord, context: DetachedConversationContext,
  ): Promise<ConsumedFollowupBundle> {
    if (task.stopRequested || context.signal.aborted) return { messages: [], anchorNodeId: '' };
    const payloads: PendingFollowupPayload[] = this.pendingFollowups.get(task.taskId) ?? [];
    if (payloads.length === 0) return { messages: [], anchorNodeId: '' };
    this.pendingFollowups.delete(task.taskId);

    const acceptedMessages: UIMessage[] = [];
    const consumedRecords: LocalTaskInputRecord[] = [];
    let lastAnchorNodeId: string = '';
    const execution = this.runService.getExecution();
    for (const payload of payloads) {
      const rec: LocalTaskInputRecord | undefined = this.inputs.find(
        (input: LocalTaskInputRecord): boolean => input.requestId === payload.requestId && input.state === 'received');
      if (rec === undefined) continue;
      const transformed: UIMessagePart[] = await execution.materializeDocumentParts(
        applyUserInputRegexes(payload.parts, context.seed.runtime.assistant.regexes));
      acceptedMessages.push(makeUIMessage('user', transformed, { id: rec.messageId }));
      consumedRecords.push(rec);
      lastAnchorNodeId = payload.anchorNodeId || payload.userNodeId;
    }
    if (task.stopRequested || context.signal.aborted || consumedRecords.length === 0) {
      return { messages: [], anchorNodeId: '' };
    }
    const now: number = Date.now();
    const stored: Conversation | null = await this.runService.mutateStoredConversation(
      task.conversationId, (latest: Conversation): Conversation | null => {
        if (task.stopRequested || context.signal.aborted) return null;
        let next: Conversation = latest;
        for (const rec of consumedRecords) {
          next = updateFollowupReceiptById(next, rec.messageId, 'applied', rec.requestId, task.taskId);
        }
        return next;
      });
    if (stored === null || task.stopRequested || context.signal.aborted) {
      return { messages: [], anchorNodeId: '' };
    }
    for (const rec of consumedRecords) {
      rec.state = 'consumed';
      rec.updatedAt = now;
    }
    task.progressText = sanitizeSingleLineProgress('已消费补充说明，继续推理…');
    task.updatedAt = now;
    await this.persistState();
    this.emit();
    return { messages: acceptedMessages, anchorNodeId: lastAnchorNodeId };
  }

  private async executeTask(task: LocalTaskRecord, active: ActiveLocalTaskExecution): Promise<void> {
    const execution = this.runService.getExecution();
    const storage = this.runService.getStorage();
    let workingConversation: Conversation | null = null;
    let segmentStartIndex: number = 0;
    let latestGeneratedMessages: UIMessage[] = [];
    let lastStreamWriteAt: number = 0;
    let context: DetachedConversationContext | null = null;

    const projectToStoredConversation = async (finished: boolean, fallbackText: string): Promise<Conversation | null> => {
      const combined: UIMessage = combineTaskGeneratedAssistantMessage(
        task.assistantMessageId, latestGeneratedMessages, fallbackText, finished);
      return await this.runService.mutateStoredConversation(
        task.conversationId,
        (latest: Conversation): Conversation => replaceNodeMessageById(latest, task.assistantNodeId, combined),
      );
    };

    // Grok Bot 式中途插话续跑：消费插话后把前段已提交的回复封口留在插话上方（若前段仅是未提交草稿则撤回移除），
    // 并在插话/即时确认气泡正下方新建续跑助手节点接管后续流式输出与进度指示。
    const consumeAndAdvanceSegment = async (): Promise<UIMessage[]> => {
      if (context === null || workingConversation === null) return [];
      const consumedBundle = await this.consumeFollowupsForTask(task, context);
      const consumed: UIMessage[] = consumedBundle.messages;
      if (consumed.length === 0 || task.stopRequested || active.controller.signal.aborted) return [];
      const currentMsgs: UIMessage[] = currentMessages(workingConversation);
      const fromWorking: UIMessage[] = currentMsgs.slice(segmentStartIndex);
      const priorMessages: UIMessage[] = active.draftWithdrawn
        ? fromWorking
        : (fromWorking.length > 0 ? fromWorking : latestGeneratedMessages);
      active.draftWithdrawn = false;
      const priorHasContent: boolean = priorMessages.some(
        (msg: UIMessage): boolean => msg.role === 'assistant' && msg.parts.length > 0);
      const oldAssistantNodeId: string = task.assistantNodeId;
      const oldAssistantMsgId: string = task.assistantMessageId;
      const nextAssistantMsg: UIMessage = makeUIMessage('assistant', [], { finishedAt: null });
      const nextAssistantNode: MessageNode = toMessageNode(nextAssistantMsg);
      const consumedIds: Set<string> = new Set<string>(consumed.map((m: UIMessage): string => m.id));
      const preferredAnchorNodeId: string = consumedBundle.anchorNodeId;

      await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation => {
        let nextConv: Conversation = latest;
        if (priorHasContent) {
          const sealed: UIMessage = combineTaskGeneratedAssistantMessage(
            oldAssistantMsgId, priorMessages, '', true);
          nextConv = replaceNodeMessageById(nextConv, oldAssistantNodeId, sealed);
        } else {
          nextConv = patchConversation(nextConv, {
            messageNodes: nextConv.messageNodes.filter((n: MessageNode): boolean => n.id !== oldAssistantNodeId),
            updateAt: nowIso(),
          });
        }
        const nodes: MessageNode[] = nextConv.messageNodes.slice();
        let anchorIdx: number = preferredAnchorNodeId.length > 0
          ? nodes.findIndex((n: MessageNode): boolean => n.id === preferredAnchorNodeId)
          : -1;
        if (anchorIdx < 0) {
          for (let i: number = 0; i < nodes.length; i++) {
            if (nodes[i].messages.some((m: UIMessage): boolean => consumedIds.has(m.id))) {
              anchorIdx = i;
            }
          }
        }
        if (anchorIdx >= 0) {
          nodes.splice(anchorIdx + 1, 0, nextAssistantNode);
        } else {
          nodes.push(nextAssistantNode);
        }
        return patchConversation(nextConv, { messageNodes: nodes, updateAt: nowIso() });
      });

      task.assistantNodeId = nextAssistantNode.id;
      task.assistantMessageId = nextAssistantMsg.id;
      segmentStartIndex = currentMsgs.length + consumed.length;
      latestGeneratedMessages = [];
      await this.persistState();
      this.emit();
      return consumed;
    };

    try {
      const loaded: Conversation | null = await storage.repository.getById(task.conversationId);
      if (loaded === null) throw new Error('会话不存在或已删除');
      if (active.controller.signal.aborted || task.stopRequested) throw new Error('任务已取消');

      const seed: PreparedConversationSeed = await execution.prepareSeed(loaded);
      if (active.controller.signal.aborted || task.stopRequested) throw new Error('任务已取消');

      const rawUserParts: UIMessagePart[] = this.initialTaskParts.get(task.taskId) ?? [
        { type: 'text', text: task.title, metadata: null },
      ];
      active.personaStatus = execution.createPersonaStatus?.(seed, (): void => { this.emit(); }) ?? null;
      active.refreshPersona = (parts: UIMessagePart[]): void => {
        if (task.stopRequested) return;
        refreshPersonaStatus(active.personaStatus, seed, currentMessages(workingConversation ?? loaded), parts, true);
      };
      const pending: PendingFollowupPayload | undefined = this.pendingFollowups.get(task.taskId)?.slice().pop();
      if (pending !== undefined) active.refreshPersona(pending.parts);
      else {
        const initialIndex: number = loaded.messageNodes.findIndex((node: MessageNode): boolean => node.id === task.userNodeId);
        const recent: UIMessage[] = initialIndex < 0 ? [] : loaded.messageNodes.slice(0, initialIndex)
          .map((node: MessageNode): UIMessage => node.messages[node.selectIndex]);
        refreshPersonaStatus(active.personaStatus, seed, recent, rawUserParts, false);
      }
      const acceptedUserParts: UIMessagePart[] = await execution.materializeDocumentParts(
        applyUserInputRegexes(rawUserParts, seed.runtime.assistant.regexes));
      if (active.controller.signal.aborted || task.stopRequested) throw new Error('任务已取消');

      const refreshed: Conversation = (await storage.repository.getById(task.conversationId)) ?? loaded;
      workingConversation = this.buildIsolatedWorkingConversation(refreshed, task, acceptedUserParts);
      segmentStartIndex = currentMessages(workingConversation).length;
      active.tracker.seedBaseline(currentMessages(workingConversation));

      const hooks: DetachedTaskHooks = {
        save: async (snapshot: Conversation): Promise<void> => {
          workingConversation = snapshot;
          if (context !== null) context.conversation = snapshot;
          latestGeneratedMessages = currentMessages(snapshot).slice(segmentStartIndex);
          if (!task.stopRequested) {
            task.progressText = summarizeStreamingProgress(latestGeneratedMessages);
            task.updatedAt = Date.now();
            this.emit();
          }
          await projectToStoredConversation(false, '');
        },
        activeConversation: (): Conversation => workingConversation as Conversation,
        mutateConversation: (update: (latest: Conversation) => Conversation | null): Promise<Conversation | null> =>
          this.runService.mutateStoredConversation(task.conversationId, update),
        publish: (patch: Partial<ConversationRunSnapshot>): void => {
          if (task.stopRequested) return;
          if (patch.retryStatus !== undefined && patch.retryStatus.trim().length > 0) {
            task.progressText = sanitizeSingleLineProgress(patch.retryStatus);
            task.updatedAt = Date.now();
            this.emit();
          }
        },
        consumeSteer: (): Promise<UIMessage[]> => consumeAndAdvanceSegment(),
        hasPendingSteer: (): boolean => (this.pendingFollowups.get(task.taskId)?.length ?? 0) > 0,
        subscribeSteerSignal: (listener: () => void): (() => void) => {
          active.steerListeners.push(listener);
          return (): void => {
            const idx: number = active.steerListeners.indexOf(listener);
            if (idx >= 0) active.steerListeners.splice(idx, 1);
          };
        },
        onExecutionStageChange: (stage: ToolLoopExecutionStage): void => {
          active.stageKind = stage.kind;
          active.activeToolName = stage.toolName ?? '';
          active.personaStatus?.setStage(stage.kind);
          if (stage.kind === 'executing_tools' && stage.toolName !== undefined && stage.toolName.length > 0) {
            const title: string = humanToolTitle(stage.toolName);
            task.progressText = title === '工具操作' ? '正在处理任务' : sanitizeSingleLineProgress(`正在${title}`);
            task.updatedAt = Date.now();
            this.emit();
          }
        },
        onStepPreempted: (): void => {
          active.draftWithdrawn = true;
          latestGeneratedMessages = workingConversation !== null
            ? currentMessages(workingConversation).slice(segmentStartIndex)
            : [];
          projectToStoredConversation(false, '').catch((): null => null);
        },
      };

      context = new DetachedConversationContext(
        this.runService, task.taskId, workingConversation, seed, active.controller.signal, hooks);

      active.unsubscribeActivity = context.activityStore.subscribe((activity: SandboxActivityUiState | null): void => {
        if (activity === null || task.stopRequested) return;
        const rawTitle: string = activity.title.trim();
        const isReadableTitle: boolean = rawTitle.length > 0 && !/^[a-z0-9_.:/-]+$/i.test(rawTitle);
        if (activity.toolName !== undefined && activity.toolName.trim().length > 0) {
          active.stageKind = 'executing_tools';
          active.personaStatus?.setStage('executing_tools');
          active.activeToolName = activity.toolName.trim();
        }
        task.progressText = sanitizeSingleLineProgress(
          isReadableTitle ? (rawTitle.startsWith('正在') ? rawTitle : `正在${rawTitle}`) : '正在查资料');
        task.updatedAt = Date.now();
        this.emit();
      });

      const deps: ChatTurnDeps = execution.buildTurnDeps(context);
      deps.onUpdate = (messages: UIMessage[]): void => {
        if (active.controller.signal.aborted || task.stopRequested) return;
        latestGeneratedMessages = messages.slice(segmentStartIndex);
        task.progressText = summarizeStreamingProgress(latestGeneratedMessages);
        task.updatedAt = Date.now();
        this.emit();
        const now: number = Date.now();
        if (now - lastStreamWriteAt >= STREAM_WRITE_THROTTLE_MS) {
          lastStreamWriteAt = now;
          projectToStoredConversation(false, '').catch((): null => null);
        }
      };
      deps.onRawFlushSnapshot = (messages: UIMessage[]): void => {
        latestGeneratedMessages = messages.slice(segmentStartIndex);
        const gained = active.tracker.observe(messages);
        if (gained.chars > 0 || gained.bytes > 0) this.reportTaskKeepAlive(active, task.title, true);
      };

      const loop: ToolLoopOptions = await execution.buildToolLoop(context);
      const boundContext: DetachedConversationContext = context;
      if (loop.hasPendingSteer === undefined) {
        loop.hasPendingSteer = (): boolean => boundContext.hasPendingSteer();
      }
      if (loop.subscribeSteerSignal === undefined) {
        loop.subscribeSteerSignal = (onSteer: () => void): (() => void) => boundContext.subscribeSteerSignal(onSteer);
      }
      if (loop.onExecutionStageChange === undefined) {
        loop.onExecutionStageChange = (stage: ToolLoopExecutionStage): void => { boundContext.onExecutionStageChange(stage); };
      }
      if (loop.onStepPreempted === undefined) {
        loop.onStepPreempted = (): void => { boundContext.onStepPreempted(); };
      }
      if (active.controller.signal.aborted || task.stopRequested) throw new Error('任务已取消');

      const host: ChatKernelHost = createChatKernelHost({ onPhase: (): void => {} });
      active.kernel = host;

      const outcome = await host.run(
        workingConversation, deps,
        async (runtimeDeps: ChatTurnDeps): Promise<Conversation> => {
          let currentWorking: Conversation = workingConversation as Conversation;
          currentWorking = await runAgenticToolLoop(currentWorking, runtimeDeps, loop);
          workingConversation = currentWorking;
          if (context !== null) context.conversation = currentWorking;

          while (!active.controller.signal.aborted && !task.stopRequested &&
            !conversationHasPendingTools(currentWorking)) {
            const followups: UIMessage[] = await consumeAndAdvanceSegment();
            if (followups.length === 0) break;
            const nextNodes: MessageNode[] = currentWorking.messageNodes.slice();
            for (const fMsg of followups) nextNodes.push(toMessageNode(fMsg));
            currentWorking = patchConversation(currentWorking, { messageNodes: nextNodes, updateAt: nowIso() });
            workingConversation = currentWorking;
            if (context !== null) context.conversation = currentWorking;
            currentWorking = await runAgenticToolLoop(currentWorking, runtimeDeps, loop);
            workingConversation = currentWorking;
            if (context !== null) context.conversation = currentWorking;
          }
          return currentWorking;
        },
      );

      workingConversation = outcome.conversation;
      latestGeneratedMessages = currentMessages(workingConversation).slice(segmentStartIndex);

      if (active.controller.signal.aborted || task.stopRequested) {
        await this.finalizeStoppedTask(task, latestGeneratedMessages);
        return;
      }

      const finalStored: Conversation | null = await projectToStoredConversation(true, '[已完成]');
      if (active.controller.signal.aborted || task.stopRequested) {
        await this.finalizeStoppedTask(task, latestGeneratedMessages);
        return;
      }
      const finalAssistant: UIMessage = combineTaskGeneratedAssistantMessage(
        task.assistantMessageId, latestGeneratedMessages, '[已完成]', true);
      const latePayloads: PendingFollowupPayload[] = (this.pendingFollowups.get(task.taskId) ?? []).slice();
      this.pendingFollowups.delete(task.taskId);
      const lateRequestIds: Set<string> = new Set<string>(
        latePayloads.map((payload: PendingFollowupPayload): string => payload.requestId));

      task.status = 'completed';
      if (finalStored !== null) recordSpecialistBotReply(finalStored, task.assistantMessageId);
      const unconsumed: LocalTaskInputRecord[] = this.inputs.filter(
        (input: LocalTaskInputRecord): boolean => input.taskId === task.taskId &&
          input.kind === 'followup' && input.state === 'received' && !lateRequestIds.has(input.requestId));
      if (unconsumed.length > 0) {
        await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation => {
          let next: Conversation = latest;
          for (const input of unconsumed) {
            next = updateFollowupReceiptById(next, input.messageId, 'not_applied', input.requestId, task.taskId);
          }
          return next;
        });
        for (const input of unconsumed) {
          input.state = 'cancelled';
          input.updatedAt = Date.now();
        }
      }
      task.resultText = stripAssistantBubbleSplitMarkers(toText(finalAssistant)).trim();
      task.progressText = sanitizeSingleLineProgress(
        task.resultText.length > 0 ? `已完成：${task.resultText}` : '已完成');
      task.updatedAt = Date.now();
      await this.persistState();
      this.emit();

      // 终态边界自动续答：若在最终收尾落盘期间有新插话落入，自动发起一次续答，绝不丢用户输入。
      if (latePayloads.length > 0 && !task.stopRequested && !active.controller.signal.aborted) {
        const lastLate: PendingFollowupPayload = latePayloads[latePayloads.length - 1];
        const mergedParts: UIMessagePart[] = [];
        const mergedTexts: string[] = [];
        for (const payload of latePayloads) {
          for (const p of payload.parts) mergedParts.push(p);
          if (payload.text.trim().length > 0) mergedTexts.push(payload.text.trim());
          const rec: LocalTaskInputRecord | undefined = this.inputs.find(
            (item: LocalTaskInputRecord): boolean => item.requestId === payload.requestId);
          if (rec !== undefined) {
            rec.state = 'consumed';
            rec.updatedAt = Date.now();
            await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation =>
              updateFollowupReceiptById(latest, rec.messageId, 'applied', rec.requestId, task.taskId),
            ).catch((): null => null);
          }
        }
        await this.submitQuestion(
          task.conversationId,
          mergedParts,
          mergedTexts.join('\n'),
          null,
          {
            userNodeId: lastLate.userNodeId,
            userMessageId: lastLate.userMessageId,
            insertAfterNodeId: lastLate.anchorNodeId || lastLate.userNodeId,
          },
        );
      }

      if (finalStored !== null && context !== null &&
        this.activeAndQueuedTasksForConversation(task.conversationId).length === 0) {
        execution.completeAuxiliary(context, finalStored, '');
      }
    } catch (error) {
      if (active.controller.signal.aborted || task.stopRequested) {
        await this.finalizeStoppedTask(task, latestGeneratedMessages);
        return;
      }
      const errMsg: string = error instanceof Error ? error.message : String(error);
      const now: number = Date.now();
      task.status = 'failed';
      task.progressText = sanitizeSingleLineProgress(`执行失败：${errMsg}`);
      task.updatedAt = now;
      const failedFollowups: LocalTaskInputRecord[] = [];
      for (const inp of this.inputs) {
        if (inp.taskId === task.taskId && inp.state === 'received') {
          inp.state = 'cancelled';
          inp.updatedAt = now;
          if (inp.kind === 'followup') failedFollowups.push(inp);
        }
      }
      this.pendingFollowups.delete(task.taskId);
      await projectToStoredConversation(true, `[执行失败：${errMsg}]`).catch((): null => null);
      if (failedFollowups.length > 0) {
        await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation => {
          let nextConv: Conversation = latest;
          for (const f of failedFollowups) {
            nextConv = updateFollowupReceiptById(nextConv, f.messageId, 'not_applied', f.requestId, task.taskId);
          }
          return nextConv;
        }).catch((): null => null);
      }
      await this.persistState();
      this.emit();
    } finally {
      context?.sealSubAgentBatch?.();
    }
  }

  private async finalizeStoppedTask(task: LocalTaskRecord, generatedMessages: UIMessage[]): Promise<void> {
    const now: number = Date.now();
    task.status = 'cancelled';
    task.stopRequested = true;
    task.progressText = '已停止';
    task.updatedAt = now;

    const cancelledFollowups: LocalTaskInputRecord[] = [];
    for (const inp of this.inputs) {
      if (inp.taskId === task.taskId && inp.state === 'received') {
        inp.state = 'cancelled';
        inp.updatedAt = now;
        if (inp.kind === 'followup') cancelledFollowups.push(inp);
      }
    }

    const partialMsg: UIMessage = combineTaskGeneratedAssistantMessage(
      task.assistantMessageId, generatedMessages, '[任务已停止]', true);
    task.resultText = stripAssistantBubbleSplitMarkers(toText(partialMsg)).trim();

    await this.runService.mutateStoredConversation(task.conversationId, (latest: Conversation): Conversation => {
      let nextConv: Conversation = replaceNodeMessageById(latest, task.assistantNodeId, partialMsg);
      nextConv = applyStopGeneration(nextConv, nowIso(), task.assistantNodeId) ?? nextConv;
      for (const f of cancelledFollowups) {
        nextConv = updateFollowupReceiptById(nextConv, f.messageId, 'not_applied', f.requestId, task.taskId);
      }
      return nextConv;
    }).catch((): null => null);

    await this.persistState();
    this.emit();
  }
}
