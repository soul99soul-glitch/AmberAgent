import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

import {
  makeConversation,
  makeAgentTool,
  makeUIMessage,
  PermissionDecisionResolver,
  permissionDecisionTraceToJson,
  toMessageNode,
  patchConversation,
} from '../main/ets/index.ts';
import type { UIMessagePartTool } from '../main/ets/chat/message.ts';

import {
  isVoiceApprovalHighRiskBlocked,
  collectPendingVoiceInteractions,
  buildVoiceInteractionPrompt,
  resolveSpokenInteractionDecision,
  VoiceInteractionTracker,
} from '../main/ets/voice/voice_interactive_decision.ts';

import {
  buildVoiceDualTrackSummary,
  formatDelegationOutcomeForRealtime,
} from '../main/ets/voice/voice_dual_track.ts';

import {
  classifyInFlightDelegationIntent,
  classifyDelegationCreatedWhileBusy,
  VoiceMilestoneAnnouncer,
} from '../main/ets/voice/voice_delegation_router.ts';

import {
  detectRequestedVoiceHost,
  resolveVoiceHostRoute,
} from '../main/ets/voice/voice_host_router.ts';

import {
  VOICE_RECONNECT_BACKOFF_DELAYS_MS,
  isVoiceErrorReconnectable,
  VoiceReconnectPolicy,
  formatVoiceMemoriesForPrompt,
  buildRecentConversationDigestForVoice,
  buildReconnectTranscriptDigest,
} from '../main/ets/voice/voice_reconnect.ts';

import {
  buildCodexRealtimeInstructions,
} from '../main/ets/voice/codex_realtime_protocol.ts';

import {
  extractVoiceCallRecap, generateVoiceCallRecap,
  deduplicateVoiceTodos,
  deduplicateVoiceFacts,
} from '../main/ets/voice/voice_call_recap.ts';

import {
  makeVoiceCallSummaryMetadata,
  makeVoiceCallTranscriptMetadata,
  projectVoiceCallTimeline,
} from '../main/ets/voice/voice_call_record.ts';

const makeToolPart = (
  toolCallId: string,
  toolName: string,
  inputJson: string = '{}',
): UIMessagePartTool => ({
  type: 'tool',
  toolCallId: toolCallId,
  toolName: toolName,
  input: inputJson,
  output: [],
  approvalState: { type: 'pending' },
  metadata: null,
});

