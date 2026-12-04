// DeviceToolMailboxRuntime.ets — 鸿蒙端侧 DeviceToolMailbox 执行器与生命周期调度（对齐 device-tool/1）
//
// 挂载到云端槽位（cloud）连接：
// - 用户授权开关持久化至 KV（device_tool_mailbox_consent_v1），默认全部关闭（克制）；
// - 前台或云端槽位配对/开启任一授权时自动启动长轮询（GET /v2/devices/self/calls?wait=25），防并发双轮询；
// - 退后台或云端解绑时立刻停止轮询，绝不后台空转耗电；
// - 暴露 3 组安全工具：
//   1. deviceStatus -> device_status（电量、充电状态、网络类型、机型名、前台状态）
//   2. clipboard    -> device_clipboard_read / device_clipboard_write（复用鸿蒙 pasteboard，失败优雅降级）
//   3. mediaBridge  -> 仅可查询和读取 Amber 托管的图片

import { batteryInfo, deviceInfo } from '@kit.BasicServicesKit';
import { bundleManager } from '@kit.AbilityKit';
import { connection } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  KeyValueStore, JsonObject, JsonValue, ManagedFileEntity,
  DeviceToolConsentState, DeviceToolExecutionOutcome, DeviceToolExecutorPort,
  DeviceToolMailboxTransport, DeviceCapabilitiesRegisterRequest, DeviceCallPollItem,
  DeviceCallResultPayload,
} from '@amber/chat-domain';
import {
  DEVICE_TOOL_MAILBOX_CONSENT_KEY,
  FILE_FOLDERS_CHAT_IMAGES,
  FILE_FOLDERS_IMAGES,
  defaultDeviceToolConsent,
  normalizeDeviceToolConsent,
  hasAnyDeviceToolConsentEnabled,
  DeviceToolMailboxRunner,
  estimateBase64DecodedBytes,
} from '@amber/chat-domain';
import { resolveChatKvStore, resolveFilesRepository } from './ChatKvStoreProvider.ets';
import { createEntryClipboardPort } from './EntryLocalToolPorts.ets';
import { compressImageAsDataUrl } from './ImageCompress.ets';
import {
  MacGatewayClient,
  MacGatewayError,
  clearRevokedGatewayPairing,
  loadGatewayConnectionForSlot,
  type MacGatewayConnection,
  type AmberRelayItemMeta,
} from './MacGatewayClient.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.DeviceMailbox';
const MAX_MEDIA_THUMBNAIL_BYTES: number = 2 * 1024 * 1024;
const DEFAULT_MEDIA_LATEST_LIMIT: number = 5;
const MAX_MEDIA_LATEST_LIMIT: number = 10;
export const DEFAULT_CLIPBOARD_READ_MAX_CHARS: number = 4000;
export const MAX_CLIPBOARD_READ_CHARS: number = 16000;
export const MAX_CLIPBOARD_WRITE_CHARS: number = 16000;

export interface ClipboardReadClipped {
  text: string;
  length: number;
  totalLength: number;
  truncated: boolean;
  maxChars: number;
}

export const resolveClipboardReadMaxChars = (args: JsonObject): number => {
  const rawMax: number = args['maxChars'] !== undefined
    ? readIntField(args, 'maxChars', DEFAULT_CLIPBOARD_READ_MAX_CHARS)
    : readIntField(args, 'max_chars', DEFAULT_CLIPBOARD_READ_MAX_CHARS);
  if (rawMax < 1) return 1;
  if (rawMax > MAX_CLIPBOARD_READ_CHARS) return MAX_CLIPBOARD_READ_CHARS;
  return rawMax;
};

export const clipClipboardReadText = (text: string, maxChars: number): ClipboardReadClipped => {
  const limit: number = Math.max(1, Math.min(MAX_CLIPBOARD_READ_CHARS, Math.floor(maxChars)));
  let end: number = 0;
  for (let count = 0; count < limit && end < text.length; count++) {
    end += (text.codePointAt(end) ?? 0) > 0xffff ? 2 : 1;
  }
  const clipped: string = text.slice(0, end);
  return {
    text: clipped,
    length: clipped.length,
    totalLength: text.length,
    truncated: end < text.length,
    maxChars: limit,
  };
};

