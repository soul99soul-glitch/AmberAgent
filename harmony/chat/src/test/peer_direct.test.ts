import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, generateKeyPairSync } from 'node:crypto';
import {
  acceptsPeerPreview, deviceCloudRoute, matchesPeerSpki, parsePeerBinary, parsePeerProgress, peerPlatformSupported,
} from '../main/ets/chat/peer_direct.ts';
import {
  DeviceToolMailboxRunner, normalizeDeviceCallPollItem, type DeviceCallResultPayload,
} from '../main/ets/chat/device_tool_mailbox.ts';

const invocationId = '11111111-1111-4111-8111-111111111111';
const id = '00112233-4455-4677-8899-aabbccddeeff';
const abc = Buffer.from('415044310200003000112233445546778899aabbccddeeff000000010000000000000000000000030000000000000000616263', 'hex');

test('P-256 SPKI digest uses complete DER and canonical case-sensitive padded Base64', () => {
  const sha = (data: Uint8Array) => createHash('sha256').update(data).digest();
  const key = (namedCurve: string) => generateKeyPairSync('ec', { namedCurve }).publicKey.export({ type: 'spki', format: 'der' });
  const der = key('prime256v1');
  const pin = sha(der).toString('base64');
  assert.ok(matchesPeerSpki(der, pin, sha));
  for (const wrong of [pin.slice(0, -1), pin + '\n', sha(der.subarray(26)).toString('base64'), sha(key('prime256v1')).toString('base64')]) {
    assert.equal(matchesPeerSpki(der, wrong, sha), false);
  }
  const k1 = key('secp256k1');
  assert.equal(matchesPeerSpki(k1, sha(k1).toString('base64'), sha), false);
});

test('frozen hello admission and cloud fallback never promote an advertised pin to READY', () => {
  assert.deepEqual(['ios', 'android', 'harmony'].map(peerPlatformSupported), [true, true, false]);
  const device = { deviceId: 'a', deviceName: 'A', platform: 'android', tools: [],
    peerDirect: { v: 1, spkiSha256: Buffer.alloc(32).toString('base64') } };
  assert.equal(deviceCloudRoute({ ...device, online: true, pushReachable: true }), 'cloud');
  assert.equal(deviceCloudRoute({ ...device, online: false, pushReachable: true }), 'push');
  assert.equal(deviceCloudRoute(device), 'offline');
});

test('frozen rpc.progress vector binds invocation and rejects duplicate keys and unknown stages', () => {
  const raw = '{"type":"rpc.progress","invocationId":"11111111-1111-4111-8111-111111111111","stage":"running","runId":"remote-vd-1"}';
  assert.equal(parsePeerProgress(raw, invocationId)?.runId, 'remote-vd-1');
  assert.equal(parsePeerProgress(raw, id), null);
  for (const bad of [raw.replace('running', 'done'), raw.replace('running', 'accepted'), '\ufeff' + raw,
    raw.replace('{', '{"st\\u0061ge":"running",'), raw.replace('{', '{"extra":1,')]) {
    assert.equal(parsePeerProgress(bad, invocationId), null);
  }
});

test('APD1 abc vector including nonzero byteOffset, invalid lengths, flags, sequence, kind and offset', () => {
  const frame = parsePeerBinary(Buffer.concat([Buffer.alloc(9), abc]).subarray(9));
  assert.ok(frame);
  assert.equal(frame.id, id);
  assert.equal(Buffer.from(frame.payload).toString(), 'abc');
  assert.equal(frame.value, 0);
  for (const index of [0, 4, 5, 7, 14, 27, 35, 39, 41, 43, 47]) {
    const changed = Buffer.from(abc);
    changed[index] ^= index === 14 ? 0x40 : 1;
    assert.equal(parsePeerBinary(changed), null);
  }
  assert.equal(parsePeerBinary(abc.subarray(0, 50)), null);
});

test('screen envelope rejects old conversation, target, run, stream, sequence, edge and detached observer', () => {
  const packet = Buffer.from(abc);
  packet[4] = 1;
  packet.writeUInt16BE(405, 40);
  packet.writeUInt16BE(720, 42);
  const frame = parsePeerBinary(packet);
  assert.ok(frame);
  const owner = { conversationId: 'c1', targetDeviceId: 'android', runId: 'remote-vd-1', streamId: id };
  assert.ok(acceptsPeerPreview(frame, owner, owner, 'android', 0, 720));
  for (const field of Object.keys(owner)) {
    assert.equal(acceptsPeerPreview(frame, owner, { ...owner, [field]: 'old' }, 'android', 0, 720), false);
  }
  assert.equal(acceptsPeerPreview(frame, owner, owner, 'other', 0, 720), false);
  assert.equal(acceptsPeerPreview(frame, owner, owner, 'android', 1, 720), false);
  assert.equal(acceptsPeerPreview(frame, owner, owner, 'android', 0, 480), false);
  assert.equal(acceptsPeerPreview(frame, owner, null, 'android', 0, 720), false);
});

test('poll, SSE and recovery share one claim, revoke before delivery and never execute v1 as legacy', async () => {
  const item = { callId: 'call', tool: 'device_clipboard_write', args: { text: 'ok' }, deadlineAt: 20000 };
  const posted: DeviceCallResultPayload[] = [];
  let calls = 0;
  let clipboard = true;
  const runner = new DeviceToolMailboxRunner({
    appVersion: '1', now: () => 10000, getConsent: () => ({ clipboard, deviceStatus: false, mediaBridge: false }),
    transport: {
      async putCapabilities(req) { assert.ok(!('peerDirect' in req)); },
      async pollCalls() { return [item]; },
      async postCallResult(_id, result) { posted.push(result); },
    },
    executor: { async execute() { calls++; clipboard = false; return { status: 'ok', result: { data: 'private' } }; } },
  });
  await Promise.all([runner.handleCall(item), runner.pollOnce()]);
  await runner.handleCall(item);
  assert.equal(calls, 1);
  assert.equal(posted.length, 1);
  assert.equal(posted[0].status, 'denied');
  clipboard = true;
  for (const requesterDeviceId of [undefined, 'sender']) {
    const replay = normalizeDeviceCallPollItem({ ...item, callId: 'new-' + requesterDeviceId, invocationId, requesterDeviceId });
    assert.ok(replay);
    assert.equal((await runner.handleCall(replay))?.status, 'denied');
  }
  assert.equal(calls, 1);
});