describe('Cap 1: Voice oral approval & ask_user resolution', () => {
  it('approves low-risk tools on explicit consent, rejects ambiguous filler, and blocks high-risk/destructive approvals', () => {
    const lowRiskTool = makeToolPart('tc_low', 'weather_read', '{"city":"Shanghai"}');
    const highRiskTool = makeToolPart('tc_high', 'ssh_exec', '{"cmd":"rm -rf /tmp/test"}');
    const mandatoryTool = makeToolPart('tc_mandatory', 'plugin_import');
    const resolver = new PermissionDecisionResolver();
    for (const part of [lowRiskTool, mandatoryTool]) {
      const definition = makeAgentTool({
        name: part.toolName, description: part.toolName, needsApproval: true,
        mandatoryApproval: part === mandatoryTool, execute: async () => [],
      });
      const decision = resolver.resolve(definition, { ...part, approvalState: { type: 'auto' } }, false, false);
      part.metadata = { permission_trace: permissionDecisionTraceToJson(decision.trace) };
    }
    const msg = makeUIMessage('assistant', [lowRiskTool, highRiskTool, mandatoryTool], { id: 'msg_1' });
    const conv = patchConversation(makeConversation('asst_1'), {
      messageNodes: [toMessageNode(msg)],
    });

    const pending = collectPendingVoiceInteractions(conv);
    assert.equal(pending.length, 3);
    assert.equal(pending[0].kind, 'approval');
    assert.equal(pending[0].highRiskBlocked, false);
    assert.equal(pending[1].highRiskBlocked, true);
    assert.equal(resolveSpokenInteractionDecision('同意执行', pending[2]).kind, 'needs_screen_confirmation');
    assert.equal(isVoiceApprovalHighRiskBlocked('workspace_delete', '{}'), true);

    // Ambiguous filler must NOT approve
    assert.equal(resolveSpokenInteractionDecision('嗯嗯', pending[0]).kind, 'none');
    assert.equal(resolveSpokenInteractionDecision('我想想再说', pending[0]).kind, 'none');

    // Explicit approval works on low-risk tool
    assert.equal(resolveSpokenInteractionDecision('同意执行', pending[0]).kind, 'approve');
    assert.equal(resolveSpokenInteractionDecision('拒绝', pending[0]).kind, 'deny');

    // High-risk tool NEVER approves verbally, only guides to screen or allows deny
    const highApprove = resolveSpokenInteractionDecision('同意执行', pending[1]);
    assert.equal(highApprove.kind, 'needs_screen_confirmation');
    assert.match(highApprove.spokenReply, /屏幕/);
    assert.equal(resolveSpokenInteractionDecision('拒绝', pending[1]).kind, 'deny');
    assert.match(buildVoiceInteractionPrompt(pending[1]), /屏幕/);
  });

  it('resolves ask_user single/multi choice by ordinal or label and deduplicates via VoiceInteractionTracker', () => {
    const askPart = makeToolPart(
      'tc_ask',
      'ask_user',
      JSON.stringify({
        questions: [{
          id: 'q1',
          question: '选哪种方案？',
          options: ['保守方案', '激进方案', '折中方案'],
          selection_type: 'single',
        }],
      }),
    );
    const conv = patchConversation(makeConversation('asst_1'), {
      messageNodes: [toMessageNode(makeUIMessage('assistant', [askPart], { id: 'msg_ask' }))],
    });
    const pending = collectPendingVoiceInteractions(conv);
    assert.equal(pending.length, 1);
    assert.equal(pending[0].kind, 'ask_user');

    const byOrdinal = resolveSpokenInteractionDecision('选第二个', pending[0]);
    assert.equal(byOrdinal.kind, 'answer');
    assert.deepEqual(JSON.parse(byOrdinal.answerPayload), { answers: { q1: '激进方案' } });

    const byLabel = resolveSpokenInteractionDecision('就用折中方案吧', pending[0]);
    assert.equal(byLabel.kind, 'answer');
    assert.deepEqual(JSON.parse(byLabel.answerPayload), { answers: { q1: '折中方案' } });
    assert.equal(resolveSpokenInteractionDecision('不要选第一个', pending[0]).kind, 'none');
    assert.equal(resolveSpokenInteractionDecision('保守方案还是激进方案', pending[0]).kind, 'none');

    // Idempotent tracker prevents double prompt & double verdict
    const tracker = new VoiceInteractionTracker();
    assert.equal(tracker.markPromptedIfNew(pending[0].key), true);
    assert.equal(tracker.markPromptedIfNew(pending[0].key), false);
    assert.equal(tracker.tryClaimResolution(pending[0].key), true);
    assert.equal(tracker.tryClaimResolution(pending[0].key), false);
  });
});

describe('Cap 2: Dual-track spoken summary vs rich screen content', () => {
  it('strips markdown, code blocks, tables, and URLs while appending a concise screen cue', () => {
    const rich = [
      '### 排查结论',
      '构建失败是因为 **Node 18** 版本过低。升级到 Node 20 后就能直接通过。',
      '```bash',
      'nvm use 20 && npm run build',
      '```',
      '详见 [官方文档](https://developer.huawei.com/consumer/cn/doc/guide)',
    ].join('\n');

    const summary = buildVoiceDualTrackSummary(rich, undefined, { producedVisibleTimelineReply: true });
    assert.equal(summary.hasRichScreenContent, true);
    assert.equal(summary.hasCodeOrTable, true);
    assert.equal(summary.hasLinks, true);
    assert.ok(!summary.spokenSummary.includes('```'));
    assert.ok(!summary.spokenSummary.includes('https://'));
    assert.ok(!summary.spokenSummary.includes('###'));
    assert.ok(!summary.spokenSummary.includes('**'));
    assert.match(summary.spokenSummary, /Node 18/);
    assert.match(summary.spokenSummary, /对话里/);

    const wrapped = formatDelegationOutcomeForRealtime(rich);
    assert.match(wrapped, /主脑核实结论/);
    assert.ok(!wrapped.includes('https://'));
    assert.doesNotMatch(buildVoiceDualTrackSummary('确认通过。\n地区 | 结果\n--- | ---\n上海 | 原始表格数据').spokenSummary,
      /原始表格数据|\|/);
  });
});

