interface ReceiptStore {
  get(key: string): Promise<string | null>;
  put(key: string, value: string): Promise<void>;
}

export const RECEIPT_TTL_MS: number = 24 * 60 * 60 * 1000;

export interface DeviceReceipt {
  conversationId: string;
  messageId: string;
  source: string;
  status: 'completed' | 'failed';
  summary: string;
}

export const receiptReport = (receipt: DeviceReceipt): string => {
  const body = receipt.summary.trim();
  const summary = body.length > 700 ? body.slice(0, 700) + '…完整内容已在对话中。' : body;
  return receipt.source.trim().slice(0, 80) + (receipt.status === 'failed' ? '处理失败。' : '已回传结果。') + summary;
};

interface PendingReceipt {
  messageId: string;
  report: string;
  failedEpoch?: number;
}

// The persisted message ID already includes the canonical roundtrip, handoff or call ID.
export class VoiceReceiptQueue {
  private seen: Set<string> = new Set<string>();
  private pending: PendingReceipt[] = [];
  private sending: PendingReceipt | null = null;
  private sendingEpoch: number = -1;

  enqueue(activeConversationId: string, receipt: DeviceReceipt): boolean {
    if (!activeConversationId || activeConversationId !== receipt.conversationId) return false;
    if (!this.seen.has(receipt.messageId)
      && !this.pending.some((item: PendingReceipt): boolean => item.messageId === receipt.messageId)) {
      this.pending.push({ messageId: receipt.messageId, report: receiptReport(receipt) });
    }
    return true;
  }

  take(ready: boolean): string | undefined {
    if (!ready || this.sending !== null) return undefined;
    const item = this.pending.shift();
    if (item === undefined) return undefined;
    this.seen.add(item.messageId);
    return item.report;
  }

  // Keep failed sends for reconnect without repeatedly sending or blocking other receipts.
  beginSend(ready: boolean, epoch: number): string | undefined {
    if (!ready) return undefined;
    if (this.sending !== null) {
      if (this.sendingEpoch === epoch) return undefined;
      this.sending = null;
      this.sendingEpoch = -1;
    }
    const item = this.pending.find((entry: PendingReceipt): boolean => entry.failedEpoch !== epoch);
    if (item === undefined) return undefined;
    this.sending = item;
    this.sendingEpoch = epoch;
    return item.report;
  }

  finishSend(epoch: number, sent: boolean): void {
    const item = this.sending;
    if (item === null || this.sendingEpoch !== epoch) return;
    if (sent) {
      this.seen.add(item.messageId);
      const index = this.pending.indexOf(item);
      if (index >= 0) this.pending.splice(index, 1);
    } else {
      item.failedEpoch = epoch;
    }
    this.sending = null;
    this.sendingEpoch = -1;
  }

  abortInFlight(): void {
    this.sending = null;
    this.sendingEpoch = -1;
  }
}

interface AwaitingReturn {
  roundtripId: string;
  conversationId: string;
  deviceId: string;
  expiresAt: number;
}

// Caller serializes read/modify/write under the same KV lock. Prune expired requests on either operation.
export const AWAITING_RETURNS_KEY = 'xdev_awaiting_returns_v1';
export const updateAwaitingReturn = async (
  kv: ReceiptStore, action: 'track' | 'consume', roundtripId: string, conversationId: string,
  deviceId: string, now: number = Date.now(),
): Promise<boolean> => {
  const raw = await kv.get(AWAITING_RETURNS_KEY);
  let entries: AwaitingReturn[] = [];
  if (raw) {
    try {
      const parsed: AwaitingReturn[] = JSON.parse(raw) as AwaitingReturn[];
      if (Array.isArray(parsed)) entries = parsed;
    } catch (_e) {
      entries = [];
    }
  }
  const live = entries.filter((entry: AwaitingReturn): boolean => entry.expiresAt > now);
  const remaining = live.filter((entry: AwaitingReturn): boolean => entry.roundtripId !== roundtripId
    || entry.conversationId !== conversationId || entry.deviceId !== deviceId);
  const matched = live.length !== remaining.length;
  if (action === 'track') remaining.push({ roundtripId, conversationId, deviceId, expiresAt: now + RECEIPT_TTL_MS });
  if (action === 'track' || remaining.length !== entries.length) {
    await kv.put(AWAITING_RETURNS_KEY, JSON.stringify(remaining));
  }
  return matched;
};
