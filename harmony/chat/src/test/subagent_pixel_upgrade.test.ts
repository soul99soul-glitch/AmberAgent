import test from 'node:test';
import assert from 'node:assert/strict';
import {
  CONTENT_SAFETY_FRIENDLY_MESSAGE,
  DQ_PIXEL_SPRITE_NAMES,
  extractProviderHttpStatus,
  providerErrorHttpStatus,
  isContentSafetyRejection,
  formatFriendlyProviderError,
  dqSpriteIndexForName,
  dqSpriteIndexForIdentity,
  cleanSubAgentFallbackDisplayName,
  resolveSubAgentPixelIdentity,
  pickRandomDqNickname,
  subAgentPixelPersonaFlavor,
  buildSubAgentPixelPersonaPrompt,
  subAgentHumanStatusPhrase,
  formatSubAgentReturnBatchTitle,
  formatSubAgentReturnBatchHeadline,
  stackedSubAgentAvatarIdentities,
  SubAgentModelPool,
  subAgentPoolFallbackReason,
  shouldCleanupEphemeralSubAgentRun,
  makeSubAgentResult,
  classifyGenerationFailure,
  GenerationSubAgentRunner,
  makeSubAgentDefinition,
  makeSubAgentTaskSpec,
  makeAssistant,
  makeGenerationRetrySetting,
  makeAssistantMessage,
  makeUIMessage,
  makeConversation,
  toMessageNode,
  currentMessages,
  applySubAgentReturns,
  subAgentFinalTextFromTools,
  SubAgentManager,
  makeSubAgentRuntimeSetting,
  AgentTaskStore,
  SessionAccessGrantStore,
} from '../main/ets/index.ts';
import { withProviderHttpStatus } from '../main/ets/chat/provider_response_error.ts';
import type {
  ProviderModel,
  SubAgentGenerationPort,
  SubAgentGenerationRequest,
  SubAgentModelSelection,
  SubAgentPoolFallbackReason,
  SubAgentTranscriptPort,
  UIMessage,
} from '../main/ets/index.ts';

test('Upgrade 1: 422 content-safety copy takes priority over body hints only for transport 422', () => {
  assert.equal(extractProviderHttpStatus('HTTP 422 unprocessable_entity_error: new_sensitive (1027)'), 422);
  assert.equal(extractProviderHttpStatus('HTTP 401 unauthorized: content_policy mentioned in body'), 401);
  assert.equal(extractProviderHttpStatus('HTTP 429 Too Many Requests: safety quota'), 429);
  assert.equal(extractProviderHttpStatus('HTTP 503 overloaded'), 503);

  assert.equal(isContentSafetyRejection('HTTP 422 new_sensitive (1027)'), true);
  assert.equal(isContentSafetyRejection('request failed: 422 {"error":{"code":"content_policy_violation"}}'), true);
  assert.equal(isContentSafetyRejection('sensitive_content blocked output 1027'), true);
  assert.equal(formatFriendlyProviderError('HTTP 422 new_sensitive (1027)'), CONTENT_SAFETY_FRIENDLY_MESSAGE);
  assert.equal(formatFriendlyProviderError('HTTP 422 Unprocessable Entity'), CONTENT_SAFETY_FRIENDLY_MESSAGE);
  assert.equal(formatFriendlyProviderError('1027'), CONTENT_SAFETY_FRIENDLY_MESSAGE);

  // HTTP 401 / 403 / 429 / 500 must NOT be misclassified as content safety even if text mentions policy/safety
  assert.equal(isContentSafetyRejection('HTTP 401 invalid api key safety'), false);
  assert.equal(isContentSafetyRejection('HTTP 400 new_sensitive (1027)'), false);
  assert.equal(isContentSafetyRejection('HTTP 403 forbidden content_policy'), false);
  assert.equal(isContentSafetyRejection('HTTP 429 rate limit new_sensitive'), false);
  assert.equal(isContentSafetyRejection('HTTP 500 internal server error safety'), false);
  assert.equal(formatFriendlyProviderError('HTTP 401 invalid api key'), 'HTTP 401 invalid api key');

  // generation_retry classification aligns with HTTP status priority
  assert.equal(classifyGenerationFailure(new Error('HTTP 422 new_sensitive (1027)')).category, 'SAFETY');
  assert.equal(classifyGenerationFailure(new Error('HTTP 401 unauthorized content_policy')).category, 'AUTH');
  assert.equal(classifyGenerationFailure(new Error('HTTP 429 too many requests safety')).category, 'RATE_LIMIT');
  assert.equal(classifyGenerationFailure(new Error('HTTP 429 insufficient_quota new_sensitive')).category, 'RATE_LIMIT');
  assert.equal(classifyGenerationFailure(new Error('400 new_sensitive (1027)')).category, 'BAD_REQUEST');
  assert.equal(classifyGenerationFailure(new Error('HTTP 503 unauthorized content_policy')).category, 'SERVER');
  assert.equal(formatFriendlyProviderError('Failed to get response: 400 new_sensitive'), 'Failed to get response: 400 new_sensitive');
  assert.equal(formatFriendlyProviderError('Failed to get response: 422'), CONTENT_SAFETY_FRIENDLY_MESSAGE);
  const badRequest = withProviderHttpStatus(new Error('content_filter: sample error mentions HTTP 422'), 400);
  assert.equal(classifyGenerationFailure(badRequest).category, 'BAD_REQUEST');
  assert.equal(formatFriendlyProviderError(badRequest.message, providerErrorHttpStatus(badRequest)), badRequest.message);
  const rateLimit = withProviderHttpStatus(new Error('ChatGPT 套餐共享额度已达上限'), 429);
  assert.equal(subAgentPoolFallbackReason(rateLimit.message, providerErrorHttpStatus(rateLimit)), 'http_429_rate_limit');
});

