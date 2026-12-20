import test from 'node:test';
import assert from 'node:assert/strict';
import { statSync } from 'node:fs';
import {
  GENUI_ALLOWED_FORMULA_FUNCTIONS, GENUI_ICONS, GENUI_DEFAULT_MAX_LIVE_CHARS,
  collectVisibleGenUiBindings, evaluateGenUiFormulas, genUiCondition, parseGenUiSurfaceSnapshot,
  readGenUiSurfaceRawFromMetadata, serializeGenUiSurfaceSnapshot, supportedGenUiRenderKeys,
} from '../main/ets/chat/genui_contract.ts';
import { fromRenderNativeToolInput, GenUiStreamReducer, validatePersistedGenUiSurface } from '../main/ets/chat/genui_reducer.ts';
import { GenUiPreview } from '../main/ets/chat/genui_preview.ts';
import { makeUIMessage, makeUserMessage } from '../main/ets/chat/message.ts';
import { supportsInlineStreamingPreview } from '../main/ets/chat/genui_fence.ts';
import { buildGenUiPlannerPrompt, makeGenerativeUiSetting } from '../main/ets/chat/genui_planner.ts';
import { defaultGenUiLiveThemeTokens, prepareGenUiLiveInlineDocument } from '../main/ets/chat/genui_live.ts';
import type { JsonObject } from '../main/ets/chat/json.ts';

const card = (computed: JsonObject, data: JsonObject, nodes: JsonObject[] = [
  { id: 'root', type: 'Text', text: 'ok' },
]) => fromRenderNativeToolInput(JSON.stringify({ fallback: 'ok', nodes, computed, data }), 's');

test('expression precedence, comparisons, aggregates, short-circuit, incremental deps and invalid keys', () => {
  assert.equal(GENUI_ALLOWED_FORMULA_FUNCTIONS.size, 22);
  const input = card({
    priceAfter: '/data/price * /data/qty * (1 - /data/discount)',
    ratio: 'round(percent(done, total), 1)', zero: 'percent(done, 0)',
    visible: "plan == 'pro' && qty >= 2", negative: '-qty / 2 + 1',
    compare: 'qty > 1 && qty < 8 && qty <= 2 && qty != 0',
    chained: 'clamp(priceAfter, 2, 10)', inv: '!visible || false',
    aggregate: 'sum(series) + avg(series)', multi: 'avg(2,4) + sum(4, 3)',
    bad: 'unknown(x)', evil: 'constructor()', ambiguous: 'done', done: 3,
  }, { price: 10, qty: 2, discount: 0.25, done: 1, total: 3, plan: 'pro', series: [1, 3] });
  assert.ok(input.snapshot);
  const { data, computed } = input.snapshot;
  const result = evaluateGenUiFormulas(data, computed);
  assert.deepEqual(result.errors, { bad: '暂无法计算', evil: '暂无法计算', ambiguous: '暂无法计算', ratio: '暂无法计算', zero: '暂无法计算' });
  assert.deepEqual(result.values, { priceAfter: 15, visible: true, negative: 0, compare: true, chained: 10,
    inv: false, aggregate: 6, multi: 10, done: 3 });
  const next = evaluateGenUiFormulas({ ...data, price: 2 }, computed, result.values, result.errors, new Set(['price']));
  assert.deepEqual(next.affectedComputedKeys, ['priceAfter', 'chained']);
  assert.equal(next.values.chained, 3);
  const valid = card({ diff: '/data/total-/data/done', ratio: 'round(percent(done, total), 1)', zero: 'percent(done, 0)' }, { done: 1, total: 3 }).snapshot!;
  assert.deepEqual(evaluateGenUiFormulas(valid.data, valid.computed).values, { diff: 2, ratio: 33.3, zero: 0 });
  assert.deepEqual(validatePersistedGenUiSurface(serializeGenUiSurfaceSnapshot(input.snapshot)).snapshot, input.snapshot);
});

