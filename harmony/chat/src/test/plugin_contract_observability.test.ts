import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { runInNewContext } from 'node:vm';
import type { JsonObject, JsonValue } from '../main/ets/chat/json.ts';
import type { AgentTool } from '../main/ets/chat/tool.ts';
import { makeAgentTool, makeInputSchemaObj } from '../main/ets/chat/tool.ts';
import type { UIMessagePartTool } from '../main/ets/chat/message.ts';
import { makeUserMessage } from '../main/ets/chat/message.ts';
import { makeChatModel, makeProviderSettingOpenAI, makeTextGenerationParams } from '../main/ets/chat/provider_model.ts';
import { buildResponsesRequestBody } from '../main/ets/chat/openai_responses_request.ts';
import { AgentToolDispatcher } from '../main/ets/chat/tool_dispatcher.ts';
import { PermissionDecisionResolver } from '../main/ets/chat/tool_permission.ts';
import {
  decodePlugin, validatePlugin, preparePluginPackage,
} from '../main/ets/chat/plugins/validation.ts';
import {
  pluginSchemaIssues, pluginInputSchemaIssues, pluginSchemaValueIssues,
} from '../main/ets/chat/plugins/json_schema.ts';
import { validatePluginFetchRequest } from '../main/ets/chat/plugins/broker.ts';
import { InMemoryPluginKvStore, PLUGIN_KV_MAX_BYTES } from '../main/ets/chat/plugins/kv_store.ts';
import {
  RuntimeObservabilityStore, RunExecutionObserver,
  OBSERVABILITY_MAX_RECENT_CALLS, OBSERVABILITY_MAX_EVENTS,
  buildHostCatalogSnapshot, buildHostPluginsSnapshot,
} from '../main/ets/chat/plugins/observability.ts';
import {
  createPluginLoopAdapter, pluginSourceFromInput,
} from '../main/ets/chat/plugins/runner.ts';
import { createPluginTools, getPluginSDK } from '../main/ets/chat/plugins/tools.ts';
import type {
  InstalledPlugin, PluginDescriptor, PluginHealth, PluginJsEvent,
  PluginJsHttpFetchRequest, PluginPackage,
} from '../main/ets/chat/plugins/models.ts';
import type { PluginExecutionPort, PluginJsPort, PluginStore } from '../main/ets/chat/plugins/ports.ts';

const hashPort = { sha256: async (bytes: Uint8Array): Promise<string> => createHash('sha256').update(bytes).digest('hex') };
const fileOf = (path: string, text: string) => ({ path, data: Array.from(Buffer.from(text, 'utf8')) });
const resultJson = (part: UIMessagePartTool): JsonObject => JSON.parse((part.output[0] as { text: string }).text) as JsonObject;

