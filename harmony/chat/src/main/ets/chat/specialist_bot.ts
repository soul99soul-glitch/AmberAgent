// specialist_bot — 本机「1 主化身 + 可选专职小 Bot」持久化存储与提示词构建（纯 ArkTS，零 SDK 依赖）
// 对齐 Android SpecialistBotStore.kt（原子先写盘再改状态、未读与乱序防护、删除安全回退）。

import type { JsonObject, JsonValue } from './json.ts';
import { newId } from './ids.ts';
import { DEFAULT_AGENT_SOUL_NAME } from './agent_soul.ts';
import { stripAssistantBubbleSplitMarkers } from './assistant_bubble_split.ts';

export const DEFAULT_SPECIALIST_BOT_EMOJI: string = '🤖';
export const SPECIALIST_BOT_MAX_NAME_LENGTH: number = 40;
export const SPECIALIST_BOT_MAX_TAGLINE_LENGTH: number = 120;
export const SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH: number = 16000;
export const SPECIALIST_BOT_MAX_PREVIEW_LENGTH: number = 120;
const MAX_DEDUP_MESSAGE_IDS: number = 32;

const RESERVED_MAIN_NAMES: ReadonlyArray<string> = ['main', '主对话', '主化身'];

export interface SpecialistBot {
  id: string;
  name: string;
  avatarEmoji: string;
  tagline: string;
  instructions: string;
  conversationId: string;
  createdAtMs: number;
  updatedAtMs: number;
  unreadCount: number;
  lastMessagePreview: string;
  lastMessageAtMs: number;
}

export interface SpecialistBotCreateInput {
  name: string;
  instructions: string;
  avatarEmoji?: string;
  tagline?: string;
}

export interface SpecialistBotUpdateInput {
  name?: string;
  avatarEmoji?: string;
  tagline?: string;
  instructions?: string;
}

export interface RecordIncomingReplyInput {
  conversationId: string;
  preview: string;
  timestampMs?: number;
  messageId?: string | null;
  incrementUnreadIfNotViewed?: boolean;
}

export interface SpecialistBotPersistencePort {
  read(): Promise<string | null>;
  writeAtomic(raw: string): Promise<void>;
}

export interface SpecialistBotStoreOptions {
  persistence?: SpecialistBotPersistencePort | null;
  clock?: () => number;
  idGenerator?: () => string;
  onChange?: (bots: SpecialistBot[]) => void;
}

class StoreAsyncMutex {
  private tail: Promise<void> = Promise.resolve();

  withLock<T>(block: () => Promise<T>): Promise<T> {
    const run: Promise<T> = this.tail.then(block);
    this.tail = run.then((): void => undefined, (): void => undefined);
    return run;
  }
}

export const isReservedMainBotName = (name: string): boolean => {
  const lowered: string = name.trim().toLowerCase();
  return RESERVED_MAIN_NAMES.indexOf(lowered) >= 0;
};

export const normalizeSpecialistBotEmoji = (raw?: string | null): string => {
  const trimmed: string = typeof raw === 'string' ? raw.trim() : '';
  if (trimmed.length === 0) return DEFAULT_SPECIALIST_BOT_EMOJI;
  const chars: string[] = Array.from(trimmed);
  return chars.length <= 8 ? trimmed : chars.slice(0, 8).join('');
};

export const sanitizeSpecialistBotPreview = (raw: string): string => {
  const collapsed: string = stripAssistantBubbleSplitMarkers(raw).trim().replace(/\s+/g, ' ');
  if (collapsed.length <= SPECIALIST_BOT_MAX_PREVIEW_LENGTH) return collapsed;
  return `${collapsed.substring(0, SPECIALIST_BOT_MAX_PREVIEW_LENGTH - 1).trimEnd()}…`;
};

const clampText = (text: string, limit: number): string =>
  text.length <= limit ? text : text.substring(0, limit);

