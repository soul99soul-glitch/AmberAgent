// GenUiLivePool — Process-wide ArkWeb slot pool (<=4 inline web, <=2 interactive Live),
// 2s off-screen reclamation, 32-entry <=16 KiB state cache, and verified rawfile/genui runtime loader.
// API 12 compatible; zero network access.

import type { Context } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import {
  GENUI_POOL_MAX_INLINE_WEB,
  GENUI_POOL_MAX_INTERACTIVE_LIVE,
  GENUI_POOL_OFFSCREEN_RECLAIM_MS,
  GenUiLivePoolPolicy,
} from '@amber/chat-domain';
import type { GenUiLiveRuntimeName, GenUiPoolAcquireResult, GenUiPoolSlotKind } from '@amber/chat-domain';

const HILOG_DOMAIN: number = 0x0001;
const HILOG_TAG: string = 'GenUi.LivePool';

// Enable after API 12 device verification of response-header CSP, bridge, and zero external requests.
export const GENUI_LIVE_ARKWEB_RELEASED: boolean = false;

export interface GenUiLivePoolSlotListener {
  onEvicted: () => void;
}

class GenUiLivePoolManager {
  private readonly policy: GenUiLivePoolPolicy = new GenUiLivePoolPolicy(
    GENUI_POOL_MAX_INLINE_WEB,
    GENUI_POOL_MAX_INTERACTIVE_LIVE,
  );
  private readonly listeners: Map<string, GenUiLivePoolSlotListener> = new Map<string, GenUiLivePoolSlotListener>();
  private readonly offscreenTimers: Map<string, number> = new Map<string, number>();
  private readonly runtimeTextCache: Map<GenUiLiveRuntimeName, string> = new Map<GenUiLiveRuntimeName, string>();
  private runtimesProbed: boolean = false;
  private readonly availableSet: Set<GenUiLiveRuntimeName> = new Set<GenUiLiveRuntimeName>();

  private ensureRuntimeAvailabilityProbed(): void {
    if (this.runtimesProbed) return;
    this.runtimesProbed = true;
    const candidates: GenUiLiveRuntimeName[] = ['three', 'motion', 'lucide'];
    for (const name of candidates) {
      const content: string | null = this.readRuntimeScript(name);
      if (content !== null && content.length > 0) {
        this.availableSet.add(name);
      }
    }
  }

  availableRuntimes(requested: string[] = []): ReadonlySet<GenUiLiveRuntimeName> {
    this.ensureRuntimeAvailabilityProbed();
    if (requested.includes('vchart')) this.readRuntimeScript('vchart');
    return this.availableSet;
  }

  readRuntimeScript(name: GenUiLiveRuntimeName): string | null {
    const cached: string | undefined = this.runtimeTextCache.get(name);
    if (cached !== undefined) return cached;
    const context: Context | undefined = AppStorage.get<Context>('abilityContext');
    if (context === undefined || context === null) return null;
    try {
      const bytes: Uint8Array = context.resourceManager.getRawFileContentSync(`genui/${name}.min.js`);
      if (bytes.byteLength === 0) return null;
      const decoded: string = util.TextDecoder.create('utf-8').decodeToString(bytes);
      this.runtimeTextCache.set(name, decoded);
      this.availableSet.add(name);
      return decoded;
    } catch (error) {
      hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'rawfile genui/%{public}s.min.js unavailable: %{public}s',
        name, error instanceof Error ? error.message : String(error));
      return null;
    }
  }

  acquire(
    slotKey: string,
    kind: GenUiPoolSlotKind,
    listener: GenUiLivePoolSlotListener,
    isProtected: boolean = false,
  ): boolean {
    this.clearOffscreenTimer(slotKey);
    const res: GenUiPoolAcquireResult = this.policy.acquire(slotKey, kind, Date.now(), isProtected);
    for (const evictedKey of res.evictedSlotKeys) {
      this.clearOffscreenTimer(evictedKey);
      const evictedListener: GenUiLivePoolSlotListener | undefined = this.listeners.get(evictedKey);
      this.listeners.delete(evictedKey);
      evictedListener?.onEvicted();
    }
    if (res.granted) {
      this.listeners.set(slotKey, listener);
    }
    return res.granted;
  }

  setVisible(slotKey: string, visible: boolean): void {
    const now: number = Date.now();
    this.policy.setVisibility(slotKey, visible, now);
    if (visible) {
      this.clearOffscreenTimer(slotKey);
      return;
    }
    if (this.offscreenTimers.has(slotKey)) return;
    const timerId: number = setTimeout((): void => {
      this.offscreenTimers.delete(slotKey);
      const reclaimed: string[] = this.policy.reclaimExpiredOffscreen(Date.now(), GENUI_POOL_OFFSCREEN_RECLAIM_MS);
      for (const key of reclaimed) {
        const listener: GenUiLivePoolSlotListener | undefined = this.listeners.get(key);
        this.listeners.delete(key);
        listener?.onEvicted();
      }
    }, GENUI_POOL_OFFSCREEN_RECLAIM_MS);
    this.offscreenTimers.set(slotKey, timerId);
  }

  setProtected(slotKey: string, isProtected: boolean): void {
    this.policy.setProtected(slotKey, isProtected, Date.now());
    if (isProtected) {
      this.clearOffscreenTimer(slotKey);
    }
  }

  release(slotKey: string): void {
    this.clearOffscreenTimer(slotKey);
    this.listeners.delete(slotKey);
    this.policy.release(slotKey);
  }

  evictUnderMemoryPressure(): void {
    const evicted: string[] = this.policy.evictUnderMemoryPressure();
    for (const key of evicted) {
      this.clearOffscreenTimer(key);
      const listener: GenUiLivePoolSlotListener | undefined = this.listeners.get(key);
      this.listeners.delete(key);
      listener?.onEvicted();
    }
  }

  recordRendererCrash(slotKey: string): boolean {
    return this.policy.recordRendererCrash(slotKey);
  }

  saveState(cacheKey: string, stateJson: string): boolean {
    return this.policy.saveState(cacheKey, stateJson);
  }

  loadState(cacheKey: string): string | null {
    return this.policy.loadState(cacheKey);
  }

  activeTotalCount(): number { return this.policy.activeTotalCount(); }
  activeLiveCount(): number { return this.policy.activeLiveCount(); }

  private clearOffscreenTimer(slotKey: string): void {
    const timerId: number | undefined = this.offscreenTimers.get(slotKey);
    if (timerId !== undefined) {
      clearTimeout(timerId);
      this.offscreenTimers.delete(slotKey);
    }
  }
}

const sharedGenUiLivePool: GenUiLivePoolManager = new GenUiLivePoolManager();

export const getGenUiLivePool = (): GenUiLivePoolManager => sharedGenUiLivePool;
