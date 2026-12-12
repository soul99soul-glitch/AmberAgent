// gateway_slots.ts — 鸿蒙「Mac + 云端」独立双槽位配对存储、无损迁移与三端宿主路由纯逻辑
// 严格遵循 ArkTS strict mode：无 any/unknown、无未声明类型对象字面量、零 SDK 依赖。

import type { KeyValueStore } from './kv_store.ts';
import type { CloudExecutionTarget } from './cloud_dialogue_contract.ts';

export type RemoteGatewaySlot = 'mac' | 'cloud';
export type ActiveDialogueHost = CloudExecutionTarget;

export const MAC_GATEWAY_SLOT_KEY: string = 'mac_gateway_slot_v2';
export const CLOUD_GATEWAY_SLOT_KEY: string = 'cloud_gateway_slot_v2';
export const ACTIVE_DIALOGUE_HOST_KEY: string = 'active_dialogue_host_v2';
export const LEGACY_GATEWAY_CONNECTION_KEY: string = 'mac_gateway_connection_v1';
export const LEGACY_CLOUD_DIALOGUE_ENABLED_KEY: string = 'mac_gateway_cloud_dialogue_enabled_v1';
const LEGACY_MIGRATED_KEY: string = 'mac_gateway_legacy_migrated_v2';
const storageWrites: WeakMap<KeyValueStore, Promise<void>> = new WeakMap<KeyValueStore, Promise<void>>();

export interface GatewaySlotConnection {
  gatewayId: string;
  name: string;
  addrs: string[];
  port: number;
  fingerprint: string;
  deviceId: string;
  token: string;
  slot?: RemoteGatewaySlot;
}

export interface GatewaySlotClassificationHint {
  gatewayId?: string;
  name?: string;
  addrs?: string[];
  port?: number;
  slot?: RemoteGatewaySlot;
  hasMemoryRev?: boolean;
  hasHealth?: boolean;
}

export interface DualSlotGatewayConfig {
  mac: GatewaySlotConnection | null;
  cloud: GatewaySlotConnection | null;
  activeHost: ActiveDialogueHost;
  migratedLegacy: boolean;
}

export const gatewaySlotStorageKey = (slot: RemoteGatewaySlot): string =>
  slot === 'cloud' ? CLOUD_GATEWAY_SLOT_KEY : MAC_GATEWAY_SLOT_KEY;

export const gatewaySlotDisplayName = (slot: RemoteGatewaySlot): string =>
  slot === 'cloud' ? '云端' : 'Mac';

const isPrivateOrLanAddress = (raw: string): boolean => {
  const host: string = raw.trim().toLowerCase();
  if (host.length === 0) return true;
  if (host === 'localhost' || host.endsWith('.local') || host.endsWith('.lan') || host.endsWith('.home')) {
    return true;
  }
  if (host === '::1' || /^fe[89ab][0-9a-f]:/.test(host) || /^f[cd][0-9a-f]{2}:/.test(host)) {
    return true;
  }
  const ipv4: RegExpMatchArray | null = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
  if (ipv4 === null) return !host.includes('.') && !host.includes(':');
  const a: number = Number.parseInt(ipv4[1], 10);
  const b: number = Number.parseInt(ipv4[2], 10);
  if (a === 10 || a === 127) return true;
  if (a === 192 && b === 168) return true;
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 100 && b >= 64 && b <= 127) return true; // Tailscale / CGNAT
  if (a === 169 && b === 254) return true;
  return false;
};

/**
 * 根据网关特征判定配对目标属于 `mac` 槽位还是 `cloud` 槽位。
 * 优先级：显式 slot 标记 > status 特征 > 名称/ID 特征 > 地址特征（.local/LAN 偏 Mac，纯公网偏云端）。
 */
export const classifyGatewaySlot = (hint: GatewaySlotClassificationHint): RemoteGatewaySlot => {
  if (hint.slot === 'mac' || hint.slot === 'cloud') {
    return hint.slot;
  }
  if (hint.hasMemoryRev === true) return 'cloud';
  if (hint.hasHealth === true) return 'mac';
  const nameLower: string = (hint.name ?? '').trim().toLowerCase();
  const idLower: string = (hint.gatewayId ?? '').trim().toLowerCase();
  const combined: string = `${nameLower} ${idLower}`;

  if (
    combined.indexOf('amberd') >= 0
    || combined.indexOf('cloud') >= 0
    || combined.indexOf('云端') >= 0
    || combined.indexOf('云服务器') >= 0
    || combined.indexOf('tencent') >= 0
    || combined.indexOf('daemon') >= 0
  ) {
    return 'cloud';
  }
  if (
    combined.indexOf('mac') >= 0
    || combined.indexOf('imac') >= 0
    || combined.indexOf('macbook') >= 0
    || combined.indexOf('darwin') >= 0
  ) {
    return 'mac';
  }

  const addrs: string[] = Array.isArray(hint.addrs) ? hint.addrs : [];
  if (addrs.length > 0) {
    let anyLocalDot: boolean = false;
    let allPublic: boolean = true;
    for (let i: number = 0; i < addrs.length; i++) {
      const addr: string = addrs[i].trim().toLowerCase();
      if (addr.endsWith('.local')) anyLocalDot = true;
      if (isPrivateOrLanAddress(addr)) allPublic = false;
    }
    if (anyLocalDot) return 'mac';
    if (allPublic) return 'cloud';
  }
  return 'mac';
};

