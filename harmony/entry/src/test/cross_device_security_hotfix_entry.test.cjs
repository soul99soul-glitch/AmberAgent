'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('../../../chat/node_modules/typescript');
require('../../../chat/node_modules/tsx/dist/cjs/index.cjs');
const domain = require('../../../chat/src/main/ets/index.ts');

function transpileEts(relPath) {
  const full = path.resolve(__dirname, relPath);
  const src = fs.readFileSync(full, 'utf8');
  return ts.transpileModule(src, {
    compilerOptions: {
      module: ts.ModuleKind.CommonJS,
      target: ts.ScriptTarget.ES2022,
      esModuleInterop: true,
    },
    fileName: full,
  }).outputText;
}

function createMemoryKv(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    async get(k) { return map.has(k) ? map.get(k) : null; },
    async put(k, v) { map.set(k, v); },
    async delete(k) { map.delete(k); },
    async has(k) { return map.has(k); },
  };
}

function loadGatewayExports() {
  const code = transpileEts('../main/ets/platform_impl/MacGatewayClient.ets');
  const mod = {};
  new Function('exports', 'require', code)(mod, (name) => {
    if (name === '@amber/chat-domain') return domain;
    if (name.startsWith('@kit.') || name.startsWith('@ohos.')) return {};
    if (name === './LanAccelClient.ets') return {};
    throw new Error(`Unexpected MacGatewayClient import: ${name}`);
  });
  return mod;
}

function loadTrustAuthExports(gatewayExports) {
  const code = transpileEts('../main/ets/platform_impl/MacGatewayTrustAuth.ets');
  const mod = {};
  new Function('exports', 'require', code)(mod, (name) => {
    if (name === '@amber/chat-domain') return domain;
    if (name === '@kit.CryptoArchitectureKit' || name === '@ohos.screenLock' || name === '@ohos.userIAM.userAuth') return {};
    if (name === './MacGatewayClient.ets') return gatewayExports;
    throw new Error(`Unexpected MacGatewayTrustAuth import: ${name}`);
  });
  return mod;
}

test('H-01 entry: sendStoredConversationHandoff blocks unauthorized calls with 0 relay/handoff uploads and binds return_result to origin', async () => {
  let relayUploads = 0;
  let handoffUploads = 0;
  let lastHandoffReq = null;

  const kv = createMemoryKv({
    [domain.CLOUD_GATEWAY_SLOT_KEY]: JSON.stringify({
      gatewayId: 'gw-cloud',
      deviceId: 'harmony-self',
      name: 'Cloud',
      token: 'tok',
      addrs: ['127.0.0.1'],
      port: 443,
      fingerprint: 'fp',
      role: 'cloud',
    }),
  });

  const fakeClient = {
    async createRelayItem(req) {
      relayUploads++;
      return { id: `rel-${relayUploads}`, mimeType: req.mimeType, filename: req.filename };
    },
  };

  const code = transpileEts('../main/ets/platform_impl/CrossDeviceToolsRuntime.ets');
  const runtime = {};
  new Function('exports', 'require', code)(runtime, (name) => {
    if (name === '@amber/chat-domain') return domain;
    if (name === '@kit.ArkTS') {
      return { util: { Base64Helper: class { async encodeToString() { return 'AAAA'; } } } };
    }
    if (name === '@kit.CoreFileKit') {
      return {
        fileIo: {
          openSync: () => ({ fd: 1 }),
          statSync: () => ({ size: 4 }),
          readSync: () => 4,
          closeSync: () => {},
        },
      };
    }
    if (name === './ChatKvStoreProvider.ets') return { resolveChatKvStore: () => kv };
    if (name === './MacGatewayClient.ets') {
      return {
        MacGatewayClient: { of: () => fakeClient },
        MacGatewayError: class extends Error {},
        clearRevokedGatewayPairing: async () => {},
        loadDualSlotGateways: async () => ({
          cloud: { gatewayId: 'gw-cloud', deviceId: 'harmony-self', name: 'Cloud', token: 'tok', addrs: ['127.0.0.1'], port: 443, fingerprint: 'fp' },
          mac: null,
        }),
        setActiveDialogueHost: async () => {},
      };
    }
    if (name === './CrossDeviceWave2Runtime.ets') {
      return {
        localHarmonyDeviceName: () => 'Mate',
        sendConversationHandoff: async (req) => {
          handoffUploads++;
          lastHandoffReq = req;
          return {
            id: `ho-${handoffUploads}`,
            title: req.title,
            summary: req.summary,
            messages: req.messages || [],
            sourceDeviceId: 'harmony-self',
          };
        },
      };
    }
    return {};
  });

  const userMsg = domain.makeUserMessage('这是一条本机私密对话');
  userMsg.parts.push({ type: 'image', url: 'file:///data/secret.jpg', metadata: null });
  const conv = domain.makeConversation('conv-local-1', [domain.makeMessageNode([userMsg])]);

  // 1. Unauthorized sendStoredConversationHandoff -> throws before reading/uploading attachments or body
  await assert.rejects(
    () => runtime.sendStoredConversationHandoff(conv, kv, 'mac-1'),
    /确认接力目标与发送范围/,
  );
  assert.equal(relayUploads, 0);
  assert.equal(handoffUploads, 0);

  // 2. Explicit user handoff authorization succeeds in one step
  const auth = domain.makeUserHandoffOutboundAuthorization('conv-local-1', 'mac-1', 'continue');
  const sent = await runtime.sendStoredConversationHandoff(conv, kv, 'mac-1', undefined, 'continue', auth);
  assert.equal(sent.id, 'ho-1');
  assert.equal(handoffUploads, 1);

  // 3. return_result strictly bound to origin device + origin conversation
  const handoffConv = domain.buildHandoffContinuationConversation({
    id: 'ho-in-1',
    sourceDeviceId: 'origin-mac',
    sourceDeviceName: 'Origin Mac',
    sourcePlatform: 'macos',
    sourceConversationId: 'origin-conv-99',
    title: '来自 Mac',
    summary: '继续处理',
    messages: [{ role: 'user', text: '帮忙总结' }],
    createdAtMs: 1000,
    expiresAtMs: 9999999999999,
  }, 'conv-handoff-2');

  const wrongReturnAuth = domain.makeUserHandoffOutboundAuthorization(
    handoffConv.id,
    'attacker-device',
    'return_result',
  );
  await assert.rejects(
    () => runtime.sendStoredConversationHandoff(handoffConv, kv, 'attacker-device', undefined, 'return_result', wrongReturnAuth),
    /原设备和原会话/,
  );
  assert.equal(handoffUploads, 1);

  const validReturnAuth = domain.makeUserHandoffOutboundAuthorization(
    handoffConv.id,
    'origin-mac',
    'return_result',
    'origin-conv-99',
  );
  await runtime.sendStoredConversationHandoff(handoffConv, kv, undefined, '已完成', 'return_result', validReturnAuth);
  assert.equal(handoffUploads, 2);
  assert.equal(lastHandoffReq.targetDeviceId, 'origin-mac');
  assert.equal(lastHandoffReq.targetConversationId, 'origin-conv-99');
});