test('styles and malformed leaves default locally, conditions filter receipts and legacy literals survive hydration', () => {
  assert.deepEqual(supportedGenUiRenderKeys().slice(16), ['Callout', 'BadgeRow', 'Progress', 'Accordion',
    'FilterChips', 'Stepper', 'MediaImage']);
  assert.equal(GENUI_ICONS.length, 20);
  const result = card({ cost: 'qty * 4' }, { qty: 1, option: 'a', points: [{ value: 2 }] }, [
    { id: 'root', type: 'Card', tone: '#fff', children: ['note', 'bad', 'filter', 'chart', 'more'] },
    { id: 'bad', type: 'Stepper', min: 0, max: 1 },
    { id: 'note', type: 'Callout', text: 'ok', icon: 'external', visibleWhen: '?.' },
    { id: 'filter', type: 'FilterChips', bind: '/data/option', options: [{ id: 'a', label: 'A' }],
      visibleWhen: 'qty >= 2', disabledWhen: { fn: 'gt', args: [{ ref: '/computed/cost' }, 10] } },
    { id: 'chart', type: 'ChartBasic', bind: '/data/points', kind: 'pie' },
    { id: 'more', type: 'Accordion', title: '详情', children: ['progress', 'badges', 'pic'] },
    { id: 'progress', type: 'Progress', bind: '/computed/cost' },
    { id: 'badges', type: 'BadgeRow', items: [{ label: 'OK', icon: 'check' }] },
    { id: 'pic', type: 'MediaImage', mediaRef: 'file:///no', caption: '说明' },
  ]);
  const s = result.snapshot!;
  assert.equal(s.nodes.root.tone, 'neutral');
  assert.equal(s.nodes.bad, undefined);
  assert.equal(s.nodes.chart.kind, 'bar');
  assert.equal(s.nodes.note.icon, undefined);
  assert.equal(s.nodes.pic.type, 'Text');
  assert.equal(s.nodes.progress.max, 100);
  assert.ok(result.diagnostics.codes.includes('defaulted_visibleWhen'));
  assert.equal(collectVisibleGenUiBindings(s).visibleInputDataKeys.has('option'), false);
  assert.equal(collectVisibleGenUiBindings(s, { ...s.data, qty: 2 }).visibleInputDataKeys.has('option'), true);
  assert.ok(genUiCondition(s.nodes.filter.disabledWhen, s.data, { cost: 12 }, {}, false));
  const legacy = serializeGenUiSurfaceSnapshot({ ...s, computed: { cost: 'fixed text' } });
  assert.equal(validatePersistedGenUiSurface(legacy).snapshot?.computed.cost, 'fixed text');
});

test('JSONL OPEN ignores pending children without dropping their references, and emits no wire prose', () => {
  assert.ok(supportsInlineStreamingPreview('genui'));
  const reducer = new GenUiStreamReducer({ surfaceId: 's' });
  const prefix = '{"op":"open","mode":"native","v":2,"fallback":"x"}\n' +
    '{"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Card","children":["a","b"]}},' +
    '{"op":"add","path":"/nodes/a","value":{"type":"Text","text":"A"}}]}\n';
  assert.deepEqual(reducer.feedChunk(prefix).snapshot?.nodes.root.children, ['a']);
  assert.deepEqual(reducer.currentState().diagnostics.codes, []);
  assert.deepEqual(reducer.feedChunk('{"op":"patch","ops":[{"op":"add","path":"/nodes/b","value":{"type":"Text","text":"B"}}]}\n' +
    '{"op":"seal"}\n').snapshot?.nodes.root.children, ['a', 'b']);
  const message = makeUIMessage('assistant', [{ type: 'text', text: '前文\n~~~genui\n' + prefix, metadata: null }]);
  const projected = new GenUiPreview().project([message], true, false)[0];
  assert.equal(projected.parts.length, 2);
  assert.equal(projected.parts[1].metadata?.['amber.genui.open'], true);
  assert.equal(message.parts.length, 1);
  assert.equal(new GenUiPreview().project([message], false, true)[0], message);
});