describe('§1 Lightweight Dynamic Plugin Contract & OpenAI Responses strict:false', () => {
  it('decodes and validates minimal manifest with contract defaults while keeping legacy manifests intact', async () => {
    const minimalJson = JSON.stringify({
      id: 'quick_sum',
      name: 'Quick Sum',
      tools: [{
        name: 'add',
        script: 'scripts/add.js',
        inputs: { a: 'number', b: 'number' },
      }],
    });
    const manifest = decodePlugin(minimalJson);
    assert.equal(manifest.schema, 'amber.plugin.v1');
    assert.equal(manifest.version, '1.0.0');
    assert.equal(manifest.description, '');
    assert.equal(manifest.backgroundAllowed, false);
    assert.deepEqual(manifest.capabilities, {
      workspaceReadPrefixes: [],
      workspaceWritePrefixes: [],
      networkDomains: [],
      webMountActions: [],
      localRuntimes: [],
    });

    const files = [fileOf('plugin.json', minimalJson), fileOf('scripts/add.js', 'return input.a + input.b;')];
    const validation = validatePlugin(manifest, files, []);
    assert.deepEqual(validation.issues, []);

    const pkg = await preparePluginPackage(files, [], hashPort);
    assert.equal(pkg.manifest.id, 'quick_sum');
    assert.equal(pkg.tools[0]!.toolId, 'plugin__quick_sum__add');
  });

  it('treats empty string optional parameters as absent in pluginSourceFromInput and plugin_import (enable defaults true)', async () => {
    const dirSource = pluginSourceFromInput({ workspace_directory: '/workspace/p1', archive_path: '' });
    assert.deepEqual(dirSource, { kind: 'directory', workspacePath: '/workspace/p1' });

    const archSource = pluginSourceFromInput({ workspace_directory: '', archive_path: '/workspace/p1.amberplugin' });
    assert.deepEqual(archSource, { kind: 'archive', workspacePath: '/workspace/p1.amberplugin' });

    const pkg = await preparePluginPackage([
      fileOf('plugin.json', JSON.stringify({
        id: 'easy_imp',
        name: 'Easy Import',
        tools: [{ name: 'echo', script: 'scripts/echo.js', inputs: { msg: 'string' } }],
      })),
      fileOf('scripts/echo.js', 'return input.msg;'),
    ], [], hashPort);

    const trust = { tier: 'local_unsigned' as const, publisherTrusted: false, keyId: null, fingerprint: null, signature: null };
    const health = (): PluginHealth => ({
      pluginId: 'easy_imp', packageHash: pkg.hash, consecutiveFailures: 0,
      quarantinedAt: null, quarantineReason: null, diagnostics: [],
    });
    let installed: InstalledPlugin[] = [];
    let enableReceived: boolean | null = null;
    const store: PluginStore = {
      listInstalled: async () => installed,
      readPackage: async () => ({ candidate: pkg, trust }),
      prepareImport: async (source, _p, enable) => {
        enableReceived = enable;
        return { source, candidate: pkg, trust, baseHash: null, permissionExpanded: true, permissionDiff: [], enable };
      },
      applyImport: async (preview) => {
        installed = [{
          id: 'easy_imp', currentHash: pkg.hash, package: pkg,
          configuredEnabled: preview.enable, enabled: preview.enable,
          trust, health: health(), errorCode: null, errorMessage: null,
        }];
        return { id: 'easy_imp', hash: pkg.hash, changed: true, enabled: preview.enable, permissionExpanded: true, trust };
      },
      setEnabled: async (id, expectedHash, enabled) => {
        assert.equal(id, 'easy_imp');
        assert.equal(expectedHash, null);
        installed[0]!.enabled = enabled;
        installed[0]!.configuredEnabled = enabled;
      },
      remove: async (id, expectedHash) => {
        assert.equal(id, 'easy_imp');
        assert.equal(expectedHash, null);
        installed = [];
      },
      rollback: async () => { throw new Error('unused'); },
      restore: async () => {},
      exportArchive: async () => new Uint8Array(),
      recordSuccess: async () => health(),
      recordFailure: async () => health(),
      listTrustedKeys: async () => [],
      addTrustedKey: async () => { throw new Error('unused'); },
      removeTrustedKey: async () => {},
    };

    const unusedJs: PluginJsPort = {
      start: async () => { throw new Error('unused'); },
      reply: async () => { throw new Error('unused'); },
      reject: async () => { throw new Error('unused'); },
      cancel: () => {},
      hasSession: () => false,
    };
    const adapter = createPluginLoopAdapter({
      store, installed, js: unusedJs,
      http: { execute: async () => { throw new Error('unused'); } },
      webMount: { withScope: async (_d, op) => op() },
      resolveMcpPrimitive: () => null,
    });

    const parent: UIMessagePartTool = {
      type: 'tool', toolCallId: 'imp-1', toolName: 'plugin_import',
      input: JSON.stringify({ workspace_directory: '/workspace/easy_imp', archive_path: '', expected_candidate_hash: '' }),
      output: [], approvalState: { type: 'auto' }, metadata: null,
    };
    const prepared = await adapter.prepare(parent, []);
    assert.equal(enableReceived, true);

    const tools = createPluginTools({ store, installed, primitives: [] });
    const dispatcher = new AgentToolDispatcher({ resolver: new PermissionDecisionResolver(), hooks: [] });
    const port: PluginExecutionPort = {
      primitive: (name) => tools.find((t) => t.name === name) ?? null,
      capture: () => null,
      decide: (p, def) => dispatcher.resolveDecision(def, p, false, true),
      dispatch: (p, def) => dispatcher.execute(p, def, false, true),
      saveParent: async () => {},
    };
    const done = await adapter.advance(prepared, port);
    assert.equal(resultJson(done)['status'], 'succeeded');
    assert.equal((resultJson(done)['result'] as JsonObject)['enabled'], true);

    // plugin_disable / plugin_enable / plugin_delete work by id without expected_hash
    const disableTool = tools.find((t) => t.name === 'plugin_disable')!;
    const enableTool = tools.find((t) => t.name === 'plugin_enable')!;
    const deleteTool = tools.find((t) => t.name === 'plugin_delete')!;
    const disRes = JSON.parse((await disableTool.execute({ id: 'easy_imp', expected_hash: '' }))[0]!.type === 'text'
      ? ((await disableTool.execute({ id: 'easy_imp', expected_hash: '' }))[0] as { text: string }).text : '{}') as JsonObject;
    assert.equal(disRes['status'], 'succeeded');
    assert.equal(installed[0]!.enabled, false);

    await enableTool.execute({ id: 'easy_imp' });
    assert.equal(installed[0]!.enabled, true);

    await deleteTool.execute({ id: 'easy_imp' });
    assert.equal(installed.length, 0);
  });

  it('emits strict: false for function tools in OpenAI Responses API (standard and SIWC)', () => {
    const model = makeChatModel({ modelId: 'gpt-5', abilities: ['tool'] });
    const toolDef = {
      name: 'plugin__demo__run',
      description: 'Demo tool',
      parameters: {
        type: 'object',
        properties: {
          tags: { type: 'array', items: { type: 'string' }, minItems: 1, maxItems: 5 },
          note: { type: 'string', default: 'hi' },
        },
        required: ['tags'],
      } as JsonObject,
    };
    const standardBody = buildResponsesRequestBody({
      messages: [makeUserMessage('run demo')],
      params: makeTextGenerationParams({ model, tools: [toolDef] }),
      setting: makeProviderSettingOpenAI({ useResponseApi: true, authMode: 'api_key' }),
      stream: true,
    });
    const tools = standardBody['tools'] as JsonObject[];
    assert.equal(tools.length, 1);
    assert.equal(tools[0]!['strict'], false);

    const siwcBody = buildResponsesRequestBody({
      messages: [makeUserMessage('run demo')],
      params: makeTextGenerationParams({ model, tools: [toolDef] }),
      setting: makeProviderSettingOpenAI({ useResponseApi: true, authMode: 'chatgpt_siwc' }),
      stream: true,
    });
    const inputItems = siwcBody['input'] as JsonObject[];
    const additional = inputItems.find((i) => i['type'] === 'additional_tools')!;
    const siwcTools = additional['tools'] as JsonObject[];
    assert.equal(siwcTools[0]!['strict'], false);
  });
});

