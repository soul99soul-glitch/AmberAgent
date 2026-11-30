// SpecialistBotRuntime — 鸿蒙 entry 侧专职 Bot 原子持久化、主会话锚点与跨 Bot 协作派发层
// 严格遵循 ArkTS V1 规范：全局变更递增 AppStorage('specialistBotsEpoch') 驱动 UI 订阅刷新。

import { fileIo } from '@kit.CoreFileKit';
import type { Context } from '@kit.AbilityKit';
import type {
  AgentSoulState,
  Assistant,
  BotCollaborationCoordinatorDeps,
  BotRelayCompletion,
  Conversation,
  ConversationRepository,
  KeyValueStore,
  SpecialistBot,
  SpecialistBotPersistencePort,
  UIMessage,
  UIMessagePart,
} from '@amber/chat-domain';
import {
  AGENT_SOUL_STORAGE_KEY,
  BotCollaborationCoordinator,
  PerTargetBotMessageDispatcher,
  SpecialistBotStore,
  defaultAgentSoulState,
  currentMessages,
  extractProactiveRunReplyText,
  isLocalProactiveResult,
  makeConversation,
  parseAgentSoulState,
  seedConversationWithPresets,
  stripAssistantBubbleSplitMarkers,
  toText,
} from '@amber/chat-domain';
import { KeyedAsyncMutex, writeTextFileAtomic } from './AtomicJsonFile.ets';
import type { ConversationRunService } from './ConversationRunService.ets';
import type { ConversationTaskRunner, LocalTaskRecord } from './ConversationTaskRunner.ets';

export const APP_STORAGE_SPECIALIST_BOTS_EPOCH: string = 'specialistBotsEpoch';
export const APP_STORAGE_MAIN_CONVERSATION_ID: string = 'personalAgentMainConversationId';
export const MAIN_CONVERSATION_KV_KEY: string = 'personal_agent_main_conversation_id_v1';

const SPECIALIST_BOTS_SUBDIR: string = 'specialist_bots';
const SPECIALIST_BOTS_FILE: string = 'specialist_bots.json';

const specialistBotsFilePath = (): string => {
  const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
  if (ctx === undefined || typeof ctx.filesDir !== 'string' || ctx.filesDir.length === 0) {
    return '';
  }
  return `${ctx.filesDir}/${SPECIALIST_BOTS_SUBDIR}/${SPECIALIST_BOTS_FILE}`;
};

const createEntrySpecialistBotPersistence = (): SpecialistBotPersistencePort => ({
  read: async (): Promise<string | null> => {
    const path: string = specialistBotsFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法读取专职 Bot');
    try {
      const exists: boolean = await fileIo.access(path);
      if (!exists) return null;
      return await fileIo.readText(path);
    } catch {
      throw new Error('无法读取专职 Bot 数据，已保留原文件');
    }
  },
  writeAtomic: async (raw: string): Promise<void> => {
    const path: string = specialistBotsFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法保存专职 Bot');
    await writeTextFileAtomic(path, raw);
  },
});

const bumpSpecialistBotsEpoch = (): void => {
  const cur: number = AppStorage.get<number>(APP_STORAGE_SPECIALIST_BOTS_EPOCH) ?? 0;
  AppStorage.setOrCreate<number>(APP_STORAGE_SPECIALIST_BOTS_EPOCH, cur + 1);
};

let cachedBotStore: SpecialistBotStore | null = null;
let cachedMainConversationId: string = '';
let cachedMainSoulState: AgentSoulState = defaultAgentSoulState();

export const getSpecialistBotStore = (): SpecialistBotStore => {
  if (cachedBotStore === null) {
    cachedBotStore = new SpecialistBotStore({
      persistence: createEntrySpecialistBotPersistence(),
      onChange: (): void => {
        bumpSpecialistBotsEpoch();
      },
    });
  }
  return cachedBotStore;
};

