import { hilog } from '@kit.PerformanceAnalysisKit';
import type { AbortSignalLike } from '@amber/deepread-domain';
import { conversationHasPendingOrUnexecutedTools, currentMessages, makeChatModel, makeTextGenerationParams,
  makeUserMessage, memoryWorkerModelReferences, patchConversation, recapEligible, runAutoTitle, runMemoryExtraction,
  buildLocalSuggestionContext, runContextAwareSuggestions, toChatModel, toText, readMemoryCitationIds,
  FAST_INTERJECTION_MAX_TOKENS, PERSONA_STATUS_MAX_TOKENS, PERSONA_STATUS_TEMPERATURE,
  PERSONA_STATUS_STREAM_MAX_CHARS, buildPersonaStatusPrompt, PersonaStatusRequest, makeUIMessage,
  IMMEDIATE_ACK_MAX_TOKENS, IMMEDIATE_ACK_TEMPERATURE, IMMEDIATE_ACK_TIMEOUT_MS,
  IMMEDIATE_ACK_STREAM_MAX_CHARS, IMMEDIATE_ACK_CONTRACT, buildImmediateAckPrompt, ImmediateAckRequest,
  stripAssistantBubbleSplitMarkers } from '@amber/chat-domain';
import type { AutoTitleDeps, BuiltSuggestionContext, ChatModel, ContextAwareSuggestionDeps, Conversation, ConversationStore, MemoryExtractionDeps,
  MemoryWorkerModelResolution, MessageChunk, OpenAIChatApi, ReasoningLevel, TextGenerationParams, UIMessage, UIMessagePart } from '@amber/chat-domain';
import type { ChatProviderChoice, TaskPrompts } from '../di/ChatRuntimeContracts.ets';
import type { DetachedConversationContext, PreparedConversationSeed } from './ConversationRunService.ets';
import { EntryAbortController } from './EntryAbortController.ets';
import { systemLanguage } from './AgentRuntimePrefs.ets';
import { beginConversationRun } from './ConversationRunGuard.ets';
import { recordSpecialistBotReply } from './SpecialistBotRuntime.ets';

import type { MemoryReadRepository, ProviderSetting, TaskModelReference } from '@amber/chat-domain';
import type { MemoryExtractionStoreOps } from './MemoryStore.ets';

export interface ConversationAuxiliaryPorts {
  loadTaskPrompts: () => Promise<TaskPrompts>;
  readTitleReference: () => Promise<TaskModelReference>;
  readSuggestionReference: () => Promise<TaskModelReference>;
  readCompressReference: () => Promise<TaskModelReference>;
  resolveTaskChoice: (reference: TaskModelReference, fallback: ChatProviderChoice) => Promise<ChatProviderChoice | null>;
  resolveTaskChoiceChain: (references: TaskModelReference[], fallback: ChatProviderChoice) => Promise<ChatProviderChoice | null>;
  referenceForChoice: (choice: ChatProviderChoice) => TaskModelReference;
  prepareProviderApi: (provider: ProviderSetting, headers: Record<string, string>) => Promise<OpenAIChatApi>;
  extractionStore: MemoryExtractionStoreOps;
  memoryRepository: MemoryReadRepository;
  canCommitExtraction: (snapshot: Conversation) => Promise<boolean>;
  requestRecap: (conversationId: string) => Promise<string>;
  notifyGenerationDone: (title: string, text: string) => void;
}

const HILOG_DOMAIN: number = 0x0000;
const HILOG_TAG: string = 'AmberChat';
interface TitlePatch { title: string; }
interface ErrorPatch { errorMsg: string; }

// The domain returns a candidate. Only the session mutation persists auxiliary fields.
const auxiliaryCandidateStore: ConversationStore = {
  save: (_candidate: Conversation): Promise<void> => Promise.resolve(),
};
const sameConversationTail = (left: Conversation, right: Conversation): boolean =>
  JSON.stringify(currentMessages(left)) === JSON.stringify(currentMessages(right));
const chunkText = (chunk: MessageChunk): string => {
  const message = chunk.choices.length > 0 ? chunk.choices[0].message : null;
  return message === null ? '' : toText(message);
};
const generateAuxiliaryText = async (
  ports: ConversationAuxiliaryPorts, choice: ChatProviderChoice, prompt: string, reasoningLevel: ReasoningLevel = 'auto',
): Promise<string> => {
  const headers: Record<string, string> = {};
  for (const header of choice.model.customHeaders) {
    const name: string = header.name.trim();
    if (name.length > 0) headers[name] = header.value.trim();
  }
  const api: OpenAIChatApi = await ports.prepareProviderApi(choice.provider, headers);
  return chunkText(await api.generateText([makeUserMessage(prompt)], makeTextGenerationParams({
    model: toChatModel(choice.model), reasoningLevel, customBody: choice.model.customBodies,
  })));
};

