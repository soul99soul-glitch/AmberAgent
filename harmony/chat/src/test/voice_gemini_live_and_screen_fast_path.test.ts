import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import {
  VOICE_RECAP_SINGLE_PASS_MAX_CHARS,
  resolveVoiceRecapBulletTarget,
  formatVoiceCallTranscriptForRecap,
  chunkVoiceCallTranscriptEntries,
  extractVoiceCallRecap,
  generateVoiceCallRecap, parseVoiceCallRecapLlmOutput,
} from '../main/ets/voice/voice_call_recap.ts';
import type { VoiceCallTranscriptEntry } from '../main/ets/voice/voice_call_record.ts';
import {
  makeVoiceCallTranscriptMetadata,
  makeVoiceCallSummaryMetadata,
  projectVoiceCallTimeline,
} from '../main/ets/voice/voice_call_record.ts';
import {
  GEMINI_LIVE_VOICES,
  makeVoiceSettings,
  parseVoiceSettings,
  serializeVoiceSettings,
  isRealtimeVoiceEngineMode,
} from '../main/ets/voice/voice_settings.ts';
import {
  GEMINI_LIVE_DELEGATE_TOOL_NAME,
  GeminiLiveVoiceTransport,
  buildGeminiLiveWebSocketUrl,
  buildGeminiLiveSetupMessage,
  buildGeminiLiveAudioInputMessage,
  buildGeminiLiveAudioStreamEndMessage,
  buildGeminiLiveTextInputMessage,
  buildGeminiLiveClientContentMessage,
  buildGeminiLiveToolResponseMessage,
  parseGeminiLiveServerMessage,
} from '../main/ets/voice/gemini_live_protocol.ts';
import type {
  GeminiLiveCredentials,
  GeminiLiveServerEvent,
} from '../main/ets/voice/gemini_live_protocol.ts';
import type {
  CodexRealtimeSidebandRequestSpec,
  CodexRealtimeWebSocketCallbacks,
  CodexRealtimeWebSocketConnection,
} from '../main/ets/voice/codex_realtime_protocol.ts';
import {
  HEAVY_LIST_APPS,
  HEAVY_LIST_APP_TREE_NODE_LIMIT,
  HEAVY_LIST_APP_TREE_TIMEOUT_MS,
  ACTION_WAIT_FAST_MS,
  ACTION_WAIT_MEDIUM_MS,
  ACTION_WAIT_LAUNCH_MS,
  matchHeavyListApp,
  enhanceCrossDeviceScreenCallArgs,
  resolveActionSettleWaitMs,
  isExplicitSingleStepScreenInstruction,
  tryBuildDeterministicScreenShortCircuit,
} from '../main/ets/chat/screen_fast_path.ts';
import {
  SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT,
  applyToolImageRequestBudget,
  resolveToolImageKeepRecent,
  countToolImageParts,
} from '../main/ets/chat/tool_image_budget.ts';
import { makeUIMessage, toText } from '../main/ets/chat/message.ts';
import type { MessageChunk, UIMessage, UIMessagePart } from '../main/ets/chat/message.ts';
import { makeConversation } from '../main/ets/chat/conversation.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';
import { createMemoryConversationStore } from '../main/ets/chat/chat_turn.ts';
import type { ChatStreamProvider, ChatTurnDeps } from '../main/ets/chat/chat_turn.ts';
import { runChatTurnWithTools, runToolLoopContinuation } from '../main/ets/chat/tool_loop.ts';
import { applyToolApprovalToConversation } from '../main/ets/chat/tool_approval.ts';
import { makeAgentTool, makeInputSchemaObj } from '../main/ets/chat/tool.ts';
import { assembleInternalMessages } from '../main/ets/chat/context_assembly.ts';
import { sharedVoiceCallPromptRegistry } from '../main/ets/voice/voice_call_state.ts';

const buildCallEntries = (turns: number, fillerChars: number = 0): VoiceCallTranscriptEntry[] => {
  const entries: VoiceCallTranscriptEntry[] = [];
  const pad: string = fillerChars > 0 ? '内容详情补充'.repeat(Math.ceil(fillerChars / 6)).substring(0, fillerChars) : '';
  for (let i: number = 0; i < turns; i++) {
    const minute: string = String(Math.floor(i / 2)).padStart(2, '0');
    const secU: string = String((i % 2) * 30).padStart(2, '0');
    const secA: string = String((i % 2) * 30 + 10).padStart(2, '0');
    entries.push({
      messageId: `u_${i}`,
      role: 'user',
      text: `第${i + 1}轮话题：讨论项目模块${i + 1}的推进方案${pad}`,
      createdAt: `2026-12-10T07:${minute}:${secU}.000Z`,
    });
    entries.push({
      messageId: `a_${i}`,
      role: 'assistant',
      text: `第${i + 1}轮回复：确认模块${i + 1}按优先级推进${pad}`,
      createdAt: `2026-12-10T07:${minute}:${secA}.000Z`,
    });
  }
  return entries;
};