test('Upgrade 2: 24 DQ sprites, suffix cleanup, unified naming priority, and sibling deduplication', () => {
  assert.equal(DQ_PIXEL_SPRITE_NAMES.length, 24);
  assert.equal(dqSpriteIndexForName('魔王'), 1);
  assert.equal(dqSpriteIndexForName('@史莱姆'), 7);
  assert.equal(dqSpriteIndexForName('dq:勇者'), 0);
  assert.equal(dqSpriteIndexForIdentity('dq:巫师|run-123'), 4);
  const renamed = resolveSubAgentPixelIdentity({ nickname: '魔王_2', fallbackIdentity: 'run:123' });
  assert.equal(renamed.displayName, '魔王');
  assert.equal(dqSpriteIndexForIdentity(renamed.avatarIdentity), 1);

  // Trailing numeric suffixes are stripped for display while preserving stem
  assert.equal(cleanSubAgentFallbackDisplayName('explorer_2'), 'explorer');
  assert.equal(cleanSubAgentFallbackDisplayName('/root/research-3'), 'research');
  assert.equal(cleanSubAgentFallbackDisplayName('来源核查_2'), '来源核查');

  // ① Explicit DQ nickname aligns displayName and avatarIdentity 100%
  const dqId = resolveSubAgentPixelIdentity({
    nickname: '魔王',
    roleName: 'explorer_2',
    rawIdentifier: 'explorer_2',
    fallbackIdentity: 'run:abc',
  });
  assert.equal(dqId.displayName, '魔王');
  assert.equal(dqSpriteIndexForIdentity(dqId.avatarIdentity), dqSpriteIndexForName('魔王'));
  assert.equal(dqId.debugIdentifier, 'explorer_2');

  // ② Explicit meaningful Chinese role name kept with clean suffix stripping
  const zhId = resolveSubAgentPixelIdentity({
    roleName: '来源核查_2',
    rawIdentifier: '来源核查_2',
    fallbackIdentity: 'run:zh-1',
  });
  assert.equal(zhId.displayName, '来源核查');

  // ③ English slug maps to DQ sprite name; raw identifier preserved for diagnostics only
  const slugId = resolveSubAgentPixelIdentity({
    roleName: 'explorer_2',
    rawIdentifier: 'explorer_2',
    fallbackIdentity: 'run:slug-1',
  });
  assert.equal(DQ_PIXEL_SPRITE_NAMES.includes(slugId.displayName), true);
  assert.equal(slugId.debugIdentifier, 'explorer_2');

  // Random picker deduplicates across all 24 characters before repeating
  const used = new Set<string>();
  for (let i = 0; i < 24; i++) {
    const picked = pickRandomDqNickname(used, () => 0);
    assert.equal(used.has(picked), false);
    used.add(picked);
  }
  assert.equal(used.size, 24);
});

