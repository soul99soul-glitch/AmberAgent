import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import {
  makeVoiceCallTranscriptMetadata,
  makeVoiceCallSummaryMetadata,
  makeVoiceCallSummaryText,
  readVoiceCallMeta,
  isVoiceCallTranscriptMessage,
  isVoiceCallSummaryMessage,
  computeVoiceCallTurnCount,
  buildVoiceCallPreviewLines,
  buildVoiceCallTranscriptEntriesForCall,
  projectVoiceCallTimeline,
} from '../main/ets/voice/voice_call_record.ts';
import { buildCodexRealtimeInitialItems } from '../main/ets/voice/codex_realtime_protocol.ts';
import { makeUIMessage, toText } from '../main/ets/chat/message.ts';
import type { MessageChunk, UIMessage } from '../main/ets/chat/message.ts';
import { serializeUIMessage, parseUIMessage } from '../main/ets/chat/serialize.ts';
import { normalizeProviderMessages } from '../main/ets/chat/inbound_turn_triage.ts';
import { assembleInternalMessages } from '../main/ets/chat/context_assembly.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';
import { makeConversation, toMessageNode, currentMessages } from '../main/ets/chat/conversation.ts';
import { createMemoryConversationStore, runChatTurn } from '../main/ets/chat/chat_turn.ts';
import type { ChatStreamProvider, ChatTurnDeps } from '../main/ets/chat/chat_turn.ts';
import { buildChatTimelineRows } from '../main/ets/chat/timeline_rows.ts';

const transcriptMsg = (
  id: string,
  role: 'user' | 'assistant',
  text: string,
  callId: string,
  createdAt: string,
): UIMessage => makeUIMessage(role, [{
  type: 'text',
  text,
  metadata: makeVoiceCallTranscriptMetadata(callId, 'codex_realtime'),
}], { id, createdAt, finishedAt: createdAt });

const summaryMsg = (
  id: string,
  callId: string,
  durationSeconds: number,
  startedAt: string,
  endedAt: string,
): UIMessage => makeUIMessage('assistant', [{
  type: 'text',
  text: makeVoiceCallSummaryText(durationSeconds),
  metadata: makeVoiceCallSummaryMetadata({
    callId,
    durationSeconds,
    engineMode: 'codex_realtime',
    startedAt,
    endedAt,
  }),
}], { id, createdAt: endedAt, finishedAt: endedAt });

