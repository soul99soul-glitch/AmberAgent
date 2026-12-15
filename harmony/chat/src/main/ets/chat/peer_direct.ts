// Frozen Peer Direct v1. A Cloud advertisement is never a READY connection.
import type { DeviceCapabilitiesSnapshot } from './device_tool_mailbox.ts';
import { decodeBase64 } from './base64_image_transformer.ts';
import { utf8ByteLength } from './memory_sync.ts';

export interface PeerDirectIdentity {
  v: number;
  spkiSha256: string;
}

export const peerPlatformSupported = (platform: string): boolean =>
  platform === 'ios' || platform === 'android';

const uuidV4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const validId = (s: string): boolean => typeof s === 'string' && /^[^\u0000-\u001f\u007f]{1,128}$/.test(s);
const validPin = (pin: string): boolean => typeof pin === 'string' && /^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=$/.test(pin);

// Input must be the validated leaf public key, encoded as DER SubjectPublicKeyInfo.
// id-ecPublicKey + prime256v1 + uncompressed point. Never hash a point or certificate.
const p256Header = [48,89,48,19,6,7,42,134,72,206,61,2,1,6,8,42,134,72,206,61,3,1,7,3,66,0,4];

export const matchesPeerSpki = (
  spki: Uint8Array, pin: string, sha256: (bytes: Uint8Array) => Uint8Array,
): boolean => {
  if (!validPin(pin) || spki.length !== 91 || !p256Header.every((b: number, i: number) => spki[i] === b)) return false;
  const digest = sha256(spki);
  const expected = decodeBase64(pin);
  return digest.length === 32 && expected.every((b: number, i: number) => b === digest[i]);
};

// Only an authenticated, marked full GET may supply advertised pins. A client without
// a registered key can use this for display, never as a trust store.
export const attachPeerAdvertisements = (
  devices: DeviceCapabilitiesSnapshot[], identities: (PeerDirectIdentity | null | undefined)[], selfId: string,
): boolean => {
  if (devices.length !== identities.length || !validId(selfId)) return false;
  const ids = new Set<string>();
  const pins = new Set<string>();
  for (let i = 0; i < devices.length; i++) {
    const id = devices[i].deviceId;
    if (!validId(id) || ids.has(id)) return false;
    ids.add(id);
    const identity = identities[i];
    if (identity === undefined || identity === null) continue;
    if (identity.v !== 1 || Object.keys(identity).length !== 2 || !validPin(identity.spkiSha256)
      || pins.has(identity.spkiSha256)) return false;
    pins.add(identity.spkiSha256);
  }
  if (!ids.has(selfId)) return false;
  for (let i = 0; i < devices.length; i++) {
    const identity = identities[i];
    if (identity && devices[i].deviceId !== selfId && peerPlatformSupported(devices[i].platform)) {
      devices[i].peerDirect = identity;
    }
  }
  return true;
};

export type DeviceRoute = 'cloud' | 'push' | 'offline';

export const deviceCloudRoute = (device: DeviceCapabilitiesSnapshot): DeviceRoute => {
  if (device.online === true) return 'cloud';
  return device.pushReachable === true ? 'push' : 'offline';
};

export interface PeerPreviewOwner {
  conversationId: string;
  targetDeviceId: string;
  runId: string;
  streamId: string;
}

export interface PeerBinaryFrame {
  kind: number;
  id: string;
  seq: number;
  value: number;
  width: number;
  height: number;
  payload: Uint8Array;
}

// Parse the bounded APD1 envelope before allocating/decoding any image or writing a chunk.
export const parsePeerBinary = (data: Uint8Array): PeerBinaryFrame | null => {
  if (data.length < 49 || data.length > 48 + 524288) return null;
  const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
  if (view.getUint32(0) !== 0x41504431 || data[5] !== 0 || view.getUint16(6) !== 48 ||
    view.getUint32(44) !== 0 || view.getUint32(36) !== data.length - 48) return null;
  let id = '';
  for (let i = 8; i < 24; i++) {
    if (i === 12 || i === 14 || i === 16 || i === 18) id += '-';
    id += data[i].toString(16).padStart(2, '0');
  }
  const kind = data[4];
  const seq = view.getUint32(24);
  const value = view.getUint32(28) * 4294967296 + view.getUint32(32);
  const width = view.getUint16(40);
  const height = view.getUint16(42);
  if (!uuidV4.test(id) || seq === 0 || !Number.isSafeInteger(value)) return null;
  if (kind === 1) {
    if (width === 0 || height === 0 || Math.max(width, height) > 1280) return null;
  } else if (kind === 2) {
    if (width !== 0 || height !== 0 || data.length > 48 + 65536 || value !== (seq - 1) * 65536 ||
      value + data.length - 48 > 536870912) return null;
  } else return null;
  return { kind, id, seq, value, width, height, payload: data.subarray(48) };
};

export const acceptsPeerPreview = (
  frame: PeerBinaryFrame, subscribed: PeerPreviewOwner, visible: PeerPreviewOwner | null,
  authenticatedDeviceId: string, lastSeq: number, maxEdge: number,
): boolean => visible !== null && frame.kind === 1 && frame.seq > lastSeq &&
  maxEdge >= 360 && maxEdge <= 1280 && Math.max(frame.width, frame.height) <= maxEdge &&
  validId(subscribed.conversationId) && validId(subscribed.targetDeviceId) && validId(subscribed.runId) &&
  subscribed.conversationId === visible.conversationId && subscribed.targetDeviceId === authenticatedDeviceId &&
  subscribed.targetDeviceId === visible.targetDeviceId && subscribed.runId === visible.runId &&
  subscribed.streamId === visible.streamId && frame.id === subscribed.streamId;

export interface PeerProgress {
  type: string;
  invocationId: string;
  stage: string;
  runId?: string;
}

// This flat frame is the only control message that may introduce a preview run before completion.
export const parsePeerProgress = (text: string, invocationId: string): PeerProgress | null => {
  if (text.length > 131072 || utf8ByteLength(text) > 131072 || !uuidV4.test(invocationId)) return null;
  try {
    const frame = JSON.parse(text) as PeerProgress;
    if (!frame || frame.type !== 'rpc.progress' || frame.invocationId !== invocationId ||
      (frame.stage !== 'accepted' && frame.stage !== 'running')) return null;
    if (frame.runId !== undefined && (frame.stage !== 'running' || !validId(frame.runId))) return null;
    // JSON.parse collapses duplicate keys. Count the actual string keys, including escaped spellings.
    const count = frame.runId === undefined ? 3 : 4;
    if (Object.keys(frame).length !== count || (text.match(/"(?:[^"\\]|\\.)*"\s*:/g) ?? []).length !== count) return null;
    return frame;
  } catch (_e) {
    return null;
  }
};
