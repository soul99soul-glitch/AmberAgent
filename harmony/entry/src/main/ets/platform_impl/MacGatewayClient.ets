// MacGatewayClient — 与 Mac 上 amber-gateway 守护进程配对、查询任务状态、上报 Push Token
//
// 协议对齐 amber-gateway DaemonAPI(与 iOS MacGatewayClient / Android MacGatewayClient 同构):
//   二维码 amber://gateway/pair?p=<base64url JSON {v,id,name,addrs,port,fp,s}>
//   自签证书:信任锚是二维码里的 SPKI SHA-256(fp),RCP 跳过 CA 校验 + certificatePinning 公钥锁定;
//   地址按序尝试(.local / 局域网 IP / Tailscale),记住首个可达地址。

import type { common } from '@kit.AbilityKit';
import { rcp } from '@kit.RemoteCommunicationKit';
import { util } from '@kit.ArkTS';
import { pushService } from '@kit.PushKit';
import { BusinessError, deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type {
  KeyValueStore,
  CloudConfigViewDto,
  CloudImportKeyDto,
  CloudConfigApplyReceipt,
  CloudConfigPlaintextPayload,
  CloudConfigPatch,
  CloudConfigCredentialsPatch,
  CloudConfigCryptoPort,
  VerifiedCloudImportKey,
  MacDecisionTrustContext,
  MacGatewayPendingApproval,
  CloudDialogueInputState,
  CloudDialogueEventKind,
  CloudDialogueEventRole,
  CloudDialogueReceipt,
  CloudDialogueEvent,
  CloudDialogueEventsPage,
  CloudDialogueFeatureSupport,
  CloudDialogueAttachmentInput,
  AmberRelayItemKind,
  AmberRelayTargetPlatform,
  AmberRelayCreateRequest,
  AmberRelayItemMeta,
  AmberRelayListResponse,
  AmberRelayItemDetail,
  AmberRelayDeleteResponse,
  RemoteGatewaySlot,
  ActiveDialogueHost,
  GatewaySlotConnection,
  DualSlotGatewayConfig,
  DeviceCapabilitiesRegisterRequest,
  DeviceCallPollItem,
  DeviceCallResultPayload,
  DeviceCapabilitiesSnapshot,
  DevicePresenceState,
  CloudDialogueReplyRefInput,
  CloudDialogueReactionRequest,
  CloudDialogueReactionResult,
  ProactiveRestraintSnapshot,
  ProactiveSummaryDto,
  ProactiveRestraintPatchPayload,
  ProactiveFeedbackResultDto,
  RawProactiveSummaryPayload,
  MessageOriginRef,
  SyncMemory,
  MemorySyncChangesResponse,
  MemorySyncBatchRequest,
  MemorySyncBatchResultItem,
  MemorySyncBatchResponse,
  PendingApprovalItem,
  PendingApprovalsListResponse,
  ApprovalResolveRequest,
  ApprovalResolveResponse,
  RawPendingApprovalsEnvelope,
  RawApprovalResolveResponse,
  DeviceContextSnapshotPutPayload,
  DeviceContextSnapshotStatusResponse,
  RawDeviceContextSnapshotStatus,
  SyncTodoItem,
  TodoSyncListResponse,
  TodoSyncBatchRequest,
  TodoSyncBatchResponse,
  RawTodoSyncListResponse,
  RawTodoSyncBatchResponse,
  ProceduralRuleStatus,
  ProceduralRuleItem,
  ProceduralRuleListResponse,
  RawProceduralRuleListResponse,
  ConversationHandoffCreateRequest,
  ConversationHandoffItem,
  ConversationHandoffListResponse,
  ConversationHandoffDeleteResponse,
  RawConversationHandoffItem,
  RawConversationHandoffListResponse,
  RawConversationHandoffDeleteResponse,
  CrossDeviceCallRequest,
  CrossDeviceCallResponse,
  RawCrossDeviceCallResponse,
  CrossDeviceInboxResponse,
  RawCrossDeviceInboxResponse,
  CrossDeviceSseEnvelope,
  LanTicketRequest,
  LanTicketResponse,
  RawLanTicketResponse,
  DeviceEventsResponse,
  RawDeviceEventsResponse,
  DeviceSessionCheckpoint,
  RawDeviceSessionCheckpoint,
  DeviceSessionCheckpointUpsertRequest,
  DeviceCheckpointsResponse,
  RawDeviceCheckpointsResponse,
  CloudHealthSummaryQuery,
  CloudHealthDetailQuery,
  JsonObject,
} from '@amber/chat-domain';
import {
  normalizePendingApproval,
  buildMacDecisionTrustHeaders,
  isVerifiedForegroundBiometricTrust,
  verifyCloudImportKey,
  buildCompactJwe,
  describeCloudConfigErrorCode,
  CLOUD_DIALOGUE_VERSION_HEADER,
  CLOUD_DIALOGUE_CONTRACT_VERSION,
  CLOUD_DIALOGUE_FEATURES_HEADER,
  CLOUD_DIALOGUE_FEATURE_ATTACHMENTS,
  CLOUD_DIALOGUE_DEFAULT_FEATURES,
  CLOUD_LOCAL_APPROVAL_NOTICE,
  buildCloudDialogueHeaders,
  parseNegotiatedDialogueFeatures,
  normalizeCloudDialogueReceipt,
  normalizeCloudDialogueEvent,
  normalizeCloudDialogueReactionResult,
  normalizeDialogueAttachmentInput,
  validateRelayCreateRequest,
  MAX_DIALOGUE_ATTACHMENTS,
  normalizeRelayItemMeta,
  normalizeRelayItemDetail,
  normalizeRelayListResponse,
  AMBER_RELAY_MAX_BYTES,
  classifyGatewaySlot,
  loadDualSlotGatewayConfig,
  saveGatewaySlotConnection,
  saveActiveDialogueHost,
  removeGatewaySlotConnection,
  primaryRemoteConnection,
  sameGatewaySlotPairing,
  attachPeerAdvertisements,
  normalizeDeviceCallPollItems,
  normalizeDeviceCapabilitiesSnapshots,
  sortOnlineDevicesByPresence,
  DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS,
  DEVICE_TOOL_MAX_POLL_WAIT_SECONDS,
  buildProactiveRestraintPatch, normalizeProactiveSummary,
  MEMORY_SYNC_BATCH_MAX_OPS,
  MEMORY_SYNC_BATCH_MAX_BYTES,
  MEMORY_SYNC_CHANGES_MAX_LIMIT,
  utf8ByteLength,
  normalizeSyncMemory,
  normalizePendingApprovalsResponse,
  normalizeApprovalResolveResponse,
  isApprovalResolveWaitingOrSuspended,
  isApprovalResolveDeniedOrRejected,
  normalizeDeviceContextStatusResponse,
  normalizeTodoSyncListResponse,
  normalizeTodoSyncBatchResponse,
  normalizeProceduralRuleListResponse,
  normalizeConversationHandoffItem,
  normalizeConversationHandoffListResponse,
  validateHandoffCreateRequest,
  serializeHandoffWirePayload,
  normalizeCrossDeviceCallResponse,
  normalizeCrossDeviceInboxResponse,
  isCrossDeviceEndpointUnsupportedStatus,
  CrossDeviceSseParser,
  DEVICE_EVENTS_DEFAULT_WAIT_SECONDS,
  DEVICE_EVENTS_MAX_WAIT_SECONDS,
  normalizeDeviceEventsResponse,
  normalizeDeviceSessionCheckpoint,
  normalizeDeviceCheckpointsResponse,
  serializeDeviceSessionCheckpointRequest,
  normalizeLanTicketResponse,
  buildLanTicketHeaderValue,
  LAN_CONNECT_TIMEOUT_MS,
  buildCloudHealthSummaryPath,
  buildCloudHealthDetailPath,
} from '@amber/chat-domain';

export {
  CLOUD_DIALOGUE_VERSION_HEADER,
  CLOUD_DIALOGUE_CONTRACT_VERSION,
  CLOUD_DIALOGUE_FEATURES_HEADER,
  CLOUD_DIALOGUE_FEATURE_ATTACHMENTS,
  CLOUD_DIALOGUE_DEFAULT_FEATURES,
  CLOUD_LOCAL_APPROVAL_NOTICE,
  classifyGatewaySlot,
};
export type {
  CloudDialogueInputState,
  CloudDialogueEventKind,
  CloudDialogueEventRole,
  CloudDialogueReceipt,
  CloudDialogueEvent,
  CloudDialogueEventsPage,
  CloudDialogueFeatureSupport,
  CloudDialogueAttachmentInput,
  AmberRelayItemKind,
  AmberRelayTargetPlatform,
  AmberRelayCreateRequest,
  AmberRelayItemMeta,
  AmberRelayListResponse,
  AmberRelayItemDetail,
  AmberRelayDeleteResponse,
  RemoteGatewaySlot,
  ActiveDialogueHost,
  GatewaySlotConnection,
  DualSlotGatewayConfig,
  DeviceCapabilitiesRegisterRequest,
  DeviceCallPollItem,
  DeviceCallResultPayload,
  DeviceCapabilitiesSnapshot,
  DevicePresenceState,
  CloudDialogueReplyRefInput,
  CloudDialogueReactionRequest,
  CloudDialogueReactionResult,
  ProactiveRestraintSnapshot,
  ProactiveSummaryDto,
  ProactiveRestraintPatchPayload,
  ProactiveFeedbackResultDto,
};

const DOMAIN: number = 0x0001;
const TAG: string = 'MacGateway';
export const CLOUD_DIALOGUE_ENABLED_KEY: string = 'mac_gateway_cloud_dialogue_enabled_v1';
export const CLOUD_DIALOGUE_STATE_KEY: string = 'mac_gateway_cloud_dialogue_state_v1';
const CLOUD_IMPORT_KID_KEY_PREFIX: string = 'mac_gateway_cloud_import_kid_v1:';
const MAX_LINK_LENGTH: number = 4096;
const CLOUD_REQUEST_ID_MAX_LEN: number = 128;
const CLOUD_TEXT_MAX_LEN: number = 24000;
// RCP 公钥锁定不匹配(curl CURLE_SSL_PINNEDPUBKEYNOTMATCH=90)
const PIN_MISMATCH_CODE: number = 1007900090;
const PUSH_NOT_CONFIGURED_CODE: number = 1000900010;

export interface MacGatewayPairingPayload {
  v: number;
  id: string;
  name: string;
  addrs: string[];
  port: number;
  fp: string;
  s: string;
}

export type MacGatewayConnection = GatewaySlotConnection;

export const sameApprovalPairing = (current: MacGatewayConnection | null, source: MacGatewayConnection): boolean =>
  source.gatewayId.length > 0 && sameGatewaySlotPairing(current, source);

export const dialogueStateKeyForGateway = (conn: MacGatewayConnection): string =>
  `${CLOUD_DIALOGUE_STATE_KEY}:${conn.slot ?? classifyGatewaySlot(conn)}:${conn.gatewayId}:${conn.deviceId}`;

export interface MacGatewayGateway {
  id: string;
  name: string;
}

export interface MacGatewayDevice {
  id: string;
  name: string;
  pushRegistered: boolean;
}

export interface MacGatewayHealth {
  sampledAt: number;
  diskFreeBytes?: number;
  batteryPercent?: number;
  onBattery?: boolean;
  memoryPressure: string;
  thermal: string;
}

export interface MacGatewaySession {
  key: string;
  agent: string;
  subject: string;
  origin: string;
  // Mac 上承载该会话的应用,如 Synara
  host?: string;
  state: string;
  waitReason?: string;
  abnormal: boolean;
  monitored: boolean;
  updatedAt: number;
  pendingApproval?: MacGatewayPendingApproval;
}

export interface MacGatewayStatus {
  gateway: MacGatewayGateway;
  device: MacGatewayDevice;
  serverTime: number;
  health?: MacGatewayHealth;
  // 在外网回复/确认 Synara 任务的网页地址,用浏览器打开
  synaraURL?: string;
  sessions: MacGatewaySession[];
  // C-SOUL-V1:可选的云端形象人设修订号,大于本地已同步 revision 时拉取 /v2/soul
  soulRevision?: number;
  // C-MEM-V1:可选的云端记忆高水位版本号（默认 0，兼容老服务端）
  memoryRev?: number;
  reportsMemoryRev?: boolean;
}

export type CloudAgentSoulWriteSource = 'harmony_ui' | 'harmony_chat';

export interface CloudAgentSoulHistoryItem {
  id: string;
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing?: string;
  avatarPresetId?: string;
  updatedAtMs: number;
  source: string;
}

export interface CloudAgentSoulPayload {
  revision: number;
  updatedAtMs: number;
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  userAddressing?: string;
  avatarPresetId?: string;
  isDefault: boolean;
  source: string;
  history: CloudAgentSoulHistoryItem[];
}

const isValidSoulPayload = (raw: CloudAgentSoulPayload | null): boolean =>
  raw !== null && Number.isSafeInteger(raw.revision) && raw.revision >= 0 && typeof raw.displayName === 'string';

export interface CloudAgentSoulPutRequest {
  displayName: string;
  tagline: string;
  soulMarkdown: string;
  isDefault: boolean;
  updatedAtMs: number;
  source: CloudAgentSoulWriteSource;
  baseRevision?: number;
  userAddressing?: string;
  avatarPresetId?: string;
}

export interface CloudDialogueClientLike {
  messages(
    requestId: string,
    text: string,
    conversationId?: string,
    replyTo?: CloudDialogueReplyRefInput,
    attachments?: CloudDialogueAttachmentInput[],
  ): Promise<CloudDialogueReceipt>;
  inputs(
    workItemId: string,
    requestId: string,
    text: string,
    conversationId?: string,
    replyTo?: CloudDialogueReplyRefInput,
    attachments?: CloudDialogueAttachmentInput[],
  ): Promise<CloudDialogueReceipt>;
  stop(workItemId: string, requestId: string, conversationId?: string): Promise<CloudDialogueReceipt>;
  receipts(requestId: string, conversationId?: string): Promise<CloudDialogueReceipt>;
  events(after?: number, limit?: number, conversationId?: string): Promise<CloudDialogueEventsPage>;
  timeline?(limit?: number, conversationId?: string): Promise<CloudDialogueEventsPage>;
  putMessageReaction?(
    eventId: string,
    req: CloudDialogueReactionRequest,
  ): Promise<CloudDialogueReactionResult>;
  postProactiveSignalFeedback?(
    signalId: string,
    action: 'opened' | 'replied' | 'dismiss' | 'snooze' | 'mute_topic',
    conversationId: string,
  ): Promise<ProactiveFeedbackResultDto>;
  getProactiveSummary?(): Promise<ProactiveSummaryDto | null>;
  patchProactiveRestraint?(
    patch: ProactiveRestraintPatchPayload,
  ): Promise<ProactiveRestraintSnapshot>;
  negotiatedDialogueFeatures?(): CloudDialogueFeatureSupport;
  decide?(
    sessionKey: string,
    toolCallId: string,
    allow: boolean,
    trustContext: MacDecisionTrustContext,
    canSendTrusted?: () => Promise<boolean>,
  ): Promise<void>;
  getSoul?(): Promise<CloudAgentSoulPayload>;
  putSoul?(req: CloudAgentSoulPutRequest): Promise<CloudAgentSoulPayload>;
  getMemoryChanges?(since?: number, limit?: number): Promise<MemorySyncChangesResponse>;
  postMemoryBatch?(req: MemorySyncBatchRequest): Promise<MemorySyncBatchResponse>;
  fetchCloudConfiguration?(): Promise<CloudConfigViewDto>;
  createRelayItem?(req: AmberRelayCreateRequest): Promise<AmberRelayItemMeta>;
  listRelayItems?(sinceMs?: number, targetSelf?: boolean): Promise<AmberRelayListResponse>;
  getRelayItem?(id: string): Promise<AmberRelayItemDetail>;
  deleteRelayItem?(id: string): Promise<AmberRelayDeleteResponse>;
  getDeviceCapabilities?(): Promise<DeviceCapabilitiesSnapshot[]>;
  renameDevice?(deviceId: string, name: string): Promise<DeviceRenameResult>;
}

export const DEVICE_NAME_MAX_LENGTH: number = 64;

export interface DeviceRenameRequest {
  name: string;
}

export interface DeviceRenameResult {
  ok: boolean;
  deviceId: string;
  name: string;
}

interface RawDeviceRenameResponse {
  ok?: boolean;
  deviceId?: string;
  name?: string;
}

export const isValidCloudRequestId = (requestId: string): boolean => {
  return requestId.length >= 1
    && requestId.length <= CLOUD_REQUEST_ID_MAX_LEN
    && /^[A-Za-z0-9._:-]+$/.test(requestId);
};

export const validateCloudDialogueText = (text: string): string | null => {
  if (text.trim().length === 0) return '消息内容不能为空';
  if (text.length > CLOUD_TEXT_MAX_LEN) return '消息长度超过上限（24000 字符）';
  return null;
};

interface PairResponse {
  deviceId: string;
  token: string;
  gatewayId: string;
  gatewayName: string;
}

interface ErrorBody {
  error?: string;
  requiresLocalApproval?: boolean;
  riskLevel?: string;
  current?: CloudAgentSoulPayload;
}

export type MacGatewayErrorKind = 'unreachable' | 'certificate' | 'unauthorized' | 'server' | 'invalid';

export class MacGatewayError extends Error {
  kind: MacGatewayErrorKind;
  statusCode: number;
  errorCode: string;
  localApprovalRequired?: boolean;
  soulConflictCurrent?: CloudAgentSoulPayload;

  get requiresMacApproval(): boolean {
    const code: string = this.errorCode.trim().toLowerCase();
    return code === 'local_approval_required'
      || code === 'remote_approval_forbidden'
      || code === 'remote_l3_suspended'
      || code === 'remote_l3_approval_suspended'
      || code === 'remote_approval_suspended'
      || code === 'l3_remote_approval_suspended'
      || code === 'high_risk_remote_approval_suspended'
      || code === 'approval_suspended'
      || code === 'remote_approval_disabled'
      || code === 'awaiting_local_approval'
      || (this.statusCode === 403 && this.localApprovalRequired === true);
  }

  get isSoulRevisionConflict(): boolean {
    return this.statusCode === 409 && this.errorCode === 'soul_revision_conflict';
  }

  constructor(kind: MacGatewayErrorKind, message: string, statusCode: number = 0, errorCode: string = '') {
    super(message);
    this.kind = kind;
    this.statusCode = statusCode;
    this.errorCode = errorCode;
  }
}

export const describeMacGatewayError = (e: Error | MacGatewayError): string => {
  if (!(e instanceof MacGatewayError)) return `操作失败：${e.message}`;
  switch (e.kind) {
    case 'unreachable': return '无法连接目标终端，请检查网络和终端是否在线';
    case 'certificate': return '目标终端的证书与配对时不一致，请核对指纹后重新配对';
    case 'unauthorized': return '此设备的配对已被目标终端吊销，请重新配对';
    case 'invalid': return '目标终端返回了无法识别的数据';
    default:
      if (e.errorCode === 'request_id_conflict') return '请求 ID 冲突，请重新发送';
      if (e.errorCode === 'task_terminal') return '该云任务已结束，无法继续补充或停止';
      if (e.errorCode === 'task_not_found') return '未找到对应的云任务';
      if (e.errorCode === 'receipt_not_found') return '未找到对应的请求回执';
      if (e.errorCode === 'invalid_cursor') return '事件游标无效';
      if (e.errorCode === 'attachments_unsupported') return '目标终端版本暂不支持附件。请更新终端，或切到本机发送。';
      if (e.errorCode === 'invalid_request') return '请求参数无效（请检查内容长度与格式）';
      if (e.errorCode === 'untrusted_device' || e.errorCode === 'envelope_expired'
        || e.errorCode === 'credential_action_required' || e.errorCode === 'import_key_changed'
        || e.errorCode === 'revision_conflict' || e.errorCode === 'invalid_envelope'
        || e.errorCode === 'configuration_unavailable' || e.errorCode === 'request_too_large'
        || e.errorCode === 'invalid_configuration') {
        return describeCloudConfigErrorCode(e.statusCode, e.errorCode);
      }
      if (e.errorCode === 'foreground_biometric_required') {
        return '未完成本机前台生物识别验证，该操作仍处于等待确认状态。';
      }
      if (e.errorCode === 'denied' || e.errorCode === 'rejected'
        || e.errorCode === 'approval_denied' || e.errorCode === 'approval_rejected') {
        return '该操作已被拒绝，不会继续执行。';
      }
      if (e.requiresMacApproval) {
        return CLOUD_LOCAL_APPROVAL_NOTICE;
      }
      if (e.statusCode === 404) return '连接的 Gateway 不支持云主对话（需升级 amber-gateway 至支持 /v2/dialogue 的版本）';
      return e.message;
  }
};

/** 接受完整链接(扫码/粘贴)或裸 p 值 */
export const parsePairingLink = (text: string): MacGatewayPairingPayload | null => {
  const trimmed: string = text.trim();
  if (trimmed.length === 0 || trimmed.length > MAX_LINK_LENGTH) return null;
  const match: RegExpMatchArray | null = trimmed.match(/[?&]p=([A-Za-z0-9_-]+)/);
  const encoded: string = match !== null ? match[1] : trimmed;
  if (!/^[A-Za-z0-9_-]+$/.test(encoded)) return null;
  try {
    let b64: string = encoded.replace(/-/g, '+').replace(/_/g, '/');
    while (b64.length % 4 !== 0) b64 += '=';
    const bytes: Uint8Array = new util.Base64Helper().decodeSync(b64);
    const json: string = util.TextDecoder.create('utf-8').decodeToString(bytes);
    const p: MacGatewayPairingPayload = JSON.parse(json) as MacGatewayPairingPayload;
    const valid: boolean = p.v === 1 && Array.isArray(p.addrs) && p.addrs.length > 0
      && typeof p.port === 'number' && p.port > 0 && p.port <= 65535
      && typeof p.fp === 'string' && p.fp.length > 0 && typeof p.s === 'string' && p.s.length > 0
      && typeof p.name === 'string';
    return valid ? p : null;
  } catch (_e) {
    return null;
  }
};

interface SendResponse {
  statusCode: number;
  text: string;
  headers: Record<string, string | string[] | undefined>;
}

interface ReactionConflictEnvelope {
  error?: string;
  current?: Partial<CloudDialogueReactionResult>;
}

interface CloudDialogueMessagePayload {
  requestId: string;
  text: string;
  conversationId?: string;
  replyTo?: CloudDialogueReplyRefInput;
  attachments?: CloudDialogueAttachmentInput[];
}

export interface RemoteScreenPeekResponse {
  status: 'ok' | 'offline' | 'error';
  deviceId?: string;
  deviceName?: string;
  relayId?: string;
  mimeType?: string;
  dataBase64?: string;
  message?: string;
  result?: RemoteScreenPeekImage;
}

interface RemoteScreenPeekImage {
  thumbnailBase64?: string;
}

interface RemoteScreenPeekRequest {
  maxEdgePx: number;
  deviceId?: string;
  uploadToRelay?: boolean;
}

const normalizeOutgoingAttachments = (
  raw: CloudDialogueAttachmentInput[] | undefined,
): CloudDialogueAttachmentInput[] => {
  if (!Array.isArray(raw) || raw.length === 0) return [];
  if (raw.length > MAX_DIALOGUE_ATTACHMENTS) throw new Error('每条消息最多可发送 6 个附件');
  const out: CloudDialogueAttachmentInput[] = [];
  for (let i: number = 0; i < raw.length; i++) {
    const normalized: CloudDialogueAttachmentInput | null = normalizeDialogueAttachmentInput(raw[i]);
    if (normalized === null) throw new Error('附件内容无效，请重新选择');
    out.push(normalized);
  }
  return out;
};

const readResponseHeaderCaseInsensitive = (
  headers: Record<string, string | string[] | undefined> | undefined,
  headerName: string,
): string | string[] | undefined => {
  if (headers === undefined) return undefined;
  const target: string = headerName.toLowerCase();
  const keys: string[] = Object.keys(headers);
  for (const key of keys) {
    if (key.toLowerCase() === target) {
      return headers[key];
    }
  }
  return undefined;
};

export interface CrossDeviceEventStreamOptions {
  afterSeq?: number;
  topics?: string[];
  deviceState?: 'active' | 'background';
  onConnected?: () => void;
  onActivity?: () => void;
  onEvent: (envelope: CrossDeviceSseEnvelope) => void;
  onError: (err: Error | MacGatewayError) => void;
  onClose?: () => void;
}

export interface CrossDeviceEventStreamHandle {
  close: () => void;
}

export class MacGatewayClient implements CloudDialogueClientLike {
  private addrs: string[];
  private port: number;
  private fingerprint: string;
  private token: string | null;
  private selfDeviceId: string = '';
  private preferred: string | null = null;
  private mailboxPollEpoch: number = 0;
  private mailboxPollSession: rcp.Session | null = null;
  private eventsPollEpoch: number = 0;
  private eventsPollSession: rcp.Session | null = null;
  private lastDialogueFeatures: CloudDialogueFeatureSupport = {
    negotiated: false,
    replyRef: false,
    reaction: false,
    attachments: false,
    raw: [],
  };

  constructor(addrs: string[], port: number, fingerprint: string, token: string | null) {
    this.addrs = addrs;
    this.port = port;
    this.fingerprint = fingerprint;
    this.token = token;
  }

  static of(c: MacGatewayConnection): MacGatewayClient {
    const client = new MacGatewayClient(c.addrs, c.port, c.fingerprint, c.token);
    client.selfDeviceId = c.deviceId;
    return client;
  }

  async pair(secret: string, deviceName: string): Promise<PairResponse> {
    const body: Record<string, string> = { 'secret': secret, 'platform': 'harmony', 'deviceName': deviceName };
    return JSON.parse(await this.send('POST', '/v1/pair', JSON.stringify(body))) as PairResponse;
  }

  async status(transferTimeoutMs: number = 25000): Promise<MacGatewayStatus> {
    const resp: SendResponse = await this.sendWithResponse(
      'GET', '/v1/status', undefined, undefined, undefined, undefined, transferTimeoutMs,
    );
    try {
      const parsed: MacGatewayStatus = JSON.parse(resp.text) as MacGatewayStatus;
      if (Array.isArray(parsed.sessions)) {
        parsed.sessions = parsed.sessions.map((s: MacGatewaySession): MacGatewaySession => {
          return {
            key: s.key, agent: s.agent, subject: s.subject, origin: s.origin,
            host: s.host, state: s.state, waitReason: s.waitReason, abnormal: s.abnormal,
            monitored: s.monitored, updatedAt: s.updatedAt,
            pendingApproval: normalizePendingApproval(s.pendingApproval) ?? undefined,
          };
        });
      }
      const memoryRev: number | undefined = parsed.memoryRev;
      parsed.reportsMemoryRev = typeof memoryRev === 'number' && Number.isFinite(memoryRev) && memoryRev >= 0;
      parsed.memoryRev = parsed.reportsMemoryRev ? Math.floor(memoryRev ?? 0) : 0;
      return parsed;
    } catch (_e) {
      throw new MacGatewayError('invalid', 'invalid response');
    }
  }

  async setMonitored(key: string, monitored: boolean): Promise<void> {
    const body: Record<string, boolean> = { 'monitored': monitored };
    await this.send('POST', `/v1/tasks/${encodeURIComponent(key)}/monitor`, JSON.stringify(body));
  }

  async registerPushToken(pushToken: string, appId?: string): Promise<void> {
    const body: Record<string, string> = {
      'token': pushToken,
      'platform': 'harmony',
      'provider': 'hms',
    };
    if (appId !== undefined && appId.trim().length > 0) {
      body['appId'] = appId.trim();
    }
    await this.send('POST', '/v1/push-token', JSON.stringify(body));
  }

  async unregisterPushToken(): Promise<void> {
    try {
      await this.send('DELETE', '/v1/push-token', undefined);
    } catch (e) {
      if (e instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(e.statusCode)) {
        return;
      }
      throw e instanceof Error ? e : new Error(String(e));
    }
  }

  async testPush(): Promise<void> {
    try {
      await this.send('POST', '/v1/test-push', '{}');
    } catch (e) {
      if (e instanceof MacGatewayError && (e.statusCode === 503 || e.errorCode === 'push_provider_not_configured')) {
        throw new MacGatewayError('server', '云端尚未配置该平台推送凭据', 503, 'push_provider_not_configured');
      }
      throw e instanceof Error ? e : new Error(String(e));
    }
  }

  async unpair(): Promise<void> {
    await this.send('POST', '/v1/unpair', '{}');
  }

  negotiatedDialogueFeatures(): CloudDialogueFeatureSupport {
    return {
      negotiated: this.lastDialogueFeatures.negotiated,
      replyRef: this.lastDialogueFeatures.replyRef,
      reaction: this.lastDialogueFeatures.reaction,
      attachments: this.lastDialogueFeatures.attachments === true,
      raw: this.lastDialogueFeatures.raw.slice(),
    };
  }

  private captureNegotiatedFeatures(headers: Record<string, string | string[] | undefined>): CloudDialogueFeatureSupport {
    const rawHeader: string | string[] | undefined = readResponseHeaderCaseInsensitive(
      headers,
      CLOUD_DIALOGUE_FEATURES_HEADER,
    );
    const parsed: CloudDialogueFeatureSupport = parseNegotiatedDialogueFeatures(rawHeader);
    this.lastDialogueFeatures = parsed;
    return parsed;
  }

  private async requireDialogueAttachments(conversationId?: string): Promise<void> {
    if (this.lastDialogueFeatures.attachments === true) return;
    const page: CloudDialogueEventsPage = await this.events(0, 1, conversationId);
    if (page.supportedFeatures?.attachments !== true) {
      throw new MacGatewayError('server', 'attachments_unsupported', 0, 'attachments_unsupported');
    }
  }

  async messages(
    requestId: string,
    text: string,
    conversationId?: string,
    replyTo?: CloudDialogueReplyRefInput,
    attachments?: CloudDialogueAttachmentInput[],
  ): Promise<CloudDialogueReceipt> {
    if (!isValidCloudRequestId(requestId)) {
      throw new MacGatewayError('server', 'invalid_request', 400, 'invalid_request');
    }
    const cleanAttachments: CloudDialogueAttachmentInput[] = normalizeOutgoingAttachments(attachments);
    if (cleanAttachments.length === 0) {
      const textError: string | null = validateCloudDialogueText(text);
      if (textError !== null) {
        throw new MacGatewayError('server', textError, 400, 'invalid_request');
      }
    } else if (text.length > CLOUD_TEXT_MAX_LEN) {
      throw new MacGatewayError('server', '消息长度超过上限（24000 字符）', 400, 'invalid_request');
    }
    const body: CloudDialogueMessagePayload = { requestId: requestId, text: text };
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    if (convId.length > 0) body.conversationId = convId;
    if (replyTo !== undefined) {
      body.replyTo = {
        conversationId: replyTo.conversationId.trim(),
        originLedgerId: replyTo.originLedgerId.trim(),
        eventId: replyTo.eventId.trim(),
      };
    }
    if (cleanAttachments.length > 0) {
      await this.requireDialogueAttachments(conversationId);
      body.attachments = cleanAttachments;
    }
    const resp: SendResponse = await this.sendWithResponse(
      'POST',
      '/v2/dialogue/messages',
      JSON.stringify(body),
      buildCloudDialogueHeaders(),
    );
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const raw: CloudDialogueReceipt = this.parseJson<CloudDialogueReceipt>(resp.text);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(raw);
    receipt.supportedFeatures = features;
    return receipt;
  }

  async inputs(
    workItemId: string,
    requestId: string,
    text: string,
    conversationId?: string,
    replyTo?: CloudDialogueReplyRefInput,
    attachments?: CloudDialogueAttachmentInput[],
  ): Promise<CloudDialogueReceipt> {
    const targetId: string = workItemId.trim();
    if (targetId.length === 0 || !isValidCloudRequestId(requestId)) {
      throw new MacGatewayError('server', 'invalid_request', 400, 'invalid_request');
    }
    const cleanAttachments: CloudDialogueAttachmentInput[] = normalizeOutgoingAttachments(attachments);
    if (cleanAttachments.length === 0) {
      const textError: string | null = validateCloudDialogueText(text);
      if (textError !== null) {
        throw new MacGatewayError('server', textError, 400, 'invalid_request');
      }
    } else if (text.length > CLOUD_TEXT_MAX_LEN) {
      throw new MacGatewayError('server', '消息长度超过上限（24000 字符）', 400, 'invalid_request');
    }
    const body: CloudDialogueMessagePayload = { requestId: requestId, text: text };
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    if (convId.length > 0) body.conversationId = convId;
    if (replyTo !== undefined) {
      body.replyTo = {
        conversationId: replyTo.conversationId.trim(),
        originLedgerId: replyTo.originLedgerId.trim(),
        eventId: replyTo.eventId.trim(),
      };
    }
    if (cleanAttachments.length > 0) {
      await this.requireDialogueAttachments(conversationId);
      body.attachments = cleanAttachments;
    }
    const path: string = `/v2/work-items/${encodeURIComponent(targetId)}/inputs`;
    const resp: SendResponse = await this.sendWithResponse(
      'POST',
      path,
      JSON.stringify(body),
      buildCloudDialogueHeaders(),
    );
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const raw: CloudDialogueReceipt = this.parseJson<CloudDialogueReceipt>(resp.text);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(raw);
    receipt.supportedFeatures = features;
    return receipt;
  }

  async stop(workItemId: string, requestId: string, conversationId?: string): Promise<CloudDialogueReceipt> {
    const targetId: string = workItemId.trim();
    if (targetId.length === 0 || !isValidCloudRequestId(requestId)) {
      throw new MacGatewayError('server', 'invalid_request', 400, 'invalid_request');
    }
    const body: Record<string, string> = { 'requestId': requestId };
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    if (convId.length > 0) body['conversationId'] = convId;
    const path: string = `/v2/work-items/${encodeURIComponent(targetId)}/stop`;
    const resp: SendResponse = await this.sendWithResponse(
      'POST',
      path,
      JSON.stringify(body),
      buildCloudDialogueHeaders(),
    );
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const raw: CloudDialogueReceipt = this.parseJson<CloudDialogueReceipt>(resp.text);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(raw);
    receipt.supportedFeatures = features;
    return receipt;
  }

  async receipts(requestId: string, conversationId?: string): Promise<CloudDialogueReceipt> {
    if (!isValidCloudRequestId(requestId)) {
      throw new MacGatewayError('server', 'invalid_request', 400, 'invalid_request');
    }
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    const query: string = convId.length > 0 ? `?conversationId=${encodeURIComponent(convId)}` : '';
    const path: string = `/v2/dialogue/receipts/${encodeURIComponent(requestId)}${query}`;
    const resp: SendResponse = await this.sendWithResponse('GET', path, undefined, buildCloudDialogueHeaders());
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const raw: CloudDialogueReceipt = this.parseJson<CloudDialogueReceipt>(resp.text);
    const receipt: CloudDialogueReceipt = normalizeCloudDialogueReceipt(raw);
    receipt.supportedFeatures = features;
    return receipt;
  }

  async events(after: number = 0, limit: number = 100, conversationId?: string): Promise<CloudDialogueEventsPage> {
    const safeAfter: number = Math.max(0, Math.floor(after));
    const safeLimit: number = Math.max(1, Math.min(200, Math.floor(limit)));
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    const convQuery: string = convId.length > 0 ? `&conversationId=${encodeURIComponent(convId)}` : '';
    const path: string = `/v2/dialogue/events?after=${safeAfter}&limit=${safeLimit}${convQuery}`;
    const resp: SendResponse = await this.sendWithResponse('GET', path, undefined, buildCloudDialogueHeaders());
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const page: CloudDialogueEventsPage = this.parseJson<CloudDialogueEventsPage>(resp.text);
    const items: CloudDialogueEvent[] = Array.isArray(page.items)
      ? page.items.map((item: CloudDialogueEvent): CloudDialogueEvent => normalizeCloudDialogueEvent(item))
      : [];
    const normalized: CloudDialogueEventsPage = {
      items: items,
      nextCursor: typeof page.nextCursor === 'number' && Number.isFinite(page.nextCursor) ? page.nextCursor : safeAfter,
      supportedFeatures: features,
    };
    if (typeof page.soulRevision === 'number') normalized.soulRevision = page.soulRevision;
    normalized.memoryRev = typeof page.memoryRev === 'number' && Number.isFinite(page.memoryRev) && page.memoryRev >= 0
      ? Math.floor(page.memoryRev) : 0;
    if (typeof page.conversationId === 'string' && page.conversationId.trim().length > 0) {
      normalized.conversationId = page.conversationId.trim();
    }
    if (typeof page.epoch === 'number' && Number.isFinite(page.epoch)) normalized.epoch = page.epoch;
    return normalized;
  }

  async timeline(limit: number = 50, conversationId?: string): Promise<CloudDialogueEventsPage> {
    const safeLimit: number = Math.max(1, Math.min(200, Math.floor(limit)));
    const convId: string = typeof conversationId === 'string' ? conversationId.trim() : '';
    const convQuery: string = convId.length > 0 ? `&conversationId=${encodeURIComponent(convId)}` : '';
    const path: string = `/v2/dialogue/timeline?limit=${safeLimit}${convQuery}`;
    const resp: SendResponse = await this.sendWithResponse('GET', path, undefined, buildCloudDialogueHeaders());
    const features: CloudDialogueFeatureSupport = this.captureNegotiatedFeatures(resp.headers);
    const page: CloudDialogueEventsPage = this.parseJson<CloudDialogueEventsPage>(resp.text);
    const items: CloudDialogueEvent[] = Array.isArray(page.items)
      ? page.items.map((item: CloudDialogueEvent): CloudDialogueEvent => normalizeCloudDialogueEvent(item))
      : [];
    const normalized: CloudDialogueEventsPage = {
      items: items,
      nextCursor: typeof page.nextCursor === 'number' && Number.isFinite(page.nextCursor) ? page.nextCursor : 0,
      supportedFeatures: features,
    };
    if (typeof page.soulRevision === 'number') normalized.soulRevision = page.soulRevision;
    normalized.memoryRev = typeof page.memoryRev === 'number' && Number.isFinite(page.memoryRev) && page.memoryRev >= 0
      ? Math.floor(page.memoryRev) : 0;
    if (typeof page.conversationId === 'string' && page.conversationId.trim().length > 0) {
      normalized.conversationId = page.conversationId.trim();
    }
    if (typeof page.epoch === 'number' && Number.isFinite(page.epoch)) normalized.epoch = page.epoch;
    return normalized;
  }

  async putMessageReaction(
    eventId: string,
    req: CloudDialogueReactionRequest,
  ): Promise<CloudDialogueReactionResult> {
    const cleanEventId: string = eventId.trim();
    if (cleanEventId.length === 0 || !isValidCloudRequestId(req.requestId)) {
      throw new MacGatewayError('server', 'invalid_request', 400, 'invalid_request');
    }
    const payload: CloudDialogueReactionRequest = {
      conversationId: req.conversationId.trim(),
      originLedgerId: req.originLedgerId.trim(),
      requestId: req.requestId.trim(),
      baseSeq: Number.isFinite(req.baseSeq) && req.baseSeq >= 0 ? Math.floor(req.baseSeq) : 0,
      emoji: req.emoji !== null && req.emoji.trim().length > 0 ? req.emoji.trim() : null,
    };
    const fallbackTarget: MessageOriginRef = {
      conversationId: payload.conversationId,
      originLedgerId: payload.originLedgerId,
      eventId: cleanEventId,
    };
    const path: string = `/v2/dialogue/messages/${encodeURIComponent(cleanEventId)}/reaction`;
    const resp: SendResponse = await this.sendWithResponse(
      'PUT',
      path,
      JSON.stringify(payload),
      buildCloudDialogueHeaders(),
      undefined,
      [409],
    );
    this.captureNegotiatedFeatures(resp.headers);
    if (resp.statusCode === 409) {
      const envelope: ReactionConflictEnvelope = this.parseJson<ReactionConflictEnvelope>(resp.text);
      if (envelope.current == null || typeof envelope.current.seq !== 'number'
        || !Number.isSafeInteger(envelope.current.seq) || envelope.current.seq < 0
        || (envelope.current.emoji !== null && typeof envelope.current.emoji !== 'string')) {
        const code: string = envelope.error ?? 'reaction_conflict';
        throw new MacGatewayError('server', code, 409, code);
      }
      return normalizeCloudDialogueReactionResult(envelope.current, fallbackTarget, true);
    }
    const raw: Partial<CloudDialogueReactionResult> = this.parseJson<Partial<CloudDialogueReactionResult>>(resp.text);
    return normalizeCloudDialogueReactionResult(raw, fallbackTarget, false);
  }

  async getProactiveSummary(): Promise<ProactiveSummaryDto | null> {
    const text: string = await this.send('GET', '/v2/proactive/summary', undefined);
    const raw: RawProactiveSummaryPayload = this.parseJson<RawProactiveSummaryPayload>(text);
    return normalizeProactiveSummary(raw);
  }

  async patchProactiveRestraint(
    patch: ProactiveRestraintPatchPayload,
  ): Promise<ProactiveRestraintSnapshot> {
    const text: string = await this.send('PATCH', '/v2/proactive/restraint', JSON.stringify(patch));
    const parsed: RawProactiveSummaryPayload = this.parseJson<RawProactiveSummaryPayload>(text);
    const summary: ProactiveSummaryDto | null = normalizeProactiveSummary(parsed);
    if (summary === null) {
      throw new MacGatewayError('invalid', 'invalid restraint response');
    }
    const remaining = buildProactiveRestraintPatch(summary.restraint, patch);
    if (!remaining.ok || remaining.changedKeys.length > 0) {
      throw new MacGatewayError('invalid', '网关未应用请求的设置');
    }
    return summary.restraint;
  }

  async postProactiveSignalFeedback(
    signalId: string,
    action: 'opened' | 'replied' | 'dismiss' | 'snooze' | 'mute_topic',
    conversationId: string,
  ): Promise<ProactiveFeedbackResultDto> {
    const cleanId: string = signalId.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_signal_id', 400, 'invalid_signal_id');
    }
    const body: Record<string, string> = { 'action': action };
    const path: string = `/v2/proactive/signals/${encodeURIComponent(cleanId)}/feedback?conversationId=${encodeURIComponent(conversationId)}`;
    return this.parseJson<ProactiveFeedbackResultDto>(await this.send('POST', path, JSON.stringify(body)));
  }

  async getSoul(): Promise<CloudAgentSoulPayload> {
    return this.parseSoul(await this.send('GET', '/v2/soul', undefined));
  }

  async decide(
    sessionKey: string,
    toolCallId: string,
    allow: boolean,
    trustContext: MacDecisionTrustContext,
    canSendTrusted?: () => Promise<boolean>,
  ): Promise<void> {
    const trustedBiometric: boolean = isVerifiedForegroundBiometricTrust(trustContext);
    const body: Record<string, string | boolean> = {
      'sessionKey': sessionKey,
      'toolCallId': toolCallId,
      'allow': allow,
    };
    if (allow && trustedBiometric) {
      body['trustedForeground'] = true;
      body['biometricVerified'] = true;
    }
    const trustHeaders: Record<string, string> = buildMacDecisionTrustHeaders(trustContext);
    if (trustHeaders['X-Amber-Biometric-Verified'] === 'true' && canSendTrusted === undefined) {
      throw new MacGatewayError('invalid', '可信审批需要当前配对和前台认证');
    }
    await this.send('POST', '/v1/amber/decision', JSON.stringify(body), trustHeaders, canSendTrusted);
  }

  async fetchCloudConfiguration(): Promise<CloudConfigViewDto> {
    return this.parseJson<CloudConfigViewDto>(await this.send('GET', '/v2/configuration', undefined));
  }

  async fetchCloudImportKey(): Promise<CloudImportKeyDto> {
    return this.parseJson<CloudImportKeyDto>(await this.send('GET', '/v2/configuration/import-key', undefined));
  }

  async applyCloudConfigurationJwe(jwe: string): Promise<CloudConfigApplyReceipt> {
    const body: Record<string, string> = { 'jwe': jwe };
    return this.parseJson<CloudConfigApplyReceipt>(
      await this.send('POST', '/v2/configuration', JSON.stringify(body)),
    );
  }

  async putSoul(req: CloudAgentSoulPutRequest): Promise<CloudAgentSoulPayload> {
    return this.parseSoul(await this.send('PUT', '/v2/soul', JSON.stringify(req)));
  }

  private parseSoul(text: string): CloudAgentSoulPayload {
    const raw: CloudAgentSoulPayload = this.parseJson<CloudAgentSoulPayload>(text);
    if (!isValidSoulPayload(raw)) throw new MacGatewayError('invalid', 'invalid soul response');
    return raw;
  }

  async getMemoryChanges(
    since: number = 0,
    limit: number = MEMORY_SYNC_CHANGES_MAX_LIMIT,
  ): Promise<MemorySyncChangesResponse> {
    const safeSince: number = Number.isFinite(since) && since >= 0 ? Math.floor(since) : 0;
    const safeLimit: number = Number.isFinite(limit)
      ? Math.max(1, Math.min(MEMORY_SYNC_CHANGES_MAX_LIMIT, Math.floor(limit)))
      : MEMORY_SYNC_CHANGES_MAX_LIMIT;
    const path: string = `/v2/memory/changes?since=${safeSince}&limit=${safeLimit}`;
    const raw: MemorySyncChangesResponse = this.parseJson<MemorySyncChangesResponse>(
      await this.send('GET', path, undefined),
    );
    if (raw === null || !Array.isArray(raw.items) || !Number.isSafeInteger(raw.nextRev)
      || raw.nextRev < 0 || typeof raw.hasMore !== 'boolean') {
      throw new MacGatewayError('invalid', 'invalid memory changes response');
    }
    const items: SyncMemory[] = [];
    for (const entry of raw.items) {
      const normalized: SyncMemory | null = normalizeSyncMemory(entry);
      if (normalized === null || !Number.isSafeInteger(entry.rev) || entry.rev < 0 || typeof entry.content !== 'string') {
        throw new MacGatewayError('invalid', 'invalid memory change item');
      }
      items.push(normalized);
    }
    return {
      items,
      nextRev: raw.nextRev,
      hasMore: raw.hasMore === true,
      resetRequired: raw.resetRequired === true,
    };
  }

  async postMemoryBatch(req: MemorySyncBatchRequest): Promise<MemorySyncBatchResponse> {
    if (!Array.isArray(req.ops) || req.ops.length > MEMORY_SYNC_BATCH_MAX_OPS) {
      throw new MacGatewayError('invalid', '记忆同步批次超过 50 条上限');
    }
    const payload: string = JSON.stringify(req);
    if (utf8ByteLength(payload) > MEMORY_SYNC_BATCH_MAX_BYTES) {
      throw new MacGatewayError('invalid', '记忆同步批次超过 128 KiB 上限');
    }
    const raw: MemorySyncBatchResponse = this.parseJson<MemorySyncBatchResponse>(
      await this.send('POST', '/v2/memory/batch', payload),
    );
    const results: MemorySyncBatchResultItem[] = [];
    if (Array.isArray(raw.results)) {
      for (const item of raw.results) {
        if (item === null || item === undefined) continue;
        const normalizedCurrent: SyncMemory | null = normalizeSyncMemory(item.current);
        const normalizedItem: MemorySyncBatchResultItem = {
          opId: typeof item.opId === 'string' ? item.opId : '',
          uid: typeof item.uid === 'string' ? item.uid : '',
          status: item.status,
          rev: typeof item.rev === 'number' && Number.isFinite(item.rev) && item.rev >= 0
            ? Math.floor(item.rev) : 0,
        };
        if (typeof item.canonicalUid === 'string' && item.canonicalUid.trim().length > 0) {
          normalizedItem.canonicalUid = item.canonicalUid.trim();
        }
        if (normalizedCurrent !== null) {
          normalizedItem.current = normalizedCurrent;
        }
        if (typeof item.reason === 'string' && item.reason.length > 0) {
          normalizedItem.reason = item.reason;
        }
        results.push(normalizedItem);
      }
    }
    const memoryRev: number = typeof raw.memoryRev === 'number' && Number.isFinite(raw.memoryRev) && raw.memoryRev >= 0
      ? Math.floor(raw.memoryRev) : 0;
    return { results, memoryRev };
  }

  // ── DeviceToolMailbox (device-tool/1) ──

  async putDeviceCapabilities(req: DeviceCapabilitiesRegisterRequest): Promise<void> {
    await this.send('PUT', '/v2/devices/self/capabilities', JSON.stringify(req));
  }

  async pollDeviceCalls(waitSeconds: number = DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS): Promise<DeviceCallPollItem[]> {
    const safeWait: number = Number.isFinite(waitSeconds)
      ? Math.max(0, Math.min(DEVICE_TOOL_MAX_POLL_WAIT_SECONDS, Math.floor(waitSeconds)))
      : DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS;
    const timeoutMs: number = Math.max(30000, (safeWait + 10) * 1000);
    const resp: SendResponse = await this.sendWithResponse(
      'GET',
      `/v2/devices/self/calls?wait=${safeWait}`,
      undefined,
      undefined,
      undefined,
      undefined,
      timeoutMs,
      this.mailboxPollEpoch,
    );
    if (resp.text.trim().length === 0) return [];
    const parsed: Partial<DeviceCallPollItem>[] = this.parseJson<Partial<DeviceCallPollItem>[]>(resp.text);
    return normalizeDeviceCallPollItems(parsed);
  }

  cancelDeviceCallPoll(): void {
    this.mailboxPollEpoch++;
    try {
      this.mailboxPollSession?.cancel();
    } catch (_e) {
      // 请求可能恰好已返回；当前代次的响应仍会被丢弃。
    }
  }

  async postDeviceCallResult(callId: string, payload: DeviceCallResultPayload): Promise<void> {
    const cleanId: string = callId.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_call_id', 400, 'invalid_request');
    }
    await this.send('POST', `/v2/devices/self/calls/${encodeURIComponent(cleanId)}/result`, JSON.stringify(payload));
  }

  async getDeviceCapabilities(): Promise<DeviceCapabilitiesSnapshot[]> {
    const response = await this.sendWithResponse('GET', '/v2/devices/capabilities?peerDirect=1', undefined);
    const marker = readResponseHeaderCaseInsensitive(response.headers, 'X-Amber-Peer-Direct');
    const complete = marker === '1' || (Array.isArray(marker) && marker.length === 1 && marker[0] === '1');
    if (!complete && response.text.trim().length === 0) return [];
    const raw = this.parseJson<Partial<DeviceCapabilitiesSnapshot>[]>(response.text);
    const devices = normalizeDeviceCapabilitiesSnapshots(raw);
    if (complete && (!Array.isArray(raw) || !attachPeerAdvertisements(devices,
      raw.map((item: Partial<DeviceCapabilitiesSnapshot>) => item?.peerDirect), this.selfDeviceId))) {
      throw new MacGatewayError('invalid', '无法核对配对设备列表');
    }
    return sortOnlineDevicesByPresence(devices);
  }

  async renameDevice(deviceId: string, name: string): Promise<DeviceRenameResult> {
    const cleanId: string = deviceId.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_device_id', 400, 'invalid_request');
    }
    const trimmedName: string = name.trim();
    if (trimmedName.length === 0 || trimmedName.length > DEVICE_NAME_MAX_LENGTH) {
      throw new MacGatewayError('server', 'invalid_device_name', 400, 'invalid_request');
    }
    const reqBody: DeviceRenameRequest = { name: trimmedName };
    const text: string = await this.send(
      'PATCH',
      `/v2/devices/${encodeURIComponent(cleanId)}`,
      JSON.stringify(reqBody),
    );
    if (text.trim().length === 0) {
      return { ok: true, deviceId: cleanId, name: trimmedName };
    }
    const raw: RawDeviceRenameResponse = this.parseJson<RawDeviceRenameResponse>(text);
    if (raw.ok === false) {
      throw new MacGatewayError('invalid', 'device_rename_rejected');
    }
    const resolvedId: string = typeof raw.deviceId === 'string' && raw.deviceId.trim().length > 0
      ? raw.deviceId.trim()
      : cleanId;
    const resolvedName: string = typeof raw.name === 'string' && raw.name.trim().length > 0
      ? raw.name.trim()
      : trimmedName;
    return { ok: true, deviceId: resolvedId, name: resolvedName };
  }

  // ── Plan A Phase 1: 设备级统一实时事件通道 & 被动活跃会话快照 ──

  async pollSelfDeviceEvents(
    sinceSeq: number = 0,
    waitSeconds: number = DEVICE_EVENTS_DEFAULT_WAIT_SECONDS,
  ): Promise<DeviceEventsResponse> {
    const safeSince: number = Number.isFinite(sinceSeq) && sinceSeq > 0 ? Math.floor(sinceSeq) : 0;
    const safeWait: number = Number.isFinite(waitSeconds)
      ? Math.max(0, Math.min(DEVICE_EVENTS_MAX_WAIT_SECONDS, Math.floor(waitSeconds)))
      : DEVICE_EVENTS_DEFAULT_WAIT_SECONDS;
    const timeoutMs: number = Math.max(30000, (safeWait + 10) * 1000);
    const resp: SendResponse = await this.sendWithResponse(
      'GET',
      `/v2/devices/self/events?sinceSeq=${safeSince}&wait=${safeWait}`,
      undefined,
      undefined,
      undefined,
      undefined,
      timeoutMs,
      undefined,
      undefined,
      this.eventsPollEpoch,
    );
    const parsed: RawDeviceEventsResponse = this.parseJson<RawDeviceEventsResponse>(resp.text);
    if (parsed === null || !Array.isArray(parsed.events) || parsed.latestSeq === undefined
      || !Number.isSafeInteger(parsed.latestSeq) || parsed.latestSeq < 0) {
      throw new MacGatewayError('invalid', 'invalid device events response');
    }
    return normalizeDeviceEventsResponse(parsed);
  }

  cancelSelfDeviceEventsPoll(): void {
    this.eventsPollEpoch++;
    try {
      this.eventsPollSession?.cancel();
    } catch (_e) {
      // 请求可能恰好已返回；当前代次的响应仍会被丢弃。
    }
  }

  async putSelfDeviceCheckpoint(
    req: DeviceSessionCheckpointUpsertRequest,
    slot?: RemoteGatewaySlot,
  ): Promise<DeviceSessionCheckpoint | null> {
    const wireBody: string = serializeDeviceSessionCheckpointRequest(req);
    const text: string = await this.send('PUT', '/v2/devices/self/checkpoint', wireBody);
    if (text.trim().length === 0) return null;
    const parsed: RawDeviceSessionCheckpoint = this.parseJson<RawDeviceSessionCheckpoint>(text);
    return normalizeDeviceSessionCheckpoint(parsed, slot);
  }

  async getDeviceCheckpoints(slot?: RemoteGatewaySlot): Promise<DeviceCheckpointsResponse> {
    const text: string = await this.send('GET', '/v2/devices/checkpoints', undefined);
    if (text.trim().length === 0) return { checkpoints: [], serverTimeMs: 0 };
    const parsed: RawDeviceCheckpointsResponse = this.parseJson<RawDeviceCheckpointsResponse>(text);
    return normalizeDeviceCheckpointsResponse(parsed, slot);
  }

  // ── Amber Drop (/v2/relay/items) ──

  async createRelayItem(req: AmberRelayCreateRequest): Promise<AmberRelayItemMeta> {
    const errMsg: string | null = validateRelayCreateRequest(req);
    if (errMsg !== null) {
      throw new MacGatewayError('server', errMsg, 400, 'invalid_request');
    }
    const resp: SendResponse = await this.sendWithResponse(
      'POST',
      '/v2/relay/items',
      JSON.stringify(req),
      undefined,
      undefined,
      undefined,
      60000,
    );
    const parsed: Partial<AmberRelayItemMeta> = this.parseJson<Partial<AmberRelayItemMeta>>(resp.text);
    const meta: AmberRelayItemMeta | null = normalizeRelayItemMeta(parsed);
    if (meta === null) {
      throw new MacGatewayError('invalid', 'invalid relay item response');
    }
    return meta;
  }

  async listRelayItems(sinceMs?: number, targetSelf: boolean = true): Promise<AmberRelayListResponse> {
    const queryParts: string[] = [];
    if (sinceMs !== undefined && Number.isFinite(sinceMs) && sinceMs > 0) {
      queryParts.push(`since=${Math.floor(sinceMs)}`);
    }
    if (targetSelf) {
      queryParts.push('targetSelf=true');
    }
    const query: string = queryParts.length > 0 ? `?${queryParts.join('&')}` : '';
    const text: string = await this.send('GET', `/v2/relay/items${query}`, undefined);
    const parsed: Partial<AmberRelayListResponse> = this.parseJson<Partial<AmberRelayListResponse>>(text);
    return normalizeRelayListResponse(parsed);
  }

  async getRelayItem(id: string): Promise<AmberRelayItemDetail> {
    const cleanId: string = id.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_relay_id', 400, 'invalid_request');
    }
    const resp: SendResponse = await this.sendWithResponse(
      'GET',
      `/v2/relay/items/${encodeURIComponent(cleanId)}`,
      undefined,
      undefined,
      undefined,
      undefined,
      60000,
      undefined,
      Math.ceil(AMBER_RELAY_MAX_BYTES / 3) * 4 + 4096,
    );
    const parsed: Partial<AmberRelayItemDetail> = this.parseJson<Partial<AmberRelayItemDetail>>(resp.text);
    const detail: AmberRelayItemDetail | null = normalizeRelayItemDetail(parsed);
    if (detail === null || detail.id !== cleanId) {
      throw new MacGatewayError('invalid', 'invalid relay item detail');
    }
    return detail;
  }

  async deleteRelayItem(id: string): Promise<AmberRelayDeleteResponse> {
    const cleanId: string = id.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_relay_id', 400, 'invalid_request');
    }
    const text: string = await this.send('DELETE', `/v2/relay/items/${encodeURIComponent(cleanId)}`, undefined);
    const parsed: AmberRelayDeleteResponse = this.parseJson<AmberRelayDeleteResponse>(text);
    if (parsed === null || typeof parsed.deleted !== 'boolean' || parsed.id !== cleanId) {
      throw new MacGatewayError('invalid', 'invalid relay delete response');
    }
    return parsed;
  }

  // ── #3 Approve Anywhere (/v2/approvals) ──

  async getPendingApprovals(slot?: RemoteGatewaySlot): Promise<PendingApprovalsListResponse> {
    const text: string = await this.send('GET', '/v2/approvals/pending', undefined);
    if (text.trim().length === 0) return { items: [], serverTimeMs: 0 };
    const parsed: RawPendingApprovalsEnvelope = this.parseJson<RawPendingApprovalsEnvelope>(text);
    return normalizePendingApprovalsResponse(parsed, slot);
  }

  async resolveApproval(
    id: string,
    req: ApprovalResolveRequest,
    byVoice: boolean = false,
    canSend?: () => Promise<boolean>,
    trustContext?: MacDecisionTrustContext,
  ): Promise<ApprovalResolveResponse> {
    const cleanId: string = id.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_approval_id', 400, 'invalid_request');
    }
    const trustedBiometric: boolean = !byVoice && req.decision === 'approve'
      && isVerifiedForegroundBiometricTrust(trustContext);
    const headers: Record<string, string> = trustedBiometric && trustContext !== undefined
      ? buildMacDecisionTrustHeaders(trustContext)
      : { 'X-Amber-Surface': byVoice ? 'voice' : (trustContext?.surface ?? 'app') };
    const wireReq: ApprovalResolveRequest = {
      decision: req.decision,
      answer: req.answer,
      reason: req.reason,
      actorDeviceId: req.actorDeviceId,
      actorPlatform: req.actorPlatform,
    };
    if (trustedBiometric) {
      wireReq.trustedForeground = true;
      wireReq.biometricVerified = true;
    }
    const response: SendResponse = await this.sendWithResponse(
      'POST',
      `/v2/approvals/${encodeURIComponent(cleanId)}/resolve`,
      JSON.stringify(wireReq),
      headers,
      canSend,
    );
    const parsed: RawApprovalResolveResponse = this.parseJson<RawApprovalResolveResponse>(response.text);
    const normalized: ApprovalResolveResponse | null = normalizeApprovalResolveResponse(parsed, cleanId);
    const expected: string = req.decision === 'approve' ? 'approved' : (req.decision === 'deny' ? 'denied' : 'answered');
    if (normalized === null || !(normalized.status === expected || normalized.status === 'already_resolved'
      || normalized.status === 'expired' || normalized.status === 'failed'
      || isApprovalResolveDeniedOrRejected(normalized.status) || isApprovalResolveWaitingOrSuspended(normalized.status))) {
      throw new MacGatewayError('invalid', 'invalid approval resolve response');
    }
    return normalized;
  }

  // ── #4 DeviceContextSnapshot (/v2/device-context/snapshot) ──

  async putDeviceContextSnapshot(
    payload: DeviceContextSnapshotPutPayload,
    canSend?: () => Promise<boolean>,
  ): Promise<DeviceContextSnapshotStatusResponse> {
    const response: SendResponse = await this.sendWithResponse(
      'PUT', '/v2/device-context/snapshot', JSON.stringify(payload), undefined, canSend, undefined, 8000,
    );
    const parsed: RawDeviceContextSnapshotStatus = this.parseJson<RawDeviceContextSnapshotStatus>(response.text);
    return normalizeDeviceContextStatusResponse(parsed);
  }

  async deleteDeviceContextSnapshot(): Promise<void> {
    await this.sendWithResponse('DELETE', '/v2/device-context/snapshot', undefined, undefined, undefined, undefined, 8000);
  }

  async getDeviceContextSnapshot(): Promise<DeviceContextSnapshotStatusResponse> {
    const text: string = await this.send('GET', '/v2/device-context/snapshot', undefined);
    const parsed: RawDeviceContextSnapshotStatus = this.parseJson<RawDeviceContextSnapshotStatus>(text);
    return normalizeDeviceContextStatusResponse(parsed);
  }

  // ── Track H-2 Cross-Device Health Sync (/v2/health/summary, /v2/health/detail) ──

  async getHealthSummary(query: CloudHealthSummaryQuery = {}): Promise<JsonObject> {
    const path: string = buildCloudHealthSummaryPath(query);
    const text: string = await this.send('GET', path, undefined);
    if (text.trim().length === 0) return {};
    return this.parseJson<JsonObject>(text);
  }

  async getHealthDetail(query: CloudHealthDetailQuery): Promise<JsonObject> {
    const path: string = buildCloudHealthDetailPath(query);
    const text: string = await this.send('GET', path, undefined);
    if (text.trim().length === 0) return {};
    return this.parseJson<JsonObject>(text);
  }

  // ── #5 PersonalTodo & Rules Sync (/v2/todos, /v2/rules) ──

  async getTodos(sinceMs?: number): Promise<TodoSyncListResponse> {
    const query: string = sinceMs !== undefined && Number.isFinite(sinceMs) && sinceMs > 0
      ? `?since=${Math.floor(sinceMs)}`
      : '';
    const text: string = await this.send('GET', `/v2/todos${query}`, undefined);
    const parsed: RawTodoSyncListResponse = this.parseJson<RawTodoSyncListResponse>(text);
    const response: TodoSyncListResponse = normalizeTodoSyncListResponse(parsed);
    if (parsed === null || !Array.isArray(parsed.items) || response.items.length !== parsed.items.length) {
      throw new MacGatewayError('invalid', 'invalid todo sync list');
    }
    return response;
  }

  async postTodosBatch(req: TodoSyncBatchRequest): Promise<TodoSyncBatchResponse> {
    const text: string = await this.send('POST', '/v2/todos/batch', JSON.stringify(req));
    const parsed: RawTodoSyncBatchResponse = this.parseJson<RawTodoSyncBatchResponse>(text);
    const response: TodoSyncBatchResponse = normalizeTodoSyncBatchResponse(parsed);
    if (parsed === null || !Array.isArray(parsed.items) || response.items.length !== parsed.items.length) {
      throw new MacGatewayError('invalid', 'invalid todo sync batch');
    }
    return response;
  }

  async getRules(status?: ProceduralRuleStatus, scope?: string): Promise<ProceduralRuleListResponse> {
    const queryParts: string[] = [];
    if (status !== undefined) queryParts.push(`status=${encodeURIComponent(status)}`);
    if (scope !== undefined && scope.trim().length > 0) queryParts.push(`scope=${encodeURIComponent(scope.trim())}`);
    const query: string = queryParts.length > 0 ? `?${queryParts.join('&')}` : '';
    const text: string = await this.send('GET', `/v2/rules${query}`, undefined);
    const parsed: RawProceduralRuleListResponse = this.parseJson<RawProceduralRuleListResponse>(text);
    const response: ProceduralRuleListResponse = normalizeProceduralRuleListResponse(parsed);
    if (parsed === null || !Array.isArray(parsed.rules) || response.rules.length !== parsed.rules.length) {
      throw new MacGatewayError('invalid', 'invalid procedural rule list');
    }
    return response;
  }

  // ── #7 Conversation Handoff (/v2/handoff) ──

  async createHandoff(
    req: ConversationHandoffCreateRequest,
    slot?: RemoteGatewaySlot,
  ): Promise<ConversationHandoffItem> {
    const errMsg: string | null = validateHandoffCreateRequest(req);
    if (errMsg !== null) {
      throw new MacGatewayError('server', errMsg, 400, 'invalid_request');
    }
    const deviceName: string = deviceInfo.marketName || '鸿蒙设备';
    const wireBody: string = serializeHandoffWirePayload(req, deviceName);
    let text: string;
    try {
      text = await this.send('POST', '/v2/handoff', wireBody);
    } catch (e) {
      const err: Error = e instanceof Error ? e : new Error(String(e));
      if (!(err instanceof MacGatewayError) || err.statusCode !== 413) throw err;
      const compactBody: string = serializeHandoffWirePayload(req, deviceName, 64 * 1024);
      if (compactBody === wireBody) throw err;
      text = await this.send('POST', '/v2/handoff', compactBody);
    }
    const parsed: RawConversationHandoffItem = this.parseJson<RawConversationHandoffItem>(text);
    const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(parsed, slot);
    if (item === null) {
      throw new MacGatewayError('invalid', 'invalid handoff response');
    }
    return item;
  }

  async getLatestHandoffs(sinceMs?: number, slot?: RemoteGatewaySlot): Promise<ConversationHandoffListResponse> {
    const query: string = sinceMs !== undefined && Number.isFinite(sinceMs) && sinceMs > 0
      ? `?since=${Math.floor(sinceMs)}`
      : '';
    const text: string = await this.send('GET', `/v2/handoff/latest${query}`, undefined);
    if (text.trim().length === 0) return { items: [], serverTimeMs: 0 };
    const parsed: RawConversationHandoffListResponse = this.parseJson<RawConversationHandoffListResponse>(text);
    return normalizeConversationHandoffListResponse(parsed, slot);
  }

  async deleteHandoff(id: string): Promise<ConversationHandoffDeleteResponse> {
    const cleanId: string = id.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', 'invalid_handoff_id', 400, 'invalid_request');
    }
    const text: string = await this.send('DELETE', `/v2/handoff/${encodeURIComponent(cleanId)}`, undefined);
    const parsed: RawConversationHandoffDeleteResponse = this.parseJson<RawConversationHandoffDeleteResponse>(text);
    if (parsed === null || parsed.deleted !== true || parsed.id !== cleanId) {
      throw new MacGatewayError('invalid', 'invalid handoff delete response');
    }
    return { deleted: true, id: cleanId };
  }

  // ── §2.1 客户端发起设备调用 (/v2/devices/{targetDeviceId}/calls) ──

  async createDeviceCall(
    targetDeviceId: string,
    req: CrossDeviceCallRequest,
    canSend?: () => Promise<boolean>,
  ): Promise<CrossDeviceCallResponse> {
    const cleanTarget: string = targetDeviceId.trim();
    if (cleanTarget.length === 0) {
      throw new MacGatewayError('server', '缺少目标设备', 400, 'invalid_request');
    }
    const safeWait: number = req.waitSeconds !== undefined && Number.isFinite(req.waitSeconds)
      ? Math.max(0, Math.min(25, Math.floor(req.waitSeconds)))
      : 25;
    const timeoutMs: number = Math.max(30000, (safeWait + 10) * 1000);
    const payload: CrossDeviceCallRequest = {
      tool: req.tool,
      arguments: req.arguments,
      waitSeconds: safeWait,
    };
    if (req.conversationId !== undefined && req.conversationId.trim().length > 0) {
      payload.conversationId = req.conversationId.trim();
    }
    const response: SendResponse = await this.sendWithResponse(
      'POST',
      `/v2/devices/${encodeURIComponent(cleanTarget)}/calls`,
      JSON.stringify(payload),
      undefined,
      canSend,
      undefined,
      timeoutMs,
    );
    const parsed: RawCrossDeviceCallResponse = this.parseJson<RawCrossDeviceCallResponse>(response.text);
    const normalized: CrossDeviceCallResponse | null = normalizeCrossDeviceCallResponse(parsed);
    if (normalized === null) {
      throw new MacGatewayError('invalid', '远端设备返回了无法识别的结果');
    }
    return normalized;
  }

  async getDeviceCall(callId: string): Promise<CrossDeviceCallResponse> {
    const cleanId: string = callId.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', '缺少调用编号', 400, 'invalid_request');
    }
    const text: string = await this.send('GET', `/v2/devices/calls/${encodeURIComponent(cleanId)}`, undefined);
    const parsed: RawCrossDeviceCallResponse = this.parseJson<RawCrossDeviceCallResponse>(text);
    const normalized: CrossDeviceCallResponse | null = normalizeCrossDeviceCallResponse(parsed);
    if (normalized === null) {
      throw new MacGatewayError('invalid', '远端设备返回了无法识别的结果');
    }
    return normalized;
  }

  // ── §2.2 远程看屏 (/v2/devices/screen-peek，放开跨平台，支持 uploadToRelay) ──

  async requestScreenPeek(targetDeviceId?: string, uploadToRelay: boolean = true): Promise<RemoteScreenPeekResponse> {
    const body: RemoteScreenPeekRequest = { maxEdgePx: 1280 };
    if (targetDeviceId !== undefined && targetDeviceId.trim().length > 0) {
      body.deviceId = targetDeviceId.trim();
    }
    if (uploadToRelay) {
      body.uploadToRelay = true;
    }
    const response: SendResponse = await this.sendWithResponse(
      'POST', '/v2/devices/screen-peek', JSON.stringify(body), undefined, undefined, undefined, 30000, undefined, 1024 * 1024,
    );
    const result: RemoteScreenPeekResponse = this.parseJson<RemoteScreenPeekResponse>(response.text);
    if (result === null || (result.status !== 'ok' && result.status !== 'offline' && result.status !== 'error')) {
      throw new MacGatewayError('invalid', 'invalid screen peek response');
    }
    return result;
  }

  // ── §2.4 跨设备事件汇总 (/v2/cross-device/inbox) ──

  async getCrossDeviceInbox(sinceMs?: number, slot: RemoteGatewaySlot = 'cloud'): Promise<CrossDeviceInboxResponse> {
    const query: string = sinceMs !== undefined && Number.isFinite(sinceMs) && sinceMs > 0
      ? `?since=${Math.floor(sinceMs)}`
      : '';
    const text: string = await this.send('GET', `/v2/cross-device/inbox${query}`, undefined);
    if (text.trim().length === 0) {
      return { now: 0, approvals: [], handoffs: [], relayItems: [], callReceipts: [] };
    }
    const parsed: RawCrossDeviceInboxResponse = this.parseJson<RawCrossDeviceInboxResponse>(text);
    return normalizeCrossDeviceInboxResponse(parsed, slot);
  }

  // ── 二期 B：SSE 实时事件流 (GET /v2/events/stream，复用 SPKI pinning) ──

  openEventStream(options: CrossDeviceEventStreamOptions): CrossDeviceEventStreamHandle {
    let closed: boolean = false;
    let activeSession: rcp.Session | null = null;
    const close = (): void => {
      if (closed) return;
      closed = true;
      const sess: rcp.Session | null = activeSession;
      activeSession = null;
      if (sess !== null) {
        try { sess.cancel(); } catch (_e) {}
        try { sess.close(); } catch (_e) {}
      }
    };

    const run = async (): Promise<void> => {
      const queryParts: string[] = [];
      if (options.afterSeq !== undefined && Number.isFinite(options.afterSeq) && options.afterSeq > 0) {
        queryParts.push(`after=${Math.floor(options.afterSeq)}`);
      }
      if (options.topics !== undefined && options.topics.length > 0) {
        queryParts.push(`topics=${encodeURIComponent(options.topics.join(','))}`);
      }
      queryParts.push(`deviceState=${options.deviceState ?? 'active'}`);
      const path: string = `/v2/events/stream?${queryParts.join('&')}`;
      const headers: rcp.RequestHeaders = {
        'accept': 'text/event-stream',
        'cache-control': 'no-cache',
      };
      if (this.token !== null) headers['authorization'] = `Bearer ${this.token}`;
      if (options.afterSeq !== undefined && Number.isFinite(options.afterSeq) && options.afterSeq > 0) {
        headers['last-event-id'] = `${Math.floor(options.afterSeq)}`;
      }
      const pin: rcp.CertificatePinning = {
        kind: 'public-key',
        publicKeyHash: this.fingerprint,
        hashAlgorithm: 'SHA-256',
      };

      let sawPinMismatch: boolean = false;
      for (const address of this.ordered()) {
        if (closed) return;
        const host: string = address.indexOf(':') >= 0 ? `[${address}]` : address;
        const decoder: util.TextDecoder = util.TextDecoder.create('utf-8', { ignoreBOM: true });
        let connectedNotified: boolean = false;
        const parser: CrossDeviceSseParser = new CrossDeviceSseParser({
          onEnvelope: (env: CrossDeviceSseEnvelope): void => {
            if (!closed) options.onEvent(env);
          },
          onPing: (): void => {
            if (!closed) options.onActivity?.();
          },
        });
        const eventsHandler: rcp.HttpEventsHandler = {
          onHeaderReceive: (respHeaders: rcp.ResponseHeaders): void => {
            if (closed) return;
            options.onActivity?.();
            const rawCt: string | string[] | undefined = readResponseHeaderCaseInsensitive(
              respHeaders as Record<string, string | string[] | undefined>,
              'content-type',
            );
            const ctStr: string = Array.isArray(rawCt) ? (rawCt[0] ?? '') : (rawCt ?? '');
            if (ctStr.toLowerCase().indexOf('text/event-stream') >= 0 && !connectedNotified) {
              connectedNotified = true;
              this.preferred = address;
              options.onConnected?.();
            }
          },
          onDataReceive: (incomingData: ArrayBuffer): number => {
            if (closed || !connectedNotified) return incomingData.byteLength;
            options.onActivity?.();
            const chunkText: string = decoder.decodeToString(new Uint8Array(incomingData), { stream: true });
            parser.feed(chunkText);
            return incomingData.byteLength;
          },
          onDataEnd: (): void => {
            if (!closed) {
              const tail: string = decoder.decodeToString(new Uint8Array(0), { stream: false });
              if (tail.length > 0) parser.feed(tail);
              parser.flush();
            }
          },
          onCanceled: (): void => {},
        };
        const config: rcp.Configuration = {
          security: { remoteValidation: 'skip', certificatePinning: pin },
          transfer: { autoRedirect: false, timeout: { connectMs: 8000, transferMs: 0 } },
          tracing: { httpEventsHandler: eventsHandler },
        };
        const session: rcp.Session = rcp.createSession();
        activeSession = session;
        try {
          const response: rcp.Response = await session.fetch(
            new rcp.Request(`https://${host}:${this.port}${path}`, 'GET', headers, undefined, undefined, undefined, config),
          );
          if (closed) return;
          if (response.statusCode === 401) {
            options.onError(new MacGatewayError('unauthorized', 'unauthorized', 401, 'unauthorized'));
            return;
          }
          if (isCrossDeviceEndpointUnsupportedStatus(response.statusCode)) {
            options.onError(new MacGatewayError('server', 'sse_unsupported', response.statusCode, 'unsupported'));
            return;
          }
          if (response.statusCode < 200 || response.statusCode >= 300) {
            options.onError(new MacGatewayError('server', `sse_status_${response.statusCode}`, response.statusCode));
            return;
          }
          options.onClose?.();
          return;
        } catch (e) {
          if (closed) return;
          const err: BusinessError = e as BusinessError;
          if (err.code === PIN_MISMATCH_CODE) sawPinMismatch = true;
          if (connectedNotified) {
            options.onClose?.();
            return;
          }
          continue;
        } finally {
          if (activeSession === session) activeSession = null;
          try { session.close(); } catch (_e) {}
        }
      }
      if (!closed) {
        options.onError(sawPinMismatch
          ? new MacGatewayError('certificate', 'certificate mismatch')
          : new MacGatewayError('unreachable', 'unreachable'));
      }
    };

    run().catch((e: Error): void => {
      if (!closed) options.onError(e);
    });
    return { close };
  }

  // ── 二期 C §3.3：局域网直连加速票据与数据面传输（1.5s 超时自动回退云端） ──

  async issueLanTicket(targetDeviceId: string, req: LanTicketRequest): Promise<LanTicketResponse> {
    const cleanId: string = targetDeviceId.trim();
    if (cleanId.length === 0) {
      throw new MacGatewayError('server', '缺少目标设备', 400, 'invalid_request');
    }
    const text: string = await this.send(
      'POST',
      `/v2/devices/${encodeURIComponent(cleanId)}/lan-ticket`,
      JSON.stringify(req),
    );
    const parsed: RawLanTicketResponse = this.parseJson<RawLanTicketResponse>(text);
    const normalized: LanTicketResponse | null = normalizeLanTicketResponse(parsed);
    if (normalized === null) {
      throw new MacGatewayError('invalid', 'invalid lan ticket response');
    }
    return normalized;
  }

  async lanUploadFile(
    ticket: LanTicketResponse,
    bytes: Uint8Array,
    mimeType: string,
    filename: string,
  ): Promise<boolean> {
    if (!ticket.lanAccel.enabled || Date.now() >= ticket.expiresAtMs) return false;
    const pin: rcp.CertificatePinning = {
      kind: 'public-key',
      publicKeyHash: ticket.lanAccel.spkiFingerprint,
      hashAlgorithm: 'SHA-256',
    };
    const config: rcp.Configuration = {
      security: { remoteValidation: 'skip', certificatePinning: pin },
      transfer: { autoRedirect: false, timeout: { connectMs: LAN_CONNECT_TIMEOUT_MS, transferMs: 25000 } },
    };
    const headers: rcp.RequestHeaders = {
      'x-amber-lan-ticket': buildLanTicketHeaderValue(ticket.ticketId, ticket.secret),
      'content-type': mimeType || 'application/octet-stream',
      'x-amber-filename': encodeURIComponent(filename),
    };
    const ab: ArrayBuffer = bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength
      ? bytes.buffer as ArrayBuffer
      : bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
    for (const addr of ticket.lanAccel.addresses) {
      const host: string = addr.indexOf(':') >= 0 ? `[${addr}]` : addr;
      const session: rcp.Session = rcp.createSession();
      try {
        const resp: rcp.Response = await session.fetch(
          new rcp.Request(
            `https://${host}:${ticket.lanAccel.port}/lan/v1/transfers/${encodeURIComponent(ticket.ticketId)}`,
            'PUT',
            headers,
            ab,
            undefined,
            undefined,
            config,
          ),
        );
        if (resp.statusCode >= 200 && resp.statusCode < 300) return true;
        if (resp.statusCode === 401 || resp.statusCode === 410) return false;
      } catch (_e) {
        continue;
      } finally {
        try { session.close(); } catch (_e) {}
      }
    }
    return false;
  }

  async lanDownloadFile(ticket: LanTicketResponse): Promise<Uint8Array | null> {
    if (!ticket.lanAccel.enabled || Date.now() >= ticket.expiresAtMs) return null;
    const pin: rcp.CertificatePinning = {
      kind: 'public-key',
      publicKeyHash: ticket.lanAccel.spkiFingerprint,
      hashAlgorithm: 'SHA-256',
    };
    const config: rcp.Configuration = {
      security: { remoteValidation: 'skip', certificatePinning: pin },
      transfer: { autoRedirect: false, timeout: { connectMs: LAN_CONNECT_TIMEOUT_MS, transferMs: 25000 } },
    };
    const headers: rcp.RequestHeaders = {
      'x-amber-lan-ticket': buildLanTicketHeaderValue(ticket.ticketId, ticket.secret),
    };
    for (const addr of ticket.lanAccel.addresses) {
      const host: string = addr.indexOf(':') >= 0 ? `[${addr}]` : addr;
      const session: rcp.Session = rcp.createSession();
      try {
        const resp: rcp.Response = await session.fetch(
          new rcp.Request(
            `https://${host}:${ticket.lanAccel.port}/lan/v1/transfers/${encodeURIComponent(ticket.ticketId)}`,
            'GET',
            headers,
            undefined,
            undefined,
            undefined,
            config,
          ),
        );
        if (resp.statusCode >= 200 && resp.statusCode < 300 && resp.body !== undefined && resp.body.byteLength > 0) {
          return new Uint8Array(resp.body);
        }
        if (resp.statusCode === 401 || resp.statusCode === 410) return null;
      } catch (_e) {
        continue;
      } finally {
        try { session.close(); } catch (_e) {}
      }
    }
    return null;
  }

  async lanScreenPeek(ticket: LanTicketResponse, maxEdgePx: number = 1280): Promise<Uint8Array | null> {
    if (!ticket.lanAccel.enabled || Date.now() >= ticket.expiresAtMs) return null;
    const pin: rcp.CertificatePinning = {
      kind: 'public-key',
      publicKeyHash: ticket.lanAccel.spkiFingerprint,
      hashAlgorithm: 'SHA-256',
    };
    const config: rcp.Configuration = {
      security: { remoteValidation: 'skip', certificatePinning: pin },
      transfer: { autoRedirect: false, timeout: { connectMs: LAN_CONNECT_TIMEOUT_MS, transferMs: 5000 } },
    };
    const headers: rcp.RequestHeaders = {
      'x-amber-lan-ticket': buildLanTicketHeaderValue(ticket.ticketId, ticket.secret),
      'accept': 'image/jpeg',
    };
    const edge: number = Math.max(320, Math.min(2048, Math.floor(maxEdgePx)));
    for (const addr of ticket.lanAccel.addresses) {
      const host: string = addr.indexOf(':') >= 0 ? `[${addr}]` : addr;
      const session: rcp.Session = rcp.createSession();
      try {
        const resp: rcp.Response = await session.fetch(
          new rcp.Request(
            `https://${host}:${ticket.lanAccel.port}/lan/v1/screen/${encodeURIComponent(ticket.ticketId)}?maxEdgePx=${edge}`,
            'GET',
            headers,
            undefined,
            undefined,
            undefined,
            config,
          ),
        );
        if (resp.statusCode >= 200 && resp.statusCode < 300 && resp.body !== undefined && resp.body.byteLength > 0) {
          return new Uint8Array(resp.body);
        }
        if (resp.statusCode === 401 || resp.statusCode === 410) return null;
      } catch (_e) {
        continue;
      } finally {
        try { session.close(); } catch (_e) {}
      }
    }
    return null;
  }

  private parseJson<T>(raw: string): T {
    try {
      return JSON.parse(raw) as T;
    } catch (_e) {
      throw new MacGatewayError('invalid', 'invalid response');
    }
  }

  private ordered(): string[] {
    const preferred: string | null = this.preferred;
    if (preferred === null) return this.addrs;
    return [preferred].concat(this.addrs.filter((a: string): boolean => a !== preferred));
  }

  private async send(
    method: rcp.HttpMethod,
    path: string,
    body: string | undefined,
    extraHeaders?: Record<string, string>,
    canSend?: () => Promise<boolean>,
  ): Promise<string> {
    const resp: SendResponse = await this.sendWithResponse(method, path, body, extraHeaders, canSend);
    return resp.text;
  }

  private async sendWithResponse(
    method: rcp.HttpMethod,
    path: string,
    body: string | undefined,
    extraHeaders?: Record<string, string>,
    canSend?: () => Promise<boolean>,
    acceptedErrorCodes?: number[],
    transferTimeoutMs: number = 25000,
    mailboxPollEpoch?: number,
    maxResponseBytes?: number,
    eventsPollEpoch?: number,
  ): Promise<SendResponse> {
    const headers: rcp.RequestHeaders = { 'content-type': 'application/json' };
    if (this.token !== null) headers['authorization'] = `Bearer ${this.token}`;
    if (extraHeaders !== undefined) {
      const keys: string[] = Object.keys(extraHeaders);
      for (const k of keys) {
        headers[k] = extraHeaders[k];
      }
    }
    const pin: rcp.CertificatePinning = { kind: 'public-key', publicKeyHash: this.fingerprint, hashAlgorithm: 'SHA-256' };
    const config: rcp.Configuration = {
      security: { remoteValidation: 'skip', certificatePinning: pin },
      // test-push 在请求内等华为推送,Mac 20s 内必答;传输超时过短会换地址重发导致推送两次
      transfer: { autoRedirect: false, timeout: { connectMs: 5000, transferMs: transferTimeoutMs } },
    };
    let sawPinMismatch: boolean = false;
    for (const address of this.ordered()) {
      if (mailboxPollEpoch !== undefined && mailboxPollEpoch !== this.mailboxPollEpoch) break;
      if (eventsPollEpoch !== undefined && eventsPollEpoch !== this.eventsPollEpoch) break;
      if (canSend !== undefined && !await canSend()) {
        throw new MacGatewayError('invalid', '前台或配对状态已变更，已取消操作');
      }
      const host: string = address.indexOf(':') >= 0 ? `[${address}]` : address;
      const session: rcp.Session = rcp.createSession();
      if (mailboxPollEpoch !== undefined) this.mailboxPollSession = session;
      if (eventsPollEpoch !== undefined) this.eventsPollSession = session;
      let response: rcp.Response;
      try {
        response = await session.fetch(new rcp.Request(`https://${host}:${this.port}${path}`, method, headers, body,
          undefined, undefined, config));
      } catch (e) {
        if (mailboxPollEpoch !== undefined && mailboxPollEpoch !== this.mailboxPollEpoch) break;
        if (eventsPollEpoch !== undefined && eventsPollEpoch !== this.eventsPollEpoch) break;
        const err: BusinessError = e as BusinessError;
        hilog.warn(DOMAIN, TAG, 'request %{public}s failed: %{public}d %{public}s', address, err.code, err.message);
        // A device call may have reached the executor. Another address would create a new callId.
        if (method === 'POST' && path.startsWith('/v2/devices/') && path.endsWith('/calls')) {
          if (err.code === PIN_MISMATCH_CODE) throw new MacGatewayError('certificate', '设备证书不匹配');
          throw new MacGatewayError('server', '暂时无法确认结果', 0, 'invocation_unknown');
        }
        if (err.code === PIN_MISMATCH_CODE) sawPinMismatch = true;
        continue;
      } finally {
        if (this.mailboxPollSession === session) this.mailboxPollSession = null;
        if (this.eventsPollSession === session) this.eventsPollSession = null;
        session.close();
      }
      if (mailboxPollEpoch !== undefined && mailboxPollEpoch !== this.mailboxPollEpoch) break;
      if (eventsPollEpoch !== undefined && eventsPollEpoch !== this.eventsPollEpoch) break;
      this.preferred = address;
      if (maxResponseBytes !== undefined && response.body !== undefined && response.body.byteLength > maxResponseBytes) {
        throw new MacGatewayError('invalid', '目标终端返回的内容超过大小上限');
      }
      const text: string = response.body === undefined ? ''
        : util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(response.body));
      const respHeaders: Record<string, string | string[] | undefined> =
        response.headers !== undefined && response.headers !== null
          ? response.headers as Record<string, string | string[] | undefined>
          : {};
      if ((response.statusCode >= 200 && response.statusCode < 300)
        || (acceptedErrorCodes !== undefined && acceptedErrorCodes.indexOf(response.statusCode) >= 0)) {
        return { statusCode: response.statusCode, text: text, headers: respHeaders };
      }
      if (response.statusCode === 401) throw new MacGatewayError('unauthorized', 'unauthorized', 401, 'unauthorized');
      let message: string = `HTTP ${response.statusCode}`;
      let errorCode: string = '';
      let localApprovalRequired: boolean | undefined;
      let soulConflictCurrent: CloudAgentSoulPayload | undefined;
      try {
        const parsed: ErrorBody = JSON.parse(text) as ErrorBody;
        localApprovalRequired = parsed.requiresLocalApproval;
        if (parsed.error !== undefined) {
          message = parsed.error;
          errorCode = parsed.error;
        }
        if (
          response.statusCode === 409
          && errorCode === 'soul_revision_conflict'
          && parsed.current !== undefined
          && parsed.current !== null
          && isValidSoulPayload(parsed.current)
        ) {
          soulConflictCurrent = parsed.current;
        }
      } catch (_e) {
        // 非 JSON 错误体沿用 HTTP 状态码
      }
      const error = new MacGatewayError('server', message, response.statusCode, errorCode);
      error.localApprovalRequired = localApprovalRequired;
      if (soulConflictCurrent !== undefined) {
        error.soulConflictCurrent = soulConflictCurrent;
      }
      throw error;
    }
    throw sawPinMismatch ? new MacGatewayError('certificate', 'certificate mismatch')
      : new MacGatewayError('unreachable', 'unreachable');
  }
}