describe('VoiceCallRecord — Call Card Projection, Detail Entries & Context Preservation', () => {
  it('collapses N spoken rounds into 1 call card while keeping main-brain delegation reply as normal bubble and exposing all N rounds in detail', () => {
    const callId = 'call_n_rounds';
    const messages: UIMessage[] = [
      // Historical legacy fragmented bubbles (no voice_call_id) must remain untouched
      makeUIMessage('user', [{ type: 'text', text: '旧碎片1', metadata: null }], { id: 'legacy_1', createdAt: '2026-12-01T10:00:00.000Z' }),
      makeUIMessage('user', [{ type: 'text', text: '旧碎片2', metadata: null }], { id: 'legacy_2', createdAt: '2026-12-01T10:00:01.000Z' }),
      // Round 1: user asks -> triggers main-brain delegation formal reply
      transcriptMsg('u1', 'user', '帮我查一下上海明天天气怎么样，顺便看看要不要带伞出门', callId, '2026-12-01T12:00:01.000Z'),
      makeUIMessage('assistant', [{ type: 'text', text: '明天上海多云转晴，最高 22°C，降水概率 10%，无需带伞。', metadata: null }], {
        id: 'del_reply_1',
        modelId: 'claude-main',
        createdAt: '2026-12-01T12:00:04.000Z',
        finishedAt: '2026-12-01T12:00:05.000Z',
      }),
      // Round 2
      transcriptMsg('u2', 'user', '那周末呢？', callId, '2026-12-01T12:00:15.000Z'),
      transcriptMsg('a2', 'assistant', '周末有小雨，出门最好带把折叠伞。', callId, '2026-12-01T12:00:18.000Z'),
      // Round 3
      transcriptMsg('u3', 'user', '好，知道了，先挂了。', callId, '2026-12-01T12:00:40.000Z'),
      transcriptMsg('a3', 'assistant', '好的，回头见。', callId, '2026-12-01T12:00:43.000Z'),
      // End-of-call summary marker
      summaryMsg('sum_1', callId, 65, '2026-12-01T12:00:00.000Z', '2026-12-01T12:01:05.000Z'),
    ];

    // While call is active: spoken transcripts hidden, NO card emitted yet, delegation reply & legacy bubbles visible
    const activeProj = projectVoiceCallTimeline(messages.slice(0, -1), callId, 'Amber');
    assert.equal(activeProj.cardsByIndex.size, 0);
    assert.equal(activeProj.hiddenIndices.has(0), false); // legacy_1 visible
    assert.equal(activeProj.hiddenIndices.has(1), false); // legacy_2 visible
    assert.equal(activeProj.hiddenIndices.has(3), false); // delegation reply visible
    assert.equal(activeProj.hiddenIndices.has(2), true);  // u1 hidden
    assert.equal(activeProj.hiddenIndices.has(4), true);  // u2 hidden
    assert.equal(activeProj.hiddenIndices.has(5), true);  // a2 hidden

    // After call ends: strictly 1 call card + delegation reply + untouched legacy bubbles
    const endedProj = projectVoiceCallTimeline(messages, '', 'Amber');
    assert.equal(endedProj.cardsByIndex.size, 1);
    assert.equal(endedProj.hiddenIndices.has(0), false);
    assert.equal(endedProj.hiddenIndices.has(1), false);
    assert.equal(endedProj.hiddenIndices.has(3), false);

    const card = endedProj.cardsByIndex.get(8);
    assert.ok(card !== undefined);
    assert.equal(card.callId, callId);
    assert.equal(card.durationSeconds, 65);
    assert.equal(card.turnCount, 3);
    // Preview has strictly <= 2 truncated lines from original transcript (no model summary)
    assert.equal(card.previewLines.length, 2);
    assert.ok(card.previewLines[0].startsWith('我：帮我查一下上海明天天气'));
    assert.equal(card.previewLines[1], '我：那周末呢？');
    // Detail entries contain ALL spoken utterances from all 3 rounds in chronological order
    assert.equal(card.entries.length, 5);
    assert.deepEqual(
      card.entries.map((e) => `${e.role}:${e.text}`),
      [
        'user:帮我查一下上海明天天气怎么样，顺便看看要不要带伞出门',
        'user:那周末呢？',
        'assistant:周末有小雨，出门最好带把折叠伞。',
        'user:好，知道了，先挂了。',
        'assistant:好的，回头见。',
      ],
    );

    // Full-conversation helper returns the exact same 5 chronological entries
    const fullEntries = buildVoiceCallTranscriptEntriesForCall(messages, callId);
    assert.equal(fullEntries.length, 5);
    assert.equal(computeVoiceCallTurnCount(fullEntries), 3);

    // buildChatTimelineRows must keep isLastAssistant on the last visible assistant bubble (del_reply_1), not hidden summary
    const rows = buildChatTimelineRows(messages.map(toMessageNode));
    assert.equal(rows[3].isLastAssistant, true);
    assert.equal(rows[8].isLastAssistant, false);
  });

  it('truncates preview lines cleanly without mutating full detail text and round-trips metadata via serializeUIMessage/parseUIMessage', () => {
    const callId = 'call_preview';
    const longText = '这是一句很长很长的口语转写内容用于验证通话卡片预览行会被干净地截断到单行长度而不会影响详情弹窗里的完整原文展示效果';
    const u = transcriptMsg('u_long', 'user', longText, callId, '2026-12-01T12:00:01.000Z');
    const a = transcriptMsg('a_reply', 'assistant', '收到，已经记下来了。\n第二行内容。', callId, '2026-12-01T12:00:05.000Z');
    const s = summaryMsg('s_long', callId, 12, '2026-12-01T12:00:00.000Z', '2026-12-01T12:00:12.000Z');

    // Persistence round-trip (no new table, uses existing UIMessagePartText.metadata)
    const parsedU = parseUIMessage(serializeUIMessage(u), () => '2026-12-01T12:00:01.000Z');
    const parsedS = parseUIMessage(serializeUIMessage(s), () => '2026-12-01T12:00:12.000Z');
    assert.equal(isVoiceCallTranscriptMessage(parsedU), true);
    assert.equal(isVoiceCallSummaryMessage(parsedS), true);
    assert.equal(readVoiceCallMeta(parsedU)?.callId, callId);
    assert.equal(readVoiceCallMeta(parsedS)?.durationSeconds, 12);

    const preview = buildVoiceCallPreviewLines([
      { messageId: u.id, role: 'user', text: longText, createdAt: u.createdAt },
      { messageId: a.id, role: 'assistant', text: toText(a), createdAt: a.createdAt },
    ], 'Amber', 2, 24);
    assert.equal(preview.length, 2);
    assert.ok(preview[0].endsWith('…'));
    assert.ok(Array.from(preview[0]).length <= 24);
    assert.equal(preview[1].includes('\n'), false);
  });

  it('preserves all voice transcripts in subsequent main-brain text conversation context while excluding summary markers', async () => {
    const callId = 'call_ctx';
    const history: UIMessage[] = [
      transcriptMsg('vc_u1', 'user', '我下周三要去杭州出差', callId, '2026-12-01T12:00:01.000Z'),
      transcriptMsg('vc_a1', 'assistant', '好的，记下你下周三去杭州出差。', callId, '2026-12-01T12:00:03.000Z'),
      summaryMsg('vc_sum', callId, 30, '2026-12-01T12:00:00.000Z', '2026-12-01T12:00:30.000Z'),
    ];

    // 1. normalizeProviderMessages keeps transcripts, drops summary card marker
    const normalized = normalizeProviderMessages(history);
    assert.equal(normalized.length, 2);
    assert.equal(toText(normalized[0]), '我下周三要去杭州出差');
    assert.equal(toText(normalized[1]), '好的，记下你下周三去杭州出差。');

    // 2. assembleInternalMessages keeps transcripts, drops summary card marker
    const assembled = assembleInternalMessages({
      messages: history,
      assistant: makeAssistant({}),
      agentSoul: '',
      contextMessageSize: 0,
    });
    assert.ok(assembled.some((m) => m.role === 'user' && toText(m).includes('杭州出差')));
    assert.ok(assembled.some((m) => m.role === 'assistant' && toText(m).includes('记下你下周三去杭州出差')));
    assert.equal(assembled.some((m) => isVoiceCallSummaryMessage(m)), false);

    // 3. buildCodexRealtimeInitialItems keeps transcripts, skips summary marker
    const initialItems = buildCodexRealtimeInitialItems(history);
    assert.equal(initialItems.length, 2);
    assert.equal(initialItems[0].text, '我下周三要去杭州出差');
    assert.equal(initialItems[1].text, '好的，记下你下周三去杭州出差。');

    // 4. Subsequent text turn via runChatTurn sends voice call transcripts to the LLM provider
    const seenMessages: UIMessage[][] = [];
    const provider: ChatStreamProvider = {
      streamText: async (msgs: UIMessage[], onChunk: (chunk: MessageChunk) => void): Promise<void> => {
        seenMessages.push(msgs);
        onChunk({
          id: 'c_follow',
          model: 'main-model',
          usage: null,
          choices: [{
            index: 0,
            delta: makeUIMessage('assistant', [{ type: 'text', text: '你刚才语音里说过下周三去杭州出差。', metadata: null }]),
            message: null,
            finishReason: 'stop',
          }],
        });
      },
    };
    const conv = makeConversation('conv_followup', history.map(toMessageNode));
    const deps: ChatTurnDeps = {
      assistant: makeAssistant({ streamOutput: true }),
      inputTransformers: [],
      outputTransformers: [],
      provider,
      store: createMemoryConversationStore(),
    };
    const updated = await runChatTurn(conv, '我刚才语音里说去哪出差？', deps);
    assert.equal(seenMessages.length, 1);
    const sent = seenMessages[0];
    assert.ok(sent.some((m) => m.role === 'user' && toText(m).includes('杭州出差')));
    assert.ok(sent.some((m) => m.role === 'assistant' && toText(m).includes('记下你下周三去杭州出差')));
    assert.equal(sent.some((m) => isVoiceCallSummaryMessage(m)), false);
    assert.ok(toText(currentMessages(updated)[currentMessages(updated).length - 1]).includes('杭州出差'));
  });
});