export const validateClipboardWriteText = (text: string): string | null => {
  if (text.length === 0) return 'empty_text';
  if (text.length > MAX_CLIPBOARD_WRITE_CHARS) return 'clipboard_text_too_large';
  return null;
};

const readAppVersion = (): string => {
  try {
    const info: bundleManager.BundleInfo = bundleManager.getBundleInfoForSelfSync(
      bundleManager.BundleFlag.GET_BUNDLE_INFO_DEFAULT,
    );
    return info.versionName.trim().length > 0 ? info.versionName.trim() : '1.0.0';
  } catch (_e) {
    return '1.0.0';
  }
};

const readNetworkType = (): string => {
  try {
    const net: connection.NetHandle = connection.getDefaultNetSync();
    if (net.netId <= 0) return 'offline';
    const caps: connection.NetCapabilities = connection.getNetCapabilitiesSync(net);
    const bearers: Array<connection.NetBearType> = caps.bearerTypes;
    if (bearers.indexOf(connection.NetBearType.BEARER_WIFI) >= 0) return 'wifi';
    if (bearers.indexOf(connection.NetBearType.BEARER_CELLULAR) >= 0) return 'cellular';
    if (bearers.indexOf(connection.NetBearType.BEARER_BLUETOOTH) >= 0) return 'bluetooth';
    return bearers.length > 0 ? 'other' : 'offline';
  } catch (_e) {
    return 'unknown';
  }
};

const isAppForeground = (): boolean => AppStorage.get<boolean>('appBackgrounded') !== true;

const readStringField = (obj: JsonObject, key: string): string => {
  const val: JsonValue | undefined = obj[key];
  return typeof val === 'string' ? val : '';
};

const readBoolField = (obj: JsonObject, key: string): boolean => {
  const val: JsonValue | undefined = obj[key];
  if (typeof val === 'boolean') return val;
  if (typeof val === 'string') return val.trim().toLowerCase() === 'true';
  return false;
};

const readIntField = (obj: JsonObject, key: string, fallback: number): number => {
  const val: JsonValue | undefined = obj[key];
  if (typeof val === 'number' && Number.isFinite(val)) return Math.floor(val);
  return fallback;
};

const resolveAbsoluteManagedImagePath = (image: ManagedFileEntity): string | null => {
  const ctx: Context | undefined = AppStorage.get<Context>('abilityContext');
  if (ctx === undefined) return null;
  const path: string = image.relativePath;
  if (!path.startsWith(`${FILE_FOLDERS_CHAT_IMAGES}/`) && !path.startsWith(`${FILE_FOLDERS_IMAGES}/`)) return null;
  if (path.split('/').includes('..') || !image.mimeType.startsWith('image/')) return null;
  return `${ctx.filesDir}/${path}`;
};

export const loadDeviceToolConsent = async (kv: KeyValueStore): Promise<DeviceToolConsentState> => {
  try {
    const raw: string | null = await kv.get(DEVICE_TOOL_MAILBOX_CONSENT_KEY);
    if (raw === null || raw.trim().length === 0) return defaultDeviceToolConsent();
    const parsed: Partial<DeviceToolConsentState> = JSON.parse(raw) as Partial<DeviceToolConsentState>;
    return normalizeDeviceToolConsent(parsed);
  } catch (_e) {
    return defaultDeviceToolConsent();
  }
};

export const saveDeviceToolConsent = async (
  kv: KeyValueStore,
  consent: DeviceToolConsentState,
): Promise<DeviceToolConsentState> => {
  const normalized: DeviceToolConsentState = normalizeDeviceToolConsent(consent);
  await kv.put(DEVICE_TOOL_MAILBOX_CONSENT_KEY, JSON.stringify(normalized));
  return normalized;
};

class HarmonyDeviceToolExecutor implements DeviceToolExecutorPort {
  private client: MacGatewayClient;
  private mediaAllowed: () => boolean;