test('tool argument snapshots render complete nodes while leaving unfinished input and the persisted output alone', () => {
  const tool = makeUIMessage('assistant', [{ type: 'tool', toolCallId: 'one', toolName: 'render_native_ui',
    input: '{"nodes":[{"id":"root","type":"Card","children":["a","b"]},{"id":"a","type":"Text","text":"A]"}' +
      ',{"id":"b","text":"unfinished', output: [], approvalState: { type: 'auto' }, metadata: null }]);
  const projected = new GenUiPreview().project([tool], false, true)[0].parts[0];
  assert.ok(projected.type === 'tool');
  const raw = readGenUiSurfaceRawFromMetadata(projected.output[0].metadata);
  assert.ok(raw);
  assert.deepEqual(parseGenUiSurfaceSnapshot(raw)?.nodes.root.children, ['a']);
  assert.ok(tool.parts[0].type === 'tool' && !tool.parts[0].output.length);
});

test('planner, CSS order, local runtime, display mode and budget', () => {
  const prompt = buildGenUiPlannerPrompt({ setting: makeGenerativeUiSetting(), messages: [makeUserMessage('画一个雷达图')],
    hasNativeUiTool: true, hasLiveWidgetTool: true, media: { references: () => ['media123'] } });
  for (const key of ['FilterChips', 'vchart', 'media123', 'visibleWhen', '.a-fullscreen-only']) assert.ok(prompt.includes(key));
  assert.equal(GENUI_DEFAULT_MAX_LIVE_CHARS, 28000);
  assert.ok(statSync('../entry/src/main/resources/rawfile/genui/vchart.min.js').size > 1000000);
  const doc = prepareGenUiLiveInlineDocument({ rawHtml: '<style>.item{}</style>' + 'a'.repeat(27000),
    runtimes: ['vchart'], theme: defaultGenUiLiveThemeTokens(true), displayMode: 'fullscreen',
    nonce: 'n123', documentId: 'abc', channelToken: 'channel' }).prepared!;
  assert.ok(doc.html.indexOf('amber-live-host-theme') < doc.html.indexOf('amber-live-kit'));
  assert.ok(doc.html.indexOf('amber-live-kit') < doc.html.indexOf('.item'));
  assert.ok(doc.html.includes('data-amber-display-mode="fullscreen"'));
  assert.ok(doc.html.includes('/runtime/vchart.min.js'));
  assert.ok(doc.contentSecurityPolicy.includes("img-src data: https://amberagent.local/media/;"));
  assert.ok(doc.contentSecurityPolicy.includes("connect-src 'none'"));
});

test('invalid layout hints and malformed siblings preserve a useful card and emit diagnostics', () => {
  const result = fromRenderNativeToolInput(JSON.stringify({
    fallback: 'x', initialHeight: 'big', aspectRatio: 9, data: {},
    nodes: [{ id: 'root', type: 'Grid', columns: 9, children: ['a', 'empty'] }, false,
      { id: 'a', type: 'Text', text: 'ok', variant: 'x', emphasis: 'x' },
      { id: 'empty', type: 'Stack', children: ['broken'] },
      { id: 'broken', type: 'Picker', bind: '/data/key' }],
  }), 's');
  assert.ok(result.snapshot);
  assert.deepEqual(result.snapshot.nodes.root.children, ['a']);
  assert.equal(result.snapshot.nodes.root.columns, 3);
  assert.equal(result.snapshot.initialHeight, null);
  assert.equal(result.snapshot.aspectRatio, null);
  for (const code of ['defaulted_initialHeight', 'defaulted_aspectRatio', 'clamped_grid_columns',
    'defaulted_variant', 'defaulted_emphasis', 'pruned_invalid_node']) assert.ok(result.diagnostics.codes.includes(code));
  const invalid = card({}, {}, [{ id: 'root', type: 'Card', children: ['a'] }, { id: 'a', type: 'Grid', children: ['missing'] }]);
  assert.equal(invalid.degradedToFallback, true);
});
