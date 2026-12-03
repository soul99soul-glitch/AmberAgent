// SettingMacGatewayPage — Amber 多终端（独立 Mac 槽位 + 云端槽位、本机能力授权、Amber Drop 跨端接力）
//
// 严格遵循 ArkTS V1 + strict mode 铁律：
// - 全量 @StorageProp('themeEpoch') + ForEach([this.themeEpoch]) 主题纪元重挂载；
// - CardGroup 内全部经 @Builder 方法构造，禁止裸 lambda 直接 new 组件；
// - 所有文案去工程化、人话表达。

import { scanBarcode, scanCore } from '@kit.ScanKit';
import { pasteboard, BusinessError } from '@kit.BasicServicesKit';
import { common } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { fileIo, picker } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { image } from '@kit.ImageKit';
import { FONT_SANS } from '../design/fonts.ets';
import { ACCENT, accentSoftBg, BG, INK, INK2, INK3, ERROR, LABEL, LINE, META, SURFACE2, TEXT_STYLES } from '../design/tokens.ets';
import { CenteredTitleBar, PlainSection, CardGroup, FooterNote, NavRow, ToggleRow, BtnFill, BtnGhost, PageSpacer } from '../components/PageTemplate.ets';
import { getChatKvStore } from '../di/AppContainer.ets';
import type {
  CloudConfigViewDto, CloudConfigViewModelDto, CloudConfigCredentialsPatch,
  ProviderSetting, ProviderSettingOpenAIVariant, ProviderSettingClaude,
  ProactiveRestraintDraft, ProactiveRestraintSnapshot, ProactiveSummaryDto,
  DeviceToolConsentState, DeviceCapabilitiesSnapshot,
  AmberRelayCreateRequest, AmberRelayItemMeta, AmberRelayItemDetail, AmberRelayListResponse,
  RemoteGatewaySlot, ActiveDialogueHost, DualSlotGatewayConfig,
  PendingApprovalItem, ApprovalResolveDecision, ConversationHandoffItem,
} from '@amber/chat-domain';
import {
  loadProviders, newId, normalizedCloudModelBaseUrl,
  mapLocalProviderTypeToCloudKind,
  HEARTBEAT_INTERVAL_PRESETS, HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES,
  buildProactiveRestraintPatch, formatHeartbeatIntervalLabel, validateHeartbeatIntervalInput,
  defaultDeviceToolConsent, validateRelayCreateRequest, sameGatewaySlotPairing, AMBER_RELAY_MAX_BYTES,
  canApprovePendingRemotely, pendingApprovalSourceLabel,
} from '@amber/chat-domain';
import {
  APP_STORAGE_UNIFIED_SYNC_SUMMARY,
  fetchDualSlotPendingApprovals,
  resolveCrossDeviceApproval,
  loadDeviceContextReportEnabled,
  setDeviceContextReportEnabled,
  reportHarmonyDeviceContext,
  syncAllCrossDeviceState,
  fetchLatestIncomingHandoff,
  dismissIncomingHandoff,
  requestAndroidRemoteScreenPeek,
  type UnifiedSyncRunResult,
  type RemoteScreenPeekResult,
} from '../platform_impl/CrossDeviceWave2Runtime.ets';
import {
  MacGatewayClient, MacGatewayError, describeMacGatewayError, parsePairingLink,
  loadDualSlotGateways, pairGatewayForSlot, forgetGatewaySlot, setActiveDialogueHost,
  uploadMacGatewayPushToken, applyCloudConfigurationWithJwe, resetCloudImportKeyTrust,
  type MacGatewayConnection, type MacGatewayPairingPayload, type MacGatewayStatus,
  type MacGatewaySession, type MacGatewayHealth,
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

interface LocalCloudImportOption {
  id: string;
  label: string;
  providerKind: 'openai' | 'claude';
  modelId: string;
  baseUrl: string;
  apiKey: string;
}

const REFRESH_INTERVAL_MS: number = 12000;
const VISIBLE_TASK_LIMIT: number = 20;
const SCAN_CANCELED: number = 1000500002;
const NOTIFICATIONS_OFF: string = '未允许通知，无法接收提醒。请在系统设置中允许 Amber 通知后再试';

@Entry
@Component
struct SettingMacGatewayPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') @Watch('syncWave2Visibility') private appBackgrounded: boolean = false;
  @State loaded: boolean = false;
  @State activeHost: ActiveDialogueHost = 'local';
  @State macConnection: MacGatewayConnection | null = null;
  @State cloudConnection: MacGatewayConnection | null = null;
  @State macStatus: MacGatewayStatus | null = null;
  @State cloudStatus: MacGatewayStatus | null = null;
  @State macReachable: number = 0; // 0 连接中 · 1 在线 · -1 无法连接
  @State cloudReachable: number = 0;
  @State pending: MacGatewayPairingPayload | null = null;
  @State pendingSlot: RemoteGatewaySlot = 'mac';
  @State busy: boolean = false;

  // DeviceToolMailbox（挂载云端槽位）
  @State mailboxConsent: DeviceToolConsentState = defaultDeviceToolConsent();
  @State onlineDevices: DeviceCapabilitiesSnapshot[] = [];
  @State onlineDevicesLoading: boolean = false;

  // Amber Drop 跨端接力
  @State dropItems: AmberRelayItemMeta[] = [];
  @State dropLoading: boolean = false;
  @State dropSending: boolean = false;

  // Wave 2：跨端待批、活上下文、统一同步、远程看屏与对话接力
  @StorageProp(APP_STORAGE_UNIFIED_SYNC_SUMMARY) unifiedSyncSummaryStore: string = '';
  @State pendingApprovals: PendingApprovalItem[] = [];
  @State approvalsLoading: boolean = false;
  @State resolvingApprovalId: string = '';
  @State approvalAnswerId: string = '';
  @State approvalAnswerDraft: string = '';
  @State deviceContextEnabled: boolean = true;
  @State deviceContextSaving: boolean = false;
  @State unifiedSyncing: boolean = false;
  @State unifiedSyncText: string = '同步待办、记忆、规则与人设';
  @State peekLoading: boolean = false;
  @State peekImage: image.PixelMap | undefined = undefined;
  @State peekCaption: string = '';
  @State incomingHandoff: ConversationHandoffItem | null = null;

  // 云端模型配置与主动心跳（优先挂载云端槽位，若仅配 Mac 则回退 Mac 槽位）
  @State cloudConfig: CloudConfigViewDto | null = null;
  @State cloudConfigUnsupported: boolean = false;
  @State cloudConfigLoading: boolean = false;
  @State cloudImporting: boolean = false;
  @State private cloudModelDraft: string = '';
  @State importKeyChanged: boolean = false;
  @State localImportOptions: LocalCloudImportOption[] = [];
  @State proactiveSummary: ProactiveSummaryDto | null = null;
  @State proactiveUnsupported: boolean = false;
  @State proactiveLoading: boolean = false;
  @State proactiveSaving: boolean = false;
  @State private customHeartbeatMinutesDraft: string = '';
  @State private maxDigsDraft: string = '';
  @State private maxTokensDraft: string = '';
  @State private maxDeliveriesDraft: string = '';
  @State private proactiveAdvancedExpanded: boolean = false;

  @State notice: string = '';
  @State noticeIsError: boolean = false;
  private timer: number = -1;
  private pageVisible: boolean = false;
  private refreshingSlots: Set<RemoteGatewaySlot> = new Set<RemoteGatewaySlot>();
  private mailboxConsentRevision: number = 0;
  private disposed: boolean = false;
  private peekEpoch: number = 0;
  private handoffsLoading: boolean = false;

  aboutToAppear(): void {
    this.disposed = false;
    this.pageVisible = true;
    const kv = getChatKvStore();
    Promise.all([loadDualSlotGateways(kv), loadDeviceToolConsent(kv), loadDeviceContextReportEnabled(kv)])
      .then((res: [DualSlotGatewayConfig, DeviceToolConsentState, boolean]): void => {
        const cfg: DualSlotGatewayConfig = res[0];
        if (this.disposed) return;
        this.applyGatewayConfig(cfg);
        this.mailboxConsent = res[1];
        this.deviceContextEnabled = res[2];
        if (this.unifiedSyncSummaryStore.trim().length > 0) {
          this.unifiedSyncText = this.unifiedSyncSummaryStore;
        }
        this.loaded = true;
        this.startPolling();
        this.loadLocalImportOptions();
        if (this.configOwnerConnection() !== null) {
          this.refreshCloudConfig();
          this.refreshProactiveSummary();
          this.refreshDropInbox();
          this.refreshPendingApprovals();
          this.refreshIncomingHandoff();
        }
        if (this.cloudConnection !== null) {
          this.refreshOnlineDevices();
        }
      }).catch((): void => { this.loaded = true; });
  }

  onPageShow(): void {
    this.pageVisible = true;
    loadDualSlotGateways(getChatKvStore()).then((cfg: DualSlotGatewayConfig): void => {
      if (this.disposed) return;
      this.applyGatewayConfig(cfg);
      this.startPolling();
      this.refreshOnlineDevices();
    }).catch((): void => {});
    this.startPolling();
  }

  onPageHide(): void {
    this.pageVisible = false;
    this.syncWave2Visibility();
  }

  aboutToDisappear(): void {
    this.pageVisible = false;
    this.disposed = true;
    this.syncWave2Visibility();
  }

  private syncWave2Visibility(): void {
    if (!this.pageVisible || this.appBackgrounded || this.disposed) {
      this.stopPolling();
      this.clearScreenPeek();
    } else {
      this.startPolling();
    }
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
      this.cloudConnection = cfg.cloud;
      this.cloudStatus = null;
      this.cloudReachable = 0;
      this.onlineDevices = [];
    }
    this.activeHost = cfg.activeHost;
    if (previousOwner !== this.configOwnerConnection()) {
      this.cloudConfig = null;
      this.cloudModelDraft = '';
      this.cloudConfigLoading = false;
      this.cloudConfigUnsupported = false;
      this.cloudImporting = false;
      this.importKeyChanged = false;
      this.proactiveSummary = null;
      this.proactiveLoading = false;
      this.proactiveSaving = false;
      this.proactiveUnsupported = false;
      this.dropItems = [];
      this.dropLoading = false;
      this.refreshCloudConfig();
      this.refreshProactiveSummary();
      this.refreshDropInbox();
    }
  }

  private startPolling(): void {
    if (this.disposed || !this.pageVisible || this.appBackgrounded || !this.hasAnyPaired() || this.timer >= 0) return;
    this.refreshAllSlots();
    this.timer = setInterval((): void => { this.refreshAllSlots(); }, REFRESH_INTERVAL_MS);
  }

  private stopPolling(): void {
    if (this.timer >= 0) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  private showNotice(text: string, isError: boolean): void {
    this.notice = text;
    this.noticeIsError = isError;
  }

  private refreshAllSlots(): void {
    if (this.macConnection !== null) this.refreshSlot('mac').catch((): void => {});
    if (this.cloudConnection !== null) this.refreshSlot('cloud').catch((): void => {});
    this.refreshPendingApprovals();
    this.refreshIncomingHandoff();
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
        this.showNotice(`${slot === 'cloud' ? '云端终端' : 'Mac 终端'}连接正常`, false);
      }
    } catch (e) {
      if (this.connectionForSlot(slot) !== c || this.disposed) return;
      const err: Error = e as Error;
      if (await this.forgetSlotIfRevoked(slot, c, err)) return;
      if (slot === 'cloud') this.cloudReachable = -1;
      else this.macReachable = -1;
      if (showSuccessNotice || errorKind(err) === 'certificate') {
        this.showNotice(describeMacGatewayError(err), true);
      }
    } finally {
      this.refreshingSlots.delete(slot);
    }
  }

  private async forgetSlotIfRevoked(slot: RemoteGatewaySlot, source: MacGatewayConnection, err: Error): Promise<boolean> {
    if (errorKind(err) !== 'unauthorized') return false;
    await this.clearLocalSlot(slot, source);
    this.showNotice(describeMacGatewayError(err), true);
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
    }
    if (!this.hasAnyPaired()) this.stopPolling();
  }

  private selectDefaultHost(host: ActiveDialogueHost): void {
    if (host === 'mac' && this.macConnection === null) {
      this.showNotice('请先配对 Mac 终端', true);
      return;
    }
    if (host === 'cloud' && this.cloudConnection === null) {
      this.showNotice('请先配对云端终端', true);
      return;
    }
    setActiveDialogueHost(host, getChatKvStore()).then((effective: ActiveDialogueHost): void => {
      this.activeHost = effective;
      const label: string = effective === 'cloud' ? '云端' : (effective === 'mac' ? 'Mac' : '本机');
      this.showNotice(`默认对话位置已切为「${label}」`, false);
    }).catch((e: Error): void => {
      this.showNotice(describeMacGatewayError(e), true);
    });
  }

  // ── 配对与解绑（双槽位互不覆盖） ──

  private receiveLink(text: string, targetSlot: RemoteGatewaySlot): void {
    this.pendingSlot = targetSlot;
    this.pending = parsePairingLink(text);
    if (this.pending === null) {
      this.showNotice('配对链接无效，请重新生成配对二维码或链接', true);
    } else {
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
          if (err.code !== SCAN_CANCELED) this.showNotice(`扫码失败：${err.message}`, true);
        });
    } catch (e) {
      this.showNotice(`扫码失败：${(e as BusinessError).message}`, true);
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
    const slot: RemoteGatewaySlot = this.pendingSlot;
    if (p === null || this.busy) return;
    this.busy = true;
    try {
      const c: MacGatewayConnection = await pairGatewayForSlot(p, getChatKvStore(), slot);
      this.pending = null;
      this.applyGatewayConfig(await loadDualSlotGateways(getChatKvStore()));
      this.showNotice(`${slot === 'cloud' ? '云端终端' : 'Mac 终端'}配对成功`, false);
      if (this.configOwnerConnection() !== null && sameGatewaySlotPairing(this.configOwnerConnection(), c)) {
        syncAgentSoulFromCloud(c, 'pair');
      }
      if (await this.notificationsAllowed()) {
        uploadMacGatewayPushToken(c).catch((): void => {});
      }
      this.startPolling();
      this.refreshSlot(slot).catch((): void => {});
      this.refreshCloudConfig();
      this.refreshProactiveSummary();
      this.refreshDropInbox();
      if (slot === 'cloud') {
        getDeviceToolMailboxRuntime().refreshAndSync().catch((): void => {});
        this.refreshOnlineDevices();
      }
    } catch (e) {
      this.showNotice(describeMacGatewayError(e as Error), true);
    } finally {
      this.busy = false;
    }
  }

  private confirmUnpairSlot(slot: RemoteGatewaySlot): void {
    const label: string = slot === 'cloud' ? '云端终端' : 'Mac 终端';
    AlertDialog.show({
      title: `解绑${label}？`,
      message: `解绑后将断开与${label}的连接，不会影响另一个已配对的终端。`,
      primaryButton: { value: '保留', action: (): void => {} },
      secondaryButton: {
        value: '解绑',
        fontColor: ERROR,
        action: (): void => { this.unpairSlot(slot); },
      },
    });
  }

  private async unpairSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    let reached: boolean = true;
    try {
      await MacGatewayClient.of(c).unpair();
    } catch (e) {
      reached = errorKind(e as Error) === 'unauthorized';
    }
    try {
      await this.clearLocalSlot(slot, c);
      const label: string = slot === 'cloud' ? '云端终端' : 'Mac 终端';
      this.showNotice(reached ? `已解绑${label}` : `已在本机解绑${label}（对方当前离线）`, false);
    } catch (e) {
      this.showNotice(describeMacGatewayError(e as Error), true);
    } finally {
      this.busy = false;
    }
  }

  private async notificationsAllowed(): Promise<boolean> {
    try {
      await notificationManager.requestEnableNotification(this.getUIContext().getHostContext() as common.UIAbilityContext);
      return true;
    } catch (_e) {
      return false;
    }
  }

  private async enablePushForSlot(slot: RemoteGatewaySlot): Promise<void> {
    const c: MacGatewayConnection | null = this.connectionForSlot(slot);
    if (c === null || this.busy) return;
    this.busy = true;
    try {
      if (!(await this.notificationsAllowed())) {
        this.showNotice(NOTIFICATIONS_OFF, true);
        return;
      }
      await uploadMacGatewayPushToken(c);
      await this.refreshSlot(slot);
      this.showNotice('推送通知已开启', false);
    } catch (e) {
      const err: Error = e as Error;
      if (!(await this.forgetSlotIfRevoked(slot, c, err))) {
        this.showNotice(describeMacGatewayError(err), true);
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
        this.showNotice(describeMacGatewayError(err), true);
      }
    } finally {
      this.busy = false;
    }
  }

  // ── DeviceToolMailbox 授权与在线设备 ──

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
      this.showNotice('已更新本机能力授权', false);
    }).catch(async (e: Error): Promise<void> => {
      const saved: DeviceToolConsentState = await loadDeviceToolConsent(getChatKvStore());
      if (this.disposed || revision !== this.mailboxConsentRevision) return;
      this.mailboxConsent = saved;
      this.showNotice(`授权同步失败：${e.message}`, true);
    });
  }

  private async refreshOnlineDevices(): Promise<void> {
    const conn: MacGatewayConnection | null = this.cloudConnection;
    if (conn === null || this.onlineDevicesLoading) return;
    this.onlineDevicesLoading = true;
    try {
      const list: DeviceCapabilitiesSnapshot[] = await MacGatewayClient.of(conn).getDeviceCapabilities();
      if (!this.disposed && this.cloudConnection === conn) this.onlineDevices = list;
    } catch (e) {
      if (!this.disposed && this.cloudConnection === conn) {
        this.onlineDevices = [];
        await this.forgetSlotIfRevoked('cloud', conn, e as Error);
      }
    } finally {
      if (!this.disposed) this.onlineDevicesLoading = false;
    }
  }

  // ── Amber Drop 跨端接力 ──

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
        this.dropItems = [];
        await this.forgetSlotIfRevoked(conn.slot ?? 'mac', conn, e as Error);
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
      this.showNotice('当前剪贴板里没有可发送的文字', true);
      return;
    }
    this.dropSending = true;
    try {
      await sendClipboardViaAmberDrop(text, undefined, undefined, getChatKvStore());
      this.showNotice('剪贴板内容已发出，其他终端可直接接收', false);
      await this.refreshDropInbox();
    } catch (e) {
      this.showNotice(describeMacGatewayError(e as Error), true);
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
      const picker: photoAccessHelper.PhotoViewPicker = new photoAccessHelper.PhotoViewPicker();
      const result: photoAccessHelper.PhotoSelectResult = await picker.select(options);
      if (result.photoUris.length === 0) return;
      const dataUrl: string = await compressImageAsDataUrl(result.photoUris[0], false);
      await sendImageDataUrlViaAmberDrop(dataUrl, 'amber-drop.jpg', undefined, getChatKvStore());
      this.showNotice('图片已通过 Amber Drop 发出', false);
      await this.refreshDropInbox();
    } catch (e) {
      this.showNotice(`发送图片失败：${(e as Error).message}`, true);
    } finally {
      this.dropSending = false;
    }
  }

  private async sendPickedFileDrop(): Promise<void> {
    const conn: MacGatewayConnection | null = this.configOwnerConnection();
    if (conn === null || this.dropSending) return;
    this.dropSending = true;
    try {
      const documentPicker = new picker.DocumentViewPicker(this.getUIContext().getHostContext() as common.UIAbilityContext);
      const options: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      options.maxSelectNumber = 1;
      const uris: string[] = await documentPicker.select(options);
      if (uris.length === 0 || this.disposed || this.configOwnerConnection() !== conn) return;
      const uri: string = uris[0];
      const filename: string = uri.substring(uri.lastIndexOf('/') + 1) || 'attachment';
      const bytes: Uint8Array = readUriBytes(uri);
      if (bytes.byteLength > AMBER_RELAY_MAX_BYTES) throw new Error('文件超过 8 MB 上限');
      const request: AmberRelayCreateRequest = {
        kind: 'file',
        filename,
        mimeType: mimeByName(filename),
        dataBase64: new util.Base64Helper().encodeToStringSync(bytes),
      };
      await MacGatewayClient.of(conn).createRelayItem(request);
      this.showNotice('文件已通过 Amber Drop 发出', false);
    } catch (e) {
      await this.reportOperationError(conn, e as Error);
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
      const invalid: string | null = validateRelayCreateRequest({
        kind: detail.kind, mimeType: detail.mimeType, dataBase64: detail.dataBase64, text: detail.text,
      });
      if (invalid !== null) throw new Error(invalid);
      const rawName: string = (detail.filename ?? '').replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g, '_').trim();
      const filename: string = rawName.length > 0 && rawName !== '.' && rawName !== '..' ? rawName : 'amber-drop';
      const documentPicker = new picker.DocumentViewPicker(this.getUIContext().getHostContext() as common.UIAbilityContext);
      const uris: string[] = await documentPicker.save({ newFileNames: [filename] });
      if (uris.length === 0 || uris[0].length === 0 || this.disposed || this.configOwnerConnection() !== conn) return;
      const bytes: Uint8Array = detail.dataBase64 !== undefined
        ? new util.Base64Helper().decodeSync(detail.dataBase64.trim())
        : util.TextEncoder.create('utf-8').encodeInto(detail.text ?? '');
      const file: fileIo.File = fileIo.openSync(uris[0],
        fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.TRUNC);
      try {
        if (fileIo.writeSync(file.fd, bytes.slice().buffer as ArrayBuffer) !== bytes.byteLength) {
          throw new Error('文件写入不完整');
        }
      } finally {
        fileIo.closeSync(file.fd);
      }
      this.showNotice(`已保存「${filename}」`, false);
    } catch (e) {
      await this.reportOperationError(conn, e as Error);
    }
  }

  private async removeDropItem(item: AmberRelayItemMeta): Promise<void> {
    const conn: MacGatewayConnection | null = this.configOwnerConnection();
    if (conn === null) return;
    try {
      const result = await MacGatewayClient.of(conn).deleteRelayItem(item.id);
      if (this.disposed || this.configOwnerConnection() !== conn) return;
      if (!result.deleted) throw new Error('接力内容删除失败，请刷新后重试');
      this.dropItems = this.dropItems.filter((x: AmberRelayItemMeta): boolean => x.id !== item.id);
      this.showNotice('已删除该条跨端接力内容', false);
    } catch (e) {
      await this.reportOperationError(conn, e as Error);
    }
  }

  private async reportOperationError(conn: MacGatewayConnection, error: Error): Promise<void> {
    if (this.disposed || this.connectionForSlot(conn.slot ?? 'mac') !== conn) return;
    if (!(await this.forgetSlotIfRevoked(conn.slot ?? 'mac', conn, error))) {
      this.showNotice(describeMacGatewayError(error), true);
    }
  }

  // ── Wave 2：跨端待批、活上下文开关、统一同步、远程看屏与接力 ──

  private async refreshPendingApprovals(): Promise<void> {
    if (!this.hasAnyPaired() || this.approvalsLoading || !this.pageVisible || this.appBackgrounded) return;
    this.approvalsLoading = true;
    try {
      const items: PendingApprovalItem[] = await fetchDualSlotPendingApprovals(getChatKvStore());
      if (!this.disposed && this.pageVisible && !this.appBackgrounded) this.pendingApprovals = items;
    } catch (_e) {
      if (!this.disposed) this.pendingApprovals = [];
    } finally {
      if (!this.disposed) this.approvalsLoading = false;
    }
  }

  private async resolveApprovalFromSettings(
    item: PendingApprovalItem,
    decision: ApprovalResolveDecision,
    answer?: string,
  ): Promise<void> {
    if (this.resolvingApprovalId.length > 0) return;
    this.resolvingApprovalId = item.id;
    try {
      const res = await resolveCrossDeviceApproval(item, decision, answer, undefined, getChatKvStore());
      if (this.disposed) return;
      this.pendingApprovals = this.pendingApprovals.filter((x: PendingApprovalItem): boolean => x.id !== item.id);
      if (this.approvalAnswerId === item.id) {
        this.approvalAnswerId = '';
        this.approvalAnswerDraft = '';
      }
      const label: string = res.status === 'already_resolved'
        ? '这条审批已结束'
        : (decision === 'approve' ? '已批准该跨端操作' : (decision === 'deny' ? '已拒绝该跨端操作' : '已提交回复'));
      this.showNotice(label, false);
    } catch (e) {
      if (!this.disposed) this.showNotice((e as Error).message || '审批提交失败', true);
    } finally {
      if (!this.disposed) this.resolvingApprovalId = '';
    }
  }

  private toggleDeviceContextReporting(): void {
    if (this.deviceContextSaving) return;
    this.deviceContextSaving = true;
    const next: boolean = !this.deviceContextEnabled;
    this.deviceContextEnabled = next;
    setDeviceContextReportEnabled(next, getChatKvStore()).then((): void => {
      if (this.disposed) return;
      this.showNotice(next ? '已开启本机活跃状态同步' : '已关闭本机活跃状态同步', false);
      if (next && !this.appBackgrounded) {
        reportHarmonyDeviceContext('active', undefined, true, getChatKvStore()).catch((): void => {});
      }
    }).catch((e: Error): void => {
      if (!this.disposed) {
        this.deviceContextEnabled = !next;
        this.showNotice(`设置保存失败：${e.message}`, true);
      }
    }).finally((): void => { this.deviceContextSaving = false; });
  }

  private async triggerUnifiedSyncNow(): Promise<void> {
    if (this.unifiedSyncing || !this.hasAnyPaired()) return;
    this.unifiedSyncing = true;
    try {
      const res: UnifiedSyncRunResult = await syncAllCrossDeviceState(getChatKvStore());
      if (this.disposed) return;
      this.unifiedSyncText = res.summaryText;
      this.showNotice(res.summaryText, false);
    } catch (e) {
      if (!this.disposed) this.showNotice(`同步失败：${(e as Error).message}`, true);
    } finally {
      if (!this.disposed) this.unifiedSyncing = false;
    }
  }

  private async refreshIncomingHandoff(): Promise<void> {
    if (!this.hasAnyPaired() || this.handoffsLoading || !this.pageVisible || this.appBackgrounded) return;
    this.handoffsLoading = true;
    try {
      const item: ConversationHandoffItem | null = await fetchLatestIncomingHandoff(getChatKvStore());
      if (!this.disposed && this.pageVisible && !this.appBackgrounded) this.incomingHandoff = item;
    } catch (_e) {
      if (!this.disposed) this.incomingHandoff = null;
    } finally {
      this.handoffsLoading = false;
    }
  }

  private async clearIncomingHandoff(item: ConversationHandoffItem): Promise<void> {
    this.incomingHandoff = null;
    await dismissIncomingHandoff(item, getChatKvStore()).catch((): void => {});
    if (!this.disposed) this.showNotice('已忽略该条对话接力', false);
  }

  private async triggerRemoteScreenPeek(): Promise<void> {
    if (this.peekLoading || this.appBackgrounded || !this.pageVisible) return;
    this.clearScreenPeek();
    const epoch: number = this.peekEpoch;
    this.peekLoading = true;
    try {
      const res: RemoteScreenPeekResult = await requestAndroidRemoteScreenPeek(getChatKvStore());
      if (this.disposed || this.peekEpoch !== epoch) {
        await res.pixelMap?.release().catch((): void => {});
        return;
      }
      if (res.status === 'ok' && res.pixelMap !== undefined) {
        this.peekImage = res.pixelMap;
        this.peekCaption = res.message;
        this.showNotice(res.message, false);
      } else {
        this.showNotice(res.message, res.status === 'error');
      }
    } catch (e) {
      if (!this.disposed && this.peekEpoch === epoch) this.showNotice(`远程看屏失败：${(e as Error).message}`, true);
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

  // ── 既有云端模型导入 / 主动心跳 / Mac 任务监控 ──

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

  private syncProactiveDraftsFromRestraint(restraint: ProactiveRestraintSnapshot): void {
    this.customHeartbeatMinutesDraft = restraint.heartbeatIntervalMinutes > 0
      ? `${restraint.heartbeatIntervalMinutes}`
      : '';
    this.maxDigsDraft = `${restraint.heartbeatMaxDigsPerDay}`;
    this.maxTokensDraft = `${restraint.heartbeatMaxTokensPerDay}`;
    this.maxDeliveriesDraft = `${restraint.heartbeatMaxDeliveriesPerDay}`;
  }

  private async refreshProactiveSummary(): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    if (c === null || this.proactiveLoading || this.proactiveSaving) return;
    this.proactiveLoading = true;
    try {
      const summary: ProactiveSummaryDto | null = await MacGatewayClient.of(c).getProactiveSummary();
      if (this.configOwnerConnection() !== c || this.disposed) return;
      if (summary === null) {
        this.proactiveSummary = null;
        this.proactiveUnsupported = true;
      } else {
        this.proactiveSummary = summary;
        this.proactiveUnsupported = false;
        this.syncProactiveDraftsFromRestraint(summary.restraint);
      }
    } catch (e) {
      if (this.configOwnerConnection() !== c || this.disposed) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.statusCode === 404) {
        this.proactiveSummary = null;
        this.proactiveUnsupported = true;
      } else {
        await this.reportOperationError(c, err);
      }
    } finally {
      if (!this.disposed && this.configOwnerConnection() === c) this.proactiveLoading = false;
    }
  }

  private async applyProactiveRestraintDraft(draft: ProactiveRestraintDraft, successMessage: string): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    const summary: ProactiveSummaryDto | null = this.proactiveSummary;
    if (c === null || summary === null || this.proactiveLoading || this.proactiveSaving) return;
    const built = buildProactiveRestraintPatch(summary.restraint, draft);
    if (!built.ok) {
      this.showNotice(built.error ?? '巡检设置参数无效', true);
      return;
    }
    if (built.changedKeys.length === 0) {
      this.showNotice('当前配置未变化', false);
      return;
    }
    this.proactiveSaving = true;
    try {
      const updated: ProactiveRestraintSnapshot = await MacGatewayClient.of(c).patchProactiveRestraint(built.patch);
      if (this.disposed || this.configOwnerConnection() !== c) return;
      this.proactiveSummary = {
        restraint: updated,
        monitorsCount: summary.monitorsCount,
        webhooksCount: summary.webhooksCount,
        wakeupsCount: summary.wakeupsCount,
        recentRunsCount: summary.recentRunsCount,
      };
      this.syncProactiveDraftsFromRestraint(updated);
      this.showNotice(successMessage, false);
    } catch (e) {
      await this.reportOperationError(c, e as Error);
    } finally {
      if (!this.disposed && this.configOwnerConnection() === c) this.proactiveSaving = false;
    }
  }

  private selectHeartbeatPreset(minutes: number): void {
    const label: string = minutes === 0 ? '已关闭定时巡检' : `巡检间隔已设为 ${formatHeartbeatIntervalLabel(minutes)}`;
    this.applyProactiveRestraintDraft({ heartbeatIntervalMinutes: minutes }, label).catch((): void => {});
  }

  private saveCustomHeartbeatInterval(): void {
    const check = validateHeartbeatIntervalInput(this.customHeartbeatMinutesDraft);
    if (!check.ok || check.value === undefined) {
      this.showNotice(check.error ?? '间隔须为 0 或 15–1440 的整数', true);
      return;
    }
    const label: string = check.value === 0 ? '已关闭定时巡检' : `巡检间隔已设为 ${check.value} 分钟`;
    this.applyProactiveRestraintDraft({ heartbeatIntervalMinutes: check.value }, label).catch((): void => {});
  }

  private saveHeartbeatDailyCaps(): void {
    const digsTrimmed: string = this.maxDigsDraft.trim();
    const tokensTrimmed: string = this.maxTokensDraft.trim();
    const delivTrimmed: string = this.maxDeliveriesDraft.trim();
    const intRegex: RegExp = /^\d+$/;
    if (!intRegex.test(digsTrimmed) || !intRegex.test(tokensTrimmed) || !intRegex.test(delivTrimmed)) {
      this.showNotice('每日上限必须为非负整数', true);
      return;
    }
    const draft: ProactiveRestraintDraft = {
      heartbeatMaxDigsPerDay: Number.parseInt(digsTrimmed, 10),
      heartbeatMaxTokensPerDay: Number.parseInt(tokensTrimmed, 10),
      heartbeatMaxDeliveriesPerDay: Number.parseInt(delivTrimmed, 10),
    };
    this.applyProactiveRestraintDraft(draft, '已更新每日配额上限').catch((): void => {});
  }

  private toggleQuietHours(): void {
    const current: ProactiveRestraintSnapshot | undefined = this.proactiveSummary?.restraint;
    if (current === undefined) return;
    const next: boolean = !current.quietHoursEnabled;
    this.applyProactiveRestraintDraft(
      { quietHoursEnabled: next },
      next ? `已开启静默时段（${current.quietHoursStart}–${current.quietHoursEnd}）` : '已关闭静默时段',
    ).catch((): void => {});
  }

  private toggleAutoReactions(): void {
    const current: ProactiveRestraintSnapshot | undefined = this.proactiveSummary?.restraint;
    if (current === undefined) return;
    const next: boolean = !current.autoReactionsEnabled;
    this.applyProactiveRestraintDraft(
      { autoReactionsEnabled: next },
      next ? '已开启自动气泡表情' : '已关闭自动气泡表情',
    ).catch((): void => {});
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
      } else {
        await this.reportOperationError(c, err);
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
      this.showNotice(this.cloudConfig === null ? '无法读取云端模型配置，请稍后重试' : '配置已刷新，请再试一次', true);
      return;
    }
    this.cloudImporting = true;
    this.importKeyChanged = false;
    try {
      const receipt = await applyCloudConfigurationWithJwe(
        getChatKvStore(),
        c,
        newId(),
        cfg.revision,
        { model },
        credentials,
        createHarmonyCloudConfigCryptoPort(),
      );
      if (this.disposed || this.configOwnerConnection() !== c) return;
      this.cloudModelDraft = '';
      this.showNotice(
        receipt.replayed ? '该配置已生效' : `${success}，新对话开始生效`,
        false,
      );
      await this.refreshCloudConfig();
    } catch (e) {
      if (this.disposed || this.configOwnerConnection() !== c) return;
      const err: Error = e as Error;
      if (err instanceof MacGatewayError && err.errorCode === 'import_key_changed') {
        this.importKeyChanged = true;
      }
      if (err instanceof MacGatewayError && err.statusCode === 409) {
        await this.refreshCloudConfig();
      }
      await this.reportOperationError(c, err);
    } finally {
      if (!this.disposed && this.configOwnerConnection() === c) this.cloudImporting = false;
    }
  }

  private async resetImportTrust(): Promise<void> {
    const c: MacGatewayConnection | null = this.configOwnerConnection();
    if (c === null) return;
    await resetCloudImportKeyTrust(getChatKvStore(), c.gatewayId);
    this.importKeyChanged = false;
    this.showNotice('已重新信任该终端密钥，请再次同步', false);
  }

  private toggleTask(s: MacGatewaySession): void {
    const c: MacGatewayConnection | null = this.macConnection;
    const status: MacGatewayStatus | null = this.macStatus;
    if (c === null || status === null) return;
    const next: boolean = !s.monitored;
    this.macStatus = this.withMonitored(status, s.key, next);
    MacGatewayClient.of(c).setMonitored(s.key, next).catch(async (e: Error): Promise<void> => {
      if (this.macConnection === c && this.macStatus !== null) this.macStatus = this.withMonitored(this.macStatus, s.key, !next);
      await this.reportOperationError(c, e);
    });
  }

  private withMonitored(status: MacGatewayStatus, key: string, monitored: boolean): MacGatewayStatus {
    const sessions: MacGatewaySession[] = status.sessions.map((s: MacGatewaySession): MacGatewaySession => {
      if (s.key !== key) return s;
      return {
        key: s.key, agent: s.agent, subject: s.subject, origin: s.origin, host: s.host, state: s.state,
        waitReason: s.waitReason, abnormal: s.abnormal, monitored: monitored, updatedAt: s.updatedAt,
      };
    });
    return {
      gateway: status.gateway, device: status.device, serverTime: status.serverTime, health: status.health,
      synaraURL: status.synaraURL, sessions: sessions, memoryRev: status.memoryRev, soulRevision: status.soulRevision,
    };
  }

  // ── 文案辅助 ──

  private reachabilityTextFor(slot: RemoteGatewaySlot): string {
    const reach: number = slot === 'cloud' ? this.cloudReachable : this.macReachable;
    const st: MacGatewayStatus | null = slot === 'cloud' ? this.cloudStatus : this.macStatus;
    if (reach === 0) return '正在检查连接…';
    if (reach < 0) return '暂时无法连接';
    const health: MacGatewayHealth | undefined = st?.health;
    return health === undefined ? '在线' : `在线 · 更新于 ${relativeTime(health.sampledAt)}`;
  }

  private macHealth(): MacGatewayHealth | undefined {
    return this.macStatus?.health;
  }

  private macSessions(): MacGatewaySession[] {
    return this.macStatus === null ? [] : this.macStatus.sessions.slice(0, VISIBLE_TASK_LIMIT);
  }

  private pushRegisteredFor(slot: RemoteGatewaySlot): boolean {
    const st: MacGatewayStatus | null = slot === 'cloud' ? this.cloudStatus : this.macStatus;
    return st !== null && st.device.pushRegistered;
  }

  private taskDetail(s: MacGatewaySession): string {
    const agent: string = s.agent === 'claude' ? 'Claude Code' : (s.agent === 'codex' ? 'Codex' : '任务');
    let state: string = s.abnormal ? '意外中断' : '已停止';
    if (s.state === 'running') state = '运行中';
    else if (s.state === 'waiting') state = s.waitReason === 'permission' ? '等你确认' : '等你回复';
    else if (s.state === 'stalled') state = '可能卡住了';
    else if (s.state === 'completed') state = '已完成';
    const host: string = s.host === undefined ? '' : `${s.host} · `;
    return `${agent} · ${host}${state} · ${relativeTime(s.updatedAt)}`;
  }

  private openSynara(url: string): void {
    const ctx = this.getUIContext().getHostContext() as common.UIAbilityContext;
    ctx.startAbility({ action: 'ohos.want.action.viewData', entities: ['entity.system.browsable'], uri: url })
      .catch((e: Error): void => { this.showNotice(describeMacGatewayError(e), true); });
  }

  // ── 分区 UI ──

  @Builder
  HostChip(host: ActiveDialogueHost, label: string): void {
    Text(label)
      .fontSize(13)
      .fontFamily(FONT_SANS)
      .fontWeight(this.activeHost === host ? FontWeight.Medium : FontWeight.Normal)
      .fontColor(this.activeHost === host ? this.accentColorStore : (host === 'local' || this.connectionForSlot(host) !== null ? INK2 : INK3))
      .padding({ left: 16, right: 16, top: 8, bottom: 8 })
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
  DefaultHostCard(): void {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        this.HostChip('local', '本机')
        this.HostChip('mac', 'Mac')
        this.HostChip('cloud', '云端')
      }
      .width('100%')
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
  }

  @Builder
  DefaultHostSection(): void {
    PlainSection({ label: '默认对话位置' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.DefaultHostCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '主聊天默认由选中的终端回复；在聊天或语音中也可以随时点名切换，不会改写这里的默认项。' })
  }

  @Builder
  ConfirmCard(): void {
    NavRow({
      label: `${this.pendingSlot === 'cloud' ? '云端' : 'Mac'} · ${this.pending?.name ?? ''}`,
      desc: this.pending?.addrs.join(' · ') ?? '',
      showChevron: false,
    })
    NavRow({ label: '安全指纹', desc: this.pending?.fp ?? '', showChevron: false, isLast: true })
  }

  @Builder
  ConfirmSection(): void {
    PlainSection({ label: this.pendingSlot === 'cloud' ? '确认配对云端终端' : '确认配对 Mac 终端' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.ConfirmCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '请核对与配对页面显示的安全指纹一致后继续。' })
    Row() {
      BtnGhost({ label: '取消', onTap: (): void => { this.pending = null; } })
      Blank()
      BtnFill({ label: this.busy ? '配对中…' : '确认配对', onTap: (): void => { this.confirmPairing(); } })
    }
    .width('100%').padding({ left: 16, right: 16, top: 12 })
  }

  @Builder
  MacSlotCard(): void {
    if (this.macConnection === null) {
      NavRow({
        label: '扫码配对 Mac',
        desc: '扫描 Mac 上 Amber 显示的配对二维码',
        iconName: 'hi_camera',
        onRowClick: (): void => { this.scanForSlot('mac'); },
      })
      NavRow({
        label: '粘贴配对链接',
        desc: '从剪贴板读取 Mac 配对链接',
        iconName: 'clipboard',
        isLast: true,
        onRowClick: (): void => { this.pasteForSlot('mac'); },
      })
    } else {
      NavRow({
        label: this.macConnection.name,
        desc: this.reachabilityTextFor('mac'),
        linkText: '测试连通',
        onRowClick: (): void => { this.refreshSlot('mac', true); },
      })
      NavRow({
        label: '任务提醒推送',
        desc: this.macStatus === null ? '—' : (this.pushRegisteredFor('mac') ? '已开启' : '未开启'),
        linkText: this.macStatus === null ? '' : (this.pushRegisteredFor('mac') ? (this.busy ? '发送中…' : '测试') : (this.busy ? '开启中…' : '开启')),
        showChevron: false,
        onRowClick: (): void => {
          if (this.macStatus === null) return;
          if (this.pushRegisteredFor('mac')) this.testPushForSlot('mac');
          else this.enablePushForSlot('mac');
        },
      })
      NavRow({
        label: '解绑 Mac 终端',
        danger: true,
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.confirmUnpairSlot('mac'); },
      })
    }
  }

  @Builder
  MacSlotSection(): void {
    PlainSection({ label: 'Mac 终端' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.MacSlotCard(); } })
      .margin({ left: 16, right: 16 })
    if (this.macConnection !== null && this.macReachable < 0) {
      FooterNote({ text: 'Mac 休眠、合盖或离开网络时暂时无法连接。' })
    }
  }

  @Builder
  CloudSlotCard(): void {
    if (this.cloudConnection === null) {
      NavRow({
        label: '扫码配对云端',
        desc: '扫描云端 Amber 生成的配对二维码',
        iconName: 'hi_camera',
        onRowClick: (): void => { this.scanForSlot('cloud'); },
      })
      NavRow({
        label: '粘贴配对链接',
        desc: '从剪贴板读取云端配对链接',
        iconName: 'clipboard',
        isLast: true,
        onRowClick: (): void => { this.pasteForSlot('cloud'); },
      })
    } else {
      NavRow({
        label: this.cloudConnection.name,
        desc: this.reachabilityTextFor('cloud'),
        linkText: '测试连通',
        onRowClick: (): void => { this.refreshSlot('cloud', true); },
      })
      NavRow({
        label: '云端消息提醒',
        desc: this.cloudStatus === null ? '—' : (this.pushRegisteredFor('cloud') ? '已开启' : '未开启'),
        linkText: this.cloudStatus === null ? '' : (this.pushRegisteredFor('cloud') ? (this.busy ? '发送中…' : '测试') : (this.busy ? '开启中…' : '开启')),
        showChevron: false,
        onRowClick: (): void => {
          if (this.cloudStatus === null) return;
          if (this.pushRegisteredFor('cloud')) this.testPushForSlot('cloud');
          else this.enablePushForSlot('cloud');
        },
      })
      NavRow({
        label: '解绑云端终端',
        danger: true,
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.confirmUnpairSlot('cloud'); },
      })
    }
  }

  @Builder
  CloudSlotSection(): void {
    PlainSection({ label: '云端终端' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.CloudSlotCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: 'Mac 与云端相互独立，可以同时配对，互不覆盖。' })
  }

  @Builder
  MailboxConsentCard(): void {
    ToggleRow({
      label: '设备状态',
      desc: '允许云端查询本机电量、网络类型与前后台状态',
      checked: this.mailboxConsent.deviceStatus,
      onToggle: (): void => { this.toggleMailboxConsent('deviceStatus'); },
    })
    ToggleRow({
      label: '跨端剪贴板',
      desc: '允许云端在应用前台时读取或写入本机剪贴板',
      checked: this.mailboxConsent.clipboard,
      onToggle: (): void => { this.toggleMailboxConsent('clipboard'); },
    })
    ToggleRow({
      label: 'Amber 图片',
      desc: '允许云端查询和读取 Amber 中已保存的图片',
      checked: this.mailboxConsent.mediaBridge,
      isLast: this.onlineDevices.length === 0,
      onToggle: (): void => { this.toggleMailboxConsent('mediaBridge'); },
    })
    if (this.onlineDevices.length > 0) {
      ForEach(this.onlineDevices, (dev: DeviceCapabilitiesSnapshot, idx: number): void => {
        NavRow({
          label: `${dev.deviceName} (${dev.platform})`,
          valueText: dev.online === false ? '离线' : '在线',
          desc: dev.tools.length > 0 ? `已开放 ${dev.tools.length} 项能力` : '未开放远程能力',
          showChevron: false,
          isLast: idx === this.onlineDevices.length - 1,
        })
      }, (dev: DeviceCapabilitiesSnapshot): string => `${dev.deviceId}-${dev.tools.join(',')}-${dev.online}`)
    }
  }

  @Builder
  MailboxConsentSection(): void {
    PlainSection({ label: '跨端协作授权' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.MailboxConsentCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '默认全部关闭；仅在开启后且应用位于前台时响应云端请求。' })
  }

  @Builder
  DropItemMenu(item: AmberRelayItemMeta): void {
    Menu() {
      MenuItem({ content: '删除接力内容' })
        .onClick((): void => { this.removeDropItem(item); })
    }
  }

  @Builder
  AmberDropCard(): void {
    NavRow({
      label: this.dropSending ? '发送中…' : '发送本机剪贴板',
      desc: '把当前复制的文字接力到其他已配对终端',
      iconName: 'clipboard',
      onRowClick: (): void => { this.sendLocalClipboardDrop(); },
    })
    NavRow({
      label: this.dropSending ? '发送中…' : '发送图片到其他终端',
      desc: '从相册选择一张图片通过 Amber Drop 发送',
      iconName: 'hi_camera',
      onRowClick: (): void => { this.sendPickedImageDrop(); },
    })
    NavRow({
      label: this.dropSending ? '发送中…' : '发送文件到其他终端',
      desc: '从文件中选取要接力的内容',
      iconName: 'ph_file',
      onRowClick: (): void => { this.sendPickedFileDrop(); },
    })
    NavRow({
      label: '跨端收件箱',
      valueText: this.dropLoading ? '刷新中…' : `${this.dropItems.length} 条`,
      linkText: '刷新',
      showChevron: false,
      isLast: this.dropItems.length === 0,
      onRowClick: (): void => { this.refreshDropInbox(); },
    })
    if (this.dropItems.length > 0) {
      ForEach(this.dropItems.slice(0, 8), (item: AmberRelayItemMeta, idx: number): void => {
        NavRow({
          label: item.textPreview ?? item.filename ?? (item.kind === 'image' ? '收到一张图片' : '跨端内容'),
          desc: `来自 ${item.sourceDeviceName} · ${formatCompactSize(item.byteSize)}`,
          linkText: item.kind === 'clipboard' ? '复制' : '保存',
          showChevron: false,
          isLast: idx === Math.min(this.dropItems.length, 8) - 1,
          onRowClick: (): void => { this.receiveDropItem(item); },
        })
          .bindContextMenu(this.DropItemMenu(item), ResponseType.LongPress)
      }, (item: AmberRelayItemMeta): string => `${item.id}-${item.createdAtMs}`)
    }
  }

  @Builder
  AmberDropSection(): void {
    PlainSection({ label: 'Amber Drop 跨端接力' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.AmberDropCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '单条内容支持最大 8 MB，默认保留 15 分钟后自动清理。' })
  }

  @Builder
  PendingApprovalsCard(): void {
    NavRow({
      label: '待处理的跨端确认',
      valueText: this.approvalsLoading ? '刷新中…' : `${this.pendingApprovals.length} 项`,
      linkText: '刷新',
      showChevron: false,
      isLast: this.pendingApprovals.length === 0,
      onRowClick: (): void => { this.refreshPendingApprovals(); },
    })
    if (this.pendingApprovals.length > 0) {
      ForEach(this.pendingApprovals.slice(0, 6), (item: PendingApprovalItem, idx: number): void => {
        Column({ space: 8 }) {
          Row({ space: 6 }) {
            Text(`${pendingApprovalSourceLabel(item)} · ${item.kind === 'ask_user' ? '等你回答' : item.toolName}`)
              .fontSize(13.5)
              .fontFamily(FONT_SANS)
              .fontWeight(FontWeight.Medium)
              .fontColor(INK)
              .layoutWeight(1)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            if (item.highRisk || item.requiresLocalApproval) {
              Text('高风险')
                .fontSize(11)
                .fontColor(ERROR)
            }
          }
          .width('100%')

          if ((item.question ?? item.detail).length > 0) {
            Text(item.question ?? item.detail)
              .fontSize(12)
              .fontFamily(FONT_SANS)
              .fontColor(INK2)
              .maxLines(3)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
          }

          if (item.kind === 'ask_user') {
            if (item.options !== undefined && item.options.length > 0) {
              Flex({ wrap: FlexWrap.Wrap }) {
                ForEach(item.options, (opt: string): void => {
                  Text(opt)
                    .fontSize(12)
                    .fontColor(this.accentColorStore)
                    .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                    .margin({ right: 6, bottom: 6 })
                    .borderRadius(999)
                    .backgroundColor(SURFACE2)
                    .border({ width: 0.75, color: LINE })
                    .onClick((): void => { this.resolveApprovalFromSettings(item, 'answer', opt); })
                }, (opt: string): string => `${item.id}-set-opt-${opt}`)
              }
              .width('100%')
            } else {
              Row({ space: 8 }) {
                TextInput({ text: this.approvalAnswerId === item.id ? this.approvalAnswerDraft : '', placeholder: '输入简短回复' })
                  .layoutWeight(1)
                  .onChange((val: string): void => {
                    this.approvalAnswerId = item.id;
                    this.approvalAnswerDraft = val;
                  })
                Button(this.resolvingApprovalId === item.id ? '发送中…' : '回复')
                  .enabled(this.resolvingApprovalId.length === 0
                    && this.approvalAnswerId === item.id && this.approvalAnswerDraft.trim().length > 0)
                  .onClick((): void => {
                    if (this.approvalAnswerId !== item.id) return;
                    const ans: string = this.approvalAnswerDraft.trim();
                    if (ans.length === 0) return;
                    this.resolveApprovalFromSettings(item, 'answer', ans);
                  })
              }
              .width('100%')
            }
          } else {
            Row({ space: 10 }) {
              if (canApprovePendingRemotely(item)) {
                BtnFill({
                  label: this.resolvingApprovalId === item.id ? '处理中…' : '批准',
                  onTap: (): void => { this.resolveApprovalFromSettings(item, 'approve'); },
                })
              } else {
                Text('仅限发起设备确认')
                  .fontSize(12)
                  .fontColor(ERROR)
                  .layoutWeight(1)
              }
              BtnGhost({
                label: '拒绝',
                onTap: (): void => { this.resolveApprovalFromSettings(item, 'deny'); },
              })
            }
            .width('100%')
          }
        }
        .width('100%')
        .padding({ left: 14, right: 14, top: 10, bottom: 12 })
        .border({ width: { bottom: idx === Math.min(this.pendingApprovals.length, 6) - 1 ? 0 : 0.5 }, color: LINE })
      }, (item: PendingApprovalItem): string =>
        `${item.id}-${item.createdAtMs}-${item.slot}-${item.riskLevel}-${item.highRisk}-${item.requiresLocalApproval}`)
    }
  }

  @Builder
  PendingApprovalsSection(): void {
    PlainSection({ label: '跨端待批收件箱' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.PendingApprovalsCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '来自云端或 Mac 的普通确认可直接在这里处理；高风险操作仍需回到原设备确认。' })
  }

  @Builder
  UnifiedSyncCard(): void {
    ToggleRow({
      label: '同步本机活跃状态',
      desc: '仅同步前后台、电量与网络类型，帮助 Amber 优先把提醒送到你正在用的设备',
      checked: this.deviceContextEnabled,
      onToggle: (): void => { this.toggleDeviceContextReporting(); },
    })
    NavRow({
      label: '待办、记忆、规则与人设',
      desc: this.unifiedSyncText,
      linkText: this.unifiedSyncing ? '同步中…' : '立即同步',
      showChevron: false,
      isLast: true,
      onRowClick: (): void => { this.triggerUnifiedSyncNow(); },
    })
  }

  @Builder
  UnifiedSyncSection(): void {
    PlainSection({ label: '跨端同步与状态' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.UnifiedSyncCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '活跃状态仅包含设备状态。开启记忆同步后，记忆内容会随设置同步。' })
  }

  @Builder
  RemotePeekAndHandoffCard(): void {
    NavRow({
      label: this.peekLoading ? '正在获取虚拟屏画面…' : '查看 Android 虚拟屏',
      desc: '通过云端请求在线 Android 截取当前虚拟屏画面并预览',
      iconName: 'hi_camera',
      isLast: this.peekImage === undefined && this.incomingHandoff === null,
      onRowClick: (): void => { this.triggerRemoteScreenPeek(); },
    })
    if (this.peekImage !== undefined) {
      Column({ space: 8 }) {
        Image(this.peekImage)
          .width('100%')
          .height(220)
          .objectFit(ImageFit.Contain)
          .borderRadius(12)
          .backgroundColor(SURFACE2)
        Row() {
          Text(this.peekCaption || 'Android 虚拟屏画面')
            .fontSize(12)
            .fontColor(INK3)
            .layoutWeight(1)
          Text('收起预览')
            .fontSize(12)
            .fontColor(this.accentColorStore)
            .onClick((): void => { this.clearScreenPeek(); })
        }
        .width('100%')
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 6, bottom: 12 })
    }
    if (this.incomingHandoff !== null) {
      NavRow({
        label: `待接续：来自 ${this.incomingHandoff.sourceDeviceName}`,
        desc: this.incomingHandoff.summary,
        linkText: '忽略',
        showChevron: false,
        isLast: true,
        onRowClick: (): void => {
          if (this.incomingHandoff !== null) this.clearIncomingHandoff(this.incomingHandoff);
        },
      })
    }
  }

  @Builder
  RemotePeekAndHandoffSection(): void {
    PlainSection({ label: '远程看屏与对话接力' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.RemotePeekAndHandoffCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '在聊天页右上角菜单可随时把当前对话一键接力给其他设备。' })
  }

  @Builder
  ProactiveHeartbeatCard(): void {
    if (this.proactiveUnsupported) {
      NavRow({
        label: '定时巡检与自动表情',
        desc: '当前终端版本暂未开放该选项',
        showChevron: false,
        isLast: true,
      })
    } else if (this.proactiveSummary === null) {
      NavRow({
        label: this.proactiveLoading ? '正在读取巡检设置…' : '点击读取巡检设置',
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.refreshProactiveSummary(); },
      })
    } else {
      NavRow({
        label: '巡检检查间隔',
        valueText: formatHeartbeatIntervalLabel(this.proactiveSummary.restraint.heartbeatIntervalMinutes),
        desc: '推荐 30 分钟；关闭后不再定时主动检查',
        linkText: this.proactiveLoading ? '刷新中…' : '刷新',
        showChevron: false,
        onRowClick: (): void => { this.refreshProactiveSummary(); },
      })
      Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.Start }) {
        ForEach(HEARTBEAT_INTERVAL_PRESETS.slice(), (minutes: number): void => {
          Text(minutes === 0
            ? '关闭'
            : (minutes === HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES ? '30分 · 推荐' : (minutes >= 60 ? `${minutes / 60}小时` : `${minutes}分`)))
            .fontSize(12.5)
            .fontWeight(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes ? FontWeight.Medium : FontWeight.Normal)
            .fontColor(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes ? this.accentColorStore : INK2)
            .padding({ left: 10, right: 10, top: 6, bottom: 6 })
            .margin({ right: 8, bottom: 8 })
            .borderRadius(999)
            .backgroundColor(this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes
              ? accentSoftBg(this.accentColorStore) : SURFACE2)
            .border({
              width: this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes ? 1 : 0.75,
              color: this.proactiveSummary?.restraint.heartbeatIntervalMinutes === minutes ? this.accentColorStore : LINE,
            })
            .onClick((): void => {
              if (!this.proactiveSaving) this.selectHeartbeatPreset(minutes);
            })
        }, (minutes: number): string => `hb-preset-${minutes}-${this.proactiveSummary?.restraint.heartbeatIntervalMinutes}`)
      }
      .width('100%')
      .padding({ left: 14, right: 14, top: 2, bottom: 6 })

      ToggleRow({
        label: '夜间静默时段',
        desc: `${this.proactiveSummary.restraint.quietHoursStart}–${this.proactiveSummary.restraint.quietHoursEnd} 不主动打扰`,
        checked: this.proactiveSummary.restraint.quietHoursEnabled,
        onToggle: (): void => { if (!this.proactiveSaving) this.toggleQuietHours(); },
      })

      if (this.proactiveSummary.restraint.autoReactionsSupportedByServer) {
        ToggleRow({
          label: '自动回应表情',
          desc: '允许 Amber 在合适的对话里轻轻点个表情',
          checked: this.proactiveSummary.restraint.autoReactionsEnabled,
          onToggle: (): void => { if (!this.proactiveSaving) this.toggleAutoReactions(); },
        })
      }

      NavRow({
        label: '更多节制设置',
        valueText: this.proactiveAdvancedExpanded ? '收起' : `每日上限 ${this.proactiveSummary.restraint.heartbeatMaxDeliveriesPerDay} 次`,
        desc: '自定义巡检频率与每日额度',
        showChevron: true,
        isLast: !this.proactiveAdvancedExpanded,
        onRowClick: (): void => {
          this.proactiveAdvancedExpanded = !this.proactiveAdvancedExpanded;
        },
      })

      if (this.proactiveAdvancedExpanded) {
        Row({ space: 8 }) {
          TextInput({ text: this.customHeartbeatMinutesDraft, placeholder: '自定义间隔 15–1440 分钟' })
            .type(InputType.Number)
            .layoutWeight(1)
            .onChange((value: string): void => { this.customHeartbeatMinutesDraft = value; })
          Button(this.proactiveSaving ? '保存中…' : '应用')
            .enabled(!this.proactiveSaving && this.customHeartbeatMinutesDraft.trim().length > 0)
            .onClick((): void => { this.saveCustomHeartbeatInterval(); })
        }
        .width('100%')
        .padding({ left: 14, right: 14, top: 4, bottom: 8 })

        Column({ space: 8 }) {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text('检查上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxDigsDraft }).type(InputType.Number)
                .onChange((v: string): void => { this.maxDigsDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)

            Column({ space: 2 }) {
              Text('Token 上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxTokensDraft }).type(InputType.Number)
                .onChange((v: string): void => { this.maxTokensDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)

            Column({ space: 2 }) {
              Text('提醒上限').fontSize(11).fontColor(INK3)
              TextInput({ text: this.maxDeliveriesDraft }).type(InputType.Number)
                .onChange((v: string): void => { this.maxDeliveriesDraft = v; })
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          }
          .width('100%')

          Row() {
            Text(`今日已检查 ${this.proactiveSummary.restraint.heartbeatDigsToday}/${this.proactiveSummary.restraint.heartbeatMaxDigsPerDay}`)
              .fontSize(11).fontColor(INK3).layoutWeight(1)
            Button(this.proactiveSaving ? '保存中…' : '保存上限')
              .enabled(!this.proactiveSaving)
              .onClick((): void => { this.saveHeartbeatDailyCaps(); })
          }
          .width('100%')
          .alignItems(VerticalAlign.Center)
        }
        .width('100%')
        .padding({ left: 14, right: 14, top: 4, bottom: 12 })
      }
    }
  }

  @Builder
  ProactiveHeartbeatSection(): void {
    PlainSection({ label: '主动巡检与表情' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.ProactiveHeartbeatCard(); } })
      .margin({ left: 16, right: 16 })
  }

  @Builder
  CloudConfigCard(): void {
    if (this.cloudConfigUnsupported) {
      NavRow({ label: '云端模型同步', desc: '当前终端版本暂未开放远程模型配置', showChevron: false, isLast: true })
    } else if (this.cloudConfig === null) {
      NavRow({
        label: this.cloudConfigLoading ? '正在读取云端模型…' : '点击读取云端模型',
        showChevron: false,
        isLast: true,
        onRowClick: (): void => { this.refreshCloudConfig(); },
      })
    } else {
      NavRow({
        label: '当前云端模型',
        valueText: this.cloudConfig.model.modelId.length > 0
          ? `${this.cloudConfig.model.provider} · ${this.cloudConfig.model.modelId}`
          : '未配置',
        desc: `密钥 ${this.cloudConfig.credentials.modelApiKey.configured ? '已配置' : '未配置'}`,
        showChevron: false,
      })
      if (this.cloudConfig.model.provider === 'openai' || this.cloudConfig.model.provider === 'claude') {
        Row({ space: 10 }) {
          TextInput({ text: this.cloudModelDraft, placeholder: '输入要切换的模型名' })
            .layoutWeight(1)
            .onChange((value: string): void => { this.cloudModelDraft = value; })
          Button('切换模型')
            .enabled(!this.cloudImporting && this.cloudModelDraft.trim().length > 0
              && this.cloudModelDraft.trim() !== this.cloudConfig?.model.modelId)
            .onClick((): void => { this.changeCloudModelId(); })
        }
        .padding({ left: 14, right: 14, bottom: 8 })
      }
      if (this.importKeyChanged) {
        NavRow({
          label: '重新信任终端密钥',
          desc: '检测到对方密钥已变更，确认安全后点此重新信任',
          danger: true,
          showChevron: false,
          onRowClick: (): void => { this.resetImportTrust(); },
        })
      }
      if (this.localImportOptions.length === 0) {
        NavRow({
          label: '暂无可同步的本机模型',
          desc: '在「服务商」里配置 OpenAI 或 Claude 后可一键加密同步到云端',
          showChevron: false,
          isLast: true,
        })
      } else {
        ForEach(this.localImportOptions, (opt: LocalCloudImportOption, idx: number): void => {
          NavRow({
            label: this.cloudImporting ? '同步中…' : `同步 · ${opt.label}`,
            desc: opt.baseUrl.length > 0 ? opt.baseUrl : '默认服务地址',
            isLast: idx === this.localImportOptions.length - 1,
            onRowClick: (): void => { this.importLocalOptionToCloud(opt); },
          })
        }, (opt: LocalCloudImportOption): string => opt.id)
      }
    }
  }

  @Builder
  CloudConfigSection(): void {
    PlainSection({ label: '云端模型同步' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.CloudConfigCard(); } })
      .margin({ left: 16, right: 16 })
    FooterNote({ text: '密钥仅在内存加密后发送，不在本机或中途留存明文。' })
  }

  @Builder
  HealthCard(): void {
    if (this.macHealth()?.diskFreeBytes !== undefined) {
      NavRow({ label: '磁盘剩余', valueText: formatBytes(this.macHealth()?.diskFreeBytes ?? 0), showChevron: false })
    }
    if (this.macHealth()?.batteryPercent !== undefined) {
      NavRow({
        label: '电量',
        showChevron: false,
        valueText: `${this.macHealth()?.batteryPercent}%${this.macHealth()?.onBattery === true ? '' : ' · 接电源'}`,
      })
    }
    NavRow({ label: '内存压力', valueText: levelLabel(this.macHealth()?.memoryPressure ?? ''), showChevron: false })
    NavRow({ label: '温度', valueText: levelLabel(this.macHealth()?.thermal ?? ''), showChevron: false, isLast: true })
  }

  @Builder
  HealthSection(): void {
    PlainSection({ label: 'Mac 状态' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.HealthCard(); } })
      .margin({ left: 16, right: 16 })
  }

  @Builder
  TasksCard(): void {
    if (this.macStatus?.synaraURL !== undefined) {
      NavRow({
        label: '在浏览器中处理 Mac 任务',
        desc: '打开远端任务页查看与确认',
        iconName: 'hi_message',
        onRowClick: (): void => { this.openSynara(this.macStatus?.synaraURL ?? ''); },
      })
    }
    if (this.macSessions().length === 0) {
      NavRow({ label: '暂无 Mac 任务', desc: 'Mac 上运行中的会话会显示在这里', showChevron: false, isLast: true })
    } else {
      ForEach(this.macSessions(), (s: MacGatewaySession, i: number): void => {
        ToggleRow({
          label: s.subject,
          desc: this.taskDetail(s),
          checked: s.monitored,
          isLast: i === this.macSessions().length - 1,
          onToggle: (): void => { this.toggleTask(s); },
        })
      }, (s: MacGatewaySession): string => `${s.key}-${s.monitored}-${s.state}-${s.updatedAt}-${this.macStatus?.serverTime}`)
    }
  }

  @Builder
  TasksSection(): void {
    PlainSection({ label: 'Mac 活跃任务' })
    CardGroup({ radius: 18, stroke: true, content: (): void => { this.TasksCard(); } })
      .margin({ left: 16, right: 16 })
  }

  build(): void {
    Column() {
      // 主题纪元重挂载(勿拆):epoch 变化 → 整页子树销毁重建,全量重读令牌
      ForEach([this.themeEpoch], (_e: number): void => {
        CenteredTitleBar({ title: 'Amber 多终端' })
        if (!this.loaded) {
          Text('加载中…').fontSize(META).fontColor(INK3).padding({ top: 40 })
        } else {
          Scroll() {
            Column() {
              if (this.notice.length > 0) {
                Text(this.notice)
                  .fontSize(LABEL).lineHeight(TEXT_STYLES.meta.lineHeight).fontFamily(FONT_SANS)
                  .fontColor(this.noticeIsError ? ERROR : INK3)
                  .width('100%').padding({ left: 16, right: 16, top: 12 })
              }
              if (this.pending !== null) {
                this.ConfirmSection()
              } else {
                this.DefaultHostSection()
                this.MacSlotSection()
                this.CloudSlotSection()
                if (this.cloudConnection !== null) {
                  this.MailboxConsentSection()
                }
                if (this.hasAnyPaired()) {
                  this.PendingApprovalsSection()
                  this.UnifiedSyncSection()
                  this.RemotePeekAndHandoffSection()
                  this.AmberDropSection()
                  this.ProactiveHeartbeatSection()
                  this.CloudConfigSection()
                }
                if (this.macHealth() !== undefined) {
                  this.HealthSection()
                }
                if (this.macConnection !== null) {
                  this.TasksSection()
                }
              }
              PageSpacer()
            }
            .width('100%')
          }
          .align(Alignment.TopStart)
          .layoutWeight(1)
        }
      }, (e: number): string => `theme-${e}`)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').height('100%').backgroundColor(BG)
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
  return '严重';
};