const streamChunkText = (chunk: MessageChunk): string => {
  if (chunk.choices.length === 0) return '';
  const first = chunk.choices[0];
  if (first.delta !== null) return toText(first.delta);
  if (first.message !== null) return toText(first.message);
  return '';
};
export const createPersonaStatusRequest = (
  seed: PreparedConversationSeed, ports: ConversationAuxiliaryPorts, onChange: () => void,
): PersonaStatusRequest => new PersonaStatusRequest(
  (): EntryAbortController => new EntryAbortController(),
  async (prompt: string, signal: AbortSignalLike): Promise<string> => {
    const references: TaskModelReference[] = [await ports.readTitleReference(), await ports.readSuggestionReference()];
    if (signal.aborted) return '';
    const choice: ChatProviderChoice | null = await ports.resolveTaskChoiceChain(references, seed.runtime.resolvedChoice);
    if (choice === null || signal.aborted) return '';
    const headers: Record<string, string> = {};
    for (const header of choice.model.customHeaders) {
      const name: string = header.name.trim();
      if (name.length > 0) headers[name] = header.value.trim();
    }
    const api: OpenAIChatApi = await ports.prepareProviderApi(choice.provider, headers);
    if (signal.aborted) return '';
    const baseModel: ChatModel = toChatModel(choice.model);
    const toolFreeModel: ChatModel = makeChatModel({
      modelId: baseModel.modelId,
      displayName: baseModel.displayName,
      abilities: baseModel.abilities,
      inputModalities: baseModel.inputModalities,
      outputModalities: baseModel.outputModalities,
      tools: [],
    });
    const params: TextGenerationParams = makeTextGenerationParams({
      model: toolFreeModel,
      temperature: PERSONA_STATUS_TEMPERATURE,
      maxTokens: PERSONA_STATUS_MAX_TOKENS,
      tools: [],
      reasoningLevel: 'off',
    });
    const streamController: EntryAbortController = new EntryAbortController();
    const onOuterAbort = (): void => { streamController.abort(); };
    signal.addEventListener?.('abort', onOuterAbort);
    let collected: string = '';
    let firstSegment: string = '';
    let earlyStopped: boolean = false;
    try {
      await api.streamText([makeUserMessage(prompt)], params, (chunk: MessageChunk): void => {
        if (earlyStopped || streamController.signal.aborted) return;
        const piece: string = streamChunkText(chunk);
        if (piece.length === 0) return;
        collected += piece;
        const trimmedStart: string = collected.replace(/^[\r\n]+/, '');
        if (trimmedStart.length === 0) return;
        const nlIndex: number = trimmedStart.search(/[\r\n]/);
        if (nlIndex >= 0) {
          firstSegment = trimmedStart.slice(0, nlIndex);
          earlyStopped = true;
          streamController.abort();
          return;
        }
        if (trimmedStart.length > PERSONA_STATUS_STREAM_MAX_CHARS) {
          firstSegment = trimmedStart;
          earlyStopped = true;
          streamController.abort();
        }
      }, { signal: streamController.signal });
    } catch (error) {
      if (!earlyStopped) throw error as Error;
    } finally {
      signal.removeEventListener?.('abort', onOuterAbort);
    }
    if (signal.aborted) return '';
    return earlyStopped ? firstSegment : collected;
  },
  onChange,
);

export const refreshPersonaStatus = (
  status: PersonaStatusRequest | null, seed: PreparedConversationSeed,
  recent: UIMessage[], parts: UIMessagePart[], interjection: boolean,
): void => {
  if (status === null) return;
  const latest: string = toText(makeUIMessage('user', parts)).trim();
  const soul = seed.agentSoulPersona;
  const assistant = seed.runtime.assistant;
  const name: string = soul !== undefined && !soul.isDefault ? soul.displayName : assistant.name;
  const persona: string = soul !== undefined && !soul.isDefault
    ? `${soul.soulMarkdown}\n${assistant.systemPrompt}` : assistant.systemPrompt;
  status.refresh(buildPersonaStatusPrompt(name, persona, recent, latest, interjection), interjection);
};

