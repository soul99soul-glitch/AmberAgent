import test from 'node:test';
import assert from 'node:assert/strict';
import {
  classifyGatewaySlot,
  loadDualSlotGatewayConfig,
  saveGatewaySlotConnection,
  saveActiveDialogueHost,
  removeGatewaySlotConnection,
  nextCycledDialogueHost,
  LEGACY_GATEWAY_CONNECTION_KEY,
  LEGACY_CLOUD_DIALOGUE_ENABLED_KEY,
  MAC_GATEWAY_SLOT_KEY,
  CLOUD_GATEWAY_SLOT_KEY,
  resolveVoiceHostRoute,
  resolveVoiceHostGatewayMeta,
  CLOUD_DIALOGUE_FEATURES_HEADER,
  CLOUD_DIALOGUE_FEATURE_ATTACHMENTS,
  CLOUD_DIALOGUE_DEFAULT_FEATURES,
  AMBER_RELAY_MAX_BYTES,
  buildCloudDialogueHeaders,
  parseNegotiatedDialogueFeatures,
  validateRelayCreateRequest,
  normalizeRelayListResponse,
  normalizeRelayItemDetail,
  normalizeDialogueAttachmentInput,
  DEVICE_TOOL_PROTOCOL_VERSION,
  DEVICE_TOOL_MAX_RESULT_BYTES,
  defaultDeviceToolConsent,
  buildDeviceCapabilitiesRequest,
  clampDeviceToolResult,
  normalizeDeviceCapabilitiesSnapshots,
  DeviceToolMailboxRunner,
  createAmberDropTools,
} from '../main/ets/index.ts';
import type {
  KeyValueStore,
  GatewaySlotConnection,
  DeviceCallPollItem,
  DeviceCallResultPayload,
  DeviceCapabilitiesRegisterRequest,
  DeviceToolConsentState,
  DeviceToolExecutionOutcome,
  AmberRelayCreateRequest,
  AmberRelayItemMeta,
  AmberRelayItemDetail,
  AmberRelayListResponse,
  AmberRelayDeleteResponse,
  DeviceCapabilitiesSnapshot,
} from '../main/ets/index.ts';

const makeMemoryKv = (initial: Record<string, string> = {}): KeyValueStore & { map: Map<string, string> } => {
  const map: Map<string, string> = new Map<string, string>(Object.entries(initial));
  return {
    map,
    async get(key: string): Promise<string | null> {
      return map.has(key) ? (map.get(key) ?? null) : null;
    },
    async put(key: string, value: string): Promise<void> {
      map.set(key, value);
    },
    async delete(key: string): Promise<void> {
      map.delete(key);
    },
  };
};

const MAC_CONN: GatewaySlotConnection = {
  gatewayId: 'gw-mac-1',
  name: 'MIdeiMac',
  addrs: ['mideimac.local', '192.168.1.20'],
  port: 8741,
  fingerprint: 'fp-mac-1',
  deviceId: 'dev-harmony-1',
  token: 'tok-mac-1',
};

const CLOUD_CONN: GatewaySlotConnection = {
  gatewayId: 'gw-cloud-1',
  name: 'Amber Cloud (amberd)',
  addrs: ['124.221.10.20'],
  port: 8443,
  fingerprint: 'fp-cloud-1',
  deviceId: 'dev-harmony-1',
  token: 'tok-cloud-1',
};