describe('Task 1: Full-call voice recap (single-pass, Map-Reduce & failure handling)', () => {
  it('feeds entire transcript (<= 12,000 chars) to async auxiliary LLM without truncation and dynamically scales bullets', async () => {
    const shortTarget = resolveVoiceRecapBulletTarget(3, 60);
    assert.deepEqual(shortTarget, { min: 2, max: 4 });
    const longTarget = resolveVoiceRecapBulletTarget(14, 480);
    assert.deepEqual(longTarget, { min: 4, max: 8 });

    const entries = buildCallEntries(12);
    const fullText = formatVoiceCallTranscriptForRecap(entries, 'Amber');
    assert.ok(fullText.length <= VOICE_RECAP_SINGLE_PASS_MAX_CHARS);
    assert.ok(fullText.includes('第1轮话题'));
    assert.ok(fullText.includes('第6轮话题'));
    assert.ok(fullText.includes('第12轮话题'));

    const capturedPrompts: string[] = [];
    const recap = await generateVoiceCallRecap(entries, {
      agentDisplayName: 'Amber',
      durationSeconds: 420,
      generateText: async (prompt: string): Promise<string> => {
        capturedPrompts.push(prompt);
        return JSON.stringify({
          bullets: [
            '开场明确了模块1的架构方案',
            '中段同步了模块4到模块8的排期',
            '讨论并锁定了模块10的接口契约',
            '确认了模块11的联调计划',
            '收尾达成模块12的发布时间点',
          ],
          todos: ['周五前完成模块12验收'],
          facts: ['我平时偏好在上午十点同步项目进度'],
        });
      },
    });

    assert.equal(capturedPrompts.length, 1);
    assert.ok(capturedPrompts[0].includes('第1轮话题'), 'prompt must include start of call');
    assert.ok(capturedPrompts[0].includes('第6轮话题'), 'prompt must include middle of call');
    assert.ok(capturedPrompts[0].includes('第12轮话题'), 'prompt must include end of call');
    assert.equal(recap.hasMeaningfulContent, true);
    assert.equal(recap.bullets.length, 5);
    assert.equal(recap.extractedTodos.length, 1);
    assert.equal(recap.extractedFacts.length, 1);

    // Summary card projection preserves all 5+ bullets without capping at 4
    const callId = 'call_full_recap';
    const messages: UIMessage[] = [
      makeUIMessage('user', [{ type: 'text', text: entries[0].text, metadata: makeVoiceCallTranscriptMetadata(callId, 'gemini_live') }]),
      makeUIMessage('assistant', [{
        type: 'text',
        text: '📞 语音通话 · 07:00',
        metadata: makeVoiceCallSummaryMetadata({
          callId,
          durationSeconds: 420,
          engineMode: 'gemini_live',
          startedAt: entries[0].createdAt,
          endedAt: entries[entries.length - 1].createdAt,
          recapBullets: recap.bullets,
        }),
      }]),
    ];
    const proj = projectVoiceCallTimeline(messages, '', 'Amber');
    const card = proj.cardsByIndex.get(1);
    assert.ok(card !== undefined);
    assert.equal(card!.engineMode, 'gemini_live');
    assert.equal(card!.recapBullets.length, 5);
  });

  it('uses chronological Map-Reduce chunking when full transcript exceeds 12,000 chars', async () => {
    const longEntries = buildCallEntries(16, 450);
    const fullText = formatVoiceCallTranscriptForRecap(longEntries, 'Amber');
    assert.ok(fullText.length > VOICE_RECAP_SINGLE_PASS_MAX_CHARS);

    const chunks = chunkVoiceCallTranscriptEntries(longEntries, 'Amber', 6000);
    assert.ok(chunks.length >= 3);
    assert.ok(chunks[0].text.includes('第1轮话题'));
    assert.ok(chunks[chunks.length - 1].text.includes('第16轮回复'));

    const prompts: string[] = [];
    const recap = await generateVoiceCallRecap(longEntries, {
      agentDisplayName: 'Amber',
      durationSeconds: 900,
      singlePassMaxChars: 12000,
      chunkMaxChars: 6000,
      generateText: async (prompt: string): Promise<string> => {
        prompts.push(prompt);
        if (prompt.includes('<segment_summaries>')) {
          return JSON.stringify({
            bullets: [
              '第1阶段完成核心架构梳理',
              '第2阶段细化语音与协议细节',
              '第3阶段敲定控屏提速策略',
              '第4阶段明确测试与交付标准',
              '整体风险已确认可控',
              '约定下周复盘线上指标',
            ],
          });
        }
        return `- 本段要点：覆盖 ${prompt.includes('第1轮') ? '开场' : (prompt.includes('第16轮') ? '尾声' : '中段')}`;
      },
    });

    // Map calls (chunks.length) + 1 Reduce call
    assert.equal(prompts.length, chunks.length + 1);
    assert.ok(prompts[prompts.length - 1].includes('<segment_summaries>'));
    assert.equal(recap.bullets.length, 6);
  });

  it('filters sensitive transcript and recap output before provider requests and persistence', async () => {
    const entries = buildCallEntries(2);
    entries[0].text = '提醒我记下密码 PLACEHOLDER_PRIVATE';
    const recap = await generateVoiceCallRecap(entries, {
      generateText: async (prompt) => {
        assert.ok(!prompt.includes('PLACEHOLDER_PRIVATE'));
        assert.ok(prompt.includes('第2轮话题'));
        return JSON.stringify({
          bullets: ['确认下一轮排期', '密码 PLACEHOLDER_PRIVATE'],
          todos: [{ title: '联系同事', note: '验证码 PLACEHOLDER_PRIVATE' }],
          facts: ['密码 PLACEHOLDER_PRIVATE'],
        });
      },
    });
    assert.deepEqual(recap.bullets, ['确认下一轮排期']);
    assert.deepEqual(recap.extractedTodos, []);
    assert.deepEqual(recap.extractedFacts, []);
    assert.ok(!JSON.stringify(extractVoiceCallRecap(entries)).includes('PLACEHOLDER_PRIVATE'));
  });

  it('rejects incomplete minutes if a middle segment returns no usable summary', async () => {
    const entries = buildCallEntries(16, 450);
    let calls = 0;
    const recap = await generateVoiceCallRecap(entries, {
      chunkMaxChars: 5000,
      generateText: async () => ++calls === 2 ? '' : '- 已取得分段摘要',
    });
    assert.equal(calls, 2);
    assert.deepEqual(recap, extractVoiceCallRecap(entries));
  });

  it('returns no invented minutes when offline or LLM fails', async () => {
    const entries = buildCallEntries(16);
    const fallback = await generateVoiceCallRecap(entries, {
      agentDisplayName: 'Amber',
      durationSeconds: 600,
      generateText: async (): Promise<string> => {
        throw new Error('network offline');
      },
    });
    assert.equal(fallback.hasMeaningfulContent, true);
    assert.equal(fallback.digestStatus, 'failed');
    assert.deepEqual(fallback.bullets, []);
    assert.doesNotMatch(JSON.stringify(fallback), /第\d+轮|开场|中段|收尾|讨论主题|Amber：/);

    const directFallback = extractVoiceCallRecap(entries, 'Amber', 600);
    assert.deepEqual(directFallback.bullets, fallback.bullets);
  });
});

