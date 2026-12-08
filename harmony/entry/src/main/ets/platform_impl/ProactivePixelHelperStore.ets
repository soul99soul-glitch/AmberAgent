// ProactivePixelHelperStore — 云端主动卡片与本地主动笔记的 DQ 像素帮手异步分配与持久化
// 严禁在 UI build() 渲染路径里同步写盘；由 aboutToAppear / 数据刷新后异步分配并通过 AppStorage epoch 通知刷新。

import type { KeyValueStore } from '@amber/chat-domain';
import { dqSpriteIndexForName, pickRandomDqNickname } from '@amber/chat-domain';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';

const PROACTIVE_PIXEL_HELPERS_KV_KEY: string = 'proactive_pixel_helpers_v1';
export const APP_STORAGE_PROACTIVE_PIXEL_EPOCH: string = 'proactivePixelHelperEpoch';

class ProactivePixelHelperStore {
  private loaded: boolean = false;
  private loadingPromise: Promise<void> | null = null;
  private assignments: Map<string, string> = new Map<string, string>();
  private persistTail: Promise<void> = Promise.resolve();

  private bumpEpoch(): void {
    try {
      const prev: number = AppStorage.get<number>(APP_STORAGE_PROACTIVE_PIXEL_EPOCH) ?? 0;
      AppStorage.setOrCreate<number>(APP_STORAGE_PROACTIVE_PIXEL_EPOCH, prev + 1);
    } catch (_e) {
      // 非 ArkUI 测试环境忽略
    }
  }

  async hydrate(): Promise<void> {
    if (this.loaded) return;
    if (this.loadingPromise === null) {
      this.loadingPromise = (async (): Promise<void> => {
        try {
          const kv: KeyValueStore = resolveChatKvStore();
          const raw: string | null = await kv.get(PROACTIVE_PIXEL_HELPERS_KV_KEY);
          if (raw !== null && raw.trim().length > 0) {
            const parsed = JSON.parse(raw) as Record<string, string>;
            if (parsed !== null && typeof parsed === 'object') {
              const keys: string[] = Object.keys(parsed);
              for (const key of keys) {
                const val: string = parsed[key];
                if (typeof val === 'string' && dqSpriteIndexForName(val) !== null) {
                  this.assignments.set(key, val.trim());
                }
              }
            }
          }
        } catch (_e) {
          // 损坏数据静默忽略，按需重新分配
        }
        this.loaded = true;
        this.bumpEpoch();
      })();
    }
    await this.loadingPromise;
  }

  /**
   * 同步只读查询（安全用于 build() 渲染，无任何副作用）。
   */
  nicknameFor(cardKey: string): string | null {
    const clean: string = cardKey.trim();
    if (clean.length === 0) return null;
    const hit: string | undefined = this.assignments.get(clean);
    return hit !== undefined && hit.length > 0 ? hit : null;
  }

  /**
   * 异步为尚未分配像素帮手的云卡/主动卡片批量分配并持久化（不阻塞 UI 渲染，跨卡去重）。
   */
  async ensureAssignedAsync(cardKeys: string[]): Promise<void> {
    await this.hydrate();
    const missing: string[] = [];
    for (const rawKey of cardKeys) {
      const key: string = rawKey.trim();
      if (key.length > 0 && !this.assignments.has(key) && missing.indexOf(key) < 0) {
        missing.push(key);
      }
    }
    if (missing.length === 0) return;

    const used: Set<string> = new Set<string>();
    this.assignments.forEach((nick: string): void => {
      if (nick.length > 0) used.add(nick);
    });
    for (const key of missing) {
      const picked: string = pickRandomDqNickname(used);
      this.assignments.set(key, picked);
      used.add(picked);
    }

    // 限制缓存上限防无限增长
    if (this.assignments.size > 200) {
      const allKeys: string[] = Array.from(this.assignments.keys());
      const dropCount: number = this.assignments.size - 200;
      for (let i: number = 0; i < dropCount; i++) {
        this.assignments.delete(allKeys[i]);
      }
    }

    this.bumpEpoch();
    this.persistAsync();
  }

  private persistAsync(): void {
    const record: Record<string, string> = {};
    this.assignments.forEach((value: string, key: string): void => {
      record[key] = value;
    });
    const payload: string = JSON.stringify(record);
    this.persistTail = this.persistTail.then(async (): Promise<void> => {
      try {
        const kv: KeyValueStore = resolveChatKvStore();
        await kv.put(PROACTIVE_PIXEL_HELPERS_KV_KEY, payload);
      } catch (_e) {
        // 写盘失败不影响本会话内存态
      }
    });
  }
}

const sharedProactivePixelHelperStore: ProactivePixelHelperStore = new ProactivePixelHelperStore();

export const getProactivePixelHelperStore = (): ProactivePixelHelperStore =>
  sharedProactivePixelHelperStore;
