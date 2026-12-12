const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');
const domain = require('../../../chat/src/main/ets/index.ts');

function transpileEts(relPath) {
  const filename = path.resolve(__dirname, relPath);
  const result = ts.transpileModule(fs.readFileSync(filename, 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
    reportDiagnostics: true,
  });
  if (result.diagnostics.length > 0) {
    throw new Error(`Could not transpile ${relPath}: ${result.diagnostics.map((d) => d.messageText).join('; ')}`);
  }
  return result.outputText;
}

function createMemoryKv(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    map,
    async get(key) { return map.has(key) ? map.get(key) : null; },
    async put(key, value) { map.set(key, String(value)); },
    async delete(key) { map.delete(key); },
  };
}

function createJsonResponse(statusCode, payload, headers = {}) {
  return {
    statusCode,
    headers,
    body: new TextEncoder().encode(typeof payload === 'string' ? payload : JSON.stringify(payload)).buffer,
  };
}

function loadGatewayAndSession(rcpFetchImpl) {
  const gatewayCode = transpileEts('../main/ets/platform_impl/MacGatewayClient.ets');
  const sessionCode = transpileEts('../main/ets/platform_impl/chat/ChatCloudDialogueSession.ets');
  const rcpCalls = [];
  const rcpMock = {
    Request: class Request {
      constructor(url, method, headers, body, cookies, transfer, configuration) {
        this.url = url;
        this.method = method;
        this.headers = headers;
        this.body = body;
        this.configuration = configuration;
      }
    },
    createSession() {
      return {
        async fetch(req) {
          rcpCalls.push(req);
          return await rcpFetchImpl(req);
        },
        close() {},
      };
    },
  };
  const utilMock = {
    Base64Helper: class {
      decodeSync(b64) { return new Uint8Array(Buffer.from(b64, 'base64')); }
      encodeToStringSync(bytes) { return Buffer.from(bytes).toString('base64'); }
    },
    TextDecoder: {
      create() {
        return { decodeToString(bytes) { return Buffer.from(bytes).toString('utf8'); } };
      },
    },
  };
  const gatewayExports = {};
  new Function('exports', 'require', gatewayCode)(gatewayExports, (name) => {
    if (name === '@kit.RemoteCommunicationKit') return { rcp: rcpMock };
    if (name === '@kit.ArkTS') return { util: utilMock };
    if (name === '@kit.PushKit') return { pushService: { async getToken() { return 'push-tok'; } } };
    if (name === '@kit.BasicServicesKit') return { deviceInfo: { marketName: 'HUAWEI Pura X' } };
    if (name === '@kit.PerformanceAnalysisKit') return { hilog: { warn() {}, info() {}, error() {} } };
    if (name === '@amber/chat-domain') return domain;
    throw new Error(`Unexpected gateway import: ${name}`);
  });

  const sessionExports = {};
  new Function('exports', 'require', 'Observed', sessionCode)(sessionExports, (name) => {
    if (name === '@amber/chat-domain') return domain;
    if (name === '../MacGatewayClient.ets') return gatewayExports;
    if (name === '../CrossDeviceWave2Runtime.ets') return { loadDialogueResultAttachments: async () => [] };
    throw new Error(`Unexpected session import: ${name}`);
  }, (cls) => cls);

  return { gatewayExports, sessionExports, rcpCalls };
}

const MAC_CONN = {
  gatewayId: 'gw-mac-01',
  name: 'Office-Mac',
  addrs: ['office-mac.local'],
  port: 8741,
  fingerprint: 'fp-mac-01',
  deviceId: 'dev-hm-01',
  token: 'tok-mac-01',
};

const CLOUD_CONN = {
  gatewayId: 'gw-cloud-01',
  name: 'Amber Cloud',
  addrs: ['124.221.1.2'],
  port: 8443,
  fingerprint: 'fp-cloud-01',
  deviceId: 'dev-hm-01',
  token: 'tok-cloud-01',
};

test('migration identifies a legacy cloud gateway by authenticated status, including revision zero', async () => {
  const original = { ...CLOUD_CONN, name: '工作站', addrs: ['192.168.1.5'], legacyField: 'preserve me' };
  const kv = createMemoryKv({
    [domain.LEGACY_GATEWAY_CONNECTION_KEY]: JSON.stringify(original),
    [domain.LEGACY_CLOUD_DIALOGUE_ENABLED_KEY]: 'true',
  });
  const { gatewayExports, rcpCalls } = loadGatewayAndSession(async req => {
    assert.equal(new URL(req.url).pathname, '/v1/status');
    assert.equal(req.headers.authorization, `Bearer ${original.token}`);
    return createJsonResponse(200, { gateway: { id: original.gatewayId, name: original.name }, memoryRev: 0 });
  });
  const migrated = await gatewayExports.loadDualSlotGateways(kv);
  assert.equal(migrated.mac, null);
  assert.equal(migrated.cloud.token, original.token);
  assert.equal(migrated.activeHost, 'cloud');
  assert.equal(await kv.get(domain.CLOUD_GATEWAY_SLOT_KEY), JSON.stringify(original));
  await gatewayExports.loadDualSlotGateways(kv);
  assert.equal(rcpCalls.length, 1);
});

