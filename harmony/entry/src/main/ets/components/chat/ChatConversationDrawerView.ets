import type { SpecialistBot } from '@amber/chat-domain';
import { ChatConversationDrawerSession } from '../../platform_impl/chat/ChatConversationDrawerSession.ets';
import { ChatDrawer } from '../ChatDrawer.ets';
import { BG, HOME_GLASS_SHADOW, INK, LINE } from '../../design/tokens.ets';
import { WIDE_DRAWER_WIDTH_VP } from '../../design/adaptive.ets';

@Component
export struct ChatConversationDrawerView {
  @ObjectLink session: ChatConversationDrawerSession;
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @Prop useSideDrawer: boolean = false;
  @Prop userNickname: string = '用户';
  @Prop userAvatar: string = '';
  @Prop currentConversationId: string = '';
  @Prop isViewingMainConversation: boolean = true;
  @Prop gatewaySummaryText: string = '';
  @Prop specialistBots: SpecialistBot[] = [];
  @Prop runningIds: string[] = [];
  onSelectMainConversation: () => void = (): void => {};
  onSelectBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onCreateBot: () => void = (): void => {};
  onEditBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onDeleteBot: (bot: SpecialistBot) => void = (_bot: SpecialistBot): void => {};
  onOpenCronTasks: () => void = (): void => {};
  onOpenGatewaySettings: () => void = (): void => {};
  onOpenArtifactShelf: () => void = (): void => {};
  onOpenAppearance: () => void = (): void => {};

  @Builder
  private DrawerSheetContent(sideMode: boolean): void {
    ChatDrawer({
      show: true,
      sideOverlayMode: sideMode,
      userNickname: this.userNickname,
      userAvatar: this.userAvatar,
      currentConversationId: this.currentConversationId,
      isViewingMainConversation: this.isViewingMainConversation,
      gatewaySummaryText: this.gatewaySummaryText,
      specialistBots: this.specialistBots,
      runningIds: this.runningIds,
      onSelectMainConversation: (): void => { this.onSelectMainConversation(); },
      onSelectBot: (bot: SpecialistBot): void => { this.onSelectBot(bot); },
      onCreateBot: (): void => { this.onCreateBot(); },
      onEditBot: (bot: SpecialistBot): void => { this.onEditBot(bot); },
      onDeleteBot: (bot: SpecialistBot): void => { this.onDeleteBot(bot); },
      onOpenPersona: (): void => { this.session.openDrawerPersona(); },
      onOpenTasks: (): void => { this.session.openDrawerTasks(); },
      onOpenCronTasks: (): void => {
        this.session.closeDrawer();
        this.onOpenCronTasks();
      },
      onOpenGatewaySettings: (): void => {
        this.session.closeDrawer();
        this.onOpenGatewaySettings();
      },
      onOpenArtifactShelf: (): void => {
        this.session.closeDrawer();
        this.onOpenArtifactShelf();
      },
      onOpenHistory: (): void => { this.session.openDrawerHistory(); },
      onOpenCouncil: (): void => { this.session.openDrawerCouncil(); },
      onOpenApps: (): void => { this.session.openDrawerApps(); },
      onOpenWebMount: (): void => { this.session.openDrawerWebMount(); },
      onOpenAppearance: (): void => {
        this.session.closeDrawer();
        this.onOpenAppearance();
      },
      onOpenSettings: (): void => { this.session.openDrawerSettings(); },
      onDismiss: (): void => { this.session.closeDrawer(); },
      onEditNickname: (name: string): void => { this.session.editDrawerNickname(name); },
    })
  }

  private sideDrawerTransition(): TransitionEffect {
    if (this.reduceMotion) {
      return TransitionEffect.OPACITY.animation({ duration: 140, curve: Curve.EaseOut });
    }
    return TransitionEffect.OPACITY
      .combine(TransitionEffect.translate({ x: -WIDE_DRAWER_WIDTH_VP }))
      .animation({ duration: 280, curve: Curve.FastOutSlowIn });
  }

  private scrimTransition(): TransitionEffect {
    return TransitionEffect.OPACITY.animation({
      duration: this.reduceMotion ? 140 : 240,
      curve: Curve.FastOutSlowIn,
    });
  }

  build(): void {
    Stack({ alignContent: Alignment.TopStart }) {
      // compact 态保持原底部大浮层（.bindSheet + SheetSize.LARGE + showClose: false）
      Column() {}
        .width(0)
        .height(0)
        .hitTestBehavior(HitTestMode.None)
        .bindSheet(!this.useSideDrawer && this.session.drawerOpen, this.DrawerSheetContent(false), {
          height: SheetSize.LARGE,
          showClose: false,
          dragBar: true,
          backgroundColor: BG,
          onWillDismiss: (action: DismissSheetAction): void => {
            if (!this.useSideDrawer && this.session.drawerOpen) {
              this.session.closeDrawer();
            }
            action.dismiss();
          },
        })

      // medium / expanded 态：左侧 320vp 滑出浮层工作台（右圆角 20vp + 柔和中性阴影 + INK 8% 暗幕）
      if (this.useSideDrawer && this.session.drawerOpen) {
        Column()
          .width('100%')
          .height('100%')
          .backgroundColor(INK)
          .opacity(0.08)
          .onClick((): void => { this.session.closeDrawer(); })
          .transition(this.scrimTransition())

        Column() {
          this.DrawerSheetContent(true)
        }
        .width(WIDE_DRAWER_WIDTH_VP)
        .height('100%')
        .backgroundColor(BG)
        .borderRadius({ topRight: 20, bottomRight: 20 })
        .border({ width: { right: 0.75 }, color: LINE })
        .shadow({ radius: 24, color: HOME_GLASS_SHADOW, offsetX: 4, offsetY: 0 })
        .clip(true)
        .onClick((): void => {})
        .transition(this.sideDrawerTransition())
      }
    }
    .opacity(this.themeEpoch >= 0 ? 1 : 1)
    .width(this.useSideDrawer && this.session.drawerOpen ? '100%' : 0)
    .height(this.useSideDrawer && this.session.drawerOpen ? '100%' : 0)
    .hitTestBehavior(this.useSideDrawer && this.session.drawerOpen ? HitTestMode.Default : HitTestMode.None)
  }
}