const cloneBot = (bot: SpecialistBot): SpecialistBot => ({
  id: bot.id,
  name: bot.name,
  avatarEmoji: bot.avatarEmoji,
  tagline: bot.tagline,
  instructions: bot.instructions,
  conversationId: bot.conversationId,
  createdAtMs: bot.createdAtMs,
  updatedAtMs: bot.updatedAtMs,
  unreadCount: bot.unreadCount,
  lastMessagePreview: bot.lastMessagePreview,
  lastMessageAtMs: bot.lastMessageAtMs,
});

const botToJson = (bot: SpecialistBot): JsonObject => ({
  id: bot.id,
  name: bot.name,
  avatarEmoji: bot.avatarEmoji,
  tagline: bot.tagline,
  instructions: bot.instructions,
  conversationId: bot.conversationId,
  createdAtMs: bot.createdAtMs,
  updatedAtMs: bot.updatedAtMs,
  unreadCount: bot.unreadCount,
  lastMessagePreview: bot.lastMessagePreview,
  lastMessageAtMs: bot.lastMessageAtMs,
});

const readStr = (obj: JsonObject, key: string): string => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'string' ? v : '';
};

const readNum = (obj: JsonObject, key: string): number => {
  const v: JsonValue | undefined = obj[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.floor(v) : 0;
};

export const serializeSpecialistBotsEnvelope = (bots: SpecialistBot[]): string => {
  const payload: JsonObject = {
    version: 1,
    bots: bots.map((b: SpecialistBot): JsonObject => botToJson(b)),
  };
  return JSON.stringify(payload);
};

export const parseSpecialistBotsEnvelope = (raw: string | null): SpecialistBot[] => {
  if (raw === null) return [];
  try {
    const parsed: JsonValue = JSON.parse(raw) as JsonValue;
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) throw new Error();
    const root: JsonObject = parsed as JsonObject;
    const rawList: JsonValue | undefined = root['bots'];
    if (!Array.isArray(rawList)) throw new Error();
    const seenIds: Set<string> = new Set<string>();
    const result: SpecialistBot[] = [];
    for (const item of rawList) {
      if (typeof item !== 'object' || item === null || Array.isArray(item)) continue;
      const obj: JsonObject = item as JsonObject;
      const id: string = readStr(obj, 'id').trim();
      const name: string = readStr(obj, 'name').trim();
      const conversationId: string = readStr(obj, 'conversationId').trim();
      if (id.length === 0 || name.length === 0 || conversationId.length === 0) continue;
      if (seenIds.has(id)) continue;
      seenIds.add(id);
      result.push({
        id,
        name: clampText(name, SPECIALIST_BOT_MAX_NAME_LENGTH),
        avatarEmoji: normalizeSpecialistBotEmoji(readStr(obj, 'avatarEmoji')),
        tagline: clampText(readStr(obj, 'tagline').trim(), SPECIALIST_BOT_MAX_TAGLINE_LENGTH),
        instructions: clampText(readStr(obj, 'instructions').trim(), SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH),
        conversationId,
        createdAtMs: Math.max(0, readNum(obj, 'createdAtMs')),
        updatedAtMs: Math.max(0, readNum(obj, 'updatedAtMs')),
        unreadCount: Math.max(0, readNum(obj, 'unreadCount')),
        lastMessagePreview: sanitizeSpecialistBotPreview(readStr(obj, 'lastMessagePreview')),
        lastMessageAtMs: Math.max(0, readNum(obj, 'lastMessageAtMs')),
      });
    }
    return result;
  } catch {
    throw new Error('无法读取专职 Bot 数据，已保留原文件');
  }
};

export class SpecialistBotStore {
  private readonly persistence: SpecialistBotPersistencePort | null;
  private readonly clock: () => number;
  private readonly idGenerator: () => string;
  private readonly mutex: StoreAsyncMutex = new StoreAsyncMutex();
  private readonly listeners: Set<(bots: SpecialistBot[]) => void> = new Set();
  private readonly recordedReplyMessageIds: Map<string, string[]> = new Map();