  constructor(client: MacGatewayClient, mediaAllowed: () => boolean) {
    this.client = client;
    this.mediaAllowed = mediaAllowed;
  }

  async execute(tool: string, args: JsonObject, deadlineAt: number): Promise<DeviceToolExecutionOutcome> {
    if (!isAppForeground()) return { status: 'device_locked', result: { error: 'app_not_foreground' } };
    if (tool === 'device_status') {
      return this.executeDeviceStatus();
    }
    if (tool === 'device_clipboard_read') {
      return await this.executeClipboardRead(args);
    }
    if (tool === 'device_clipboard_write') {
      return await this.executeClipboardWrite(args);
    }
    if (tool === 'device_media_search' || tool === 'device_media_latest' || tool === 'device_media_read') {
      return await this.executeMedia(tool, args, deadlineAt);
    }
    return { status: 'unsupported', result: { error: `unsupported_tool:${tool}` } };
  }

  private executeDeviceStatus(): DeviceToolExecutionOutcome {
    let batteryPercent: number = -1;
    let charging: boolean = false;
    try {
      batteryPercent = batteryInfo.batterySOC;
      const cs: batteryInfo.BatteryChargeState = batteryInfo.chargingStatus;
      charging = cs === batteryInfo.BatteryChargeState.ENABLE || cs === batteryInfo.BatteryChargeState.FULL;
    } catch (_e) {
      batteryPercent = -1;
    }
    let deviceName: string = 'HarmonyOS';
    try {
      deviceName = deviceInfo.marketName || deviceInfo.productModel || 'HarmonyOS';
    } catch (_e) {
      deviceName = 'HarmonyOS';
    }
    const payload: JsonObject = {
      platform: 'harmony',
      deviceName,
      batteryPercent,
      charging,
      network: readNetworkType(),
      foreground: isAppForeground(),
      sampledAtMs: Date.now(),
    };
    return { status: 'ok', result: payload };
  }

  private async executeClipboardRead(args: JsonObject): Promise<DeviceToolExecutionOutcome> {
    if (!isAppForeground()) {
      return {
        status: 'device_locked',
        result: { error: 'app_not_foreground', message: '鸿蒙仅支持应用在前台时读取剪贴板' },
      };
    }
    try {
      const text: string = await createEntryClipboardPort().readText();
      const maxChars: number = resolveClipboardReadMaxChars(args);
      const clipped: ClipboardReadClipped = clipClipboardReadText(text, maxChars);
      return {
        status: 'ok',
        result: {
          text: clipped.text,
          length: clipped.length,
          totalLength: clipped.totalLength,
          truncated: clipped.truncated,
          maxChars: clipped.maxChars,
        },
      };
    } catch (e) {
      return {
        status: 'error',
        result: { error: 'clipboard_read_failed', message: e instanceof Error ? e.message : String(e) },
      };
    }
  }

  private async executeClipboardWrite(args: JsonObject): Promise<DeviceToolExecutionOutcome> {
    const text: string = readStringField(args, 'text');
    const validationErr: string | null = validateClipboardWriteText(text);
    if (validationErr === 'empty_text') {
      return { status: 'error', result: { error: 'empty_text', message: '写入剪贴板的文本不能为空' } };
    }
    if (validationErr === 'clipboard_text_too_large') {
      return {
        status: 'error',
        result: {
          error: 'clipboard_text_too_large',
          message: `写入剪贴板的文本超过长度上限（${MAX_CLIPBOARD_WRITE_CHARS} 字符）`,
          maxChars: MAX_CLIPBOARD_WRITE_CHARS,
          length: text.length,
        },
      };
    }
    try {
      await createEntryClipboardPort().writeText(text);
      return { status: 'ok', result: { written: true, length: text.length } };
    } catch (e) {
      return {
        status: 'error',
        result: { error: 'clipboard_write_failed', message: e instanceof Error ? e.message : String(e) },
      };
    }
  }

