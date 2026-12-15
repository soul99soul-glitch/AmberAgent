// return_result_timing_gate — 跨端 return_result 时序闸门（Timing Gate）
// 目标：当目标对话 C 正处于活跃生成/流式/工具轮次，或整段气泡揭示尚未结束时，
// 将到达的 kind="return_result" handoff 暂存在内存 FIFO 队列（按 roundtripId ?? handoffId 去重），
// 暂不落盘也不向云端发送 DELETE ACK（保持 Persist-Before-Ack）；
// 一旦 C 进入终态（成功/失败/取消）且分段揭示结束，立即按 FIFO 顺序落盘并 ACK，非目标对话不阻塞。

import type { Conversation } from './conversation.ts';
import { currentMessages } from './conversation.ts';
import type { UIMessage, UIMessagePart } from './message.ts';
import type { KeyValueStore } from './kv_store.ts';
import type { ConversationHandoffItem } from './conversation_handoff.ts';
import { normalizeRoundtripId } from './conversation_handoff.ts';
import {
  splitCommittedSegmentedAssistantBubbles,
  splitExplicitAssistantBubbles,
} from './assistant_bubble_split.ts';

export type ReturnResultDeliveryStatus = 'applied' | 'queued' | 'failed';

export type ReturnResultBusyChecker = (conversationId: string) => boolean;
export type ReturnResultApplier = (item: ConversationHandoffItem, kv: KeyValueStore) => Promise<boolean>;

export const DEFAULT_REVEAL_HANDOFF_TIMEOUT_MS: number = 120;
export const DEFAULT_BUBBLE_REVEAL_SAFETY_MS: number = 900;

interface QueuedReturnResultEntry {
  dedupKey: string;
  item: ConversationHandoffItem;
  kv: KeyValueStore;
}

interface ConversationGateState {
  queue: QueuedReturnResultEntry[];
  flushing: boolean;
  flushPromise: Promise<void> | null;
  inFlightDedupKey: string | null;
  activeRevealLeases: Map<number, ReturnType<typeof setTimeout> | null>;
  pendingHandoffTimer: ReturnType<typeof setTimeout> | null;
}

const hasEmbeddedWidgetSyntax = (raw: string, enableGenerativeWidgets: boolean): boolean => {
  if (!enableGenerativeWidgets) return false;
  return raw.includes('```widget') || raw.includes('```svg') || raw.includes('```html')
    || raw.includes('<amber-widget') || raw.includes('```amber-');
};

export const returnResultDedupKey = (item: ConversationHandoffItem): string => {
  const rt: string | undefined = normalizeRoundtripId(item.roundtripId);
  if (rt !== undefined && rt.length > 0) return rt;
  return item.id.trim();
};

/**
 * 判定对话在整段气泡回复模式（paragraphBubbleMode）下，流式转终态时是否会有新的尾部气泡挂载并播放揭示动画。
 */
export const hasPendingParagraphBubbleReveal = (
  conversation: Conversation | null,
  enableGenerativeWidgets: boolean = true,
): boolean => {
  if (conversation === null) return false;
  const msgs: UIMessage[] = currentMessages(conversation);
  if (msgs.length === 0) return false;
  const last: UIMessage = msgs[msgs.length - 1];
  if (last.role !== 'assistant' || last.id.startsWith('xdev-return-')) return false;
  let lastText: string = '';
  for (let i: number = last.parts.length - 1; i >= 0; i--) {
    const part: UIMessagePart = last.parts[i];
    if (part.type === 'text' && part.text.trim().length > 0) {
      lastText = part.text;
      break;
    }
  }
  if (lastText.length === 0 || hasEmbeddedWidgetSyntax(lastText, enableGenerativeWidgets)) return false;
  return splitExplicitAssistantBubbles(lastText, false).length
    > splitCommittedSegmentedAssistantBubbles(lastText, true).length;
};

export class ReturnResultTimingGateController {
  private isRunBusy: ReturnResultBusyChecker | null;
  private applyItem: ReturnResultApplier | null;
  private readonly states: Map<string, ConversationGateState> = new Map<string, ConversationGateState>();
  private nextLeaseId: number = 0;

  constructor(
    isRunBusy: ReturnResultBusyChecker | null = null,
    applyItem: ReturnResultApplier | null = null,
  ) {
    this.isRunBusy = isRunBusy;
    this.applyItem = applyItem;
  }

  configure(
    isRunBusy: ReturnResultBusyChecker | null,
    applyItem: ReturnResultApplier | null,
  ): void {
    this.isRunBusy = isRunBusy;
    this.applyItem = applyItem;
  }

