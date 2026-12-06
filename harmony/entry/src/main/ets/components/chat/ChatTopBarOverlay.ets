// ChatTopBarOverlay — Muse 风格顶部悬垂岛 + 左侧工作台圆钮 + 右上角 40vp 统一液态玻璃动态位
// - 外置于窄渐进模糊带之上，容器 hitTestBehavior(Transparent) 确保正文触控 100% 穿透
// - 左侧 ☰ 在所有宽度下永远可见（打开工作台）
// - 右上角 40vp 统一液态玻璃动态位（严格对齐 iOS / Android 多端一致性）：
//   * 空闲态 0vp 完全留空（无常驻产物架按钮、无数字徽标）
//   * 激活态最多 1 枚与左上角同尺寸（40vp）、同材质的圆形纯图标按钮（无文字/无缩略图/无数字徽标）
//   * 进出场从居中头像岛右侧平滑分离滑出/吸回，支持上滑收起
//   * 仅 L1 审批带克制慢呼吸环；他端运行/急停带 1.5vp 细单色进度环
//   * 兜底入口：长按居中头像岛直达产物架；长按激活态右上圆钮展开兜底菜单（产物架 / 导出 / 新话题）
// - 宽屏并排舞台开合时，居中形象岛与右上动态位均与对话列同步零重排平移

import type {
  AmberPersonaMood,
  PersonaAvatarActivityKind,
  SpecialistBot,
  TopBarDynamicSlotModel,
} from '@amber/chat-domain';
import { DEFAULT_SPECIALIST_BOT_EMOJI } from '@amber/chat-domain';
import {
  ACCENT, ACCENT_INK, BG, BG_GLASS, ERROR, HOME_GLASS_EDGE, HOME_GLASS_SHADOW,
  INK, INK2, INK3, LINE, SIGNAL, STATUS_AMBER, SURFACE, SURFACE2, accentEdge,
} from '../../design/tokens.ets';
import { FONT_SANS, FONT_SANS_MEDIUM } from '../../design/fonts.ets';
import { headerTopSpacerHeight } from '../../design/adaptive.ets';
import { AmberPersonaMedallion } from './AmberPersonaMedallion.ets';
import { Icon } from '../ui/Icon.ets';
import { APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED } from '../../platform_impl/CrossDeviceWave2Runtime.ets';
import type {
  TopBarHandoffPreviewSignal,
  TopBarWhisperSignal,
} from '../../platform_impl/CrossDeviceContinuityRuntime.ets';

@Component
export struct ChatTopBarOverlay {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('statusBarHeight') statusBarHeight: number = 44;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('appBackgrounded') @Watch('syncSlotVisibility') appBackgrounded: boolean = false;
  @StorageProp('reduceMotion') @Watch('syncBreathTimer') reduceMotion: boolean = false;
  @StorageProp(APP_STORAGE_XDEV_API_HANDOFF_SUPPORTED) handoffSupported: boolean = true;
  @Prop compactHeader: boolean = false;
  @Prop @Watch('syncSlotVisibility') pageVisible: boolean = false;
  @Prop viewportWidth: number = 0;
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
  @Prop personaActivity: PersonaAvatarActivityKind = 'idle';
  @Prop sheetOpen: boolean = false;
  @Prop recapLoading: boolean = false;
  @Prop activityLabel: string = '';
  @Prop agentSoulDisplayName: string = 'Amber';
  @Prop agentSoulIsDefault: boolean = true;
  @Prop hasUnreadOtherBots: boolean = false;
  @Prop activeSpecialistBot: SpecialistBot | null = null;
  @Prop botSlotCount: number = 1;
  @Prop activeBotSlotIndex: number = 0;
  // 40vp 统一液态玻璃动态位（null = 空闲 0vp 完全留空）
  @Prop @Watch('onDynamicSlotChanged') dynamicSlot: TopBarDynamicSlotModel | null = null;
  @Prop handoffPreview: TopBarHandoffPreviewSignal | null = null;
  @Prop whisperSignal: TopBarWhisperSignal | null = null;

  @State private openPopoverKey: string = '';
  @State private medallionPressed: boolean = false;
  @State private avatarDragSwiped: boolean = false;
  @State private avatarLongPressed: boolean = false;
  @State private breathPhaseHigh: boolean = false;
  private breathTimer: number = -1;
  private touchedSlotKey: string = '';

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
  onTriggerDynamicSlot: (slot: TopBarDynamicSlotModel) => void = (_s: TopBarDynamicSlotModel): void => {};
  onDismissDynamicSlot: (slot: TopBarDynamicSlotModel) => void = (_s: TopBarDynamicSlotModel): void => {};
  onAcceptHandoffPreview: (signal: TopBarHandoffPreviewSignal) => void = (_s: TopBarHandoffPreviewSignal): void => {};
  onPeekHandoffSource: (signal: TopBarHandoffPreviewSignal) => void = (_s: TopBarHandoffPreviewSignal): void => {};
  onActOnWhisper: (signal: TopBarWhisperSignal) => void = (_s: TopBarWhisperSignal): void => {};