describe('Task 2: Gemini Live (gemini-3.8-live) protocol, NON_BLOCKING delegation & goAway rollover', () => {
  it('builds official & custom proxy WebSocket URLs and strict Gemini 3.8 Live setup payloads', () => {
    const official = buildGeminiLiveWebSocketUrl('https://generativelanguage.googleapis.com/v1beta', 'AIza-test');
    assert.equal(
      official,
      'wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=AIza-test',
    );
    const proxy = buildGeminiLiveWebSocketUrl('https://proxy.example.com/gemini/v1beta/', 'proxy-key');
    assert.equal(
      proxy,
      'wss://proxy.example.com/gemini/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=proxy-key',
    );

    // Standard gemini-3.8-live: NO thinkingConfig, NON_BLOCKING delegate_to_main_brain, 8 native voices
    assert.equal(GEMINI_LIVE_VOICES.length, 8);
    const setupStandard = JSON.parse(buildGeminiLiveSetupMessage({
      model: 'gemini-3.8-live',
      voice: 'Aoede',
      instructions: '你是 Amber',
    })) as Record<string, Record<string, unknown>>;
    assert.equal(setupStandard['setup']['model'], 'models/gemini-3.8-live');
    const genCfg = setupStandard['setup']['generationConfig'] as Record<string, unknown>;
    assert.deepEqual(genCfg['responseModalities'], ['AUDIO']);
    assert.equal(genCfg['thinkingConfig'], undefined);
    const speechCfg = genCfg['speechConfig'] as Record<string, Record<string, Record<string, string>>>;
    assert.equal(speechCfg['voiceConfig']['prebuiltVoiceConfig']['voiceName'], 'Aoede');
    const tools = setupStandard['setup']['tools'] as Array<{ functionDeclarations: Array<Record<string, unknown>> }>;
    assert.equal(tools[0].functionDeclarations[0]['name'], GEMINI_LIVE_DELEGATE_TOOL_NAME);
    assert.equal(tools[0].functionDeclarations[0]['behavior'], 'NON_BLOCKING');
    const send = tools[0].functionDeclarations[1];
    assert.equal(send.name, 'send_to_chat');
    assert.deepEqual((send.parameters as { required: string[] }).required, ['content']);
    const remote = buildGeminiLiveSetupMessage({
      model: 'gemini-3.8-live', voice: 'Aoede', instructions: 'Amber', allowSendToChat: false,
    });
    assert.doesNotMatch(remote, /send_to_chat/);
    const sent = JSON.parse(buildGeminiLiveToolResponseMessage('call', 'send_to_chat',
      '{"ok":true,"visible":true,"message_id":"m"}'));
    assert.equal(sent.toolResponse.functionResponses[0].response.visible, true);
    assert.ok(setupStandard['setup']['contextWindowCompression'] !== undefined);
    assert.ok(setupStandard['setup']['sessionResumption'] !== undefined);

    // Extended thinking variant enables thinkingConfig
    const setupThinking = JSON.parse(buildGeminiLiveSetupMessage({
      model: 'gemini-3.8-live-extended-thinking',
      voice: 'Zephyr',
      instructions: '你是 Amber',
      resumptionHandle: 'resume-token-123',
    })) as Record<string, Record<string, unknown>>;
    const thinkGenCfg = setupThinking['setup']['generationConfig'] as Record<string, Record<string, string>>;
    assert.equal(thinkGenCfg['thinkingConfig']['thinkingLevel'], 'low');
    assert.equal((setupThinking['setup']['sessionResumption'] as Record<string, string>)['handle'], 'resume-token-123');
  });

  it('never emits deprecated realtimeInput.media and parses multi-part server events completely', () => {
    const audioMsg = buildGeminiLiveAudioInputMessage('AAAA', 16000);
    assert.ok(audioMsg.includes('"audio"'));
    assert.ok(!audioMsg.includes('"media"'), 'must never use deprecated media field');
    assert.ok(audioMsg.includes('audio/pcm;rate=16000'));
    assert.ok(buildGeminiLiveAudioStreamEndMessage().includes('"audioStreamEnd":true'));
    assert.ok(buildGeminiLiveTextInputMessage('你好').includes('"text":"你好"'));
    assert.ok(buildGeminiLiveClientContentMessage([{ role: 'user', text: '上下文' }], false).includes('"clientContent"'));
    assert.ok(buildGeminiLiveToolResponseMessage('c1', GEMINI_LIVE_DELEGATE_TOOL_NAME, '完成', 'WHEN_IDLE').includes('"toolResponse"'));

    // Single frame carrying audio + transcription + toolCall + interactionStatus + resumptionHandle
    const compositeFrame = JSON.stringify({
      serverContent: {
        modelTurn: {
          parts: [
            { inlineData: { mimeType: 'audio/pcm;rate=24000', data: 'PCM_CHUNK_1' } },
            { inlineData: { mimeType: 'audio/pcm;rate=24000', data: 'PCM_CHUNK_2' } },
          ],
        },
        inputTranscription: { text: '帮我查一下日程' },
        outputTranscription: { text: '好，我这就帮你查。' },
        turnComplete: true,
        interactionStatus: 'IN_PROGRESS',
      },
      toolCall: {
        functionCalls: [
          { id: 'fc_1', name: GEMINI_LIVE_DELEGATE_TOOL_NAME, args: { prompt: '查询今天日程' } },
        ],
      },
      sessionResumptionUpdate: { newHandle: 'handle_v2', resumable: true },
    });
    const events = parseGeminiLiveServerMessage(compositeFrame);
    assert.equal(events.filter((e) => e.type === 'audio.chunk').length, 2);
    assert.ok(events.some((e) => e.type === 'input_transcript' && e.text === '帮我查一下日程'));
    assert.ok(events.some((e) => e.type === 'output_transcript' && e.text === '好，我这就帮你查。'));
    assert.ok(events.some((e) => e.type === 'turn.complete'));
    assert.ok(events.findIndex((e) => e.type === 'interaction.status') < events.findIndex((e) => e.type === 'turn.complete'));
    assert.ok(events.some((e) => e.type === 'interaction.status' && e.status === 'IN_PROGRESS'));
    assert.ok(events.some((e) => e.type === 'tool.call' && e.callId === 'fc_1' && e.prompt === '查询今天日程'));
    assert.ok(events.some((e) => e.type === 'session.resumption' && e.handle === 'handle_v2'));
  });

  it('silently rolls over WebSocket on goAway using stored sessionResumption handle without disconnecting call', async () => {
    const sockets: Array<{
      sent: string[];
      closed: boolean;
      callbacks: CodexRealtimeWebSocketCallbacks;
    }> = [];

    const transport = new GeminiLiveVoiceTransport({
      credentialProvider: {
        resolveCredentials: async (): Promise<GeminiLiveCredentials> => ({
          apiKey: 'AIza-live-key',
          baseUrl: 'https://generativelanguage.googleapis.com/v1beta',
          providerId: 'google-1',
          providerName: 'Google',
        }),
      },
      webSocketConnector: {
        connect: async (
          _req: CodexRealtimeSidebandRequestSpec,
          callbacks: CodexRealtimeWebSocketCallbacks,
        ): Promise<CodexRealtimeWebSocketConnection> => {
          const entry = { sent: [] as string[], closed: false, callbacks };
          sockets.push(entry);
          return {
            sendText: async (text: string): Promise<void> => {
              entry.sent.push(text);
              if (text.includes('"setup"')) {
                setTimeout((): void => {
                  callbacks.onMessage(JSON.stringify({ setupComplete: {} }));
                }, 0);
              }
            },
            close: (): void => {
              entry.closed = true;
            },
          };
        },
      },
    });

    const received: GeminiLiveServerEvent[] = [];
    let disconnectCount: number = 0;
    let resumedHandle: string = '';

    await transport.connect({
      model: 'gemini-3.8-live',
      voice: 'Kore',
      instructions: '你是 Amber',
      initialItems: [{ role: 'user', text: '前一轮对话' }],
    }, {
      onEvent: (ev: GeminiLiveServerEvent): void => { received.push(ev); },
      onDisconnect: (): void => { disconnectCount++; },
      onSessionResumed: (handle: string): void => { resumedHandle = handle; },
    });

    assert.equal(sockets.length, 1);
    assert.equal(transport.isConnected(), true);

    assert.equal(JSON.parse(sockets[0].sent[0]).setup.historyConfig.initialHistoryInClientContent, true);
    assert.equal(JSON.parse(sockets[0].sent[1]).clientContent.turnComplete, true);

    // The old socket still owns its pending tools and events until a safe handoff.
    sockets[0].callbacks.onMessage(JSON.stringify({
      sessionResumptionUpdate: { newHandle: 'resume_abc_999', resumable: true },
    }));
    sockets[0].callbacks.onMessage(JSON.stringify({
      toolCall: { functionCalls: [{ id: 'pending', name: GEMINI_LIVE_DELEGATE_TOOL_NAME, args: { prompt: '查日程' } }] },
    }));
    sockets[0].callbacks.onMessage(JSON.stringify({ goAway: { timeLeft: '30s' } }));
    assert.equal(sockets.length, 1);
    await transport.sendToolResponse('pending', '已完成在途任务');
    assert.ok(sockets[0].sent.at(-1)?.includes('pending'));
    sockets[0].callbacks.onMessage(JSON.stringify({
      sessionResumptionUpdate: { newHandle: 'resume_abc_999', resumable: true },
    }));
    sockets[0].callbacks.onMessage(JSON.stringify({ serverContent: { inputTranscription: { text: '交接中的转写' } } }));

    // Wait for async rollover handshake
    await new Promise<void>((r) => setTimeout(r, 30));

    assert.equal(sockets.length, 2, 'must open a replacement WebSocket on goAway');
    assert.ok(sockets[1].sent[0].includes('resume_abc_999'), 'replacement setup must carry resumptionHandle');
    assert.equal(sockets[0].closed, true, 'old WebSocket must be closed after seamless swap');
    assert.equal(resumedHandle, 'resume_abc_999');
    assert.ok(received.some((event) => event.type === 'input_transcript' && event.text === '交接中的转写'));
    assert.equal(JSON.parse(sockets[1].sent[0]).setup.historyConfig, undefined);

    // Old socket firing onClose after rollover must NOT trigger call disconnect
    sockets[0].callbacks.onClose('replaced');
    assert.equal(disconnectCount, 0);
    assert.equal(transport.isConnected(), true);

    // Outbound audio & toolResponse now route to the new socket
    await transport.sendAudioPcmBase64('PCM_NEW');
    await transport.sendToolResponse('fc_99', '已查到今天下午三点有会');
    assert.ok(sockets[1].sent.some((s) => s.includes('PCM_NEW')));
    assert.ok(sockets[1].sent.some((s) => s.includes('fc_99') && s.includes('已查到今天下午三点有会')));
    assert.ok(received.some((e) => e.type === 'go_away'));
    transport.closeGracefully();
  });

  it('persists Gemini Live mode, 8 native voices, model & providerId in VoiceSettings', () => {
    const saved = makeVoiceSettings({
      callEngineMode: 'gemini_live',
      geminiLiveVoice: 'Fenrir',
      geminiLiveModel: 'gemini-3.8-live-extended-thinking',
      geminiLiveProviderId: 'prov_gemini_custom',
    });
    const restored = parseVoiceSettings(serializeVoiceSettings(saved));
    assert.equal(restored.callEngineMode, 'gemini_live');
    assert.equal(isRealtimeVoiceEngineMode(restored.callEngineMode), true);
    assert.equal(restored.geminiLiveVoice, 'Fenrir');
    assert.equal(restored.geminiLiveModel, 'gemini-3.8-live-extended-thinking');
    assert.equal(restored.geminiLiveProviderId, 'prov_gemini_custom');
  });
});