  private botsState: SpecialistBot[] = [];
  private activeViewedConversationIdState: string | null = null;
  private loaded: boolean = false;
  private loadPromise: Promise<SpecialistBot[]> | null = null;

  constructor(options: SpecialistBotStoreOptions = {}) {
    this.persistence = options.persistence ?? null;
    this.clock = options.clock ?? ((): number => Date.now());
    this.idGenerator = options.idGenerator ?? ((): string => newId());
    if (options.onChange !== undefined) {
      this.listeners.add(options.onChange);
    }
  }

  subscribe(listener: (bots: SpecialistBot[]) => void): () => void {
    this.listeners.add(listener);
    return (): void => {
      this.listeners.delete(listener);
    };
  }

  private emit(): void {
    const snap: SpecialistBot[] = this.list();
    this.listeners.forEach((listener: (bots: SpecialistBot[]) => void): void => {
      try {
        listener(snap);
      } catch {
        // Listener isolation
      }
    });
  }

  async ensureLoaded(): Promise<SpecialistBot[]> {
    if (this.loaded) return this.list();
    if (this.loadPromise !== null) return this.loadPromise;
    this.loadPromise = this.mutex.withLock(async (): Promise<SpecialistBot[]> => {
      if (this.loaded) return this.list();
      if (this.persistence !== null) {
        const raw: string | null = await this.persistence.read();
        this.botsState = parseSpecialistBotsEnvelope(raw);
      }
      this.loaded = true;
      this.emit();
      return this.list();
    }).finally((): void => {
      this.loadPromise = null;
    });
    return this.loadPromise;
  }

  list(): SpecialistBot[] {
    return this.botsState.map((b: SpecialistBot): SpecialistBot => cloneBot(b));
  }

  activeViewedConversationId(): string | null {
    return this.activeViewedConversationIdState;
  }

  findById(id?: string | null): SpecialistBot | null {
    const clean: string = typeof id === 'string' ? id.trim() : '';
    if (clean.length === 0) return null;
    const found: SpecialistBot | undefined = this.botsState.find((b: SpecialistBot): boolean => b.id === clean);
    return found !== undefined ? cloneBot(found) : null;
  }

  findByConversationId(conversationId?: string | null): SpecialistBot | null {
    const clean: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    if (clean.length === 0) return null;
    const found: SpecialistBot | undefined = this.botsState.find(
      (b: SpecialistBot): boolean => b.conversationId === clean,
    );
    return found !== undefined ? cloneBot(found) : null;
  }

  findByIdOrName(query?: string | null): SpecialistBot | null {
    const clean: string = typeof query === 'string' ? query.trim() : '';
    if (clean.length === 0) return null;
    const byId: SpecialistBot | undefined = this.botsState.find((b: SpecialistBot): boolean => b.id === clean);
    if (byId !== undefined) return cloneBot(byId);
    const lower: string = clean.toLowerCase();
    const byName: SpecialistBot | undefined = this.botsState.find(
      (b: SpecialistBot): boolean => b.name.toLowerCase() === lower,
    );
    return byName !== undefined ? cloneBot(byName) : null;
  }

  hasUnreadExcluding(currentConversationId?: string | null): boolean {
    const excluded: string = typeof currentConversationId === 'string' ? currentConversationId.trim() : '';
    return this.botsState.some(
      (b: SpecialistBot): boolean => b.conversationId !== excluded && b.unreadCount > 0,
    );
  }

  isConversationCurrentlyViewed(conversationId: string): boolean {
    return this.activeViewedConversationIdState === conversationId.trim();
  }

