import type { SpecialistBot } from '@amber/chat-domain';
import { ChatConversationDrawerSession } from '../../platform_impl/chat/ChatConversationDrawerSession.ets';
import { ChatDrawer } from '../ChatDrawer.ets';
import { BG } from '../../design/tokens.ets';

@Component
export struct ChatConversationDrawerView {
  @ObjectLink session: ChatConversationDrawerSession;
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
  private DrawerSheetContent(): void {
    ChatDrawer({
      show: true,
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

  build(): void {
    // 底部弹出大浮层工作台（.bindSheet + SheetSize.LARGE + showClose: false）
    Column() {}
      .width(0)
      .height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet(this.session.drawerOpen, this.DrawerSheetContent(), {
        height: SheetSize.LARGE,
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onDisappear: (): void => { this.session.closeDrawer(); },
      })
  }
}
