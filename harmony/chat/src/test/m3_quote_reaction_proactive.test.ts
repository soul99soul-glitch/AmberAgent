import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  makeUIMessage,
  makeConversation,
  toMessageNode,
  serializeUIMessage,
  parseUIMessage,
  serializeMessageList,
  parseMessageList,
  messageSignature,
  runAppendUserMessage,
  buildCloudDialogueHeaders,
  parseNegotiatedDialogueFeatures,
  normalizeCloudDialogueEvent,
  CLOUD_DIALOGUE_VERSION_HEADER,
  CLOUD_DIALOGUE_FEATURES_HEADER,
  CLOUD_DIALOGUE_DEFAULT_FEATURES,
  LOCAL_ORIGIN_LEDGER_ID,
  buildComposerReplyDraft,
  validateReplyDraftForExecutionTarget,
  buildLocalReplyToFromDraft,
  foldReactionEvent,
  projectFoldedReactionsForTarget,
  applyFoldedReactionsToConversation,
  markReplyTargetsUnavailableInConversation,
  findLoadedMessageIndexByReplyTo,
  describeMessageReactionsAccessibility,
  extractProactiveSignalIdFromMessage,
  resolveProactiveFeedbackActionForEmoji,
  buildProactiveSignalMetadata,
  normalizeProactiveSummary,
  buildProactiveRestraintPatch,
  validateHeartbeatIntervalInput,
  HEARTBEAT_INTERVAL_PRESETS,
  HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES,
  type Conversation,
  type FoldedReactionEntry,
  type MessageOriginRef,
  type UIMessage,
} from '../main/ets/index.ts';

describe('M3 消息模型扩展与旧 JSON 读回兼容 (§5.3)', () => {
  it('旧 JSON 缺省 originRef / replyTo / reactions 时原位安全读回且不丢旧数据', () => {
    const legacyJson = JSON.stringify([
      {
        id: 'legacy-u1',
        role: 'user',
        parts: [{ type: 'text', text: '旧会话消息' }],
        annotations: [],
        createdAt: '2026-10-01T08:00:00.000Z',
      },
      {
        id: 'legacy-a1',
        role: 'assistant',
        parts: [{ type: 'text', text: '旧助手回复' }],
        annotations: [{ type: 'url_citation', title: 'Ref', url: 'https://example.com' }],
        createdAt: '2026-10-01T08:00:05.000Z',
        finishedAt: '2026-10-01T08:00:06.000Z',
        modelId: 'gpt-4o',
      },
    ]);
    const parsed: UIMessage[] = parseMessageList(legacyJson);
    assert.equal(parsed.length, 2);
    assert.equal(parsed[0].id, 'legacy-u1');
    assert.equal(parsed[0].originRef, undefined);
    assert.equal(parsed[0].replyTo, undefined);
    assert.equal(parsed[0].reactions, undefined);
    assert.equal(parsed[1].modelId, 'gpt-4o');
    assert.equal(parsed[1].annotations.length, 1);
  });

  it('originRef / replyTo / reactions 完整序列化与反序列化，且 unavailable 清空缓存预览', () => {
    const msg = makeUIMessage('assistant', [{ type: 'text', text: '交付日期改到周五了', metadata: null }], {
      id: 'cloud-reply-evt-22',
      originRef: { conversationId: 'conv-A', originLedgerId: 'ledger-cloud', eventId: 'evt-22' },
      replyTo: {
        conversationId: 'conv-A',
        originLedgerId: 'ledger-cloud',
        eventId: 'evt-17',
        role: 'user',
        preview: '交付日期确定了吗？',
      },
      reactions: {
        user: { emoji: '👍', seq: 41, updatedAtMs: 1732840000000 },
        agent: { emoji: '🫶', seq: 42 },
      },
    });
    const roundTripped = parseUIMessage(serializeUIMessage(msg));
    assert.deepEqual(roundTripped.originRef, msg.originRef);
    assert.deepEqual(roundTripped.replyTo, msg.replyTo);
    assert.deepEqual(roundTripped.reactions, msg.reactions);

    const sigBefore = messageSignature(roundTripped);
    const withUpdatedReaction = makeUIMessage(roundTripped.role, roundTripped.parts, {
      id: roundTripped.id,
      createdAt: roundTripped.createdAt,
      originRef: roundTripped.originRef,
      replyTo: roundTripped.replyTo,
      reactions: { user: { emoji: '🎉', seq: 45 }, agent: roundTripped.reactions?.agent },
    });
    assert.notEqual(sigBefore, messageSignature(withUpdatedReaction));

    const unavailableMsg = parseUIMessage(serializeUIMessage(makeUIMessage('user', [{ type: 'text', text: '跟进', metadata: null }], {
      replyTo: {
        conversationId: 'conv-A',
        originLedgerId: 'ledger-cloud',
        eventId: 'evt-deleted',
        role: 'assistant',
        preview: '不该被保留的敏感预览',
        unavailable: true,
      },
    })));
    assert.equal(unavailableMsg.replyTo?.unavailable, true);
    assert.equal(unavailableMsg.replyTo?.preview, '');
  });
});

