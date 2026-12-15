// SettingMacGatewayPage — 设置 › Amber 多终端（严格对齐 2026-12-03 跨设备统一合同 §1）
//
// 布局结构：顶部胶囊分段 Tab（云端 / Mac / 本机），每个 Tab 仅平铺：
//   1. 状态卡（单行：连接状态 + 唯一主操作）
//   2. 在线设备列表（点开底部浮层看能力 + 看屏幕/发文件/接力，不支持或 404 不显示）
//      （「本机」Tab 将跨端权限开关合并为一张卡，系统权限开启时当场申请、被拒自动退回）
//   3. 最近跨设备活动（默认折叠，最多 5 条）
//   4. 高级（默认折叠，收纳同步、手动刷新、模型同步与兜底操作）
//
// 严格遵循 ArkTS V1 + strict mode 铁律：
// - 全量 @StorageProp('themeEpoch') + ForEach([this.themeEpoch]) 主题纪元重挂载；
// - CardGroup 内全部经 @Builder 方法构造，禁止裸 lambda 直接构造组件；
// - 弹窗统一采用底部浮层 .bindSheet(showClose: false + 自定义圆形关闭钮)；
// - 文案全人话，禁止暴露内部术语、状态码或原始 HTTP 错误。

import { router } from '@kit.ArkUI';
import { scanBarcode, scanCore } from '@kit.ScanKit';
import { pasteboard, BusinessError } from '@kit.BasicServicesKit';
import { common } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { fileIo, picker } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { image } from '@kit.ImageKit';
import { FONT_SANS, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import {
  ACCENT, ACCENT_INK, accentSoftBg, BG, INK, INK2, INK3, INK4, ERROR, ERROR_BG, LINE, LINE2, META,
  RAISED, SURFACE, SURFACE2, SUCCESS_FG, WARNING_FG, lineHeightForSize,
} from '../design/tokens.ets';
import {
  CenteredTitleBar, PlainSection, CardGroup, FooterNote, NavRow, PaperSeparator, ToggleRow, BtnFill, BtnGhost, PageSpacer,
} from '../components/PageTemplate.ets';
import { Icon } from '../components/ui/Icon.ets';
import { getChatKvStore, getChatRepository, getConversationRunService } from '../di/AppContainer.ets';
import type {
  CloudConfigViewDto, CloudConfigViewModelDto, CloudConfigCredentialsPatch,
  ProviderSetting, ProviderSettingOpenAIVariant, ProviderSettingClaude,
  DeviceToolConsentState, DeviceCapabilitiesSnapshot, DevicePresenceState,
  AmberRelayCreateRequest, AmberRelayItemMeta, AmberRelayItemDetail, AmberRelayListResponse,
  RemoteGatewaySlot, ActiveDialogueHost, DualSlotGatewayConfig,
  PendingApprovalItem, ConversationHandoffItem,
  CrossDeviceActivityItem, CrossDeviceApiSupportState, CrossDeviceCallReceipt, CrossDeviceSseEnvelope,
  Conversation,
} from '@amber/chat-domain';
import {
  loadProviders, newId, normalizedCloudModelBaseUrl,
  mapLocalProviderTypeToCloudKind,
  defaultDeviceToolConsent, validateRelayCreateRequest, sameGatewaySlotPairing, AMBER_RELAY_MAX_BYTES,
  makeUserHandoffOutboundAuthorization, isCrossDeviceEndpointUnsupportedStatus,
  buildRecentCrossDeviceActivities, deviceSupportsScreenPeek, deviceSupportsSendFile, deviceSupportsHandoff,
  humanCapabilityLabel, humanPlatformLabel, findOnlineCloudMacDevice, evaluateMacMigrationStatus,
  resolveDevicePresenceState, devicePresenceLabel, sortOnlineDevicesByPresence,
  type MacMigrationStatus,
} from '@amber/chat-domain';
import {
  continueHandoffInConversation,
  sendStoredConversationHandoff,
  type AcceptHandoffConversationResult,
} from '../platform_impl/CrossDeviceToolsRuntime.ets';
import { getActiveChatConversationId } from '../platform_impl/CrossDeviceContinuityRuntime.ets';
import {
  APP_STORAGE_UNIFIED_SYNC_SUMMARY,
  APP_STORAGE_XDEV_API_INBOX_SUPPORTED,
  APP_STORAGE_XDEV_API_CALLS_SUPPORTED,
  APP_STORAGE_XDEV_API_PEEK_SUPPORTED,
  APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED,
  APP_STORAGE_XDEV_API_RELAY_SUPPORTED,
  APP_STORAGE_XDEV_API_SSE_SUPPORTED,
  APP_STORAGE_XDEV_API_LAN_SUPPORTED,
  APP_STORAGE_XDEV_API_SCREEN_RECORD_SUPPORTED,
  fetchCrossDeviceInbox,
  loadDeviceContextReportEnabled, loadLanTransferEnabled, setLanTransferEnabled,
  setDeviceContextReportEnabled,
  reportHarmonyDeviceContext,
  syncAllCrossDeviceState,
  requestRemoteScreenPeek,
  sendFileWithLanFallback,
  getCachedPairedDevices,
  setCachedOnlineDevices,
  applyRenamedOnlineDevice,
  localHarmonyDeviceName,
  resetCrossDeviceApiSupport,
  markCrossDeviceApiFeatureUnsupported,
  type UnifiedSyncRunResult,
  type RemoteScreenPeekResult,
  type CrossDeviceInboxPollResult,
} from '../platform_impl/CrossDeviceWave2Runtime.ets';
import {
  APP_STORAGE_XDEV_SSE_CONNECTED,
  getCrossDeviceSseRuntime,
} from '../platform_impl/CrossDeviceSseRuntime.ets';
import { getCrossDeviceContinuityRuntime } from '../platform_impl/CrossDeviceContinuityRuntime.ets';
import {
  MacGatewayClient, MacGatewayError, DEVICE_NAME_MAX_LENGTH, parsePairingLink,
  loadDualSlotGateways, pairGatewayForSlot, forgetGatewaySlot, setActiveDialogueHost,
  uploadMacGatewayPushToken, unregisterMacGatewayPushToken, applyCloudConfigurationWithJwe, resetCloudImportKeyTrust,
  type DeviceRenameResult, type MacGatewayConnection, type MacGatewayPairingPayload, type MacGatewayStatus, type MacGatewayHealth,
} from '../platform_impl/MacGatewayClient.ets';
import { createHarmonyCloudConfigCryptoPort } from '../platform_impl/MacGatewayTrustAuth.ets';
import {
  handleAgentSoulGatewayUnpaired, observeGatewaySoulRevision, syncAgentSoulFromCloud,
} from '../platform_impl/AgentSoulSync.ets';
import {
  handleMemorySyncGatewayUnpaired, observeGatewayMemoryRev,
} from '../platform_impl/MemorySync.ets';
import {
  getDeviceToolMailboxRuntime, loadDeviceToolConsent,
} from '../platform_impl/DeviceToolMailboxRuntime.ets';
import {
  sendClipboardViaAmberDrop, sendImageDataUrlViaAmberDrop,
} from '../platform_impl/AmberDropRuntime.ets';
import { compressImageAsDataUrl } from '../platform_impl/ImageCompress.ets';
import { mimeByName, readUriBytes } from '../platform_impl/chat/ChatAttachmentIO.ets';
import { getMainConversationIdSync } from '../platform_impl/SpecialistBotRuntime.ets';

interface LocalCloudImportOption {
  id: string;
  label: string;
  providerKind: 'openai' | 'claude';
  modelId: string;
  baseUrl: string;
  apiKey: string;
}

type SettingsTabKey = 'cloud' | 'mac' | 'local';

const REFRESH_INTERVAL_MS: number = 12000;
const SCAN_CANCELED: number = 1000500002;
const NOTIFICATIONS_OFF: string = '未开启系统通知权限，无法接收跨设备提醒。请在系统设置中允许通知后再试。';

@Entry
@Component
struct SettingMacGatewayPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删)
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') @Watch('syncVisibility') private appBackgrounded: boolean = false;
  @StorageProp(APP_STORAGE_UNIFIED_SYNC_SUMMARY) unifiedSyncSummaryStore: string = '';
  @StorageProp(APP_STORAGE_XDEV_API_INBOX_SUPPORTED) apiInboxSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_CALLS_SUPPORTED) apiCallsSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_PEEK_SUPPORTED) apiPeekSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED) apiHandoffSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_RELAY_SUPPORTED) apiRelaySupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_SSE_SUPPORTED) apiSseSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_LAN_SUPPORTED) apiLanSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_API_SCREEN_RECORD_SUPPORTED) apiScreenRecordSupported: boolean = true;
  @StorageProp(APP_STORAGE_XDEV_SSE_CONNECTED) @Watch('syncVisibility') xdevSseConnected: boolean = false;

  @State loaded: boolean = false;
  @State activeTab: SettingsTabKey = 'cloud';
  @State activeHost: ActiveDialogueHost = 'local';
  @State macConnection: MacGatewayConnection | null = null;
  @State cloudConnection: MacGatewayConnection | null = null;
  @State macStatus: MacGatewayStatus | null = null;
  @State cloudStatus: MacGatewayStatus | null = null;
  @State macReachable: number = 0; // 0 连接中 · 1 在线 · -1 无法连接
  @State cloudReachable: number = 0;
  @State busy: boolean = false;

  // 底部浮层：连接 / 配对确认
  @State connectSheetOpen: boolean = false;
  @State connectSheetSlot: RemoteGatewaySlot = 'cloud';
  @State pending: MacGatewayPairingPayload | null = null;

  // 底部浮层：设备详情（能力 + 看屏幕 / 发文件 / 接力到这台 / 重命名）
  @State deviceSheetOpen: boolean = false;
  @State selectedDevice: DeviceCapabilitiesSnapshot | null = null;
  @State peekLoading: boolean = false;
  @State peekImage: image.PixelMap | undefined = undefined;
  @State peekCaption: string = '';
  @State deviceActionBusy: boolean = false;

  // 底部浮层：重命名在线设备
  @State renameSheetOpen: boolean = false;
  @State renameTargetDevice: DeviceCapabilitiesSnapshot | null = null;
  @State renameDraft: string = '';
  @State renameSubmitting: boolean = false;
  @State renameError: string = '';

  // 折叠面板状态（默认折叠）
  @State activityExpanded: boolean = false;
  @State advancedExpanded: boolean = false;

  // 本机能力权限（合并到「本机」Tab）
  @State lanTransferEnabled: boolean = false;
  private savingLanTransfer: boolean = false;
  @State mailboxConsent: DeviceToolConsentState = defaultDeviceToolConsent();
  @State deviceContextEnabled: boolean = true;
  @State deviceContextSaving: boolean = false;
  @State notificationsEnabled: boolean = false;

  // 在线设备与最近跨设备活动
  @State onlineDevices: DeviceCapabilitiesSnapshot[] = [];
  @State onlineDevicesLoading: boolean = false;
  @State recentApprovals: PendingApprovalItem[] = [];
  @State recentHandoffs: ConversationHandoffItem[] = [];
  @State recentCallReceipts: CrossDeviceCallReceipt[] = [];
  @State dropItems: AmberRelayItemMeta[] = [];
  @State dropLoading: boolean = false;
  @State dropSending: boolean = false;

  // 统一同步与云端模型配置（收纳于「高级」）
  @State unifiedSyncing: boolean = false;
  @State unifiedSyncText: string = '同步待办、记忆、规则与人设';
  @State cloudConfig: CloudConfigViewDto | null = null;
  @State cloudConfigUnsupported: boolean = false;
  @State cloudConfigLoading: boolean = false;
  @State cloudImporting: boolean = false;
  @State private cloudModelDraft: string = '';
  @State importKeyChanged: boolean = false;
  @State localImportOptions: LocalCloudImportOption[] = [];

  @State notice: string = '';
  @State noticeIsError: boolean = false;
  private retryAction: (() => void) | null = null;
  private timer: number = -1;
  private pageVisible: boolean = false;
  private refreshingSlots: Set<RemoteGatewaySlot> = new Set<RemoteGatewaySlot>();
  private mailboxConsentRevision: number = 0;
  private disposed: boolean = false;
  private peekEpoch: number = 0;
  private onlineDevicesEpoch: number = 0;
  private pendingRenameDevice: DeviceCapabilitiesSnapshot | null = null;
  private suppressRowClickUntilMs: number = 0;
  private activityRefreshing: boolean = false;
  private unsubscribeSse: (() => void) | null = null;

  aboutToAppear(): void {
    this.disposed = false;
    this.pageVisible = true;
    if (this.unsubscribeSse !== null) {
      this.unsubscribeSse();
      this.unsubscribeSse = null;
    }
    this.unsubscribeSse = getCrossDeviceSseRuntime().subscribe(async (envelope: CrossDeviceSseEnvelope): Promise<void> => {
      if (this.disposed || this.cloudConnection === null || envelope.type !== 'device.presence') return;
      const latest: DeviceCapabilitiesSnapshot[] = getCachedPairedDevices(this.cloudConnection);
      this.onlineDevices = latest;
      if (this.selectedDevice !== null) {
        const matched: DeviceCapabilitiesSnapshot | undefined = latest.find(
          (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === this.selectedDevice?.deviceId,
        );
        if (matched !== undefined) this.selectedDevice = matched;
        else this.closeDeviceSheet();
      }
    });
    const kv = getChatKvStore();
    Promise.all([loadDualSlotGateways(kv), loadDeviceToolConsent(kv), loadDeviceContextReportEnabled(kv),
      loadLanTransferEnabled(kv).catch((): boolean => false)])
      .then((res: [DualSlotGatewayConfig, DeviceToolConsentState, boolean, boolean]): void => {
        if (this.disposed) return;
        this.applyGatewayConfig(res[0]);
        this.mailboxConsent = res[1];
        this.deviceContextEnabled = res[2];
        this.lanTransferEnabled = res[3];
        if (this.unifiedSyncSummaryStore.trim().length > 0) {
          this.unifiedSyncText = this.unifiedSyncSummaryStore;
        }
        this.checkNotificationPermissionStatus();
        this.loaded = true;
        this.startPolling();
        this.loadLocalImportOptions();
        if (this.configOwnerConnection() !== null) {
          this.refreshCloudConfig();
          this.refreshDropInbox();
          this.refreshRecentActivities();
        }
        if (this.cloudConnection !== null) {
          this.refreshOnlineDevices();
        }
      }).catch((): void => { this.loaded = true; });
  }

  onPageShow(): void {
    this.pageVisible = true;
    this.checkNotificationPermissionStatus();
    loadDualSlotGateways(getChatKvStore()).then((cfg: DualSlotGatewayConfig): void => {
      if (this.disposed) return;
      this.applyGatewayConfig(cfg);
      this.startPolling();
      this.refreshOnlineDevices();
      this.refreshRecentActivities();
    }).catch((): void => {});
    this.startPolling();
  }

  onPageHide(): void {
    this.pageVisible = false;
    this.syncVisibility();
  }

  aboutToDisappear(): void {
    this.pageVisible = false;
    this.disposed = true;
    if (this.unsubscribeSse !== null) {
      this.unsubscribeSse();
      this.unsubscribeSse = null;
    }
    this.syncVisibility();
  }

  private syncVisibility(): void {
    if (!this.pageVisible || this.appBackgrounded || this.disposed) {
      this.stopPolling();
      this.clearScreenPeek();
    } else {
      this.startPolling();
    }
  }

  private currentApiSupport(): CrossDeviceApiSupportState {
    return {
      inbox: this.apiInboxSupported,
      deviceCalls: this.apiCallsSupported,
      screenPeek: this.apiPeekSupported,
      handoff: this.apiHandoffSupported,
      relay: this.apiRelaySupported,
      sse: this.apiSseSupported,
      lanTicket: this.apiLanSupported,
      screenRecord: this.apiScreenRecordSupported,
    };
  }

  private macMigrationStatus(): MacMigrationStatus {
    return evaluateMacMigrationStatus(this.cloudConnection !== null, this.macConnection !== null, this.onlineDevices);
  }

  private onlineCloudMacDevice(): DeviceCapabilitiesSnapshot | null {
    return findOnlineCloudMacDevice(this.onlineDevices);
  }

  private hasAnyPaired(): boolean {
    return this.macConnection !== null || this.cloudConnection !== null;
  }

  private configOwnerConnection(): MacGatewayConnection | null {
    return this.cloudConnection ?? this.macConnection;
  }

  private connectionForSlot(slot: RemoteGatewaySlot): MacGatewayConnection | null {
    return slot === 'cloud' ? this.cloudConnection : this.macConnection;
  }

  private applyGatewayConfig(cfg: DualSlotGatewayConfig): void {
    const previousOwner: MacGatewayConnection | null = this.configOwnerConnection();
    if (cfg.mac === null || !sameGatewaySlotPairing(this.macConnection, cfg.mac)) {
      this.macConnection = cfg.mac;
      this.macStatus = null;
      this.macReachable = 0;
    }
    if (cfg.cloud === null || !sameGatewaySlotPairing(this.cloudConnection, cfg.cloud)) {
      this.clearScreenPeek();
      this.pendingRenameDevice = null;
      this.renameSheetOpen = false;
      this.renameSubmitting = false;
      this.resetRenameSheetState();
      this.onlineDevicesEpoch++;
      this.cloudConnection = cfg.cloud;
      this.cloudStatus = null;
      this.cloudReachable = 0;
      this.onlineDevices = [];
      resetCrossDeviceApiSupport(cfg.cloud !== null ? `${cfg.cloud.gatewayId}:${cfg.cloud.deviceId}` : '');
    }
    this.activeHost = cfg.activeHost;
    if (previousOwner !== this.configOwnerConnection()) {
      this.cloudConfig = null;
      this.cloudModelDraft = '';
      this.cloudConfigLoading = false;
      this.cloudConfigUnsupported = false;
      this.cloudImporting = false;
      this.importKeyChanged = false;
      this.dropItems = [];
      this.dropLoading = false;
      this.refreshCloudConfig();
      this.refreshDropInbox();
    }
  }

  private startPolling(): void {
    if (this.disposed || !this.pageVisible || this.appBackgrounded || !this.hasAnyPaired()) return;
    // §2.2 SSE 在线且无旧版 Mac 直连槽位时停止 12s 轮询（仍可点高级里手动刷新）
    if (this.xdevSseConnected && this.macConnection === null) {
      this.stopPolling();
      return;
    }
    if (this.timer >= 0) return;
    this.refreshAll();
    this.timer = setInterval((): void => { this.refreshAll(); }, REFRESH_INTERVAL_MS);
  }

  private stopPolling(): void {
    if (this.timer >= 0) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  private showNotice(text: string, isError: boolean, retry?: () => void): void {
    this.notice = text;
    this.noticeIsError = isError;
    this.retryAction = isError && retry !== undefined ? retry : null;
  }

  private refreshAll(): void {
    if (this.macConnection !== null) this.refreshSlot('mac').catch((): void => {});
    if (this.cloudConnection !== null) {
      this.refreshSlot('cloud').catch((): void => {});
      this.refreshOnlineDevices().catch((): void => {});
    }
    this.refreshRecentActivities().catch((): void => {});
  }

  private async refreshSlot(slot: RemoteGatewaySlot, showSuccessNotice: boolean = false): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.refreshingSlots.has(slot)) return;
    this.refreshingSlots.add(slot);
    try {
      const status: MacGatewayStatus = await MacGatewayClient.of(c).status();
      if (this.connectionForSlot(slot) !== c || this.disposed || !this.pageVisible) return;
      if (slot === 'cloud') {
        this.cloudStatus = status;
        this.cloudReachable = 1;
      } else {
        this.macStatus = status;
        this.macReachable = 1;
      }
      if (this.configOwnerConnection() === c) {
        observeGatewaySoulRevision(status.soulRevision, c);
        observeGatewayMemoryRev(status.memoryRev, c);
      }
      if (showSuccessNotice) {
        this.showNotice(`${slot === 'cloud' ? '云端' : 'Mac'}连接正常`, false);
      }
    } catch (e) {
      if (this.connectionForSlot(slot) !== c || this.disposed) return;
      const err: Error = e as Error;
      if (await this.forgetSlotIfRevoked(slot, c, err)) return;
      if (slot === 'cloud') this.cloudReachable = -1;
      else this.macReachable = -1;
      if (showSuccessNotice || errorKind(err) === 'certificate') {
        this.showNotice(friendlyGatewayError(err), true, (): void => { this.refreshSlot(slot, true); });
      }
    } finally {
      this.refreshingSlots.delete(slot);
    }
  }

  private async forgetSlotIfRevoked(slot: RemoteGatewaySlot, source: MacGatewayConnection, err: Error): Promise<boolean> {
    if (errorKind(err) !== 'unauthorized') return false;
    await this.clearLocalSlot(slot, source);
    this.showNotice('连接已失效，请重新配对。', true, (): void => { this.openConnectSheet(slot); });
    return true;
  }

  private async clearLocalSlot(slot: RemoteGatewaySlot, source: MacGatewayConnection): Promise<void> {
    const ownedSync: boolean = sameGatewaySlotPairing(this.configOwnerConnection(), source);
    const remaining: DualSlotGatewayConfig = await forgetGatewaySlot(getChatKvStore(), slot, source);
    if (ownedSync && remaining.mac?.gatewayId !== source.gatewayId && remaining.cloud?.gatewayId !== source.gatewayId) {
      await handleAgentSoulGatewayUnpaired(source.gatewayId).catch((): void => {});
      handleMemorySyncGatewayUnpaired(source.gatewayId);
    }
    if (!this.disposed) this.applyGatewayConfig(remaining);
    if (slot === 'cloud') {
      getDeviceToolMailboxRuntime().refreshAndSync().catch((): void => {});
      getCrossDeviceSseRuntime().onPairingChanged(getChatKvStore());
      getCrossDeviceContinuityRuntime().onPairingChanged(getChatKvStore());
    }
    if (!this.hasAnyPaired()) this.stopPolling();
  }

  private selectDefaultHost(host: ActiveDialogueHost): void {
    if (host === 'mac' && this.macConnection === null) {
      this.showNotice('请先连接 Mac', true);
      return;
    }
    if (host === 'cloud' && this.cloudConnection === null) {
      this.showNotice('请先连接云端', true);
      return;
    }
    setActiveDialogueHost(host, getChatKvStore()).then((effective: ActiveDialogueHost): void => {
      this.activeHost = effective;
      const label: string = effective === 'cloud' ? '云端' : (effective === 'mac' ? 'Mac' : '本机');
      this.showNotice(`默认对话位置已切为「${label}」`, false);
    }).catch((e: Error): void => {
      this.showNotice(friendlyGatewayError(e), true);
    });
  }

  // ── 配对与连接浮层 ──

  private openConnectSheet(slot: RemoteGatewaySlot): void {
    this.connectSheetSlot = slot;
    this.pending = null;
    this.connectSheetOpen = true;
  }

  private closeConnectSheet(): void {
    this.connectSheetOpen = false;
    this.pending = null;
  }

  private receiveLink(text: string, targetSlot: RemoteGatewaySlot): void {
    this.connectSheetSlot = targetSlot;
    this.pending = parsePairingLink(text);
    if (this.pending === null) {
      this.showNotice('配对链接无效，请重新生成二维码或链接后再试。', true);
    } else {
      this.connectSheetOpen = true;
      this.showNotice('', false);
    }
  }

  private scanForSlot(slot: RemoteGatewaySlot): void {
    const options: scanBarcode.ScanOptions = {
      scanTypes: [scanCore.ScanType.QR_CODE],
      enableMultiMode: false,
      enableAlbum: true,
    };
    try {
      scanBarcode.startScanForResult(this.getUIContext().getHostContext(), options)
        .then((r: scanBarcode.ScanResult): void => { this.receiveLink(r.originalValue, slot); })
        .catch((err: BusinessError): void => {
          if (err.code !== SCAN_CANCELED) this.showNotice('未能完成扫码，请重试。', true, (): void => { this.scanForSlot(slot); });
        });
    } catch (_e) {
      this.showNotice('未能打开扫码功能，请改用粘贴配对链接。', true);
    }
  }

  private pasteForSlot(slot: RemoteGatewaySlot): void {
    try {
      const board: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
      this.receiveLink(board.hasDataSync() ? (board.getDataSync().getPrimaryText() ?? '') : '', slot);
    } catch (_e) {
      this.receiveLink('', slot);
    }
  }

  private async confirmPairing(): Promise<void> {
    const p: MacGatewayPairingPayload | null = this.pending;
    const slot: RemoteGatewaySlot = this.connectSheetSlot;
    if (p === null || this.busy) return;
    this.busy = true;
    try {
      const c: MacGatewayConnection = await pairGatewayForSlot(p, getChatKvStore(), slot);
      this.pending = null;
      this.connectSheetOpen = false;
      this.applyGatewayConfig(await loadDualSlotGateways(getChatKvStore()));
      this.showNotice(`${slot === 'cloud' ? '云端' : 'Mac'}已连接`, false);
      if (this.configOwnerConnection() !== null && sameGatewaySlotPairing(this.configOwnerConnection(), c)) {
        syncAgentSoulFromCloud(c, 'pair');
      }
      if (await this.requestNotificationPermission()) {
        uploadMacGatewayPushToken(c).catch((): void => {});
      }
      this.startPolling();
      this.refreshSlot(slot).catch((): void => {});
      this.refreshCloudConfig();
      this.refreshDropInbox();
      if (slot === 'cloud') {
        getDeviceToolMailboxRuntime().refreshAndSync().catch((): void => {});
        getCrossDeviceSseRuntime().onPairingChanged(getChatKvStore());
        getCrossDeviceContinuityRuntime().onPairingChanged(getChatKvStore());
        this.refreshOnlineDevices();
      }
      this.refreshRecentActivities();
    } catch (e) {
      this.showNotice(friendlyGatewayError(e as Error), true, (): void => { this.confirmPairing(); });
    } finally {
      this.busy = false;
    }
  }

  private confirmDisconnectSlot(slot: RemoteGatewaySlot): void {
    const label: string = slot === 'cloud' ? '云端' : 'Mac';
    AlertDialog.show({
      title: `断开${label}连接？`,
      message: `断开后将停止与${label}的跨设备协作，不会影响其他已连接的设备。`,
      primaryButton: { value: '保留', action: (): void => {} },
      secondaryButton: {
        value: '断开',
        fontColor: ERROR,
        action: (): void => { this.unpairSlot(slot); },
      },
    });
  }

  private async unpairSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    try {
      await MacGatewayClient.of(c).unpair();
    } catch (_e) {
      // 对端离线仍允许本地断开
    }
    try {
      await this.clearLocalSlot(slot, c);
      this.showNotice(`已断开${slot === 'cloud' ? '云端' : 'Mac'}连接`, false);
    } catch (e) {
      this.showNotice(friendlyGatewayError(e as Error), true);
    } finally {
      this.busy = false;
    }
  }

  // ── 本机系统权限与能力开关（§1 F-09：开启时当场申请，被拒退回关闭并说明原因） ──

  private checkNotificationPermissionStatus(): void {
    try {
      notificationManager.isNotificationEnabled().then((enabled: boolean): void => {
        if (!this.disposed) this.notificationsEnabled = enabled;
      }).catch((): void => {
        if (!this.disposed) this.notificationsEnabled = false;
      });
    } catch (_e) {
      this.notificationsEnabled = false;
    }
  }

  private async requestNotificationPermission(): Promise<boolean> {
    try {
      await notificationManager.requestEnableNotification(this.getUIContext().getHostContext() as common.UIAbilityContext);
      if (!this.disposed) this.notificationsEnabled = true;
      return true;
    } catch (_e) {
      if (!this.disposed) this.notificationsEnabled = false;
      return false;
    }
  }

  private async toggleNotificationsPermission(): Promise<void> {
    if (this.notificationsEnabled) {
      this.showNotice('如需关闭通知，请在系统设置中管理 Amber 的通知权限。', false);
      return;
    }
    const granted: boolean = await this.requestNotificationPermission();
    if (!granted) {
      this.notificationsEnabled = false;
      this.showNotice(NOTIFICATIONS_OFF, true, (): void => { this.toggleNotificationsPermission(); });
      return;
    }
    const conn: MacGatewayConnection | null = this.cloudConnection ?? this.macConnection;
    if (conn !== null) {
      uploadMacGatewayPushToken(conn).catch((): void => {});
    }
    this.showNotice('已开启通知提醒', false);
  }

  private toggleMailboxConsent(key: 'deviceStatus' | 'clipboard' | 'mediaBridge'): void {
    const next: DeviceToolConsentState = {
      deviceStatus: key === 'deviceStatus' ? !this.mailboxConsent.deviceStatus : this.mailboxConsent.deviceStatus,
      clipboard: key === 'clipboard' ? !this.mailboxConsent.clipboard : this.mailboxConsent.clipboard,
      mediaBridge: key === 'mediaBridge' ? !this.mailboxConsent.mediaBridge : this.mailboxConsent.mediaBridge,
    };
    const revision: number = ++this.mailboxConsentRevision;
    this.mailboxConsent = next;
    getDeviceToolMailboxRuntime().updateConsent(next, getChatKvStore()).then((saved: DeviceToolConsentState): void => {
      if (this.disposed || revision !== this.mailboxConsentRevision) return;
      this.mailboxConsent = saved;
      this.showNotice('已更新本机允许调用的能力', false);
    }).catch(async (_e: Error): Promise<void> => {
      const saved: DeviceToolConsentState = await loadDeviceToolConsent(getChatKvStore());
      if (this.disposed || revision !== this.mailboxConsentRevision) return;
      this.mailboxConsent = saved;
      this.showNotice('权限同步失败，请稍后重试。', true, (): void => { this.toggleMailboxConsent(key); });
    });
  }

  private async toggleLanTransfer(): Promise<void> {
    if (!this.loaded || this.savingLanTransfer) return;
    this.savingLanTransfer = true;
    const next = !this.lanTransferEnabled;
    try {
      await setLanTransferEnabled(getChatKvStore(), next);
      if (!this.disposed) this.lanTransferEnabled = next;
    } catch (_e) {
      if (!this.disposed) this.showNotice('保存设置失败，请重试。', true);
    } finally {
      this.savingLanTransfer = false;
    }
  }

  private toggleDeviceContextReporting(): void {
    if (this.deviceContextSaving) return;
    this.deviceContextSaving = true;
    const next: boolean = !this.deviceContextEnabled;
    this.deviceContextEnabled = next;
    setDeviceContextReportEnabled(next, getChatKvStore()).then((): void => {
      if (this.disposed) return;
      this.showNotice(next ? '已开启活跃状态同步' : '已关闭活跃状态同步', false);
      if (next && !this.appBackgrounded) {
        reportHarmonyDeviceContext('active', undefined, true, getChatKvStore()).catch((): void => {});
      }
    }).catch((): void => {
      if (!this.disposed) {
        this.deviceContextEnabled = !next;
        this.showNotice('保存设置失败，请重试。', true, (): void => { this.toggleDeviceContextReporting(); });
      }
    }).finally((): void => { this.deviceContextSaving = false; });
  }

  // ── 在线设备与设备详情浮层 ──

  private async refreshOnlineDevices(force: boolean = false): Promise<void> {
    const conn: MacGatewayConnection | null = this.cloudConnection;
    if (conn === null || (!force && this.onlineDevicesLoading)) return;
    const epoch: number = ++this.onlineDevicesEpoch;
    this.onlineDevicesLoading = true;
    try {
      const list: DeviceCapabilitiesSnapshot[] = sortOnlineDevicesByPresence(
        await MacGatewayClient.of(conn).getDeviceCapabilities(),
      );
      if (!this.disposed && this.cloudConnection === conn && this.onlineDevicesEpoch === epoch) {
        setCachedOnlineDevices(list, conn);
        this.onlineDevices = getCachedPairedDevices(conn);
        if (this.selectedDevice !== null) {
          const matched: DeviceCapabilitiesSnapshot | undefined = this.onlineDevices.find(
            (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === this.selectedDevice?.deviceId,
          );
          if (matched !== undefined) this.selectedDevice = matched;
          else this.closeDeviceSheet();
        }
      }
    } catch (e) {
      if (!this.disposed && this.cloudConnection === conn && this.onlineDevicesEpoch === epoch) {
        const err: Error = e as Error;
        if (!(err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode))) {
          await this.forgetSlotIfRevoked('cloud', conn, err);
        }
      }
    } finally {
      if (!this.disposed && this.onlineDevicesEpoch === epoch) this.onlineDevicesLoading = false;
    }
  }

  private canRenameDevice(dev: DeviceCapabilitiesSnapshot | null): boolean {
    return this.cloudConnection !== null && dev !== null && dev.deviceId.trim().length > 0;
  }

  private canSubmitRename(): boolean {
    if (this.renameSubmitting || this.renameTargetDevice === null || this.cloudConnection === null) return false;
    const trimmed: string = this.renameDraft.trim();
    return trimmed.length > 0 && trimmed.length <= DEVICE_NAME_MAX_LENGTH;
  }

  private openRenameDeviceSheet(dev: DeviceCapabilitiesSnapshot): void {
    if (!this.canRenameDevice(dev) || this.renameSubmitting) return;
    if (this.deviceSheetOpen) {
      this.pendingRenameDevice = dev;
      this.deviceSheetOpen = false;
      return;
    }
    this.presentRenameSheet(dev);
  }

  private presentRenameSheet(dev: DeviceCapabilitiesSnapshot): void {
    this.renameTargetDevice = dev;
    this.renameDraft = dev.deviceName.slice(0, DEVICE_NAME_MAX_LENGTH);
    this.renameError = '';
    this.renameSubmitting = false;
    this.renameSheetOpen = true;
  }

  private closeRenameDeviceSheet(): void {
    if (this.renameSubmitting) return;
    this.renameSheetOpen = false;
  }

  private resetRenameSheetState(): void {
    this.renameTargetDevice = null;
    this.renameDraft = '';
    this.renameError = '';
  }

  private async submitRenameDevice(): Promise<void> {
    const conn: MacGatewayConnection | null = this.cloudConnection;
    const target: DeviceCapabilitiesSnapshot | null = this.renameTargetDevice;
    const trimmed: string = this.renameDraft.trim();
    if (conn === null || target === null || this.renameSubmitting) return;
    if (trimmed.length === 0 || trimmed.length > DEVICE_NAME_MAX_LENGTH) return;
    this.renameSubmitting = true;
    this.renameError = '';
    try {
      const res: DeviceRenameResult = await MacGatewayClient.of(conn).renameDevice(target.deviceId, trimmed);
      if (this.disposed || this.cloudConnection !== conn) return;
      this.onlineDevicesEpoch++;
      const updatedList: DeviceCapabilitiesSnapshot[] = applyRenamedOnlineDevice(
        this.onlineDevices,
        res.deviceId,
        res.name,
      );
      this.onlineDevices = updatedList;
      setCachedOnlineDevices(updatedList, conn);
      if (this.selectedDevice !== null && this.selectedDevice.deviceId === res.deviceId) {
        const matched: DeviceCapabilitiesSnapshot | undefined = updatedList.find(
          (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === res.deviceId,
        );
        if (matched !== undefined) this.selectedDevice = matched;
      }
      this.renameSubmitting = false;
      this.renameSheetOpen = false;
      this.showNotice(`已重命名为「${res.name}」`, false);
      this.refreshOnlineDevices(true).catch((): void => {});
    } catch (e) {
      if (this.disposed || this.cloudConnection !== conn) return;
      const err: Error = e as Error;
      if (errorKind(err) === 'unauthorized') {
        this.renameSubmitting = false;
        this.renameSheetOpen = false;
        await this.forgetSlotIfRevoked('cloud', conn, err);
      } else {
        this.renameError = friendlyRenameError(err);
      }
    } finally {
      if (!this.disposed) this.renameSubmitting = false;
    }
  }

  private async refreshRecentActivities(): Promise<void> {
    if (!this.hasAnyPaired() || this.activityRefreshing || !this.pageVisible || this.appBackgrounded) return;
    this.activityRefreshing = true;
    try {
      const res: CrossDeviceInboxPollResult = await fetchCrossDeviceInbox(undefined, getChatKvStore());
      if (this.disposed) return;
      this.recentApprovals = res.approvals;
      this.recentHandoffs = res.handoffs;
      this.recentCallReceipts = res.callReceipts;
      if (res.relayItems.length > 0) {
        this.dropItems = res.relayItems;
      }
    } catch (_e) {
      // 活动摘要静默降级，不打断页面
    } finally {
      if (!this.disposed) this.activityRefreshing = false;
    }
  }

  private recentActivities(): CrossDeviceActivityItem[] {
    return buildRecentCrossDeviceActivities(
      this.recentApprovals,
      this.recentHandoffs,
      this.dropItems,
      this.recentCallReceipts,
      5,
    );
  }

  private devicesForCurrentTab(): DeviceCapabilitiesSnapshot[] {
    if (this.activeTab === 'mac') {
      const macDevices: DeviceCapabilitiesSnapshot[] = this.onlineDevices.filter(
        (d: DeviceCapabilitiesSnapshot): boolean => d.platform === 'macos',
      );
      if (macDevices.length > 0) return sortOnlineDevicesByPresence(macDevices);
      if (this.macConnection !== null) {
        return [{
          deviceId: this.macConnection.gatewayId,
          deviceName: this.macConnection.name || 'Mac',
          platform: 'macos',
          online: this.macReachable > 0,
          pushReachable: false,
          lastSeenAtMs: this.macStatus?.health !== undefined ? this.macStatus.health.sampledAt * 1000 : undefined,
          tools: [],
        }];
      }
      return [];
    }
    return sortOnlineDevicesByPresence(this.onlineDevices);
  }

  private openDeviceSheet(dev: DeviceCapabilitiesSnapshot): void {
    this.clearScreenPeek();
    this.selectedDevice = dev;
    this.deviceSheetOpen = true;
  }

  private closeDeviceSheet(): void {
    this.deviceSheetOpen = false;
    this.clearScreenPeek();
  }

  private async peekSelectedDeviceScreen(): Promise<void> {
    const dev: DeviceCapabilitiesSnapshot | null = this.selectedDevice;
    if (dev === null || this.peekLoading || !this.pageVisible || this.appBackgrounded) return;
    this.clearScreenPeek();
    const epoch: number = this.peekEpoch;
    this.peekLoading = true;
    try {
      const res: RemoteScreenPeekResult = await requestRemoteScreenPeek(dev.deviceId, getChatKvStore());
      if (this.disposed || this.peekEpoch !== epoch) {
        await res.pixelMap?.release().catch((): void => {});
        return;
      }
      if (res.status === 'ok' && res.pixelMap !== undefined) {
        this.peekImage = res.pixelMap;
        this.peekCaption = res.message;
      } else if (res.status === 'unsupported') {
        // 404 时静默隐藏按钮，不报错
      } else {
        this.showNotice(res.message, true, (): void => { this.peekSelectedDeviceScreen(); });
      }
    } catch (_e) {
      if (!this.disposed && this.peekEpoch === epoch) {
        this.showNotice('暂时无法查看对方屏幕，请重试。', true, (): void => { this.peekSelectedDeviceScreen(); });
      }
    } finally {
      if (this.peekEpoch === epoch) this.peekLoading = false;
    }
  }

  private clearScreenPeek(): void {
    this.peekEpoch++;
    this.peekLoading = false;
    const previous: image.PixelMap | undefined = this.peekImage;
    this.peekImage = undefined;
    this.peekCaption = '';
    previous?.release().catch((): void => {});
  }

  private async sendFileToSelectedDevice(): Promise<void> {
    const dev: DeviceCapabilitiesSnapshot | null = this.selectedDevice;
    const conn: MacGatewayConnection | null = this.cloudConnection;
    if (dev === null || conn === null || this.deviceActionBusy) return;
    this.deviceActionBusy = true;
    try {
      const documentPicker = new picker.DocumentViewPicker(this.getUIContext().getHostContext() as common.UIAbilityContext);
      const options: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      options.maxSelectNumber = 1;
      const uris: string[] = await documentPicker.select(options);
      if (uris.length === 0 || this.disposed) return;
      const uri: string = uris[0];
      const filename: string = uri.substring(uri.lastIndexOf('/') + 1) || 'attachment';
      const bytes: Uint8Array = readUriBytes(uri);
      await sendFileWithLanFallback(conn, dev.deviceId, bytes, mimeByName(filename), filename);
      this.showNotice(`已将「${filename}」发送给 ${dev.deviceName}`, false);
      this.refreshDropInbox();
    } catch (e) {
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode)) {
        markCrossDeviceApiFeatureUnsupported('relay');
      } else {
        const msg: string = err instanceof MacGatewayError ? friendlyGatewayError(err) : (err.message || '发送失败，请重试。');
        this.showNotice(msg, true, (): void => { this.sendFileToSelectedDevice(); });
      }
    } finally {
      if (!this.disposed) this.deviceActionBusy = false;
    }
  }

  private async continueHandoffFromSettings(item: ConversationHandoffItem): Promise<void> {
    if (this.busy) return;
    this.busy = true;
    try {
      const targetConvId: string = getActiveChatConversationId() || getMainConversationIdSync();
      const res: AcceptHandoffConversationResult = await continueHandoffInConversation(
        item,
        getChatKvStore(),
        targetConvId.length > 0 ? targetConvId : undefined,
      );
      if (this.disposed) return;
      if (!res.ok || res.conversationId === undefined || res.conversationId.length === 0) {
        this.showNotice('这条接力已结束，请从来源设备重新发起。', true);
        this.refreshRecentActivities();
        return;
      }
      await router.pushUrl({
        url: 'pages/ChatPage',
        params: { conversationId: res.conversationId },
      });
    } catch (_e) {
      if (!this.disposed) this.showNotice('接续对话未能完成，请重试。', true);
    } finally {
      if (!this.disposed) this.busy = false;
    }
  }

  private async handoffToSelectedDevice(dev: DeviceCapabilitiesSnapshot | null, mainId: string): Promise<void> {
    if (dev === null || this.deviceActionBusy) return;
    this.deviceActionBusy = true;
    try {
      const authorization = makeUserHandoffOutboundAuthorization(mainId, dev.deviceId, 'continue');
      const conv: Conversation | null = mainId.length > 0 ? await getChatRepository().getById(mainId) : null;
      if (conv === null || conv.id !== mainId) {
        this.showNotice('当前没有可接力的主对话。其他对话可从聊天页发起接力。', true);
        return;
      }
      await sendStoredConversationHandoff(
        conv,
        getChatKvStore(),
        dev.deviceId,
        undefined,
        'continue',
        authorization,
      );
      this.closeDeviceSheet();
      this.showNotice(`已将对话接力给 ${dev.deviceName}`, false);
      this.refreshRecentActivities();
    } catch (e) {
      const err: Error = e as Error;
      if (!(err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode))) {
        this.showNotice(friendlyGatewayError(err), true, (): void => { this.handoffToSelectedDevice(dev, mainId); });
      }
    } finally {
      if (!this.disposed) this.deviceActionBusy = false;
    }
  }

  // ── 高级区域功能（统一同步、云端模型、快传、推送） ──

  private async triggerUnifiedSyncNow(): Promise<void> {
    if (this.unifiedSyncing || !this.hasAnyPaired()) return;
    this.unifiedSyncing = true;
    try {
      const res: UnifiedSyncRunResult = await syncAllCrossDeviceState(getChatKvStore());
      if (this.disposed) return;
      this.unifiedSyncText = res.summaryText;
      this.showNotice(res.summaryText, false);
    } catch (e) {
      if (!this.disposed) this.showNotice('同步未完成，请重试。', true, (): void => { this.triggerUnifiedSyncNow(); });
    } finally {
      if (!this.disposed) this.unifiedSyncing = false;
    }
  }

  private async enablePushForSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    try {
      if (!(await this.requestNotificationPermission())) {
        this.showNotice(NOTIFICATIONS_OFF, true);
        return;
      }
      const registered: boolean = await uploadMacGatewayPushToken(c);
      await this.refreshSlot(slot);
      if (registered) {
        this.showNotice('推送提醒已开启', false);
      } else {
        // HMS client_id 暂缺时不报错不崩溃，前台 SSE 仍正常工作
        this.showNotice('当前安装包暂未开启系统推送，前台实时提醒仍可正常使用', false);
      }
    } catch (e) {
      const err: Error = e as Error;
      if (!(await this.forgetSlotIfRevoked(slot, c, err))) {
        this.showNotice(friendlyGatewayError(err), true, (): void => { this.enablePushForSlot(slot); });
      }
    } finally {
      this.busy = false;
    }
  }

  private async disablePushForSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    try {
      await unregisterMacGatewayPushToken(c);
      await this.refreshSlot(slot);
      this.showNotice('已关闭此设备的后台推送提醒', false);
    } catch (e) {
      const err: Error = e as Error;
      if (!(await this.forgetSlotIfRevoked(slot, c, err))) {
        this.showNotice(friendlyGatewayError(err), true);
      }
    } finally {
      this.busy = false;
    }
  }

  private async testPushForSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    try {
      await MacGatewayClient.of(c).testPush();
      this.showNotice('测试通知已发出，请留意通知栏', false);
    } catch (e) {
      const err: Error = e as Error;
      if (!(await this.forgetSlotIfRevoked(slot, c, err))) {
        if (err instanceof MacGatewayError && (err.statusCode === 503 || err.errorCode === 'push_provider_not_configured')) {
          this.showNotice('云端尚未配置该平台推送凭据', true);
        } else {
          this.showNotice(friendlyGatewayError(err), true);
        }
      }
    } finally {
      this.busy = false;
    }
  }

  private async refreshDropInbox(): Promise<void> {
    const conn: MacGatewayConnection | null = this.configOwnerConnection();
    if (conn === null || this.dropLoading) return;
    this.dropLoading = true;
    try {
      const res: AmberRelayListResponse = await MacGatewayClient.of(conn).listRelayItems();
      if (!this.disposed && this.configOwnerConnection() === conn) {
        this.dropItems = res.items.filter((item: AmberRelayItemMeta): boolean => item.sourceDeviceId !== conn.deviceId);
      }
    } catch (e) {
      if (!this.disposed && this.configOwnerConnection() === conn) {
        const err: Error = e as Error;
        if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode)) {
          markCrossDeviceApiFeatureUnsupported('relay');
        } else {
          await this.forgetSlotIfRevoked(conn.slot ?? 'mac', conn, err);
        }
      }
    } finally {
      if (!this.disposed && this.configOwnerConnection() === conn) this.dropLoading = false;
    }
  }

  private async sendLocalClipboardDrop(): Promise<void> {
    if (this.dropSending) return;
    let text: string = '';
    try {
      const board: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
      text = board.hasDataSync() ? (board.getDataSync().getPrimaryText() ?? '') : '';
    } catch (_e) {
      text = '';
    }
    if (text.length === 0) {
      this.showNotice('当前剪贴板里没有可发送的文字。', true);
      return;
    }
    this.dropSending = true;
    try {
      await sendClipboardViaAmberDrop(text, undefined, undefined, getChatKvStore());
      this.showNotice('剪贴板文字已发出', false);
      await this.refreshDropInbox();
    } catch (e) {
      this.showNotice(friendlyGatewayError(e as Error), true);
    } finally {
      this.dropSending = false;
    }
  }

  private async sendPickedImageDrop(): Promise<void> {
    if (this.dropSending) return;
    this.dropSending = true;
    try {
      const options: photoAccessHelper.PhotoSelectOptions = new photoAccessHelper.PhotoSelectOptions();
      options.MIMEType = photoAccessHelper.PhotoViewMIMETypes.IMAGE_TYPE;
      options.maxSelectNumber = 1;
      const photoPicker: photoAccessHelper.PhotoViewPicker = new photoAccessHelper.PhotoViewPicker();
      const result: photoAccessHelper.PhotoSelectResult = await photoPicker.select(options);
      if (result.photoUris.length === 0) return;
      const dataUrl: string = await compressImageAsDataUrl(result.photoUris[0], false);
      await sendImageDataUrlViaAmberDrop(dataUrl, 'amber-drop.jpg', undefined, getChatKvStore());
      this.showNotice('图片已发送给其他设备', false);
      await this.refreshDropInbox();
    } catch (_e) {
      this.showNotice('发送图片未完成，请重试。', true);
    } finally {
      this.dropSending = false;
    }
  }

  private async receiveDropItem(item: AmberRelayItemMeta): Promise<void> {
    const conn: MacGatewayConnection | null = this.configOwnerConnection();
    if (conn === null) return;
    try {
      const detail: AmberRelayItemDetail = await MacGatewayClient.of(conn).getRelayItem(item.id);
      if (this.disposed || !this.pageVisible || this.configOwnerConnection() !== conn) return;
      if (detail.kind === 'clipboard' && detail.text !== undefined) {
        const invalid: string | null = validateRelayCreateRequest({ kind: 'clipboard', mimeType: detail.mimeType, text: detail.text });
        if (invalid !== null) throw new Error(invalid);
        const board: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
        board.setDataSync(pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, detail.text));
        this.showNotice('已复制到本机剪贴板', false);
        return;
      }
      const rawName: string = (detail.filename ?? '').replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g, '_').trim();
      const filename: string = rawName.length > 0 && rawName !== '.' && rawName !== '..' ? rawName : 'amber-file';
      const documentPicker = new picker.DocumentViewPicker(this.getUIContext().getHostContext() as common.UIAbilityContext);
      const uris: string[] = await documentPicker.save({ newFileNames: [filename] });
      if (uris.length === 0 || uris[0].length === 0 || this.disposed) return;
      const bytes: Uint8Array = detail.dataBase64 !== undefined
        ? new util.Base64Helper().decodeSync(detail.dataBase64.trim())
        : util.TextEncoder.create('utf-8').encodeInto(detail.text ?? '');
      const file: fileIo.File = fileIo.openSync(uris[0], fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(file.fd, bytes.slice().buffer as ArrayBuffer);
      } finally {
        fileIo.closeSync(file);
      }
      this.showNotice(`已保存「${filename}」`, false);
    } catch (e) {
      this.showNotice(friendlyGatewayError(e as Error), true);
    }
  }

  private async loadLocalImportOptions(): Promise<void> {
    try {
      const list: ProviderSetting[] = (await loadProviders(getChatKvStore())) ?? [];
      const opts: LocalCloudImportOption[] = [];
      for (const p of list) {
        if (!p.enabled) continue;
        const kind = mapLocalProviderTypeToCloudKind(p.type);
        if (kind === null) continue;
        let apiKey: string = '';
        let baseUrl: string = '';
        if (p.type === 'openai') {
          const oa: ProviderSettingOpenAIVariant = p as ProviderSettingOpenAIVariant;
          if (oa.authMode !== 'api_key') continue;
          apiKey = oa.apiKey.trim();
          baseUrl = oa.baseUrl;
        } else if (p.type === 'claude') {
          const cl: ProviderSettingClaude = p as ProviderSettingClaude;
          apiKey = cl.apiKey.trim();
          baseUrl = cl.baseUrl;
        }
        const normalizedUrl: string | null = normalizedCloudModelBaseUrl(baseUrl);
        if (apiKey.length === 0 || normalizedUrl === null) continue;
        for (const m of p.models) {
          if (m.type !== 'chat' || m.modelId.trim().length === 0) continue;
          opts.push({
            id: `${p.id}:${m.modelId}`,
            label: `${p.name || kind.toUpperCase()} · ${m.displayName || m.modelId}`,
            providerKind: kind,
            modelId: m.modelId,
            baseUrl: normalizedUrl,
            apiKey,
          });
        }
      }
      this.localImportOptions = opts.slice(0, 12);
    } catch (_e) {
      this.localImportOptions = [];
    }
  }

  private async refreshCloudConfig(): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    if (c === null || this.cloudConfigLoading) return;
    this.cloudConfigLoading = true;
    try {
      const view: CloudConfigViewDto = await MacGatewayClient.of(c).fetchCloudConfiguration();
      if (this.configOwnerConnection() !== c || this.disposed) return;
      this.cloudConfig = view;
      this.cloudConfigUnsupported = false;
    } catch (e) {
      if (this.configOwnerConnection() !== c || this.disposed) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.statusCode === 404) {
        this.cloudConfig = null;
        this.cloudConfigUnsupported = true;
      }
    } finally {
      if (!this.disposed && this.configOwnerConnection() === c) this.cloudConfigLoading = false;
    }
  }

  private importLocalOptionToCloud(opt: LocalCloudImportOption): void {
    this.applyCloudModel({
      provider: opt.providerKind, modelId: opt.modelId, baseUrl: opt.baseUrl,
    }, { modelApiKey: { action: 'replace', value: opt.apiKey } }, `已安全同步 ${opt.label}`);
  }

  private changeCloudModelId(): void {
    const current: CloudConfigViewModelDto | undefined = this.cloudConfig?.model;
    const modelId: string = this.cloudModelDraft.trim();
    if (current === undefined || modelId.length === 0 || modelId === current.modelId) return;
    this.applyCloudModel({ provider: current.provider, baseUrl: current.baseUrl, modelId }, undefined, '已切换云端模型');
  }

  private async applyCloudModel(
    model: CloudConfigViewModelDto, credentials: CloudConfigCredentialsPatch | undefined, success: string,
  ): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    const cfg: CloudConfigViewDto | null = this.cloudConfig;
    if (c === null || this.cloudImporting) return;
    if (cfg === null) {
      await this.refreshCloudConfig();
      this.showNotice('配置已刷新，请再试一次。', true);
      return;
    }
    this.cloudImporting = true;
    this.importKeyChanged = false;
    try {
      const receipt = await applyCloudConfigurationWithJwe(
        getChatKvStore(), c, newId(), cfg.revision, { model }, credentials, createHarmonyCloudConfigCryptoPort(),
      );
      if (this.disposed || this.configOwnerConnection() !== c) return;
      this.cloudModelDraft = '';
      this.showNotice(receipt.replayed ? '该配置已生效' : `${success}，新对话开始生效`, false);
      await this.refreshCloudConfig();
    } catch (e) {
      if (this.disposed || this.configOwnerConnection() !== c) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.errorCode === 'import_key_changed') this.importKeyChanged = true;
      if (err instanceof MacGatewayError && err.statusCode === 409) await this.refreshCloudConfig();
      this.showNotice(friendlyGatewayError(err), true);
    } finally {
      if (!this.disposed && this.configOwnerConnection() === c) this.cloudImporting = false;
    }
  }

  private async resetImportTrust(): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    if (c === null) return;
    await resetCloudImportKeyTrust(getChatKvStore(), c.gatewayId);
    this.importKeyChanged = false;
    this.showNotice('已重新信任该终端密钥，请再次同步。', false);
  }

  private openSynara(url: string): void {
    const ctx = this.getUIContext().getHostContext() as common.UIAbilityContext;
    ctx.startAbility({ action: 'ohos.want.action.viewData', entities: ['entity.system.browsable'], uri: url })
      .catch((): void => { this.showNotice('无法打开外部链接，请稍后再试。', true); });
  }

  // ── 文案与图标辅助 ──

  private slotPrimaryActionLabel(slot: RemoteGatewaySlot): string {
    if (slot === 'mac' && this.macConnection === null) {
      // D4：二期首版关闭新建纯 Mac 直连配对入口，统一通过 Amber 云端连接 Mac
      if (this.cloudConnection === null) return '去连接云端';
      return '刷新';
    }
    const conn: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (conn === null) return '连接';
    const reach: number = slot === 'cloud' ? this.cloudReachable : this.macReachable;
    return reach < 0 ? '重新连接' : '断开';
  }

  private handleSlotPrimaryAction(slot: RemoteGatewaySlot): void {
    if (slot === 'mac' && this.macConnection === null) {
      if (this.cloudConnection === null) {
        this.activeTab = 'cloud';
        this.openConnectSheet('cloud');
      } else {
        this.refreshOnlineDevices();
        this.showNotice('正在刷新云端在线 Mac…', false);
      }
      return;
    }
    const conn: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (conn === null) {
      this.openConnectSheet('cloud');
      return;
    }
    const reach: number = slot === 'cloud' ? this.cloudReachable : this.macReachable;
    if (reach < 0) {
      this.refreshSlot(slot, true);
    } else {
      this.confirmDisconnectSlot(slot);
    }
  }

  private macHealth(): MacGatewayHealth | undefined {
    return this.macStatus?.health;
  }

  private pushRegisteredFor(slot: RemoteGatewaySlot): boolean {
    const st: MacGatewayStatus | null = slot === 'cloud' ? this.cloudStatus : this.macStatus;
    return st !== null && st.device.pushRegistered;
  }

  private platformIconName(platform: string): string {
    const lower: string = platform.trim().toLowerCase();
    if (lower === 'macos') return 'ph_laptop';
    if (lower === 'ios' || lower === 'android' || lower === 'harmony') return 'ph_cpu';
    return 'ph_globe';
  }

  private tabIconName(tab: SettingsTabKey): string {
    if (tab === 'cloud') return 'ph_globe';
    if (tab === 'mac') return 'ph_laptop';
    return 'ph_cpu';
  }

  private statusCardTitle(): string {
    if (this.activeTab === 'local') return localHarmonyDeviceName();
    if (this.activeTab === 'mac') {
      const cloudMac: DeviceCapabilitiesSnapshot | null = this.onlineCloudMacDevice();
      if (cloudMac !== null) return cloudMac.deviceName;
      if (this.macConnection !== null && this.macConnection.name.trim().length > 0) {
        return this.macConnection.name.trim();
      }
      return 'Mac';
    }
    const conn: MacGatewayConnection | null = this.cloudConnection;
    if (conn !== null && conn.name.trim().length > 0) return conn.name.trim();
    return 'Amber 云端';
  }

  private statusCardSubtitle(): string {
    if (this.activeTab === 'mac') {
      if (this.onlineCloudMacDevice() !== null) return '已通过 Amber 云端协同';
      if (this.macConnection === null) {
        return this.cloudConnection === null ? '连接 Amber 云端后自动发现你的 Mac' : '等待 Mac 登录同一 Amber 云端';
      }
      if (this.macReachable === 0) return '正在检查旧版 Mac 连接…';
      if (this.macReachable < 0) return '旧版 Mac 连接暂时不可达';
      return '旧版 Mac 本机直连（兼容模式）';
    }
    const conn: MacGatewayConnection | null = this.cloudConnection;
    if (conn === null) {
      if (this.activeTab === 'local') return '未连接 Amber 云端';
      return '未连接';
    }
    const reach: number = this.cloudReachable;
    if (reach === 0) return '正在检查连接…';
    if (reach < 0) return '暂时无法连接';
    if (this.activeTab === 'local') return '已连接 Amber 云端';
    return this.xdevSseConnected ? '已连接 · 实时通道在线' : '已连接';
  }

  private slotStatusDotColor(slot: RemoteGatewaySlot): string {
    if (slot === 'mac' && this.onlineCloudMacDevice() !== null) return SUCCESS_FG;
    const conn: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (conn === null) return INK3;
    const reach: number = slot === 'cloud' ? this.cloudReachable : this.macReachable;
    if (reach > 0) return SUCCESS_FG;
    if (reach < 0) return ERROR;
    return WARNING_FG;
  }

  private deviceStatusColor(dev: DeviceCapabilitiesSnapshot | null | undefined): string {
    const state: DevicePresenceState = resolveDevicePresenceState(dev);
    if (state === 'online') return SUCCESS_FG;
    if (state === 'standby') return WARNING_FG;
    return INK3;
  }

  private deviceStatusLabel(dev: DeviceCapabilitiesSnapshot | null | undefined): string {
    if (dev?.online === true && dev.deviceId !== this.macConnection?.gatewayId) return '云端';
    if (resolveDevicePresenceState(dev) === 'standby') return '待机推送';
    return devicePresenceLabel(dev);
  }

  private deduplicatedCapabilityLabels(tools: string[]): string[] {
    const seen: Set<string> = new Set<string>();
    const out: string[] = [];
    for (let i: number = 0; i < tools.length; i++) {
      const label: string = humanCapabilityLabel(tools[i]);
      if (label.length > 0 && !seen.has(label)) {
        seen.add(label);
        out.push(label);
      }
    }
    return out;
  }

  private formatProviderDisplay(provider: string): string {
    const clean: string = provider.trim().toLowerCase();
    if (clean === 'openai') return 'OpenAI';
    if (clean === 'claude') return 'Claude';
    return provider;
  }

  private hasAdvancedTrailingRows(): boolean {
    if (this.activeTab === 'local') return true;
    if (this.activeTab === 'cloud' && this.cloudConnection !== null) return true;
    if (this.activeTab === 'mac' && this.macConnection !== null) return true;
    return false;
  }

  private canSwitchCloudModel(): boolean {
    return !this.cloudImporting
      && this.cloudModelDraft.trim().length > 0
      && this.cloudModelDraft.trim() !== (this.cloudConfig?.model.modelId ?? '');
  }

  // ── UI Builders ──

  @Builder
  SegmentTabItem(key: SettingsTabKey, label: string): void {
    Row() {
      Text(label)
        .fontSize(14)
        .fontWeight(this.activeTab === key ? 600 : FontWeight.Medium)
        .lineHeight(lineHeightForSize(14))
        .fontFamily(this.activeTab === key ? FONT_SANS_SEMIBOLD : FONT_SANS_MEDIUM)
        .fontColor(this.activeTab === key ? INK : INK2)
    }
    .layoutWeight(1)
    .height(36)
    .borderRadius(999)
    .backgroundColor(this.activeTab === key ? RAISED : Color.Transparent)
    .border({ width: this.activeTab === key ? 0.75 : 0, color: LINE2 })
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .onClick((): void => {
      this.activeTab = key;
      this.activityExpanded = false;
      this.advancedExpanded = false;
    })
  }

  @Builder
  SegmentedTabBar(): void {
    Row() {
      this.SegmentTabItem('cloud', '云端')
      this.SegmentTabItem('mac', 'Mac')
      this.SegmentTabItem('local', '本机')
    }
    .width('100%')
    .padding(3)
    .borderRadius(999)
    .backgroundColor(SURFACE2)
    .border({ width: 0.5, color: LINE })
  }

  // §3.4 D4：只配对了旧版 Mac、没接云端时的「升级到 Amber 云端」迁移引导
  @Builder
  MacNeedsCloudBannerCard(): void {
    Row({ space: 12 }) {
      Row() {
        Icon({ name: 'ph_globe', iconSize: 17, color: this.accentColorStore })
      }
      .width(34).height(34).borderRadius(10)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

      Column({ space: 3 }) {
        Text('升级到 Amber 云端')
          .fontSize(13.5)
          .lineHeight(19)
          .fontFamily(FONT_SANS_SEMIBOLD)
          .fontColor(INK)
          .width('100%')
        Text('请先在 Mac 端接入云端并扫码连接，升级后可统一处理审批、接力、看屏与定时任务。')
          .fontSize(12)
          .lineHeight(17)
          .fontFamily(FONT_SANS)
          .fontColor(INK3)
          .width('100%')
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)

      Text('去升级')
        .fontSize(12.5)
        .lineHeight(lineHeightForSize(12.5))
        .fontFamily(FONT_SANS_MEDIUM)
        .fontColor(ACCENT_INK)
        .padding({ left: 14, right: 14, top: 7, bottom: 7 })
        .constraintSize({ minHeight: 32 })
        .borderRadius(999)
        .backgroundColor(this.accentColorStore)
        .onClick((): void => {
          this.activeTab = 'cloud';
          this.openConnectSheet('cloud');
        })
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 13, bottom: 13 })
    .alignItems(VerticalAlign.Center)
  }

  // §3.4 D4：双配对且云端已在线发现 Mac 时提示可停用旧版 Mac 本机网关
  @Builder
  MacCloudMergedBannerCard(): void {
    Row({ space: 12 }) {
      Row() {
        Icon({ name: 'check_circle', iconSize: 17, color: SUCCESS_FG })
      }
      .width(34).height(34).borderRadius(10)
      .backgroundColor(SURFACE2)
      .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

      Column({ space: 3 }) {
        Text('已通过 Amber 云端协同')
          .fontSize(13.5)
          .lineHeight(19)
          .fontFamily(FONT_SANS_SEMIBOLD)
          .fontColor(INK)
          .width('100%')
        Text('你的 Mac 已连入云端，可停用旧版 Mac 本机网关。')
          .fontSize(12)
          .lineHeight(17)
          .fontFamily(FONT_SANS)
          .fontColor(INK3)
          .width('100%')
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)

      Text('停用旧版')
        .fontSize(12.5)
        .lineHeight(lineHeightForSize(12.5))
        .fontFamily(FONT_SANS_MEDIUM)
        .fontColor(ERROR)
        .padding({ left: 12, right: 12, top: 7, bottom: 7 })
        .constraintSize({ minHeight: 32 })
        .borderRadius(999)
        .backgroundColor(ERROR_BG)
        .onClick((): void => {
          this.confirmDisconnectSlot('mac');
        })
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 13, bottom: 13 })
    .alignItems(VerticalAlign.Center)
  }

  // 1. 状态卡（单行：连接状态 + 唯一主操作）
  @Builder
  StatusCardContent(): void {
    Row({ space: 12 }) {
      Row() {
        Icon({ name: this.tabIconName(this.activeTab), iconSize: 18, color: this.accentColorStore })
      }
      .width(38).height(38).borderRadius(10)
      .backgroundColor(accentSoftBg(this.accentColorStore))
      .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

      Column({ space: 3 }) {
        Text(this.statusCardTitle())
          .fontSize(15).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
          .lineHeight(lineHeightForSize(15))
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Row({ space: 6 }) {
          Column()
            .width(7).height(7).borderRadius(999)
            .backgroundColor(this.slotStatusDotColor(this.activeTab === 'mac' ? 'mac' : 'cloud'))
          Text(this.statusCardSubtitle())
            .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK3)
            .lineHeight(lineHeightForSize(12.5))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .alignItems(VerticalAlign.Center)
      }
      .layoutWeight(1).alignItems(HorizontalAlign.Start)

      Text(this.slotPrimaryActionLabel(this.activeTab === 'mac' ? 'mac' : 'cloud'))
        .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM)
        .lineHeight(lineHeightForSize(12.5))
        .fontColor(this.slotPrimaryActionLabel(this.activeTab === 'mac' ? 'mac' : 'cloud') === '断开' ? ERROR : ACCENT_INK)
        .padding({ left: 14, right: 14, top: 7, bottom: 7 })
        .constraintSize({ minHeight: 32 })
        .borderRadius(999)
        .backgroundColor(this.slotPrimaryActionLabel(this.activeTab === 'mac' ? 'mac' : 'cloud') === '断开'
          ? ERROR_BG : this.accentColorStore)
        .onClick((): void => { this.handleSlotPrimaryAction(this.activeTab === 'mac' ? 'mac' : 'cloud'); })
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
    .alignItems(VerticalAlign.Center)
  }

  // 「本机」Tab 合并的跨设备权限开关卡
  @Builder
  LocalPermissionsCard(): void {
    ToggleRow({
      label: '局域网直连',
      desc: '在同一网络下优先直传文件和单次截图',
      checked: this.lanTransferEnabled,
      onToggle: (): void => { this.toggleLanTransfer(); },
    })
    ToggleRow({
      label: '设备状态',
      desc: '允许其他设备查看本机电量与网络状态',
      checked: this.mailboxConsent.deviceStatus,
      onToggle: (): void => { this.toggleMailboxConsent('deviceStatus'); },
    })
    ToggleRow({
      label: '跨端剪贴板',
      desc: '允许在前台时与其他设备读写剪贴板',
      checked: this.mailboxConsent.clipboard,
      onToggle: (): void => { this.toggleMailboxConsent('clipboard'); },
    })
    ToggleRow({
      label: 'Amber 图片',
      desc: '允许其他设备读取 Amber 中已保存的图片',
      checked: this.mailboxConsent.mediaBridge,
      isLast: true,
      onToggle: (): void => { this.toggleMailboxConsent('mediaBridge'); },
    })
  }

  // 2. 在线设备列表
  @Builder
  OnlineDevicesCard(): void {
    if (this.devicesForCurrentTab().length === 0) {
      Row({ space: 12 }) {
        Row() {
          Icon({ name: 'ph_laptop', iconSize: 17, color: INK3 })
        }
        .width(34).height(34).borderRadius(10)
        .backgroundColor(SURFACE2)
        .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

        Column({ space: 2 }) {
          Text(this.onlineDevicesLoading ? '正在获取设备…' : '暂无其他设备')
            .fontSize(14.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
            .lineHeight(lineHeightForSize(14.5))
          Text(this.cloudConnection === null ? '连接 Amber 云端后可查看其他设备' : '其他已配对的设备会显示在这里')
            .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK3)
            .lineHeight(18)
        }
        .layoutWeight(1).alignItems(HorizontalAlign.Start)
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 14, bottom: 14 })
      .alignItems(VerticalAlign.Center)
    } else {
      ForEach(this.devicesForCurrentTab(), (dev: DeviceCapabilitiesSnapshot, idx: number): void => {
        Column() {
          Row({ space: 12 }) {
            Row() {
              Icon({ name: this.platformIconName(dev.platform), iconSize: 18, color: this.accentColorStore })
            }
            .width(34).height(34).borderRadius(9)
            .backgroundColor(accentSoftBg(this.accentColorStore))
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

            Column({ space: 3 }) {
              Row({ space: 6 }) {
                Text(dev.deviceName)
                  .fontSize(14.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                  .lineHeight(lineHeightForSize(14.5))
                  .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  .constraintSize({ maxWidth: '72%' })
                Text(humanPlatformLabel(dev.platform))
                  .fontSize(11).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
                  .lineHeight(lineHeightForSize(11))
                  .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                  .borderRadius(6).backgroundColor(SURFACE2)
              }
              .alignItems(VerticalAlign.Center)

              Row({ space: 5 }) {
                Column()
                  .width(6).height(6).borderRadius(999)
                  .backgroundColor(this.deviceStatusColor(dev))
                Text(this.deviceStatusLabel(dev))
                  .fontSize(12).fontFamily(FONT_SANS).fontColor(this.deviceStatusColor(dev))
                if (dev.lastSeenAtMs !== undefined && dev.lastSeenAtMs > 0) {
                  Text(`· ${relativeTime(dev.lastSeenAtMs / 1000)}`)
                    .fontSize(12).fontFamily(FONT_SANS).fontColor(INK3)
                }
              }
              .alignItems(VerticalAlign.Center)
            }
            .layoutWeight(1).alignItems(HorizontalAlign.Start)

            Icon({ name: 'chevron_right', iconSize: 16, color: INK4 })
          }
          .width('100%')
          .padding({ left: 14, right: 14, top: 12, bottom: 12 })
          .alignItems(VerticalAlign.Center)
          .onClick((): void => {
            if (Date.now() < this.suppressRowClickUntilMs) return;
            this.openDeviceSheet(dev);
          })
          .gesture(
            LongPressGesture({ duration: 450 })
              .onAction((): void => {
                if (!this.canRenameDevice(dev)) return;
                this.suppressRowClickUntilMs = Date.now() + 400;
                this.openRenameDeviceSheet(dev);
              }),
          )

          if (idx < this.devicesForCurrentTab().length - 1) {
            Row() {
              Row().width('100%').height(0.5).backgroundColor(LINE)
            }
            .width('100%').padding({ left: 60, right: 14 })
          }
        }
        .width('100%')
      }, (dev: DeviceCapabilitiesSnapshot, idx: number): string =>
        `${idx}-${dev.deviceId}-${dev.deviceName}-${resolveDevicePresenceState(dev)}-${dev.pushReachable === true}-${dev.lastSeenAtMs ?? 0}-${dev.tools.join(',')}`)
    }
  }

  // 3. 最近跨设备活动（默认折叠，最多 5 条；直读 @State 避免 @Builder 传值不响应）
  @Builder
  RecentActivityCard(): void {
    Column() {
      Row({ space: 10 }) {
        Column({ space: 3 }) {
          Text('最近跨设备活动')
            .fontSize(15).fontWeight(600).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
            .lineHeight(lineHeightForSize(15))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Text('审批、接力、快传与远程调用记录')
            .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK3)
            .lineHeight(18)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .layoutWeight(1).alignItems(HorizontalAlign.Start)

        Row({ space: 6 }) {
          Text(this.activityExpanded ? '收起' : `${this.recentActivities().length} 条`)
            .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
            .lineHeight(lineHeightForSize(12.5))
          Icon({ name: 'chevron_down', iconSize: 14, color: INK3 })
            .rotate({ angle: this.activityExpanded ? 180 : 0 })
        }
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .constraintSize({ minHeight: 58 })
      .padding({ left: 16, right: 16, top: 12, bottom: 12 })
      .alignItems(VerticalAlign.Center)
      .onClick((): void => {
        this.activityExpanded = !this.activityExpanded;
        if (this.activityExpanded) this.refreshRecentActivities();
      })

      if (this.activityExpanded) {
        PaperSeparator()
      }
    }
    .width('100%')
    if (this.activityExpanded) {
      if (this.recentHandoffs.length > 0) {
        ForEach(this.recentHandoffs, (ho: ConversationHandoffItem, hIdx: number): void => {
          NavRow({
            label: `待接续 · 来自 ${ho.sourceDeviceName}`,
            desc: ho.summary,
            linkText: this.busy ? '准备中…' : '继续',
            showChevron: false,
            isLast: this.recentActivities().length === 0 && hIdx === this.recentHandoffs.length - 1,
            onRowClick: (): void => {
              this.continueHandoffFromSettings(ho).catch((): void => {});
            },
          })
        }, (ho: ConversationHandoffItem): string => `settings-ho-${ho.id}`)
      }
      if (this.recentActivities().length === 0 && this.recentHandoffs.length === 0) {
        Row() {
          Text('近期没有跨设备活动')
            .fontSize(13).fontFamily(FONT_SANS).fontColor(INK3)
        }
        .width('100%').padding({ left: 16, right: 16, top: 14, bottom: 14 })
      } else {
        ForEach(this.recentActivities(), (act: CrossDeviceActivityItem, idx: number): void => {
          NavRow({
            label: act.title,
            desc: act.subtitle,
            valueText: act.createdAtMs > 0 ? relativeTime(act.createdAtMs / 1000) : '',
            showChevron: false,
            isLast: idx === this.recentActivities().length - 1,
          })
        }, (act: CrossDeviceActivityItem): string => `${act.id}-${act.createdAtMs}`)
      }
    }
  }

  // 4. 高级（默认折叠，收纳同步、手动刷新、模型同步与兜底操作）
  @Builder
  HostChip(host: ActiveDialogueHost, label: string): void {
    Text(label)
      .fontSize(12.5).fontFamily(FONT_SANS)
      .fontWeight(this.activeHost === host ? FontWeight.Medium : FontWeight.Normal)
      .lineHeight(lineHeightForSize(12.5))
      .fontColor(this.activeHost === host ? this.accentColorStore : (host === 'local' || this.connectionForSlot(host) !== null ? INK2 : INK3))
      .padding({ left: 14, right: 14, top: 7, bottom: 7 })
      .constraintSize({ minHeight: 32 })
      .borderRadius(999)
      .backgroundColor(this.activeHost === host ? accentSoftBg(this.accentColorStore) : SURFACE2)
      .border({
        width: this.activeHost === host ? 1 : 0.75,
        color: this.activeHost === host ? this.accentColorStore : LINE,
      })
      .opacity(host === 'local' || this.connectionForSlot(host) !== null ? 1 : 0.45)
      .onClick((): void => { this.selectDefaultHost(host); })
  }

  @Builder
  AdvancedCard(): void {
    Column() {
      Row({ space: 10 }) {
        Column({ space: 3 }) {
          Text('高级')
            .fontSize(15).fontWeight(600).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
            .lineHeight(lineHeightForSize(15))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Text('同步、手动刷新、默认对话位置与其他选项')
            .fontSize(12.5).fontFamily(FONT_SANS).fontColor(INK3)
            .lineHeight(18)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .layoutWeight(1).alignItems(HorizontalAlign.Start)

        Row({ space: 6 }) {
          Text(this.advancedExpanded ? '收起' : '展开')
            .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
            .lineHeight(lineHeightForSize(12.5))
          Icon({ name: 'chevron_down', iconSize: 14, color: INK3 })
            .rotate({ angle: this.advancedExpanded ? 180 : 0 })
        }
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .constraintSize({ minHeight: 58 })
      .padding({ left: 16, right: 16, top: 12, bottom: 12 })
      .alignItems(VerticalAlign.Center)
      .onClick((): void => { this.advancedExpanded = !this.advancedExpanded; })

      if (this.advancedExpanded) {
        PaperSeparator()
      }
    }
    .width('100%')
    if (this.advancedExpanded) {
      Column() {
        Column({ space: 10 }) {
          Text('默认对话位置')
            .fontSize(13).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2).width('100%')
          Row({ space: 8 }) {
            this.HostChip('local', '本机')
            this.HostChip('mac', 'Mac')
            this.HostChip('cloud', '云端')
          }
          .width('100%')
        }
        .width('100%')
        .padding({ left: 16, right: 16, top: 12, bottom: 12 })
        PaperSeparator()
      }
      .width('100%')

      if (this.hasAnyPaired()) {
        NavRow({
          label: '同步待办、记忆、规则与人设',
          desc: this.unifiedSyncText,
          linkText: this.unifiedSyncing ? '同步中…' : '立即同步',
          showChevron: false,
          onRowClick: (): void => { this.triggerUnifiedSyncNow(); },
        })
      }

      NavRow({
        label: '手动刷新设备与连接状态',
        linkText: '刷新',
        showChevron: false,
        isLast: !this.hasAdvancedTrailingRows(),
        onRowClick: (): void => {
          this.refreshAll();
          this.showNotice('正在刷新状态…', false);
        },
      })

      if (this.activeTab === 'local') {
        if (this.cloudConnection !== null) {
          NavRow({
            label: '同步本机权限',
            linkText: '同步',
            showChevron: false,
            onRowClick: (): void => {
              getDeviceToolMailboxRuntime().refreshAndSync().catch((): void => {
                if (!this.disposed) this.showNotice('同步失败，请重试。', true);
              });
            },
          })
        }
        ToggleRow({
          label: '同步本机活跃状态',
          desc: '同步前后台与电量，便于把提醒优先送到你正在用的设备',
          checked: this.deviceContextEnabled,
          onToggle: (): void => { this.toggleDeviceContextReporting(); },
        })
        ToggleRow({
          label: '系统通知提醒',
          desc: '开启时立即申请通知权限，用于接收跨设备提醒',
          checked: this.notificationsEnabled,
          isLast: true,
          onToggle: (): void => { this.toggleNotificationsPermission(); },
        })
      }

      if (this.activeTab === 'cloud' && this.cloudConnection !== null) {
        NavRow({
          label: '云端消息提醒',
          desc: this.cloudStatus === null ? '—' : (this.pushRegisteredFor('cloud') ? '已开启' : '未开启'),
          linkText: this.cloudStatus === null ? '' : (this.pushRegisteredFor('cloud') ? '测试' : '开启'),
          showChevron: false,
          isLast: !this.pushRegisteredFor('cloud') && !this.apiRelaySupported && this.cloudConfigUnsupported,
          onRowClick: (): void => {
            if (this.cloudStatus === null) return;
            if (this.pushRegisteredFor('cloud')) this.testPushForSlot('cloud');
            else this.enablePushForSlot('cloud');
          },
        })
        if (this.pushRegisteredFor('cloud')) {
          NavRow({
            label: '关闭本机云端推送提醒',
            desc: '注销本设备推送令牌，仅保留前台实时通知',
            linkText: '关闭',
            showChevron: false,
            isLast: !this.apiRelaySupported && this.cloudConfigUnsupported,
            onRowClick: (): void => { this.disablePushForSlot('cloud'); },
          })
        }
        if (this.apiRelaySupported) {
          NavRow({
            label: this.dropSending ? '发送中…' : '快传本机剪贴板',
            desc: '把当前复制的文字发送给其他设备',
            iconName: 'clipboard',
            onRowClick: (): void => { this.sendLocalClipboardDrop(); },
          })
          NavRow({
            label: this.dropSending ? '发送中…' : '快传相册图片',
            desc: '从相册选择一张图片发给其他设备',
            iconName: 'hi_camera',
            isLast: this.dropItems.length === 0 && this.cloudConfigUnsupported,
            onRowClick: (): void => { this.sendPickedImageDrop(); },
          })
          if (this.dropItems.length > 0) {
            ForEach(this.dropItems.slice(0, 5), (item: AmberRelayItemMeta, idx: number): void => {
              NavRow({
                label: item.textPreview ?? item.filename ?? (item.kind === 'image' ? '收到图片' : '收到文件'),
                desc: `来自 ${item.sourceDeviceName} · ${formatCompactSize(item.byteSize)}`,
                linkText: item.kind === 'clipboard' ? '复制' : '保存',
                showChevron: false,
                isLast: this.cloudConfigUnsupported && idx === Math.min(this.dropItems.length, 5) - 1,
                onRowClick: (): void => { this.receiveDropItem(item); },
              })
            }, (item: AmberRelayItemMeta): string => `adv-drop-${item.id}`)
          }
        }
        if (!this.cloudConfigUnsupported) {
          if (this.cloudConfig === null) {
            NavRow({
              label: this.cloudConfigLoading ? '正在读取云端模型…' : '读取云端模型配置',
              showChevron: false,
              isLast: true,
              onRowClick: (): void => { this.refreshCloudConfig(); },
            })
          } else {
            NavRow({
              label: '当前云端模型',
              valueText: this.cloudConfig.model.modelId.length > 0
                ? `${this.formatProviderDisplay(this.cloudConfig.model.provider)} · ${this.cloudConfig.model.modelId}` : '未配置',
              showChevron: false,
              isLast: (this.cloudConfig.model.provider === 'openai' || this.cloudConfig.model.provider === 'claude')
                || (this.localImportOptions.length === 0 && !this.importKeyChanged),
            })
            if (this.cloudConfig.model.provider === 'openai' || this.cloudConfig.model.provider === 'claude') {
              Column() {
                Row({ space: 8 }) {
                  TextInput({ text: this.cloudModelDraft, placeholder: '输入要切换的模型名' })
                    .fontSize(13.5).fontColor(INK).placeholderColor(INK3)
                    .backgroundColor(SURFACE2)
                    .border({ width: 0.75, color: LINE })
                    .borderRadius(10)
                    .padding({ left: 12, right: 12 })
                    .height(38).layoutWeight(1)
                    .onChange((val: string): void => { this.cloudModelDraft = val; })
                  Text(this.cloudImporting ? '切换中…' : '切换')
                    .fontSize(13).fontFamily(FONT_SANS_MEDIUM)
                    .fontColor(this.canSwitchCloudModel() ? ACCENT_INK : INK3)
                    .padding({ left: 14, right: 14, top: 8, bottom: 8 })
                    .constraintSize({ minHeight: 38 })
                    .borderRadius(10)
                    .backgroundColor(this.canSwitchCloudModel() ? this.accentColorStore : SURFACE2)
                    .opacity(this.canSwitchCloudModel() ? 1 : 0.6)
                    .onClick((): void => {
                      if (this.canSwitchCloudModel()) this.changeCloudModelId();
                    })
                }
                .width('100%').padding({ left: 16, right: 16, top: 2, bottom: 12 })
                .alignItems(VerticalAlign.Center)
                if (this.importKeyChanged || this.localImportOptions.length > 0) {
                  PaperSeparator()
                }
              }
              .width('100%')
            }
            if (this.importKeyChanged) {
              NavRow({
                label: '重新信任云端密钥',
                danger: true,
                showChevron: false,
                isLast: this.localImportOptions.length === 0,
                onRowClick: (): void => { this.resetImportTrust(); },
              })
            }
            ForEach(this.localImportOptions.slice(0, 6), (opt: LocalCloudImportOption, idx: number): void => {
              NavRow({
                label: this.cloudImporting ? '同步中…' : `同步 · ${opt.label}`,
                isLast: idx === Math.min(this.localImportOptions.length, 6) - 1,
                onRowClick: (): void => { this.importLocalOptionToCloud(opt); },
              })
            }, (opt: LocalCloudImportOption): string => opt.id)
          }
        }
      }

      if (this.activeTab === 'mac' && this.macConnection !== null) {
        NavRow({
          label: 'Mac 任务提醒推送',
          desc: this.macStatus === null ? '—' : (this.pushRegisteredFor('mac') ? '已开启' : '未开启'),
          linkText: this.macStatus === null ? '' : (this.pushRegisteredFor('mac') ? '测试' : '开启'),
          showChevron: false,
          isLast: this.macHealth() === undefined && this.macStatus?.synaraURL === undefined,
          onRowClick: (): void => {
            if (this.macStatus === null) return;
            if (this.pushRegisteredFor('mac')) this.testPushForSlot('mac');
            else this.enablePushForSlot('mac');
          },
        })
        if (this.macHealth() !== undefined) {
          NavRow({
            label: 'Mac 设备状态',
            desc: `内存${levelLabel(this.macHealth()?.memoryPressure ?? '')} · 温度${levelLabel(this.macHealth()?.thermal ?? '')}`,
            valueText: this.macHealth()?.diskFreeBytes !== undefined
              ? `剩余 ${formatBytes(this.macHealth()?.diskFreeBytes ?? 0)}` : '',
            showChevron: false,
            isLast: this.macStatus?.synaraURL === undefined,
          })
        }
        if (this.macStatus?.synaraURL !== undefined) {
          NavRow({
            label: '在浏览器中查看 Mac',
            showChevron: true,
            isLast: true,
            onRowClick: (): void => { this.openSynara(this.macStatus?.synaraURL ?? ''); },
          })
        }
      }
    }
  }

  // ── 底部浮层：连接与配对确认 ──

  @Builder
  ConnectSheetBuilder(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        Column({ space: 14 }) {
          Row() {
            Text(this.pending !== null
              ? `确认连接${this.connectSheetSlot === 'cloud' ? '云端' : ' Mac'}`
              : `连接${this.connectSheetSlot === 'cloud' ? ' Amber 云端' : ' Mac'}`)
              .fontSize(17).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK).layoutWeight(1)
            Row() {
              Icon({ name: 'close', iconSize: 14, color: INK2 })
            }
            .width(34).height(34).borderRadius(17)
            .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .accessibilityText('关闭')
            .onClick((): void => { this.closeConnectSheet(); })
          }
          .width('100%').padding({ left: 20, right: 16, top: 10 })
          .alignItems(VerticalAlign.Center)

          if (this.pending !== null) {
            Column() {
              Column({ space: 6 }) {
                Text(this.pending.name || (this.connectSheetSlot === 'cloud' ? 'Amber 云端' : 'Mac'))
                  .fontSize(15).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
                Text(`安全指纹：${this.pending.fp}`)
                  .fontSize(12).lineHeight(18).fontFamily(FONT_SANS).fontColor(INK3)
              }
              .width('100%').padding(14).borderRadius(16)
              .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
              .alignItems(HorizontalAlign.Start)
            }
            .width('100%').padding({ left: 16, right: 16 })

            Row({ space: 10 }) {
              BtnGhost({ label: '取消', onTap: (): void => { this.pending = null; } })
              Blank()
              BtnFill({ label: this.busy ? '连接中…' : '确认连接', onTap: (): void => { this.confirmPairing(); } })
            }
            .width('100%').padding({ left: 16, right: 16, bottom: 28 })
          } else {
            Column({ space: 10 }) {
              Row({ space: 12 }) {
                Row() {
                  Icon({ name: 'hi_camera', iconSize: 19, color: this.accentColorStore })
                }
                .width(38).height(38).borderRadius(10)
                .backgroundColor(accentSoftBg(this.accentColorStore))
                .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

                Column({ space: 3 }) {
                  Text('扫码连接')
                    .fontSize(15).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
                  Text(`扫描${this.connectSheetSlot === 'cloud' ? '云端' : ' Mac '}页面上的配对二维码`)
                    .fontSize(12.5).lineHeight(17).fontFamily(FONT_SANS).fontColor(INK3)
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)

                Icon({ name: 'chevron_right', iconSize: 16, color: INK4 })
              }
              .width('100%').padding(14).borderRadius(16)
              .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => { this.scanForSlot(this.connectSheetSlot); })

              Row({ space: 12 }) {
                Row() {
                  Icon({ name: 'clipboard', iconSize: 19, color: this.accentColorStore })
                }
                .width(38).height(38).borderRadius(10)
                .backgroundColor(accentSoftBg(this.accentColorStore))
                .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

                Column({ space: 3 }) {
                  Text('粘贴配对链接')
                    .fontSize(15).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
                  Text('从剪贴板读取配对链接完成连接')
                    .fontSize(12.5).lineHeight(17).fontFamily(FONT_SANS).fontColor(INK3)
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)

                Icon({ name: 'chevron_right', iconSize: 16, color: INK4 })
              }
              .width('100%').padding(14).borderRadius(16)
              .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => { this.pasteForSlot(this.connectSheetSlot); })
            }
            .width('100%').padding({ left: 16, right: 16, bottom: 28 })
          }
        }
        .width('100%').backgroundColor(BG)
      }, (e: number): string => `connect-sheet-theme-${e}`)
    }
    .width('100%').backgroundColor(BG)
  }

  // ── 底部浮层：设备详情（能力 + 看屏幕 / 发文件 / 接力到这台） ──

  @Builder
  DeviceDetailSheetBuilder(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        Column({ space: 14 }) {
          Row({ space: 10 }) {
            Row() {
              Icon({ name: this.platformIconName(this.selectedDevice?.platform ?? ''), iconSize: 18, color: this.accentColorStore })
            }
            .width(36).height(36).borderRadius(10)
            .backgroundColor(accentSoftBg(this.accentColorStore))
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

            Column({ space: 2 }) {
              Text(this.selectedDevice?.deviceName ?? '设备')
                .fontSize(17).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK)
                .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
              Row({ space: 5 }) {
                Column()
                  .width(6).height(6).borderRadius(999)
                  .backgroundColor(this.deviceStatusColor(this.selectedDevice))
                Text(`${humanPlatformLabel(this.selectedDevice?.platform ?? '')} · ${this.deviceStatusLabel(this.selectedDevice)}`)
                  .fontSize(12).fontFamily(FONT_SANS).fontColor(INK3)
              }
              .alignItems(VerticalAlign.Center)
            }
            .layoutWeight(1).alignItems(HorizontalAlign.Start)

            Row() {
              Icon({ name: 'close', iconSize: 14, color: INK2 })
            }
            .width(34).height(34).borderRadius(17)
            .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .accessibilityText('关闭')
            .onClick((): void => { this.closeDeviceSheet(); })
          }
          .width('100%').padding({ left: 20, right: 16, top: 10 })
          .alignItems(VerticalAlign.Center)

          Scroll() {
            Column({ space: 14 }) {
              // 已开放能力标签（去重展示）
              if (this.deduplicatedCapabilityLabels(this.selectedDevice?.tools ?? []).length > 0) {
                Column({ space: 8 }) {
                  Text('可用能力').fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(INK3)
                  Flex({ wrap: FlexWrap.Wrap }) {
                    ForEach(this.deduplicatedCapabilityLabels(this.selectedDevice?.tools ?? []), (label: string): void => {
                      Text(label)
                        .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
                        .padding({ left: 11, right: 11, top: 6, bottom: 6 })
                        .margin({ right: 8, bottom: 8 })
                        .borderRadius(999).backgroundColor(SURFACE).border({ width: 0.5, color: LINE })
                    }, (label: string): string => label)
                  }
                  .width('100%')
                }
                .width('100%').padding({ left: 20, right: 20 }).alignItems(HorizontalAlign.Start)
              }

              // 屏幕预览（点「看屏幕」后呈现）
              if (this.peekImage !== undefined) {
                Column({ space: 6 }) {
                  Image(this.peekImage)
                    .width('100%').height(220).objectFit(ImageFit.Contain)
                    .borderRadius(12).backgroundColor(SURFACE).border({ width: 0.5, color: LINE })
                  Text(this.peekCaption || '屏幕画面')
                    .fontSize(12).fontFamily(FONT_SANS).fontColor(INK3)
                }
                .width('100%').padding({ left: 16, right: 16 })
              }

              // 操作按钮（不支持的能力或云端 404 时隐藏对应按钮；云端已连接时提供重命名）
              if (this.canRenameDevice(this.selectedDevice)) {
                Column({ space: 10 }) {
                  if ((this.selectedDevice !== null && this.selectedDevice.online === true
                    && deviceSupportsScreenPeek(this.selectedDevice.tools, this.currentApiSupport()))
                    || deviceSupportsSendFile(this.currentApiSupport())
                    || deviceSupportsHandoff(this.currentApiSupport())) {
                    Row({ space: 10 }) {
                      if (this.selectedDevice !== null && this.selectedDevice.online === true
                        && deviceSupportsScreenPeek(this.selectedDevice.tools, this.currentApiSupport())) {
                        Text(this.peekLoading ? '获取中…' : (this.peekImage !== undefined ? '刷新画面' : '看屏幕'))
                          .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                          .layoutWeight(1).textAlign(TextAlign.Center)
                          .constraintSize({ minHeight: 42 })
                          .padding({ top: 10, bottom: 10 }).borderRadius(12)
                          .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
                          .onClick((): void => { this.peekSelectedDeviceScreen(); })
                      }
                      if (deviceSupportsSendFile(this.currentApiSupport())) {
                        Text(this.deviceActionBusy ? '处理中…' : '发文件')
                          .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                          .layoutWeight(1).textAlign(TextAlign.Center)
                          .constraintSize({ minHeight: 42 })
                          .padding({ top: 10, bottom: 10 }).borderRadius(12)
                          .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
                          .onClick((): void => { this.sendFileToSelectedDevice(); })
                      }
                      if (deviceSupportsHandoff(this.currentApiSupport())) {
                        Text(this.deviceActionBusy ? '接力中…' : '接力主对话到这台')
                          .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
                          .layoutWeight(1).textAlign(TextAlign.Center)
                          .constraintSize({ minHeight: 42 })
                          .padding({ top: 10, bottom: 10 }).borderRadius(12)
                          .backgroundColor(this.accentColorStore)
                          .onClick((): void => { this.handoffToSelectedDevice(this.selectedDevice, getMainConversationIdSync()); })
                      }
                    }
                    .width('100%')
                  }

                  Text('重命名')
                    .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                    .width('100%').textAlign(TextAlign.Center)
                    .constraintSize({ minHeight: 42 })
                    .padding({ top: 10, bottom: 10 }).borderRadius(12)
                    .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
                    .onClick((): void => {
                      if (this.selectedDevice !== null) {
                        this.openRenameDeviceSheet(this.selectedDevice);
                      }
                    })
                }
                .width('100%').padding({ left: 16, right: 16, bottom: 28 })
              } else {
                Text(this.cloudConnection === null ? '连接 Amber 云端后可使用跨设备看屏幕、发文件与接力。' : '当前设备暂不支持更多远端操作。')
                  .fontSize(12.5).lineHeight(18).fontFamily(FONT_SANS).fontColor(INK3)
                  .width('100%').padding({ left: 20, right: 20, bottom: 28 })
              }
            }
            .width('100%')
          }
          .layoutWeight(1).align(Alignment.TopStart)
        }
        .width('100%').height('100%').backgroundColor(BG)
      }, (e: number): string => `device-sheet-theme-${e}`)
    }
    .width('100%').height('100%').backgroundColor(BG)
  }

  // ── 底部浮层：重命名设备 ──

  @Builder
  RenameDeviceSheetBuilder(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        Column({ space: 14 }) {
          Row() {
            Text('重命名设备')
              .fontSize(17).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK).layoutWeight(1)
            Row() {
              Icon({ name: 'close', iconSize: 14, color: INK2 })
            }
            .width(34).height(34).borderRadius(17)
            .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .opacity(this.renameSubmitting ? 0.5 : 1)
            .accessibilityText('关闭')
            .onClick((): void => { this.closeRenameDeviceSheet(); })
          }
          .width('100%').padding({ left: 20, right: 16, top: 10 })
          .alignItems(VerticalAlign.Center)

          Column({ space: 6 }) {
            TextInput({ text: this.renameDraft, placeholder: '输入设备名称' })
              .height(44)
              .fontSize(15).fontFamily(FONT_SANS).fontColor(INK).placeholderColor(INK3)
              .backgroundColor(SURFACE)
              .border({ width: 0.75, color: this.renameError.length > 0 ? ERROR : LINE })
              .borderRadius(12)
              .padding({ left: 14, right: 14 })
              .maxLength(DEVICE_NAME_MAX_LENGTH)
              .enabled(!this.renameSubmitting)
              .onChange((val: string): void => {
                this.renameDraft = val;
                if (this.renameError.length > 0) this.renameError = '';
              })
              .onSubmit((): void => {
                if (this.canSubmitRename()) {
                  this.submitRenameDevice().catch((): void => {});
                }
              })

            Row({ space: 8 }) {
              if (this.renameError.length > 0) {
                Text(this.renameError)
                  .fontSize(12).lineHeight(17).fontFamily(FONT_SANS).fontColor(ERROR)
                  .layoutWeight(1)
              } else {
                Blank()
              }
              Text(`${this.renameDraft.trim().length}/${DEVICE_NAME_MAX_LENGTH}`)
                .fontSize(11.5).fontFamily(FONT_SANS).fontColor(INK3)
            }
            .width('100%').padding({ left: 2, right: 2 })
            .alignItems(VerticalAlign.Center)
          }
          .width('100%').padding({ left: 16, right: 16 })

          Row({ space: 10 }) {
            Text('取消')
              .fontSize(14).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
              .layoutWeight(1).textAlign(TextAlign.Center)
              .constraintSize({ minHeight: 42 })
              .padding({ top: 10, bottom: 10 }).borderRadius(12)
              .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
              .opacity(this.renameSubmitting ? 0.5 : 1)
              .enabled(!this.renameSubmitting)
              .onClick((): void => { this.closeRenameDeviceSheet(); })

            Text(this.renameSubmitting ? '保存中…' : '保存')
              .fontSize(14).fontFamily(FONT_SANS_MEDIUM)
              .fontColor(this.canSubmitRename() ? ACCENT_INK : INK3)
              .layoutWeight(1).textAlign(TextAlign.Center)
              .constraintSize({ minHeight: 42 })
              .padding({ top: 10, bottom: 10 }).borderRadius(12)
              .backgroundColor(this.canSubmitRename() ? this.accentColorStore : SURFACE2)
              .opacity(this.canSubmitRename() ? 1 : 0.6)
              .enabled(this.canSubmitRename())
              .onClick((): void => {
                this.submitRenameDevice().catch((): void => {});
              })
          }
          .width('100%').padding({ left: 16, right: 16, bottom: 28 })
        }
        .width('100%').backgroundColor(BG)
      }, (e: number): string => `rename-sheet-theme-${e}`)
    }
    .width('100%').backgroundColor(BG)
  }

  build(): void {
    Column() {
      // 主题纪元重挂载(勿拆)
      ForEach([this.themeEpoch], (_e: number): void => {
        CenteredTitleBar({ title: 'Amber 多终端' })
        if (!this.loaded) {
          Text('加载中…').fontSize(META).fontColor(INK3).padding({ top: 40 })
        } else {
          Column() {
            this.SegmentedTabBar()
          }
          .width('100%').padding({ left: 16, right: 16, top: 4, bottom: 10 })

          Scroll() {
            Column({ space: 0 }) {
              if (this.notice.length > 0) {
                Column() {
                  Row({ space: 10 }) {
                    Icon({
                      name: this.noticeIsError ? 'info' : 'check_circle',
                      iconSize: 16,
                      color: this.noticeIsError ? ERROR : SUCCESS_FG,
                    })
                    Text(this.notice)
                      .fontSize(13).lineHeight(19).fontFamily(FONT_SANS)
                      .fontColor(this.noticeIsError ? INK : INK2)
                      .layoutWeight(1)
                    if (this.noticeIsError && this.retryAction !== null) {
                      Text('重试')
                        .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(this.accentColorStore)
                        .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                        .borderRadius(999).backgroundColor(accentSoftBg(this.accentColorStore))
                        .onClick((): void => {
                          const fn: (() => void) | null = this.retryAction;
                          if (fn !== null) fn();
                        })
                    }
                  }
                  .width('100%').padding({ left: 14, right: 14, top: 10, bottom: 10 })
                  .borderRadius(14)
                  .backgroundColor(this.noticeIsError ? ERROR_BG : SURFACE)
                  .border({ width: 0.75, color: this.noticeIsError ? ERROR : LINE })
                  .alignItems(VerticalAlign.Center)
                }
                .width('100%').padding({ left: 16, right: 16, top: 4, bottom: 6 })
              }

              // §3.4 D4：纯 Mac 存量用户升级到云端引导 / 双配对已通过云端协同时提示可停用旧版
              if (this.activeTab === 'mac' && this.macMigrationStatus() === 'pure_mac_upgrade') {
                CardGroup({ radius: 18, stroke: true, content: (): void => { this.MacNeedsCloudBannerCard(); } })
                  .margin({ left: 16, right: 16, top: 6, bottom: 6 })
              } else if (this.activeTab === 'mac' && this.macMigrationStatus() === 'dual_paired_cloud_mac_online') {
                CardGroup({ radius: 18, stroke: true, content: (): void => { this.MacCloudMergedBannerCard(); } })
                  .margin({ left: 16, right: 16, top: 6, bottom: 6 })
              }

              // 1. 状态卡（单行）
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.StatusCardContent(); } })
                .margin({ left: 16, right: 16, top: 6 })

              // 「本机」Tab：合并后的跨设备权限开关卡
              if (this.activeTab === 'local') {
                PlainSection({ label: '传输与本机权限' })
                CardGroup({ radius: 18, stroke: true, content: (): void => { this.LocalPermissionsCard(); } })
                  .margin({ left: 16, right: 16 })
                FooterNote({ text: '开启需要系统授权的开关时会当场申请；未授权将自动保持关闭。' })
              }

              // 2. 在线设备列表
              PlainSection({ label: '已配对设备' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.OnlineDevicesCard(); } })
                .margin({ left: 16, right: 16 })

              // 3. 最近跨设备活动（默认折叠，最多 5 条）
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.RecentActivityCard(); } })
                .margin({ left: 16, right: 16, top: 14 })

              // 4. 高级（默认折叠）
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.AdvancedCard(); } })
                .margin({ left: 16, right: 16, top: 12 })

              PageSpacer()
            }
            .width('100%')
          }
          .align(Alignment.TopStart)
          .layoutWeight(1)
        }
      }, (e: number): string => `theme-${e}`)
      Column()
        .width(0).height(0)
        .hitTestBehavior(HitTestMode.None)
        .bindSheet($$this.deviceSheetOpen, this.DeviceDetailSheetBuilder(), {
          detents: [SheetSize.MEDIUM, SheetSize.LARGE],
          dragBar: true,
          showClose: false,
          backgroundColor: BG,
          onDisappear: (): void => {
            this.clearScreenPeek();
            const queued: DeviceCapabilitiesSnapshot | null = this.pendingRenameDevice;
            if (queued !== null && !this.disposed) {
              this.pendingRenameDevice = null;
              this.presentRenameSheet(queued);
            }
          },
        })
      Column()
        .width(0).height(0)
        .hitTestBehavior(HitTestMode.None)
        .bindSheet($$this.renameSheetOpen, this.RenameDeviceSheetBuilder(), {
          height: SheetSize.FIT_CONTENT,
          dragBar: true,
          showClose: false,
          backgroundColor: BG,
          onDisappear: (): void => { this.resetRenameSheetState(); },
        })
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').height('100%').backgroundColor(BG)
    .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.TOP, SafeAreaEdge.BOTTOM])
    .bindSheet($$this.connectSheetOpen, this.ConnectSheetBuilder(), {
      height: SheetSize.FIT_CONTENT,
      dragBar: true,
      showClose: false,
      backgroundColor: BG,
      onDisappear: (): void => { this.pending = null; },
    })
  }
}