describe('Task 3: Cross-device screen fast-path, deterministic short-circuit & 1-frame visual budget', () => {
  it('applies lightweight tree limit (<=300), 2s timeout, tiered wait & snapshot reuse for 10 heavy list apps', () => {
    assert.equal(HEAVY_LIST_APPS.length, 10);
    for (const sample of ['微信', '小红书', '淘宝', '抖音', '拼多多', '京东', '美团', 'B站', '微博', '支付宝']) {
      assert.ok(matchHeavyListApp(sample) !== null, `must match heavy list app: ${sample}`);
    }
    assert.equal(resolveActionSettleWaitMs('back'), ACTION_WAIT_FAST_MS);
    assert.equal(resolveActionSettleWaitMs('scroll down'), ACTION_WAIT_MEDIUM_MS);
    assert.equal(resolveActionSettleWaitMs('打开淘宝'), ACTION_WAIT_LAUNCH_MS);

    const enriched = enhanceCrossDeviceScreenCallArgs('android_virtual_screen_run', {
      action: 'open', appPackage: 'com.xingin.xhs',
    });
    assert.equal(enriched['maxNodes'], HEAVY_LIST_APP_TREE_NODE_LIMIT);
    assert.equal(enriched['treeTimeoutMs'], HEAVY_LIST_APP_TREE_TIMEOUT_MS);
    assert.equal(enriched['lightweightTree'], true);
    assert.equal(enriched['reuseChangedSnapshot'], true);
    assert.equal(enriched['actionWaitMs'], ACTION_WAIT_LAUNCH_MS);

    // Caller-explicit values are never overwritten
    const preserved = enhanceCrossDeviceScreenCallArgs('android_virtual_screen_run', {
      task: '打开微信',
      maxNodes: 150,
      treeTimeoutMs: 1200,
    });
    assert.equal(preserved['maxNodes'], 150);
    assert.equal(preserved['treeTimeoutMs'], 1200);

    // Non-screen tool args are untouched
    const plain = enhanceCrossDeviceScreenCallArgs('clipboard.read', { text: '淘宝' });
    assert.equal(plain['maxNodes'], undefined);
  });

  it('short-circuits single-step remote screen commands in tool_loop (1 LLM turn instead of 2) while preserving multi-step turns', async () => {
    assert.equal(isExplicitSingleStepScreenInstruction('帮我在小米上打开微信'), true);
    assert.equal(isExplicitSingleStepScreenInstruction('返回上一页'), true);
    assert.equal(isExplicitSingleStepScreenInstruction('打开微信然后帮我看看未读消息'), false);
    assert.equal(isExplicitSingleStepScreenInstruction('帮我看一下小米屏幕上的内容'), false);
    assert.equal(isExplicitSingleStepScreenInstruction('打开微信发给小李'), false);
    assert.equal(isExplicitSingleStepScreenInstruction('打开微信和淘宝'), false);

    let toolExecCount: number = 0;
    const deviceCallTool = makeAgentTool({
      name: 'device_call',
      description: 'remote device call',
      parameters: () => makeInputSchemaObj({}, []),
      execute: async (): Promise<UIMessagePart[]> => {
        toolExecCount++;
        return [{
          type: 'text',
          text: JSON.stringify({
            callId: 'call_1',
            status: 'completed',
            result: { packageName: 'com.tencent.mm', outcome: { status: 'opened' } },
            error: null,
          }),
          metadata: null,
        }];
      },
    });

    let llmCalls: number = 0;
    const provider: ChatStreamProvider = {
      streamText: async (
        _messages: UIMessage[],
        onChunk: (chunk: MessageChunk) => void,
      ): Promise<void> => {
        llmCalls++;
        if (llmCalls === 1) {
          onChunk({
            id: 'c1',
            model: 'test-model',
            choices: [{
              index: 0,
              delta: makeUIMessage('assistant', [{
                type: 'tool',
                toolCallId: 'tc_open_wx',
                toolName: 'device_call',
                input: JSON.stringify({
                  deviceId: 'xiaomi_1',
                  tool: 'android_virtual_screen_run',
                  arguments: { action: 'open', appPackage: 'com.tencent.mm' },
                }),
                output: [],
                approvalState: { type: 'auto' },
                metadata: null,
              }]),
              message: null,
              finishReason: 'tool_calls',
            }],
            usage: null,
          });
          return;
        }
        onChunk({
          id: 'c2',
          model: 'test-model',
          choices: [{
            index: 0,
            delta: makeUIMessage('assistant', [{ type: 'text', text: '多余的第二轮总结', metadata: null }]),
            message: null,
            finishReason: 'stop',
          }],
          usage: null,
        });
      },
    };

    const store = createMemoryConversationStore();
    const conv = makeConversation('a1');
    const deps: ChatTurnDeps = {
      assistant: makeAssistant({ id: 'a1', streamOutput: true }),
      provider,
      store,
      inputTransformers: [],
      outputTransformers: [],
    };
    const paused = await runChatTurnWithTools(conv, '帮我在小米上打开微信', deps, {
      tools: [deviceCallTool],
      autoApproveTools: true,
      makeProviderForStep: () => provider,
    });
    const approved = applyToolApprovalToConversation(paused, 'tc_open_wx', { kind: 'approved' });
    const out = await runToolLoopContinuation(approved, deps, {
      tools: [deviceCallTool],
      autoApproveTools: true,
      makeProviderForStep: () => provider,
    });

    assert.equal(toolExecCount, 1, 'device_call must have actually executed');
    assert.equal(llmCalls, 1, 'single-step screen command must skip redundant 2nd LLM summary turn');
    const lastMsg = out.messageNodes[out.messageNodes.length - 1].messages[0];
    assert.ok(toText(lastMsg).includes('已在远端虚拟屏打开微信'));
    const completed = lastMsg.parts.find((part) => part.type === 'tool')!;
    assert.equal(tryBuildDeterministicScreenShortCircuit([makeUIMessage('user', [
      { type: 'text', text: '打开微信', metadata: null },
    ])], [{
      ...completed,
      input: JSON.stringify({ tool: 'android_virtual_screen_screenshot' }),
    }]), null);

    // Multi-step instruction must NOT short-circuit (runs 2nd LLM turn)
    llmCalls = 0;
    toolExecCount = 0;
    const conv2 = makeConversation('a1');
    const paused2 = await runChatTurnWithTools(conv2, '帮我在小米上打开微信然后看看未读消息', deps, {
      tools: [deviceCallTool],
      autoApproveTools: true,
      makeProviderForStep: () => provider,
    });
    const approved2 = applyToolApprovalToConversation(paused2, 'tc_open_wx', { kind: 'approved' });
    const out2 = await runToolLoopContinuation(approved2, deps, {
      tools: [deviceCallTool],
      autoApproveTools: true,
      makeProviderForStep: () => provider,
    });
    assert.equal(toolExecCount, 1);
    assert.equal(llmCalls, 2, 'multi-step screen instruction must still run follow-up LLM turn');
    assert.ok(toText(out2.messageNodes[out2.messageNodes.length - 1].messages[0]).includes('多余的第二轮总结'));

    // Multi-step request must NOT short-circuit
    assert.equal(tryBuildDeterministicScreenShortCircuit(
      [makeUIMessage('user', [{ type: 'text', text: '打开微信然后帮我总结聊天记录', metadata: null }])],
      [{
        type: 'tool',
        toolCallId: 'tc_2',
        toolName: 'device_call',
        input: JSON.stringify({ deviceId: 'xiaomi_1', tool: 'android_virtual_screen_run', arguments: { task: '打开微信' } }),
        output: [{ type: 'text', text: JSON.stringify({ status: 'completed', result: { summary: '已打开微信' }, error: null }), metadata: null }],
        approvalState: { type: 'auto' },
        metadata: null,
      }],
    ), null);
  });

  it('keeps only the latest 1 frame for multi-step screen-control / voice contexts and summarizes older frames into compact text', () => {
    const screenStep = (id: string, task: string, summary: string, imgData: string): UIMessage => makeUIMessage('assistant', [{
      type: 'tool',
      toolCallId: id,
      toolName: 'device_call',
      input: JSON.stringify({
        deviceId: 'xiaomi_1',
        tool: 'android_virtual_screen_run',
        arguments: { task },
      }),
      output: [
        { type: 'text', text: JSON.stringify({ status: 'completed', result: { summary }, error: null }), metadata: null },
        { type: 'image', url: `data:image/jpeg;base64,${imgData}`, metadata: { source_kind: 'remote_screen_capture' } },
      ],
      approvalState: { type: 'auto' },
      metadata: null,
    }]);

    const history: UIMessage[] = [
      screenStep('s1', '打开淘宝', '已进入淘宝首页', 'IMG1'),
      screenStep('s2', '点击搜索框', '搜索框已聚焦', 'IMG2'),
      screenStep('s3', '输入耳机', '展示耳机列表', 'IMG3'),
    ];

    assert.equal(resolveToolImageKeepRecent(history, false), SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT);
    const lastTool = history[2].parts[0];
    assert.equal(lastTool.type, 'tool');
    if (lastTool.type !== 'tool') return;
    lastTool.output.push({ type: 'image', url: 'data:image/jpeg;base64,IMG4', metadata: null });
    const bounded = applyToolImageRequestBudget(history, resolveToolImageKeepRecent(history, false));
    assert.equal(countToolImageParts(bounded), 1, 'must retain strictly the latest 1 screen frame');

    const step1Out = (bounded[0].parts[0] as { output: UIMessagePart[] }).output;
    const step1Placeholder = step1Out[1] as { type: string; text: string };
    assert.equal(step1Placeholder.type, 'text');
    assert.ok(step1Placeholder.text.includes('打开淘宝'));
    assert.ok(step1Placeholder.text.includes('已进入淘宝首页'));

    const step3Out = (bounded[2].parts[0] as { output: UIMessagePart[] }).output;
    assert.equal(step3Out[1].type, 'text');
    assert.equal(step3Out[2].type, 'image');
    assert.equal(step3Out[2].type === 'image' ? step3Out[2].url : '', 'data:image/jpeg;base64,IMG4');
    assert.equal(countToolImageParts(history), 4);

    // Voice call active forces keepRecent = 1 in assembleInternalMessages too
    sharedVoiceCallPromptRegistry.activate('conv_voice_visual');
    try {
      const assembled = assembleInternalMessages({
        messages: history,
        assistant: makeAssistant({ id: 'a1' }),
        agentSoul: '',
        contextMessageSize: 0,
      });
      assert.equal(countToolImageParts(assembled), 1);
    } finally {
      sharedVoiceCallPromptRegistry.deactivate('conv_voice_visual');
    }
  });
});