  private ensureState(conversationId: string): ConversationGateState {
    const existing: ConversationGateState | undefined = this.states.get(conversationId);
    if (existing !== undefined) return existing;
    const created: ConversationGateState = {
      queue: [],
      flushing: false,
      flushPromise: null,
      inFlightDedupKey: null,
      activeRevealLeases: new Map<number, ReturnType<typeof setTimeout> | null>(),
      pendingHandoffTimer: null,
    };
    this.states.set(conversationId, created);
    return created;
  }

  private clearHandoffTimer(state: ConversationGateState): void {
    if (state.pendingHandoffTimer !== null) {
      clearTimeout(state.pendingHandoffTimer);
      state.pendingHandoffTimer = null;
    }
  }

  private cleanupIfIdle(conversationId: string): void {
    const state: ConversationGateState | undefined = this.states.get(conversationId);
    if (state === undefined) return;
    if (state.queue.length === 0 && !state.flushing && state.inFlightDedupKey === null
      && state.activeRevealLeases.size === 0 && state.pendingHandoffTimer === null) {
      this.states.delete(conversationId);
    }
  }

  isConversationRevealing(conversationId: string): boolean {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return false;
    const state: ConversationGateState | undefined = this.states.get(cleanId);
    if (state === undefined) return false;
    return state.activeRevealLeases.size > 0 || state.pendingHandoffTimer !== null;
  }

  isConversationBusy(conversationId: string): boolean {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return false;
    if (this.isRunBusy !== null && this.isRunBusy(cleanId)) return true;
    return this.isConversationRevealing(cleanId);
  }

  /**
   * 桥接流式结束 emit 到 ArkUI 下一帧挂载新 ParagraphBubbleCard 的短暂窗口，超时自动放行防卡死。
   */
  beginPendingRevealHandoff(
    conversationId: string,
    timeoutMs: number = DEFAULT_REVEAL_HANDOFF_TIMEOUT_MS,
  ): void {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return;
    const state: ConversationGateState = this.ensureState(cleanId);
    this.clearHandoffTimer(state);
    const delay: number = timeoutMs > 0 ? timeoutMs : 1;
    state.pendingHandoffTimer = setTimeout((): void => {
      state.pendingHandoffTimer = null;
      this.notifyConversationIdle(cleanId);
    }, delay);
  }

  /**
   * 登记整段气泡揭示租约（ParagraphBubbleCard 出现到淡入动画结束）；带安全超时兜底防永不结束。
   */
  beginBubbleReveal(
    conversationId: string,
    safetyTimeoutMs: number = DEFAULT_BUBBLE_REVEAL_SAFETY_MS,
  ): number {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return 0;
    const state: ConversationGateState = this.ensureState(cleanId);
    this.clearHandoffTimer(state);
    const leaseId: number = ++this.nextLeaseId;
    const timer: ReturnType<typeof setTimeout> | null = safetyTimeoutMs > 0
      ? setTimeout((): void => {
        this.endBubbleReveal(cleanId, leaseId);
      }, safetyTimeoutMs)
      : null;
    state.activeRevealLeases.set(leaseId, timer);
    return leaseId;
  }