export const loadDualSlotGateways = async (kv: KeyValueStore): Promise<DualSlotGatewayConfig> => {
  return await loadDualSlotGatewayConfig(kv, async (conn: GatewaySlotConnection): Promise<RemoteGatewaySlot | null> => {
    try {
      const status: MacGatewayStatus = await MacGatewayClient.of(conn).status(2000);
      if (status.gateway?.id === conn.gatewayId) return status.reportsMemoryRev === true ? 'cloud' : 'mac';
    } catch (_e) {
      // 旧终端离线时仍可用本地配对资料完成迁移。
    }
    return null;
  });
};

export const loadGatewayConnectionForSlot = async (
  kv: KeyValueStore,
  slot: RemoteGatewaySlot,
): Promise<MacGatewayConnection | null> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  return slot === 'cloud' ? cfg.cloud : cfg.mac;
};

export const loadMacGatewayConnection = async (
  kv: KeyValueStore,
  slot?: RemoteGatewaySlot,
): Promise<MacGatewayConnection | null> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  if (slot === 'mac') return cfg.mac;
  if (slot === 'cloud') return cfg.cloud;
  return primaryRemoteConnection(cfg);
};

export const loadCloudPreferredGatewayConnection = async (
  kv: KeyValueStore,
): Promise<MacGatewayConnection | null> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  return cfg.cloud ?? cfg.mac;
};