export const createImmediateAckRequest = (
  seed: PreparedConversationSeed, ports: ConversationAuxiliaryPorts, onChange: () => void,
): ImmediateAckRequest => new ImmediateAckRequest(
  (): EntryAbortController => new EntryAbortController(),
  async (prompt: string, signal: AbortSignalLike): Promise<string> => {
    const references: TaskModelReference[] = [await ports.readTitleReference(), await ports.readSuggestionReference()];
    if (signal.aborted) return '';
    const choice: ChatProviderChoice | null = await ports.resolveTaskChoiceChain(references, seed.runtime.resolvedChoice);
    if (choice === null || signal.aborted) return '';
    const headers: Record<string, string> = {};
    for (const header of choice.model.customHeaders) {
      const name: string = header.name.trim();
      if (name.length > 0) headers[name] = header.value.trim();
    }
    const api: OpenAIChatApi = await ports.prepareProviderApi(choice.provider, headers);
    if (signal.aborted) return '';
    const baseModel: ChatModel = toChatModel(choice.model);
    const toolFreeModel: ChatModel = makeChatModel({
      modelId: baseModel.modelId,
      displayName: baseModel.displayName,
      abilities: baseModel.abilities,
      inputModalities: baseModel.inputModalities,
      outputModalities: baseModel.outputModalities,
      tools: [],
    });
    const params: TextGenerationParams = makeTextGenerationParams({
      model: toolFreeModel,
      temperature: IMMEDIATE_ACK_TEMPERATURE,
      maxTokens: IMMEDIATE_ACK_MAX_TOKENS,
      tools: [],
      reasoningLevel: 'off',
    });
    const streamController: EntryAbortController = new EntryAbortController();
    const onOuterAbort = (): void => { streamController.abort(); };
    signal.addEventListener?.('abort', onOuterAbort);
    let collected: string = '';
    let firstSegment: string = '';
    let earlyStopped: boolean = false;
    try {
      await api.streamText([makeUserMessage(prompt)], params, (chunk: MessageChunk): void => {
        if (earlyStopped || streamController.signal.aborted) return;
        const piece: string = streamChunkText(chunk);
        if (piece.length === 0) return;
        collected += piece;
        const trimmedStart: string = collected.replace(/^[\r\n]+/, '');
        if (trimmedStart.length === 0) return;
        const nlIndex: number = trimmedStart.search(/[\r\n]/);
        if (nlIndex >= 0) {
          firstSegment = trimmedStart.slice(0, nlIndex);
          earlyStopped = true;
          streamController.abort();
          return;
        }
        if (trimmedStart.length > IMMEDIATE_ACK_STREAM_MAX_CHARS) {
          firstSegment = trimmedStart;
          earlyStopped = true;
          streamController.abort();
        }
      }, { signal: streamController.signal });
    } catch (error) {
      if (!earlyStopped) throw error as Error;
    } finally {
      signal.removeEventListener?.('abort', onOuterAbort);
    }
    if (signal.aborted) return '';
    return earlyStopped ? firstSegment : collected;
  },
  onChange,
  IMMEDIATE_ACK_TIMEOUT_MS,
);

export const refreshImmediateAck = (
  ack: ImmediateAckRequest | null, seed: PreparedConversationSeed,
  recent: UIMessage[], parts: UIMessagePart[], interjection: boolean,
  enabledCapabilityDomains: ReadonlyArray<string> = [],
): void => {
  if (ack === null) return;
  const latest: string = toText(makeUIMessage('user', parts)).trim();
  const soul = seed.agentSoulPersona;
  const bot = seed.specialistBot;
  const assistant = seed.runtime.assistant;
  const name: string = bot !== undefined && bot !== null && bot.name.trim().length > 0
    ? bot.name.trim()
    : (soul !== undefined && !soul.isDefault ? soul.displayName : assistant.name);
  const persona: string = bot !== undefined && bot !== null && bot.instructions.trim().length > 0
    ? bot.instructions.trim()
    : (soul !== undefined && !soul.isDefault
      ? `${soul.soulMarkdown}\n${assistant.systemPrompt}` : assistant.systemPrompt);
  ack.refresh(
    buildImmediateAckPrompt(
      IMMEDIATE_ACK_CONTRACT, name, persona, recent, latest, enabledCapabilityDomains, interjection,
    ),
    interjection,
  );
};