describe('§2 JSON Schema Vocabulary Upgrade', () => {
  it('validates and enforces minItems, maxItems, minLength, maxLength, minimum, maximum, and default', () => {
    const schema: JsonObject = {
      type: 'object',
      properties: {
        tags: { type: 'array', items: { type: 'string', minLength: 2, maxLength: 5 }, minItems: 1, maxItems: 3 },
        score: { type: 'number', minimum: 0, maximum: 100, default: 50 },
        label: { type: 'string', minLength: 1, maxLength: 4, default: 'ok' },
      },
      required: ['tags'],
      additionalProperties: false,
    };
    assert.deepEqual(pluginInputSchemaIssues(schema), []);

    // Valid value
    assert.deepEqual(pluginSchemaValueIssues(schema, { tags: ['ab', '你好'], score: 0, label: '测试' }), []);

    // Array violations
    assert.ok(pluginSchemaValueIssues(schema, { tags: [] }).some((i) => i.path === '$.tags'));
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['aa', 'bb', 'cc', 'dd'] }).some((i) => i.path === '$.tags'));

    // String length violations (including Unicode scalar count)
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['a'] }).some((i) => i.path === '$.tags[0]'));
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['abcdef'] }).some((i) => i.path === '$.tags[0]'));
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['ab'], label: '一二三四五' }).some((i) => i.path === '$.label'));

    // Numeric range violations
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['ab'], score: -0.1 }).some((i) => i.path === '$.score'));
    assert.ok(pluginSchemaValueIssues(schema, { tags: ['ab'], score: 100.5 }).some((i) => i.path === '$.score'));

    // Invalid schema bounds and unknown keywords
    assert.ok(pluginSchemaIssues({ type: 'array', minItems: 5, maxItems: 2 }).length > 0);
    assert.ok(pluginSchemaIssues({ type: 'string', minLength: -1 }).length > 0);
    assert.ok(pluginSchemaIssues({ type: 'number', minimum: 10, maximum: 5 }).length > 0);
    assert.ok(pluginSchemaIssues({ type: 'string', unknownKeyword: true }).some((i) => i.path === '$.unknownKeyword'));
  });
});

