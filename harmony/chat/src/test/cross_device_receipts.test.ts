import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createMemoryKeyValueStore } from '../main/ets/chat/kv_store.ts';
import { RECEIPT_TTL_MS, updateAwaitingReturn, VoiceReceiptQueue } from '../main/ets/chat/cross_device_receipts.ts';
import { buildCodexRealtimeInstructions } from '../main/ets/voice/codex_realtime_protocol.ts';
import { buildGeminiLiveInstructions } from '../main/ets/voice/gemini_live_protocol.ts';
import { buildChatTimelineRows } from '../main/ets/chat/timeline_rows.ts';
import { projectAssistantTurns } from '../main/ets/chat/turn_tool_grouping.ts';
import { formatAssistantSenderLabel } from '../main/ets/chat/cloud_dialogue_contract.ts';
import { makeAssistantMessage } from '../main/ets/chat/message.ts';
import { toMessageNode } from '../main/ets/chat/conversation.ts';

test('only the matching device and conversation consume the roundtrip once within TTL', async () => {
  const kv = createMemoryKeyValueStore();
  await updateAwaitingReturn(kv, 'track', 'rt1', 'A', 'mac', 0);
  await updateAwaitingReturn(kv, 'track', 'rt2', 'A', 'mac', 0);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'A', 'other', 1), false);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'B', 'mac', 1), false);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'A', 'mac', 2), true);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'A', 'mac', 3), false);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt2', 'A', 'mac', RECEIPT_TTL_MS), false);
});

test('busy voice keeps bounded FIFO receipts and suppresses replay even after playback', () => {
  const queue = new VoiceReceiptQueue();
  const first = { conversationId: 'A', messageId: 'xdev-call-1', source: 'Mac',
    status: 'completed' as const, summary: '文'.repeat(900) };
  queue.enqueue('A', first);
  queue.enqueue('A', { ...first, messageId: 'xdev-return-2', summary: '第二条' });
  assert.equal(queue.take(false), undefined);
  assert.match(queue.take(true)!, /^Mac已回传结果。文{700}…完整内容已在对话中。$/);
  queue.enqueue('A', first);
  assert.equal(queue.take(true), 'Mac已回传结果。第二条');
  assert.equal(queue.take(true), undefined);
});

test('source changes break assistant turns and invalidate an otherwise unchanged row', () => {
  const messages = [null, 'device:iPhone', 'device:iPhone', 'device:M261DB', 'mac-gateway', null]
    .map(modelId => ({ ...makeAssistantMessage('回执'), modelId }));
  assert.deepEqual(projectAssistantTurns(messages).map(p => p.isAssistantContinuation),
    [false, false, true, false, false, false]);
  assert.equal(formatAssistantSenderLabel('赵匡胤', messages[3]), '赵匡胤·M261DB');
  const node = toMessageNode(messages[0]);
  const before = buildChatTimelineRows([node]);
  const after = buildChatTimelineRows([{ ...node, messages: [{ ...messages[0], modelId: 'device:Mac' }] }], before);
  assert.equal(after[0].displayRevision, before[0].displayRevision + 1);
});

test('both live engines delegate peer requests and expect automatic call receipts', () => {
  for (const prompt of [buildCodexRealtimeInstructions('Amber'), buildGeminiLiveInstructions('Amber', '')]) {
    assert.match(prompt, /当前位置.*附近地点.*导航.*打车.*delegate_to_main_brain.*get_current_location/);
    assert.match(prompt, /查询在线设备.*最新跨端回执.*delegate_to_main_brain/);
    assert.match(prompt, /异步回执会自动推送到当前通话/);
  }
});

test('realtime confirms once, defers failed sends to reconnect and allows other receipts', () => {
  const queue = new VoiceReceiptQueue();
  const first = { conversationId: 'A', messageId: '1', source: 'Mac', status: 'completed' as const, summary: '甲' };
  queue.enqueue('A', first);
  assert.match(queue.beginSend(true, 1)!, /甲/);
  queue.enqueue('A', first);
  queue.enqueue('A', { ...first, messageId: '2', summary: '乙' });
  assert.equal(queue.beginSend(true, 1), undefined);
  queue.finishSend(1, false);
  assert.match(queue.beginSend(true, 1)!, /乙/);
  queue.finishSend(1, true);
  assert.equal(queue.beginSend(true, 1), undefined);
  assert.match(queue.beginSend(true, 2)!, /甲/);
  queue.finishSend(2, true);
  queue.enqueue('A', first);
  assert.equal(queue.beginSend(true, 3), undefined);
});

test('orphaned in-flight send never deadlocks reconnect and stale finishSend is ignored', () => {
  const queue = new VoiceReceiptQueue();
  const first = { conversationId: 'A', messageId: '1', source: 'Mac', status: 'completed' as const, summary: '甲' };
  const second = { conversationId: 'A', messageId: '2', source: 'Mac', status: 'completed' as const, summary: '乙' };
  queue.enqueue('A', first);
  queue.enqueue('A', second);
  assert.match(queue.beginSend(true, 1)!, /甲/);
  // Transport drops before epoch 1 settles; reconnect advances to epoch 2.
  queue.abortInFlight();
  assert.match(queue.beginSend(true, 2)!, /甲/);
  // Late rejection/resolution from epoch 1 must not corrupt epoch 2's in-flight send.
  queue.finishSend(1, false);
  queue.finishSend(1, true);
  assert.equal(queue.beginSend(true, 2), undefined);
  queue.finishSend(2, true);
  assert.match(queue.beginSend(true, 2)!, /乙/);
  queue.finishSend(2, true);
  assert.equal(queue.beginSend(true, 2), undefined);
});

test('corrupted awaiting-returns KV value recovers safely without throwing', async () => {
  const kv = createMemoryKeyValueStore();
  await kv.put('xdev_awaiting_returns_v1', '{broken-json');
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'A', 'mac', 10), false);
  assert.equal(await updateAwaitingReturn(kv, 'track', 'rt1', 'A', 'mac', 10), false);
  assert.equal(await updateAwaitingReturn(kv, 'consume', 'rt1', 'A', 'mac', 20), true);
});