test('H-02 entry: MacGatewayTrustAuth returns clear non-error feedback for suspended/waiting and denied L3 approvals', () => {
  const gatewayExports = loadGatewayExports();
  const trustAuth = loadTrustAuthExports(gatewayExports);

  const suspendedFb = trustAuth.describeCrossDeviceApprovalResult({
    resolved: false,
    id: 'apr-1',
    status: 'suspended',
  });
  assert.equal(suspendedFb.isError, false);
  assert.equal(suspendedFb.keepPending, true);
  assert.equal(suspendedFb.nextCardStatus, 'pending');
  assert.match(suspendedFb.message, /暂挂|等待/);
  assert.match(suspendedFb.message, /原设备/);

  const deniedFb = trustAuth.describeCrossDeviceApprovalResult({
    resolved: true,
    id: 'apr-2',
    status: 'denied',
  });
  assert.equal(deniedFb.isError, false);
  assert.equal(deniedFb.keepPending, false);
  assert.equal(deniedFb.nextCardStatus, 'failed');
  assert.match(deniedFb.message, /拒绝/);

  const errSuspended = new gatewayExports.MacGatewayError('server', 'HTTP 403', 403, 'remote_l3_approval_suspended');
  assert.equal(errSuspended.requiresMacApproval, true);
  const errSuspendedFb = trustAuth.describeCrossDeviceApprovalError(errSuspended);
  assert.equal(errSuspendedFb.isError, false);
  assert.equal(errSuspendedFb.keepPending, true);
  assert.equal(errSuspendedFb.nextCardStatus, 'pending');
  assert.match(errSuspendedFb.message, /暂挂/);

  const errBiometric = new gatewayExports.MacGatewayError('server', 'HTTP 403', 403, 'foreground_biometric_required');
  const errBiometricFb = trustAuth.describeCrossDeviceApprovalError(errBiometric);
  assert.equal(errBiometricFb.isError, false);
  assert.equal(errBiometricFb.keepPending, true);
  assert.match(errBiometricFb.message, /等待/);
});

test('L-03 entry: DeviceToolMailboxRuntime clips clipboard read by maxChars and enforces clipboard write upper limit', () => {
  const code = transpileEts('../main/ets/platform_impl/DeviceToolMailboxRuntime.ets');
  const mod = {};
  new Function('exports', 'require', code)(mod, (name) => {
    if (name === '@amber/chat-domain') return domain;
    if (name === '@kit.BasicServicesKit' || name === '@kit.AbilityKit'
      || name === '@kit.NetworkKit' || name === '@kit.PerformanceAnalysisKit') return {};
    return {};
  });

  // Read clipping by requested maxChars
  const maxChars = mod.resolveClipboardReadMaxChars({ maxChars: 100 });
  assert.equal(maxChars, 100);
  const longText = 'A'.repeat(250);
  const clipped = mod.clipClipboardReadText(longText, maxChars);
  assert.equal(clipped.text.length, 100);
  assert.equal(clipped.totalLength, 250);
  assert.equal(clipped.truncated, true);
  assert.equal(clipped.maxChars, 100);

  // Emoji / surrogate pair safe clipping
  const emojiClipped = mod.clipClipboardReadText('你好🎉世界', 3);
  assert.equal(emojiClipped.text, '你好🎉');
  assert.equal(emojiClipped.truncated, true);

  // Clamp excessive maxChars to MAX_CLIPBOARD_READ_CHARS (16000)
  assert.equal(mod.resolveClipboardReadMaxChars({ maxChars: 999999 }), 16000);
  assert.equal(mod.resolveClipboardReadMaxChars({}), 4000);

  // Write validation enforces 16000 upper bound
  assert.equal(mod.validateClipboardWriteText(''), 'empty_text');
  assert.equal(mod.validateClipboardWriteText('x'.repeat(16000)), null);
  assert.equal(mod.validateClipboardWriteText('x'.repeat(16001)), 'clipboard_text_too_large');
});