test('Upgrade 3: plain-Chinese human status phrases and stacked return batch formatting', () => {
  assert.equal(subAgentHumanStatusPhrase('completed'), '刚交卷');
  assert.equal(subAgentHumanStatusPhrase('failed'), '遇到点状况');
  assert.equal(subAgentHumanStatusPhrase('approval_required'), '等你点个头');
  assert.equal(subAgentHumanStatusPhrase('running', null, 'search_web'), '正在查资料…');
  assert.equal(subAgentHumanStatusPhrase('running', null, 'scrape_web'), '翻网页核对中…');
  assert.equal(subAgentHumanStatusPhrase('running', null, 'session_read'), '翻旧记录中…');
  assert.equal(subAgentHumanStatusPhrase('running', '第 2/4 步：整理要点', null), '整理结果中…');
  assert.equal(subAgentHumanStatusPhrase('running', '第 2/4 步：对比口径', null), '对比口径');

  const items = [
    { id: '1', displayName: '勇者', avatarIdentity: 'dq:勇者' },
    { id: '2', displayName: '史莱姆', avatarIdentity: 'dq:史莱姆' },
    { id: '3', displayName: '巫师', avatarIdentity: 'dq:巫师' },
  ];
  assert.equal(formatSubAgentReturnBatchTitle(items), '勇者、史莱姆等 3 位帮手已归队');
  assert.equal(formatSubAgentReturnBatchHeadline(items), '勇者、史莱姆等 3 位帮手已归队 · 查看过程');
  assert.deepEqual(stackedSubAgentAvatarIdentities(items, 2), ['dq:勇者', 'dq:史莱姆']);
});

test('Upgrade 4: ephemeral vs durable cleanup guards long, viewed, decision, followup, and descendant runs', () => {
  const shortCompleted = makeSubAgentResult({ status: 'completed', summary: '已查清结论' });
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral',
    status: 'completed',
    checkpointPolicy: 'none',
    displayText: '简短结论',
    result: shortCompleted,
    isBeingViewed: false,
    hasPendingFollowup: false,
    hasOpenDescendants: false,
    referencedByTranscriptExcerpt: false,
  }), true);

  // Durable stays retained
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'durable',
    status: 'completed',
    checkpointPolicy: 'none',
    displayText: '简短结论',
    result: shortCompleted,
    isBeingViewed: false,
    hasPendingFollowup: false,
    hasOpenDescendants: false,
    referencedByTranscriptExcerpt: false,
  }), false);

  // Open / long / decision / followup / descendant / transcript-ref all retained
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral', status: 'completed', checkpointPolicy: 'none',
    displayText: '简短结论', result: shortCompleted,
    isBeingViewed: true, hasPendingFollowup: false, hasOpenDescendants: false, referencedByTranscriptExcerpt: false,
  }), false);
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral', status: 'completed', checkpointPolicy: 'pause_for_decision',
    displayText: '简短结论', result: shortCompleted,
    isBeingViewed: false, hasPendingFollowup: false, hasOpenDescendants: false, referencedByTranscriptExcerpt: false,
  }), false);
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral', status: 'completed', checkpointPolicy: 'none',
    displayText: '长报告'.repeat(600), result: shortCompleted,
    isBeingViewed: false, hasPendingFollowup: false, hasOpenDescendants: false, referencedByTranscriptExcerpt: false,
  }), false);
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral', status: 'completed', checkpointPolicy: 'none',
    displayText: '简短结论', result: shortCompleted,
    isBeingViewed: false, hasPendingFollowup: true, hasOpenDescendants: false, referencedByTranscriptExcerpt: false,
  }), false);
  assert.equal(shouldCleanupEphemeralSubAgentRun({
    executionMode: 'ephemeral', status: 'completed', checkpointPolicy: 'none',
    displayText: '简短结论', result: shortCompleted,
    isBeingViewed: false, hasPendingFollowup: false, hasOpenDescendants: true, referencedByTranscriptExcerpt: false,
  }), false);
});