  private async uploadManagedImage(image: ManagedFileEntity, deadlineAt: number): Promise<string | null> {
    const path: string | null = resolveAbsoluteManagedImagePath(image);
    if (path === null || !this.mediaAllowed()) return null;
    const url: string = await compressImageAsDataUrl(path, false);
    const comma: number = url.indexOf(',');
    const semi: number = url.indexOf(';');
    if (semi < 0 || comma < semi) return null;
    const dataBase64: string = url.substring(comma + 1);
    if (!this.mediaAllowed() || (deadlineAt > 0 && Date.now() >= deadlineAt)
      || estimateBase64DecodedBytes(dataBase64) > MAX_MEDIA_THUMBNAIL_BYTES) return null;
    const relay: AmberRelayItemMeta = await this.client.createRelayItem({
      kind: 'image',
      mimeType: url.substring(5, semi),
      dataBase64,
    });
    return relay.id;
  }

  private async executeMedia(tool: string, args: JsonObject, deadlineAt: number): Promise<DeviceToolExecutionOutcome> {
    const limit: number = Math.max(1, Math.min(MAX_MEDIA_LATEST_LIMIT, readIntField(args, 'limit', DEFAULT_MEDIA_LATEST_LIMIT)));
    const uploadThumbnail: boolean = readBoolField(args, 'uploadThumbnail') || readBoolField(args, 'includeThumbnail');
    try {
      const repo = resolveFilesRepository();
      const chatImages: ManagedFileEntity[] = await repo.listByFolder(FILE_FOLDERS_CHAT_IMAGES);
      const genImages: ManagedFileEntity[] = await repo.listByFolder(FILE_FOLDERS_IMAGES);
      if (!this.mediaAllowed()) return { status: 'denied', result: { error: 'media_access_revoked' } };
      const merged: ManagedFileEntity[] = chatImages.concat(genImages).filter(
        (image: ManagedFileEntity): boolean => resolveAbsoluteManagedImagePath(image) !== null,
      );
      if (tool === 'device_media_read') {
        const id: string = (readStringField(args, 'id') || readStringField(args, 'path') || readStringField(args, 'uri')).trim();
        const selected: ManagedFileEntity | undefined = merged.find((image: ManagedFileEntity): boolean => `${image.id}` === id);
        if (selected === undefined) return { status: 'error', result: { error: 'managed_image_not_found' } };
        const relayId: string | null = await this.uploadManagedImage(selected, deadlineAt);
        if (relayId === null) return { status: 'error', result: { error: 'media_unavailable' } };
        return { status: 'ok', result: { id, relayId, filename: selected.displayName } };
      }
      const type: string = readStringField(args, 'type').trim().toLowerCase();
      if (type.length > 0 && type !== 'images' && type !== 'all') {
        return { status: 'ok', result: { count: 0, source: 'amber_managed_media', items: [] } };
      }
      const query: string = tool === 'device_media_search' ? readStringField(args, 'query').trim().toLowerCase() : '';
      const screenshotsOnly: boolean = readBoolField(args, 'screenshotsOnly') || readBoolField(args, 'screenshots_only');
      merged.sort((a: ManagedFileEntity, b: ManagedFileEntity): number => b.createdAt - a.createdAt);
      const picked: ManagedFileEntity[] = merged.filter((image: ManagedFileEntity): boolean => {
        const name: string = image.displayName.toLowerCase();
        return name.includes(query) && (!screenshotsOnly || /screenshot|截屏|截图/.test(name));
      }).slice(0, limit);

      const items: JsonValue[] = [];
      for (let i: number = 0; i < picked.length; i++) {
        const entity: ManagedFileEntity = picked[i];
        const row: JsonObject = {
          id: `${entity.id}`,
          filename: entity.displayName,
          mimeType: entity.mimeType,
          byteSize: entity.sizeBytes,
          createdAtMs: entity.createdAt,
          folder: entity.folder,
        };
        if (uploadThumbnail && i === 0) {
          const relayId: string | null = await this.uploadManagedImage(entity, deadlineAt).catch((): null => null);
          if (relayId !== null) row['relayId'] = relayId;
        }
        items.push(row);
      }

      if (!this.mediaAllowed()) return { status: 'denied', result: { error: 'media_access_revoked' } };
      return {
        status: 'ok',
        result: {
          count: items.length,
          source: 'amber_managed_media',
          items,
        },
      };
    } catch (e) {
      return {
        status: 'error',
        result: { error: 'media_query_failed', message: e instanceof Error ? e.message : String(e) },
      };
    }
  }
}

