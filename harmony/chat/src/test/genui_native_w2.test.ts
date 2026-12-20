import test from 'node:test';
import assert from 'node:assert/strict';
import {
  GENUI_EVENT_METADATA_KEY,
  GENUI_FORMULA_ERROR_DISPLAY_TEXT,
  GENUI_SURFACE_METADATA_KEY,
  RENDER_NATIVE_UI_TOOL_NAME,
  buildGenUiEventSubmission,
  createRenderNativeUiToolDeclaration,
  evaluateGenUiFormulas,
  parseGenUiSurfaceSnapshot,
  readGenUiEventFromMetadata,
  readGenUiSurfaceRawFromMetadata,
  renderLiveWidgetToolSchemaJson,
  renderNativeUiToolSchemaJson,
  serializeGenUiSurfaceSnapshot,
  supportedGenUiRenderKeys,
} from '../main/ets/chat/genui_contract.ts';
import { checkGenUiJsonSafety, validateAndAutoFixGenUi } from '../main/ets/chat/genui_validator.ts';
import {
  GenUiStreamReducer,
  fromRenderNativeToolInput,
  splitTopLevelGenUiFences,
  validatePersistedGenUiSurface,
} from '../main/ets/chat/genui_reducer.ts';
import {
  buildGenUiPlannerPrompt,
  classifyGenUiVisualRoute,
  makeGenerativeUiSetting,
  shouldOfferAutonomousNativeUi,
} from '../main/ets/chat/genui_planner.ts';
import {
  GenUiTurnArbiter,
  attachDirectBoundSurfaceIfEligible,
  bindDirectGenUiToolResult,
  executeRenderNativeUiToolCall,
  findMatchingGenUiReceipts,
  canSubmitGenUiReceipt,
  projectHarmonySearchOutput,
} from '../main/ets/chat/genui_turn.ts';
import { groupMessageParts } from '../main/ets/chat/message_grouping.ts';
import { messageNodeRowPlainText } from '../main/ets/chat/persistence.ts';
import { parseMessageList, serializeMessageList } from '../main/ets/chat/serialize.ts';
import { makeAssistant } from '../main/ets/chat/assistant.ts';
import { makeConversation, toMessageNode } from '../main/ets/chat/conversation.ts';
import { makeUIMessage, makeUserMessage } from '../main/ets/chat/message.ts';
import type { UIMessage, UIMessagePart } from '../main/ets/chat/message.ts';
import { createMemoryConversationStore } from '../main/ets/chat/chat_turn.ts';
import { runAgenticToolLoop } from '../main/ets/chat/tool_loop.ts';
import { makeAgentTool, makeInputSchemaObj } from '../main/ets/chat/tool.ts';

const GOLDEN_HOTEL_TOOL_JSON: string = JSON.stringify({
  fallback: '两晚住宿加交通餐饮共 1820 元',
  nodes: [
    { id: 'root', type: 'Card', children: ['room', 'sum', 'go'] },
    { id: 'room', type: 'Slider', label: '每晚', bind: '/data/room', min: 240, max: 760, step: 20 },
    { id: 'sum', type: 'Metric', label: '合计', bind: '/computed/total', unit: '元' },
    { id: 'go', type: 'ActionBar', action: 'submit', label: '确认', fields: ['room'] },
  ],
  data: { room: 420 },
  computed: {
    total: { fn: 'add', args: [980, { fn: 'mul', args: [2, { ref: '/data/room' }] }] },
  },
});