it('reads structured, fenced and embedded minutes, keeping whole points and filtering secrets', () => {
  const point = '双方商定先完成权限核对，随后逐一验证。'.repeat(7);
  for (const payload of [
    { title: '确认权限核对与验证计划', overview: '已确定验证顺序。', key_points: [point, point, ''], action_items: ['核实权限'], memories: ['用户偏好下午开会'] },
    { topic: '确认权限核对与验证计划', summary: '已确定验证顺序。', keyPoints: ['结论：' + point], actionItems: ['核实权限'], facts: ['用户偏好下午开会'] },
    { title: '确认权限核对与验证计划', overview: '已确定验证顺序。', summary_points: [point], todos: ['核实权限', '验证码 123456'], facts: ['用户偏好下午开会', '密码 123456'] },
  ]) {
    for (const text of [JSON.stringify(payload), '```json\n' + JSON.stringify(payload) + '\n```', '以下是纪要' + JSON.stringify(payload)]) {
      const result = parseVoiceCallRecapLlmOutput(text);
      assert.equal(result.title, '确认权限核对与验证计划');
      assert.equal(result.overview, '已确定验证顺序。');
      assert.deepEqual(result.bullets, [point]);
      assert.deepEqual(result.actionItems, ['核实权限']);
      assert.deepEqual(result.facts, [{ content: '用户偏好下午开会' }]);
    }
  }
});