test('Entry MacGatewayClient: DeviceToolMailbox & Amber Drop /v2/relay/items + attachments-v1', async () => {
  let supportsAttachments = false;
  const { gatewayExports, rcpCalls } = loadGatewayAndSession(async (req) => {
    const url = new URL(req.url);
    assert.equal(req.headers.authorization, `Bearer ${CLOUD_CONN.token}`);
    if (req.method === 'PUT' && url.pathname === '/v2/devices/self/capabilities') {
      return createJsonResponse(200, { ok: true });
    }
    if (req.method === 'GET' && url.pathname === '/v2/devices/self/calls') {
      assert.equal(url.searchParams.get('wait'), '25');
      assert.ok(req.configuration.transfer.timeout.transferMs >= 35000);
      return createJsonResponse(200, [{ callId: 'call-1', tool: 'device_status', args: {}, deadlineAt: 9999999999999 }]);
    }
    if (req.method === 'POST' && url.pathname === '/v2/devices/self/calls/call-1/result') {
      return createJsonResponse(200, { ok: true });
    }
    if (req.method === 'GET' && url.pathname === '/v2/devices/capabilities') {
      return createJsonResponse(200, [{ deviceId: 'dev-mac', deviceName: 'Office-Mac', platform: 'macos', live: false, updatedAtMs: 1200, tools: ['device_status'] }]);
    }
    if (req.method === 'POST' && url.pathname === '/v2/relay/items') {
      return createJsonResponse(201, {
        id: 'rel-1',
        kind: 'clipboard',
        sourceDeviceId: 'dev-hm-01',
        sourceDeviceName: 'HUAWEI Pura X',
        sourcePlatform: 'harmony',
        mimeType: 'text/plain',
        byteSize: 5,
        textPreview: 'hello',
        createdAtMs: 1000,
        expiresAtMs: 901000,
      });
    }
    if (req.method === 'GET' && url.pathname === '/v2/relay/items') {
      assert.equal(url.searchParams.get('targetSelf'), 'true');
      assert.equal(url.searchParams.get('since'), '100');
      return createJsonResponse(200, {
        items: [{ id: 'rel-1', kind: 'clipboard', sourceDeviceId: 'dev-ios', sourceDeviceName: 'iPhone', sourcePlatform: 'ios', mimeType: 'text/plain', byteSize: 5, textPreview: 'hello', createdAtMs: 1000, expiresAtMs: 901000 }],
        serverTimeMs: 2000,
      });
    }
    if (req.method === 'GET' && url.pathname === '/v2/relay/items/rel-1') {
      return createJsonResponse(200, {
        id: 'rel-1',
        kind: 'clipboard',
        sourceDeviceId: 'dev-ios',
        sourceDeviceName: 'iPhone',
        sourcePlatform: 'ios',
        mimeType: 'text/plain',
        byteSize: 5,
        text: 'hello',
        createdAtMs: 1000,
        expiresAtMs: 901000,
      });
    }
    if (req.method === 'DELETE' && url.pathname === '/v2/relay/items/rel-1') {
      return createJsonResponse(200, { deleted: true, id: 'rel-1' });
    }
    if (req.method === 'GET' && url.pathname === '/v2/dialogue/events') {
      return createJsonResponse(200, { items: [], nextCursor: 0 }, supportsAttachments
        ? { 'X-Amber-Dialogue-Features': 'attachments-v1' } : {});
    }
    if (req.method === 'POST' && ['/v2/dialogue/messages', '/v2/work-items/wi-1/inputs'].includes(url.pathname)) {
      return createJsonResponse(200, {
        eventId: 'ev-1',
        requestId: 'req-attach-1',
        workItemIds: ['wi-1'],
        state: 'received',
        replayed: false,
      }, { 'X-Amber-Dialogue-Features': 'reply-ref-v1,reaction-v1,attachments-v1' });
    }
    throw new Error(`Unhandled request: ${req.method} ${req.url}`);
  });

  const client = gatewayExports.MacGatewayClient.of(CLOUD_CONN);
  await client.putDeviceCapabilities({
    protocol: 'device-tool/1',
    appVersion: '2.6.8',
    platform: 'harmony',
    tools: ['device_status'],
    consent: { deviceStatus: true, clipboard: false, mediaBridge: false },
  });
  const calls = await client.pollDeviceCalls(25);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].callId, 'call-1');
  await client.postDeviceCallResult('call-1', { status: 'ok', result: { batteryPercent: 95 }, durationMs: 12 });
  const caps = await client.getDeviceCapabilities();
  assert.equal(caps.length, 1);
  assert.equal(caps[0].platform, 'macos');
  assert.equal(caps[0].online, false);
  assert.equal(caps[0].lastSeenAtMs, 1200);

  const created = await client.createRelayItem({ kind: 'clipboard', mimeType: 'text/plain', text: 'hello' });
  assert.equal(created.id, 'rel-1');
  const listed = await client.listRelayItems(100, true);
  assert.equal(listed.items.length, 1);
  const detail = await client.getRelayItem('rel-1');
  assert.equal(detail.text, 'hello');
  const del = await client.deleteRelayItem('rel-1');
  assert.equal(del.deleted, true);

  const attachments = [{ relayId: 'rel-1', mimeType: 'image/jpeg', filename: 'shot.jpg' }];
  await assert.rejects(client.messages('req-old', '请看这张图', 'conv-1', undefined, attachments),
    { errorCode: 'attachments_unsupported' });
  assert.equal(rcpCalls.some(req => new URL(req.url).pathname === '/v2/dialogue/messages'), false);
  supportsAttachments = true;
  const receipt = await client.messages('req-attach-1', '请看这张图', 'conv-1', undefined, attachments);
  assert.equal(receipt.supportedFeatures.attachments, true);
  const msgReq = rcpCalls[rcpCalls.length - 1];
  assert.equal(msgReq.headers['X-Amber-Dialogue-Features'], 'reply-ref-v1,reaction-v1,attachments-v1');
  assert.deepEqual(JSON.parse(msgReq.body).attachments, attachments);
  await client.inputs('wi-1', 'req-attach-2', '', 'conv-1', undefined, attachments);
  assert.deepEqual(JSON.parse(rcpCalls.at(-1).body).attachments, attachments);
});