test('golden vector evaluates 420->500 => 1820->1980, auto-fixes /data/total, self-corrects /data/missing and blocks second card', () => {
  const setting = makeGenerativeUiSetting();
  const arbiter = new GenUiTurnArbiter({
    conversationId: 'conv-1', branchNodeId: 'node-1', triggeringUserMessageId: 'u-1',
  });

  // 1. /data/missing fails, releases reservation, emits 2520ce0a diagnostic detail
  const brokenMissing = JSON.parse(GOLDEN_HOTEL_TOOL_JSON) as Record<string, unknown>;
  (brokenMissing['nodes'] as Array<Record<string, unknown>>)[2]['bind'] = '/data/missing';
  const failRes = executeRenderNativeUiToolCall(
    JSON.stringify(brokenMissing), 'call-bad', 'msg-1', setting, arbiter,
  );
  assert.equal(failRes.ok, false);
  assert.ok(failRes.failureReason !== null);
  assert.match(failRes.failureReason, /missing_bound_reference: nodes\.sum\.bind \("\/data\/missing"\)/);
  assert.equal(arbiter.checkpoint().phase, 'IDLE', 'pre-display failure must release lock');

  // 2. /data/total on read-only Metric auto-fixes to /computed/total on seal
  const autoFixInput = JSON.parse(GOLDEN_HOTEL_TOOL_JSON) as Record<string, unknown>;
  (autoFixInput['nodes'] as Array<Record<string, unknown>>)[2]['bind'] = '/data/total';
  const autoFixedOutcome = fromRenderNativeToolInput(JSON.stringify(autoFixInput), 'native_fix', 'msg-1', 'call-fix');
  assert.equal(autoFixedOutcome.valid, true);
  assert.equal(autoFixedOutcome.snapshot?.nodes['sum']['bind'], '/computed/total');
  assert.ok(autoFixedOutcome.diagnostics.fixCount >= 1);

  // 3. Verbatim golden vector succeeds on same arbiter and computes 1820 -> 1980
  const okRes = executeRenderNativeUiToolCall(
    GOLDEN_HOTEL_TOOL_JSON, 'call-ok', 'msg-1', setting, arbiter,
  );
  assert.equal(okRes.ok, true);
  assert.equal(arbiter.checkpoint().phase, 'SHOWN');
  const rawSurface = readGenUiSurfaceRawFromMetadata(okRes.outputParts[0].metadata);
  assert.ok(rawSurface !== null);
  const snap = parseGenUiSurfaceSnapshot(rawSurface);
  assert.ok(snap !== null);

  const eval1 = evaluateGenUiFormulas(snap.data, snap.computed);
  assert.equal(eval1.values['total'], 1820);
  const eval2 = evaluateGenUiFormulas({ room: 500 }, snap.computed, eval1.values, eval1.errors, new Set(['room']));
  assert.equal(eval2.values['total'], 1980);
  assert.deepEqual(eval2.affectedComputedKeys, ['total']);

  // 4. Second card in same turn returns already_handled
  const secondRes = executeRenderNativeUiToolCall(
    GOLDEN_HOTEL_TOOL_JSON, 'call-second', 'msg-1', setting, arbiter,
  );
  assert.equal(secondRes.ok, false);
  assert.match(secondRes.failureReason ?? '', /already_handled/);
});

