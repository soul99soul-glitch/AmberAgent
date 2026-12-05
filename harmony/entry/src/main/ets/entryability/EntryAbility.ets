import { getProductKind, productKindForBundle, productRootPage } from '../platform_impl/ProductIdentity.ets';
// EntryAbility — Phase 7 切后台暂停/回前台续跑
// onBackground → AppStorage 写 appBackgrounded=true(Index 检查后暂停新 stage)
// onForeground → AppStorage 写 appBackgrounded false(恢复)
// 对照设计 §6.5

import { UIAbility, AbilityConstant, Want, Configuration, ConfigurationConstant } from '@kit.AbilityKit';
import { window, display, Router } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { notificationManager } from '@kit.NotificationKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { connection } from '@kit.NetworkKit';
import BuildProfile from 'BuildProfile';
import { getSkillManager, rescheduleCronTasksOnStartup, getChatKvStore, resetWorkspaceManager,
  interruptTerminalForBackground } from '../di/AppContainer.ets';
import { ACCENT, BG } from '../design/tokens.ets';
import { DeepReadMotionPreferences } from '../platform_impl/DeepReadMotionPreferences.ets';
import { themePackStore, applyCurrentTheme, resolvePreferredDark } from '../design/theme_packs.ets';
import { registerAmberFonts, registerAmberFontsFor } from '../design/fonts.ets';
import { syncMacGatewayPushTokenOnLaunch } from '../platform_impl/MacGatewayClient.ets';
import { getDeviceToolMailboxRuntime } from '../platform_impl/DeviceToolMailboxRuntime.ets';
import { hydrateAgentSoulOnForeground, notifyAgentSoulNetworkRecovered } from '../platform_impl/AgentSoulSync.ets';
import {
  ensureMemorySyncInitialized,
  notifyMemorySyncNetworkRecovered,
  syncMemoryOnForeground,
} from '../platform_impl/MemorySync.ets';
import {
  refreshCachedOnlineDevices,
  reportHarmonyDeviceContext,
  stopDeviceContextReporting,
  syncPersonalTodosWithCloud,
} from '../platform_impl/CrossDeviceWave2Runtime.ets';
import { getCrossDeviceSseRuntime } from '../platform_impl/CrossDeviceSseRuntime.ets';
import { getCrossDeviceContinuityRuntime } from '../platform_impl/CrossDeviceContinuityRuntime.ets';
import { parseCrossDeviceDeepLink, type CrossDeviceDeepLinkTarget } from '@amber/chat-domain';
import { setGenerationKeepAliveBackground, disposeGenerationKeepAlive } from '../platform_impl/BackgroundGenerationKeepAlive.ets';
import { disposeVoiceCallKeepAlive } from '../platform_impl/voice/VoiceCallKeepAlive.ets';
import { bindVoiceCallRoute, consumeVoiceCallInvite, tryAcceptVoiceCallOnCurrentPage } from '../platform_impl/voice/VoiceCallTools.ets';
import { hydrateWorkspaceCustomDir, activateWorkspaceCustomDir, currentWorkspaceCustomDir } from '../platform_impl/WorkspaceStore.ets';
import { warmMediaCache } from '../platform_impl/MediaCache.ets';
import { runNativeTokenCounterFixture } from '../platform_impl/NativeTokenCounterFixture.ets';
import { runSSHRuntimeFixture } from '../platform_impl/SSHRuntimeFixture.ets';
import { runRuntimeE3Fixture } from '../platform_impl/RuntimeE3Fixture.ets';
import { runChatVisualFixture } from '../platform_impl/ChatVisualFixture.ets';
import { cancelNativePluginJsSessions } from '../platform_impl/NativePluginJsTransport.ets';
import { getMemoryTopicCoordinator } from '../platform_impl/MemoryTopicOps.ets';
import { getWebMountOAuthRuntime } from '../platform_impl/WebMountOAuthRuntime.ets';
import { publishFoldStatus, publishWindowSize } from '../design/adaptive.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'Amber.EntryAbility';
const MAX_WANT_PARAMETER_LENGTH: number = 512;
const WINDOW_SYSTEM_BAR_TRANSPARENT: string = '#00000000';
const WINDOW_LIGHT_CONTENT: string = '#1B1A17';
const WINDOW_DARK_CONTENT: string = '#ECE8DF';
let themeWindow: window.Window | null = null;

