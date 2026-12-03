// ChatAgentPermissionsPage — 统一「连接与权限」中心（Wave 3：对标 Muse 连接器 + Grok Bot 连接应用）
// 收拢 3 档执行模式、本机能力授权、外部连接器（MCP / 已授权站点 / 远端主机 / 多终端）与独立默认关闭的智能风控复核。
import { abilityAccessCtrl, bundleManager, common, PermissionRequestResult, Permissions } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { promptAction, router } from '@kit.ArkUI';
import type {
  JevSettings, McpServerConfig, McpStatus, McpTool, SSHProfile, SSHProfileSettings, ToolExecutionMode,
} from '@amber/chat-domain';
import {
  executionModeLabel, executionModeSummary, loadJevSettings, resolveJevPurposeMode,
} from '@amber/chat-domain';
import {
  ACCENT, BG, INK, INK2, INK3, INK4, LINE, LINE2, RAISED, SURFACE, SURFACE2,
  SUCCESS_BG, SUCCESS_FG, GUTTER, TEXT_STYLES, accentSoftBg, lineHeightForSize,
} from '../design/tokens.ets';
import { FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import {
  CenteredTitleBar, PlainSection, CardGroup, CardRow, CardToggleRow, FooterNote, PageSpacer,
} from '../components/PageTemplate.ets';
import { Icon } from '../components/ui/Icon.ets';
import {
  loadAgentRuntimeSnapshot, updateAgentRuntimePermissions,
} from '../platform_impl/AgentRuntimePrefs.ets';
import type { AgentRuntimeSnapshot } from '../platform_impl/AgentRuntimePrefs.ets';
import {
  getChatKvStore, getMcpManager, getSSHProfileStore, initMcpManager,
} from '../di/AppContainer.ets';
import { getMcpSettingsStore } from '../platform_impl/McpSettingsStore.ets';
import { hostOf, loadWebMountSites } from '../platform_impl/WebMountSites.ets';
import type { UserSiteEntry } from '../platform_impl/WebMountSites.ets';
import { loadGatewayConnectionForSlot } from '../platform_impl/MacGatewayClient.ets';

type NativeCapabilityKind = 'granted' | 'allow' | 'picker' | 'write_only' | 'unavailable';

interface NativeCapabilityRow {
  key: string;
  name: string;
  desc: string;
  iconName: string;
  status: NativeCapabilityKind;
}

interface ConnectorDisplayRow {
  id: string;
  name: string;
  desc: string;
  statusText: string;
  active: boolean;
  iconName: string;
  targetUrl: string;
}

const EXECUTION_MODES: ToolExecutionMode[] = ['cautious', 'standard', 'full_auto'];
const EXECUTION_MODE_LABELS: string[] = ['谨慎确认', '日常自动', '完全托管'];
const CALENDAR_PERMS: Array<Permissions> = ['ohos.permission.READ_CALENDAR', 'ohos.permission.WRITE_CALENDAR'];
const MICROPHONE_PERMS: Array<Permissions> = ['ohos.permission.MICROPHONE'];
const LOCATION_PERMS: Array<Permissions> = ['ohos.permission.APPROXIMATELY_LOCATION'];

const atManager: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();

const appAccessTokenId = (): number => {
  try {
    const info = bundleManager.getBundleInfoForSelfSync(
      bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
    return info.appInfo.accessTokenId;
  } catch (_e) {
    return 0;
  }
};

const checkPermGranted = async (perm: Permissions): Promise<boolean> => {
  const tokenId: number = appAccessTokenId();
  if (tokenId === 0) return false;
  try {
    const grant: abilityAccessCtrl.GrantStatus = await atManager.checkAccessToken(tokenId, perm);
    return grant === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
  } catch (_e) {
    return false;
  }
};

@Entry
@Component
struct ChatAgentPermissionsPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @State loaded: boolean = false;
  @State loadError: boolean = false;
  @State executionMode: ToolExecutionMode = 'cautious';
  @State smartRiskReviewEnabled: boolean = false;
  @State riskModelReady: boolean = false;
  @State activeTab: number = 0; // 0 = 本机能力, 1 = 连接器
  @State searchQuery: string = '';

  @State capabilities: NativeCapabilityRow[] = [];
  @State mcpRows: ConnectorDisplayRow[] = [];
  @State siteRows: ConnectorDisplayRow[] = [];
  @State webSitesEnabled: boolean = false;
  @State sshRows: ConnectorDisplayRow[] = [];
  @State multiDeviceStatusText: string = '未配对';
  @State multiDeviceActive: boolean = false;
  private mcpServers: McpServerConfig[] = [];
  private mcpStatuses: ReadonlyMap<string, McpStatus> = new Map<string, McpStatus>();
  private unsubMcpServers: () => void = (): void => {};
  private unsubMcpStatuses: () => void = (): void => {};
  private riskToggleRevision: number = 0;

  aboutToAppear(): void {
    initMcpManager().catch((): void => {});
    this.unsubMcpServers = getMcpSettingsStore().subscribeMcpServers((servers: McpServerConfig[]): void => {
      this.mcpServers = servers;
      this.refreshMcpRows();
    });
    this.unsubMcpStatuses = getMcpManager().subscribeStatuses((statuses: ReadonlyMap<string, McpStatus>): void => {
      this.mcpStatuses = statuses;
      this.refreshMcpRows();
    });
  }

  aboutToDisappear(): void {
    this.unsubMcpServers();
    this.unsubMcpStatuses();
  }

  onPageShow(): void {
    this.loadRuntimeAndRiskStatus();
    this.loadNativeCapabilities().catch((): void => {});
    this.loadConnectors().catch((): void => {});
  }

  private loadRuntimeAndRiskStatus(): void {
    const kv = getChatKvStore();
    const riskRevision: number = this.riskToggleRevision;
    loadAgentRuntimeSnapshot(kv).then((snap: AgentRuntimeSnapshot): void => {
      this.executionMode = snap.executionMode;
      if (riskRevision === this.riskToggleRevision) this.smartRiskReviewEnabled = snap.smartRiskReviewEnabled;
      this.loadError = false;
      this.loaded = true;
    }).catch((): void => {
      this.loadError = true;
      this.loaded = true;
    });
    loadJevSettings(kv).then((jev: JevSettings): void => {
      const mode = resolveJevPurposeMode(jev, 'auto_approval');
      this.riskModelReady = jev.apiKey.trim().length > 0
        && mode === 'active'
        && jev.autoApproval.allowToolMetadata;
    }).catch((): void => {
      this.riskModelReady = false;
    });
  }

  private async loadNativeCapabilities(): Promise<void> {
    const calendarRead: boolean = await checkPermGranted(CALENDAR_PERMS[0]);
    const calendarWrite: boolean = await checkPermGranted(CALENDAR_PERMS[1]);
    const calendarGranted: boolean = calendarRead && calendarWrite;
    const micGranted: boolean = await checkPermGranted(MICROPHONE_PERMS[0]);
    const locationGranted: boolean = await checkPermGranted(LOCATION_PERMS[0]);
    let notifGranted: boolean = false;
    try {
      notifGranted = await notificationManager.isNotificationEnabled();
    } catch (_e) {
      notifGranted = false;
    }
    this.capabilities = [
      {
        key: 'calendar',
        name: '日历与提醒',
        desc: '查看日程、安排提醒和闹钟',
        iconName: 'ph_calendar',
        status: calendarGranted ? 'granted' : 'allow',
      },
      {
        key: 'microphone',
        name: '麦克风',
        desc: '语音通话与语音输入',
        iconName: 'waveform',
        status: micGranted ? 'granted' : 'allow',
      },
      {
        key: 'location',
        name: '位置',
        desc: '查询当地天气和附近信息',
        iconName: 'ph_mapPin',
        status: locationGranted ? 'granted' : 'allow',
      },
      {
        key: 'notifications',
        name: '通知',
        desc: '任务完成或到达提醒时通知你',
        iconName: 'ph_bell',
        status: notifGranted ? 'granted' : 'allow',
      },
      {
        key: 'contacts',
        name: '通讯录',
        desc: '按需通过系统选择器查找联系人',
        iconName: 'ph_users',
        status: 'picker',
      },
      {
        key: 'photos',
        name: '照片',
        desc: '按需通过系统选择器选取图片',
        iconName: 'ph_imageSquare',
        status: 'picker',
      },
      {
        key: 'files',
        name: '文件与工作区',
        desc: '按需选取本机文件并读写工作区',
        iconName: 'ph_files',
        status: 'picker',
      },
      {
        key: 'camera',
        name: '相机',
        desc: '通过系统相机拍照，无需额外授权',
        iconName: 'ph_camera',
        status: 'picker',
      },
      {
        key: 'clipboard',
        name: '剪贴板',
        desc: '支持写入剪贴板，读取受系统隐私保护限制',
        iconName: 'clipboard',
        status: 'write_only',
      },
      {
        key: 'health',
        name: '健康摘要',
        desc: '当前版本暂不支持读取健康数据',
        iconName: 'ph_heartbeat',
        status: 'unavailable',
      },
    ];
  }

  private refreshMcpRows(): void {
    const rows: ConnectorDisplayRow[] = [];
    for (const server of this.mcpServers) {
      const status: McpStatus | undefined = this.mcpStatuses.get(server.id);
      const toolCount: number = server.commonOptions.tools.filter((t: McpTool): boolean => t.enable).length;
      let statusText: string = '未连接';
      let active: boolean = false;
      if (!server.commonOptions.enable) {
        statusText = '已停用';
      } else if (status !== undefined && status.kind === 'connected') {
        statusText = toolCount > 0 ? `已连接 · ${toolCount} 项` : '已连接';
        active = true;
      } else if (status !== undefined && (status.kind === 'connecting' || status.kind === 'reconnecting')) {
        statusText = '连接中';
      } else if (status !== undefined && status.kind === 'error') {
        statusText = '连接异常';
      }
      const host: string = hostOf(server.url);
      rows.push({
        id: `mcp-${server.id}`,
        name: server.commonOptions.name.trim().length > 0 ? server.commonOptions.name.trim() : '未命名服务',
        desc: host.length > 0 ? host : '外部工具服务',
        statusText,
        active,
        iconName: 'plug',
        targetUrl: 'pages/ChatMcpSettingsPage',
      });
    }
    this.mcpRows = rows;
  }

  private async loadConnectors(): Promise<void> {
    const kv = getChatKvStore();
    try {
      const enabledRaw: string | null = await kv.get('webmount_global_enabled');
      const sitesEnabled: boolean = enabledRaw === 'true';
      this.webSitesEnabled = sitesEnabled;
      const sites: UserSiteEntry[] = await loadWebMountSites(kv);
      const rows: ConnectorDisplayRow[] = [];
      for (let i: number = 0; i < sites.length; i++) {
        const site: UserSiteEntry = sites[i];
        const host: string = hostOf(site.url);
        rows.push({
          id: `site-${site.id}`,
          name: site.name,
          desc: host.length > 0 ? host : site.url,
          statusText: sitesEnabled ? '已授权' : '未开启',
          active: sitesEnabled,
          iconName: 'ph_globe',
          targetUrl: 'pages/SettingExperimentalWebMountPage',
        });
      }
      this.siteRows = rows;
    } catch (_e) {
      this.siteRows = [];
    }

    try {
      const store = await getSSHProfileStore();
      const settings: SSHProfileSettings = store.snapshot();
      const rows: ConnectorDisplayRow[] = [];
      for (let i: number = 0; i < settings.profiles.length; i++) {
        const profile: SSHProfile = settings.profiles[i];
        const isDefault: boolean = settings.defaultProfileId === profile.id;
        rows.push({
          id: `ssh-${profile.id}`,
          name: profile.name.trim().length > 0 ? profile.name.trim() : profile.host,
          desc: `${profile.username}@${profile.host}:${profile.port}`,
          statusText: profile.knownHostSHA256 !== null ? (isDefault ? '默认主机' : '已信任') : '待验证',
          active: profile.knownHostSHA256 !== null,
          iconName: 'ph_terminalWindow',
          targetUrl: 'pages/SettingSSHProfilesPage',
        });
      }
      this.sshRows = rows;
    } catch (_e) {
      this.sshRows = [];
    }

    try {
      const cloudConn = await loadGatewayConnectionForSlot(kv, 'cloud');
      const macConn = await loadGatewayConnectionForSlot(kv, 'mac');
      if (cloudConn !== null && macConn !== null) {
        this.multiDeviceStatusText = '云端与 Mac 已配对';
        this.multiDeviceActive = true;
      } else if (cloudConn !== null) {
        this.multiDeviceStatusText = '云端已配对';
        this.multiDeviceActive = true;
      } else if (macConn !== null) {
        this.multiDeviceStatusText = 'Mac 已配对';
        this.multiDeviceActive = true;
      } else {
        this.multiDeviceStatusText = '去配对';
        this.multiDeviceActive = false;
      }
    } catch (_e) {
      this.multiDeviceStatusText = '未配对';
      this.multiDeviceActive = false;
    }
  }

  private applyExecutionMode(mode: ToolExecutionMode): void {
    if (mode === this.executionMode) return;
    if (mode === 'full_auto') {
      AlertDialog.show({
        title: '切换为「完全托管」？',
        message: '开启后，写入文件、管理日程、操作网页或执行远端命令都会自动进行。Amber 向你提问、导入主题包或首次信任远端主机时，仍需要你确认。开启安全复核后，部分操作也可能暂停。',
        primaryButton: {
          value: '取消',
          action: (): void => {},
        },
        secondaryButton: {
          value: '确认开启',
          fontColor: this.accentColorStore,
          action: (): void => {
            this.persistExecutionMode('full_auto');
          },
        },
      });
      return;
    }
    this.persistExecutionMode(mode);
  }

  private persistExecutionMode(mode: ToolExecutionMode): void {
    updateAgentRuntimePermissions(getChatKvStore(), { executionMode: mode })
      .then((snap: AgentRuntimeSnapshot): void => {
        this.executionMode = snap.executionMode;
      }).catch((): void => {
        promptAction.showToast({ message: '保存执行模式失败，请重试' });
      });
  }

  private toggleSmartRiskReview(next: boolean): void {
    const revision: number = ++this.riskToggleRevision;
    this.smartRiskReviewEnabled = next;
    updateAgentRuntimePermissions(getChatKvStore(), { smartRiskReviewEnabled: next })
      .catch((): void => {
        if (revision !== this.riskToggleRevision) return;
        this.smartRiskReviewEnabled = !next;
        this.loadRuntimeAndRiskStatus();
        promptAction.showToast({ message: '保存安全复核设置失败，请重试' });
      });
  }

  private requestNativeCapability(item: NativeCapabilityRow): void {
    if (item.status === 'granted') {
      promptAction.showToast({ message: `「${item.name}」已允许使用`, duration: 1500 });
      return;
    }
    if (item.status === 'picker') {
      promptAction.showToast({ message: `「${item.name}」会按需通过系统选择器调用，无需提前授权`, duration: 1800 });
      return;
    }
    if (item.status === 'write_only') {
      promptAction.showToast({ message: '剪贴板写入已可用；读取受系统隐私限制暂不开放', duration: 1800 });
      return;
    }
    if (item.status === 'unavailable') {
      promptAction.showToast({ message: '本机当前版本暂未接入健康数据读取', duration: 1800 });
      return;
    }
    const ctx: common.UIAbilityContext =
      this.getUIContext().getHostContext() as common.UIAbilityContext;
    if (item.key === 'notifications') {
      notificationManager.requestEnableNotification(ctx)
        .then((): void => { this.loadNativeCapabilities().catch((): void => {}); })
        .catch((): void => {
          promptAction.showToast({ message: '请在系统设置中为 Amber 开启通知权限', duration: 2000 });
          this.loadNativeCapabilities().catch((): void => {});
        });
      return;
    }
    let perms: Array<Permissions> = [];
    if (item.key === 'calendar') perms = CALENDAR_PERMS;
    else if (item.key === 'microphone') perms = MICROPHONE_PERMS;
    else if (item.key === 'location') perms = LOCATION_PERMS;
    if (perms.length === 0) return;
    atManager.requestPermissionsFromUser(ctx, perms)
      .then((res: PermissionRequestResult): void => {
        const auth: number[] = res.authResults;
        const shown: boolean[] | undefined = res.dialogShownResults;
        const settingCandidates: Array<Permissions> = [];
        for (let i: number = 0; i < perms.length; i++) {
          const denied: boolean = i >= auth.length || auth[i] !== 0;
          if (denied && shown !== undefined && i < shown.length && shown[i] === false) {
            settingCandidates.push(perms[i]);
          }
        }
        if (settingCandidates.length > 0) {
          atManager.requestPermissionOnSetting(ctx, settingCandidates)
            .then((): void => { this.loadNativeCapabilities().catch((): void => {}); })
            .catch((): void => {
              promptAction.showToast({ message: `请前往系统设置开启「${item.name}」权限`, duration: 2000 });
              this.loadNativeCapabilities().catch((): void => {});
            });
          return;
        }
        this.loadNativeCapabilities().catch((): void => {});
      })
      .catch((): void => {
        promptAction.showToast({ message: `请前往系统设置开启「${item.name}」权限`, duration: 2000 });
        this.loadNativeCapabilities().catch((): void => {});
      });
  }

  private capabilityPillText(status: NativeCapabilityKind): string {
    if (status === 'granted') return '已允许';
    if (status === 'allow') return '允许';
    if (status === 'picker') return '已就绪';
    if (status === 'write_only') return '仅写入';
    return '暂未接入';
  }

  private capabilityPillBg(status: NativeCapabilityKind): string {
    if (status === 'allow') return accentSoftBg(this.accentColorStore);
    if (status === 'granted') return SUCCESS_BG;
    return SURFACE2;
  }

  private capabilityPillFg(status: NativeCapabilityKind): string {
    if (status === 'allow') return this.accentColorStore;
    if (status === 'granted') return SUCCESS_FG;
    return INK3;
  }

  private matchesSearch(name: string, desc: string): boolean {
    const q: string = this.searchQuery.trim().toLowerCase();
    if (q.length === 0) return true;
    return name.toLowerCase().indexOf(q) >= 0 || desc.toLowerCase().indexOf(q) >= 0;
  }

  private filteredMcpRows(): ConnectorDisplayRow[] {
    return this.mcpRows.filter((row: ConnectorDisplayRow): boolean => this.matchesSearch(row.name, row.desc));
  }

  private filteredSiteRows(): ConnectorDisplayRow[] {
    const matched: ConnectorDisplayRow[] = this.siteRows.filter(
      (row: ConnectorDisplayRow): boolean => this.matchesSearch(row.name, row.desc));
    return this.searchQuery.trim().length > 0 ? matched : matched.slice(0, 5);
  }

  private filteredSshRows(): ConnectorDisplayRow[] {
    return this.sshRows.filter((row: ConnectorDisplayRow): boolean => this.matchesSearch(row.name, row.desc));
  }

  private matchesMultiDevice(): boolean {
    return this.matchesSearch('Amber 多终端', '云端 Mac 配对 跨端协作');
  }

  private connectedSummaryCount(): number {
    let total: number = 0;
    for (let i: number = 0; i < this.mcpRows.length; i++) {
      if (this.mcpRows[i].active) total++;
    }
    if (this.webSitesEnabled) total += this.siteRows.length;
    for (const row of this.sshRows) {
      if (row.active) total++;
    }
    if (this.multiDeviceActive) total++;
    return total;
  }

  private go(url: string): void {
    router.pushUrl({ url });
  }

  // ── 顶部 3 档执行模式卡片 ──

  @Builder
  ExecutionModeCard(): void {
    Column() {
      Row() {
        ForEach(EXECUTION_MODES, (mode: ToolExecutionMode, idx: number): void => {
          Text(EXECUTION_MODE_LABELS[idx])
            .fontSize(13)
            .fontWeight(this.executionMode === mode ? 600 : FontWeight.Medium)
            .lineHeight(lineHeightForSize(13))
            .fontFamily(this.executionMode === mode ? FONT_SANS_SEMIBOLD : FONT_SANS_MEDIUM)
            .fontColor(this.executionMode === mode ? INK : INK2)
            .textAlign(TextAlign.Center)
            .maxLines(1)
            .layoutWeight(1)
            .constraintSize({ minHeight: 38 })
            .padding({ top: 8, bottom: 8, left: 6, right: 6 })
            .borderRadius(9)
            .backgroundColor(this.executionMode === mode ? RAISED : Color.Transparent)
            .border({ width: this.executionMode === mode ? 0.5 : 0, color: LINE2 })
            .margin(2)
            .onClick((): void => { this.applyExecutionMode(mode); })
        }, (mode: ToolExecutionMode): string => mode)
      }
      .width('100%')
      .borderRadius(11)
      .backgroundColor(SURFACE2)
      .clip(true)

      Text(executionModeSummary(this.executionMode))
        .fontSize(12)
        .lineHeight(18)
        .fontFamily(FONT_SANS_MEDIUM)
        .fontColor(INK3)
        .width('100%')
        .margin({ top: 10 })
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
  }

  // ── 横向胶囊分段（本机能力 / 连接器，对标 Muse 圆角胶囊槽）──

  @Builder
  PrimarySegmentBar(): void {
    Row() {
      Row() {
        Text('本机能力')
          .fontSize(14)
          .fontWeight(this.activeTab === 0 ? 600 : FontWeight.Medium)
          .lineHeight(lineHeightForSize(14))
          .fontFamily(this.activeTab === 0 ? FONT_SANS_SEMIBOLD : FONT_SANS_MEDIUM)
          .fontColor(this.activeTab === 0 ? INK : INK2)
      }
      .layoutWeight(1)
      .height(38)
      .borderRadius(999)
      .backgroundColor(this.activeTab === 0 ? SURFACE : Color.Transparent)
      .border({ width: this.activeTab === 0 ? 0.5 : 0, color: LINE })
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
      .onClick((): void => { this.activeTab = 0; })

      Row() {
        Text(this.connectedSummaryCount() > 0 ? `连接器 · ${this.connectedSummaryCount()}` : '连接器')
          .fontSize(14)
          .fontWeight(this.activeTab === 1 ? 600 : FontWeight.Medium)
          .lineHeight(lineHeightForSize(14))
          .fontFamily(this.activeTab === 1 ? FONT_SANS_SEMIBOLD : FONT_SANS_MEDIUM)
          .fontColor(this.activeTab === 1 ? INK : INK2)
      }
      .layoutWeight(1)
      .height(38)
      .borderRadius(999)
      .backgroundColor(this.activeTab === 1 ? SURFACE : Color.Transparent)
      .border({ width: this.activeTab === 1 ? 0.5 : 0, color: LINE })
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
      .onClick((): void => { this.activeTab = 1; })
    }
    .width('100%')
    .padding(4)
    .borderRadius(999)
    .backgroundColor(SURFACE2)
    .border({ width: 0.5, color: LINE })
  }

  // ── 本机能力列表（对标 Grok Bot 连接应用：图标 + 名称 + 一句话用途 + 右侧状态胶囊）──

  @Builder
  NativeCapabilityRowView(item: NativeCapabilityRow, isLast: boolean): void {
    Column() {
      Row() {
        Row() {
          Icon({ name: item.iconName, iconSize: 18, color: this.accentColorStore })
        }
        .width(34).height(34)
        .borderRadius(9)
        .backgroundColor(accentSoftBg(this.accentColorStore))
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)

        Column() {
          Text(item.name)
            .fontSize(15.5)
            .fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(15.5))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(item.desc)
            .fontSize(12)
            .lineHeight(lineHeightForSize(12))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .margin({ top: 3 })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
        .margin({ left: 12, right: 10 })

        Row() {
          Text(this.capabilityPillText(item.status))
            .fontSize(12)
            .fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(12))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(this.capabilityPillFg(item.status))
            .maxLines(1)
        }
        .constraintSize({ minWidth: 58, minHeight: 30 })
        .padding({ left: 12, right: 12, top: 5, bottom: 5 })
        .borderRadius(999)
        .backgroundColor(this.capabilityPillBg(item.status))
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .constraintSize({ minHeight: 58 })
      .padding({ left: 14, right: 14, top: 10, bottom: 10 })
      .onClick((): void => { this.requestNativeCapability(item); })

      if (!isLast) {
        Row() {
          Row().width('100%').height(1).backgroundColor(LINE)
        }
        .width('100%')
        .padding({ left: 60, right: 14 })
      }
    }
    .width('100%')
  }

  @Builder
  NativeCapabilitiesCard(): void {
    Column() {
      ForEach(this.capabilities, (item: NativeCapabilityRow, idx: number): void => {
        this.NativeCapabilityRowView(item, idx === this.capabilities.length - 1);
      }, (item: NativeCapabilityRow): string => `${item.key}-${item.status}`)
    }
    .width('100%')
  }

  // ── 连接器列表（对标 Muse 连接器：统一收纳 MCP / 已授权站点 / 远端主机 / 多终端）──

  @Builder
  ConnectorSearchBar(): void {
    Row() {
      Icon({ name: 'search', iconSize: 16, color: INK3 })
      TextInput({ text: this.searchQuery, placeholder: '搜索连接器' })
        .fontSize(14)
        .fontColor(INK)
        .placeholderColor(INK4)
        .backgroundColor(Color.Transparent)
        .layoutWeight(1)
        .height(38)
        .padding({ left: 8, right: 6 })
        .onChange((val: string): void => { this.searchQuery = val; })
      if (this.searchQuery.length > 0) {
        Row() {
          Icon({ name: 'close', iconSize: 14, color: INK3 })
        }
        .width(28).height(28)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .onClick((): void => { this.searchQuery = ''; })
      }
    }
    .width('100%')
    .height(42)
    .padding({ left: 14, right: 10 })
    .borderRadius(999)
    .backgroundColor(SURFACE)
    .border({ width: 0.5, color: LINE })
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  ConnectorItemRow(row: ConnectorDisplayRow, isLast: boolean): void {
    Column() {
      Row() {
        Row() {
          Icon({ name: row.iconName, iconSize: 18, color: this.accentColorStore })
        }
        .width(34).height(34)
        .borderRadius(9)
        .backgroundColor(accentSoftBg(this.accentColorStore))
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)

        Column() {
          Text(row.name)
            .fontSize(15.5)
            .fontWeight(FontWeight.Medium)
            .lineHeight(lineHeightForSize(15.5))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(row.desc)
            .fontSize(12)
            .lineHeight(lineHeightForSize(12))
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK3)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .margin({ top: 3 })
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)
        .margin({ left: 12, right: 8 })

        Text(row.statusText)
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .lineHeight(lineHeightForSize(12))
          .fontFamily(FONT_SANS_MEDIUM)
          .fontColor(row.active ? SUCCESS_FG : INK3)
          .padding({ left: 10, right: 10, top: 4, bottom: 4 })
          .borderRadius(999)
          .backgroundColor(row.active ? SUCCESS_BG : SURFACE2)
          .margin({ right: 6 })

        Icon({ name: 'chevron_right', iconSize: 16, color: INK4 })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)
      .constraintSize({ minHeight: 58 })
      .padding({ left: 14, right: 14, top: 10, bottom: 10 })
      .onClick((): void => { this.go(row.targetUrl); })

      if (!isLast) {
        Row() {
          Row().width('100%').height(1).backgroundColor(LINE)
        }
        .width('100%')
        .padding({ left: 60, right: 14 })
      }
    }
    .width('100%')
  }

  @Builder
  McpConnectorsCard(): void {
    Column() {
      if (this.filteredMcpRows().length === 0 && this.searchQuery.trim().length === 0) {
        CardRow({
          label: '添加外部工具服务',
          desc: '连接检索、文档与自动化服务',
          valueText: '去配置',
          iconName: 'plug',
          plateStyle: 'accent',
          plateSize: 34,
          isLast: true,
          onRowClick: (): void => { this.go('pages/ChatMcpSettingsPage'); },
        })
      } else {
        ForEach(this.filteredMcpRows(), (row: ConnectorDisplayRow): void => {
          this.ConnectorItemRow(row, false);
        }, (row: ConnectorDisplayRow): string => `${row.id}-${row.name}-${row.desc}-${row.statusText}`)
        CardRow({
          label: '管理工具服务',
          desc: `共 ${this.mcpRows.length} 个服务，支持新增、导入与启停`,
          iconName: 'plug',
          plateStyle: 'accent',
          plateSize: 34,
          isLast: true,
          onRowClick: (): void => { this.go('pages/ChatMcpSettingsPage'); },
        })
      }
    }
    .width('100%')
  }

  @Builder
  WebSitesConnectorsCard(): void {
    Column() {
      ForEach(this.filteredSiteRows(), (row: ConnectorDisplayRow): void => {
        this.ConnectorItemRow(row, false);
      }, (row: ConnectorDisplayRow): string => `${row.id}-${row.name}-${row.desc}-${row.statusText}`)
      CardRow({
        label: this.siteRows.length > 0 ? '管理已授权站点' : '配置可访问站点',
        desc: this.webSitesEnabled
          ? `已开启，允许 Amber 在 ${this.siteRows.length} 个授权站点内协助操作`
          : '当前未开启网页站点协作，点击进入配置与登录',
        valueText: this.webSitesEnabled ? `${this.siteRows.length} 个` : '未开启',
        iconName: 'ph_globe',
        plateStyle: 'accent',
        plateSize: 34,
        isLast: true,
        onRowClick: (): void => { this.go('pages/SettingExperimentalWebMountPage'); },
      })
    }
    .width('100%')
  }

  @Builder
  RemoteHostsConnectorsCard(): void {
    Column() {
      if (this.filteredSshRows().length === 0 && this.searchQuery.trim().length === 0) {
        CardRow({
          label: '添加远端主机',
          desc: '填写主机地址并选择登录方式',
          valueText: '去配置',
          iconName: 'ph_terminalWindow',
          plateStyle: 'accent',
          plateSize: 34,
          isLast: true,
          onRowClick: (): void => { this.go('pages/SettingSSHProfilesPage'); },
        })
      } else {
        ForEach(this.filteredSshRows(), (row: ConnectorDisplayRow): void => {
          this.ConnectorItemRow(row, false);
        }, (row: ConnectorDisplayRow): string => `${row.id}-${row.name}-${row.desc}-${row.statusText}`)
        CardRow({
          label: '管理远端主机',
          desc: `已保存 ${this.sshRows.length} 台主机，可测试连接或管理密钥`,
          iconName: 'ph_terminalWindow',
          plateStyle: 'accent',
          plateSize: 34,
          isLast: true,
          onRowClick: (): void => { this.go('pages/SettingSSHProfilesPage'); },
        })
      }
    }
    .width('100%')
  }

  @Builder
  MultiDeviceCard(): void {
    CardRow({
      label: 'Amber 多终端',
      desc: '管理云端与 Mac 终端配对及跨端协作能力',
      valueText: this.multiDeviceStatusText,
      iconName: 'ph_laptop',
      plateStyle: 'accent',
      plateSize: 34,
      isLast: true,
      onRowClick: (): void => { this.go('pages/SettingMacGatewayPage'); },
    })
  }

  // ── 独立透明的智能风控复核卡片（默认关闭）──

  @Builder
  SafetyReviewCard(): void {
    Column() {
      CardToggleRow({
        label: '智能风控复核',
        desc: '默认关闭。开启后在自动执行敏感操作前会由辅助模型再核查一次，发现破坏性或外发风险时暂停并说明原因。',
        checked: this.smartRiskReviewEnabled,
        isLast: !this.smartRiskReviewEnabled,
        onToggle: (): void => { this.toggleSmartRiskReview(!this.smartRiskReviewEnabled); },
      })
      if (this.smartRiskReviewEnabled) {
        CardRow({
          label: '辅助判断模型配置',
          desc: this.riskModelReady
            ? '复核模型已就绪，触发拦截时会在确认卡片上写明原因'
            : '尚未配置辅助判断模型或未启用复核用途，请前往配置',
          valueText: this.riskModelReady ? '已就绪' : '去配置',
          iconName: 'ph_lightning',
          plateStyle: 'accent',
          plateSize: 28,
          isLast: true,
          onRowClick: (): void => { this.go('pages/SettingJevPage'); },
        })
      }
    }
    .width('100%')
  }

  build(): void {
    Column() {
      // 主题纪元重挂载(勿拆):epoch 变化 → 整页子树销毁重建,全量重读令牌
      ForEach([this.themeEpoch], (_e: number): void => {
        CenteredTitleBar({ title: '连接与权限' })

        if (!this.loaded) {
          Text('加载中…')
            .fontSize(TEXT_STYLES.body.size)
            .fontWeight(TEXT_STYLES.body.weight)
            .lineHeight(TEXT_STYLES.body.lineHeight)
            .fontFamily(TEXT_STYLES.body.family)
            .fontColor(INK3)
            .margin({ top: 32 })
        } else {
          Scroll() {
            Column() {
              if (this.loadError) {
                Text('设置读取失败，当前展示为默认状态，请稍后重试')
                  .fontSize(12)
                  .lineHeight(TEXT_STYLES.secondary.lineHeight)
                  .fontFamily(FONT_SANS_MEDIUM)
                  .fontColor(INK3)
                  .width('100%')
                  .padding({ left: GUTTER, right: GUTTER, top: 8, bottom: 4 })
              }

              // 1. 顶部极简 3 档执行模式卡片
              PlainSection({ label: `执行模式 · ${executionModeLabel(this.executionMode)}` })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.ExecutionModeCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              // 2. 横向胶囊分段（本机能力 / 连接器）
              Column() {
                this.PrimarySegmentBar()
              }
              .width('100%')
              .padding({ left: GUTTER, right: GUTTER, top: 18, bottom: 4 })

              if (this.activeTab === 0) {
                Text('在此开启本机能力，或在 Amber 首次需要时询问你。')
                  .fontSize(13)
                  .lineHeight(19)
                  .fontFamily(FONT_SANS_MEDIUM)
                  .fontColor(INK3)
                  .width('100%')
                  .padding({ left: GUTTER, right: GUTTER, top: 10, bottom: 10 })

                CardGroup({ radius: 18, stroke: true, content: (): void => { this.NativeCapabilitiesCard(); } })
                  .margin({ left: GUTTER, right: GUTTER })
              } else {
                Column() {
                  this.ConnectorSearchBar()
                }
                .width('100%')
                .padding({ left: GUTTER, right: GUTTER, top: 12, bottom: 2 })

                if (this.searchQuery.trim().length === 0 || this.filteredMcpRows().length > 0) {
                  PlainSection({ label: '工具服务' })
                  CardGroup({ radius: 18, stroke: true, content: (): void => { this.McpConnectorsCard(); } })
                    .margin({ left: GUTTER, right: GUTTER })
                }
                if (this.searchQuery.trim().length === 0 || this.filteredSiteRows().length > 0) {
                  PlainSection({ label: '已授权站点' })
                  CardGroup({ radius: 18, stroke: true, content: (): void => { this.WebSitesConnectorsCard(); } })
                    .margin({ left: GUTTER, right: GUTTER })
                }
                if (this.searchQuery.trim().length === 0 || this.filteredSshRows().length > 0) {
                  PlainSection({ label: '远端主机' })
                  CardGroup({ radius: 18, stroke: true, content: (): void => { this.RemoteHostsConnectorsCard(); } })
                    .margin({ left: GUTTER, right: GUTTER })
                }
                if (this.matchesMultiDevice()) {
                  PlainSection({ label: '多端协同' })
                  CardGroup({ radius: 18, stroke: true, content: (): void => { this.MultiDeviceCard(); } })
                    .margin({ left: GUTTER, right: GUTTER })
                } else if (this.filteredMcpRows().length === 0 && this.filteredSiteRows().length === 0
                  && this.filteredSshRows().length === 0) {
                  FooterNote({ text: '没有匹配的连接器' })
                }
              }

              // 3. 独立透明的智能风控复核开关（默认关闭）
              PlainSection({ label: '安全复核' })
              CardGroup({ radius: 18, stroke: true, content: (): void => { this.SafetyReviewCard(); } })
                .margin({ left: GUTTER, right: GUTTER })

              FooterNote({ text: '提示：手动停用的服务或工具在任何模式下都不会自动执行；提问、导入主题包和首次连接新主机始终由你确认。' })
              PageSpacer()
            }
            .width('100%')
          }
          .align(Alignment.TopStart)
          .width('100%')
          .layoutWeight(1)
        }
      }, (e: number): string => `theme-${e}`)
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').height('100%').backgroundColor(BG)
  }
}
