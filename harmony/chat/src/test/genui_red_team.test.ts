import test from 'node:test';
import assert from 'node:assert/strict';
import { allowedGenUiRuntime, genUiMediaRequestKey, defaultGenUiLiveThemeTokens,
  prepareGenUiLiveInlineDocument } from '../main/ets/chat/genui_live.ts';
import { GenUiMcpAppsBridge, GENUI_MCP_PROTOCOL_VERSION } from '../main/ets/chat/genui_mcp_apps.ts';
import { fromRenderNativeToolInput, fromRenderLiveToolInput } from '../main/ets/chat/genui_reducer.ts';
import { validateGenUiFormula } from '../main/ets/chat/genui_contract.ts';
import type { JsonValue } from '../main/ets/chat/json.ts';

const prepare = (rawHtml: string, runtimes: string[] = []) => prepareGenUiLiveInlineDocument({
  rawHtml, runtimes, theme: defaultGenUiLiveThemeTokens(false),
  channelToken: 'test-channel', nonce: 'test-nonce', documentId: 'doc',
});
const deny = (cases: string[]) => {
  for (const raw of cases) assert.equal(prepare(raw).valid, false, raw);
};

test('1 external resources across protocols', () => {
  for (const scheme of ['https', 'http', 'ws', 'wss']) {
    const url = scheme + '://example.invalid/a';
    deny(['<script src="' + url + '"></script>', '<link rel="stylesheet" href="' + url + '">',
      '<img src="' + url + '">']);
  }
});

test('2 script network APIs', () => {
  deny(['fetch("/")', 'new XMLHttpRequest()', 'new WebSocket("/")', 'navigator.sendBeacon("/")']
    .map(code => '<script>' + code + '</script>'));
});

test('3 embed and base', () => {
  deny(['iframe', 'object', 'embed', 'base'].map(tag => '<' + tag + ' src="/">'));
});

test('4 inline events and script URLs', () => {
  deny(['<img onerror="x()">', '<div onclick=x()>', '<body onload="x()">', '<a href="javascript:x()">']);
});

test('5 external CSS', () => {
  deny(['<style>div{background:url(https://example.invalid/x)}</style>', '<style>@import "//example.invalid";</style>']);
});

test('6 dangerous object keys and duplicates, including encoded keys', () => {
  for (const key of ['__proto__', 'constructor', 'prototype', 'constr\\u0075ctor']) {
    const raw = '{"fallback":"ok","nodes":[{"id":"root","type":"Text","text":"ok"}],"data":{"' + key + '":1}}';
    assert.deepEqual(fromRenderNativeToolInput(raw, 's').diagnostics.codes, ['forbidden_prototype_key']);
  }
  assert.deepEqual(fromRenderLiveToolInput('{"html":"a","html":"b","fallback":"x"}', 's').diagnostics.codes,
    ['duplicate_json_key']);
});

test('7 byte, op, depth and graph limits', () => {
  assert.equal(prepare('测'.repeat(22000)).valid, false);
  assert.equal(fromRenderLiveToolInput(JSON.stringify({ html: '测'.repeat(22000), fallback: 'x' }), 's').valid, false);
  let expr: JsonValue = true;
  for (let i = 0; i < 6; i++) expr = { fn: 'not', args: [expr] };
  assert.equal(validateGenUiFormula(expr), 'formula_depth_exceeded');
  assert.equal(validateGenUiFormula({ fn: 'sum', args: Array(32).fill(1) }), 'formula_ops_exceeded');
  const cycle = fromRenderNativeToolInput(JSON.stringify({ fallback: 'x', data: {},
    nodes: [{ id: 'root', type: 'Text', text: 'x' }], computed: { a: 'b', b: 'a' } }), 's');
  assert.deepEqual(cycle.diagnostics.codes, ['computed_cycle']);
});

test('8 media requires registered exact token, local GET subresource and no redirect', () => {
  const prefix = 'https://amberagent.local/media/';
  const token = 'a'.repeat(32);
  const resolve = (url: string, method = 'GET', main = false, redirect = false) =>
    genUiMediaRequestKey(method, url, main, redirect, key => key === token);
  assert.equal(resolve(prefix + token), token);
  for (const path of ['fake', 'b'.repeat(32), '../../etc/passwd', token + '?a=1', token + '#x',
    token + '/', '%2e%2e/' + token, token + '%2f']) assert.equal(resolve(prefix + path), null);
  assert.equal(resolve('https://example.invalid/media/' + token), null);
  assert.equal(resolve(prefix + token, 'POST'), null);
  assert.equal(resolve(prefix + token, 'GET', true), null);
  assert.equal(resolve(prefix + token, 'GET', false, true), null);
});

test('9 runtime requests require a declared asset at its exact canonical URL', () => {
  const base = 'https://amberagent.local/runtime/';
  assert.equal(allowedGenUiRuntime(base + 'evil.js', ['vchart']), null);
  assert.equal(allowedGenUiRuntime(base + 'vchart.min.js', []), null);
  assert.equal(allowedGenUiRuntime(base + 'vchart.min.js?q', ['vchart']), null);
  assert.equal(allowedGenUiRuntime(base + 'vchart.min.js', ['vchart']), 'vchart');
  deny(['<script src="' + base + 'vchart.min.js"></script>', '<script src="/runtime/evil.js"></script>']);
  assert.equal(prepare('<div>test</div>', ['evil']).valid, false);
});

test('10 bridge rejects spoofed channel, duplicate envelopes, oversized context and unknown RPCs', () => {
  const bridge = new GenUiMcpAppsBridge({ theme: 'light', styles: {}, viewportWidth: 360,
    safeAreaTop: 0, safeAreaBottom: 0, displayMode: 'inline', platform: 'harmony', surfaceId: 's', revision: 1 });
  const generation = bridge.beginGeneration('real');
  const call = (method: string, id: number, params: JsonValue = {}) =>
    bridge.handleInboundMessage({ jsonrpc: '2.0', id, method, params }, generation);
  assert.match(bridge.handleProxyEnvelope('fake', '{}', generation)!, /-32001/);
  assert.match(bridge.handleProxyEnvelope('real', '{"id":1,"id":2}', generation)!, /-32600/);
  assert.ok(call('ui/initialize', 1, { protocolVersion: GENUI_MCP_PROTOCOL_VERSION })?.result);
  bridge.handleInboundMessage({ jsonrpc: '2.0', method: 'ui/notifications/initialized' }, generation);
  assert.match(JSON.stringify(call('ui/update-model-context', 2, { content: { a: '测'.repeat(3000) } })), /-32602/);
  assert.deepEqual(bridge.stagedModelContext, {});
  assert.match(JSON.stringify(call('ui/unknown', 3)), /-32601/);
});