export const applyWindowTheme = (dark: boolean): void => {
  if (themeWindow === null) return;
  try {
    themeWindow.setWindowBackgroundColor(BG);
    themeWindow.setWindowSystemBarProperties({
      statusBarColor: WINDOW_SYSTEM_BAR_TRANSPARENT,
      statusBarContentColor: dark ? WINDOW_DARK_CONTENT : WINDOW_LIGHT_CONTENT,
      navigationBarColor: WINDOW_SYSTEM_BAR_TRANSPARENT,
      navigationBarContentColor: dark ? WINDOW_DARK_CONTENT : WINDOW_LIGHT_CONTENT,
    });
  } catch (e) {
    hilog.warn(DOMAIN, TAG, 'theme window apply failed: %{public}s', String(e));
  }
};

const validatedWantParameter = (value: object | undefined): string => {
  if (value === undefined || typeof value !== 'string') return '';
  const trimmed: string = (value as string).trim();
  return trimmed.length > 0 && trimmed.length <= MAX_WANT_PARAMETER_LENGTH ? trimmed : '';
};

// ===== R23:统一 Want 深链派发 =====
// 根因:onNewWant 只写 AppStorage,唯一消费者是根页 ChatListPage;栈顶为
// ChatPage/设置页时前台 Want 不被消费,未消费参数还会被后续 Want 覆盖。
// 机制:EntryAbility 把校验后的目标写入待处理槽并自增序列号;onNewWant 与
// 根页 onPageShow(markWantRoutingReady)都触发 routePendingWant,经该页 UIContext Router
// 从任意栈顶 push 目标页;仅 pushUrl 成功且序列号未被新 Want 顶替时才清参数,
// 旧跳的迟到回调不得清掉新参数;冷启动在根页首次渲染完成前只挂起、不发跳。
const WANT_ROUTE_SEQ_KEY: string = 'wantRouteSeq';
const WANT_ROUTE_READY_KEY: string = 'wantRouteReady';
const WANT_CALL_ROUTE_KEY: string = 'wantVoiceCallRoute';
export const WANT_XDEV_DEEPLINK_KEY: string = 'wantCrossDeviceDeepLink';
export const WANT_XDEV_DEEPLINK_SEQ_KEY: string = 'wantCrossDeviceDeepLinkSeq';
let wantRouteInFlight: boolean = false;
let wantRouteRouter: Router | null = null;

const clearPendingWantRoute = (): void => {
  AppStorage.setOrCreate<string>('wantConversationId', '');
  AppStorage.setOrCreate<string>(WANT_CALL_ROUTE_KEY, '');
  AppStorage.setOrCreate<number>(WANT_ROUTE_SEQ_KEY, 0);
};

export const publishCrossDeviceDeepLink = (target: CrossDeviceDeepLinkTarget): void => {
  if (target.kind === 'handoff') {
    // 接力落到接收端当前对话，推送中的 conversationId 可能属于来源设备。
    getCrossDeviceContinuityRuntime().pullPendingHandoffsNow(getChatKvStore()).catch((): void => {});
    return;
  }
  AppStorage.setOrCreate<string>(WANT_XDEV_DEEPLINK_KEY, JSON.stringify(target));
  AppStorage.setOrCreate<number>(
    WANT_XDEV_DEEPLINK_SEQ_KEY,
    (AppStorage.get<number>(WANT_XDEV_DEEPLINK_SEQ_KEY) ?? 0) + 1,
  );
  if (target.conversationId !== undefined && target.conversationId.length > 0) {
    publishWantRoute(target.conversationId);
    return;
  }
  const routeRouter: Router | null = wantRouteRouter;
  if (routeRouter !== null && (AppStorage.get<boolean>(WANT_ROUTE_READY_KEY) ?? false)) {
    routeRouter.pushUrl({ url: 'pages/ChatPage', params: { crossDeviceDeepLink: target.kind } }).catch((): void => {});
  }
};