test('#6 dual-slot: classifies Mac vs Cloud gateways and losslessly migrates legacy single slot', async () => {
  assert.equal(classifyGatewaySlot(MAC_CONN), 'mac');
  assert.equal(classifyGatewaySlot(CLOUD_CONN), 'cloud');
  assert.equal(classifyGatewaySlot({ name: 'Server', addrs: ['43.139.1.2'] }), 'cloud');
  assert.equal(classifyGatewaySlot({ name: 'Office', addrs: ['192.168.10.5'] }), 'mac');

  // Legacy single cloud gateway migrates to cloud slot & activeHost='cloud'
  const kvCloud = makeMemoryKv({
    [LEGACY_GATEWAY_CONNECTION_KEY]: JSON.stringify(CLOUD_CONN),
    [LEGACY_CLOUD_DIALOGUE_ENABLED_KEY]: 'true',
  });
  const cfgCloud = await loadDualSlotGatewayConfig(kvCloud);
  assert.equal(cfgCloud.migratedLegacy, true);
  assert.equal(cfgCloud.mac, null);
  assert.equal(cfgCloud.cloud?.gatewayId, 'gw-cloud-1');
  assert.equal(cfgCloud.activeHost, 'cloud');
  assert.ok(kvCloud.map.has(CLOUD_GATEWAY_SLOT_KEY));

  // Pairing Mac does NOT overwrite Cloud slot
  await saveGatewaySlotConnection(kvCloud, 'mac', MAC_CONN);
  const both = await loadDualSlotGatewayConfig(kvCloud);
  assert.equal(both.mac?.gatewayId, 'gw-mac-1');
  assert.equal(both.cloud?.gatewayId, 'gw-cloud-1');
  assert.equal(both.activeHost, 'cloud');
  assert.ok(kvCloud.map.has(MAC_GATEWAY_SLOT_KEY));

  // Cycling hosts covers local -> cloud -> mac -> local
  assert.equal(nextCycledDialogueHost('local', true, true), 'cloud');
  assert.equal(nextCycledDialogueHost('cloud', true, true), 'mac');
  assert.equal(nextCycledDialogueHost('mac', true, true), 'local');

  // Switching active host persists and unpairing only mac keeps cloud intact
  assert.equal(await saveActiveDialogueHost(kvCloud, 'mac'), 'mac');
  const afterUnpairMac = await removeGatewaySlotConnection(kvCloud, 'mac');
  assert.deepEqual(afterUnpairMac.removedGatewayIds, ['gw-mac-1']);
  assert.equal(afterUnpairMac.remaining.mac, null);
  assert.equal(afterUnpairMac.remaining.cloud?.gatewayId, 'gw-cloud-1');
  assert.equal(afterUnpairMac.remaining.activeHost, 'local');
});

test('#6 voice host router: resolves independent Mac vs Cloud gateway metadata in one call', () => {
  const availability = {
    macPaired: true,
    cloudPaired: true,
    gatewayName: 'Amber Cloud',
    gatewayId: 'gw-cloud-1',
    macGatewayName: 'MIdeiMac',
    macGatewayId: 'gw-mac-1',
    cloudGatewayName: 'Amber Cloud',
    cloudGatewayId: 'gw-cloud-1',
    defaultHost: 'local' as const,
  };

  const macPlan = resolveVoiceHostRoute('去我 Mac 上跑一下单测', availability);
  assert.equal(macPlan.effectiveTarget, 'mac');
  assert.deepEqual(resolveVoiceHostGatewayMeta('mac', availability), {
    gatewayId: 'gw-mac-1',
    gatewayName: 'MIdeiMac',
  });

  const cloudPlan = resolveVoiceHostRoute('让云端帮我查一下日报', availability);
  assert.equal(cloudPlan.effectiveTarget, 'cloud');
  assert.deepEqual(resolveVoiceHostGatewayMeta('cloud', availability), {
    gatewayId: 'gw-cloud-1',
    gatewayName: 'Amber Cloud',
  });
});