test('validator and formula engine enforce ambiguous bare key, editable computed bind, div0, cycles, round half-to-even and safety scanner', () => {
  // Preserve all 16 legacy names and order, then check the additive v2.1 catalog.
  assert.deepEqual(supportedGenUiRenderKeys().slice(0, 16), [
    'Card', 'Stack', 'Grid', 'Text', 'Metric', 'ChartBasic', 'CompareTable', 'Timeline',
    'Picker', 'Checklist', 'Toggle', 'Slider', 'Input', 'Date', 'Tabs', 'ActionBar',
  ]);
  assert.equal(supportedGenUiRenderKeys().length, 23);
  const nativeSchema = JSON.parse(renderNativeUiToolSchemaJson()) as Record<string, unknown>;
  assert.equal(nativeSchema['additionalProperties'], false);
  assert.deepEqual(nativeSchema['required'], ['fallback', 'nodes', 'data']);
  const liveSchema = JSON.parse(renderLiveWidgetToolSchemaJson()) as Record<string, unknown>;
  assert.equal(liveSchema['additionalProperties'], false);
  assert.deepEqual(liveSchema['required'], ['fallback', 'html']);

  // Ambiguous bare key (exists in both data & computed)
  const ambig = fromRenderNativeToolInput(JSON.stringify({
    fallback: '摘要',
    nodes: [
      { id: 'root', type: 'Card', children: ['m'] },
      { id: 'm', type: 'Metric', label: '值', bind: 'total' },
    ],
    data: { total: 10 },
    computed: { total: 20 },
  }), 's1');
  assert.equal(ambig.valid, false);
  assert.ok(ambig.diagnostics.codes.includes('ambiguous_bound_reference'));

  // Editable input bound to /computed/... rejected
  const editComputed = fromRenderNativeToolInput(JSON.stringify({
    fallback: '摘要',
    nodes: [
      { id: 'root', type: 'Card', children: ['sl'] },
      { id: 'sl', type: 'Slider', label: '值', bind: '/computed/total', min: 0, max: 10 },
    ],
    data: {},
    computed: { total: 5 },
  }), 's2');
  assert.equal(editComputed.valid, false);
  assert.ok(editComputed.diagnostics.codes.includes('invalid_bind_path'));

  // Division by zero displays 暂无法计算 and blocks confirmation
  const div0Snap = fromRenderNativeToolInput(JSON.stringify({
    fallback: '摘要',
    nodes: [
      { id: 'root', type: 'Card', children: ['n', 'm', 'go'] },
      { id: 'n', type: 'Slider', label: '除数', bind: '/data/den', min: 0, max: 10, step: 1 },
      { id: 'm', type: 'Metric', label: '结果', bind: '/computed/ratio' },
      { id: 'go', type: 'ActionBar', action: 'submit', label: '确认', fields: ['den'] },
    ],
    data: { den: 0 },
    computed: { ratio: { fn: 'div', args: [100, { ref: '/data/den' }] } },
  }), 's3').snapshot!;
  const div0Eval = evaluateGenUiFormulas(div0Snap.data, div0Snap.computed);
  assert.equal(div0Eval.errors['ratio'], GENUI_FORMULA_ERROR_DISPLAY_TEXT);
  const blocked = buildGenUiEventSubmission(div0Snap, 'submit', '确认', ['den'], div0Snap.data, div0Eval, 'ev-1');
  assert.equal(blocked, null, 'formula error must block submit confirmation');

  // Computed cycle rejected
  const cycleRes = fromRenderNativeToolInput(JSON.stringify({
    fallback: '摘要',
    nodes: [{ id: 'root', type: 'Text', text: 'hi' }],
    data: {},
    computed: {
      a: { ref: '/computed/b' },
      b: { ref: '/computed/a' },
    },
  }), 's4');
  assert.equal(cycleRes.valid, false);
  assert.ok(cycleRes.diagnostics.codes.includes('computed_cycle'));

  // Round half-to-even, eq 1e-9, if short-circuit
  const mathEval = evaluateGenUiFormulas(
    { x: 0 },
    {
      even2: { fn: 'round', args: [2.5] },
      even4: { fn: 'round', args: [3.5] },
      nearEq: { fn: 'eq', args: [0.1 + 0.2, 0.3] },
      safeIf: { fn: 'if', args: [true, 42, { fn: 'div', args: [1, { ref: '/data/x' }] }] },
    },
  );
  assert.equal(mathEval.values['even2'], 2);
  assert.equal(mathEval.values['even4'], 4);
  assert.equal(mathEval.values['nearEq'], true);
  assert.equal(mathEval.values['safeIf'], 42);

  // JSON safety scanner: duplicate key, prototype key, nesting > 24
  assert.equal(checkGenUiJsonSafety('{"a":1,"a":2}'), 'duplicate_json_key');
  assert.equal(checkGenUiJsonSafety('{"__proto__":{}}'), 'forbidden_prototype_key');
  assert.equal(checkGenUiJsonSafety('['.repeat(26) + ']'.repeat(26)), 'json_nesting_exceeded');
});

