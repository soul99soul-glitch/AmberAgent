import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ReturnResultTimingGateController,
  returnResultDedupKey,
  hasPendingParagraphBubbleReveal,
  makeConversation,
  makeUIMessage,
  toMessageNode,
  createMemoryKeyValueStore,
  type ConversationHandoffItem,
} from '../main/ets/index.ts';

const makeReturnResult = (overrides: Partial<ConversationHandoffItem> = {}): ConversationHandoffItem => ({
  id: overrides.id ?? 'ho-ret-1',
  kind: 'return_result',
  roundtripId: overrides.roundtripId,
  autoReturn: false,
  host: 'local',
  sourceDeviceId: 'dev-xiaomi',
  sourceDeviceName: '小米手机',
  sourcePlatform: 'android',
  targetDeviceId: 'dev-harmony',
  pairedDeviceId: 'dev-harmony',
  targetConversationId: overrides.targetConversationId ?? 'conv-c',
  summary: overrides.summary ?? '小米的回复',
  messages: overrides.messages ?? [{ role: 'assistant', text: overrides.summary ?? '小米的回复' }],
  recentMessages: overrides.recentMessages ?? [{ role: 'assistant', text: overrides.summary ?? '小米的回复' }],
  createdAtMs: overrides.createdAtMs ?? Date.now(),
  expiresAtMs: overrides.expiresAtMs ?? (Date.now() + 60_000),
});

test('returnResultDedupKey prefers normalized roundtripId and falls back to handoffId', () => {
  assert.equal(returnResultDedupKey(makeReturnResult({ id: 'ho-1', roundtripId: '  rt-1  ' })), 'rt-1');
  assert.equal(returnResultDedupKey(makeReturnResult({ id: ' ho-2 ', roundtripId: '   ' })), 'ho-2');
  assert.equal(returnResultDedupKey(makeReturnResult({ id: 'ho-3', roundtripId: undefined })), 'ho-3');
});

test('hasPendingParagraphBubbleReveal accurately detects unrevealed trailing bubble on stream end', () => {
  const mkConv = (msgId: string, role: 'user' | 'assistant', text: string) => makeConversation(
    'conv-1',
    [toMessageNode(makeUIMessage(role, [{ type: 'text', text, metadata: null }], { id: msgId }))],
    { assistantId: 'asst-1' },
  );

  // Plain assistant text (no <amber-split/>): hidden during streaming=true, revealed on streaming=false
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m1', 'assistant', '我已经发给小米了，等它回复。')), true);
  // Multi-bubble with unclosed trailing segment after <amber-split/>
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m2', 'assistant', '第一段\n<amber-split/>\n第二段总结')), true);
  // Trailing segment already closed by <amber-split/>
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m3', 'assistant', '第一段\n<amber-split/>\n')), false);
  // User message / empty text / widget syntax / incoming return_result message
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m4', 'user', '发消息给小米')), false);
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m5', 'assistant', '   ')), false);
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('m6', 'assistant', '```widget\n<div>hi</div>\n```'), true), false);
  assert.equal(hasPendingParagraphBubbleReveal(mkConv('xdev-return-rt-1', 'assistant', '来自小米的回复')), false);
  assert.equal(hasPendingParagraphBubbleReveal(null), false);
});