describe('Cap 3: Long-task mid-flight steer, chitchat safety & >= 6s milestone throttling', () => {
  it('distinguishes cancel, steer, and chitchat without unconditionally cancelling active delegations', () => {
    assert.equal(classifyInFlightDelegationIntent('算了别查了', true).intent, 'cancel');
    assert.equal(classifyInFlightDelegationIntent('顺便把明天的机票也查一下', true).intent, 'steer');
    assert.equal(classifyInFlightDelegationIntent('改成查上海的', true).intent, 'steer');
    assert.equal(classifyInFlightDelegationIntent('好了没啊，进度怎么样', true).intent, 'chitchat');
    assert.equal(classifyInFlightDelegationIntent('嗯好的', true).intent, 'chitchat');

    // Incoming delegation.created while busy converts to steer instead of killing task,
    // except explicit hangup (voice_call end) or explicit cancel.
    assert.equal(classifyDelegationCreatedWhileBusy('改成重点看价格', true).intent, 'steer');
    assert.equal(classifyDelegationCreatedWhileBusy('调用 voice_call(action="end") 挂断电话', true).intent, 'new_delegation');
    assert.equal(classifyDelegationCreatedWhileBusy('取消任务', true).intent, 'cancel');
    assert.equal(classifyDelegationCreatedWhileBusy('暂时不要取消任务，进度怎么样', true).intent, 'chitchat');
  });

  it('throttles milestones by >= 6 seconds and deduplicates identical or generic headlines', () => {
    const announcer = new VoiceMilestoneAnnouncer(6000);
    assert.equal(announcer.consider('正在思考', 1000), null);
    assert.equal(announcer.consider('正在联网搜索航班信息', 1000), '正在联网搜索航班信息');
    // Same headline suppressed even after interval
    assert.equal(announcer.consider('正在联网搜索航班信息', 9000), null);
    // Different headline within 6s window suppressed
    assert.equal(announcer.consider('正在对比三个航司价格', 5000), null);
    // Different headline after >= 6s emitted
    assert.equal(announcer.consider('正在对比三个航司价格', 7500), '正在对比三个航司价格');
    assert.equal(announcer.consider('正在联网搜索航班信息', 14000), null);
    announcer.reset();
    assert.equal(announcer.consider('正在联网搜索航班信息', 14000), '正在联网搜索航班信息');
  });
});

describe('Cap 5: Persona/memory/context injection & exponential backoff reconnect', () => {
  it('injects nickname, persona, budgeted memories, recent digest, and seamless reconnect prompt', () => {
    const memories = ['用户常驻上海', '用户喜欢喝冰美式', '用户常驻上海'];
    const formatted = formatVoiceMemoriesForPrompt(memories, 120);
    assert.equal(formatted.split('\n').length, 2);
    assert.ok(formatVoiceMemoriesForPrompt(memories, 5).length <= 5);

    const recentMessages = [
      makeUIMessage('user', [{ type: 'text', text: '帮我看一下周五的日程', metadata: null }]),
      makeUIMessage('assistant', [{ type: 'text', text: '周五下午两点有评审会', metadata: null }]),
    ];
    const recentDigest = buildRecentConversationDigestForVoice(recentMessages, 'Amber');
    const reconnectDigest = buildReconnectTranscriptDigest([
      { messageId: 'm1', role: 'user', text: '我们刚才说到哪了', createdAt: '2026-12-03T06:00:00Z' },
    ], 'Amber');

    const instructions = buildCodexRealtimeInstructions('小狐狸', '温暖机敏', {
      userNickname: '阿明',
      coreMemories: memories,
      recentContextSummary: recentDigest,
      isReconnect: true,
      reconnectRecentTranscript: reconnectDigest,
      macPaired: true,
    });
    assert.match(instructions, /阿明/);
    assert.match(instructions, /小狐狸/);
    assert.match(instructions, /用户常驻上海/);
    assert.match(instructions, /周五下午两点有评审会/);
    assert.match(instructions, /无缝续聊提示/);
    assert.match(instructions, /我们刚才说到哪了/);
    assert.match(instructions, /选图或拍照/);
  });

  it('enforces exponential backoff limit, rejects non-reconnectable errors, and stops on user hangup', () => {
    assert.equal(isVoiceErrorReconnectable('实时语音控制通道已断开：network reset'), true);
    assert.equal(isVoiceErrorReconnectable('尚未登录 ChatGPT 语音通道', 'not_signed_in'), false);
    assert.equal(isVoiceErrorReconnectable('未授予麦克风权限'), false);

    const policy = new VoiceReconnectPolicy([1000, 2000]);
    const r1 = policy.nextRetry('ICE failed');
    assert.equal(r1.shouldRetry, true);
    assert.equal(r1.delayMs, 1000);
    const r2 = policy.nextRetry('ICE failed');
    assert.equal(r2.shouldRetry, true);
    assert.equal(r2.delayMs, 2000);
    const r3 = policy.nextRetry('ICE failed');
    assert.equal(r3.shouldRetry, false);

    policy.reset();
    policy.markUserCancelled();
    assert.equal(policy.nextRetry('ICE failed').shouldRetry, false);
    assert.deepEqual(VOICE_RECONNECT_BACKOFF_DELAYS_MS, [1200, 2500, 5000]);
  });
});