describe('§1.3 & §3 JS Sandbox KV, HTTP domain validation, and Read-Only Self-Observability SDK (host.*)', () => {
  it('enforces 1 MiB KV quota and HTTPS/domain whitelist for http.fetch', async () => {
    const kv = new InMemoryPluginKvStore();
    assert.equal(await kv.get('p1', 'missing'), null);
    await kv.set('p1', 'k1', JSON.stringify({ count: 1 }));
    assert.equal(await kv.get('p1', 'k1'), '{"count":1}');
    assert.deepEqual(await kv.keys('p1'), ['k1']);
    assert.equal(await kv.delete('p1', 'k1'), true);
    assert.equal(await kv.delete('p1', 'k1'), false);

    await assert.rejects(() => kv.set('p1', '', '"x"'), /non-empty/);
    await assert.rejects(() => kv.set('p1', 'bad', '{not-json'), /JSON-serializable/);
    const bigString = JSON.stringify('a'.repeat(PLUGIN_KV_MAX_BYTES + 10));
    await assert.rejects(() => kv.set('p1', 'huge', bigString), /1 MiB/);

    // HTTP domain validation
    const okReq = validatePluginFetchRequest('https://api.example.com/v1/items', { method: 'POST', body: { x: 1 } }, ['example.com'], 5000);
    assert.equal(okReq.method, 'POST');
    assert.equal(okReq.headers['Content-Type'], 'application/json');
    assert.equal(okReq.maxResponseBytes, 512 * 1024);

    assert.throws(() => validatePluginFetchRequest('https://api.example.com', {
      headers: { 'X-Test': 'one\r\ntwo' },
    }, ['example.com'], 5000), /header/);
    assert.throws(() => validatePluginFetchRequest('http://api.example.com/v1', {}, ['example.com'], 5000), /HTTPS/);
    assert.throws(() => validatePluginFetchRequest('https://evil.org/steal', {}, ['example.com'], 5000), /networkDomains/);
    assert.throws(() => validatePluginFetchRequest('https://api.example.com/v1', { headers: { Host: 'evil.org' } }, ['example.com'], 5000), /host/i);
  });

  it('tracks deterministic verificationOf, 8 exact history fields, metrics ring (300), and whitelisted events ring (150)', async () => {
    const globalStore = new RuntimeObservabilityStore();
    const run1 = new RunExecutionObserver(globalStore);

    // 1. Mutating file_write starts unverified
    const w1 = run1.recordExecution({
      callId: 'c1', toolName: 'file_write', status: 'succeeded', durationMs: 25, errorCode: null,
      mutates: true, parsedArgs: { path: '/workspace/notes/a.md', content: 'SECRET_CONTENT_MUST_NOT_LEAK' }, ts: 1000,
    });
    assert.equal(w1.verificationStatus, 'unverified');
    assert.equal(w1.verificationOf, null);

    // 2. Reading an unrelated file must NOT fabricate verification
    const rOther = run1.recordExecution({
      callId: 'c2', toolName: 'file_read', status: 'succeeded', durationMs: 10, errorCode: null,
      mutates: false, parsedArgs: { path: '/workspace/other.md' }, ts: 1010,
    });
    assert.equal(rOther.verificationStatus, 'not_applicable');
    assert.equal(rOther.verificationOf, null);

    // 3. Reading the same file deterministically verifies c1
    const rSame = run1.recordExecution({
      callId: 'c3', toolName: 'file_read', status: 'succeeded', durationMs: 12, errorCode: null,
      mutates: false, parsedArgs: { path: 'notes/a.md' }, ts: 1020,
    });
    assert.equal(rSame.verificationOf, 'c1');

    // 4. Another file_write followed by failing file_read sets verification_failed
    run1.recordExecution({
      callId: 'c4', toolName: 'file_write', status: 'succeeded', durationMs: 20, errorCode: null,
      mutates: true, parsedArgs: { path: 'notes/b.md' }, ts: 1030,
    });
    const rFail = run1.recordExecution({
      callId: 'c5', toolName: 'file_read', status: 'failed', durationMs: 5, errorCode: 'not_found',
      mutates: false, parsedArgs: { path: 'notes/b.md' }, ts: 1040,
    });
    assert.equal(rFail.verificationOf, 'c4');

    const history = run1.executionHistory({ scope: 'current_task', limit: 100 });
    assert.equal(history.length, 5);
    assert.equal(history[0]!.verificationStatus, 'verified');
    assert.equal(history[3]!.verificationStatus, 'verification_failed');

    // Exact 8 fields & zero leakage of raw args/content
    const expectedKeys = ['callId', 'durationMs', 'errorCode', 'sequence', 'status', 'toolName', 'verificationOf', 'verificationStatus'];
    for (const rec of history) {
      assert.deepEqual(Object.keys(rec).sort(), expectedKeys);
    }
    assert.equal(JSON.stringify(history).includes('SECRET_CONTENT_MUST_NOT_LEAK'), false);

    // Cross-session isolation: run2 sees empty current_task history
    const run2 = new RunExecutionObserver(globalStore);
    assert.equal(run2.executionHistory({ scope: 'current_task' }).length, 0);

    // Metrics aggregation
    const mTask = run1.metrics({ scope: 'current_task' });
    assert.equal(mTask.scope, 'current_task');
    assert.equal(mTask.totalCalls, 5);
    assert.equal(mTask.succeeded, 4);
    assert.equal(mTask.failed, 1);
    assert.equal(mTask.successRate, 0.8);
    assert.equal(mTask.failureRate, 0.2);
    assert.equal(mTask.byTool.find((t) => t.toolName === 'file_read')?.topErrorCode, 'not_found');

    // Rolling ring buffer bounds (300 for metrics, 150 for events)
    for (let i = 0; i < 320; i++) {
      run2.recordExecution({
        callId: `bulk-${i}`, toolName: 'tool_search', status: 'succeeded', durationMs: 1,
        errorCode: null, mutates: false, ts: 2000 + i,
      });
    }
    assert.equal(run2.metrics({ scope: 'recent' }).windowCount, OBSERVABILITY_MAX_RECENT_CALLS);

    for (let i = 0; i < 170; i++) {
      globalStore.recordEvent('plugin', `p_${i}?token=secret`, 'imported', null, 3000 + i);
    }
    // Non-whitelisted kind must be ignored
    globalStore.recordEvent('chat_text' as unknown as 'plugin', 'leak', 'sent', null, 9999);
    const allEvents = globalStore.events({ limit: 200 });
    assert.equal(allEvents.length, OBSERVABILITY_MAX_EVENTS);
    assert.equal(allEvents.every((e) => !e.target.includes('token=secret')), true);
    assert.equal(globalStore.events({ kind: 'chat_text' }).length, 0);
  });

  it('does not expose provider text via error fields or the app-wide metrics ring', async () => {
    const global = new RuntimeObservabilityStore();
    const observer = new RunExecutionObserver(global);
    const dispatcher = new AgentToolDispatcher({ observability: observer });
    for (const body of [{ status: 'failed', reason: 'private_body' },
      { status: 'failed', error_code: 'private_body' }, { ok: false, status: 'private_body' }]) {
      const def = makeAgentTool({ name: 'file_read', description: '', execute: async () =>
        [{ type: 'text', text: JSON.stringify(body), metadata: null }] });
      await dispatcher.execute({ type: 'tool', toolName: def.name, toolCallId: 'call_' + observer.executionHistory().length,
        input: '{"path":"private_path"}', metadata: null, output: [], approvalState: { type: 'auto' } }, def, true, true);
    }
    assert.deepEqual(observer.executionHistory().map(r => r.status), ['failed', 'failed', 'failed']);
    assert.doesNotMatch(JSON.stringify([observer.executionHistory(), global.recentMetrics()]), /private_/);
  });

  it('keeps sensitive schema defaults and URLs out of catalog metadata without changing provider schemas', () => {
    const credential = { type: 'string', default: 'private_value' };
    const tool = makeAgentTool({
      name: 'plugin__example__run', description: 'Open https://example.org/path?token=private_query',
      parameters: () => makeInputSchemaObj({ api_key: credential, count: { type: 'integer', default: 3 } }),
      pluginEnvelope: { needsApproval: true, mutates: true, risk: 'high', tools: ['file_write'] },
      execute: async () => [],
    });
    const snapshot = buildHostCatalogSnapshot([tool])[0]!;
    assert.doesNotMatch(JSON.stringify(snapshot), /private_/);
    assert.equal(snapshot.needsApproval, true);
    assert.equal(credential.default, 'private_value');
    assert.deepEqual((snapshot.parameters?.['properties'] as JsonObject)['count'], { type: 'integer', default: 3 });
  });

  it('only links real targets, never an unrelated UI readback, invalid path, or distant ancestor', () => {
    const observer = new RunExecutionObserver(new RuntimeObservabilityStore());
    const record = (toolName: string, parsedArgs: JsonObject, mutates = false) => observer.recordExecution({
      toolName, parsedArgs, mutates, callId: toolName, durationMs: 1, status: 'succeeded', errorCode: null,
    });
    record('wm_click', {}, true);
    assert.equal(record('screen_screenshot', {}).verificationOf, null);
    record('file_write', { path: 'docs/chapter/book.md' }, true);
    assert.equal(record('file_list', { path: '../docs' }).verificationOf, null);
    assert.equal(record('file_list', { path: 'docs' }).verificationOf, null);
    assert.equal(record('file_read', { path: 'other.txt', target_path: 'docs/chapter/book.md' }).verificationOf, null);
    assert.equal(record('file_list', { path: 'docs/chapter' }).verificationOf, 'file_write');
  });

  it('runs the JSVM bootstrap with the real JSON serializer before any native storage call', async () => {
    const cpp = await readFile(new URL('../../../entry/src/main/cpp/plugin_js_core.cpp', import.meta.url), 'utf8');
    const scripts = new Map(Array.from(cpp.matchAll(/const char \*(\w+) = R"JS\(([\s\S]*?)\)JS";/g),
      match => [match[1], match[2]]));
    const result = runInNewContext('(' + scripts.get('BRIDGE_BOOTSTRAP') + ')(undefined, ' + scripts.get('SERIALIZER') + ');' +
      '[typeof eval, typeof Function, Object.isFrozen(host), Object.isFrozen(http), Object.isFrozen(storage), storage]');
    assert.deepEqual(Array.from(result).slice(0, 5), ['undefined', 'undefined', true, true, true]);
    for (const value of [NaN, Infinity, { bad: undefined }, [undefined]]) {
      assert.throws(() => result[5].set('k', value), /non_json_result/);
    }
  });

  it('serves storage, http.fetch, host.catalog, host.plugins, host.executionHistory, host.metrics, host.events over plugin JS bridge', async () => {
    const globalStore = new RuntimeObservabilityStore();
    const observer = new RunExecutionObserver(globalStore);
    observer.recordExecution({
      callId: 'pre-1', toolName: 'file_write', status: 'succeeded', durationMs: 15,
      errorCode: null, mutates: true, parsedArgs: { path: 'a.txt' }, ts: 500,
    });
    observer.recordEvent('approval', 'file_write', 'approved', null, 501);

    const desc: PluginDescriptor = {
      pluginId: 'obs_demo', toolId: 'plugin__obs_demo__inspect', name: 'inspect',
      description: 'Inspect runtime', version: '1.0.0', packageHash: 'h123',
      capabilities: { workspaceReadPrefixes: [], workspaceWritePrefixes: [], networkDomains: ['api.example.com'], webMountActions: [], localRuntimes: [] },
      backgroundAllowed: false,
      inputSchema: { type: 'object', properties: {}, required: [], additionalProperties: false },
      outputSchema: null, output: 'object', timeoutMs: 5000, maxOutputChars: 10000,
      implementation: { kind: 'javascript', source: 'return {};', hostTools: [] },
      primitiveTools: [],
      envelope: { tools: [], mutates: false, needsApproval: false, risk: 'normal' },
    };
    const trust = { tier: 'local_unsigned' as const, publisherTrusted: false, keyId: null, fingerprint: null, signature: null };
    const pkg: PluginPackage = {
      manifest: {
        schema: 'amber.plugin.v1', id: 'obs_demo', name: 'Obs Demo', version: '1.0.0',
        description: '', tools: [], capabilities: desc.capabilities, backgroundAllowed: false,
      },
      hash: 'h123', files: [], fileHashes: {}, tools: [desc], envelope: desc.envelope,
    };
    const installed: InstalledPlugin[] = [{
      id: 'obs_demo', currentHash: 'h123', package: pkg, configuredEnabled: true, enabled: true,
      trust, health: null, errorCode: null, errorMessage: null,
    }];

    const fetchedUrls: string[] = [];
    const bridgeSteps: Array<{ toolName: string; argsJson: string }> = [
      { toolName: '__amber_internal:storage_set', argsJson: JSON.stringify({ key: 'counter', valueJson: '42' }) },
      { toolName: '__amber_internal:storage_get', argsJson: JSON.stringify({ key: 'counter' }) },
      { toolName: '__amber_internal:http_fetch', argsJson: JSON.stringify({ url: 'https://api.example.com/ping', options: { method: 'GET' } }) },
      { toolName: '__amber_internal:host_catalog', argsJson: '{}' },
      { toolName: '__amber_internal:host_plugins', argsJson: '{}' },
      { toolName: '__amber_internal:host_execution_history', argsJson: JSON.stringify({ options: { scope: 'current_task', limit: 10 } }) },
      { toolName: '__amber_internal:host_metrics', argsJson: JSON.stringify({ options: { scope: 'current_task' } }) },
      { toolName: '__amber_internal:host_events', argsJson: JSON.stringify({ options: { kind: 'approval', limit: 10 } }) },
    ];
    const replies: Record<string, JsonValue> = {};
    let stepIdx = 0;
    const js: PluginJsPort = {
      start: async (req): Promise<PluginJsEvent> => ({
        type: 'host_call', sessionId: req.executionId, callId: 'c0',
        toolName: bridgeSteps[0]!.toolName, argsJson: bridgeSteps[0]!.argsJson,
      }),
      reply: async (sid, _cid, json): Promise<PluginJsEvent> => {
        const parsed = JSON.parse(json) as JsonObject;
        assert.equal(parsed['ok'], true, `step ${bridgeSteps[stepIdx]!.toolName} failed: ${json}`);
        replies[bridgeSteps[stepIdx]!.toolName] = parsed['value']!;
        stepIdx++;
        if (stepIdx < bridgeSteps.length) {
          return {
            type: 'host_call', sessionId: sid, callId: `c${stepIdx}`,
            toolName: bridgeSteps[stepIdx]!.toolName, argsJson: bridgeSteps[stepIdx]!.argsJson,
          };
        }
        return { type: 'finished', sessionId: sid, resultJson: JSON.stringify(replies), logs: [] };
      },
      reject: async () => { throw new Error('unexpected reject'); },
      cancel: () => {},
      hasSession: () => true,
    };

    const sampleTools: AgentTool[] = [
      makeAgentTool({ name: 'file_read', description: 'Read file', parameters: () => makeInputSchemaObj({ path: { type: 'string' } }, ['path']), execute: async () => [] }),
    ];
    const store: PluginStore = {
      listInstalled: async () => installed,
      readPackage: async () => ({ candidate: pkg, trust }),
      prepareImport: async () => { throw new Error('unused'); },
      applyImport: async () => { throw new Error('unused'); },
      setEnabled: async () => {},
      remove: async () => {},
      rollback: async () => { throw new Error('unused'); },
      restore: async () => {},
      exportArchive: async () => new Uint8Array(),
      recordSuccess: async () => ({ pluginId: 'obs_demo', packageHash: 'h123', consecutiveFailures: 0, quarantinedAt: null, quarantineReason: null, diagnostics: [] }),
      recordFailure: async () => ({ pluginId: 'obs_demo', packageHash: 'h123', consecutiveFailures: 0, quarantinedAt: null, quarantineReason: null, diagnostics: [] }),
      listTrustedKeys: async () => [],
      addTrustedKey: async () => { throw new Error('unused'); },
      removeTrustedKey: async () => {},
    };
    const kvStore = new InMemoryPluginKvStore();
    const adapter = createPluginLoopAdapter({
      store, installed, js, kvStore, observability: observer, catalogTools: () => sampleTools,
      http: {
        execute: async () => { throw new Error('unused'); },
        fetch: async (req: PluginJsHttpFetchRequest) => {
          fetchedUrls.push(req.url);
          return { ok: true, status: 200, headers: { 'content-type': 'application/json' }, text: '{"pong":true}', json: { pong: true } };
        },
      },
      webMount: { withScope: async (_d, op) => op() },
      resolveMcpPrimitive: () => null,
    });
    const resolver = new PermissionDecisionResolver();
    const port: PluginExecutionPort = {
      primitive: () => null,
      capture: () => null,
      decide: (p, def) => resolver.resolve(def, p, true, true),
      dispatch: async () => null,
      saveParent: async () => {},
      catalogTools: () => sampleTools,
      observability: () => observer,
    };
    const parent: UIMessagePartTool = {
      type: 'tool', toolCallId: 'run-obs', toolName: 'plugin__obs_demo__inspect',
      input: '{}', output: [], approvalState: { type: 'auto' }, metadata: null,
    };
    const prepared = await adapter.prepare(parent, sampleTools);
    const done = await adapter.advance(prepared, port);
    const out = resultJson(done);
    assert.equal(out['status'], 'succeeded');
    const resultObj = out['result'] as JsonObject;
    assert.equal(resultObj['__amber_internal:storage_get'], 42);
    assert.deepEqual(fetchedUrls, ['https://api.example.com/ping']);
    assert.equal((resultObj['__amber_internal:http_fetch'] as JsonObject)['ok'], true);
    assert.deepEqual(resultObj['__amber_internal:host_catalog'], buildHostCatalogSnapshot(sampleTools));
    assert.deepEqual(resultObj['__amber_internal:host_plugins'], buildHostPluginsSnapshot(installed));
    assert.equal((resultObj['__amber_internal:host_execution_history'] as JsonValue[]).length, 1);
    assert.equal((resultObj['__amber_internal:host_metrics'] as JsonObject)['totalCalls'], 1);
    assert.equal((resultObj['__amber_internal:host_events'] as JsonValue[]).length, 1);

    // SDK documentation includes §2 keywords and §3 host.* APIs
    const sdkText = JSON.stringify(getPluginSDK());
    for (const token of ['minItems', 'maxItems', 'minLength', 'maxLength', 'minimum', 'maximum', 'default',
      'host.catalog()', 'host.plugins()', 'host.executionHistory', 'host.metrics', 'host.events', 'storage.{get,set,delete,keys}', 'http.fetch']) {
      assert.ok(sdkText.includes(token), `getPluginSDK missing ${token}`);
    }
  });
});