it('separates Markdown overview, points and commitments', () => {
  const parsed = parseVoiceCallRecapLlmOutput('# 新版发布安排与分工\n\n本周先做内部验证。\n## 核心要点\n- 开场：发布窗口已确认。\n**待办与后续**\n- 明天通知团队。');
  assert.equal(parsed.title, '新版发布安排与分工');
  assert.equal(parsed.overview, '本周先做内部验证。');
  assert.deepEqual(parsed.bullets, ['发布窗口已确认。']);
  assert.deepEqual(parsed.actionItems, ['明天通知团队。']);
});

it('leaves short calls idle and fails closed on missing model, malformed output or deadline', async (t) => {
  const entries = buildCallEntries(4);
  const short = [{ ...entries[0], text: '你好呀' }];
  assert.equal((await generateVoiceCallRecap(short)).digestStatus, 'idle');
  assert.equal((await generateVoiceCallRecap(short, { manual: true, generateText: async () => '{"summary":"双方简短问候。"}' })).digestStatus, 'ready');
  for (const generateText of [undefined, async () => '{bad}', async () => '无法整理']) {
    const result = await generateVoiceCallRecap(entries, { generateText });
    assert.equal(result.digestStatus, 'failed');
    assert.deepEqual(result.bullets, []);
    assert.doesNotMatch(JSON.stringify(result), /聊到：|结论：|讨论：|开场：|中段：|收尾：|赵匡胤：/);
  }
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const waiting = generateVoiceCallRecap(entries, { generateText: () => new Promise<string>(() => {}) });
  t.mock.timers.tick(30000);
  const result = await waiting;
  assert.equal(result.digestStatus, 'failed');
  assert.deepEqual(result.bullets, []);
});