test('Entry ChatCloudDialogueSession: one-off results, slot switching and recipient-scoped attachment relay', async (t) => {
  const { gatewayExports, sessionExports } = loadGatewayAndSession(async () => createJsonResponse(200, {}));
  const kv = createMemoryKv();
  await domain.saveGatewaySlotConnection(kv, 'mac', MAC_CONN);
  await domain.saveGatewaySlotConnection(kv, 'cloud', CLOUD_CONN);
  await domain.saveActiveDialogueHost(kv, 'cloud');

  let conv = domain.makeConversation('conv-dual', [], { assistantId: 'asst-1', title: '主会话' });
  const dispatched = [];
  const relayed = [];
  const macEvents = [];
  let supportsAttachments = false;
  let releaseMacPoll;

  const session = new sessionExports.ChatCloudDialogueSession();
  t.after(() => session.dispose());
  session.start({
    kvStore: kv,
    currentConversation: () => conv,
    mutateConversation: async (_id, updater) => {
      const next = updater(conv);
      if (next !== null) conv = next;
      return conv;
    },
    error: () => {},
    autoScrollEnabled: () => false,
    jumpToBottom: () => {},
    clientFactory: (conn) => ({
      async createRelayItem(req) {
        relayed.push({ gatewayId: conn.gatewayId, req });
        return {
          id: `relay-${relayed.length}`,
          kind: req.kind,
          sourceDeviceId: conn.deviceId,
          sourceDeviceName: 'Pura X',
          sourcePlatform: 'harmony',
          mimeType: req.mimeType,
          filename: req.filename,
          byteSize: 600000,
          createdAtMs: Date.now(),
          expiresAtMs: Date.now() + 900000,
        };
      },
      async messages(requestId, text, conversationId, _replyTo, attachments) {
        dispatched.push({ gatewayId: conn.gatewayId, requestId, text, conversationId, attachments });
        return {
          eventId: `ev-${dispatched.length}`,
          requestId,
          workItemIds: [`wi-${dispatched.length}`],
          state: 'received',
          replayed: false,
        };
      },
      async inputs(workItemId, requestId, text, conversationId, _replyTo, attachments) {
        dispatched.push({ gatewayId: conn.gatewayId, workItemId, requestId, text, conversationId, attachments });
        return {
          eventId: `ev-${dispatched.length}`,
          requestId,
          workItemIds: [workItemId],
          state: 'received',
          replayed: false,
        };
      },
      async stop() {
        return { eventId: 's', requestId: 'r', workItemIds: [], state: 'consumed', replayed: false };
      },
      async receipts() {
        return { eventId: 's', requestId: 'r', workItemIds: [], state: 'received', replayed: false };
      },
      async events(after) {
        if (conn.gatewayId === MAC_CONN.gatewayId && releaseMacPoll) {
          await releaseMacPoll;
        }
        const items = conn.gatewayId === MAC_CONN.gatewayId ? macEvents.filter(e => e.seq > after) : [];
        return { items, nextCursor: items.at(-1)?.seq ?? after, supportedFeatures: {
          negotiated: supportsAttachments, attachments: supportsAttachments, replyRef: false, reaction: false, raw: [],
        } };
      },
    }),
  });

  await session.refreshConfigAndStart();
  assert.equal(session.macPaired, true);
  assert.equal(session.cloudPaired, true);
  assert.equal(session.activeHost, 'cloud');
  assert.equal(session.activeExecutionTarget(), 'cloud');

  // 1. One-off dispatch to Mac slot MUST NOT mutate activeHost='cloud'
  await session.sendMessageToSlot('mac', '帮我在 Mac 上跑单测', 'req-mac-once', 'conv-dual');
  assert.equal(dispatched[0].gatewayId, 'gw-mac-01');
  assert.equal(session.activeHost, 'cloud');
  assert.equal(await domain.loadDualSlotGatewayConfig(kv).then((c) => c.activeHost), 'cloud');
  macEvents.push({ seq: 1, id: 'mac-result', kind: 'task_result', role: 'assistant', text: 'Mac 已完成单测',
    conversationId: 'conv-dual', causedByRequestId: 'req-mac-once', outcome: 'completed' });
  await session.pollOnce();
  const result = domain.findCrossDeviceCardInConversation(conv, 'result-mac-result');
  assert.equal(result?.status, 'done');
  assert.equal(domain.readResultCardPayload(result).detailText, 'Mac 已完成单测');
  assert.ok(domain.formatCrossDeviceCardForModel(result).includes('Mac 已完成单测'));
  assert.equal(session.activeHost, 'cloud');

  // 2. Large (>512KB) attachment auto-uploads via /v2/relay/items and sends relayId
  const bigBase64 = Buffer.alloc(600 * 1024, 0x42).toString('base64');
  const attachment = [{ mimeType: 'image/jpeg', filename: 'big.jpg', dataBase64: bigBase64 }];
  assert.equal(await session.submitComposerText('分析这张大图', null, attachment), false);
  assert.equal(relayed.length, 0);
  assert.equal(dispatched.length, 1);
  supportsAttachments = true;
  const sent = await session.submitComposerText('分析这张大图', null, attachment);
  assert.equal(sent, true);
  assert.equal(relayed.length, 1);
  assert.equal(relayed[0].gatewayId, 'gw-cloud-01');
  assert.equal(relayed[0].req.targetDeviceId, CLOUD_CONN.deviceId);
  assert.equal(dispatched[1].gatewayId, 'gw-cloud-01');
  assert.deepEqual(dispatched[1].attachments, [{ relayId: 'relay-1', mimeType: 'image/jpeg', filename: 'big.jpg' }]);

  // 3. Explicit host switch to Mac updates persisted activeHost
  await session.setActiveHost('mac');
  assert.equal(session.activeHost, 'mac');
  assert.equal(session.activeExecutionTarget(), 'mac');
  assert.equal(session.currentConnection().gatewayId, 'gw-mac-01');

  // A 401 from Mac after switching to Cloud may clear Mac only.
  let rejectMacPoll;
  releaseMacPoll = new Promise((_resolve, reject) => { rejectMacPoll = reject; });
  const polling = session.pollOnce();
  await new Promise(resolve => setImmediate(resolve));
  await session.setActiveHost('cloud');
  rejectMacPoll(new gatewayExports.MacGatewayError('unauthorized', 'unauthorized', 401));
  await polling;
  assert.equal(session.macPaired, false);
  assert.equal(session.activeHost, 'cloud');
  assert.equal((await domain.loadDualSlotGatewayConfig(kv)).cloud.token, CLOUD_CONN.token);
});