export const classifyLiveInterjectionText = async (
  conversation: Conversation | null,
  prompt: string,
  timeoutMs: number,
  ports: ConversationAuxiliaryPorts,
  resolveFallbackChoice: (assistantId?: string) => Promise<ChatProviderChoice | null>,
  externalSignal?: AbortSignalLike,
): Promise<string> => {
  const fallback: ChatProviderChoice | null = await resolveFallbackChoice(conversation?.assistantId);
  if (fallback === null) throw new Error('no model for live interjection');
  let choice: ChatProviderChoice = fallback;
  try {
    const suggestionRef = await ports.readSuggestionReference();
    const resolved: ChatProviderChoice | null = await ports.resolveTaskChoice(suggestionRef, fallback);
    if (resolved !== null) choice = resolved;
  } catch (_e) {
    // 辅助槽位不可用时回退当前对话模型
  }
  const headers: Record<string, string> = {};
  for (const header of choice.model.customHeaders) {
    const name: string = header.name.trim();
    if (name.length > 0) headers[name] = header.value.trim();
  }
  const controller: EntryAbortController = new EntryAbortController();
  const onExternalAbort = (): void => { controller.abort(); };
  if (externalSignal !== undefined) {
    if (externalSignal.aborted) controller.abort();
    else externalSignal.addEventListener?.('abort', onExternalAbort);
  }
  const timer: number = setTimeout((): void => { controller.abort(); }, Math.max(100, timeoutMs));
  try {
    const api: OpenAIChatApi = await ports.prepareProviderApi(choice.provider, headers);
    const chunk: MessageChunk = await api.generateText(
      [makeUserMessage(prompt)],
      makeTextGenerationParams({
        model: toChatModel(choice.model),
        maxTokens: FAST_INTERJECTION_MAX_TOKENS,
        reasoningLevel: 'off',
        customBody: choice.model.customBodies,
      }),
      { signal: controller.signal },
    );
    return chunkText(chunk);
  } finally {
    clearTimeout(timer);
    externalSignal?.removeEventListener?.('abort', onExternalAbort);
  }
};

const maybeAutoTitle = async (ctx: DetachedConversationContext, snapshot: Conversation, ports: ConversationAuxiliaryPorts): Promise<void> => {
  if (snapshot.title.trim().length > 0) return;
  let releaseRun: () => void;
  try { releaseRun = beginConversationRun(snapshot.id); } catch { return; }
  try {
    const prompts: TaskPrompts = await ports.loadTaskPrompts();
    const deps: AutoTitleDeps = {
      generateText: async (prompt: string): Promise<string> => {
        const reference = await ports.readTitleReference();
        const choice: ChatProviderChoice | null = await ports.resolveTaskChoice(
          reference, ctx.seed.runtime.resolvedChoice);
        if (choice === null) throw new Error('no title model');
        return generateAuxiliaryText(ports, choice, prompt, 'off');
      },
      store: auxiliaryCandidateStore, locale: '简体中文', template: prompts.titlePrompt,
    };
    const titled: Conversation = await runAutoTitle(snapshot, deps);
    await ctx.mutateConversation((latest: Conversation): Conversation | null => {
      if (latest.title !== snapshot.title || !sameConversationTail(snapshot, latest)) return null;
      const patch: TitlePatch = { title: titled.title };
      return patchConversation(latest, patch);
    });
  } catch (error) {
    const patch: ErrorPatch = { errorMsg: `自动命名失败:${(error as Error).message}` };
    ctx.publish(patch);
  } finally { releaseRun(); }
};

const maybeSuggestions = async (ctx: DetachedConversationContext, snapshot: Conversation, ports: ConversationAuxiliaryPorts): Promise<void> => {
  const suggestionCtx: BuiltSuggestionContext | null = buildLocalSuggestionContext(currentMessages(snapshot));
  if (suggestionCtx === null) return;
  const suggestionEpoch: number = ctx.beginSuggestions();
  if (suggestionEpoch < 0) return;
  let releaseRun: () => void;
  try { releaseRun = beginConversationRun(snapshot.id); } catch { return; }
  try {
    const prompts: TaskPrompts = await ports.loadTaskPrompts();
    const deps: ContextAwareSuggestionDeps = {
      generateText: async (prompt: string): Promise<string> => {
        const reference = await ports.readSuggestionReference();
        const choice: ChatProviderChoice | null = await ports.resolveTaskChoice(
          reference, ctx.seed.runtime.resolvedChoice);
        if (choice === null) throw new Error('no suggestion model');
        return generateAuxiliaryText(ports, choice, prompt, 'off');
      },
      locale: '简体中文', template: prompts.suggestionPrompt,
    };
    const suggestions: string[] = await runContextAwareSuggestions(suggestionCtx, deps);
    // 独立任务的运行副本和时间线节点 ID 不同，以持久时间线判断本次回复是否仍在尾部。
    await ctx.mutateConversation((latest: Conversation): Conversation | null => {
      if (sameConversationTail(snapshot, latest)) ctx.publishSuggestions(suggestionEpoch, suggestions);
      return null;
    });
  } catch (error) {
    hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'suggestion failed: %{public}s', (error as Error).message);
  } finally { releaseRun(); }
};