export const loadActiveDialogueHost = async (kv: KeyValueStore): Promise<ActiveDialogueHost> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  return cfg.activeHost;
};

export const setActiveDialogueHost = async (
  host: ActiveDialogueHost,
  kv: KeyValueStore,
): Promise<ActiveDialogueHost> => {
  await loadDualSlotGateways(kv);
  return await saveActiveDialogueHost(kv, host);
};

export const resetCloudImportKeyTrust = async (kv: KeyValueStore, gatewayId: string): Promise<void> => {
  if (gatewayId.trim().length === 0) return;
  await kv.delete(`${CLOUD_IMPORT_KID_KEY_PREFIX}${gatewayId}`);
};

export const applyCloudConfigurationWithJwe = async (
  kv: KeyValueStore,
  connection: MacGatewayConnection,
  requestId: string,
  expectedRevision: number,
  configuration: CloudConfigPatch | undefined,
  credentials: CloudConfigCredentialsPatch | undefined,
  cryptoPort: CloudConfigCryptoPort,
): Promise<CloudConfigApplyReceipt> => {
  const client: MacGatewayClient = MacGatewayClient.of(connection);
  const keyDto: CloudImportKeyDto = await client.fetchCloudImportKey();
  const keyFetchedSec: number = Math.floor(Date.now() / 1000);
  let verified: VerifiedCloudImportKey;
  try {
    verified = verifyCloudImportKey(keyDto, connection.gatewayId, cryptoPort.sha256);
  } catch (_e) {
    throw new MacGatewayError('invalid', '云端返回了无法验证的公钥载荷', 0, 'malformed_response');
  }

  const kidKey: string = `${CLOUD_IMPORT_KID_KEY_PREFIX}${connection.gatewayId}`;
  const pinnedKid: string | null = await kv.get(kidKey);
  if (pinnedKid !== null && pinnedKid.length > 0) {
    if (pinnedKid !== verified.kid) {
      throw new MacGatewayError(
        'server',
        describeCloudConfigErrorCode(0, 'import_key_changed'),
        409,
        'import_key_changed',
      );
    }
  } else {
    await kv.put(kidKey, verified.kid);
  }

  const sealAndPost = async (): Promise<CloudConfigApplyReceipt> => {
    const elapsedSec: number = Math.max(0, Math.floor(Date.now() / 1000) - keyFetchedSec);
    const issuedAt: number = verified.serverTime + elapsedSec;
    const lifetime: number = Math.min(120, verified.maxEnvelopeLifetimeSeconds);
    const payloadObj: CloudConfigPlaintextPayload = {
      version: 1,
      gatewayId: connection.gatewayId,
      deviceId: verified.deviceId,
      requestId,
      expectedRevision,
      issuedAt,
      expiresAt: issuedAt + lifetime,
      configuration,
      credentials,
    };
    const jwe: string = await buildCompactJwe(JSON.stringify(payloadObj), verified, cryptoPort);
    return client.applyCloudConfigurationJwe(jwe);
  };

  try {
    return await sealAndPost();
  } catch (e) {
    if (e instanceof MacGatewayError && e.statusCode === 410 && e.errorCode === 'envelope_expired') {
      return await sealAndPost();
    }
    throw e instanceof Error ? e : new Error(String(e));
  }
};