test('legacy migration and a stale revocation both leave newer slot credentials intact', async () => {
  const newer = { ...MAC_CONN, token: 'new-token' };
  const kv = makeMemoryKv({
    [LEGACY_GATEWAY_CONNECTION_KEY]: JSON.stringify(MAC_CONN),
    [LEGACY_CLOUD_DIALOGUE_ENABLED_KEY]: 'true',
    [MAC_GATEWAY_SLOT_KEY]: JSON.stringify(newer),
    [CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify(CLOUD_CONN),
  });
  const config = await loadDualSlotGatewayConfig(kv);
  assert.equal(config.mac?.token, 'new-token');
  assert.equal(config.activeHost, 'mac');
  assert.equal((await removeGatewaySlotConnection(kv, 'mac', MAC_CONN)).removed, false);
  const removed = await removeGatewaySlotConnection(kv, 'mac', newer);
  assert.equal(removed.remaining.cloud?.token, CLOUD_CONN.token);
  assert.equal((await loadDualSlotGatewayConfig(kv)).mac, null);
});

test('#1 DeviceToolMailbox: enforces consent, unsupported status, 64KB clamp, dedup & backoff', async () => {
  const registered: DeviceCapabilitiesRegisterRequest[] = [];
  const postedResults: Array<{ callId: string; payload: DeviceCallResultPayload }> = [];
  let pollCallsCount = 0;
  let clock = 10000;
  let consent: DeviceToolConsentState = defaultDeviceToolConsent();
  assert.equal(consent.deviceStatus, false);
  assert.equal(consent.clipboard, false);
  assert.equal(consent.mediaBridge, false);

  const capClosed = buildDeviceCapabilitiesRequest('2.6.8', consent);
  assert.equal(capClosed.protocol, DEVICE_TOOL_PROTOCOL_VERSION);
  assert.equal(capClosed.platform, 'harmony');
  assert.deepEqual(capClosed.tools, []);

  consent = { deviceStatus: true, clipboard: false, mediaBridge: true };
  const capOpen = buildDeviceCapabilitiesRequest('2.6.8', consent);
  assert.deepEqual(capOpen.tools, ['device_status', 'device_media_search', 'device_media_latest', 'device_media_read']);
  assert.equal(normalizeDeviceCapabilitiesSnapshots([
    { deviceId: 'dev-1', platform: 'harmony', live: false, updatedAtMs: 1200, tools: [] },
  ])[0].online, false);

  const oversized = clampDeviceToolResult({ data: 'x'.repeat(DEVICE_TOOL_MAX_RESULT_BYTES + 2048) });
  assert.ok(Buffer.byteLength(JSON.stringify(oversized), 'utf8') <= DEVICE_TOOL_MAX_RESULT_BYTES);

  const pollQueue: DeviceCallPollItem[][] = [
    [
      { callId: 'c-1', tool: 'device_status', args: {}, deadlineAt: 20000 },
      { callId: 'c-1', tool: 'device_status', args: {}, deadlineAt: 20000 }, // duplicate
      { callId: 'c-2', tool: 'device_clipboard_read', args: {}, deadlineAt: 20000 }, // denied
      { callId: 'c-3', tool: 'unknown_tool', args: {}, deadlineAt: 20000 }, // unsupported
      { callId: 'c-4', tool: 'device_media_latest', args: {}, deadlineAt: 20000 }, // oversized clamped
    ],
  ];

  const runner = new DeviceToolMailboxRunner({
    appVersion: '2.6.8',
    getConsent: () => consent,
    now: () => {
      clock += 15;
      return clock;
    },
    transport: {
      async putCapabilities(req) {
        registered.push(req);
      },
      async pollCalls() {
        pollCallsCount += 1;
        return pollQueue.shift() ?? [];
      },
      async postCallResult(callId, payload) {
        postedResults.push({ callId, payload });
      },
    },
    executor: {
      async execute(tool): Promise<DeviceToolExecutionOutcome> {
        if (tool === 'device_status') {
          return { status: 'ok', result: { batteryPercent: 88, network: 'wifi' } };
        }
        return { status: 'ok', result: '\u0000"🧪'.repeat(DEVICE_TOOL_MAX_RESULT_BYTES / 2) };
      },
    },
  });

  const handled = await runner.pollOnce();
  assert.equal(handled, 4);
  assert.equal(registered.length, 1);
  assert.equal(pollCallsCount, 1);
  assert.equal(postedResults.length, 4);

  assert.equal(postedResults[0].callId, 'c-1');
  assert.equal(postedResults[0].payload.status, 'ok');
  assert.ok(postedResults[0].payload.durationMs >= 0);

  assert.equal(postedResults[1].callId, 'c-2');
  assert.equal(postedResults[1].payload.status, 'denied');

  assert.equal(postedResults[2].callId, 'c-3');
  assert.equal(postedResults[2].payload.status, 'unsupported');

  assert.equal(postedResults[3].callId, 'c-4');
  assert.equal(postedResults[3].payload.status, 'ok');
  const wire = JSON.stringify(postedResults[3].payload);
  assert.ok(Buffer.byteLength(wire, 'utf8') <= DEVICE_TOOL_MAX_RESULT_BYTES);
  assert.equal(JSON.parse(wire).status, 'ok');
});

test('stopping and immediately restarting drops old calls without overlapping polls', async () => {
  const pollResolvers: Array<(calls: DeviceCallPollItem[]) => void> = [];
  let executed = 0;
  let cancelled = 0;
  const yieldTurn = (): Promise<void> => new Promise(resolve => setImmediate(resolve));
  const runner = new DeviceToolMailboxRunner({
    appVersion: '1',
    getConsent: () => ({ deviceStatus: true, clipboard: false, mediaBridge: false }),
    transport: {
      async putCapabilities() {},
      pollCalls: () => new Promise(resolve => pollResolvers.push(resolve)),
      cancelPoll: () => { cancelled++; },
      async postCallResult() {},
    },
    executor: { async execute() { executed++; return { status: 'ok', result: {} }; } },
  });
  runner.start();
  await yieldTurn();
  runner.stop();
  runner.start();
  await yieldTurn();
  assert.equal(pollResolvers.length, 1);
  pollResolvers[0]([{ callId: 'stale', tool: 'device_status', args: {}, deadlineAt: 0 }]);
  await yieldTurn();
  assert.equal(pollResolvers.length, 2);
  runner.stop();
  pollResolvers[1]([]);
  await runner.waitUntilStopped();
  assert.equal(executed, 0);
  assert.equal(cancelled, 2);
});

test('a transient result POST is retried without repeating the tool or losing the delivered batch', async () => {
  let executed = 0;
  const posts: string[] = [];
  const runner = new DeviceToolMailboxRunner({
    appVersion: '1',
    getConsent: () => ({ deviceStatus: true, clipboard: false, mediaBridge: false }),
    transport: {
      async putCapabilities() {},
      async pollCalls() {
        return ['first', 'expired', 'last'].map(callId => ({ callId, tool: 'device_status', args: {}, deadlineAt: 0 }));
      },
      async postCallResult(callId) {
        posts.push(callId);
        if (posts.length === 1) throw new Error('lost response');
        if (callId === 'expired') throw Object.assign(new Error('expired'), { statusCode: 410 });
      },
    },
    executor: { async execute() { executed++; return { status: 'ok', result: {} }; } },
  });
  await assert.rejects(runner.pollOnce(), /lost response/);
  assert.equal(await runner.pollOnce(), 2);
  assert.equal(executed, 3);
  assert.deepEqual(posts, ['first', 'first', 'expired', 'last']);
});

test('#1 DeviceToolMailbox: prevents double-polling and backs off on transient failure, stops on 404', async () => {
  const sleeps: number[] = [];
  let pollAttempts = 0;
  let unsupportedTriggered = false;

  const runner = new DeviceToolMailboxRunner({
    appVersion: '2.6.8',
    getConsent: () => ({ deviceStatus: true, clipboard: false, mediaBridge: false }),
    backoffDelaysMs: [10, 20],
    sleep: async (ms) => {
      sleeps.push(ms);
    },
    onUnsupported: () => {
      unsupportedTriggered = true;
    },
    transport: {
      async putCapabilities() {},
      async pollCalls() {
        pollAttempts += 1;
        if (pollAttempts <= 2) {
          throw new Error('network_glitch');
        }
        const err = new Error('not_found') as Error & { statusCode: number };
        err.statusCode = 404;
        throw err;
      },
      async postCallResult() {},
    },
    executor: {
      async execute() {
        return { status: 'ok', result: {} };
      },
    },
  });

  runner.start();
  runner.start(); // second start must be no-op
  await runner.waitUntilStopped();
  assert.equal(runner.isRunning(), false);
  assert.equal(unsupportedTriggered, true);
  assert.deepEqual(sleeps, [10, 20]);
});

test('#2 attachments-v1 & Amber Drop contract + Agent tools', async () => {
  const headers = buildCloudDialogueHeaders();
  assert.equal(headers[CLOUD_DIALOGUE_FEATURES_HEADER], CLOUD_DIALOGUE_DEFAULT_FEATURES);
  assert.ok(CLOUD_DIALOGUE_DEFAULT_FEATURES.includes(CLOUD_DIALOGUE_FEATURE_ATTACHMENTS));

  const negotiated = parseNegotiatedDialogueFeatures('reply-ref-v1, reaction-v1, attachments-v1');
  assert.equal(negotiated.attachments, true);
  assert.equal(parseNegotiatedDialogueFeatures('reply-ref-v1').attachments, false);

  assert.equal(validateRelayCreateRequest({ kind: 'clipboard', mimeType: 'text/plain', text: 'hello' }), null);
  assert.ok(validateRelayCreateRequest({
    kind: 'file',
    mimeType: 'application/octet-stream',
    dataBase64: 'A'.repeat(Math.ceil((AMBER_RELAY_MAX_BYTES + 100) * 4 / 3)),
  }) !== null);
  assert.deepEqual(
    normalizeDialogueAttachmentInput({ relayId: 'rel-1', mimeType: 'image/jpeg', filename: 'a.jpg' }),
    { relayId: 'rel-1', mimeType: 'image/jpeg', filename: 'a.jpg' },
  );

  const listNorm = normalizeRelayListResponse({
    items: [{
      id: 'drop-1',
      kind: 'clipboard',
      sourceDeviceId: 'dev-ios',
      sourceDeviceName: 'iPhone',
      sourcePlatform: 'ios',
      mimeType: 'text/plain',
      byteSize: 5,
      textPreview: 'hello',
      createdAtMs: 1000,
      expiresAtMs: 2000,
    }],
    serverTimeMs: 1500,
  });
  assert.equal(listNorm.items.length, 1);
  assert.equal(normalizeRelayItemDetail({ ...listNorm.items[0], text: 'hello' })?.text, 'hello');

  // Test Agent tools
  let copiedText = '';
  const createdReqs: AmberRelayCreateRequest[] = [];
  const tools = createAmberDropTools({
    async isPaired(): Promise<boolean> { return true; },
    async createRelayItem(req: AmberRelayCreateRequest): Promise<AmberRelayItemMeta> {
      createdReqs.push(req);
      return {
        id: 'rel-99',
        kind: req.kind,
        sourceDeviceId: 'dev-hm',
        sourceDeviceName: 'Pura X',
        sourcePlatform: 'harmony',
        targetPlatform: req.targetPlatform,
        mimeType: req.mimeType,
        byteSize: 11,
        createdAtMs: 100,
        expiresAtMs: 1000,
      };
    },
    async listRelayItems(): Promise<AmberRelayListResponse> { return listNorm; },
    async getRelayItem(id: string): Promise<AmberRelayItemDetail> {
      return { ...listNorm.items[0], id, text: 'from iphone' };
    },
    async deleteRelayItem(id: string): Promise<AmberRelayDeleteResponse> {
      return { deleted: true, id };
    },
    async getOnlineDevices(): Promise<DeviceCapabilitiesSnapshot[]> {
      return [{ deviceId: 'dev-mac', deviceName: 'MIdeiMac', platform: 'macos', online: true, tools: ['device_status'] }];
    },
    async readLocalClipboard(): Promise<string> { return ' copied text\n'; },
    async writeLocalClipboard(text: string): Promise<void> { copiedText = text; },
  });

  assert.deepEqual(tools.map((t) => t.name), ['amber_drop_send', 'amber_drop_inbox', 'cross_device_list']);

  const sendParts = await tools[0].execute({ use_clipboard: true, target_platform: 'macos' });
  const sendJson = JSON.parse((sendParts[0] as { text: string }).text);
  assert.equal(sendJson.ok, true);
  assert.equal(sendJson.id, 'rel-99');
  assert.equal(createdReqs[0].text, ' copied text\n');
  assert.equal(createdReqs[0].targetPlatform, 'macos');
  const invalidTarget = await tools[0].execute({ text: 'private', target_platform: 'desktop' });
  assert.equal(JSON.parse((invalidTarget[0] as { text: string }).text).ok, false);
  assert.equal(createdReqs.length, 1);

  const copyParts = await tools[1].execute({ action: 'copy_to_clipboard', id: 'drop-1' });
  const copyJson = JSON.parse((copyParts[0] as { text: string }).text);
  assert.equal(copyJson.ok, true);
  assert.equal(copyJson.copiedToClipboard, true);
  assert.equal(copiedText, 'from iphone');

  const devParts = await tools[2].execute({});
  const devJson = JSON.parse((devParts[0] as { text: string }).text);
  assert.equal(devJson.ok, true);
  assert.equal(devJson.count, 1);
});