describe('M3 协议头、能力协商、双账本隔离与折叠反应夹具 (§5.1–§5.3)', () => {
  it('默认携带 X-Amber-Dialogue-Version: 1 与 X-Amber-Dialogue-Features，老服务端缺省回显降级关闭', () => {
    const headers = buildCloudDialogueHeaders();
    assert.equal(headers[CLOUD_DIALOGUE_VERSION_HEADER], '1');
    assert.equal(headers[CLOUD_DIALOGUE_FEATURES_HEADER], CLOUD_DIALOGUE_DEFAULT_FEATURES);

    const legacy = parseNegotiatedDialogueFeatures(undefined);
    assert.equal(legacy.negotiated, false);
    assert.equal(legacy.replyRef, false);
    assert.equal(legacy.reaction, false);

    const partial = parseNegotiatedDialogueFeatures('reply-ref-v1');
    assert.equal(partial.negotiated, true);
    assert.equal(partial.replyRef, true);
    assert.equal(partial.reaction, false);

    const full = parseNegotiatedDialogueFeatures('reply-ref-v1, reaction-v1');
    assert.equal(full.negotiated, true);
    assert.equal(full.replyRef, true);
    assert.equal(full.reaction, true);
  });

  it('目标不在窗口的折叠反应 + 双账本同形 eventId 严格隔离 + 先到/撤回/重放幂等', () => {
    const cloudRef: MessageOriginRef = { conversationId: 'conv-A', originLedgerId: 'ledger-cloud', eventId: 'evt-17' };
    const macRef: MessageOriginRef = { conversationId: 'conv-A', originLedgerId: 'ledger-mac', eventId: 'evt-17' };

    let folded: FoldedReactionEntry[] = [];
    // 1. 反应先于目标消息到达（目标尚未载入）
    const r1 = foldReactionEvent(folded, cloudRef, 'agent', '🫶', 10, 1000);
    assert.equal(r1.changed, true);
    folded = r1.entries;

    // 2. 同形 eventId 在另一账本（ledger-mac）贴不同表情，互不串贴、不互相比较 seq
    const rMac = foldReactionEvent(folded, macRef, 'agent', '🎉', 3, 1100);
    assert.equal(rMac.changed, true);
    folded = rMac.entries;

    // 3. 旧 seq 重放被忽略，同 seq 同值幂等不变
    const rStale = foldReactionEvent(folded, cloudRef, 'agent', '👍', 8, 900);
    assert.equal(rStale.changed, false);
    const rDup = foldReactionEvent(folded, cloudRef, 'agent', '🫶', 10, 1000);
    assert.equal(rDup.changed, false);

    // 4. 用户贴 👍 后撤回 (emoji=null)，更旧的 seq 不能复活已撤回的表情
    folded = foldReactionEvent(folded, cloudRef, 'user', '👍', 11, 1200).entries;
    folded = foldReactionEvent(folded, cloudRef, 'user', null, 12, 1300).entries;
    const rResurrect = foldReactionEvent(folded, cloudRef, 'user', '❤️', 11, 1250);
    assert.equal(rResurrect.changed, false);

    // 5. 稍后目标消息进入会话：按规范锚点自动精确关联，绝不串贴到 ledger-mac
    const cloudMsg = makeUIMessage('user', [{ type: 'text', text: '云端消息', metadata: null }], {
      id: 'm-cloud-17',
      originRef: cloudRef,
    });
    const macMsg = makeUIMessage('user', [{ type: 'text', text: 'Mac 消息', metadata: null }], {
      id: 'm-mac-17',
      originRef: macRef,
    });
    const conv = makeConversation('conv-A', [toMessageNode(cloudMsg), toMessageNode(macMsg)], {
      assistantId: 'asst-1',
      title: '测试',
    });
    const applied = applyFoldedReactionsToConversation(conv, folded);
    assert.equal(applied.changed, true);
    assert.deepEqual(applied.updatedMessageIds.sort(), ['m-cloud-17', 'm-mac-17']);

    const projectedCloud = applied.conversation.messageNodes[0].messages[0];
    const projectedMac = applied.conversation.messageNodes[1].messages[0];
    assert.equal(projectedCloud.reactions?.agent?.emoji, '🫶');
    assert.equal(projectedCloud.reactions?.user, undefined);
    assert.equal(projectedMac.reactions?.agent?.emoji, '🎉');
    assert.equal(describeMessageReactionsAccessibility(projectedCloud.reactions, 'Amber'), 'Amber 对这条消息回应了 🫶');
    assert.equal(projectFoldedReactionsForTarget(folded, cloudRef)?.user, undefined);
  });

  it('离线本地引用随本地会话持久化，切到云端发送前拦截未镜像本地锚点且不丢草稿', async () => {
    const localMsg = makeUIMessage('assistant', [{ type: 'text', text: '本地离线答复内容', metadata: null }], {
      id: 'local-msg-1',
    });
    const draft = buildComposerReplyDraft(localMsg, 'conv-local');
    assert.ok(draft !== null);
    assert.equal(draft.originLedgerId, LOCAL_ORIGIN_LEDGER_ID);
    assert.equal(draft.isCloudAnchored, false);

    // 本地模式允许发送并持久化
    assert.equal(validateReplyDraftForExecutionTarget(draft, false, false, 'conv-local').ok, true);
    let saved: Conversation = makeConversation('conv-local', [toMessageNode(localMsg)], {
      assistantId: 'asst-1',
      title: '离线会话',
    });
    const localReplyTo = buildLocalReplyToFromDraft(draft);
    saved = await runAppendUserMessage(saved, '追问一下本地细节', {
      save: async (c: Conversation): Promise<void> => { saved = c; },
    }, localReplyTo);
    const persistedBlob = serializeMessageList(saved.messageNodes.map((n) => n.messages[0]));
    const reopened = parseMessageList(persistedBlob);
    assert.equal(reopened[1].replyTo?.eventId, 'local-msg-1');
    assert.equal(findLoadedMessageIndexByReplyTo(reopened, reopened[1].replyTo!, 'conv-local'), 0);
    assert.equal(findLoadedMessageIndexByReplyTo(reopened, reopened[1].replyTo!, 'forked-conv'), -1);
    const cloudTwin = makeUIMessage('user', [], { id: localMsg.id, originRef: {
      conversationId: 'conv-local', originLedgerId: 'cloud', eventId: localMsg.id,
    } });
    assert.equal(findLoadedMessageIndexByReplyTo([cloudTwin], reopened[1].replyTo!, 'conv-local'), -1);

    // 删除被引用消息后，引用方变为 unavailable 并清空缓存预览
    const afterMark = markReplyTargetsUnavailableInConversation(saved, {
      conversationId: 'conv-local',
      originLedgerId: LOCAL_ORIGIN_LEDGER_ID,
      eventId: 'local-msg-1',
    });
    assert.equal(afterMark.messageNodes[1].messages[0].replyTo?.unavailable, true);
    assert.equal(afterMark.messageNodes[1].messages[0].replyTo?.preview, '');

    // 切到云端模式时，未镜像到目标云账本的本地引用必须被拦下，提示用户显式取消引用
    const cloudBlocked = validateReplyDraftForExecutionTarget(draft, true, true, 'conv-local');
    assert.equal(cloudBlocked.ok, false);
    assert.match(cloudBlocked.reason, /尚未镜像|取消引用/);

    // 老服务端不支持 reply-ref-v1 时，即便是云锚点也禁止假成功发送
    const cloudMsg = makeUIMessage('assistant', [{ type: 'text', text: '云端答复', metadata: null }], {
      id: 'cloud-reply-e1',
      originRef: { conversationId: 'conv-cloud', originLedgerId: 'ledger-cloud', eventId: 'e1' },
    });
    const cloudDraft = buildComposerReplyDraft(cloudMsg, 'conv-cloud');
    assert.ok(cloudDraft !== null && cloudDraft.isCloudAnchored);
    assert.equal(validateReplyDraftForExecutionTarget(cloudDraft, true, false, 'conv-cloud').ok, false);
    const okCloud = validateReplyDraftForExecutionTarget(cloudDraft, true, true, 'conv-cloud');
    assert.equal(okCloud.ok, true);
    assert.deepEqual(okCloud.cloudRef, { conversationId: 'conv-cloud', originLedgerId: 'ledger-cloud', eventId: 'e1' });
  });

  it('proactive_message 归一化、signalId 提取与 👍/👎 反馈映射', () => {
    const ev = normalizeCloudDialogueEvent({
      seq: 50,
      id: 'proactive:sig_delivery_9',
      kind: 'proactive_message',
      role: 'assistant',
      text: '项目方刚刚回信，交付日改到周五',
      conversationId: 'conv-A',
      originLedgerId: 'ledger-cloud',
      replyTo: {
        conversationId: 'conv-A',
        originLedgerId: 'ledger-cloud',
        eventId: 'evt-17',
        role: 'user',
        preview: '项目方改交付日期了吗',
      },
    });
    assert.equal(ev.proactiveSignalId, 'sig_delivery_9');
    assert.equal(ev.replyTo?.eventId, 'evt-17');

    const msg = makeUIMessage('assistant', [{
      type: 'text',
      text: ev.text,
      metadata: buildProactiveSignalMetadata('sig_delivery_9'),
    }]);
    assert.equal(extractProactiveSignalIdFromMessage(msg), 'sig_delivery_9');
    assert.equal(resolveProactiveFeedbackActionForEmoji('👍'), 'replied');
    assert.equal(resolveProactiveFeedbackActionForEmoji('👎'), 'dismiss');
    assert.equal(resolveProactiveFeedbackActionForEmoji('🎉'), null);
  });
});