test('Upgrade 5: cross-provider model pool fans out reservations and retries once on 422/429', async () => {
  const pool = new SubAgentModelPool();
  const candidates = [
    { modelId: 'm-a1', apiModelId: 'gpt-5', providerId: 'prov-a' },
    { modelId: 'm-a2', apiModelId: 'gpt-5-mini', providerId: 'prov-a' },
    { modelId: 'm-b1', apiModelId: 'claude-4', providerId: 'prov-b' },
  ];

  const first = pool.select(candidates);
  assert.ok(first !== null);
  const res1 = pool.reserve(first);
  const second = pool.select(candidates);
  assert.ok(second !== null);
  assert.notEqual(second.providerId, first.providerId);
  pool.release(res1);
  assert.equal(pool.reservedCountForProvider(first.providerId), 0);

  // Fallback prefers different provider on 422/429
  assert.equal(subAgentPoolFallbackReason('HTTP 422 new_sensitive (1027)'), 'http_422_moderation');
  assert.equal(subAgentPoolFallbackReason('HTTP 429 rate_limit'), 'http_429_rate_limit');
  assert.equal(subAgentPoolFallbackReason('HTTP 401 unauthorized'), null);
  const fb = pool.selectFallbackCandidate(candidates, {
    failedModelId: 'm-a1',
    failedApiModelId: 'gpt-5',
    failedProviderId: 'prov-a',
  });
  assert.equal(fb?.providerId, 'prov-b');

  // Runner executes at most 1 cross-provider retry before output and releases all reservations
  const modelA: ProviderModel = {
    id: 'm-a1', modelId: 'gpt-5', displayName: 'GPT-5', type: 'chat',
    inputModalities: ['TEXT'], outputModalities: ['TEXT'], abilities: ['TOOL'],
    customHeaders: [], customBodies: [],
  };
  const modelB: ProviderModel = {
    id: 'm-b1', modelId: 'claude-4', displayName: 'Claude 4', type: 'chat',
    inputModalities: ['TEXT'], outputModalities: ['TEXT'], abilities: ['TOOL'],
    customHeaders: [], customBodies: [],
  };
  const runModels: string[] = [];
  const releasedIds: string[] = [];
  const port: SubAgentGenerationPort = {
    resolveModel: async () => modelA,
    resolveModelSelection: async (): Promise<SubAgentModelSelection> => ({
      model: modelA,
      providerId: 'prov-a',
      reservation: pool.reserve(candidates[0]),
    }),
    resolveFallbackModel: async (_failed, _pid, reason: SubAgentPoolFallbackReason): Promise<SubAgentModelSelection> => {
      assert.equal(reason, 'http_422_moderation');
      return {
        model: modelB,
        providerId: 'prov-b',
        reservation: pool.reserve(candidates[2]),
      };
    },
    releaseReservation: (res) => {
      if (res !== null) {
        releasedIds.push(res.modelId);
        pool.release(res);
      }
    },
    resolveAssistant: async () => ({
      assistant: makeAssistant({ name: 'Amber', systemPrompt: 'intimate main soul 宝宝' }),
      generationRetry: makeGenerationRetrySetting({ enabled: false, maxRetries: 0 }),
      autoApproveTools: false,
      autoApproveHighRiskTools: false,
      mainAgentName: 'Amber',
    }),
    run: async (req: SubAgentGenerationRequest): Promise<UIMessage[]> => {
      runModels.push(req.model.id);
      // Verify AgentSoul isolation & DQ RPG persona injection!
      assert.equal(req.assistant.systemPrompt.includes('像素小分队成员「魔王」'), true);
      assert.equal(req.assistant.systemPrompt.includes('受用户与主代理「Amber」共同统领调遣'), true);
      assert.equal(req.assistant.systemPrompt.includes('intimate main soul'), false);
      assert.equal(req.assistant.systemPrompt.includes('宝宝'), false);
      if (runModels.length === 1) {
        const reasoning = makeUIMessage('assistant', [{
          type: 'reasoning', reasoning: 'Checking sources', createdAt: '', finishedAt: null, metadata: null,
        }]);
        req.onUpdate([...req.messages, reasoning]);
        throw new Error('HTTP 422 new_sensitive (1027)');
      }
      const reportTool = req.tools.find((t) => t.name === 'subagent_report');
      if (reportTool !== undefined) {
        await reportTool.execute({ summary: '换池成功结论', findings: ['ok'], evidence: [], risks: [], recommended_next_steps: [], confidence: 'high' });
      }
      return [...req.messages, makeAssistantMessage('换池成功结论')];
    },
  };
  const runner = new GenerationSubAgentRunner(port);
  const res = await runner.run(
    makeSubAgentDefinition({ id: 'explorer', name: 'Explorer', description: 'recon', systemPrompt: 'Be concise.', toolAllowlist: [] }),
    makeSubAgentTaskSpec({ objective: '调研', outputFormat: '要点', toolsAndSources: 'none', boundaries: 'read-only' }),
    [],
    () => {},
    () => {},
    undefined,
    { pixelNickname: '魔王', executionMode: 'ephemeral' },
  );
  assert.equal(res.status, 'completed');
  assert.deepEqual(runModels, ['m-a1', 'm-b1']);
  assert.deepEqual(releasedIds, ['m-a1', 'm-b1']);
  assert.equal(pool.reservedCountForProvider('prov-a'), 0);
  assert.equal(pool.reservedCountForProvider('prov-b'), 0);
});