test('reducer handles atomic bad batch rollback, seq idempotency/gap/conflict, and no-tool genui fence splitting', () => {
  const reducer = new GenUiStreamReducer({ surfaceId: 'fence_1', honorIncomingSeq: true });
  reducer.applyNormalizedLine('{"seq":0,"v":2,"op":"open","mode":"native","fallback":"摘要"}');
  reducer.applyNormalizedLine('{"seq":1,"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"初始"}}]}');
  assert.equal(reducer.currentState().snapshot?.nodes['root']['text'], '初始');

  // Same seq + same payload -> ignored idempotently
  reducer.applyNormalizedLine('{"seq":1,"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"初始"}}]}');
  assert.ok(reducer.currentState().diagnostics.codes.includes('ignored_duplicate_seq'));

  // Bad batch (second op swaps node type) rolls back atomically so first op does NOT leak
  reducer.applyNormalizedLine('{"seq":2,"op":"patch","ops":[{"op":"add","path":"/data/k","value":1},{"op":"replace","path":"/nodes/root","value":{"type":"Card"}}]}');
  assert.equal(reducer.currentState().snapshot?.data['k'], undefined);
  assert.equal(reducer.currentState().nextExpectedSeq, 2);

  // Conflicting payload at same seq -> REBUILD_REQUIRED
  reducer.applyNormalizedLine('{"seq":1,"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"篡改"}}]}');
  assert.equal(reducer.currentState().needsFullRebuild, true);

  // Fence splitting without tools -> [before, Text(fallback, surface), after]
  const md = '先给结论。\n\n```genui\n' +
    '{"v":2,"op":"open","mode":"native","fallback":"结论卡"}\n' +
    '{"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"详情"}}]}\n' +
    '{"op":"seal"}\n```\n补充说明。';
  const split = splitTopLevelGenUiFences(md, 'fence_abcd1234_p1', 'msg-1', true);
  assert.equal(split.length, 3);
  assert.equal(split[0].text, '先给结论。');
  assert.equal(split[1].text, '结论卡');
  assert.ok(split[1].surfaceJson !== null);
  assert.equal(split[2].text, '补充说明。');
});

test('planner gates casual greetings / simple facts to 0 cards and enables autonomous native UI on decision turns', () => {
  const setting = makeGenerativeUiSetting();
  assert.equal(shouldOfferAutonomousNativeUi(setting, [makeUserMessage('你好')]), false);
  assert.equal(shouldOfferAutonomousNativeUi(setting, [makeUserMessage('什么是 HTTP')]), false);
  assert.equal(shouldOfferAutonomousNativeUi(setting, [makeUserMessage('帮我做预算对比，只用文字')]), false);
  assert.equal(shouldOfferAutonomousNativeUi(setting, [makeUserMessage('帮我比较三套东京五日游预算方案并可调节酒店每晚价格')]), true);
  assert.equal(classifyGenUiVisualRoute('帮我做一个5页PPT介绍产品'), 'SLIDES');

  const prompt = buildGenUiPlannerPrompt({
    setting,
    messages: [makeUserMessage('帮我比较三套东京五日游预算方案并可调节酒店每晚价格')],
    hasNativeUiTool: true,
    hasLiveWidgetTool: false,
  });
  assert.match(prompt, /render_native_ui/);
  assert.doesNotMatch(prompt, /render_live_widget/);
});