describe('Cap 6: Single-call cross-host routing (local / Mac / cloud)', () => {
  it('routes to Mac/cloud per delegation when paired, and gracefully falls back to local when unpaired', () => {
    assert.equal(detectRequestedVoiceHost('去我 Mac 上帮我查一下日志'), 'mac');
    assert.equal(detectRequestedVoiceHost('用云端跑一下这个分析'), 'cloud');
    assert.equal(detectRequestedVoiceHost('就在手机本地算一下'), 'local');
    assert.equal(detectRequestedVoiceHost('今天天气怎么样'), null);
    assert.equal(detectRequestedVoiceHost('不要在 Mac 上，改回本机处理'), 'local');

    const pairedPlan = resolveVoiceHostRoute('去我 Mac 上跑一下单测', {
      macPaired: true,
      cloudPaired: true,
      gatewayName: 'MIdeiMac',
      defaultHost: 'local',
    });
    assert.equal(pairedPlan.effectiveTarget, 'mac');
    assert.equal(pairedPlan.fallbackSpokenNotice, null);
    assert.equal(pairedPlan.changedFromDefault, true);

    const unpairedPlan = resolveVoiceHostRoute('去我 Mac 上跑一下单测', {
      macPaired: false,
      cloudPaired: false,
      gatewayName: '',
      defaultHost: 'local',
    });
    assert.equal(unpairedPlan.effectiveTarget, 'local');
    assert.ok(unpairedPlan.fallbackSpokenNotice !== null);
    assert.match(unpairedPlan.fallbackSpokenNotice!, /Mac/);
  });
});

