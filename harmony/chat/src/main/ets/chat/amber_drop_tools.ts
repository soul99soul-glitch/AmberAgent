// amber_drop_tools.ts — Amber Drop 跨端接力与在线终端发现 Agent 工具（纯 ArkTS，零 SDK 依赖）

import type { JsonObject, JsonValue } from './json.ts';
import type { AgentTool, InputSchemaObj } from './tool.ts';
import { makeAgentTool, makeInputSchemaObj } from './tool.ts';
import type { UIMessagePart, UIMessagePartCrossDeviceCard, UIMessagePartImage } from './message.ts';
import type {
  AmberRelayCreateRequest,
  AmberRelayDeleteResponse,
  AmberRelayItemDetail,
  AmberRelayItemKind,
  AmberRelayItemMeta,
  AmberRelayListResponse,
  AmberRelayTargetPlatform,
} from './cloud_dialogue_contract.ts';
import { validateRelayCreateRequest } from './cloud_dialogue_contract.ts';
import type { DeviceCapabilitiesSnapshot } from './device_tool_mailbox.ts';
import { makeFileCrossDeviceCard } from './cross_device_card.ts';

export interface AmberDropBinaryMaterialized {
  imageUrl?: string;
  localPath?: string;
}

export interface AmberDropToolPort {
  isPaired: () => Promise<boolean>;
  createRelayItem: (req: AmberRelayCreateRequest) => Promise<AmberRelayItemMeta>;
  listRelayItems: (sinceMs?: number, targetSelf?: boolean) => Promise<AmberRelayListResponse>;
  getRelayItem: (id: string) => Promise<AmberRelayItemDetail>;
  deleteRelayItem: (id: string) => Promise<AmberRelayDeleteResponse>;
  getOnlineDevices: () => Promise<DeviceCapabilitiesSnapshot[]>;
  readLocalClipboard?: () => Promise<string>;
  writeLocalClipboard?: (text: string) => Promise<void>;
  materializeBinaryItem?: (detail: AmberRelayItemDetail) => Promise<AmberDropBinaryMaterialized>;
}

const asInputObject = (input: JsonValue): JsonObject => {
  if (typeof input !== 'object' || input === null || Array.isArray(input)) return {};
  return input as JsonObject;
};

const readStringArg = (obj: JsonObject, key: string): string | null => {
  const raw: JsonValue | undefined = obj[key];
  if (typeof raw !== 'string') return null;
  const trimmed: string = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
};

const readBoolArg = (obj: JsonObject, key: string): boolean => {
  const raw: JsonValue | undefined = obj[key];
  if (typeof raw === 'boolean') return raw;
  if (typeof raw === 'string') return raw.trim().toLowerCase() === 'true';
  return false;
};

const readIntArg = (obj: JsonObject, key: string): number | null => {
  const raw: JsonValue | undefined = obj[key];
  if (typeof raw === 'number' && Number.isFinite(raw)) return Math.floor(raw);
  if (typeof raw === 'string' && /^\d+$/.test(raw.trim())) return Number.parseInt(raw.trim(), 10);
  return null;
};

const textJsonPart = (payload: JsonObject): UIMessagePart => ({
  type: 'text',
  text: JSON.stringify(payload),
  metadata: null,
});

const normalizeTargetPlatform = (raw: string | null): AmberRelayTargetPlatform | undefined => {
  if (raw === null) return undefined;
  const clean: string = raw.trim().toLowerCase();
  if (clean === 'ios' || clean === 'macos' || clean === 'android' || clean === 'harmony') {
    return clean;
  }
  return undefined;
};

const normalizeRelayKind = (raw: string | null): AmberRelayItemKind | null => {
  const clean: string = (raw ?? '').trim().toLowerCase();
  if (clean === 'image') return 'image';
  if (clean === 'file') return 'file';
  return clean === '' || clean === 'clipboard' ? 'clipboard' : null;
};

