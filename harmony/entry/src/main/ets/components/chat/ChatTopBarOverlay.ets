// ChatTopBarOverlay — Muse 风格顶部悬垂岛与左右玻璃圆钮（含折叠屏矮屏紧凑态）
// - 外置于窄渐进模糊带之上，容器 hitTestBehavior(Transparent) 确保正文触控 100% 穿透
// - 左侧 ☰ 在所有宽度下永远可见（打开工作台），右侧 ▤ 常态产物架/长按菜单、有提醒变卫星胶囊
// - 常规态（h >= 720 或 compact）：居中 76vp 形象 + 重叠 32vp 胶囊
// - 紧凑态（h < 720 且非 compact，如 Pura X Max 940×665vp）：40vp 形象与 32vp 胶囊同行并排，省 ~50vp 正文高度
// - 宽屏并排舞台开合时，居中形象岛通过 translateX 与对话列同步零重排平移

import type { AmberPersonaMood, SpecialistBot } from '@amber/chat-domain';
import { DEFAULT_SPECIALIST_BOT_EMOJI } from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG, BG_GLASS, ERROR, HOME_GLASS_EDGE, HOME_GLASS_SHADOW,
  INK, INK2, INK3, LINE, META, SIGNAL, STATUS_AMBER, SURFACE, SURFACE2, accentEdge,
} from '../../design/tokens.ets';
import { FONT_MONO, FONT_SANS } from '../../design/fonts.ets';
import { headerTopSpacerHeight } from '../../design/adaptive.ets';
import { AmberPersonaMedallion } from './AmberPersonaMedallion.ets';
import { Icon } from '../ui/Icon.ets';
import { APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED } from '../../platform_impl/CrossDeviceWave2Runtime.ets';

export interface TopBarNoticeItem {
  id: string;
  kind: 'awaitingUser' | 'failed' | 'completed' | 'running';
  title: string;
  subtitle: string;
  conversationId: string;
}

@Component
export struct ChatTopBarOverlay {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('statusBarHeight') statusBarHeight: number = 44;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') appBackgrounded: boolean = false;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @StorageProp(APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED) handoffSupported: boolean = true;
  @Prop compactHeader: boolean = false;
  @Prop readingWidth: number = 0;
  @Prop conversationOffsetX: number = 0;
  @Prop stageInlineOpen: boolean = false;
  @Prop stageWidth: number = 0;
  @Prop cloudPaired: boolean = false;
  @Prop title: string = '新对话';
  @Prop episodeTitle: string = '';
  @Prop editingTitle: boolean = false;
  @Prop titleInput: string = '';
  @Prop sending: boolean = false;
  @Prop mood: AmberPersonaMood = 'idle';
  @Prop sheetOpen: boolean = false;
  @Prop recapLoading: boolean = false;
  @Prop activityLabel: string = '';
  @Prop agentSoulDisplayName: string = 'Amber';
  @Prop agentSoulIsDefault: boolean = true;
  @Prop artifactCount: number = 0;
  @Prop notices: TopBarNoticeItem[] = [];
  @Prop hasUnreadOtherBots: boolean = false;
  @Prop activeSpecialistBot: SpecialistBot | null = null;
  @Prop botSlotCount: number = 1;
  @Prop activeBotSlotIndex: number = 0;
  @State private noticesExpanded: boolean = false;
  @State private medallionPressed: boolean = false;
  @State private avatarDragSwiped: boolean = false;
  onOpenDrawer: () => void = (): void => {};
  onOpenPersona: () => void = (): void => {};
  onSwipeBot: (delta: number) => void = (_delta: number): void => {};
  onOpenRecap: () => void = (): void => {};
  onScrollToActiveTail: () => void = (): void => {};
  onStopGeneration: () => void = (): void => {};
  onTitleInputChange: (v: string) => void = (_v: string): void => {};
  onSaveTitle: () => void = (): void => {};
  onCancelEditTitle: () => void = (): void => {};
  onOpenArtifactShelf: () => void = (): void => {};
  onNewTopic: () => void = (): void => {};
  onNewChat: () => void = (): void => {};
  onExportChat: () => void = (): void => {};
  onHandoffChat: () => void = (): void => {};
  onOpenNotice: (notice: TopBarNoticeItem) => void = (_n: TopBarNoticeItem): void => {};
  onClearNotices: () => void = (): void => {};