export const normalizeGatewaySlotConnection = (
  raw: Partial<GatewaySlotConnection> | null | undefined,
  forcedSlot?: RemoteGatewaySlot,
): GatewaySlotConnection | null => {
  if (raw === null || raw === undefined || typeof raw !== 'object') return null;
  const gatewayId: string = typeof raw.gatewayId === 'string' ? raw.gatewayId.trim() : '';
  const name: string = typeof raw.name === 'string' ? raw.name.trim() : '';
  const addrs: string[] = Array.isArray(raw.addrs)
    ? raw.addrs.filter((a: string): boolean => typeof a === 'string' && a.trim().length > 0)
    : [];
  const port: number = typeof raw.port === 'number' && Number.isFinite(raw.port) && raw.port > 0 && raw.port <= 65535
    ? Math.floor(raw.port)
    : 0;
  const fingerprint: string = typeof raw.fingerprint === 'string' ? raw.fingerprint.trim() : '';
  const deviceId: string = typeof raw.deviceId === 'string' ? raw.deviceId.trim() : '';
  const token: string = typeof raw.token === 'string' ? raw.token.trim() : '';
  if (addrs.length === 0 || port <= 0 || fingerprint.length === 0 || token.length === 0) {
    return null;
  }
  const slot: RemoteGatewaySlot = forcedSlot ?? (raw.slot === 'mac' || raw.slot === 'cloud'
    ? raw.slot
    : classifyGatewaySlot({ gatewayId, name, addrs, port }));
  return {
    gatewayId,
    name: name.length > 0 ? name : (slot === 'cloud' ? '云端终端' : 'Mac'),
    addrs,
    port,
    fingerprint,
    deviceId,
    token,
    slot,
  };
};

const parseStoredSlotConnection = (
  raw: string | null,
  forcedSlot?: RemoteGatewaySlot,
): GatewaySlotConnection | null => {
  if (raw === null || raw.trim().length === 0) return null;
  try {
    const parsed: Partial<GatewaySlotConnection> = JSON.parse(raw) as Partial<GatewaySlotConnection>;
    return normalizeGatewaySlotConnection(parsed, forcedSlot);
  } catch (_e) {
    return null;
  }
};

export const parseActiveDialogueHost = (raw: string | null): ActiveDialogueHost | null => {
  if (raw === 'local' || raw === 'mac' || raw === 'cloud') return raw;
  return null;
};

export const resolveEffectiveDialogueHost = (
  preferred: ActiveDialogueHost,
  mac: GatewaySlotConnection | null,
  cloud: GatewaySlotConnection | null,
): ActiveDialogueHost => {
  if (preferred === 'mac' && mac !== null) return 'mac';
  if (preferred === 'cloud' && cloud !== null) return 'cloud';
  return 'local';
};

export const connectionForDialogueHost = (
  config: DualSlotGatewayConfig,
  host?: ActiveDialogueHost,
): GatewaySlotConnection | null => {
  const target: ActiveDialogueHost = host ?? config.activeHost;
  if (target === 'mac') return config.mac;
  if (target === 'cloud') return config.cloud;
  return null;
};

export const primaryRemoteConnection = (config: DualSlotGatewayConfig): GatewaySlotConnection | null => {
  if (config.activeHost === 'mac' && config.mac !== null) return config.mac;
  if (config.activeHost === 'cloud' && config.cloud !== null) return config.cloud;
  return config.cloud ?? config.mac;
};

export const nextCycledDialogueHost = (
  current: ActiveDialogueHost,
  macPaired: boolean,
  cloudPaired: boolean,
): ActiveDialogueHost => {
  const order: ActiveDialogueHost[] = ['local'];
  if (cloudPaired) order.push('cloud');
  if (macPaired) order.push('mac');
  if (order.length <= 1) return 'local';
  const idx: number = order.indexOf(current);
  if (idx < 0) return order[0];
  return order[(idx + 1) % order.length];
};