export const createAmberDropTools = (port: AmberDropToolPort): AgentTool[] => {
  const sendTool: AgentTool = makeAgentTool({
    name: 'amber_drop_send',
    description: '通过 Amber Drop 将文本、剪贴板内容或轻量文件跨端接力发送到已配对的其他设备（iOS / macOS / Android / HarmonyOS）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      kind: { type: 'string', enum: ['clipboard', 'image', 'file'], description: '默认 clipboard' },
      text: { type: 'string', description: '要发送的文本内容；留空且 use_clipboard=true 时读取本机剪贴板' },
      use_clipboard: { type: 'boolean', description: '是否读取本机当前剪贴板文本发送' },
      target_platform: { type: 'string', enum: ['ios', 'macos', 'android', 'harmony'], description: '可选：指定接收端平台' },
      target_device_id: { type: 'string', description: '可选：指定接收端设备 ID' },
      mime_type: { type: 'string', description: 'MIME 类型，文本默认 text/plain' },
      filename: { type: 'string', description: '可选文件名' },
      data_base64: { type: 'string', description: '可选 Base64 数据（用于图片/文件，解码后不超过 8 MB）' },
      ttl_seconds: { type: 'integer', description: '过期时间（秒），默认 900，上限 3600' },
    }, []),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isPaired())) {
        return [textJsonPart({ ok: false, error: 'not_paired', message: '尚未配对云端或 Mac 终端，请先在「Amber 多终端」完成配对。' })];
      }
      const obj: JsonObject = asInputObject(input);
      const kind: AmberRelayItemKind | null = normalizeRelayKind(readStringArg(obj, 'kind'));
      const rawTargetPlatform: string | null = readStringArg(obj, 'target_platform');
      const targetPlatform: AmberRelayTargetPlatform | undefined = normalizeTargetPlatform(rawTargetPlatform);
      if (kind === null || (obj['target_platform'] !== undefined && targetPlatform === undefined)
        || (obj['target_device_id'] !== undefined && readStringArg(obj, 'target_device_id') === null)) {
        return [textJsonPart({ ok: false, error: 'invalid_request', message: '请检查接力内容类型和目标设备。' })];
      }
      const rawText: JsonValue | undefined = obj['text'];
      let text: string = typeof rawText === 'string' ? rawText : '';
      const dataBase64: string | null = readStringArg(obj, 'data_base64');
      const mimeType: string = readStringArg(obj, 'mime_type')
        ?? (kind === 'image' ? 'image/jpeg' : (kind === 'file' ? 'application/octet-stream' : 'text/plain'));
      const req: AmberRelayCreateRequest = {
        kind,
        mimeType,
      };
      if (dataBase64 !== null) req.dataBase64 = dataBase64;
      const filename: string | null = readStringArg(obj, 'filename');
      if (filename !== null) req.filename = filename;
      const targetDeviceId: string | null = readStringArg(obj, 'target_device_id');
      if (targetDeviceId !== null) req.targetDeviceId = targetDeviceId;
      if (targetPlatform !== undefined) req.targetPlatform = targetPlatform;
      const ttlSeconds: number | null = readIntArg(obj, 'ttl_seconds');
      if (ttlSeconds !== null) req.ttlSeconds = ttlSeconds;
      try {
        if (text.length === 0 && readBoolArg(obj, 'use_clipboard') && port.readLocalClipboard !== undefined) {
          text = await port.readLocalClipboard();
        }
        if (text.length > 0) req.text = text;
        const validationError: string | null = validateRelayCreateRequest(req);
        if (validationError !== null) {
          return [textJsonPart({ ok: false, error: 'invalid_request', message: validationError })];
        }
        const meta: AmberRelayItemMeta = await port.createRelayItem(req);
        const out: JsonObject = {
          ok: true,
          id: meta.id,
          kind: meta.kind,
          mimeType: meta.mimeType,
          byteSize: meta.byteSize,
          expiresAtMs: meta.expiresAtMs,
        };
        if (meta.filename !== undefined) out['filename'] = meta.filename;
        if (meta.targetPlatform !== undefined) out['targetPlatform'] = meta.targetPlatform;
        if (meta.targetDeviceId !== undefined) out['targetDeviceId'] = meta.targetDeviceId;
        return [textJsonPart(out)];
      } catch (e) {
        return [textJsonPart({ ok: false, error: 'relay_failed', message: e instanceof Error ? e.message : String(e) })];
      }
    },
  });

  const inboxTool: AgentTool = makeAgentTool({
    name: 'amber_drop_inbox',
    description: '查看、拉取或删除 Amber Drop 跨端接力收件箱中的内容，可将收到的剪贴板内容写入本机剪贴板。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({
      action: { type: 'string', enum: ['list', 'get', 'delete', 'copy_to_clipboard'], description: '默认 list' },
      id: { type: 'string', description: 'get / delete / copy_to_clipboard 必填的接力条目 ID' },
      since_ms: { type: 'integer', description: '可选：仅拉取此毫秒时间戳之后的新条目' },
    }, []),
    execute: async (input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isPaired())) {
        return [textJsonPart({ ok: false, error: 'not_paired', message: '尚未配对云端或 Mac 终端。' })];
      }
      const obj: JsonObject = asInputObject(input);
      const action: string = (readStringArg(obj, 'action') ?? 'list').toLowerCase();
      if (action !== 'list' && action !== 'get' && action !== 'delete' && action !== 'copy_to_clipboard') {
        return [textJsonPart({ ok: false, error: 'invalid_request', message: '不支持此收件箱操作。' })];
      }
      try {
        if (action === 'list') {
          const sinceMs: number | null = readIntArg(obj, 'since_ms');
          const res: AmberRelayListResponse = await port.listRelayItems(sinceMs ?? undefined, true);
          const rows: JsonValue[] = res.items.map((item: AmberRelayItemMeta): JsonObject => {
            const row: JsonObject = {
              id: item.id,
              kind: item.kind,
              sourceDeviceName: item.sourceDeviceName,
              sourcePlatform: item.sourcePlatform,
              mimeType: item.mimeType,
              byteSize: item.byteSize,
              createdAtMs: item.createdAtMs,
              expiresAtMs: item.expiresAtMs,
            };
            if (item.filename !== undefined) row['filename'] = item.filename;
            if (item.textPreview !== undefined) row['textPreview'] = item.textPreview;
            return row;
          });
          return [textJsonPart({ ok: true, count: rows.length, serverTimeMs: res.serverTimeMs, items: rows })];
        }
        const id: string = readStringArg(obj, 'id') ?? '';
        if (id.length === 0) {
          return [textJsonPart({ ok: false, error: 'missing_id', message: '请提供接力条目 id。' })];
        }
        if (action === 'delete') {
          const del: AmberRelayDeleteResponse = await port.deleteRelayItem(id);
          return [textJsonPart({ ok: true, deleted: del.deleted, id: del.id })];
        }
        const detail: AmberRelayItemDetail = await port.getRelayItem(id);
        let copied: boolean = false;
        if (action === 'copy_to_clipboard') {
          if (detail.kind !== 'clipboard' || detail.text === undefined || port.writeLocalClipboard === undefined) {
            return [textJsonPart({ ok: false, error: 'clipboard_unavailable', message: '此条目没有可复制的剪贴板文本。' })];
          }
          await port.writeLocalClipboard(detail.text);
          copied = true;
        }
        const out: JsonObject = {
          ok: true,
          id: detail.id,
          kind: detail.kind,
          sourceDeviceName: detail.sourceDeviceName,
          sourcePlatform: detail.sourcePlatform,
          mimeType: detail.mimeType,
          byteSize: detail.byteSize,
          copiedToClipboard: copied,
        };
        if (detail.filename !== undefined) out['filename'] = detail.filename;
        if (detail.text !== undefined) out['text'] = detail.text;
        if (detail.dataBase64 !== undefined) {
          out['hasBinaryData'] = true;
          if (port.materializeBinaryItem !== undefined) {
            const mat: AmberDropBinaryMaterialized = await port.materializeBinaryItem(detail);
            if (detail.kind === 'image' && mat.imageUrl !== undefined && mat.imageUrl.length > 0) {
              const imgPart: UIMessagePartImage = { type: 'image', url: mat.imageUrl, metadata: null };
              return [imgPart, textJsonPart(out)];
            }
            if (detail.kind === 'file') {
              if (mat.localPath !== undefined && mat.localPath.length > 0) out['localPath'] = mat.localPath;
              const fileCard: UIMessagePartCrossDeviceCard = makeFileCrossDeviceCard({
                cardId: `file-${detail.id}`,
                sourceDeviceId: detail.sourceDeviceId,
                sourceDeviceName: detail.sourceDeviceName,
                title: detail.filename ?? '跨端文件',
                status: 'done',
                name: detail.filename ?? '跨端文件',
                mimeType: detail.mimeType,
                sizeBytes: detail.byteSize,
                relayId: detail.id,
                localPath: mat.localPath,
                direction: 'in',
              });
              return [fileCard, textJsonPart(out)];
            }
          }
        }
        return [textJsonPart(out)];
      } catch (e) {
        return [textJsonPart({ ok: false, error: 'relay_failed', message: e instanceof Error ? e.message : String(e) })];
      }
    },
  });

  const devicesTool: AgentTool = makeAgentTool({
    name: 'cross_device_list',
    description: '查询当前账号下已配对并在线的跨端设备列表及各自开放的端侧能力（device-tool/1）。',
    parameters: (): InputSchemaObj => makeInputSchemaObj({}, []),
    execute: async (_input: JsonValue): Promise<UIMessagePart[]> => {
      if (!(await port.isPaired())) {
        return [textJsonPart({ ok: false, error: 'not_paired', message: '尚未配对云端或 Mac 终端。' })];
      }
      try {
        const devices: DeviceCapabilitiesSnapshot[] = await port.getOnlineDevices();
        const rows: JsonValue[] = devices.map((d: DeviceCapabilitiesSnapshot): JsonObject => {
          const row: JsonObject = {
            deviceId: d.deviceId,
            deviceName: d.deviceName,
            platform: d.platform,
            tools: d.tools.slice(),
          };
          if (d.online !== undefined) row['online'] = d.online;
          if (d.appVersion !== undefined) row['appVersion'] = d.appVersion;
          if (d.lastSeenAtMs !== undefined) row['lastSeenAtMs'] = d.lastSeenAtMs;
          return row;
        });
        return [textJsonPart({ ok: true, count: rows.length, devices: rows })];
      } catch (e) {
        return [textJsonPart({ ok: false, error: 'device_list_failed', message: e instanceof Error ? e.message : String(e) })];
      }
    },
  });

  return [sendTool, inboxTool, devicesTool];
};