test('direct binding covers Harmony todo_list, search_web, calendar_events_list and weather_read', () => {
  // todo_list
  const todoSnap = bindDirectGenUiToolResult(
    'todo_list', 'harmony',
    JSON.stringify({ ok: true, todos: [{ id: 't1', title: '买机票', completed: true }, { id: 't2', title: '订酒店', completed: false }] }),
    '帮我整理今天的待办清单', 'bind_t', 'm1', 'c1',
  );
  assert.ok(todoSnap !== null);
  assert.deepEqual(todoSnap.data['checkedTodos'], ['t1']);
  assert.equal(evaluateGenUiFormulas(todoSnap.data, todoSnap.computed).values['checkedCount'], 1);

  // search_web (Harmony items projection)
  const rawSearch = JSON.stringify({
    query: '对比两款耳机',
    items: [
      { title: 'A评测', url: 'https://a.example.com/1', text: '音质好' },
      { title: 'B评测', url: 'https://b.example.com/2', text: '续航强' },
    ],
  });
  assert.ok(projectHarmonySearchOutput(rawSearch) !== null);
  const searchSnap = bindDirectGenUiToolResult('search_web', 'harmony', rawSearch, '对比一下哪款耳机好', 'bind_s', 'm1', 'c2');
  assert.ok(searchSnap !== null);
  const noCueSearch = bindDirectGenUiToolResult('search_web', 'harmony', rawSearch, '随便看看', 'bind_s2', 'm1', 'c3');
  assert.equal(noCueSearch, null);

  // calendar_events_list (preserves event_id and timezone)
  const calSnap = bindDirectGenUiToolResult(
    'calendar_events_list', 'harmony',
    JSON.stringify({
      ok: true,
      events: [{
        event_id: 'ev-99', title: '架构评审', start_at: '2026-12-16T10:00:00+08:00',
        end_at: '2026-12-16T11:00:00+08:00', all_day: false, calendar_title: '工作', timezone: 'Asia/Shanghai',
      }],
    }),
    '帮我看看明天日程安排', 'bind_c', 'm1', 'c4',
  );
  assert.ok(calSnap !== null);
  const evList = calSnap.data['events'] as Array<Record<string, unknown>>;
  assert.equal(evList[0]['event_id'], 'ev-99');
  assert.equal(evList[0]['timezone'], 'Asia/Shanghai');

  // weather_read (location, observed_at, forecast >= 2 days, attribution)
  const weatherSnap = bindDirectGenUiToolResult(
    'weather_read', 'harmony',
    JSON.stringify({
      ok: true, location: '北京', temperature_celsius: 8, condition: '晴',
      observed_at: '2026-12-15T09:00:00+08:00',
      forecast: [
        { date: '2026-12-15', condition: '晴', high_celsius: 10, low_celsius: -1, precipitation_chance_percent: 10 },
        { date: '2026-12-16', condition: '多云', high_celsius: 9, low_celsius: 0, precipitation_chance_percent: 35 },
      ],
      attribution: { service: 'Open-Meteo', legal_text: 'CC BY 4.0' },
    }),
    '帮我比较北京未来两天天气', 'bind_w', 'm1', 'c5',
  );
  assert.ok(weatherSnap !== null);
  assert.equal(weatherSnap.nodes['rainBar']['type'], 'ChartBasic');
});