describe('Cap 7: Post-hangup recap bullets, spoken todos & long-term facts with dedup', () => {
  it('extracts 2-4 recap bullets, todos, and facts only for calls with real turns and deduplicates writes', async () => {
    // Empty / filler-only call yields no recap
    const emptyRecap = extractVoiceCallRecap([
      { messageId: 'e1', role: 'user', text: '嗯嗯', createdAt: '2026-12-03T06:00:00Z' },
    ]);
    assert.equal(emptyRecap.hasMeaningfulContent, false);
    assert.equal(emptyRecap.bullets.length, 0);
    const noReminder = extractVoiceCallRecap([
      { messageId: 'e2', role: 'user', text: '不用提醒我买机票。', createdAt: '2026-12-03T06:00:00Z' },
    ]);
    assert.equal(noReminder.extractedTodos.length, 0);

    const entries = [
      { messageId: 'm1', role: 'user' as const, text: '记住我平时喜欢喝无糖燕麦拿铁。提醒我明天上午十点给客户发方案。', createdAt: '2026-12-03T06:00:00Z' },
      { messageId: 'm2', role: 'assistant' as const, text: '好的，我记下了你喜欢无糖燕麦拿铁，明天上午十点发方案也记好啦。', createdAt: '2026-12-03T06:00:05Z' },
      { messageId: 'm3', role: 'user' as const, text: '顺便把周五的周报提纲也整理一下', createdAt: '2026-12-03T06:00:12Z' },
    ];

    const local = extractVoiceCallRecap(entries, 'Amber');
    assert.deepEqual(local.bullets, []);
    assert.equal(local.extractedTodos.length, 1);
    assert.equal(local.extractedFacts.length, 1);
    const recap = await generateVoiceCallRecap(entries, {
      generateText: async () => JSON.stringify({ key_points: ['明天上午十点发送客户方案。', '周五的周报提纲也需要整理。'] }),
    });
    assert.equal(recap.digestStatus, 'ready');
    assert.equal(recap.hasMeaningfulContent, true);
    assert.ok(recap.bullets.length >= 2 && recap.bullets.length <= 4);
    assert.equal(recap.extractedTodos.length, 1);
    assert.match(recap.extractedTodos[0].title, /给客户发方案/);
    assert.equal(recap.extractedFacts.length, 1);
    assert.match(recap.extractedFacts[0].content, /无糖燕麦拿铁/);

    // Deduplication prevents duplicate persistence
    const dedupTodos = deduplicateVoiceTodos(recap.extractedTodos, ['明天上午十点给客户发方案']);
    assert.equal(dedupTodos.length, 0);
    const dedupFacts = deduplicateVoiceFacts(recap.extractedFacts, ['我平时喜欢喝无糖燕麦拿铁']);
    assert.equal(dedupFacts.length, 0);

    // Summary card projection carries recapBullets & counts
    const callId = 'call_recap_1';
    const messages = [
      makeUIMessage('user', [{ type: 'text', text: entries[0].text, metadata: makeVoiceCallTranscriptMetadata(callId) }]),
      makeUIMessage('assistant', [{ type: 'text', text: entries[1].text, metadata: makeVoiceCallTranscriptMetadata(callId) }]),
      makeUIMessage('assistant', [{
        type: 'text',
        text: '📞 语音通话 · 00:45',
        metadata: makeVoiceCallSummaryMetadata({
          callId: callId,
          durationSeconds: 45,
          engineMode: 'codex_realtime',
          startedAt: '2026-12-03T06:00:00Z',
          endedAt: '2026-12-03T06:00:45Z',
          recapBullets: recap.bullets,
          savedTodosCount: 1,
          savedMemoriesCount: 1,
        }),
      }]),
    ];
    const proj = projectVoiceCallTimeline(messages, '', 'Amber');
    const card = proj.cardsByIndex.get(2);
    assert.ok(card !== undefined);
    assert.deepEqual(card!.recapBullets, recap.bullets);
    assert.equal(card!.savedTodosCount, 1);
    assert.equal(card!.savedMemoriesCount, 1);
  });
});

it('reads all prose including conversational tildes, but keeps background briefs short and cues truthful', () => {
  const prose = '好呀~~~我们可以慢慢聊。'.repeat(16) + '这句也要读完。';
  const spoken = buildVoiceDualTrackSummary(prose);
  assert.equal(spoken.hasRichScreenContent, false);
  assert.ok(spoken.spokenSummary.endsWith('这句也要读完。'));
  const brief = buildVoiceDualTrackSummary(prose, 130, { speakFullProse: false, producedVisibleTimelineReply: true });
  assert.ok(brief.spokenSummary.length <= 130);
  assert.doesNotMatch(brief.spokenSummary, /对话里/);
  for (const raw of ['~~~ts\nlet v = 1\n~~~', 'www.example.org', 'https://example.org', '[说明](notes.md)',
    '甲 | 乙\n--- | ---\n1 | 2', '## 标题', '- 甲\n+ 乙\n* 丙', '1. 甲\n2. 乙\n3. 丙']) {
    const hidden = buildVoiceDualTrackSummary(raw, 130, { producedVisibleTimelineReply: false });
    assert.equal(hidden.hasRichScreenContent, true, raw);
    assert.doesNotMatch(hidden.spokenSummary, /发在对话|https?:|www\.|notes.md/);
    assert.match(buildVoiceDualTrackSummary(raw, 130, { producedVisibleTimelineReply: true }).spokenSummary, /对话里/);
  }
  assert.equal(buildVoiceDualTrackSummary('- 甲\n- 乙').hasRichScreenContent, false);
  assert.equal(buildVoiceDualTrackSummary('我发给你了。\n# 标题', 130,
    { producedVisibleTimelineReply: true }).spokenSummary, '我发给你了。');
});

