// PersonalTodoRuntime — 鸿蒙 entry 侧个人待办/建议/回顾（Action Inbox）原子持久化与工具注入层
// 严格遵循 ArkTS V1 规范：变更递增 AppStorage('personalTodosEpoch') 驱动底栏角标与任务面板同步刷新。

import { fileIo } from '@kit.CoreFileKit';
import type { Context } from '@kit.AbilityKit';
import type {
  AgentTool,
  PersonalTodoPersistencePort,
  PersonalTodoState,
} from '@amber/chat-domain';
import {
  PersonalTodoStore,
  createPersonalTodoTools,
  parsePersonalTodoEnvelope,
} from '@amber/chat-domain';
import { readGuardedJson, writeTextFileAtomic } from './AtomicJsonFile.ets';

export const APP_STORAGE_PERSONAL_TODOS_EPOCH: string = 'personalTodosEpoch';

const PERSONAL_TODOS_SUBDIR: string = 'personal_todos';
const PERSONAL_TODOS_FILE: string = 'personal_todos.json';

const personalTodosFilePath = (): string => {
  const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
  if (ctx === undefined || typeof ctx.filesDir !== 'string' || ctx.filesDir.length === 0) {
    return '';
  }
  return `${ctx.filesDir}/${PERSONAL_TODOS_SUBDIR}/${PERSONAL_TODOS_FILE}`;
};

const createEntryPersonalTodoPersistence = (): PersonalTodoPersistencePort => ({
  read: async (): Promise<string | null> => {
    const path: string = personalTodosFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法读取待办数据');
    const guarded = await readGuardedJson<string>(path, (text: string): string | null => {
      try {
        parsePersonalTodoEnvelope(text);
        return text;
      } catch {
        return null;
      }
    });
    if (guarded.status === 'missing') return null;
    if (guarded.status === 'ok' && guarded.value !== null) return guarded.value;
    throw new Error('待办数据文件异常，已隔离保护原文件');
  },
  writeAtomic: async (raw: string): Promise<void> => {
    const path: string = personalTodosFilePath();
    if (path.length === 0) throw new Error('设备存储目录尚未就绪，无法保存待办数据');
    const dir: string = path.substring(0, path.lastIndexOf('/'));
    try {
      await fileIo.mkdir(dir, true);
    } catch {
      // Directory already exists
    }
    await writeTextFileAtomic(path, raw);
  },
});

const bumpPersonalTodosEpoch = (): void => {
  const cur: number = AppStorage.get<number>(APP_STORAGE_PERSONAL_TODOS_EPOCH) ?? 0;
  AppStorage.setOrCreate<number>(APP_STORAGE_PERSONAL_TODOS_EPOCH, cur + 1);
};

let cachedTodoStore: PersonalTodoStore | null = null;

export const getPersonalTodoStore = (): PersonalTodoStore => {
  if (cachedTodoStore === null) {
    cachedTodoStore = new PersonalTodoStore({
      persistence: createEntryPersonalTodoPersistence(),
      onChange: (): void => {
        bumpPersonalTodosEpoch();
      },
    });
  }
  return cachedTodoStore;
};

export const hydratePersonalTodoStore = (): Promise<PersonalTodoState> =>
  getPersonalTodoStore().ensureLoaded();

export const createEntryPersonalTodoTools = (
  conversationId: string,
  sourceLabelProvider: () => string | null,
): AgentTool[] => createPersonalTodoTools({
  todoStore: getPersonalTodoStore(),
  conversationId,
  sourceLabelProvider,
});