  aboutToAppear(): void {
    this.syncBreathTimer();
  }

  aboutToDisappear(): void {
    this.stopBreathTimer();
  }

  private stopBreathTimer(): void {
    if (this.breathTimer !== -1) {
      clearInterval(this.breathTimer);
      this.breathTimer = -1;
    }
    this.breathPhaseHigh = false;
  }

  private syncBreathTimer(): void {
    const needsBreath: boolean = this.dynamicSlot !== null
      && this.dynamicSlot.breathingRing
      && !this.reduceMotion
      && this.pageVisible
      && !this.appBackgrounded;
    if (!needsBreath) {
      this.stopBreathTimer();
      return;
    }
    if (this.breathTimer !== -1) return;
    this.breathPhaseHigh = true;
    this.breathTimer = setInterval((): void => {
      animateTo({ duration: 1500, curve: Curve.EaseInOut }, (): void => {
        this.breathPhaseHigh = !this.breathPhaseHigh;
      });
    }, 1600);
  }

  private syncSlotVisibility(): void {
    if (!this.pageVisible || this.appBackgrounded) this.openPopoverKey = '';
    this.syncBreathTimer();
  }

  private onDynamicSlotChanged(): void {
    this.syncBreathTimer();
    if (this.openPopoverKey !== this.dynamicSlot?.dismissKey) this.openPopoverKey = '';
  }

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

  private topInsetForPopover(): number {
    return headerTopSpacerHeight(this.statusBarHeight, this.compactHeader);
  }

  private shiftDuration(): number {
    return this.reduceMotion ? 140 : 280;
  }

  private dynamicSlotTint(): string {
    const tint = this.dynamicSlot?.tintRole;
    if (tint === 'error') return ERROR;
    if (tint === 'amber') return STATUS_AMBER;
    if (tint === 'accent') return this.accentColorStore;
    return INK;
  }

  private dynamicSlotBorderColor(): string {
    const tint: string = this.dynamicSlotTint();
    if (this.dynamicSlot?.progressRing) return tint;
    return tint === INK ? LINE : accentEdge(tint);
  }

  private dynamicSlotTransition(): TransitionEffect {
    if (this.reduceMotion) {
      return TransitionEffect.OPACITY.animation({ duration: 120, curve: Curve.EaseOut });
    }
    const slotCenter: number = this.viewportWidth - this.edgePadding() - 22 - (this.stageInlineOpen ? this.stageWidth : 0);
    const avatarEdge: number = this.viewportWidth / 2 + this.conversationOffsetX + 40;
    return TransitionEffect.OPACITY
      .combine(TransitionEffect.scale({ x: 0.72, y: 0.72 }))
      .combine(TransitionEffect.translate({ x: Math.min(0, avatarEdge - slotCenter) }))
      .animation({ duration: 280, curve: Curve.FastOutSlowIn });
  }