test('tool_loop adjudicates todo_list + render_native_ui + render_live_widget in same batch (direct binding wins, media preserved) and supports same-turn self-correction', async () => {
  const setting = makeGenerativeUiSetting();

  // Case A: todo_list + render_native_ui + render_live_widget in one batch -> only todo_list direct binding wins
  const todoTool = makeAgentTool({
    name: 'todo_list',
    description: 'list todos',
    parameters: () => makeInputSchemaObj({}),
    needsApproval: false,
    allowsAutoApproval: true,
    execute: async (): Promise<UIMessagePart[]> => [
      { type: 'text', text: JSON.stringify({ ok: true, todos: [{ id: 't1', title: '发版', completed: false }] }), metadata: null },
      { type: 'image', url: 'https://example.com/thumb.png', metadata: null },
    ],
  });
  const nativeTool = createRenderNativeUiToolDeclaration();

  let stepA = 0;
  const storeA = createMemoryConversationStore();
  const convA = makeConversation('conv-a', [toMessageNode(makeUserMessage('帮我整理今天的待办清单'))]);
  const outA = await runAgenticToolLoop(
    convA,
    {
      assistant: makeAssistant(),
      inputTransformers: [],
      outputTransformers: [],
      store: storeA,
      provider: {
        async streamText(_msgs, onChunk) {
          stepA++;
          if (stepA === 1) {
            onChunk({
              choices: [{
                index: 0, finishReason: 'tool_calls', message: null,
                delta: makeUIMessage('assistant', [
                  { type: 'tool', toolCallId: 'c-todo', toolName: 'todo_list', input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null },
                  { type: 'tool', toolCallId: 'c-native', toolName: RENDER_NATIVE_UI_TOOL_NAME, input: GOLDEN_HOTEL_TOOL_JSON, output: [], approvalState: { type: 'auto' }, metadata: null },
                  { type: 'tool', toolCallId: 'c-live', toolName: 'render_live_widget', input: '{"fallback":"x","html":"<div>1</div>"}', output: [], approvalState: { type: 'auto' }, metadata: null },
                ]),
              }],
              usage: null,
            });
          } else {
            onChunk({
              choices: [{
                index: 0, finishReason: 'stop', message: null,
                delta: makeUIMessage('assistant', [{ type: 'text', text: '已整理好待办清单。', metadata: null }]),
              }],
              usage: null,
            });
          }
        },
      },
    },
    {
      tools: [todoTool, nativeTool],
      makeProviderForStep: () => ({
        async streamText(_msgs, onChunk) {
          stepA++;
          if (stepA === 1) {
            onChunk({
              choices: [{
                index: 0, finishReason: 'tool_calls', message: null,
                delta: makeUIMessage('assistant', [
                  { type: 'tool', toolCallId: 'c-todo', toolName: 'todo_list', input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null },
                  { type: 'tool', toolCallId: 'c-native', toolName: RENDER_NATIVE_UI_TOOL_NAME, input: GOLDEN_HOTEL_TOOL_JSON, output: [], approvalState: { type: 'auto' }, metadata: null },
                ]),
              }],
              usage: null,
            });
          } else {
            onChunk({
              choices: [{
                index: 0, finishReason: 'stop', message: null,
                delta: makeUIMessage('assistant', [{ type: 'text', text: '已整理好待办清单。', metadata: null }]),
              }],
              usage: null,
            });
          }
        },
      }),
      genUiTurn: {
        setting,
        platform: 'harmony',
        owner: { conversationId: 'conv-a', branchNodeId: 'n1', triggeringUserMessageId: 'u1' },
      },
    },
  );
  const assistantA = outA.messageNodes[outA.messageNodes.length - 1].messages[0];
  const todoPart = assistantA.parts.find((p) => p.type === 'tool' && p.toolCallId === 'c-todo');
  const nativePart = assistantA.parts.find((p) => p.type === 'tool' && p.toolCallId === 'c-native');
  assert.ok(todoPart && todoPart.type === 'tool');
  assert.ok(readGenUiSurfaceRawFromMetadata(todoPart.output[0].metadata) !== null, 'direct binding must win');
  assert.equal(todoPart.output.some((p) => p.type === 'image'), true, 'media parts must not be lost');
  assert.ok(nativePart && nativePart.type === 'tool');
  assert.match((nativePart.output[0] as { text: string }).text, /already_handled/);

  // Grouping lifts surface from tool output so tool hiding/collapsing never swallows card
  const blocksA = groupMessageParts(assistantA.parts);
  const liftedSurfaces = blocksA.filter(
    (b) => b.kind === 'content' && b.part.type === 'text' && readGenUiSurfaceRawFromMetadata(b.part.metadata) !== null,
  );
  assert.equal(liftedSurfaces.length, 1);

  // Case B: Same-turn self-correction (2520ce0a) inside tool_loop
  let stepB = 0;
  const brokenJson = JSON.stringify({
    fallback: '预算合计',
    nodes: [
      { id: 'root', type: 'Card', children: ['room', 'sum'] },
      { id: 'room', type: 'Slider', label: '每晚', bind: '/data/room', min: 200, max: 600, step: 20 },
      { id: 'sum', type: 'Metric', label: '合计', bind: '/data/missing' },
    ],
    data: { room: 400 },
    computed: { total: { ref: '/data/room' } },
  });
  const convB = makeConversation('conv-b', [toMessageNode(makeUserMessage('帮我做个可调预算的住宿对比方案'))]);
  const outB = await runAgenticToolLoop(
    convB,
    {
      assistant: makeAssistant(),
      inputTransformers: [],
      outputTransformers: [],
      store: createMemoryConversationStore(),
      provider: { async streamText() {} },
    },
    {
      tools: [nativeTool],
      makeProviderForStep: () => ({
        async streamText(_msgs, onChunk) {
          stepB++;
          if (stepB === 1) {
            onChunk({
              choices: [{
                index: 0, finishReason: 'tool_calls', message: null,
                delta: makeUIMessage('assistant', [
                  { type: 'tool', toolCallId: 'c-try1', toolName: RENDER_NATIVE_UI_TOOL_NAME, input: brokenJson, output: [], approvalState: { type: 'auto' }, metadata: null },
                ]),
              }],
              usage: null,
            });
          } else if (stepB === 2) {
            onChunk({
              choices: [{
                index: 0, finishReason: 'tool_calls', message: null,
                delta: makeUIMessage('assistant', [
                  { type: 'tool', toolCallId: 'c-try2', toolName: RENDER_NATIVE_UI_TOOL_NAME, input: GOLDEN_HOTEL_TOOL_JSON, output: [], approvalState: { type: 'auto' }, metadata: null },
                ]),
              }],
              usage: null,
            });
          } else {
            onChunk({
              choices: [{
                index: 0, finishReason: 'stop', message: null,
                delta: makeUIMessage('assistant', [{ type: 'text', text: '已生成预算调节卡。', metadata: null }]),
              }],
              usage: null,
            });
          }
        },
      }),
      genUiTurn: {
        setting,
        platform: 'harmony',
        owner: { conversationId: 'conv-b', branchNodeId: 'n2', triggeringUserMessageId: 'u2' },
      },
    },
  );
  const assistantB = outB.messageNodes[outB.messageNodes.length - 1].messages[0];
  const try1 = assistantB.parts.find((p) => p.type === 'tool' && p.toolCallId === 'c-try1');
  const try2 = assistantB.parts.find((p) => p.type === 'tool' && p.toolCallId === 'c-try2');
  assert.ok(try1 && try1.type === 'tool');
  assert.equal(readGenUiSurfaceRawFromMetadata(try1.output[0].metadata), null);
  assert.match((try1.output[0] as { text: string }).text, /missing_bound_reference/);
  assert.ok(try2 && try2.type === 'tool');
  assert.ok(readGenUiSurfaceRawFromMetadata(try2.output[0].metadata) !== null);
});