it('applies a floor at detection, counts only confirmed rapid interruptions and resets after late speech', async () => {
  const { VoiceBargeInPatience, recommendedEndpointSilenceMs } = await import('../main/ets/voice/voice_call_state.ts');
  assert.equal(recommendedEndpointSilenceMs('说完了'), 1050);
  assert.equal(recommendedEndpointSilenceMs('不过'), 1750);
  const p = new VoiceBargeInPatience();
  p.playbackStartedAt = 100;
  p.detect(200);
  assert.equal(p.floorMs(), 2400);
  p.discardDetection();
  assert.equal(p.floorMs(), 0);
  p.detect(5100);
  p.confirm(5300);
  assert.equal(p.floorMs(), 2400);
  p.confirm(13000, true);
  assert.equal(p.floorMs(), 3200);
  p.playbackStartedAt = 14000;
  p.confirm(19001);
  assert.equal(p.floorMs(), 0);
  p.confirm(20000, true);
  assert.equal(p.floorMs(), 2400);
  p.reset();
  assert.equal(p.floorMs(), 0);
});

it('uses the send_to_chat receipt rather than display_title or JSON in the capsule and detail', async () => {
  const { toolDisplayTitle, humanToolActivityPhrase, toolSandboxInputPreview, toolActivityOutputTail, buildToolHumanDetail } =
    await import('../main/ets/index.ts');
  const tool = makeToolPart('id', 'send_to_chat', '{"content":"private","display_title":"已发送"}');
  tool.approvalState = { type: 'auto' };
  assert.equal(toolDisplayTitle(tool), '正在发送内容到对话');
  for (const visible of [false, true]) {
    const receipt = { ok: true, visible, message_id: 'secret-id' };
    tool.output = [{ type: 'text', text: JSON.stringify(receipt), metadata: null }];
    const title = toolDisplayTitle(tool);
    assert.equal(title, visible ? '已发到对话' : '未能发到对话');
    assert.equal(humanToolActivityPhrase(tool), title);
    assert.equal(toolSandboxInputPreview(tool), '');
    assert.equal(toolActivityOutputTail(tool, receipt), '');
    assert.equal(tool.output[0].type, 'text');
    assert.doesNotMatch(JSON.stringify(buildToolHumanDetail(tool.toolName, JSON.parse(tool.input), receipt,
      tool.output[0].text, title)), /private|secret-id/);
  }
});

it('holds unstable Markdown leads but streams conversational tildes exactly once', () => {
  const lead = (text: string) => buildVoiceDualTrackSummary(text, undefined, { streaming: true }).spokenSummary;
  for (const tildes of ['~', '~~', '~~~']) {
    const first = '好呀' + tildes + '我们慢慢聊。';
    assert.ok(lead(first));
    assert.ok(buildVoiceDualTrackSummary(first + '接着说。').spokenSummary.startsWith(lead(first)));
  }
  for (const [partial, full] of [['好呀~~看[这里！', '好呀~~看[这里！](notes.md)'], ['*这句要强调。', '*这句要强调。*']]) {
    assert.ok(buildVoiceDualTrackSummary(full).spokenSummary.startsWith(lead(partial)), partial);
  }
});

it('drops only an exact post-tool echo when a preamble shares the assistant message', async () => {
  const { withoutVoiceChatEcho, toText } = await import('../main/ets/index.ts');
  const tool = makeToolPart('send', 'send_to_chat', '{"content":"资料"}');
  const delivery = toMessageNode(makeUIMessage('assistant', [
    { type: 'text', text: '**标题**\n\n资料', metadata: { voice_chat_delivery: true, voice_chat_title: '标题' } },
  ]));
  const msg = makeUIMessage('assistant', [{ type: 'text', text: '我来查。', metadata: null }, tool,
    { type: 'text', text: '资料', metadata: null }]);
  const clean = withoutVoiceChatEcho(msg, [delivery])!;
  assert.equal(toText(clean).trim(), '我来查。');
  assert.deepEqual(clean.parts, msg.parts.slice(0, 2));
  const more = makeUIMessage('assistant', msg.parts.concat({ type: 'text', text: '还有补充。', metadata: null }));
  assert.equal(withoutVoiceChatEcho(more, [delivery]), more);
});