  async create(input: SpecialistBotCreateInput): Promise<SpecialistBot> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<SpecialistBot> => {
      const cleanName: string = clampText(input.name.trim(), SPECIALIST_BOT_MAX_NAME_LENGTH);
      if (cleanName.length === 0) throw new Error('Bot 名称不能为空');
      if (isReservedMainBotName(cleanName)) {
        throw new Error(`名称「${cleanName}」为主化身保留名称，请换一个专职名称`);
      }
      const lowerName: string = cleanName.toLowerCase();
      if (this.botsState.some((b: SpecialistBot): boolean => b.name.toLowerCase() === lowerName)) {
        throw new Error(`已存在同名专职 Bot「${cleanName}」`);
      }
      const cleanInstructions: string = clampText(
        input.instructions.trim(),
        SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH,
      );
      if (cleanInstructions.length === 0) throw new Error('Bot 职责说明不能为空');
      const cleanEmoji: string = normalizeSpecialistBotEmoji(input.avatarEmoji);
      const cleanTagline: string = clampText((input.tagline ?? '').trim(), SPECIALIST_BOT_MAX_TAGLINE_LENGTH);
      const now: number = this.clock();
      const bot: SpecialistBot = {
        id: this.idGenerator(),
        name: cleanName,
        avatarEmoji: cleanEmoji,
        tagline: cleanTagline,
        instructions: cleanInstructions,
        conversationId: this.generateUniqueConversationId(),
        createdAtMs: now,
        updatedAtMs: now,
        unreadCount: 0,
        lastMessagePreview: '',
        lastMessageAtMs: 0,
      };
      await this.commitLocked([...this.botsState, bot]);
      return cloneBot(bot);
    });
  }

  async update(id: string, patch: SpecialistBotUpdateInput): Promise<SpecialistBot | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<SpecialistBot | null> => {
      const idx: number = this.botsState.findIndex((b: SpecialistBot): boolean => b.id === id);
      if (idx < 0) return null;
      const existing: SpecialistBot = this.botsState[idx];

      let resolvedName: string = existing.name;
      if (patch.name !== undefined) {
        const clean: string = clampText(patch.name.trim(), SPECIALIST_BOT_MAX_NAME_LENGTH);
        if (clean.length === 0) throw new Error('Bot 名称不能为空');
        if (isReservedMainBotName(clean)) {
          throw new Error(`名称「${clean}」为主化身保留名称，请换一个专职名称`);
        }
        const lower: string = clean.toLowerCase();
        if (this.botsState.some((b: SpecialistBot): boolean => b.id !== id && b.name.toLowerCase() === lower)) {
          throw new Error(`已存在同名专职 Bot「${clean}」`);
        }
        resolvedName = clean;
      }

      const resolvedEmoji: string = patch.avatarEmoji !== undefined
        ? normalizeSpecialistBotEmoji(patch.avatarEmoji)
        : existing.avatarEmoji;

      const resolvedTagline: string = patch.tagline !== undefined
        ? clampText(patch.tagline.trim(), SPECIALIST_BOT_MAX_TAGLINE_LENGTH)
        : existing.tagline;

      let resolvedInstructions: string = existing.instructions;
      if (patch.instructions !== undefined) {
        const clean: string = clampText(patch.instructions.trim(), SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH);
        if (clean.length === 0) throw new Error('Bot 职责说明不能为空');
        resolvedInstructions = clean;
      }

      if (resolvedName === existing.name
        && resolvedEmoji === existing.avatarEmoji
        && resolvedTagline === existing.tagline
        && resolvedInstructions === existing.instructions) {
        return cloneBot(existing);
      }

      const updated: SpecialistBot = {
        id: existing.id,
        name: resolvedName,
        avatarEmoji: resolvedEmoji,
        tagline: resolvedTagline,
        instructions: resolvedInstructions,
        conversationId: existing.conversationId,
        createdAtMs: existing.createdAtMs,
        updatedAtMs: this.clock(),
        unreadCount: existing.unreadCount,
        lastMessagePreview: existing.lastMessagePreview,
        lastMessageAtMs: existing.lastMessageAtMs,
      };
      const nextList: SpecialistBot[] = this.botsState.slice();
      nextList[idx] = updated;
      await this.commitLocked(nextList);
      return cloneBot(updated);
    });
  }

  async delete(id: string): Promise<SpecialistBot | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<SpecialistBot | null> => {
      const existing: SpecialistBot | undefined = this.botsState.find((b: SpecialistBot): boolean => b.id === id);
      if (existing === undefined) return null;
      const nextList: SpecialistBot[] = this.botsState.filter((b: SpecialistBot): boolean => b.id !== id);
      await this.commitLocked(nextList);
      this.recordedReplyMessageIds.delete(id);
      if (this.activeViewedConversationIdState === existing.conversationId) {
        this.activeViewedConversationIdState = null;
      }
      return cloneBot(existing);
    });
  }

  async setActiveViewedConversation(conversationId: string | null): Promise<void> {
    const clean: string | null = conversationId !== null && conversationId.trim().length > 0
      ? conversationId.trim()
      : null;
    this.activeViewedConversationIdState = clean;
    if (clean === null) return;
    await this.ensureLoaded();
    await this.mutex.withLock(async (): Promise<void> => {
      if (this.activeViewedConversationIdState !== clean) return;
      const idx: number = this.botsState.findIndex(
        (b: SpecialistBot): boolean => b.conversationId === clean,
      );
      await this.markReadAtIndexLocked(idx);
    });
  }

  clearActiveViewedConversation(conversationId: string | null): void {
    const clean: string = conversationId !== null ? conversationId.trim() : '';
    if (clean.length === 0) return;
    if (this.activeViewedConversationIdState === clean) {
      this.activeViewedConversationIdState = null;
    }
  }

  async markRead(botId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.botsState.findIndex((b: SpecialistBot): boolean => b.id === botId);
      return this.markReadAtIndexLocked(idx);
    });
  }

  async markReadByConversationId(conversationId: string): Promise<boolean> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<boolean> => {
      const idx: number = this.botsState.findIndex(
        (b: SpecialistBot): boolean => b.conversationId === conversationId,
      );
      return this.markReadAtIndexLocked(idx);
    });
  }

  async recordIncomingReply(input: RecordIncomingReplyInput): Promise<SpecialistBot | null> {
    await this.ensureLoaded();
    return this.mutex.withLock(async (): Promise<SpecialistBot | null> => {
      const idx: number = this.botsState.findIndex(
        (b: SpecialistBot): boolean => b.conversationId === input.conversationId,
      );
      if (idx < 0) return null;
      const existing: SpecialistBot = this.botsState[idx];
      const normalizedMsgId: string = typeof input.messageId === 'string' ? input.messageId.trim() : '';
      if (normalizedMsgId.length > 0) {
        const recent: string[] | undefined = this.recordedReplyMessageIds.get(existing.id);
        if (recent !== undefined && recent.indexOf(normalizedMsgId) >= 0) {
          return cloneBot(existing);
        }
      }

      const timestampMs: number = input.timestampMs !== undefined ? input.timestampMs : this.clock();
      const incrementFlag: boolean = input.incrementUnreadIfNotViewed !== false;
      const shouldIncrementUnread: boolean = incrementFlag
        && this.activeViewedConversationIdState !== input.conversationId;
      const sanitizedPreview: string = sanitizeSpecialistBotPreview(input.preview);
      const nextPreview: string = timestampMs >= existing.lastMessageAtMs
        ? (sanitizedPreview.length > 0 ? sanitizedPreview : existing.lastMessagePreview)
        : existing.lastMessagePreview;
      const nextLastMessageAtMs: number = Math.max(existing.lastMessageAtMs, timestampMs);
      const nextUnread: number = shouldIncrementUnread ? existing.unreadCount + 1 : existing.unreadCount;

      const changed: boolean = nextUnread !== existing.unreadCount
        || nextPreview !== existing.lastMessagePreview
        || nextLastMessageAtMs !== existing.lastMessageAtMs;

      const updated: SpecialistBot = {
        id: existing.id,
        name: existing.name,
        avatarEmoji: existing.avatarEmoji,
        tagline: existing.tagline,
        instructions: existing.instructions,
        conversationId: existing.conversationId,
        createdAtMs: existing.createdAtMs,
        updatedAtMs: existing.updatedAtMs,
        unreadCount: nextUnread,
        lastMessagePreview: nextPreview,
        lastMessageAtMs: nextLastMessageAtMs,
      };

      if (changed) {
        const nextList: SpecialistBot[] = this.botsState.slice();
        nextList[idx] = updated;
        const ok: boolean = await this.tryCommitReplyStateLocked(nextList);
        if (!ok) return null;
      }

      if (normalizedMsgId.length > 0) {
        const queue: string[] = this.recordedReplyMessageIds.get(existing.id) ?? [];
        queue.push(normalizedMsgId);
        if (queue.length > MAX_DEDUP_MESSAGE_IDS) queue.shift();
        this.recordedReplyMessageIds.set(existing.id, queue);
      }
      return cloneBot(updated);
    });
  }

  private async markReadAtIndexLocked(index: number): Promise<boolean> {
    if (index < 0 || index >= this.botsState.length) return false;
    const existing: SpecialistBot = this.botsState[index];
    if (existing.unreadCount === 0) return false;
    const nextList: SpecialistBot[] = this.botsState.slice();
    nextList[index] = {
      id: existing.id,
      name: existing.name,
      avatarEmoji: existing.avatarEmoji,
      tagline: existing.tagline,
      instructions: existing.instructions,
      conversationId: existing.conversationId,
      createdAtMs: existing.createdAtMs,
      updatedAtMs: existing.updatedAtMs,
      unreadCount: 0,
      lastMessagePreview: existing.lastMessagePreview,
      lastMessageAtMs: existing.lastMessageAtMs,
    };
    return this.tryCommitReplyStateLocked(nextList);
  }

  // 原子持久化：先原子写盘成功，再更新内存态并通知监听者。
  private async commitLocked(next: SpecialistBot[]): Promise<void> {
    if (this.persistence !== null) {
      await this.persistence.writeAtomic(serializeSpecialistBotsEnvelope(next));
    }
    this.botsState = next;
    this.emit();
  }

  private async tryCommitReplyStateLocked(next: SpecialistBot[]): Promise<boolean> {
    try {
      await this.commitLocked(next);
      return true;
    } catch {
      return false;
    }
  }

  private generateUniqueConversationId(): string {
    const candidate: string = this.idGenerator().trim();
    if (candidate.length > 0 && !this.botsState.some((b: SpecialistBot): boolean => b.conversationId === candidate)) {
      return candidate;
    }
    return newId();
  }
}