test('zero-DDL serialization, string/object dual-read, search indexing exclusion, and branch-scoped receipt matching', () => {
  const snap = fromRenderNativeToolInput(GOLDEN_HOTEL_TOOL_JSON, 'native_s1', 'msg-src', 'call-1').snapshot!;
  const snapJson = serializeGenUiSurfaceSnapshot(snap);

  // Dual-read string and object forms
  assert.equal(validatePersistedGenUiSurface(readGenUiSurfaceRawFromMetadata({ [GENUI_SURFACE_METADATA_KEY]: snapJson })!).valid, true);
  const asObj = JSON.parse(snapJson) as Record<string, unknown>;
  assert.equal(validatePersistedGenUiSurface(readGenUiSurfaceRawFromMetadata({ [GENUI_SURFACE_METADATA_KEY]: asObj as never })!).valid, true);

  // Persistence roundtrip + search indexing skips render tool input while preserving fallback
  const msgWithTool = makeUIMessage('assistant', [
    {
      type: 'tool',
      toolCallId: 'call-1',
      toolName: RENDER_NATIVE_UI_TOOL_NAME,
      input: '{"secret_input_token_xyz":1,"fallback":"两晚住宿加交通餐饮共 1820 元"}',
      output: [{ type: 'text', text: snap.fallback, metadata: { [GENUI_SURFACE_METADATA_KEY]: snapJson } }],
      approvalState: { type: 'auto' },
      metadata: null,
    },
  ], { id: 'msg-src' });
  const serialized = serializeMessageList([msgWithTool]);
  const roundtripped = parseMessageList(serialized);
  const rtTool = roundtripped[0].parts[0];
  assert.equal(rtTool.type, 'tool');
  assert.ok(rtTool.type === 'tool' && readGenUiSurfaceRawFromMetadata(rtTool.output[0].metadata) === snapJson);
  const indexed = messageNodeRowPlainText(serialized);
  assert.equal(indexed.includes('secret_input_token_xyz'), false);
  assert.equal(indexed.includes('两晚住宿加交通餐饮共 1820 元'), true);

  // Receipt matching: only matches user messages strictly after sourceMessageId on current branch
  const evalRes = evaluateGenUiFormulas({ room: 500 }, snap.computed);
  const submission = buildGenUiEventSubmission(snap, 'submit', '确认', ['room'], { room: 500 }, evalRes, 'ev-100')!;
  const receiptUserMsg = makeUIMessage('user', [
    { type: 'text', text: submission.summaryText, metadata: { [GENUI_EVENT_METADATA_KEY]: submission.receiptJson } },
  ], { id: 'msg-user-after' });
  assert.equal(readGenUiEventFromMetadata(receiptUserMsg.parts[0].metadata)?.eventId, 'ev-100');

  const earlierReceiptMsg = makeUIMessage('user', [
    { type: 'text', text: submission.summaryText, metadata: { [GENUI_EVENT_METADATA_KEY]: submission.receiptJson } },
  ], { id: 'msg-user-before' });

  const branch: UIMessage[] = [earlierReceiptMsg, msgWithTool, receiptUserMsg];
  assert.equal(canSubmitGenUiReceipt([earlierReceiptMsg, msgWithTool], submission.receipt), true);
  assert.equal(canSubmitGenUiReceipt([receiptUserMsg], submission.receipt), false);
  assert.equal(canSubmitGenUiReceipt([msgWithTool], { ...submission.receipt, revision: 2 }), false);
  assert.equal(canSubmitGenUiReceipt([msgWithTool], { ...submission.receipt, action: 'ask' }), false);
  assert.equal(canSubmitGenUiReceipt(branch, { ...submission.receipt, eventId: 'retry' }), false);
  const matched = findMatchingGenUiReceipts(branch, 'msg-src', 'native_s1', 1);
  assert.equal(matched.length, 1);
  assert.equal(matched[0].values['room'], 500);
  assert.equal(matched[0].derived['total'], 1980);
});