  endBubbleReveal(conversationId: string, leaseId: number): void {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0 || leaseId <= 0) return;
    const state: ConversationGateState | undefined = this.states.get(cleanId);
    if (state === undefined || !state.activeRevealLeases.has(leaseId)) return;
    const timer: ReturnType<typeof setTimeout> | null = state.activeRevealLeases.get(leaseId) ?? null;
    if (timer !== null) clearTimeout(timer);
    state.activeRevealLeases.delete(leaseId);
    this.notifyConversationIdle(cleanId);
  }

  /**
   * 切离对话、页面隐藏、退后台或删除对话时立即释放该对话的揭示态并冲刷已就绪的暂存结果。
   */
  clearConversationRevealState(conversationId: string): void {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return;
    const state: ConversationGateState | undefined = this.states.get(cleanId);
    if (state === undefined) return;
    this.clearHandoffTimer(state);
    state.activeRevealLeases.forEach((timer: ReturnType<typeof setTimeout> | null): void => {
      if (timer !== null) clearTimeout(timer);
    });
    state.activeRevealLeases.clear();
    this.notifyConversationIdle(cleanId);
  }

  async deliverOrQueue(
    item: ConversationHandoffItem,
    kv: KeyValueStore,
  ): Promise<ReturnResultDeliveryStatus> {
    const targetId: string = item.targetConversationId?.trim() ?? '';
    if (item.kind !== 'return_result' || targetId.length === 0
      || !item.pairedDeviceId || item.targetDeviceId !== item.pairedDeviceId) {
      return 'applied';
    }
    const dedupKey: string = returnResultDedupKey(item);
    const existing: ConversationGateState | undefined = this.states.get(targetId);
    if (existing !== undefined) {
      if (existing.inFlightDedupKey === dedupKey) return 'queued';
      for (let i: number = 0; i < existing.queue.length; i++) {
        if (existing.queue[i].dedupKey === dedupKey) return 'queued';
      }
    }

    const hasPriorQueueOrFlush: boolean = existing !== undefined
      && (existing.flushing || existing.queue.length > 0);
    if (this.isConversationBusy(targetId) || hasPriorQueueOrFlush) {
      const ensured: ConversationGateState = this.ensureState(targetId);
      ensured.queue.push({ dedupKey, item, kv });
      if (!this.isConversationBusy(targetId) && !ensured.flushing) {
        this.flushConversation(targetId).catch((): void => {});
      }
      return 'queued';
    }

    if (this.applyItem === null) return 'failed';
    const ensured: ConversationGateState = this.ensureState(targetId);
    ensured.flushing = true;
    ensured.inFlightDedupKey = dedupKey;
    try {
      const ok: boolean = await this.applyItem(item, kv);
      return ok ? 'applied' : 'failed';
    } catch (_e) {
      return 'failed';
    } finally {
      ensured.flushing = false;
      ensured.inFlightDedupKey = null;
      if (ensured.queue.length > 0 && !this.isConversationBusy(targetId)) {
        this.flushConversation(targetId).catch((): void => {});
      } else {
        this.cleanupIfIdle(targetId);
      }
    }
  }

  notifyConversationIdle(conversationId: string): void {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0) return;
    const state: ConversationGateState | undefined = this.states.get(cleanId);
    if (state === undefined) return;
    if (state.queue.length > 0 && !this.isConversationBusy(cleanId)) {
      this.flushConversation(cleanId).catch((): void => {});
    } else {
      this.cleanupIfIdle(cleanId);
    }
  }

  flushConversation(conversationId: string): Promise<void> {
    const cleanId: string = conversationId.trim();
    if (cleanId.length === 0 || this.applyItem === null) return Promise.resolve();
    const state: ConversationGateState | undefined = this.states.get(cleanId);
    if (state === undefined) return Promise.resolve();
    if (state.flushing) return state.flushPromise ?? Promise.resolve();
    if (state.queue.length === 0 || this.isConversationBusy(cleanId)) return Promise.resolve();

    const applier: ReturnResultApplier = this.applyItem;
    state.flushing = true;
    let promise: Promise<void> | null = null;
    promise = (async (): Promise<void> => {
      try {
        while (state.queue.length > 0) {
          if (this.isConversationBusy(cleanId)) break;
          const next: QueuedReturnResultEntry | undefined = state.queue.shift();
          if (next === undefined) break;
          state.inFlightDedupKey = next.dedupKey;
          try {
            await applier(next.item, next.kv);
          } catch (_e) {
            // Apply failed before ACK; cloud retains the handoff for redelivery.
          } finally {
            state.inFlightDedupKey = null;
          }
        }
      } finally {
        state.flushing = false;
        state.inFlightDedupKey = null;
        if (state.flushPromise === promise) state.flushPromise = null;
        if (state.queue.length > 0 && !this.isConversationBusy(cleanId)) {
          this.flushConversation(cleanId).catch((): void => {});
        } else {
          this.cleanupIfIdle(cleanId);
        }
      }
    })();
    state.flushPromise = promise;
    return promise;
  }

  flushAllIdle(): void {
    const ids: string[] = Array.from(this.states.keys());
    for (let i: number = 0; i < ids.length; i++) {
      this.notifyConversationIdle(ids[i]);
    }
  }

  pendingCount(conversationId?: string): number {
    if (conversationId !== undefined) {
      return this.states.get(conversationId.trim())?.queue.length ?? 0;
    }
    let total: number = 0;
    this.states.forEach((state: ConversationGateState): void => {
      total += state.queue.length;
    });
    return total;
  }

  reset(): void {
    this.states.forEach((state: ConversationGateState): void => {
      this.clearHandoffTimer(state);
      state.activeRevealLeases.forEach((timer: ReturnType<typeof setTimeout> | null): void => {
        if (timer !== null) clearTimeout(timer);
      });
      state.activeRevealLeases.clear();
    });
    this.states.clear();
  }
}

const sharedReturnResultTimingGate: ReturnResultTimingGateController = new ReturnResultTimingGateController();

export const getReturnResultTimingGate = (): ReturnResultTimingGateController => sharedReturnResultTimingGate;