const relativeTime = (secondsSince1970: number): string => {
  const diff: number = Math.max(0, Date.now() / 1000 - secondsSince1970);
  if (diff < 60) return '刚刚';
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`;
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`;
  return `${Math.floor(diff / 86400)} 天前`;
};

const errorKind = (e: Error): string => e instanceof MacGatewayError ? (e as MacGatewayError).kind : '';

const friendlyGatewayError = (e: Error | MacGatewayError): string => {
  if (e instanceof MacGatewayError) {
    if (e.kind === 'unauthorized') return '连接授权已失效，请重新配对。';
    if (e.kind === 'certificate') return '安全指纹校验未通过，请重新扫码连接。';
    if (e.kind === 'unreachable') return '暂时无法连接到目标设备，请检查网络后重试。';
    return '操作未能完成，请稍后重试。';
  }
  return '操作未能完成，请稍后重试。';
};

const friendlyRenameError = (e: Error | MacGatewayError): string => {
  if (e instanceof MacGatewayError) {
    if (e.kind === 'unauthorized' || e.statusCode === 401) return '连接授权已失效，请重新配对。';
    if (e.kind === 'certificate') return '安全指纹校验未通过，请重新扫码连接。';
    if (e.kind === 'unreachable') return '暂时无法连接到云端，请检查网络后重试。';
    if (e.statusCode === 404) return '当前云端版本暂不支持重命名设备，请更新云端后再试。';
    if (e.statusCode === 400) return '设备名称不合法，请输入 1 至 64 个字符。';
    return '重命名失败，请稍后重试。';
  }
  return '重命名失败，请稍后重试。';
};

const formatBytes = (bytes: number): string => `${(bytes / 1e9).toFixed(1)} GB`;

const formatCompactSize = (bytes: number): string => {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};

const levelLabel = (level: string): string => {
  if (level === 'normal' || level === 'nominal') return '正常';
  if (level === 'warning' || level === 'fair') return '偏高';
  if (level === 'serious') return '过高';
  return '正常';
};