/**
 * 专职 Bot 独立人设提示词块：替换主化身的 `<agent_persona>`，同时保留 `<agents_md>` 底层诚实执行守则与全局记忆/工具能力。
 */
export const buildSpecialistBotSystemPrompt = (
  bot: SpecialistBot,
  mainPersonaName: string = DEFAULT_AGENT_SOUL_NAME,
): string => {
  const safeMainName: string = mainPersonaName.trim().length > 0
    ? mainPersonaName.trim()
    : DEFAULT_AGENT_SOUL_NAME;
  const lines: string[] = [
    '**专职 Bot 身份与职责（Specialist Bot）**',
    `- 你是专职小 Bot「${bot.name}」（头像标识：${bot.avatarEmoji}，bot_id：${bot.id}），与用户的主化身「${safeMainName}」协同工作，但拥有独立的对话流与职责边界。`,
  ];
  if (bot.tagline.trim().length > 0) {
    lines.push(`- 一句话定位：${bot.tagline.trim()}`);
  }
  lines.push('- 你的核心职责、专业边界与说话口吻：');
  lines.push('<specialist_bot_instructions>');
  lines.push(bot.instructions.trim());
  lines.push('</specialist_bot_instructions>');
  lines.push('- 你默认共享全局核心记忆、当前模型和完整工具能力；底层诚实执行守则始终生效，不虚构未执行的工具结果。');
  lines.push(`- 如需与其他专职 Bot 配合，可调用 \`bot_list\` 查看成员并用 \`bot_send_message\` 协作；如需向主化身「${safeMainName}」汇报，可调用 \`bot_send_message(target="main", ...)\`。你无权创建新的专职 Bot。`);
  return lines.join('\n');
};