// 消费 AppStorage 里的待处理深链。ready 前 / 无 pending / 跳转在途 → 空操作。
export const routePendingWant = (): void => {
  const routeRouter: Router | null = wantRouteRouter;
  if (routeRouter === null || !(AppStorage.get<boolean>(WANT_ROUTE_READY_KEY) ?? false)) return;
  if (wantRouteInFlight) return;
  const seq: number = AppStorage.get<number>(WANT_ROUTE_SEQ_KEY) ?? 0;
  if (seq <= 0) return;
  const conversationId: string = AppStorage.get<string>('wantConversationId') ?? '';
  const voiceCallRoute: string = AppStorage.get<string>(WANT_CALL_ROUTE_KEY) ?? '';
  if (voiceCallRoute.length > 0 && AppStorage.get<boolean>('appBackgrounded') !== false) return;
  if (voiceCallRoute === 'invite' && tryAcceptVoiceCallOnCurrentPage(conversationId)) {
    clearPendingWantRoute();
    return;
  }
  let targetUrl: string = '';
  const targetParams: Record<string, string> = {};
  if (conversationId.length > 0) {
    targetUrl = 'pages/ChatPage';
    targetParams['conversationId'] = conversationId;
    if (voiceCallRoute.length > 0) targetParams['voiceCallRoute'] = voiceCallRoute;
  } else {
    clearPendingWantRoute();
    return;
  }
  wantRouteInFlight = true;
  try {
    routeRouter.pushUrl({ url: targetUrl, params: targetParams }).then((): void => {
      wantRouteInFlight = false;
      // sequence 守卫:跳转期间到达的新 Want 参数不得被旧跳清除
      if ((AppStorage.get<number>(WANT_ROUTE_SEQ_KEY) ?? 0) === seq) {
        clearPendingWantRoute();
        return;
      }
      routePendingWant();
    }).catch((e: Error): void => {
      wantRouteInFlight = false;
      // nav success 才清:pending 保留,下次 onNewWant/onPageShow 重试
      hilog.warn(DOMAIN, TAG, 'want route failed: %{public}s', String(e));
      // 旧跳失败仅释放已到达的新 Want；相同 seq 不在这里重试。
      if ((AppStorage.get<number>(WANT_ROUTE_SEQ_KEY) ?? 0) !== seq) routePendingWant();
    });
  } catch (e) {
    wantRouteInFlight = false;
    hilog.warn(DOMAIN, TAG, 'want route threw: %{public}s', String(e));
  }
};

// 根页 onPageShow 已完成首次渲染,绑定其 Router 后消费冷启动挂起的 Want。
export const markWantRoutingReady = (pageRouter: Router): void => {
  wantRouteRouter = pageRouter;
  AppStorage.setOrCreate<boolean>(WANT_ROUTE_READY_KEY, true);
  routePendingWant();
};

// 普通激活不能清掉尚在等待根页就绪的会话通知。
export const publishWantRoute = (conversationId: string, voiceCallRoute: string = ''): void => {
  if (conversationId.length === 0) return;
  AppStorage.setOrCreate<string>('wantConversationId', conversationId);
  AppStorage.setOrCreate<string>(WANT_CALL_ROUTE_KEY, voiceCallRoute);
  AppStorage.setOrCreate<number>(WANT_ROUTE_SEQ_KEY,
    (AppStorage.get<number>(WANT_ROUTE_SEQ_KEY) ?? 0) + 1);
  routePendingWant();
};

export default class EntryAbility extends UIAbility {
  private motionPreferences: DeepReadMotionPreferences = new DeepReadMotionPreferences();
  private avoidAreaWindow: window.Window | null = null;
  private soulNetConnection: connection.NetConnection | null = null;
  private displayDensity: number = 3;
  private systemBottomPx: number = 0;
  private navIndicatorBottomPx: number = 0;
  private systemDarkMode: boolean = false;
  private foldStatusListener: ((status: display.FoldStatus) => void) | null = null;