class DeviceToolMailboxRuntimeController {
  private runner: DeviceToolMailboxRunner | null = null;
  private boundGatewayKey: string = '';
  private consent: DeviceToolConsentState = defaultDeviceToolConsent();
  private startedForeground: boolean = false;
  private sseCallsInFlight: Set<string> = new Set<string>();
  private sseManaged: boolean = false;
  private unsupportedGatewayKey: string = '';
  private refreshTail: Promise<void> = Promise.resolve();
  private consentLoaded: boolean = false;
  private consentRevision: number = 0;

  private gatewayKey(conn: MacGatewayConnection | null): string {
    if (conn === null) return '';
    return JSON.stringify([conn.gatewayId, conn.deviceId, conn.token, conn.fingerprint, conn.addrs, conn.port]);
  }

  refreshAndSync(kv?: KeyValueStore): Promise<void> {
    const store: KeyValueStore = kv ?? resolveChatKvStore();
    const run: Promise<void> = this.refreshTail.then(async (): Promise<void> => {
      if (!this.consentLoaded) {
        const saved: DeviceToolConsentState = await loadDeviceToolConsent(store);
        if (!this.consentLoaded) this.consent = saved;
        this.consentLoaded = true;
      }
      await this.reconcile(store);
    });
    this.refreshTail = run.catch((): void => {});
    return run;
  }

  private async reconcile(store: KeyValueStore): Promise<void> {
    if (!this.startedForeground) return;
    const cloudConn: MacGatewayConnection | null = await loadGatewayConnectionForSlot(store, 'cloud');
    const nextKey: string = this.gatewayKey(cloudConn);
    if (this.runner !== null && this.boundGatewayKey !== nextKey) {
      this.boundGatewayKey = '';
      this.runner.stop();
      await this.runner.waitUntilStopped();
      this.runner = null;
    }
    if (cloudConn === null || !this.startedForeground || this.unsupportedGatewayKey === nextKey) return;

    if (this.runner === null) {
      this.runner = this.createRunner(store, cloudConn, nextKey);
      this.boundGatewayKey = nextKey;
    }
    const runner: DeviceToolMailboxRunner = this.runner;
    try {
      await runner.syncCapabilities();
    } catch (e) {
      if (e instanceof MacGatewayError && e.kind === 'unauthorized') {
        runner.stop();
        await clearRevokedGatewayPairing(store, cloudConn);
        return;
      }
      if (e instanceof MacGatewayError && e.statusCode === 404) {
        this.unsupportedGatewayKey = nextKey;
        runner.stop();
        return;
      }
      hilog.warn(DOMAIN, TAG, 'syncCapabilities failed: %{public}s', (e as Error).message);
    }
    // §2.2 SSE 在线时由 /v2/events/stream 推送 device_call.queued，不再同时挂两条长连接
    if (this.startedForeground && !this.sseManaged && hasAnyDeviceToolConsentEnabled(this.consent)) runner.start();
    else runner.stop();
  }

  setSseManaged(managed: boolean): void {
    if (this.sseManaged === managed) return;
    this.sseManaged = managed;
    if (managed) {
      this.runner?.stop();
    } else if (this.startedForeground && hasAnyDeviceToolConsentEnabled(this.consent)) {
      this.refreshAndSync().catch((): void => {});
    }
  }