export const forgetGatewaySlot = async (
  kv: KeyValueStore,
  slot: RemoteGatewaySlot,
  expected?: MacGatewayConnection,
): Promise<DualSlotGatewayConfig> => {
  const removed = await removeGatewaySlotConnection(kv, slot, expected);
  for (let i: number = 0; i < removed.removedGatewayIds.length; i++) {
    const id: string = removed.removedGatewayIds[i];
    if (removed.remaining.cloud?.gatewayId !== id && removed.remaining.mac?.gatewayId !== id) {
      await kv.delete(`${CLOUD_IMPORT_KID_KEY_PREFIX}${id}`);
    }
  }
  if (removed.removed && expected !== undefined) await kv.delete(dialogueStateKeyForGateway(expected));
  if (removed.removed && removed.remaining.mac === null && removed.remaining.cloud === null) {
    await kv.delete(CLOUD_DIALOGUE_STATE_KEY);
  }
  return removed.remaining;
};

export const clearRevokedGatewayPairing = async (
  kv: KeyValueStore,
  source: MacGatewayConnection,
): Promise<void> => {
  const slot: RemoteGatewaySlot = source.slot ?? classifyGatewaySlot(source);
  await forgetGatewaySlot(kv, slot, source);
};

export const forgetMacGatewayConnection = async (kv: KeyValueStore): Promise<void> => {
  const removed = await removeGatewaySlotConnection(kv);
  for (let i: number = 0; i < removed.removedGatewayIds.length; i++) {
    await kv.delete(`${CLOUD_IMPORT_KID_KEY_PREFIX}${removed.removedGatewayIds[i]}`);
  }
  await kv.delete(CLOUD_DIALOGUE_STATE_KEY);
};