test('timing gate queues busy conversation with dedup, unblocks idle conversations, and flushes FIFO after both run and reveal end', async () => {
  const busyRuns = new Set<string>(['conv-c']);
  const applied: string[] = [];
  const kv = createMemoryKeyValueStore();
  const gate = new ReturnResultTimingGateController(
    (id: string): boolean => busyRuns.has(id),
    async (item: ConversationHandoffItem): Promise<boolean> => {
      applied.push(`${item.targetConversationId}:${item.id}:${item.roundtripId ?? ''}`);
      return true;
    },
  );

  // 1. conv-c is busy -> staged, not applied, deduplicated by roundtripId and by handoffId
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-1', roundtripId: 'rt-1', targetConversationId: 'conv-c' }), kv), 'queued');
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-1-retry', roundtripId: 'rt-1', targetConversationId: 'conv-c' }), kv), 'queued');
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-2', roundtripId: undefined, targetConversationId: 'conv-c' }), kv), 'queued');
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-2', roundtripId: undefined, targetConversationId: 'conv-c' }), kv), 'queued');
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-3', roundtripId: 'rt-3', targetConversationId: 'conv-c' }), kv), 'queued');

  assert.equal(gate.pendingCount('conv-c'), 3);
  assert.deepEqual(applied, []);

  // 2. Idle conversation conv-d is NOT blocked even while conv-c is busy
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-d', roundtripId: 'rt-d', targetConversationId: 'conv-d' }), kv), 'applied');
  assert.deepEqual(applied, ['conv-d:ho-d:rt-d']);

  // 3. conv-c finishes active run, but paragraph bubble reveal is still active (handoff -> 2 bubble leases)
  gate.beginPendingRevealHandoff('conv-c', 5000);
  busyRuns.delete('conv-c');
  gate.notifyConversationIdle('conv-c');
  await gate.flushConversation('conv-c');
  assert.equal(gate.pendingCount('conv-c'), 3);
  assert.equal(applied.length, 1);

  const lease1 = gate.beginBubbleReveal('conv-c', 5000);
  const lease2 = gate.beginBubbleReveal('conv-c', 5000);
  gate.endBubbleReveal('conv-c', lease1);
  // Still 1 active reveal lease -> must not flush yet
  assert.equal(gate.isConversationRevealing('conv-c'), true);
  assert.equal(gate.pendingCount('conv-c'), 3);

  // Release final reveal lease -> immediately flushes FIFO
  gate.endBubbleReveal('conv-c', lease2);
  await gate.flushConversation('conv-c');
  assert.equal(gate.pendingCount('conv-c'), 0);
  assert.deepEqual(applied, [
    'conv-d:ho-d:rt-d',
    'conv-c:ho-1:rt-1',
    'conv-c:ho-2:',
    'conv-c:ho-3:rt-3',
  ]);
  gate.reset();
});

test('timing gate safety timeout and clearConversationRevealState prevent reveal deadlocks', async () => {
  const applied: string[] = [];
  const kv = createMemoryKeyValueStore();
  const gate = new ReturnResultTimingGateController(
    (): boolean => false,
    async (item: ConversationHandoffItem): Promise<boolean> => {
      applied.push(item.id);
      return true;
    },
  );

  // Case A: safety timeout on reveal lease releases and flushes automatically
  gate.beginBubbleReveal('conv-timeout', 25);
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-t1', targetConversationId: 'conv-timeout' }), kv), 'queued');
  assert.deepEqual(applied, []);
  await new Promise<void>((resolve) => setTimeout(resolve, 60));
  await gate.flushConversation('conv-timeout');
  assert.deepEqual(applied, ['ho-t1']);

  // Case B: clearConversationRevealState (switching away) flushes immediately
  gate.beginPendingRevealHandoff('conv-switch', 5000);
  gate.beginBubbleReveal('conv-switch', 5000);
  assert.equal(await gate.deliverOrQueue(makeReturnResult({ id: 'ho-s1', targetConversationId: 'conv-switch' }), kv), 'queued');
  assert.deepEqual(applied, ['ho-t1']);
  gate.clearConversationRevealState('conv-switch');
  await gate.flushConversation('conv-switch');
  assert.deepEqual(applied, ['ho-t1', 'ho-s1']);
  gate.reset();
});

test('timing gate pauses mid-flush if conversation becomes busy again and resumes on next idle', async () => {
  let busy = true;
  const applied: string[] = [];
  const kv = createMemoryKeyValueStore();
  const gate = new ReturnResultTimingGateController(
    (id: string): boolean => id === 'conv-c' && busy,
    async (item: ConversationHandoffItem): Promise<boolean> => {
      applied.push(item.id);
      if (item.id === 'ho-a') {
        // Simulate a new turn starting right after first item finishes
        busy = true;
      }
      return true;
    },
  );

  await gate.deliverOrQueue(makeReturnResult({ id: 'ho-a', roundtripId: 'rt-a', targetConversationId: 'conv-c' }), kv);
  await gate.deliverOrQueue(makeReturnResult({ id: 'ho-b', roundtripId: 'rt-b', targetConversationId: 'conv-c' }), kv);
  busy = false;
  await gate.flushConversation('conv-c');

  // ho-a flushed, then ho-b stayed queued because conv-c became busy again
  assert.deepEqual(applied, ['ho-a']);
  assert.equal(gate.pendingCount('conv-c'), 1);

  busy = false;
  gate.notifyConversationIdle('conv-c');
  await gate.flushConversation('conv-c');
  assert.deepEqual(applied, ['ho-a', 'ho-b']);
  assert.equal(gate.pendingCount('conv-c'), 0);
  gate.reset();
});