test('one-off receipt survives recreation in its own slot and retires only after the result is saved', async t => {
  const { gatewayExports, sessionExports } = loadGatewayAndSession(async () => createJsonResponse(200, {}));
  const kv = createMemoryKv();
  const mac = await domain.saveGatewaySlotConnection(kv, 'mac', MAC_CONN);
  await domain.saveGatewaySlotConnection(kv, 'cloud', CLOUD_CONN);
  await domain.saveActiveDialogueHost(kv, 'cloud');
  const key = gatewayExports.dialogueStateKeyForGateway(mac);
  await kv.put(key, JSON.stringify({ scopeKey: mac.gatewayId + ':' + mac.deviceId, cursor: 37,
    boundConversationId: 'earlier', tasks: [], inputs: [], seenEventIds: ['existing'] }));
  let owner = domain.makeConversation('owner');
  const other = domain.makeConversation('other');
  const events = [];
  let macPolls = 0;
  const ports = {
    kvStore: kv, currentConversation: () => other, autoScrollEnabled: () => false,
    mutateConversation: async (id, update) => {
      assert.equal(id, owner.id);
      owner = update(owner) ?? owner;
      return owner;
    },
    clientFactory: conn => ({
      messages: async requestId => ({ eventId: 'input', requestId, workItemIds: ['task'], state: 'received' }),
      events: async (_after, _limit, id) => {
        if (conn.slot !== 'mac') return { items: [], nextCursor: 0 };
        assert.equal(id, 'owner');
        macPolls++;
        return { items: events, nextCursor: events.length };
      },
    }),
  };
  const open = async () => {
    const session = new sessionExports.ChatCloudDialogueSession();
    t.after(() => session.dispose());
    Object.assign(session, { ports, pageAlive: true, pageVisible: true });
    await session.refreshConfigAndStart();
    assert.equal(session.activeHost, 'cloud');
    return session;
  };
  const first = await open();
  await first.sendMessageToSlot('mac', 'voice-prompt', 'req-voice', 'owner');
  first.dispose();
  assert.doesNotMatch(await kv.get(key), /tok-mac-01|voice-prompt/);
  assert.equal(JSON.parse(await kv.get(key)).oneOffReceipts[0].requestId, 'req-voice');
  events.push({ seq: 1, id: 'result', kind: 'task_result', conversationId: 'owner',
    causedByRequestId: 'req-voice', text: 'done', outcome: 'completed' });
  const second = await open();
  second.dispose();
  const stored = JSON.parse(await kv.get(key));
  assert.deepEqual(stored.oneOffReceipts, []);
  assert.equal(stored.cursor, 37);
  assert.deepEqual(stored.seenEventIds, ['existing']);
  await open();
  assert.equal(macPolls, 1);
  assert.equal(domain.currentMessages(owner).length, 1);
  assert.equal(domain.currentMessages(other).length, 0);
  assert.equal((await domain.loadDualSlotGatewayConfig(kv)).activeHost, 'cloud');
});