export const loadCloudDialogueEnabled = async (kv: KeyValueStore): Promise<boolean> => {
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  return cfg.activeHost !== 'local';
};

export const setCloudDialogueEnabled = async (enabled: boolean, kv: KeyValueStore): Promise<void> => {
  if (!enabled) {
    await setActiveDialogueHost('local', kv);
    return;
  }
  const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
  const preferred: ActiveDialogueHost = cfg.activeHost !== 'local' ? cfg.activeHost
    : (cfg.cloud !== null ? 'cloud' : (cfg.mac !== null ? 'mac' : 'local'));
  await saveActiveDialogueHost(kv, preferred);
};

export const pairGatewayForSlot = async (
  p: MacGatewayPairingPayload,
  kv: KeyValueStore,
  explicitSlot?: RemoteGatewaySlot,
): Promise<MacGatewayConnection> => {
  const response: PairResponse = await new MacGatewayClient(p.addrs, p.port, p.fp, null).pair(p.s, deviceInfo.marketName);
  await loadDualSlotGateways(kv);
  const slot: RemoteGatewaySlot = explicitSlot ?? classifyGatewaySlot({
    gatewayId: response.gatewayId,
    name: response.gatewayName,
    addrs: p.addrs,
    port: p.port,
  });
  const connection: MacGatewayConnection = {
    gatewayId: response.gatewayId,
    name: response.gatewayName,
    addrs: p.addrs,
    port: p.port,
    fingerprint: p.fp,
    deviceId: response.deviceId,
    token: response.token,
    slot,
  };
  return await saveGatewaySlotConnection(kv, slot, connection);
};