  private handleDynamicSlotClick(slot: TopBarDynamicSlotModel): void {
    if (slot.dismissKey !== this.dynamicSlot?.dismissKey) return;
    if ((slot.kind === 'handoff_ready' && this.handoffPreview?.id === slot.dismissKey)
      || (slot.kind === 'whisper' && this.whisperSignal?.id === slot.dismissKey)) {
      this.openPopoverKey = this.openPopoverKey === slot.dismissKey ? '' : slot.dismissKey;
      return;
    }
    this.openPopoverKey = '';
    this.onTriggerDynamicSlot(slot);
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
        activity: this.personaActivity,
        sheetOpen: this.sheetOpen || this.openPopoverKey.length > 0,
      })
    }
  }

  @Builder
  private TopCapsulePillBlock(inlineCompact: boolean): void {
    Column() {
      if (this.editingTitle) {
        Row({ space: 6 }) {
          TextInput({ text: this.titleInput, placeholder: '会话标题' })
            .fontSize(13)
            .fontFamily(FONT_SANS)
            .fontColor(INK)
            .height(32)
            .layoutWeight(1)
            .padding({ left: 12, right: 12 })
            .backgroundColor(SURFACE)
            .borderRadius(999)
            .border({ width: 0.75, color: this.accentColorStore })
            .onChange((v: string): void => { this.onTitleInputChange(v); })
          Row() {
            Icon({ name: 'check', iconSize: 16, color: this.accentColorStore })
          }
          .width(32).height(32).borderRadius(16).backgroundColor(SURFACE)
          .justifyContent(FlexAlign.Center).accessibilityText('保存会话标题')
          .onClick((): void => { this.onSaveTitle(); })
          Row() {
            Icon({ name: 'close', iconSize: 16, color: INK3 })
          }
          .width(32).height(32).borderRadius(16).backgroundColor(SURFACE)
          .justifyContent(FlexAlign.Center).accessibilityText('取消编辑标题')
          .onClick((): void => { this.onCancelEditTitle(); })
        }
        .constraintSize({ maxWidth: inlineCompact ? 228 : 268 })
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
              else this.onOpenArtifactShelf();
            }),
        )
        .accessibilityText(this.sending
          ? '正在生成，轻点定位当前输出尾部，长按停止生成'
          : `当前话题：${this.capsuleDisplayText()}，轻点查看对话回顾，长按打开产物架`)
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
            this.avatarLongPressed = false;
          } else if (event.type === TouchType.Up || event.type === TouchType.Cancel) {
            this.medallionPressed = false;
          }
        })
        .gesture(
          LongPressGesture({ duration: 420 })
            .onAction((): void => {
              this.medallionPressed = false;
              this.avatarLongPressed = true;
              this.openPopoverKey = '';
              this.onOpenArtifactShelf();
            }),
        )
        .onClick((): void => {
          if (this.avatarDragSwiped || this.avatarLongPressed) {
            this.avatarDragSwiped = false;
            this.avatarLongPressed = false;
            return;
          }
          this.openPopoverKey = '';
          this.onOpenPersona();
        })
        .accessibilityText(this.activeSpecialistBot !== null
          ? '轻点打开专职助手，长按打开产物架'
          : '轻点打开形象人设，长按打开产物架')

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
          this.avatarLongPressed = false;
        } else if (event.type === TouchType.Up || event.type === TouchType.Cancel) {
          this.medallionPressed = false;
        }
      })
      .gesture(
        LongPressGesture({ duration: 420 })
          .onAction((): void => {
            this.medallionPressed = false;
            this.avatarLongPressed = true;
            this.openPopoverKey = '';
            this.onOpenArtifactShelf();
          }),
      )
      .onClick((): void => {
        if (this.avatarDragSwiped || this.avatarLongPressed) {
          this.avatarDragSwiped = false;
          this.avatarLongPressed = false;
          return;
        }
        this.openPopoverKey = '';
        this.onOpenPersona();
      })
      .accessibilityText(this.activeSpecialistBot !== null
        ? '轻点打开专职助手，左右滑切换成员，长按打开产物架'
        : '轻点打开形象人设，长按打开产物架')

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
      MenuItem({ content: '产物架' })
        .onClick((): void => {
          this.openPopoverKey = '';
          this.onOpenArtifactShelf();
        })
      MenuItem({ content: '导出当前对话…' })
        .onClick((): void => {
          this.openPopoverKey = '';
          this.onExportChat();
        })
      MenuItem({ content: '✦ 新话题（当前对话分段）' })
        .onClick((): void => {
          this.openPopoverKey = '';
          this.onNewTopic();
        })
      if (this.cloudPaired && this.handoffSupported) {
        MenuItem({ content: '接力到其他终端' })
          .onClick((): void => {
            this.openPopoverKey = '';
            this.onHandoffChat();
          })
      }
      MenuItem({ content: '新建空白对话' })
        .onClick((): void => {
          this.openPopoverKey = '';
          this.onNewChat();
        })
    }
  }

  @Builder
  private DynamicSlotButton(): void {
    Stack({ alignContent: Alignment.Center }) {
      // 仅 L1 审批展示克制慢呼吸环
      if (this.dynamicSlot?.breathingRing === true) {
        Column()
          .width(44)
          .height(44)
          .borderRadius(999)
          .border({ width: 1.5, color: this.accentColorStore })
          .opacity(this.breathPhaseHigh ? 0.58 : 0.18)
      }

      Row() {
        Icon({
          name: this.dynamicSlot?.iconName ?? '',
          iconSize: 18,
          color: this.dynamicSlotTint(),
        })
      }
      .width(40)
      .height(40)
      .borderRadius(999)
      .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE)
      .backgroundBlurStyle(
        this.appBackgrounded ? BlurStyle.NONE : BlurStyle.Thin,
        { colorMode: ThemeColorMode.SYSTEM, adaptiveColor: AdaptiveColor.DEFAULT, scale: 0.6 },
      )
      .border({
        width: this.dynamicSlot?.progressRing ? 1.5 : 0.9,
        color: this.dynamicSlotBorderColor(),
      })
      .shadow({ radius: 10, color: HOME_GLASS_SHADOW, offsetY: 2 })
      .justifyContent(FlexAlign.Center)
      .alignItems(VerticalAlign.Center)
    }
    .width(44)
    .height(44)
    .hitTestBehavior(HitTestMode.Default)
    .transition(this.dynamicSlotTransition())
    .onTouch((event: TouchEvent): void => {
      if (event.type === TouchType.Down) this.touchedSlotKey = this.dynamicSlot?.dismissKey ?? '';
    })
    .onClick((): void => {
      const slot: TopBarDynamicSlotModel | null = this.dynamicSlot;
      if (slot !== null && (this.touchedSlotKey.length === 0 || this.touchedSlotKey === slot.dismissKey)) {
        this.handleDynamicSlotClick(slot);
      }
      this.touchedSlotKey = '';
    })
    .gesture(
      PanGesture({ direction: PanDirection.Up, distance: 12 })
        .onActionEnd((event: GestureEvent): void => {
          const slot: TopBarDynamicSlotModel | null = this.dynamicSlot;
          if (event.offsetY > -12 || slot === null || this.touchedSlotKey !== slot.dismissKey) return;
          this.openPopoverKey = '';
          this.onDismissDynamicSlot(slot);
        }),
    )
    .bindContextMenu(this.TrailingDockMenu(), ResponseType.LongPress)
    .accessibilityText(this.dynamicSlot?.accessibilityText ?? '')
  }

  @Builder
  private HandoffPreviewPopover(signal: TopBarHandoffPreviewSignal, slot: TopBarDynamicSlotModel): void {
    Column() {
      Column({ space: 10 }) {
        Row({ space: 8 }) {
          Icon({ name: 'share', iconSize: 15, color: this.accentColorStore })
          Text(`来自 ${signal.sourceDeviceName}`)
            .fontSize(13)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (signal.remoteRunning) {
            Text('进行中')
              .fontSize(11)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(this.accentColorStore)
          }
          Row() {
            Icon({ name: 'close', iconSize: 13, color: INK3 })
          }
          .width(26)
          .height(26)
          .borderRadius(13)
          .backgroundColor(SURFACE2)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .onClick((): void => {
            this.openPopoverKey = '';
            this.onDismissDynamicSlot(slot);
          })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        if (signal.title.trim().length > 0) {
          Text(signal.title.trim())
            .fontSize(14)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .width('100%')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }

        if (signal.summary.trim().length > 0) {
          Text(signal.summary.trim())
            .fontSize(12.5)
            .fontFamily(FONT_SANS)
            .fontColor(INK2)
            .lineHeight(18)
            .width('100%')
            .maxLines(3)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }

        Row({ space: 8 }) {
          Text(signal.kind === 'relay' ? '查看文件' : '一键接续')
            .fontSize(12.5)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(ACCENT_INK)
            .padding({ left: 14, right: 14, top: 8, bottom: 8 })
            .borderRadius(999)
            .backgroundColor(this.accentColorStore)
            .onClick((): void => {
              this.openPopoverKey = '';
              this.onAcceptHandoffPreview(signal);
            })

          if (this.cloudPaired && signal.sourceDeviceId.trim().length > 0) {
            Text('看屏幕')
              .fontSize(12.5)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(INK)
              .padding({ left: 12, right: 12, top: 8, bottom: 8 })
              .borderRadius(999)
              .backgroundColor(SURFACE2)
              .onClick((): void => {
                this.openPopoverKey = '';
                this.onPeekHandoffSource(signal);
              })
          }

          Blank()
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
      }
      .width('90%')
      .constraintSize({ maxWidth: 348 })
      .padding(16)
      .borderRadius(20)
      .backgroundColor(SURFACE)
      .border({ width: 0.75, color: HOME_GLASS_EDGE })
      .shadow({ radius: 18, color: HOME_GLASS_SHADOW, offsetY: 6 })
      .hitTestBehavior(HitTestMode.Default)
    }
    .width(this.readingWidth > 0 ? this.readingWidth : '100%')
    .alignItems(HorizontalAlign.Center)
    .margin({ top: this.topInsetForPopover() })
    .translate({ x: this.readingWidth > 0 ? this.conversationOffsetX : 0 })
    .hitTestBehavior(HitTestMode.Transparent)
  }

  @Builder
  private WhisperPopover(signal: TopBarWhisperSignal, slot: TopBarDynamicSlotModel): void {
    Column() {
      Column({ space: 10 }) {
        Row({ space: 8 }) {
          Icon({ name: 'spark', iconSize: 15, color: this.accentColorStore })
          Text(signal.title)
            .fontSize(13.5)
            .fontFamily(FONT_SANS_MEDIUM)
            .fontColor(INK)
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Row() {
            Icon({ name: 'close', iconSize: 13, color: INK3 })
          }
          .width(26)
          .height(26)
          .borderRadius(13)
          .backgroundColor(SURFACE2)
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .onClick((): void => {
            this.openPopoverKey = '';
            this.onDismissDynamicSlot(slot);
          })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        Text(signal.body)
          .fontSize(12.5)
          .fontFamily(FONT_SANS)
          .fontColor(INK2)
          .lineHeight(18)
          .width('100%')
          .maxLines(4)
          .textOverflow({ overflow: TextOverflow.Ellipsis })

        if ((signal.suggestedPrompt !== undefined && signal.suggestedPrompt.length > 0)
          || (signal.conversationId !== undefined && signal.conversationId.length > 0)) {
          Row({ space: 8 }) {
            Text(signal.kind === 'voice_recap' ? '整理纪要' : '继续看看')
              .fontSize(12.5)
              .fontFamily(FONT_SANS_MEDIUM)
              .fontColor(ACCENT_INK)
              .padding({ left: 14, right: 14, top: 8, bottom: 8 })
              .borderRadius(999)
              .backgroundColor(this.accentColorStore)
              .onClick((): void => {
                this.openPopoverKey = '';
                this.onActOnWhisper(signal);
              })
            Blank()
          }
          .width('100%')
        }
      }
      .width('90%')
      .constraintSize({ maxWidth: 348 })
      .padding(16)
      .borderRadius(20)
      .backgroundColor(SURFACE)
      .border({ width: 0.75, color: HOME_GLASS_EDGE })
      .shadow({ radius: 18, color: HOME_GLASS_SHADOW, offsetY: 6 })
      .hitTestBehavior(HitTestMode.Default)
    }
    .width(this.readingWidth > 0 ? this.readingWidth : '100%')
    .alignItems(HorizontalAlign.Center)
    .margin({ top: this.topInsetForPopover() })
    .translate({ x: this.readingWidth > 0 ? this.conversationOffsetX : 0 })
    .hitTestBehavior(HitTestMode.Transparent)
  }

  build(): void {
    Stack({ alignContent: Alignment.TopStart }) {
      // ── 1. 左右单行轻按钮层（左侧 ☰ 常驻；右侧 40vp 动态位空闲 0vp 留空、激活最多 1 枚纯图标圆钮）──
      Row() {
        Row() {
          Stack({ alignContent: Alignment.TopEnd }) {
            Row() {
              Icon({ name: 'menu', iconSize: 18, color: INK })
            }
            .width(40)
            .height(40)
            .borderRadius(999)
            .backgroundColor(this.appBackgrounded ? BG_GLASS : SURFACE)
            .backgroundBlurStyle(
              this.appBackgrounded ? BlurStyle.NONE : BlurStyle.Thin,
              { colorMode: ThemeColorMode.SYSTEM, adaptiveColor: AdaptiveColor.DEFAULT, scale: 0.6 },
            )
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
        .onClick((): void => {
          this.openPopoverKey = '';
          this.onOpenDrawer();
        })
        .accessibilityText(this.hasUnreadOtherBots ? '打开工作台，有其他专职 Bot 未读回复' : '打开工作台')

        Blank()

        // 右侧 40vp 统一液态玻璃动态位：空闲 0vp 完全留空
        Row() {
          if (this.dynamicSlot !== null) {
            this.DynamicSlotButton()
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

      // ── 2. 上层居中形象/活动胶囊岛（宽屏与对话列共用 readingWidth + translateX，长按直达产物架）──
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

      // ── 3. L2 跨端顺手接力轻量浮卡 / Amber 悄悄话轻量浮卡（不打断主对话流）──
      if (this.handoffPreview !== null && this.openPopoverKey === this.handoffPreview.id
        && this.dynamicSlot !== null && this.dynamicSlot.dismissKey === this.openPopoverKey) {
        this.HandoffPreviewPopover(this.handoffPreview, this.dynamicSlot)
      } else if (this.whisperSignal !== null && this.openPopoverKey === this.whisperSignal.id
        && this.dynamicSlot !== null && this.dynamicSlot.dismissKey === this.openPopoverKey) {
        this.WhisperPopover(this.whisperSignal, this.dynamicSlot)
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width('100%')
    .hitTestBehavior(HitTestMode.Transparent)
  }
}