describe('M3 心跳与自动表情设置 PATCH /v2/proactive/restraint 校验 (§4.2 & §7)', () => {
  it('校验预设/推荐值、自定义整数边界，并仅序列化有改动的键', () => {
    assert.deepEqual(Array.from(HEARTBEAT_INTERVAL_PRESETS), [0, 15, 30, 60, 120, 240]);
    assert.equal(HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES, 30);

    assert.equal(validateHeartbeatIntervalInput(0).ok, true);
    assert.equal(validateHeartbeatIntervalInput(15).ok, true);
    assert.equal(validateHeartbeatIntervalInput(1440).ok, true);
    assert.equal(validateHeartbeatIntervalInput(14).ok, false);
    assert.equal(validateHeartbeatIntervalInput(1441).ok, false);
    assert.equal(validateHeartbeatIntervalInput(30.5).ok, false);
    assert.equal(validateHeartbeatIntervalInput('30.5').ok, false);
    assert.equal(validateHeartbeatIntervalInput('abc').ok, false);

    const summary = normalizeProactiveSummary({
      restraint: {
        quietHoursEnabled: true,
        quietHoursStart: '23:00',
        quietHoursEnd: '08:00',
        zoneId: 'Asia/Shanghai',
        heartbeatIntervalMinutes: 0,
        heartbeatMaxDigsPerDay: 8,
        heartbeatMaxTokensPerDay: 60000,
        heartbeatMaxDeliveriesPerDay: 2,
        heartbeatDigsToday: 3,
        heartbeatTokensUsedToday: 12400,
        heartbeatDeliveriesToday: 1,
      },
    });
    assert.ok(summary !== null);
    assert.equal(summary.restraint.autoReactionsSupportedByServer, false);
    assert.equal(summary.restraint.heartbeatDigsToday, 3);

    // 仅改动 heartbeatIntervalMinutes → PATCH 只包含这 1 个键
    const patch1 = buildProactiveRestraintPatch(summary.restraint, {
      heartbeatIntervalMinutes: 30,
      heartbeatMaxDigsPerDay: 8,
      heartbeatMaxTokensPerDay: 60000,
    });
    assert.equal(patch1.ok, true);
    assert.deepEqual(patch1.changedKeys, ['heartbeatIntervalMinutes']);
    assert.deepEqual(patch1.patch, { heartbeatIntervalMinutes: 30 });

    // 越界 / 小数校验拒绝
    assert.equal(buildProactiveRestraintPatch(summary.restraint, { heartbeatMaxDigsPerDay: 49 }).ok, false);
    assert.equal(buildProactiveRestraintPatch(summary.restraint, { heartbeatMaxTokensPerDay: 500001 }).ok, false);
    assert.equal(buildProactiveRestraintPatch(summary.restraint, { heartbeatMaxDeliveriesPerDay: 6 }).ok, false);
    assert.equal(buildProactiveRestraintPatch(summary.restraint, { heartbeatIntervalMinutes: 10 }).ok, false);

    // 当前 Cloud 的快照没有自动表情字段，PATCH 会忽略未知键。
    const unsupported = buildProactiveRestraintPatch(summary.restraint, { autoReactionsEnabled: false });
    assert.equal(unsupported.ok, false);
    assert.deepEqual(unsupported.patch, {});
    const supported = normalizeProactiveSummary({
      restraint: { heartbeatIntervalMinutes: 30, autoReactionsEnabled: true },
    });
    assert.deepEqual(buildProactiveRestraintPatch(supported!.restraint, { autoReactionsEnabled: false }).patch,
      { autoReactionsEnabled: false });
    // 旧网关也有 summary 和 restraint，但尚未实现心跳。
    assert.equal(normalizeProactiveSummary({ restraint: { quietHoursEnabled: true } }), null);
  });
});