it('tags only the cascaded spoken answer from its first live frame through persistence', async () => {
  const input = makeUIMessage('user', [{ type: 'text', text: '到了',
    metadata: makeVoiceCallTranscriptMetadata('call-1', 'cascaded') }]);
  const visible: UIMessage[] = [];
  const raw: UIMessage[] = [];
  const historical = makeUIMessage('assistant', [{ type: 'text', text: '上次的正式结果', metadata: null }]);
  const deps: ChatTurnDeps = {
    assistant: makeAssistant({ streamOutput: true }), inputTransformers: [], outputTransformers: [],
    cascadedVoiceCallId: 'call-1', store: createMemoryConversationStore(),
    onUpdate: msgs => visible.push(msgs[msgs.length - 1]),
    onRawFlushSnapshot: msgs => raw.push(msgs[msgs.length - 1]),
    provider: { streamText: async (_msgs, emit) => {
      emit({ id: 'spoken', model: 'voice', usage: null, choices: [{ index: 0,
        delta: makeUIMessage('assistant', [{ type: 'text', text: '欢迎回家', metadata: null }]),
        message: null, finishReason: 'stop' }] });
    } },
  };
  const next = await runChatTurn(makeConversation('c', [toMessageNode(historical)]), input.parts, deps);
  const messages = currentMessages(next);
  assert.ok(visible.length > 0 && raw.length > 0);
  for (const reply of [...raw, ...visible, messages[2]]) {
    assert.equal(readVoiceCallMeta(reply)?.callId, 'call-1');
  }
  assert.equal(readVoiceCallMeta(messages[0]), null);
  const regular = await runChatTurn(next, '文字追问', deps);
  assert.equal(readVoiceCallMeta(currentMessages(regular).at(-1)!), null);
});