it('prefers fenced JSON, then usable embedded JSON, then Markdown with braces', () => {
  const fenced = '```json\n{"overview":"优先采用围栏内的摘要。"}\n```';
  assert.equal(parseVoiceCallRecapLlmOutput('格式 {示例}\n' + fenced).overview, '优先采用围栏内的摘要。');
  for (const token of ['{name}', '{}', '{"title":"无正文"}', '{']) {
    const parsed = parseVoiceCallRecapLlmOutput('# 通话纪要\n标题：确认模板与温度设置\n## 其他分区\n模板包含' + token +
      '。\n- 1.5倍速播放\n1. -5度保存\n2、赵匡胤 ：按期发布。\n- 赵匡胤说赵匡胤：不变。', 8, '赵匡胤');
    assert.equal(parsed.title, '确认模板与温度设置');
    assert.equal(parsed.overview, '模板包含' + token + '。');
    assert.deepEqual(parsed.bullets, ['1.5倍速播放', '-5度保存', '按期发布。', '赵匡胤说赵匡胤：不变。']);
  }
  const decimals = parseVoiceCallRecapLlmOutput('# 速率调整\n1.5倍播放\n-5度保存\n- 保留原速选项。');
  assert.equal(decimals.overview, '1.5倍播放');
  assert.deepEqual(decimals.bullets, ['保留原速选项。']);
});

it('handles a late provider rejection after the minutes deadline', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const unhandled: unknown[] = [];
  const capture = (reason: unknown) => { unhandled.push(reason); };
  process.on('unhandledRejection', capture);
  try {
    let fail!: (error: Error) => void;
    const result = generateVoiceCallRecap(buildCallEntries(4), {
      generateText: () => new Promise<string>((_resolve, reject) => { fail = reject; }),
    });
    t.mock.timers.tick(30000);
    assert.equal((await result).digestStatus, 'failed');
    fail(new Error('late abort'));
    await new Promise<void>(resolve => setImmediate(resolve));
    assert.deepEqual(unhandled, []);
  } finally {
    process.off('unhandledRejection', capture);
  }
});