export const sameGatewaySlotPairing = (
  current: GatewaySlotConnection | null,
  source: GatewaySlotConnection,
): boolean => current !== null && current.gatewayId === source.gatewayId
  && current.deviceId === source.deviceId && current.fingerprint === source.fingerprint && current.token === source.token;

type LegacySlotProbe = (conn: GatewaySlotConnection) => Promise<RemoteGatewaySlot | null>;

const withGatewayStorage = <T>(kv: KeyValueStore, action: () => Promise<T>): Promise<T> => {
  const previous: Promise<void> = storageWrites.get(kv) ?? Promise.resolve();
  const run: Promise<T> = previous.then(action);
  storageWrites.set(kv, run.then((): void => {}, (): void => {}));
  return run;
};

/**
 * 旧键只迁移一次，之后作为旧版本可读的镜像。
 */
const readGatewayStorage = async (kv: KeyValueStore, probe?: LegacySlotProbe): Promise<DualSlotGatewayConfig> => {
  const rawMac: string | null = await kv.get(MAC_GATEWAY_SLOT_KEY);
  const rawCloud: string | null = await kv.get(CLOUD_GATEWAY_SLOT_KEY);
  const rawHost: string | null = await kv.get(ACTIVE_DIALOGUE_HOST_KEY);
  let mac: GatewaySlotConnection | null = parseStoredSlotConnection(rawMac, 'mac');
  let cloud: GatewaySlotConnection | null = parseStoredSlotConnection(rawCloud, 'cloud');
  let migratedLegacy: boolean = false;

  let activeHost: ActiveDialogueHost | null = parseActiveDialogueHost(rawHost);
  // 槽位已迁移的旧版本仍写过明文镜像，首读也要让存储层密封它。
  const rawLegacy: string | null = await kv.get(LEGACY_GATEWAY_CONNECTION_KEY);
  if (await kv.get(LEGACY_MIGRATED_KEY) !== 'true') {
    const guess: GatewaySlotConnection | null = parseStoredSlotConnection(rawLegacy);
    if (rawLegacy !== null && guess !== null) {
      const record: Partial<GatewaySlotConnection> = JSON.parse(rawLegacy) as Partial<GatewaySlotConnection>;
      const tagged: RemoteGatewaySlot | undefined = record.slot === 'mac' || record.slot === 'cloud' ? record.slot : undefined;
      let slot: RemoteGatewaySlot;
      if (sameGatewaySlotPairing(mac, guess)) slot = 'mac';
      else if (sameGatewaySlotPairing(cloud, guess)) slot = 'cloud';
      else slot = tagged ?? await probe?.(guess) ?? guess.slot ?? 'mac';
      const stored: string | null = slot === 'mac' ? rawMac : rawCloud;
      const empty: boolean = stored === null || stored.length === 0;
      if (empty) {
        guess.slot = slot;
        if (slot === 'mac') mac = guess;
        else cloud = guess;
        migratedLegacy = true;
      }
      const legacyEnabled: boolean = (await kv.get(LEGACY_CLOUD_DIALOGUE_ENABLED_KEY)) === 'true';
      activeHost = activeHost ?? (legacyEnabled ? slot : 'local');
      try {
        if (empty) await kv.put(gatewaySlotStorageKey(slot), rawLegacy);
        if (parseActiveDialogueHost(rawHost) === null) await kv.put(ACTIVE_DIALOGUE_HOST_KEY, activeHost);
        await kv.put(LEGACY_MIGRATED_KEY, 'true');
      } catch (_e) {
        // 保留旧记录，允许后续读取补完迁移。
      }
    }
  }
  return {
    mac,
    cloud,
    activeHost: resolveEffectiveDialogueHost(activeHost ?? 'local', mac, cloud),
    migratedLegacy,
  };
};

export const loadDualSlotGatewayConfig = (kv: KeyValueStore, probe?: LegacySlotProbe): Promise<DualSlotGatewayConfig> =>
  withGatewayStorage(kv, (): Promise<DualSlotGatewayConfig> => readGatewayStorage(kv, probe));

const writeLegacyGatewayMirror = async (kv: KeyValueStore, cfg: DualSlotGatewayConfig): Promise<void> => {
  const conn: GatewaySlotConnection | null = primaryRemoteConnection(cfg);
  if (conn === null) {
    await kv.delete(LEGACY_GATEWAY_CONNECTION_KEY);
    await kv.delete(LEGACY_CLOUD_DIALOGUE_ENABLED_KEY);
  } else {
    await kv.put(LEGACY_GATEWAY_CONNECTION_KEY, JSON.stringify(conn));
    await kv.put(LEGACY_CLOUD_DIALOGUE_ENABLED_KEY, cfg.activeHost !== 'local' ? 'true' : 'false');
  }
};