  private startFoldStatusMonitor(): void {
    if (this.foldStatusListener !== null) return;
    try {
      if (!canIUse('SystemCapability.Window.SessionManager')) return;
      if (!display.isFoldable()) return;
      try {
        publishFoldStatus(display.getFoldStatus());
      } catch (e) {
        hilog.debug(DOMAIN, TAG, 'initial foldStatus read skipped: %{public}s', String(e));
      }
      const listener = (status: display.FoldStatus): void => {
        publishFoldStatus(status);
      };
      display.on('foldStatusChange', listener);
      this.foldStatusListener = listener;
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'foldStatusChange monitor skipped: %{public}s', String(e));
    }
  }

  private stopFoldStatusMonitor(): void {
    if (this.foldStatusListener === null) return;
    const listener = this.foldStatusListener;
    this.foldStatusListener = null;
    try {
      display.off('foldStatusChange', listener);
    } catch (e) {
      hilog.debug(DOMAIN, TAG, 'foldStatusChange detach skipped: %{public}s', String(e));
    }
  }

  private startSoulNetworkMonitor(): void {
    if (this.soulNetConnection !== null) return;
    try {
      const netCon: connection.NetConnection = connection.createNetConnection();
      netCon.on('netAvailable', (): void => {
        notifyAgentSoulNetworkRecovered();
        notifyMemorySyncNetworkRecovered();
        syncPersonalTodosWithCloud(getChatKvStore()).catch((e: Error): void => {
          hilog.warn(DOMAIN, TAG, 'todo cloud sync on network recovery failed: %{public}s', e.message);
        });
        if (AppStorage.get<boolean>('appBackgrounded') !== true) {
          reportHarmonyDeviceContext('active').catch((e: Error): void => {
            hilog.warn(DOMAIN, TAG, 'device context report on network recovery failed: %{public}s', e.message);
          });
          getCrossDeviceSseRuntime().onNetworkRecovered(getChatKvStore());
          getCrossDeviceContinuityRuntime().onNetworkRecovered(getChatKvStore());
        }
      });
      netCon.register((error: BusinessError): void => {
        if (error !== undefined && error !== null) {
          hilog.warn(DOMAIN, TAG, 'soul net monitor register failed: %{public}s', error.message);
        }
      });
      this.soulNetConnection = netCon;
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'soul net monitor init skipped: %{public}s', String(e));
    }
  }

  private stopSoulNetworkMonitor(): void {
    if (this.soulNetConnection === null) return;
    const netCon: connection.NetConnection = this.soulNetConnection;
    this.soulNetConnection = null;
    try {
      netCon.unregister((_error: BusinessError): void => {});
    } catch (_e) {
      // 忽略清理期异常
    }
  }

  private syncBottomNavBarHeight(): void {
    const bottomPx: number = Math.max(this.systemBottomPx, this.navIndicatorBottomPx);
    const density: number = this.displayDensity > 0 ? this.displayDensity : 3;
    AppStorage.setOrCreate<number>('navBarHeight',
      bottomPx > 0 ? Math.round(bottomPx / density) : 0);
  }

  private updateSystemAvoidArea(area: window.AvoidArea, preserveTopFallback: boolean = false): void {
    const topPx: number = area.topRect.height;
    this.systemBottomPx = area.bottomRect.height;
    if (topPx > 0 || !preserveTopFallback) {
      const topVp: number = topPx > 0 ? Math.round(topPx / this.displayDensity) : 44;
      AppStorage.setOrCreate<number>('statusBarHeight', topVp);
    }
    this.syncBottomNavBarHeight();
  }

  private updateNavIndicatorAvoidArea(area: window.AvoidArea): void {
    this.navIndicatorBottomPx = area.bottomRect.height;
    this.syncBottomNavBarHeight();
  }

  onCreate(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(DOMAIN, TAG, 'onCreate');
    // 注册 Amber 品牌字体族(AmberSans 四权重/JetBrainsMono/NotoSerifSC),见 design/fonts.ets
    registerAmberFonts();
    AppStorage.setOrCreate<boolean>('appBackgrounded', false);
    this.systemDarkMode = this.context.config.colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    AppStorage.setOrCreate<boolean>('systemDarkMode', this.systemDarkMode);
    AppStorage.setOrCreate<string>('accentColor', ACCENT);
    AppStorage.setOrCreate<Context>('abilityContext', this.context);
    bindVoiceCallRoute((conversationId: string): void => publishWantRoute(conversationId, 'agent'));
    warmMediaCache();
    AppStorage.setOrCreate('productKind', productKindForBundle(this.context.applicationInfo.name));
    this.motionPreferences.start();
    // Want 契约(§7.2):分享/deep-link 收 URL/title → 写 AppStorage 供 Index 跳转
    this.routeFromWant(want);
    if (BuildProfile.DEBUG && getProductKind() === 'agent') {
      runNativeTokenCounterFixture(want);
      runSSHRuntimeFixture(want).catch((): void => hilog.error(DOMAIN, 'SSH.Fixture', 'fixture failed'));
      runRuntimeE3Fixture(want).catch((): void => hilog.error(DOMAIN, 'Runtime.E3.Fixture', 'fixture failed'));
      runChatVisualFixture(want);
    }
    // D-126:AmberAgentApp.kt:205-213 — 启动 fire-and-forget 装内置技能
    //   (Dispatchers.IO 异步 → promise 丢弃;失败仅 Log.e,不阻塞启动)
    if (getProductKind() === 'agent') {
      getSkillManager().installBuiltinSkillsIfMissing()
        .catch((e: Error): void => {
          hilog.error(DOMAIN, TAG, 'installBuiltinSkills failed: %{public}s', String(e));
        });
      // D-130:AmberAgentApp.kt:216-224 — 启动 fire-and-forget 重排 cron 任务
      //   (内部已 catch + hilog;应用存活期定时器重新武装)
      rescheduleCronTasksOnStartup();
      ensureMemorySyncInitialized();
    }
  }

  onNewWant(want: Want, _launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(DOMAIN, TAG, 'onNewWant');
    this.routeFromWant(want);
    if (BuildProfile.DEBUG && getProductKind() === 'agent') {
      runNativeTokenCounterFixture(want);
      runSSHRuntimeFixture(want).catch((): void => hilog.error(DOMAIN, 'SSH.Fixture', 'fixture failed'));
      runRuntimeE3Fixture(want).catch((): void => hilog.error(DOMAIN, 'Runtime.E3.Fixture', 'fixture failed'));
      runChatVisualFixture(want);
    }
  }

  private routeFromWant(want: Want): void {
    // §2.3 支持 HMS 推送点击携带的 deepLink / clickAction.data JSON（审批 / 接力 / 文件 / 云对话 / 主动提醒）
    const rawUri: string = typeof want.uri === 'string' ? want.uri.trim() : '';
    if (rawUri.startsWith('amber://')) {
      const target: CrossDeviceDeepLinkTarget | null = parseCrossDeviceDeepLink(rawUri);
      if (target !== null) {
        publishCrossDeviceDeepLink(target);
        return;
      }
    }
    const params = want.parameters;
    if (params === undefined || params === null) return;
    const rawDeepLink: string = validatedWantParameter(params['deepLink'])
      || validatedWantParameter(params['deep_link'])
      || validatedWantParameter(params['data']);
    if (rawDeepLink.length > 0) {
      const target: CrossDeviceDeepLinkTarget | null = parseCrossDeviceDeepLink(rawDeepLink);
      if (target !== null) {
        publishCrossDeviceDeepLink(target);
        return;
      }
    }
    const hmsType: string = validatedWantParameter(params['type']).toLowerCase();
    const hmsApprovalId: string = validatedWantParameter(params['approvalId']) || validatedWantParameter(params['approval_id']);
    const hmsHandoffId: string = validatedWantParameter(params['handoffId']) || validatedWantParameter(params['handoff_id']);
    const hmsRelayId: string = validatedWantParameter(params['relayId']) || validatedWantParameter(params['relay_id']);
    const hmsSignalId: string = validatedWantParameter(params['signalId']) || validatedWantParameter(params['signal_id']);
    const hmsWorkItemId: string = validatedWantParameter(params['workItemId']) || validatedWantParameter(params['work_item_id']);
    const convParam: string = validatedWantParameter(params['conversationId']) || validatedWantParameter(params['conversation_id']);
    if (hmsApprovalId.length > 0 || hmsType === 'approval') {
      publishCrossDeviceDeepLink({
        kind: 'approval',
        id: hmsApprovalId.length > 0 ? hmsApprovalId : undefined,
        conversationId: convParam.length > 0 ? convParam : undefined,
      });
      return;
    }
    if (hmsHandoffId.length > 0 || hmsType === 'handoff') {
      publishCrossDeviceDeepLink({
        kind: 'handoff',
        id: hmsHandoffId.length > 0 ? hmsHandoffId : undefined,
        handoffKind: validatedWantParameter(params['handoffKind']) || undefined,
        conversationId: convParam.length > 0 ? convParam : undefined,
      });
      return;
    }
    if (hmsRelayId.length > 0 || hmsType === 'relay') {
      publishCrossDeviceDeepLink({
        kind: 'relay',
        id: hmsRelayId.length > 0 ? hmsRelayId : undefined,
        conversationId: convParam.length > 0 ? convParam : undefined,
      });
      return;
    }
    if (hmsType === 'cloud_reply' || hmsType === 'cloud-dialogue' || hmsWorkItemId.length > 0) {
      publishCrossDeviceDeepLink({
        kind: 'cloud_dialogue',
        workItemId: hmsWorkItemId.length > 0 ? hmsWorkItemId : undefined,
        conversationId: convParam.length > 0 ? convParam : undefined,
      });
      return;
    }
    if (hmsSignalId.length > 0 || hmsType === 'proactive') {
      publishCrossDeviceDeepLink({
        kind: 'proactive',
        id: hmsSignalId.length > 0 ? hmsSignalId : undefined,
        conversationId: convParam.length > 0 ? convParam : undefined,
      });
      return;
    }
    // R23:校验后在统一待处理槽落参并触发派发(ready 前只挂起,冷启动由
    // 根页 onPageShow 补跳;前台任意栈顶由 onNewWant 立即派发)。
    const conversationId: string = validatedWantParameter(params['conversationId']);
    if (conversationId.length === 0) return;
    if (params['autoDialVoiceCall'] === true) {
      const token: string = validatedWantParameter(params['voiceCallInviteToken']);
      if (token.length === 0) return;
      consumeVoiceCallInvite(getChatKvStore(), conversationId, token).then((valid: boolean): void => {
        if (valid) publishWantRoute(conversationId, 'invite');
      }).catch((error: Error): void => {
        hilog.warn(DOMAIN, TAG, 'voice call invite invalid: %{public}s', error.message);
      });
      return;
    }
    publishWantRoute(conversationId);
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    // 沉浸式(同步, 必须在 loadContent 前完成, 否则页面首帧读到 statusBarHeight=0):
    //   全屏布局使状态栏后面=窗口背景; 窗口背景=BG; 状态栏透明 → 无缝
    try {
      const win: window.Window = windowStage.getMainWindowSync();
      themeWindow = win;
      // 先读 avoid area(全屏前), 再全屏; 全屏后 TYPE_SYSTEM 可能返回 0
      const avoidBefore: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
      const navIndicatorBefore: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR);
      win.setWindowLayoutFullScreen(true);
      const avoidAfter: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM);
      const navIndicatorAfter: window.AvoidArea = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR);
      // 背景和系统栏颜色在 KV 主题解析后设置，避免深色启动闪帧。
      win.setWindowSystemBarEnable(['status', 'navigation']);
      // 取非零值; px2vp 在 Ability 上下文不可用 → 用窗口 density 手动换算; 仍为0兜底44vp
      let density: number = 3;
      try { density = display.getDefaultDisplaySync().densityPixels; } catch (_e) { density = 3; }
      this.displayDensity = density;
      let topPx: number = avoidBefore.topRect.height > 0 ? avoidBefore.topRect.height : avoidAfter.topRect.height;
      let topVp: number = topPx > 0 ? Math.round(topPx / density) : 44;
      AppStorage.setOrCreate<number>('statusBarHeight', topVp);
      // P4:底部安全区(三键导航栏或手势导航条)高度 — 手势导航在 TYPE_NAVIGATION_INDICATOR 下回报，
      //   取 TYPE_SYSTEM 与 TYPE_NAVIGATION_INDICATOR 两者最大值，0 = 系统完全隐藏导航条
      this.systemBottomPx = avoidBefore.bottomRect.height > 0 ? avoidBefore.bottomRect.height : avoidAfter.bottomRect.height;
      this.navIndicatorBottomPx = navIndicatorAfter.bottomRect.height > 0
        ? navIndicatorAfter.bottomRect.height
        : navIndicatorBefore.bottomRect.height;
      this.syncBottomNavBarHeight();
      const bottomVp: number = AppStorage.get<number>('navBarHeight') ?? 0;
      hilog.info(DOMAIN, TAG, 'statusBar px=%{public}d density=%{public}f vp=%{public}d', topPx, density, topVp);
      hilog.info(DOMAIN, TAG, 'navBar systemPx=%{public}d indicatorPx=%{public}d vp=%{public}d',
        this.systemBottomPx, this.navIndicatorBottomPx, bottomVp);
      this.avoidAreaWindow = win;
      // 两栏布局判定(design/adaptive.ets):折叠/展开会换屏幕与密度,每次重读
      const rect: window.Rect = win.getWindowProperties().windowRect;
      if (rect.width > 0 && rect.height > 0) {
        publishWindowSize(rect.width, rect.height, density);
      } else {
        // 窗口尺寸未就绪时先按屏幕估,windowSizeChange 到达后校正(避免平板首帧闪单栏)
        try {
          const screen: display.Display = display.getDefaultDisplaySync();
          publishWindowSize(screen.width, screen.height, density);
        } catch (_e) {}
      }
      win.on('windowSizeChange', (size: window.Size): void => {
        try { this.displayDensity = display.getDefaultDisplaySync().densityPixels; } catch (_e) {}
        try {
          this.systemBottomPx = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_SYSTEM).bottomRect.height;
          this.navIndicatorBottomPx = win.getWindowAvoidArea(window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR).bottomRect.height;
        } catch (_e) {}
        this.syncBottomNavBarHeight();
        publishWindowSize(size.width, size.height, this.displayDensity);
      });
      this.startFoldStatusMonitor();
      // 字体走 UIContext 注册(全局 font.registerFont 本机实测不生效,见 design/fonts.ets);
      // 独立 try:getUIContext 竞态抛异常时不得连累沉浸式设置
      try {
        registerAmberFontsFor(win.getUIContext().getFont());
      } catch (e) {
        hilog.warn(DOMAIN, TAG, 'uicontext font register failed: %{public}s', String(e));
      }
      win.on('avoidAreaChange', (info: window.AvoidAreaOptions): void => {
        if (info.type === window.AvoidAreaType.TYPE_SYSTEM) {
          this.updateSystemAvoidArea(info.area, true);
        } else if (info.type === window.AvoidAreaType.TYPE_NAVIGATION_INDICATOR) {
          this.updateNavIndicatorAvoidArea(info.area);
        }
      });
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'immersive setup failed: %{public}s', String(e));
    }

    // 主题/强调色:必须在 loadContent 前应用完(tokens 可变,页面 build 时读取;
    //   否则首帧静态组件读浅色、异步组件读深色 → 混色)
    const start: () => void = (): void => {
      // 首页=对话列表(用户心智: 列表是首页, 点 session 进聊天界面)
      windowStage.loadContent(productRootPage(), (err: BusinessError) => {
        if (err.code !== 0) {
          hilog.error(DOMAIN, TAG, 'loadContent failed: %{public}s', JSON.stringify(err));
        } else {
          hilog.info(DOMAIN, TAG, 'loadContent success');
          // 窗口背景需要 UIContent 就绪；先设置背景，再应用系统栏内容颜色。
          applyWindowTheme(AppStorage.get<boolean>('darkMode') ?? this.systemDarkMode);
          // 竞态兜底:内容加载后 UIContext 必然就绪,再注册一次字体(幂等)
          try {
            registerAmberFontsFor(windowStage.getMainWindowSync().getUIContext().getFont());
          } catch (e) {
            hilog.warn(DOMAIN, TAG, 'post-load font register failed: %{public}s', String(e));
          }
          // 通知授权申请(API 10+;窗口就绪后调用才弹窗;首次一次,之后静默)
          notificationManager.requestEnableNotification(this.context).catch((): void => {
            hilog.warn(DOMAIN, TAG, 'requestEnableNotification rejected');
          });
          if (getProductKind() === 'agent') {
            syncMacGatewayPushTokenOnLaunch(getChatKvStore());
            hydrateAgentSoulOnForeground();
            this.startSoulNetworkMonitor();
          }
        }
      });
    };
    const kv = getChatKvStore();
    const hydrated = themePackStore.hydrate(kv);
    const colorsReady = kv.get('ui_color_mode').catch((error: Error): null => {
      hilog.error(DOMAIN, TAG, 'startup color mode failed: %{public}s', String(error));
      return null;
    }).then((mode: string | null): Promise<void> => {
      // D2-1:自选工作区目录 hydrate + 授权激活;完成后若目录非空,
      //   reset 可能已被竞态(cron 启动)用默认根创建的管理器单例
      hydrateWorkspaceCustomDir(kv)
        .then((): Promise<void> => activateWorkspaceCustomDir(kv))
        .then((): void => {
          if (currentWorkspaceCustomDir().length > 0) resetWorkspaceManager();
        })
        .catch((): void => {});
      return hydrated.then((): void => {
        const preferredMode: string = mode === 'dark' || mode === 'light' ? mode : 'system';
        AppStorage.setOrCreate<string>('uiColorMode', preferredMode);
        applyCurrentTheme(resolvePreferredDark(preferredMode, this.systemDarkMode));
      });
    });
    colorsReady.then(start, (error: Error): void => {
      hilog.error(DOMAIN, TAG, 'startup preferences failed: %{public}s', String(error));
      start();
    });
  }

  onConfigurationUpdate(newConfig: Configuration): void {
    const isDark: boolean = newConfig.colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    this.systemDarkMode = isDark;
    AppStorage.setOrCreate<boolean>('systemDarkMode', isDark);
    const mode: string = AppStorage.get<string>('uiColorMode') ?? 'system';
    if (mode === 'system') {
      applyWindowTheme(applyCurrentTheme(isDark));
    }
  }

  onWindowStageDestroy(): void {
    wantRouteRouter = null;
    AppStorage.setOrCreate<boolean>(WANT_ROUTE_READY_KEY, false);
    this.stopFoldStatusMonitor();
    if (this.avoidAreaWindow !== null) {
      try {
        this.avoidAreaWindow.off('windowSizeChange');
      } catch (e) {
        hilog.debug(DOMAIN, TAG, 'windowSizeChange detach skipped: %{public}s', String(e));
      }
      try {
        this.avoidAreaWindow.off('avoidAreaChange');
      } catch (e) {
        hilog.debug(DOMAIN, TAG, 'avoidAreaChange detach skipped: %{public}s', String(e));
      }
      this.avoidAreaWindow = null;
    }
    themeWindow = null;
  }

  onForeground(): void {
    hilog.info(DOMAIN, TAG, 'onForeground — 回前台续跑');
    AppStorage.setOrCreate<boolean>('appBackgrounded', false);
    routePendingWant();
    this.motionPreferences.refresh();
    if (getProductKind() === 'agent') {
      getMemoryTopicCoordinator().foreground();
      hydrateAgentSoulOnForeground();
      syncMemoryOnForeground();
      syncPersonalTodosWithCloud(getChatKvStore()).catch((): void => {});
      reportHarmonyDeviceContext('active').catch((): void => {});
      refreshCachedOnlineDevices(getChatKvStore()).catch((): void => {});
      getCrossDeviceSseRuntime().onForeground(getChatKvStore());
      getCrossDeviceContinuityRuntime().onForeground(getChatKvStore());
      getDeviceToolMailboxRuntime().onForeground();
    }
    // 后台生成保活对称释放(回到前台即不需要长时任务;desired 先行再串行停止)
    setGenerationKeepAliveBackground(this.context, false).catch((): void => {});
  }

  onBackground(): void {
    hilog.info(DOMAIN, TAG, 'onBackground — 切后台暂停');
    AppStorage.setOrCreate<boolean>('appBackgrounded', true);
    if (getProductKind() === 'agent') {
      getMemoryTopicCoordinator().background();
      getDeviceToolMailboxRuntime().onBackground();
      getCrossDeviceSseRuntime().onBackground();
      getCrossDeviceContinuityRuntime().onBackground();
      reportHarmonyDeviceContext('background').catch((): void => {});
      cancelNativePluginJsSessions();
      // E12:后台不保留 OAuth 等待 — 关闭 loopback 并使等待中的兑换失效
      getWebMountOAuthRuntime().cancelAll();
      interruptTerminalForBackground().catch((e: Error): void => {
        hilog.warn(DOMAIN, TAG, 'terminal background disconnect failed: %{public}s', e.message);
      });
    }
    // 生成中切后台:声明 desired,由活动集驱动 DATA_TRANSFER 申请(E13;
    //   无活动 run 时不会凭空申请;申请失败经 generationKeepAliveLastError 可观测)
    setGenerationKeepAliveBackground(this.context, true).catch((e: Error): void => {
      hilog.warn(DOMAIN, TAG, 'background keep-alive activation failed: %{public}s', e.message);
    });
  }

  onDestroy(): void {
    hilog.info(DOMAIN, TAG, 'onDestroy — 清理后台任务与进度发布');
    this.stopFoldStatusMonitor();
    this.stopSoulNetworkMonitor();
    stopDeviceContextReporting();
    this.motionPreferences.stop();
    getCrossDeviceSseRuntime().onDestroy();
    getCrossDeviceContinuityRuntime().onDestroy();
    getDeviceToolMailboxRuntime().onDestroy();
    disposeVoiceCallKeepAlive(this.context).catch((e: Error): void => {
      hilog.warn(DOMAIN, TAG, 'voice keep-alive dispose failed: %{public}s', e.message);
    });
    disposeGenerationKeepAlive(this.context).catch((e: Error): void => {
      hilog.warn(DOMAIN, TAG, 'generation keep-alive dispose failed: %{public}s', e.message);
    });
  }
}