const maybeMemoryExtraction = (ctx: DetachedConversationContext, finalized: Conversation, ports: ConversationAuxiliaryPorts): void => {
  if (conversationHasPendingOrUnexecutedTools(finalized)) return;
  const ops = ports.extractionStore;
  let choicePromise: Promise<ChatProviderChoice | null> | null = null;
  const resolveExtractionChoice = (): Promise<ChatProviderChoice | null> => {
    if (choicePromise === null) {
      choicePromise = (async (): Promise<ChatProviderChoice | null> => {
        const compressReference = await ports.readCompressReference();
        const fallback: ChatProviderChoice = ctx.seed.runtime.resolvedChoice;
        return ports.resolveTaskChoiceChain(memoryWorkerModelReferences(
          ctx.seed.agentRuntime.memoryWorker, compressReference, ports.referenceForChoice(fallback)), fallback);
      })();
    }
    return choicePromise;
  };
  const deps: MemoryExtractionDeps = {
    worker: ctx.seed.agentRuntime.memoryWorker, locale: systemLanguage(),
    resolveWorkerModel: async (): Promise<MemoryWorkerModelResolution> => {
      const choice: ChatProviderChoice | null = await resolveExtractionChoice();
      return choice === null ? { kind: 'no_model' } : { kind: 'ok', modelId: choice.model.modelId };
    },
    generateText: async (prompt: string): Promise<string> => {
      const choice: ChatProviderChoice | null = await resolveExtractionChoice();
      if (choice === null) throw new Error('no model');
      return generateAuxiliaryText(ports, choice, prompt);
    },
    getAllActiveRecords: ops.getAllActiveRecords, addCandidates: ops.addCandidates,
    addCandidate: ops.addCandidate, addMemory: ops.addMemory, addEvent: ops.addEvent,
    tryStartExtraction: ops.tryStartExtraction,
    canApply: (): Promise<boolean> => ports.canCommitExtraction(finalized),
    applyActions: (actions, now) => ops.applyActions(actions, now, async (): Promise<void> => {
      if (!await ports.canCommitExtraction(finalized)) throw new Error('提炼来源或自动记忆设置已改变，结果未写入');
    }),
  };
  runMemoryExtraction(finalized, deps).catch((error: Error): void => {
    hilog.error(HILOG_DOMAIN, HILOG_TAG, 'memory extraction failed: %{public}s', error.message);
  });
};

export const completeConversationAuxiliary = (
  ctx: DetachedConversationContext, finalized: Conversation, manualToolCallId: string, ports: ConversationAuxiliaryPorts,
): void => {
  const reinforce = ports.memoryRepository.reinforceMemories;
  if (reinforce !== undefined && ctx.recalledMemoryIds.length > 0) {
    for (const message of currentMessages(finalized)) {
      const ids: number[] = readMemoryCitationIds(message, ctx.runId, ctx.recalledMemoryIds);
      if (ids.length === 0) continue;
      reinforce(ids, message.id).catch((error: Error): void => {
        hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'memory reinforcement failed: %{public}s', error.message);
      });
    }
  }
  if (manualToolCallId.length === 0) {
    maybeAutoTitle(ctx, finalized, ports);
    maybeSuggestions(ctx, finalized, ports);
    maybeMemoryExtraction(ctx, finalized, ports);
  }
  if (recapEligible(finalized) && !conversationHasPendingOrUnexecutedTools(finalized)) {
    ports.requestRecap(finalized.id).then((error: string): void => {
      if (error.length > 0) hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'conversation recap failed: %{public}s', error);
    }).catch((error: Error): void => {
      hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'conversation recap failed: %{public}s', error.message);
    });
  }
  const messages: UIMessage[] = currentMessages(finalized);
  const last: UIMessage | null = messages.length > 0 ? messages[messages.length - 1] : null;
  recordSpecialistBotReply(finalized);
  if (!ctx.seed.enableGenerationNotification || !(AppStorage.get<boolean>('appBackgrounded') ?? false)) return;
  const rawLast: string = last === null ? '' : toText(last);
  const cleanLast: string = last !== null && last.role === 'assistant'
    ? stripAssistantBubbleSplitMarkers(rawLast) : rawLast;
  const text: string = cleanLast.slice(0, 50).trim();
  ports.notifyGenerationDone(ctx.seed.runtime.assistant.name, text);
};
