// AgentNotesRuntime — 鸿蒙 entry 侧「动态」Markdown 便签墙原子持久化与 leave_note 工具注入层
// 严格遵循 ArkTS V1 规范：变更递增 AppStorage('agentNotesEpoch') 驱动底栏与动态便签墙实时刷新。

import { fileIo } from '@kit.CoreFileKit';
import type { Context } from '@kit.AbilityKit';
import type {
  AgentNotesPersistencePort,
  AgentNotesState,
  AgentTool,
  NoteAuthorDescriptor,
} from '@amber/chat-domain';
import {
  AgentNotesStore,
  createLeaveNoteTool,
  parseAgentNotesEnvelope,
} from '@amber/chat-domain';
import { readGuardedJson, writeTextFileAtomic } from './AtomicJsonFile.ets';

export const APP_STORAGE_AGENT_NOTES_EPOCH: string = 'agentNotesEpoch';

const AGENT_NOTES_SUBDIR: string = 'agent_notes';
const AGENT_NOTES_FILE: string = 'agent_notes.json';

const agentNotesFilePath = (): string => {
  const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
  if (ctx === undefined || typeof ctx.filesDir !== 'string' || ctx.filesDir.length === 0) {
    return '';
  }
  return `${ctx.filesDir}/${AGENT_NOTES_SUBDIR}/${AGENT_NOTES_FILE}`;
};

const createEntryAgentNotesPersistence = (): AgentNotesPersistencePort => ({
  read: async (): Promise<string | null> => {
    const path: string = agentNotesFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法读取动态便签');
    const guarded = await readGuardedJson<string>(path, (text: string): string | null => {
      try {
        parseAgentNotesEnvelope(text);
        return text;
      } catch {
        return null;
      }
    });
    if (guarded.status === 'missing') return null;
    if (guarded.status === 'ok' && guarded.value !== null) return guarded.value;
    throw new Error('动态便签文件异常，已隔离保护原文件');
  },
  writeAtomic: async (raw: string): Promise<void> => {
    const path: string = agentNotesFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法保存动态便签');
    const dir: string = path.substring(0, path.lastIndexOf('/'));
    try {
      await fileIo.mkdir(dir, true);
    } catch {
      // Directory already exists
    }
    await writeTextFileAtomic(path, raw);
  },
});

const bumpAgentNotesEpoch = (): void => {
  const cur: number = AppStorage.get<number>(APP_STORAGE_AGENT_NOTES_EPOCH) ?? 0;
  AppStorage.setOrCreate<number>(APP_STORAGE_AGENT_NOTES_EPOCH, cur + 1);
};

let cachedNotesStore: AgentNotesStore | null = null;

export const getAgentNotesStore = (): AgentNotesStore => {
  if (cachedNotesStore === null) {
    cachedNotesStore = new AgentNotesStore({
      persistence: createEntryAgentNotesPersistence(),
      onChange: (): void => {
        bumpAgentNotesEpoch();
      },
    });
  }
  return cachedNotesStore;
};

export const hydrateAgentNotesStore = (): Promise<AgentNotesState> =>
  getAgentNotesStore().ensureLoaded();

export const createEntryLeaveNoteTool = (
  conversationId: string,
  authorDescriptorProvider: () => NoteAuthorDescriptor,
): AgentTool => createLeaveNoteTool({
  notesStore: getAgentNotesStore(),
  conversationId,
  authorDescriptorProvider,
});