test('Upgrade 6: 24 DQ RPG personas cover all sprites and SubAgentManager cleans up ephemeral short runs after report', async () => {
  for (const name of DQ_PIXEL_SPRITE_NAMES) {
    const flavor = subAgentPixelPersonaFlavor(name);
    assert.ok(flavor.length > 10);
    const prompt = buildSubAgentPixelPersonaPrompt(name, '琥珀');
    assert.equal(prompt.includes(`「${name}」`), true);
    assert.equal(prompt.includes('主代理「琥珀」'), true);
    assert.equal(prompt.includes('绝不继承或模仿主代理的亲密人设口吻'), true);
  }

  const deletedPaths: string[] = [];
  const writtenFiles = new Set<string>();
  const transcriptPort: SubAgentTranscriptPort = {
    canonicalPath: async (p) => p,
    appendText: async (p) => { writtenFiles.add(p); },
    exists: async (p) => writtenFiles.has(p),
    isRegularFile: async (p) => writtenFiles.has(p),
    isPathInside: async () => true,
    readTail: async () => ({ text: '', startsAfterFileStart: false }),
    deleteFile: async (p) => {
      writtenFiles.delete(p);
      deletedPaths.push(p);
    },
  };

  let idSeq = 0;
  const manager = new SubAgentManager({
    getSubAgentSetting: () => makeSubAgentRuntimeSetting(),
    runner: {
      run: async (_def, _task, _tools, liveText) => {
        liveText('简短完成报告');
        return makeSubAgentResult({ status: 'completed', summary: '简短完成报告' });
      },
    },
    agentTaskStore: new AgentTaskStore({
      files: {
        readText: async () => null,
        writeTextAtomic: async () => {},
      },
      snapshotPath: '/sandbox/tasks.json',
      now: () => 1733600000000,
    }),
    sessionAccessGrantStore: new SessionAccessGrantStore(),
    transcript: transcriptPort,
    newId: () => `run-${++idSeq}`,
    now: () => 1733600000000,
    sleep: async () => {},
    transcriptPathForRun: (rid) => `/sandbox/runs/${rid}.jsonl`,
  });

  const started1 = await manager.start('conv-1', {
    subagent_id: 'explorer',
    execution_mode: 'ephemeral',
    task: { objective: '快速核对' },
  }, [{
    name: 'search_web',
    description: 'search',
    parameters: () => ({ type: 'object', properties: {} }),
    execute: async () => [],
  }]);
  const started2 = await manager.start('conv-1', {
    subagent_id: 'explorer',
    execution_mode: 'durable',
    task: { objective: '深度调研' },
  }, [{
    name: 'search_web',
    description: 'search',
    parameters: () => ({ type: 'object', properties: {} }),
    execute: async () => [],
  }]);

  assert.equal(typeof started1['pixel_nickname'], 'string');
  assert.equal(typeof started2['pixel_nickname'], 'string');
  assert.notEqual(started1['pixel_nickname'], started2['pixel_nickname']);
  assert.equal(started1['execution_mode'], 'ephemeral');
  assert.equal(started2['execution_mode'], 'durable');

  await new Promise<void>((resolve) => setImmediate(resolve));
  assert.deepEqual(deletedPaths, [], 'terminal transcript alone does not permit cleanup');
  const final = await manager.read('run-1');
  const receipt = makeUIMessage('assistant', [{
    type: 'tool', toolName: 'subagent_start', toolCallId: 'dispatch', input: '{}',
    output: [{ type: 'text', text: JSON.stringify({ ...started1, status: 'dispatched' }), metadata: null }],
    approvalState: { type: 'auto' }, metadata: null,
  }]);
  const parent = makeConversation('conv-1', [toMessageNode(receipt)]);
  manager.confirmParentReportsPersisted(parent);
  assert.deepEqual(deletedPaths, [], 'a saved dispatch receipt still lacks the complete report');
  const saved = applySubAgentReturns(parent, new Map([['run-1', final]]));
  assert.ok(saved);
  const returned = currentMessages(saved)[0].parts[0];
  assert.equal(returned.type, 'tool');
  if (returned.type === 'tool') assert.equal(subAgentFinalTextFromTools('run-1', [returned]), '简短完成报告');
  manager.beginViewingRun('run-1');
  manager.beginViewingRun('run-1');
  manager.confirmParentReportsPersisted(saved);
  manager.endViewingRun('run-1');
  assert.deepEqual(deletedPaths, [], 'the second visible reader still needs the transcript');
  manager.endViewingRun('run-1');
  await new Promise<void>((resolve) => setImmediate(resolve));
  assert.deepEqual(deletedPaths, ['/sandbox/runs/run-1.jsonl']);
  assert.equal(writtenFiles.has('/sandbox/runs/run-2.jsonl'), true);
});
