// ChatKvStoreProvider.ets — 底层运行时共享 KV、会话仓储与 HTTP 客户端提供器注册表
// 由 di/AppContainer.ets 在组合根启动时注入，避免 platform_impl/* 模块反向依赖 di/AppContainer.ets。

import type { ConversationRepository, FilesRepository, KeyValueStore } from '@amber/chat-domain';
import type { HttpClient } from '@amber/deepread-domain';
import type { ConversationRunService } from './ConversationRunService.ets';

let kvStoreProvider: (() => KeyValueStore) | null = null;
let repositoryProvider: (() => ConversationRepository) | null = null;
let filesRepositoryProvider: (() => FilesRepository) | null = null;
let httpClientProvider: (() => HttpClient) | null = null;
let conversationRunServiceProvider: (() => ConversationRunService) | null = null;

export const registerChatKvStoreProvider = (provider: () => KeyValueStore): void => {
  kvStoreProvider = provider;
};

export const registerChatRepositoryProvider = (provider: () => ConversationRepository): void => {
  repositoryProvider = provider;
};

export const registerFilesRepositoryProvider = (provider: () => FilesRepository): void => {
  filesRepositoryProvider = provider;
};

export const registerRuntimeHttpClientProvider = (provider: () => HttpClient): void => {
  httpClientProvider = provider;
};

export const registerConversationRunServiceProvider = (provider: () => ConversationRunService): void => {
  conversationRunServiceProvider = provider;
};

export const resolveChatKvStore = (): KeyValueStore => {
  if (kvStoreProvider === null) {
    throw new Error('ChatKvStoreProvider 尚未由 AppContainer 完成注册');
  }
  return kvStoreProvider();
};

export const resolveChatRepository = (): ConversationRepository => {
  if (repositoryProvider === null) {
    throw new Error('ChatRepositoryProvider 尚未由 AppContainer 完成注册');
  }
  return repositoryProvider();
};

export const resolveFilesRepository = (): FilesRepository => {
  if (filesRepositoryProvider === null) {
    throw new Error('FilesRepositoryProvider 尚未由 AppContainer 完成注册');
  }
  return filesRepositoryProvider();
};

export const resolveRuntimeHttpClient = (): HttpClient => {
  if (httpClientProvider === null) {
    throw new Error('RuntimeHttpClientProvider 尚未由 AppContainer 完成注册');
  }
  return httpClientProvider();
};

export const resolveConversationRunService = (): ConversationRunService => {
  if (conversationRunServiceProvider === null) {
    throw new Error('ConversationRunServiceProvider 尚未由 AppContainer 完成注册');
  }
  return conversationRunServiceProvider();
};