  private capsuleDisplayText(): string {
    if (this.activityLabel.trim().length > 0) return this.activityLabel.trim();
    if (this.sending) return '正在思考';
    if (this.recapLoading) return '正在整理对话回顾…';
    if (this.activeSpecialistBot !== null && this.activeSpecialistBot.name.trim().length > 0) {
      return this.activeSpecialistBot.name.trim();
    }
    if (this.episodeTitle.trim().length > 0) return this.episodeTitle.trim();
    return this.title.trim().length > 0 ? this.title.trim() : '新对话';
  }

  private showBotPagination(): boolean {
    return this.botSlotCount > 1;
  }

  private botSlotIndices(): number[] {
    const out: number[] = [];
    for (let i: number = 0; i < this.botSlotCount; i++) out.push(i);
    return out;
  }

  private edgePadding(): number {
    return this.compactHeader ? 16 : 18;
  }

  private topInsetForNotices(): number {
    return headerTopSpacerHeight(this.statusBarHeight, this.compactHeader);
  }

  private shiftDuration(): number {
    return this.reduceMotion ? 140 : 280;
  }

  @Builder
  private CenterAvatarVisual(avatarSize: number): void {
    if (this.activeSpecialistBot !== null) {
      Stack({ alignContent: Alignment.Center }) {
        Text(this.activeSpecialistBot.avatarEmoji.trim().length > 0
          ? this.activeSpecialistBot.avatarEmoji.trim()
          : DEFAULT_SPECIALIST_BOT_EMOJI)
          .fontSize(avatarSize <= 44 ? 20 : 32)
          .maxLines(1)
      }
      .width(avatarSize)
      .height(avatarSize)
      .margin(avatarSize <= 44 ? 2 : 4)
      .borderRadius(999)
      .clip(true)
      .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE)
      .backgroundBlurStyle(
        this.appBackgrounded ? BlurStyle.NONE : BlurStyle.Thin,
        { colorMode: ThemeColorMode.SYSTEM, adaptiveColor: AdaptiveColor.DEFAULT, scale: 0.6 },
      )
      .border({
        width: this.sending ? 2 : 1.5,
        color: this.sending ? this.accentColorStore : HOME_GLASS_EDGE,
      })
      .shadow({ radius: avatarSize <= 44 ? 8 : 14, color: HOME_GLASS_SHADOW, offsetY: avatarSize <= 44 ? 2 : 4 })
    } else {
      AmberPersonaMedallion({
        medallionSize: avatarSize,
        displayName: this.agentSoulDisplayName,
        isDefault: this.agentSoulIsDefault,
        sending: this.sending,
        mood: this.mood,
        sheetOpen: this.sheetOpen || this.noticesExpanded,
      })
    }
  }

  private primaryNotice(): TopBarNoticeItem | null {
    if (this.notices.length === 0) return null;
    const awaiting = this.notices.find((n: TopBarNoticeItem): boolean => n.kind === 'awaitingUser');
    if (awaiting !== undefined) return awaiting;
    const failed = this.notices.find((n: TopBarNoticeItem): boolean => n.kind === 'failed');
    if (failed !== undefined) return failed;
    return this.notices[0];
  }

  private noticeTint(kind: string): string {
    if (kind === 'awaitingUser') return STATUS_AMBER;
    if (kind === 'failed') return ERROR;
    if (kind === 'completed') return SIGNAL;
    return this.accentColorStore;
  }

  @Builder
  private TopCapsulePillBlock(inlineCompact: boolean): void {
    Column() {
      if (this.editingTitle) {
        TextInput({ text: this.titleInput, placeholder: '会话标题' })
          .fontSize(13)
          .fontFamily(FONT_SANS)
          .fontColor(INK)
          .height(32)
          .constraintSize({ maxWidth: inlineCompact ? 200 : 240 })
          .padding({ left: 12, right: 12 })
          .backgroundColor(SURFACE)
          .borderRadius(999)
          .border({ width: 0.75, color: this.accentColorStore })
          .onChange((v: string): void => { this.onTitleInputChange(v); })
          .hitTestBehavior(HitTestMode.Default)
      } else {
        Row({ space: 6 }) {
          if (this.sending || this.recapLoading) {
            LoadingProgress()
              .width(13)
              .height(13)
              .color(this.accentColorStore)
          } else {
            Column()
              .width(6)
              .height(6)
              .borderRadius(999)
              .backgroundColor(this.agentSoulIsDefault ? this.accentColorStore : SIGNAL)
          }

          Text(this.capsuleDisplayText())
            .fontSize(13)
            .fontFamily(FONT_SANS)
            .fontWeight(FontWeight.Medium)
            .fontColor(INK)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ maxWidth: inlineCompact ? 184 : 210 })
        }
        .height(32)
        .constraintSize({ minWidth: 88, maxWidth: inlineCompact ? 228 : 268 })
        .padding({ left: 12, right: 14 })
        .borderRadius(999)
        .backgroundColor(SURFACE)
        .border({
          width: 0.9,
          color: this.sending ? accentEdge(this.accentColorStore) : LINE,
        })
        .shadow({ radius: 10, color: HOME_GLASS_SHADOW, offsetY: 2 })
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .hitTestBehavior(HitTestMode.Default)
        .onClick((): void => {
          if (this.sending) {
            this.onScrollToActiveTail();
          } else {
            this.onOpenRecap();
          }
        })
        .gesture(
          LongPressGesture({ duration: 450 })
            .onAction((): void => {
              if (this.sending) this.onStopGeneration();
            }),
        )
        .accessibilityText(this.sending
          ? '正在生成，轻点定位当前输出尾部，长按停止生成'
          : `当前话题：${this.capsuleDisplayText()}，轻点查看对话回顾`)
      }
    }
    .margin({ top: inlineCompact ? 0 : -16 })
  }

  @Builder
  private BotPaginationDots(topMargin: number): void {
    Row({ space: 5 }) {
      ForEach(this.botSlotIndices(), (slotIdx: number): void => {
        Column()
          .width(slotIdx === this.activeBotSlotIndex ? 5 : 4)
          .height(slotIdx === this.activeBotSlotIndex ? 5 : 4)
          .borderRadius(999)
          .backgroundColor(INK)
          .opacity(slotIdx === this.activeBotSlotIndex ? 0.56 : 0.2)
      }, (slotIdx: number): string => `bot-dot-${slotIdx}-${this.activeBotSlotIndex}`)
    }
    .margin({ top: topMargin })
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  private CompactCenterIslandBody(): void {
    Column() {
      Row({ space: 8 }) {
        Stack({ alignContent: Alignment.Center }) {
          this.CenterAvatarVisual(40)
        }
        .width(44)
        .height(44)
        .borderRadius(999)
        .scale({ x: this.medallionPressed ? 0.94 : 1, y: this.medallionPressed ? 0.94 : 1 })
        .animation({ duration: 120, curve: Curve.FastOutSlowIn })
        .hitTestBehavior(HitTestMode.Default)
        .onTouch((event: TouchEvent): void => {
          if (event.type === TouchType.Down) {
            this.medallionPressed = true;
            this.avatarDragSwiped = false;
          } else if (event.type === TouchType.Up || event.type === TouchType.Cancel) {
            this.medallionPressed = false;
          }
        })
        .onClick((): void => {
          if (this.avatarDragSwiped) {
            this.avatarDragSwiped = false;
            return;
          }
          this.onOpenPersona();
        })
        .accessibilityText(this.activeSpecialistBot !== null
          ? '编辑当前专职 Bot'
          : '打开形象人设与记忆面板')

        this.TopCapsulePillBlock(true)
      }
      .alignItems(VerticalAlign.Center)
      .margin({ top: this.statusBarHeight + 10 })

      if (this.showBotPagination()) {
        this.BotPaginationDots(2)
      }
    }
    .alignItems(HorizontalAlign.Center)
    .hitTestBehavior(HitTestMode.Transparent)
  }

  @Builder
  private RegularCenterIslandBody(): void {
    Column() {
      Stack({ alignContent: Alignment.Center }) {
        this.CenterAvatarVisual(76)
      }
      .width(84)
      .height(84)
      .borderRadius(999)
      .scale({ x: this.medallionPressed ? 0.94 : 1, y: this.medallionPressed ? 0.94 : 1 })
      .animation({ duration: 120, curve: Curve.FastOutSlowIn })
      .margin({ top: this.statusBarHeight + 4 })
      .hitTestBehavior(HitTestMode.Default)
      .onTouch((event: TouchEvent): void => {
        if (event.type === TouchType.Down) {
          this.medallionPressed = true;
          this.avatarDragSwiped = false;
        } else if (event.type === TouchType.Up || event.type === TouchType.Cancel) {
          this.medallionPressed = false;
        }
      })
      .onClick((): void => {
        if (this.avatarDragSwiped) {
          this.avatarDragSwiped = false;
          return;
        }
        this.onOpenPersona();
      })
      .accessibilityText(this.activeSpecialistBot !== null
        ? '编辑当前专职 Bot，左右滑切换成员'
        : '打开形象人设与记忆面板')

      this.TopCapsulePillBlock(false)

      if (this.showBotPagination()) {
        this.BotPaginationDots(5)
      }
    }
    .alignItems(HorizontalAlign.Center)
    .hitTestBehavior(HitTestMode.Transparent)
  }

  @Builder
  TrailingDockMenu(): void {
    Menu() {
      MenuItem({ content: '✦ 新话题（当前对话分段）' })
        .onClick((): void => { this.onNewTopic(); })
      if (this.cloudPaired && this.handoffSupported) {
        MenuItem({ content: '接力到其他终端' })
          .onClick((): void => { this.onHandoffChat(); })
      }
      MenuItem({ content: '导出当前对话…' })
        .onClick((): void => { this.onExportChat(); })
      MenuItem({ content: '新建空白对话' })
        .onClick((): void => { this.onNewChat(); })
    }
  }

  build(): void {
    Stack({ alignContent: Alignment.TopStart }) {
      // ── 1. 左右单行轻按钮层（☰ 永远贴窗口左缘，▤ 贴窗口右缘并在并排舞台开时随对话列左移避免碰撞）──
      Row() {
        Row() {
          Stack({ alignContent: Alignment.TopEnd }) {
            Row() {
              Icon({ name: 'menu', iconSize: 19, color: INK })
            }
            .width(40)
            .height(40)
            .borderRadius(999)
            .backgroundColor(SURFACE)
            .border({ width: 0.9, color: LINE })
            .shadow({ radius: 10, color: HOME_GLASS_SHADOW, offsetY: 2 })
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)

            if (this.hasUnreadOtherBots) {
              Column()
                .width(9)
                .height(9)
                .borderRadius(999)
                .backgroundColor('#E5484D')
                .border({ width: 1.5, color: BG })
                .margin({ top: 1, right: 1 })
            }
          }
        }
        .width(44)
        .height(44)
        .justifyContent(FlexAlign.Center)
        .alignItems(VerticalAlign.Center)
        .hitTestBehavior(HitTestMode.Default)
        .onClick((): void => { this.onOpenDrawer(); })
        .accessibilityText(this.hasUnreadOtherBots ? '打开工作台，有其他专职 Bot 未读回复' : '打开工作台')

        Blank()

        // 右侧 ChatTopBarTrailingDock：有跨会话提醒时变形为染色卫星胶囊，常态为产物架圆钮
        Row() {
          if (this.editingTitle) {
            Row({ space: 8 }) {
              Text('保存')
                .fontSize(META)
                .fontColor(this.accentColorStore)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .backgroundColor(SURFACE)
                .borderRadius(999)
                .onClick((): void => { this.onSaveTitle(); })
              Text('取消')
                .fontSize(META)
                .fontColor(INK3)
                .padding({ left: 10, right: 10, top: 6, bottom: 6 })
                .backgroundColor(SURFACE)
                .borderRadius(999)
                .onClick((): void => { this.onCancelEditTitle(); })
            }
            .hitTestBehavior(HitTestMode.Default)
          } else if (this.primaryNotice() !== null) {
            Row({ space: 5 }) {
              Column()
                .width(7)
                .height(7)
                .borderRadius(999)
                .backgroundColor(this.noticeTint(this.primaryNotice()!.kind))
              Text(`${this.notices.length}`)
                .fontSize(12)
                .fontFamily(FONT_MONO)
                .fontWeight(FontWeight.Bold)
                .fontColor(INK)
              Icon({ name: 'bell', iconSize: 14, color: this.noticeTint(this.primaryNotice()!.kind) })
            }
            .height(40)
            .padding({ left: 11, right: 11 })
            .borderRadius(999)
            .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE)
            .backgroundBlurStyle(
              this.appBackgrounded ? BlurStyle.NONE : BlurStyle.Thin,
              { colorMode: ThemeColorMode.SYSTEM, adaptiveColor: AdaptiveColor.DEFAULT, scale: 0.6 },
            )
            .border({ width: 1, color: accentEdge(this.noticeTint(this.primaryNotice()!.kind)) })
            .shadow({ radius: 10, color: HOME_GLASS_SHADOW, offsetY: 2 })
            .hitTestBehavior(HitTestMode.Default)
            .onClick((): void => {
              if (this.notices.length === 1) {
                this.onOpenNotice(this.notices[0]);
              } else {
                this.noticesExpanded = !this.noticesExpanded;
              }
            })
            .gesture(
              PanGesture({ direction: PanDirection.Up, distance: 12 })
                .onActionEnd((): void => {
                  this.noticesExpanded = false;
                  this.onClearNotices();
                }),
            )
            .bindContextMenu(this.TrailingDockMenu(), ResponseType.LongPress)
            .accessibilityText('查看跨会话提醒，长按打开更多菜单')
          } else {
            Row() {
              Stack({ alignContent: Alignment.TopEnd }) {
                Row() {
                  Icon({ name: 'box', iconSize: 18, color: INK })
                }
                .width(40)
                .height(40)
                .borderRadius(999)
                .backgroundColor(SURFACE)
                .border({ width: 0.9, color: LINE })
                .shadow({ radius: 10, color: HOME_GLASS_SHADOW, offsetY: 2 })
                .justifyContent(FlexAlign.Center)
                .alignItems(VerticalAlign.Center)

                if (this.artifactCount > 0) {
                  Text(`${this.artifactCount > 99 ? '99+' : this.artifactCount}`)
                    .fontSize(9)
                    .fontFamily(FONT_MONO)
                    .fontWeight(FontWeight.Bold)
                    .fontColor(ACCENT_INK)
                    .padding({ left: 4, right: 4, top: 1, bottom: 1 })
                    .borderRadius(999)
                    .backgroundColor(this.accentColorStore)
                }
              }
            }
            .width(44)
            .height(44)
            .justifyContent(FlexAlign.Center)
            .alignItems(VerticalAlign.Center)
            .hitTestBehavior(HitTestMode.Default)
            .onClick((): void => { this.onOpenArtifactShelf(); })
            .bindContextMenu(this.TrailingDockMenu(), ResponseType.LongPress)
            .accessibilityText('打开产物架，长按打开新话题与导出菜单')
          }
        }
        .translate({ x: this.stageInlineOpen ? -this.stageWidth : 0 })
        .animation({ duration: this.shiftDuration(), curve: Curve.FastOutSlowIn })
        .hitTestBehavior(HitTestMode.Transparent)
      }
      .width('100%')
      .padding({ left: this.edgePadding(), right: this.edgePadding(), top: this.statusBarHeight + 10 })
      .alignItems(VerticalAlign.Center)
      .hitTestBehavior(HitTestMode.Transparent)

      // ── 2. 上层居中形象/活动胶囊岛（宽屏与对话列共用 readingWidth + translateX，开合舞台零重排同步平移）──
      if (this.showBotPagination()) {
        Column() {
          if (this.compactHeader) {
            this.CompactCenterIslandBody()
          } else {
            this.RegularCenterIslandBody()
          }
        }
        .width(this.readingWidth > 0 ? this.readingWidth : '100%')
        .padding({ left: 56, right: 56 })
        .alignItems(HorizontalAlign.Center)
        .translate({ x: this.readingWidth > 0 ? this.conversationOffsetX : 0 })
        .animation({ duration: this.shiftDuration(), curve: Curve.FastOutSlowIn })
        .hitTestBehavior(HitTestMode.Transparent)
        .gesture(
          PanGesture({ direction: PanDirection.Horizontal, distance: 12 })
            .onActionStart((): void => {
              this.medallionPressed = false;
            })
            .onActionEnd((event: GestureEvent): void => {
              this.medallionPressed = false;
              if (Math.abs(event.offsetX) >= 32 && Math.abs(event.offsetX) > Math.abs(event.offsetY)) {
                this.avatarDragSwiped = true;
                this.onSwipeBot(event.offsetX < 0 ? 1 : -1);
              }
            }),
        )
      } else {
        Column() {
          if (this.compactHeader) {
            this.CompactCenterIslandBody()
          } else {
            this.RegularCenterIslandBody()
          }
        }
        .width(this.readingWidth > 0 ? this.readingWidth : '100%')
        .padding({ left: 56, right: 56 })
        .alignItems(HorizontalAlign.Center)
        .translate({ x: this.readingWidth > 0 ? this.conversationOffsetX : 0 })
        .animation({ duration: this.shiftDuration(), curve: Curve.FastOutSlowIn })
        .hitTestBehavior(HitTestMode.Transparent)
      }

      // ── 3. 卫星提醒展开浮层（同挂 overlay 层，圆角 30vp，宽屏跟随对话列水平对齐）──
      if (this.noticesExpanded && this.notices.length > 0) {
        Column() {
          Column({ space: 8 }) {
            Row() {
              Text(`后台与提醒 · ${this.notices.length}`)
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(INK)
              Blank()
              Text('全部清除')
                .fontSize(12)
                .fontColor(INK3)
                .onClick((): void => {
                  this.noticesExpanded = false;
                  this.onClearNotices();
                })
            }
            .width('100%')

            ForEach(this.notices, (notice: TopBarNoticeItem): void => {
              Row({ space: 10 }) {
                Column()
                  .width(8)
                  .height(8)
                  .borderRadius(999)
                  .backgroundColor(this.noticeTint(notice.kind))
                Column({ space: 2 }) {
                  Text(notice.title)
                    .fontSize(13)
                    .fontWeight(FontWeight.Medium)
                    .fontColor(INK)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                  if (notice.subtitle.length > 0) {
                    Text(notice.subtitle)
                      .fontSize(11.5)
                      .fontColor(INK3)
                      .maxLines(1)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                }
                .layoutWeight(1)
                .alignItems(HorizontalAlign.Start)
                Icon({ name: 'chevron_right', iconSize: 14, color: INK3 })
              }
              .width('100%')
              .padding({ left: 12, right: 12, top: 10, bottom: 10 })
              .borderRadius(16)
              .backgroundColor(SURFACE2)
              .onClick((): void => {
                this.noticesExpanded = false;
                this.onOpenNotice(notice);
              })
            }, (n: TopBarNoticeItem): string => n.id)
          }
          .width('90%')
          .constraintSize({ maxWidth: 360 })
          .padding(16)
          .borderRadius(30)
          .backgroundColor(SURFACE)
          .border({ width: 0.75, color: HOME_GLASS_EDGE })
          .shadow({ radius: 18, color: HOME_GLASS_SHADOW, offsetY: 6 })
          .hitTestBehavior(HitTestMode.Default)
        }
        .width(this.readingWidth > 0 ? this.readingWidth : '100%')
        .alignItems(HorizontalAlign.Center)
        .margin({ top: this.topInsetForNotices() })
        .translate({ x: this.readingWidth > 0 ? this.conversationOffsetX : 0 })
        .hitTestBehavior(HitTestMode.Transparent)
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .hitTestBehavior(HitTestMode.Transparent)
  }
}