export const saveGatewaySlotConnection = async (
  kv: KeyValueStore,
  slot: RemoteGatewaySlot,
  conn: GatewaySlotConnection,
): Promise<GatewaySlotConnection> => withGatewayStorage(kv, async (): Promise<GatewaySlotConnection> => {
  const cfg: DualSlotGatewayConfig = await readGatewayStorage(kv);
  const normalized: GatewaySlotConnection = {
    gatewayId: conn.gatewayId,
    name: conn.name,
    addrs: conn.addrs.slice(),
    port: conn.port,
    fingerprint: conn.fingerprint,
    deviceId: conn.deviceId,
    token: conn.token,
    slot,
  };
  await kv.put(gatewaySlotStorageKey(slot), JSON.stringify(normalized));
  await kv.put(LEGACY_MIGRATED_KEY, 'true');
  if (slot === 'mac') cfg.mac = normalized;
  else cfg.cloud = normalized;
  await writeLegacyGatewayMirror(kv, cfg);
  return normalized;
});

export const saveActiveDialogueHost = async (
  kv: KeyValueStore,
  host: ActiveDialogueHost,
): Promise<ActiveDialogueHost> => withGatewayStorage(kv, async (): Promise<ActiveDialogueHost> => {
  const cfg: DualSlotGatewayConfig = await readGatewayStorage(kv);
  const effective: ActiveDialogueHost = resolveEffectiveDialogueHost(host, cfg.mac, cfg.cloud);
  await kv.put(ACTIVE_DIALOGUE_HOST_KEY, effective);
  cfg.activeHost = effective;
  await writeLegacyGatewayMirror(kv, cfg);
  return effective;
});

export interface RemoveGatewaySlotResult {
  removedGatewayIds: string[];
  remaining: DualSlotGatewayConfig;
  removed: boolean;
}

export const removeGatewaySlotConnection = async (
  kv: KeyValueStore,
  slot?: RemoteGatewaySlot,
  expected?: GatewaySlotConnection,
): Promise<RemoveGatewaySlotResult> => withGatewayStorage(kv, async (): Promise<RemoveGatewaySlotResult> => {
  const before: DualSlotGatewayConfig = await readGatewayStorage(kv);
  const removedGatewayIds: string[] = [];

  if (slot === undefined) {
    if (before.mac !== null && before.mac.gatewayId.length > 0) removedGatewayIds.push(before.mac.gatewayId);
    if (before.cloud !== null && before.cloud.gatewayId.length > 0) removedGatewayIds.push(before.cloud.gatewayId);
    const remaining: DualSlotGatewayConfig = { mac: null, cloud: null, activeHost: 'local', migratedLegacy: false };
    await kv.put(LEGACY_MIGRATED_KEY, 'true');
    await writeLegacyGatewayMirror(kv, remaining);
    await kv.delete(MAC_GATEWAY_SLOT_KEY);
    await kv.delete(CLOUD_GATEWAY_SLOT_KEY);
    await kv.delete(ACTIVE_DIALOGUE_HOST_KEY);
    return { removed: true, removedGatewayIds, remaining };
  }

  const targetConn: GatewaySlotConnection | null = slot === 'cloud' ? before.cloud : before.mac;
  if (expected !== undefined && !sameGatewaySlotPairing(targetConn, expected)) {
    return { removed: false, removedGatewayIds, remaining: before };
  }
  if (targetConn !== null && targetConn.gatewayId.length > 0) {
    removedGatewayIds.push(targetConn.gatewayId);
  }
  const nextMac: GatewaySlotConnection | null = slot === 'mac' ? null : before.mac;
  const nextCloud: GatewaySlotConnection | null = slot === 'cloud' ? null : before.cloud;
  const nextHost: ActiveDialogueHost = before.activeHost === slot
    ? 'local'
    : resolveEffectiveDialogueHost(before.activeHost, nextMac, nextCloud);

  const remaining: DualSlotGatewayConfig = {
    mac: nextMac,
    cloud: nextCloud,
    activeHost: nextHost,
    migratedLegacy: false,
  };
  await kv.put(LEGACY_MIGRATED_KEY, 'true');
  await kv.delete(gatewaySlotStorageKey(slot));
  await kv.put(ACTIVE_DIALOGUE_HOST_KEY, nextHost);
  await writeLegacyGatewayMirror(kv, remaining);
  return { removed: targetConn !== null, removedGatewayIds, remaining };
});