it('counts a spoken delegation acknowledgement and its spoken result as one answer to the question', () => {
  const entries = buildVoiceCallTranscriptEntriesForCall([
    transcriptMsg('q', 'user', '查天气', 'c', ''),
    transcriptMsg('ack', 'assistant', '我看看', 'c', ''),
    transcriptMsg('result', 'assistant', '明天晴', 'c', ''),
    transcriptMsg('q2', 'user', '谢谢', 'c', ''),
  ], 'c');
  assert.equal(computeVoiceCallTurnCount(entries), 2);
});

it('publishes rich text on the final frame after a hidden cascaded transcript', async () => {
  const live: UIMessage[] = [];
  const deps: ChatTurnDeps = {
    assistant: makeAssistant({ streamOutput: true }), inputTransformers: [], outputTransformers: [],
    cascadedVoiceCallId: 'voice-rich', store: createMemoryConversationStore(), flushIntervalMs: 0,
    onUpdate: msgs => live.push(msgs[msgs.length - 1]),
    provider: { streamText: async (_msgs, emit) => {
      for (const text of ['这是资料。', '\nhttps://example.org']) {
        emit({ id: 'rich', model: 'voice', usage: null, choices: [{ index: 0,
          delta: makeUIMessage('assistant', [{ type: 'text', text, metadata: null }]),
          message: null, finishReason: null }] });
      }
    } },
  };
  const conv = await runChatTurn(makeConversation('c'), [{ type: 'text', text: '资料',
    metadata: makeVoiceCallTranscriptMetadata('voice-rich', 'cascaded') }], deps);
  assert.ok(live.length && live.every(isVoiceCallTranscriptMessage));
  const last = currentMessages(conv).at(-1)!;
  assert.ok(last.finishedAt);
  assert.equal(isVoiceCallTranscriptMessage(last), false);
  assert.match(toText(last), /example.org/);
});

