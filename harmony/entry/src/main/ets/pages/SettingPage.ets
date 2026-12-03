// SettingPage — 设置入口(2026-09-27 六组卡片重排)
//
// 基准: iOS SettingsHomeView + Android 新版设置(六组卡片 IA):
//   通用设置 / AGENT 设置 / 模型与服务 / 高级功能 / 数据设置 / AMBER。
//   奶油画布 + 圆角卡片分组(CardGroup/CardRow)+ 顶栏右侧账户头像(→ProfilePage)。
//   原实验功能页收编进「高级功能」组;历史/收藏/看板移出(首页与会话列表已可达)。
//   鸿蒙现实取舍见 docs/plans/2026-09-27-harmony-settings-realign.md。

import { router } from '@kit.ArkUI';
import { bundleManager } from '@kit.AbilityKit';
import type { DisplaySetting, ManagedFileEntity } from '@amber/chat-domain';
import { executionModeLabel, loadDisplaySetting } from '@amber/chat-domain';
import { loadAgentRuntimeSnapshot } from '../platform_impl/AgentRuntimePrefs.ets';
import type { AgentRuntimeSnapshot } from '../platform_impl/AgentRuntimePrefs.ets';
import {
  BG, ACCENT, INK, INK2, INK3, SURFACE2, LABEL, TEXT_STYLES, GUTTER,
} from '../design/tokens.ets';
import { SectionHeader, CardGroup, CardRow, PageSpacer } from '../components/PageTemplate.ets';
import { FONT_MONO, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import { describeChatModel, getChatKvStore } from '../di/AppContainer.ets';
import { getFilesRepository, MANAGED_FILE_FOLDERS } from '../platform_impl/ManagedFileStore.ets';
import { Icon } from '../components/ui/Icon.ets';

// 主题选择持久化键(外观页写入;根页只读回显 value)
const UI_COLOR_MODE_KEY: string = 'ui_color_mode';

@Entry
@Component
struct SettingPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  // theme swap triggers full-page rebuild (build re-reads mutable tokens)
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp('systemDarkMode') systemDarkMode: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('statusBarHeight') statusBarHeight: number = 44;
  @StorageProp('agentSoulDisplayName') agentSoulDisplayName: string = 'Amber';
  @State appearanceValue: string = '跟随系统';
  // 真实值装配:默认模型标签 + 聊天记录存储统计 + 版本号(不写死占位)
  @State modelLabel: string = '';
  @State storageLabel: string = '';
  @State versionLabel: string = '';
  @State userNickname: string = '';
  @State userAvatar: string = '';
  @State executionModeText: string = '谨慎确认';

  aboutToAppear(): void {
    this.reloadValues();
    try {
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_DEFAULT);
      this.versionLabel = `${info.versionName} (${info.versionCode})`;
    } catch (e) {
      this.versionLabel = '';
    }
  }

  // 从子页返回时回栈不重跑 aboutToAppear — onPageShow 重读回显值,
  // 并借 darkMode 读取触发根页按新主题令牌重建
  onPageShow(): void {
    this.reloadValues();
  }

  private reloadValues(): void {
    this.refreshAppearanceValue();
    describeChatModel().then((label: string): void => {
      this.modelLabel = label;
    }).catch((): void => {});
    loadDisplaySetting(getChatKvStore()).then((setting: DisplaySetting): void => {
      this.userNickname = setting.userNickname;
      this.userAvatar = setting.userAvatar;
    }).catch((): void => {});
    loadAgentRuntimeSnapshot(getChatKvStore()).then((snap: AgentRuntimeSnapshot): void => {
      this.executionModeText = executionModeLabel(snap.executionMode);
    }).catch((): void => {});
    this.refreshStorageLabel();
  }

  private refreshAppearanceValue(): void {
    getChatKvStore().get(UI_COLOR_MODE_KEY).then((raw: string | null): void => {
      if (raw === 'light') this.appearanceValue = '浅色';
      else if (raw === 'dark') this.appearanceValue = '深色';
      else this.appearanceValue = '跟随系统';
    }).catch((): void => {});
  }

  // 聊天记录存储统计:四个托管文件夹的文件数 + 总字节(对齐 Android countChatFiles 的「N · X.XX MB」)
  private refreshStorageLabel(): void {
    const repo = getFilesRepository();
    const folders: string[] = [...MANAGED_FILE_FOLDERS];
    let count: number = 0;
    let bytes: number = 0;
    let failed: boolean = false;
    const step = (i: number): void => {
      if (i >= folders.length) {
        if (!failed) {
          this.storageLabel = `${count} · ${(bytes / 1024 / 1024).toFixed(2)} MB`;
        }
        return;
      }
      repo.listByFolder(folders[i]).then((list: ManagedFileEntity[]): void => {
        count += list.length;
        list.forEach((f: ManagedFileEntity): void => { bytes += f.sizeBytes; });
        step(i + 1);
      }).catch((): void => {
        failed = true;
        step(i + 1);
      });
    };
    step(0);
  }

  private go(page: string): void {
    router.pushUrl({ url: page });
  }

  // ── 六组卡片内容(@Builder:组件构造必须发生在 builder 上下文,
  //    裸 lambda 直接 new 组件会炸 "class constructor cannot called without 'new'")──
  // 行图标统一 phosphor 族(与 iOS HomePhosphor 同源);plateStyle accent =
  // accentSoftBg 座 + accent 图标,随「外观」强调色切换(@StorageProp 响应)

  @Builder
  GeneralCard(): void {
    CardRow({ label: '外观', valueText: this.appearanceValue, iconName: 'ph_circleHalf', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingAppearancePage'); } })
    CardRow({ label: '显示与字体', iconName: 'ph_slidersHorizontal', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingDisplayPage'); } })
    CardRow({ label: '语音与朗读', iconName: 'ph_headphones', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingVoicePage'); } })
    CardRow({ label: 'Amber 多终端', iconName: 'ph_laptop', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/SettingMacGatewayPage'); } })
  }

  @Builder
  AgentCard(): void {
    CardRow({ label: '形象人设', valueText: this.agentSoulDisplayName, iconName: 'ph_maskHappy', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/AgentSoulPage'); } })
    CardRow({ label: '灵魂与记忆', iconName: 'ph_database', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingAgentMemoryPageFull'); } })
    CardRow({ label: '主动任务与定时', iconName: 'ph_bell', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingCronTasksPage'); } })
    CardRow({ label: '运行环境', iconName: 'ph_terminalWindow', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingSandboxPage'); } })
    CardRow({ label: '技能', iconName: 'ph_wrench', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SkillsPage'); } })
    // 连接与权限：统一收拢执行模式、本机能力、MCP / 已授权站点 / 远端主机与智能风控复核
    CardRow({ label: '连接与权限', valueText: this.executionModeText, iconName: 'ph_shield', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/ChatAgentPermissionsPage'); } })
  }

  @Builder
  ModelCard(): void {
    CardRow({ label: '服务商', iconName: 'ph_hardDrives', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/ChatProviderSettingsPage'); } })
    CardRow({ label: '模型与提示词', valueText: this.modelLabel, iconName: 'ph_cpu', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/ChatTaskModelsPage'); } })
    CardRow({ label: '搜索服务', iconName: 'ph_magnifyingGlass', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/ChatSearchSettingsPage'); } })
    CardRow({ label: '快速判断模型', iconName: 'ph_lightning', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/SettingJevPage'); } })
  }

  @Builder
  AdvancedCard(): void {
    CardRow({ label: '子代理', iconName: 'ph_users', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingSubAgentPage'); } })
    CardRow({ label: '模型议会', iconName: 'ph_quotes', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingModelCouncilPage'); } })
    CardRow({ label: '小应用', iconName: 'ph_squaresFour', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/MiniAppSettingsPage'); } })
  }

  @Builder
  DataCard(): void {
    CardRow({ label: '同步与备份', iconName: 'ph_arrowsClockwise', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingBackupPage'); } })
    CardRow({ label: '聊天记录存储', valueText: this.storageLabel, iconName: 'ph_files', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/SettingFilesPage'); } })
    // 历史会话存档（原抽屉历史已收归设置，保留全部历史与搜索）
    CardRow({ label: '历史会话存档', iconName: 'ph_clockCounterClockwise', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/HistoryPage'); } })
    CardRow({ label: '收藏', iconName: 'ph_star', plateStyle: 'accent',
      onRowClick: (): void => { this.go('pages/FavoritePage'); } })
    CardRow({ label: '快捷消息', iconName: 'ph_chatCircleDots', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/QuickMessagesPage'); } })
  }

  @Builder
  AmberCard(): void {
    CardRow({ label: '关于', iconName: 'ph_info', plateStyle: 'accent', isLast: true,
      onRowClick: (): void => { this.go('pages/SettingAboutPage'); } })
  }

  build(): void {
    Column() {
      // 主题纪元重挂载(勿拆):epoch 变化 → 整页子树销毁重建,全量重读令牌
      ForEach([this.themeEpoch], (_e: number): void => {
      // ── 顶栏:返回 + 标题 + 账户头像(iOS SettingsHome header:头像 38,热区 44)──
      Row() {
        // 返回热区起于页边距 16(此前 padding 4 → 热区 x=4vp 越出页边距)
        Row() {
          Icon({ name: 'back', iconSize: 24, color: INK })
        }
        .width(44).height(48)
        .justifyContent(FlexAlign.Start)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('返回')
        .onClick((): void => { router.back(); })
        Text('设置')
          .fontSize(TEXT_STYLES.screenTitle.size)
          .fontWeight(TEXT_STYLES.screenTitle.weight)
          .lineHeight(TEXT_STYLES.screenTitle.lineHeight)
          .fontFamily(TEXT_STYLES.screenTitle.family)
          .fontColor(INK)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .layoutWeight(1) // 标题起点保持 60(16 + 44 热区)
        Row() {
          if (this.userAvatar.length > 0) {
            Image(this.userAvatar.startsWith('http') || this.userAvatar.startsWith('data:')
              || this.userAvatar.startsWith('file://') || this.userAvatar.startsWith('resource:')
              ? this.userAvatar : `file://${this.userAvatar}`)
              .width(38)
              .height(38)
              .borderRadius(19)
              .objectFit(ImageFit.Cover)
          } else {
            Stack() {
              Text((this.userNickname.length > 0 ? this.userNickname : 'A').charAt(0).toUpperCase())
                .fontSize(14.5)
                .fontWeight(FontWeight.Medium)
                .fontFamily(FONT_SANS_SEMIBOLD)
                .fontColor(INK2)
            }
            .width(38)
            .height(38)
            .borderRadius(19)
            .backgroundColor(SURFACE2)
          }
        }
        .width(44).height(44)
        // 头像右缘贴页边距 16,与首页顶栏头像同位
        .justifyContent(FlexAlign.End)
        .alignItems(VerticalAlign.Center)
        .accessibilityText('我的账户')
        .onClick((): void => { router.pushUrl({ url: 'pages/ProfilePage' }); })
      }
      .width('100%')
      .constraintSize({ minHeight: 64 })
      .padding({ left: GUTTER, right: GUTTER, top: this.statusBarHeight, bottom: 8 })
      .backgroundColor(BG)

      Scroll() {
        Column() {
          // ── 通用设置 ──
          SectionHeader({ label: '通用设置' })
          CardGroup({ content: (): void => { this.GeneralCard(); } })
          .margin({ left: 16, right: 16 })

          // ── AGENT 设置 ──
          SectionHeader({ label: 'AGENT 设置' })
          CardGroup({ content: (): void => { this.AgentCard(); } })
          .margin({ left: 16, right: 16 })

          // ── 模型与服务 ──
          SectionHeader({ label: '模型与服务' })
          CardGroup({ content: (): void => { this.ModelCard(); } })
          .margin({ left: 16, right: 16 })

          // ── 高级功能 ──
          SectionHeader({ label: '高级功能' })
          CardGroup({ content: (): void => { this.AdvancedCard(); } })
          .margin({ left: 16, right: 16 })

          // ── 数据设置 ──
          SectionHeader({ label: '数据设置' })
          CardGroup({ content: (): void => { this.DataCard(); } })
          .margin({ left: 16, right: 16 })

          // ── AMBER ──
          SectionHeader({ label: 'AMBER' })
          CardGroup({ content: (): void => { this.AmberCard(); } })
          .margin({ left: 16, right: 16 })

          // 版本行:$ 提示符 accent 色
          Row() {
            Text('$')
              .fontSize(LABEL).fontWeight(FontWeight.Medium)
              .lineHeight(TEXT_STYLES.meta.lineHeight).fontFamily(FONT_MONO)
              .fontColor(this.accentColorStore)
            Text(` amber v${this.versionLabel}`)
              .fontSize(LABEL).fontWeight(FontWeight.Medium)
              .lineHeight(TEXT_STYLES.meta.lineHeight).fontFamily(FONT_MONO)
              .fontColor(INK3)
          }
          .width('100%').justifyContent(FlexAlign.Center).margin({ top: 22 })

          PageSpacer()
        }
        .width('100%')
      }
        .align(Alignment.TopStart)
      .layoutWeight(1).backgroundColor(BG)
    
      }, (e: number): string => `theme-${e}`)
}
      .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%').height('100%').backgroundColor(BG)
    .expandSafeArea([SafeAreaType.SYSTEM], [SafeAreaEdge.TOP, SafeAreaEdge.BOTTOM])
  }
}