test('the normal no-tool turn advertises and persists a native fence only for an eligible model and prompt', async () => {
  const fence = [
    '前文', '', '```genui', '{"v":2,"op":"open","mode":"native","fallback":"摘要"}',
    '{"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Text","text":"详情"}}]}',
    '{"op":"seal"}', '```', '', '后文',
  ].join('\n');
  for (const [supportsTools, prompt, expected] of [
    [false, '帮我做个可调预算的住宿对比方案', true],
    [true, '帮我做个可调预算的住宿对比方案', false],
    [false, '你好', false],
  ] as const) {
    let previewed = false;
    let advertised = false;
    const conversation = makeConversation('fence-conv', [toMessageNode(makeUserMessage(prompt))]);
    const result = await runAgenticToolLoop(conversation, {
      onUpdate: messages => {
        if (messages.at(-1)?.parts.some(p => p.type === 'text' && p.metadata?.['amber.genui.open'] === true)) {
          previewed = true;
        }
      },
      assistant: makeAssistant(), inputTransformers: [], outputTransformers: [],
      store: createMemoryConversationStore(),
      provider: { async streamText() {} },
    }, {
      tools: [],
      makeProviderForStep: () => ({
        async streamText(messages, onChunk) {
          advertised = messages.some((m) => m.role === 'system' && m.parts.some((p) =>
            p.type === 'text' && p.text.includes('`genui` JSONL')));
          onChunk({
            choices: [{
              index: 0, finishReason: 'stop', message: null,
              delta: makeUIMessage('assistant', [{ type: 'text', text: fence, metadata: null }]),
            }], usage: null,
          });
        },
      }),
      genUiTurn: {
        setting: makeGenerativeUiSetting(), platform: 'harmony', modelSupportsTools: supportsTools,
        allowsNativeFence: !supportsTools,
        owner: { conversationId: conversation.id, branchNodeId: 'n', triggeringUserMessageId: 'u' },
      },
    });
    const assistant = result.messageNodes.at(-1)!.messages[0];
    assert.equal(advertised, expected);
    assert.equal(previewed, expected);
    assert.ok(assistant.parts.every(p => p.type !== 'text' || p.metadata?.['amber.genui.open'] === undefined));
    assert.equal(assistant.parts.some((p) => p.type === 'text' &&
      readGenUiSurfaceRawFromMetadata(p.metadata) !== null), expected);
    assert.equal(assistant.parts.some((p) => p.type === 'text' && p.text.includes('后文')), true);
    assert.equal(assistant.parts.some((p) => p.type === 'text' && p.text.includes('"op":"patch"')), false);
  }
});
