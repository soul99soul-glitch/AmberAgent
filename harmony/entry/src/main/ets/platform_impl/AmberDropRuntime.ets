// AmberDropRuntime.ets — 鸿蒙 Amber Drop 跨端接力服务与 Agent 工具端口装配

import type {
  KeyValueStore, AgentTool, AmberDropToolPort, AmberDropBinaryMaterialized,
  AmberRelayCreateRequest, AmberRelayDeleteResponse, AmberRelayItemDetail,
  AmberRelayItemMeta, AmberRelayListResponse, AmberRelayTargetPlatform,
  DeviceCapabilitiesSnapshot,
} from '@amber/chat-domain';
import { createAmberDropTools } from '@amber/chat-domain';
import { resolveChatKvStore } from './ChatKvStoreProvider.ets';
import { createEntryClipboardPort } from './EntryLocalToolPorts.ets';
import { getDeviceToolMailboxRuntime } from './DeviceToolMailboxRuntime.ets';
import { saveBase64MediaToLocalFile } from './CrossDeviceWave2Runtime.ets';
import {
  MacGatewayClient,
  loadDualSlotGateways,
  type DualSlotGatewayConfig,
  type MacGatewayConnection,
} from './MacGatewayClient.ets';

export const resolveAmberDropConnection = async (kv?: KeyValueStore): Promise<MacGatewayConnection | null> => {
  const store: KeyValueStore = kv ?? resolveChatKvStore();
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(store);
  // Amber Drop 优先走云端中继（跨公网四端互通），未配云端时回退到 Mac 网关
  return cfg.cloud ?? cfg.mac;
};

export const sendClipboardViaAmberDrop = async (
  text: string,
  targetPlatform?: AmberRelayTargetPlatform,
  targetDeviceId?: string,
  kv?: KeyValueStore,
): Promise<AmberRelayItemMeta> => {
  const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
  if (conn === null) {
    throw new Error('请先配对云端或 Mac 终端后再使用 Amber Drop');
  }
  const req: AmberRelayCreateRequest = {
    kind: 'clipboard',
    mimeType: 'text/plain',
    text,
    ttlSeconds: 900,
  };
  if (targetPlatform !== undefined) req.targetPlatform = targetPlatform;
  if (targetDeviceId !== undefined && targetDeviceId.trim().length > 0) req.targetDeviceId = targetDeviceId.trim();
  return await MacGatewayClient.of(conn).createRelayItem(req);
};

export const sendImageDataUrlViaAmberDrop = async (
  dataUrl: string,
  filename: string = 'image.jpg',
  targetPlatform?: AmberRelayTargetPlatform,
  kv?: KeyValueStore,
): Promise<AmberRelayItemMeta> => {
  const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
  if (conn === null) {
    throw new Error('请先配对云端或 Mac 终端后再使用 Amber Drop');
  }
  const comma: number = dataUrl.indexOf(',');
  if (!dataUrl.startsWith('data:') || comma < 0) {
    throw new Error('无效的图片数据格式');
  }
  const header: string = dataUrl.substring(5, comma);
  const semi: number = header.indexOf(';');
  const mimeType: string = semi >= 0 ? header.substring(0, semi) : header;
  const dataBase64: string = dataUrl.substring(comma + 1);
  const req: AmberRelayCreateRequest = {
    kind: 'image',
    mimeType: mimeType.length > 0 ? mimeType : 'image/jpeg',
    filename,
    dataBase64,
    ttlSeconds: 900,
  };
  if (targetPlatform !== undefined) req.targetPlatform = targetPlatform;
  return await MacGatewayClient.of(conn).createRelayItem(req);
};

export const createEntryAmberDropTools = (kv?: KeyValueStore): AgentTool[] => {
  const clipboardPort = createEntryClipboardPort();
  const requireClipboardConsent = async (): Promise<void> => {
    if (!(await getDeviceToolMailboxRuntime().canUseClipboard(kv ?? resolveChatKvStore()))) {
      throw new Error('请在前台开启「跨端剪贴板」授权后再使用');
    }
  };
  const port: AmberDropToolPort = {
    isPaired: async (): Promise<boolean> => (await resolveAmberDropConnection(kv)) !== null,
    createRelayItem: async (req: AmberRelayCreateRequest): Promise<AmberRelayItemMeta> => {
      const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
      if (conn === null) throw new Error('尚未配对云端或 Mac 终端');
      return await MacGatewayClient.of(conn).createRelayItem(req);
    },
    listRelayItems: async (sinceMs?: number, targetSelf: boolean = true): Promise<AmberRelayListResponse> => {
      const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
      if (conn === null) return { items: [], serverTimeMs: Date.now() };
      const result: AmberRelayListResponse = await MacGatewayClient.of(conn).listRelayItems(sinceMs, targetSelf);
      if (targetSelf) result.items = result.items.filter((item: AmberRelayItemMeta): boolean => item.sourceDeviceId !== conn.deviceId);
      return result;
    },
    getRelayItem: async (id: string): Promise<AmberRelayItemDetail> => {
      const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
      if (conn === null) throw new Error('尚未配对云端或 Mac 终端');
      return await MacGatewayClient.of(conn).getRelayItem(id);
    },
    deleteRelayItem: async (id: string): Promise<AmberRelayDeleteResponse> => {
      const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
      if (conn === null) throw new Error('尚未配对云端或 Mac 终端');
      return await MacGatewayClient.of(conn).deleteRelayItem(id);
    },
    getOnlineDevices: async (): Promise<DeviceCapabilitiesSnapshot[]> => {
      const conn: MacGatewayConnection | null = await resolveAmberDropConnection(kv);
      if (conn === null) return [];
      return await MacGatewayClient.of(conn).getDeviceCapabilities();
    },
    readLocalClipboard: async (): Promise<string> => {
      await requireClipboardConsent();
      return await clipboardPort.readText();
    },
    writeLocalClipboard: async (text: string): Promise<void> => {
      await requireClipboardConsent();
      await clipboardPort.writeText(text);
    },
    materializeBinaryItem: async (detail: AmberRelayItemDetail): Promise<AmberDropBinaryMaterialized> => {
      if (detail.dataBase64 === undefined || detail.dataBase64.length === 0) return {};
      if (detail.kind === 'image') {
        const imageUrl: string = await saveBase64MediaToLocalFile(
          detail.dataBase64,
          detail.mimeType,
          'image',
          detail.filename ?? 'image.jpg',
        );
        return { imageUrl };
      }
      if (detail.kind === 'file') {
        const localPath: string = await saveBase64MediaToLocalFile(
          detail.dataBase64,
          detail.mimeType,
          'file',
          detail.filename ?? 'file.bin',
        );
        return { localPath };
      }
      return {};
    },
  };
  return createAmberDropTools(port);
};