test('anonymous SSE progress belongs to one accepted input only and never creates a task', async t => {
  const { sessionExports } = loadGatewayAndSession(async () => createJsonResponse(200, {}));
  const session = new sessionExports.ChatCloudDialogueSession();
  t.after(() => session.dispose());
  const kv = createMemoryKv();
  let conv = domain.makeConversation('owner');
  const conn = await domain.saveGatewaySlotConnection(kv, 'cloud', CLOUD_CONN);
  Object.assign(session, { connection: conn, enabled: true, paired: true, activeHost: 'cloud',
    ports: { kvStore: kv, currentConversation: () => conv, autoScrollEnabled: () => false,
      mutateConversation: async (_, update) => { conv = update(conv) ?? conv; return conv; } } });
  const progress = () => session.ingestSseProcessEvent('', '正在检查', Date.now());
  progress();
  assert.equal(session.activeProgressText, '');
  for (const kind of ['assistant_reply', 'input_cancelled', 'switch']) {
    await session.recordInputReceipt('message', kind, '提问', '', {
      eventId: 'input-' + kind, requestId: kind, workItemIds: [], state: 'received',
    }, conv.id);
    progress();
    assert.equal(session.activeProgressText, '正在检查');
    assert.equal(session.runningTasks().length, 0);
    if (kind === 'switch') session.hide();
    else await session.ingestSseDialogueEvent({
      id: 'end-' + kind, kind, seq: 1, conversationId: conv.id, causedByRequestId: kind, text: '完成',
    });
    progress();
    assert.equal(session.activeProgressText, '');
    assert.equal(session.tasks.length, 0);
  }
  session.ingestSseProcessEvent('named', '具名任务', Date.now());
  assert.equal(session.activeProgressText, '具名任务');
  assert.equal(session.runningTasks().length, 1);
});