export const hydrateSpecialistBotStore = (): Promise<SpecialistBot[]> =>
  getSpecialistBotStore().ensureLoaded();

export const getMainConversationIdSync = (): string => {
  if (cachedMainConversationId.length > 0) return cachedMainConversationId;
  const fromStorage: string | undefined = AppStorage.get<string>(APP_STORAGE_MAIN_CONVERSATION_ID);
  if (typeof fromStorage === 'string' && fromStorage.trim().length > 0) {
    cachedMainConversationId = fromStorage.trim();
    return cachedMainConversationId;
  }
  return '';
};

export const hydrateMainConversationId = async (kv: KeyValueStore): Promise<string> => {
  const existing: string = getMainConversationIdSync();
  if (existing.length > 0) return existing;
  try {
    const raw: string | null = await kv.get(MAIN_CONVERSATION_KV_KEY);
    const current: string = getMainConversationIdSync();
    if (current.length > 0) return current;
    if (raw !== null && raw.trim().length > 0) {
      cachedMainConversationId = raw.trim();
      AppStorage.setOrCreate<string>(APP_STORAGE_MAIN_CONVERSATION_ID, cachedMainConversationId);
      return cachedMainConversationId;
    }
  } catch {
    // Fallback to empty until first main conversation opens
  }
  return '';
};

export const setMainConversationId = async (kv: KeyValueStore, conversationId: string): Promise<void> => {
  const clean: string = conversationId.trim();
  if (clean.length === 0) return;
  await getSpecialistBotStore().ensureLoaded();
  if (getSpecialistBotStore().findByConversationId(clean) !== null) return;
  await hydrateMainConversationId(kv);
  if (getMainConversationIdSync().length > 0) return;
  cachedMainConversationId = clean;
  AppStorage.setOrCreate<string>(APP_STORAGE_MAIN_CONVERSATION_ID, clean);
  await kv.put(MAIN_CONVERSATION_KV_KEY, clean).catch((): void => {});
};

export const syncCachedMainSoulState = async (kv: KeyValueStore): Promise<AgentSoulState> => {
  try {
    const raw: string | null = await kv.get(AGENT_SOUL_STORAGE_KEY);
    cachedMainSoulState = parseAgentSoulState(raw);
  } catch {
    // Keep previous cached state
  }
  return cachedMainSoulState;
};

export const getCachedMainSoulState = (): AgentSoulState => {
  const displayName: string | undefined = AppStorage.get<string>('agentSoulDisplayName');
  const tagline: string | undefined = AppStorage.get<string>('agentSoulTagline');
  if (typeof displayName === 'string' && displayName.trim().length > 0) {
    const next: AgentSoulState = parseAgentSoulState(JSON.stringify(cachedMainSoulState));
    next.displayName = displayName.trim();
    next.tagline = typeof tagline === 'string' ? tagline : cachedMainSoulState.tagline;
    next.isDefault = AppStorage.get<boolean>('agentSoulIsDefault') ?? cachedMainSoulState.isDefault;
    return next;
  }
  return cachedMainSoulState;
};

export interface EntryBotCollaborationPorts {
  kv: KeyValueStore;
  repository: ConversationRepository;
  getAssistants: () => Promise<Assistant[]>;
  getRunService: () => ConversationRunService;
  getTaskRunner: () => ConversationTaskRunner;
}

let cachedCoordinator: BotCollaborationCoordinator | null = null;
const targetConversationWrites: KeyedAsyncMutex = new KeyedAsyncMutex();

