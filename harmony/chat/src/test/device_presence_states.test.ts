import test from 'node:test';
import assert from 'node:assert/strict';
import {
  normalizeDeviceCapabilitiesSnapshot,
  normalizeDeviceCapabilitiesSnapshots,
  resolveDevicePresenceState,
  devicePresenceLabel,
  sortOnlineDevicesByPresence,
  upsertOnlineDevicePresence,
} from '../main/ets/index.ts';
import type { DeviceCapabilitiesSnapshot } from '../main/ets/index.ts';

test('normalizeDeviceCapabilitiesSnapshot parses pushReachable and defaults omitted field to false', () => {
  const liveSnap = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'dev-mac',
    deviceName: 'MacBook Pro',
    platform: 'macos',
    live: true,
    pushReachable: true,
    updatedAtMs: 5000,
    tools: ['device_status'],
  })!;
  assert.equal(liveSnap.online, true);
  assert.equal(liveSnap.pushReachable, true);
  assert.equal(liveSnap.lastSeenAtMs, 5000);
  assert.equal(resolveDevicePresenceState(liveSnap), 'online');
  assert.equal(devicePresenceLabel(liveSnap), '在线');

  const standbySnap = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'dev-ios',
    deviceName: 'iPhone 18 Pro',
    platform: 'ios',
    live: false,
    pushReachable: true,
    updatedAtMs: 6000,
    tools: ['device_status'],
  })!;
  assert.equal(standbySnap.online, false);
  assert.equal(standbySnap.pushReachable, true);
  assert.equal(resolveDevicePresenceState(standbySnap), 'standby');
  assert.equal(devicePresenceLabel(standbySnap), '待机 · 推送可达');

  const offlineExplicit = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'dev-android',
    deviceName: 'OPPO Find X9',
    platform: 'android',
    live: false,
    pushReachable: false,
    updatedAtMs: 7000,
    tools: [],
  })!;
  assert.equal(offlineExplicit.online, false);
  assert.equal(offlineExplicit.pushReachable, false);
  assert.equal(resolveDevicePresenceState(offlineExplicit), 'offline');
  assert.equal(devicePresenceLabel(offlineExplicit), '离线');

  const legacyOmitted = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'dev-legacy',
    deviceName: 'Old Device',
    platform: 'ios',
    live: false,
    updatedAtMs: 8000,
    tools: [],
  })!;
  assert.equal(legacyOmitted.pushReachable, false);
  assert.equal(resolveDevicePresenceState(legacyOmitted), 'offline');
  assert.equal(devicePresenceLabel(legacyOmitted), '离线');
});

test('sortOnlineDevicesByPresence orders online -> standby -> offline and updatedAtMs descending within each state', () => {
  const snapshots: DeviceCapabilitiesSnapshot[] = normalizeDeviceCapabilitiesSnapshots([
    { deviceId: 'off-new', deviceName: 'Offline Newer', platform: 'android', live: false, pushReachable: false, updatedAtMs: 9000, tools: [] },
    { deviceId: 'st-old', deviceName: 'Standby Older', platform: 'ios', live: false, pushReachable: true, updatedAtMs: 2000, tools: [] },
    { deviceId: 'on-old', deviceName: 'Online Older', platform: 'macos', live: true, pushReachable: false, updatedAtMs: 1000, tools: [] },
    { deviceId: 'off-old', deviceName: 'Offline Older', platform: 'ios', live: false, updatedAtMs: 1000, tools: [] },
    { deviceId: 'st-new', deviceName: 'Standby Newer', platform: 'ios', live: false, pushReachable: true, updatedAtMs: 8000, tools: [] },
    { deviceId: 'on-new', deviceName: 'Online Newer', platform: 'harmony', live: true, pushReachable: true, updatedAtMs: 4000, tools: [] },
  ]);

  const sorted: DeviceCapabilitiesSnapshot[] = sortOnlineDevicesByPresence(snapshots);
  assert.deepEqual(
    sorted.map((d: DeviceCapabilitiesSnapshot): string => d.deviceId),
    ['on-new', 'on-old', 'st-new', 'st-old', 'off-new', 'off-old'],
  );
});

test('upsertOnlineDevicePresence re-sorts list when a device transitions online -> standby -> offline', () => {
  const initial: DeviceCapabilitiesSnapshot[] = sortOnlineDevicesByPresence(normalizeDeviceCapabilitiesSnapshots([
    { deviceId: 'ios-1', deviceName: 'iPhone', platform: 'ios', live: true, pushReachable: true, updatedAtMs: 5000, tools: [] },
    { deviceId: 'mac-1', deviceName: 'Mac', platform: 'macos', live: true, pushReachable: false, updatedAtMs: 4000, tools: [] },
    { deviceId: 'pad-1', deviceName: 'iPad', platform: 'ios', live: false, pushReachable: false, updatedAtMs: 6000, tools: [] },
  ]));
  assert.deepEqual(initial.map((d) => d.deviceId), ['ios-1', 'mac-1', 'pad-1']);

  const standbyUpdate = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'ios-1',
    deviceName: 'iPhone',
    platform: 'ios',
    live: false,
    pushReachable: true,
    updatedAtMs: 7000,
    tools: [],
  })!;
  const afterStandby = upsertOnlineDevicePresence(initial, standbyUpdate);
  assert.deepEqual(afterStandby.map((d) => d.deviceId), ['mac-1', 'ios-1', 'pad-1']);
  assert.equal(resolveDevicePresenceState(afterStandby[1]), 'standby');

  const offlineUpdate = normalizeDeviceCapabilitiesSnapshot({
    deviceId: 'ios-1',
    deviceName: 'iPhone',
    platform: 'ios',
    live: false,
    pushReachable: false,
    updatedAtMs: 5500,
    tools: [],
  })!;
  const afterOffline = upsertOnlineDevicePresence(afterStandby, offlineUpdate);
  assert.deepEqual(afterOffline.map((d) => d.deviceId), ['mac-1', 'pad-1', 'ios-1']);
  assert.equal(resolveDevicePresenceState(afterOffline[2]), 'offline');
});