  async handleIncomingSseCall(item: DeviceCallPollItem): Promise<void> {
    if (!this.startedForeground || this.sseCallsInFlight.has(item.callId)) return;
    this.sseCallsInFlight.add(item.callId);
    try {
      if (this.runner === null) await this.refreshAndSync();
      const runner: DeviceToolMailboxRunner | null = this.runner;
      if (!this.startedForeground || runner === null) return;
      await runner.handleCall(item);
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'SSE device_call handle failed: %{public}s', (e as Error).message);
    } finally {
      this.sseCallsInFlight.delete(item.callId);
    }
  }

  private createRunner(store: KeyValueStore, cloudConn: MacGatewayConnection, key: string): DeviceToolMailboxRunner {
    const client: MacGatewayClient = MacGatewayClient.of(cloudConn);
    const transport: DeviceToolMailboxTransport = {
      putCapabilities: (req: DeviceCapabilitiesRegisterRequest): Promise<void> => client.putDeviceCapabilities(req),
      pollCalls: (waitSeconds: number): Promise<DeviceCallPollItem[]> => client.pollDeviceCalls(waitSeconds),
      cancelPoll: (): void => client.cancelDeviceCallPoll(),
      postCallResult: (callId: string, payload: DeviceCallResultPayload): Promise<void> =>
        client.postDeviceCallResult(callId, payload),
    };
    const executor: DeviceToolExecutorPort = new HarmonyDeviceToolExecutor(client,
      (): boolean => this.startedForeground && this.boundGatewayKey === key && this.consent.mediaBridge);
    return new DeviceToolMailboxRunner({
      transport,
      executor,
      appVersion: readAppVersion(),
      getConsent: (): DeviceToolConsentState => this.consent,
      onError: (err: Error, failures: number): void => {
        hilog.warn(DOMAIN, TAG, 'mailbox poll failed (#%{public}d): %{public}s', failures, err.message);
      },
      onUnauthorized: (): void => {
        this.unsupportedGatewayKey = key;
        clearRevokedGatewayPairing(store, cloudConn).catch((): void => {});
      },
      onUnsupported: (): void => {
        this.unsupportedGatewayKey = key;
        hilog.info(DOMAIN, TAG, 'cloud gateway does not support device-tool/1 yet — paused');
      },
    });
  }

  updateConsent(next: DeviceToolConsentState, kv?: KeyValueStore): Promise<DeviceToolConsentState> {
    const store: KeyValueStore = kv ?? resolveChatKvStore();
    const desired: DeviceToolConsentState = normalizeDeviceToolConsent(next);
    const revision: number = ++this.consentRevision;
    this.consentLoaded = true;
    this.consent = {
      deviceStatus: this.consent.deviceStatus && desired.deviceStatus,
      clipboard: this.consent.clipboard && desired.clipboard,
      mediaBridge: this.consent.mediaBridge && desired.mediaBridge,
    };
    this.unsupportedGatewayKey = '';
    if (!hasAnyDeviceToolConsentEnabled(desired)) this.runner?.stop();
    const run: Promise<DeviceToolConsentState> = this.refreshTail.then(async (): Promise<DeviceToolConsentState> => {
      const saved: DeviceToolConsentState = await saveDeviceToolConsent(store, desired);
      if (this.consentRevision === revision) this.consent = saved;
      await this.reconcile(store);
      return saved;
    });
    this.refreshTail = run.then((): void => {}, (): void => {});
    return run;
  }

  onForeground(): void {
    if (this.startedForeground) return;
    this.startedForeground = true;
    this.refreshAndSync().catch((): void => {});
  }

  onBackground(): void {
    this.startedForeground = false;
    this.runner?.stop();
  }

  onDestroy(): void {
    this.onBackground();
  }

  async canUseClipboard(kv: KeyValueStore): Promise<boolean> {
    const saved: DeviceToolConsentState = this.consentLoaded ? this.consent : await loadDeviceToolConsent(kv);
    return isAppForeground() && (this.consentLoaded ? this.consent : saved).clipboard;
  }
}

const sharedDeviceToolMailboxRuntime: DeviceToolMailboxRuntimeController = new DeviceToolMailboxRuntimeController();

export const getDeviceToolMailboxRuntime = (): DeviceToolMailboxRuntimeController => sharedDeviceToolMailboxRuntime;