it('round trips historical and structured call cards, including state-only refreshes', () => {
  const base = { callId: 'history', durationSeconds: 91, startedAt: '', endedAt: '', engineMode: 'cascaded' as const };
  const project = (metadata: ReturnType<typeof makeVoiceCallSummaryMetadata>) => {
    const message = makeUIMessage('assistant', [{ type: 'text', text: '通话', metadata }]);
    const saved = parseUIMessage(serializeUIMessage(message), () => '2026-12-16T09:00:00Z');
    return projectVoiceCallTimeline([saved!]).cardsByIndex.get(0)!;
  };
  const idle = project(makeVoiceCallSummaryMetadata(base));
  assert.equal(idle.digestStatus, 'idle');
  assert.equal(idle.title, '语音通话');
  const points = ['这是一条需要完整展示的旧版要点。'.repeat(10)];
  for (const key of ['voice_call_recap_bullets', 'summaryPoints', 'bullets']) {
    const legacy = project({ ...makeVoiceCallSummaryMetadata(base), [key]: points });
    assert.equal(legacy.digestStatus, 'ready');
    assert.equal(legacy.title, '通话纪要');
    assert.deepEqual(legacy.keyPoints, points);
    assert.equal(legacy.overview, '');
  }
  const ready = project(makeVoiceCallSummaryMetadata({ ...base, title: '确定下一版发布时间', overview: '周五发布。', keyPoints: points, actionItems: ['通知团队'], digestStatus: 'ready' }));
  assert.equal(ready.title, '确定下一版发布时间');
  assert.equal(ready.overview, '周五发布。');
  assert.deepEqual(ready.actionItems, ['通知团队']);
  assert.deepEqual(ready.recapBullets, points);
  const pending = project(makeVoiceCallSummaryMetadata({ ...base, digestStatus: 'generating' }));
  const interrupted = makeVoiceCallSummaryMetadata({ ...base, digestStatus: 'generating' });
  interrupted['voice_call_digest_session'] = 0;
  assert.equal(project(interrupted).digestStatus, 'failed');
  assert.equal(pending.digestStatus, 'generating');
  const failed = project(makeVoiceCallSummaryMetadata({ ...base, digestStatus: 'failed' }));
  assert.equal(new Set([idle, pending, failed, ready].map(card => card.signature)).size, 4);
});

it('recovers the last usable minutes after a process restart during regeneration', () => {
  const metadata = makeVoiceCallSummaryMetadata({
    callId: 'restart', durationSeconds: 60, startedAt: '', endedAt: '', engineMode: 'cascaded',
    digestStatus: 'generating', title: '确认合作方案与进度', overview: '按计划推进。', actionItems: ['周五回访'],
  });
  metadata['voice_call_digest_session'] = 0;
  const message = makeUIMessage('assistant', [{ type: 'text', text: '通话', metadata }]);
  const card = projectVoiceCallTimeline([message]).cardsByIndex.get(0)!;
  assert.equal(card.digestStatus, 'ready');
  assert.equal(card.title, '确认合作方案与进度');
  assert.equal(card.overview, '按计划推进。');
  assert.deepEqual(card.actionItems, ['周五回访']);
});