export const pairMacGateway = async (
  p: MacGatewayPairingPayload,
  kv: KeyValueStore,
  explicitSlot?: RemoteGatewaySlot,
): Promise<MacGatewayConnection> => {
  return await pairGatewayForSlot(p, kv, explicitSlot);
};

/** 需 AGC 开通推送服务并在 module.json5 配置 client_id；缺失时静默跳过，绝不崩溃或报错 */
export const uploadMacGatewayPushToken = async (c: MacGatewayConnection): Promise<boolean> => {
  let pushToken: string;
  try {
    pushToken = await pushService.getToken();
  } catch (e) {
    const err: BusinessError = e as BusinessError;
    if (err.code === PUSH_NOT_CONFIGURED_CODE) {
      hilog.info(DOMAIN, TAG, 'HMS push client_id not configured — skipping token registration');
      return false;
    }
    hilog.warn(DOMAIN, TAG, 'HMS getToken unavailable (code=%{public}d): %{public}s', err.code ?? 0, err.message ?? '');
    return false;
  }
  if (typeof pushToken !== 'string' || pushToken.trim().length === 0) {
    return false;
  }
  const context: common.Context | undefined = AppStorage.get<common.Context>('abilityContext');
  await MacGatewayClient.of(c).registerPushToken(pushToken.trim(), context?.applicationInfo.name);
  return true;
};

export const unregisterMacGatewayPushToken = async (c: MacGatewayConnection): Promise<void> => {
  await MacGatewayClient.of(c).unregisterPushToken();
};

/** 启动时补报(Push Token 可能因重装等变化);未配对或失败均静默 */
export const syncMacGatewayPushTokenOnLaunch = (kv: KeyValueStore): void => {
  loadDualSlotGateways(kv).then(async (cfg: DualSlotGatewayConfig): Promise<void> => {
    const targets: MacGatewayConnection[] = [];
    if (cfg.mac !== null) targets.push(cfg.mac);
    if (cfg.cloud !== null) targets.push(cfg.cloud);
    await Promise.all(targets.map(async (conn: MacGatewayConnection): Promise<void> => {
      try {
        await uploadMacGatewayPushToken(conn);
      } catch (e) {
        if (e instanceof MacGatewayError && e.kind === 'unauthorized') await clearRevokedGatewayPairing(kv, conn);
        else hilog.warn(DOMAIN, TAG, 'push token sync on launch failed: %{public}s', (e as Error).message);
      }
    }));
  }).catch((e: Error): void => {
    hilog.warn(DOMAIN, TAG, 'push token sync on launch failed: %{public}s', e.message);
  });
};