export const ensureBotTargetConversation = async (
  conversationId: string,
  repository: ConversationRepository,
  getAssistants: () => Promise<Assistant[]>,
): Promise<Conversation> => targetConversationWrites.withLock(conversationId, async (): Promise<Conversation> => {
  const store: SpecialistBotStore = getSpecialistBotStore();
  await store.ensureLoaded();
  if (conversationId !== getMainConversationIdSync() && store.findByConversationId(conversationId) === null) {
    throw new Error('目标专职 Bot 已不存在');
  }
  const existing: Conversation | null = await repository.getById(conversationId);
  if (existing !== null) return existing;
  const assistants: Assistant[] = await getAssistants();
  const bot: SpecialistBot | null = store.findByConversationId(conversationId);
  if (conversationId !== getMainConversationIdSync() && bot === null) {
    throw new Error('目标专职 Bot 已不存在');
  }
  const title: string = bot !== null ? bot.name : '主对话';
  const picked: Assistant | undefined = assistants.length > 0 ? assistants[0] : undefined;
  const fresh: Conversation = makeConversation(conversationId, [], {
    assistantId: picked !== undefined ? picked.id : '',
    title,
  });
  const seeded: Conversation = picked !== undefined ? seedConversationWithPresets(fresh, picked) : fresh;
  await repository.save(seeded);
  return seeded;
});

export const recordSpecialistBotReply = (
  conversation: Conversation, assistantMessageId?: string,
): void => {
  const store: SpecialistBotStore = getSpecialistBotStore();
  if (store.findByConversationId(conversation.id) === null) return;
  const messages: UIMessage[] = currentMessages(conversation);
  const reply: UIMessage | undefined = assistantMessageId === undefined
    ? messages.filter((message: UIMessage): boolean => !isLocalProactiveResult(message)).pop()
    : messages.find((message: UIMessage): boolean => message.id === assistantMessageId);
  if (reply === undefined || reply.role !== 'assistant') return;
  const preview: string = stripAssistantBubbleSplitMarkers(toText(reply)).trim();
  if (preview.length === 0) return;
  const createdAt: number = Date.parse(reply.createdAt);
  store.recordIncomingReply({
    conversationId: conversation.id,
    messageId: reply.id,
    preview,
    timestampMs: Number.isFinite(createdAt) ? createdAt : Date.now(),
  }).catch((): void => {});
};

export const getEntryBotCollaborationCoordinator = (
  ports: EntryBotCollaborationPorts,
): BotCollaborationCoordinator => {
  if (cachedCoordinator !== null) return cachedCoordinator;
  const store: SpecialistBotStore = getSpecialistBotStore();
  const dispatcher: PerTargetBotMessageDispatcher = new PerTargetBotMessageDispatcher(
    async (targetConversationId: string, content: UIMessagePart[]): Promise<BotRelayCompletion> => {
      const targetConv: Conversation = await ensureBotTargetConversation(
        targetConversationId, ports.repository, ports.getAssistants);
      let rawText: string = '';
      for (const p of content) {
        if (p.type === 'text' && p.text.trim().length > 0) {
          rawText = p.text.trim();
          break;
        }
      }
      const runner: ConversationTaskRunner = ports.getTaskRunner();
      const task: LocalTaskRecord = await runner.submitQuestion(
        targetConversationId,
        content,
        rawText,
        targetConv,
      );
      await runner.waitForTask(task.taskId);
      if (task.status !== 'completed') return { replyText: null, assistantMessageId: null };
      const updatedConv: Conversation | null = await ports.repository.getById(targetConversationId);
      const replyText: string | null = extractProactiveRunReplyText(updatedConv, task.assistantMessageId);
      return {
        replyText,
        assistantMessageId: task.assistantMessageId,
      };
    },
    (conversationId: string): boolean => {
      const runService: ConversationRunService = ports.getRunService();
      if (runService.isBusy(conversationId)) return true;
      return ports.getTaskRunner().activeAndQueuedTasksForConversation(conversationId).length > 0;
    },
  );
  const deps: BotCollaborationCoordinatorDeps = {
    specialistBotStore: store,
    getMainConversationId: (): string => getMainConversationIdSync(),
    getMainSoulState: (): AgentSoulState => getCachedMainSoulState(),
    dispatcher,
  };
  cachedCoordinator = new BotCollaborationCoordinator(deps);
  return cachedCoordinator;
};
