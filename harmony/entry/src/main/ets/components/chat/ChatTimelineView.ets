import type { UIMessage, UIMessagePartDocument, UIMessagePartTool, ChatTimelineRow, ToolApprovalPartLocator, ConversationCompact, MessageReplyTo } from '@amber/chat-domain';
import { ChatCloudDialogueSession } from '../../platform_impl/chat/ChatCloudDialogueSession.ets';
import { ChatTimelineSession } from '../../platform_impl/chat/ChatTimelineSession.ets';
import { ChatConversationPresentation } from '../../platform_impl/chat/ChatConversationPresentation.ets';
import { ChatSmartUiSession } from '../../platform_impl/chat/ChatSmartUiSession.ets';
import { ChatTurnProgressRow } from './ChatTurnProgressRow.ets';
import { ChatTimelineMessageItem } from './ChatTimelineMessageItem.ets';
import type { CrossDeviceCardAction } from '../CrossDeviceCardView.ets';
import { ChatTimelineItem } from '../../platform_impl/chat/ChatTimelineDataSource.ets';
import { InteractiveMessageTimeline } from '../InteractiveMessageTimeline.ets';
import { Icon } from '../ui/Icon.ets';
import { ACCENT, INK, INK2, INK3, SURFACE2, LINE, MOTION_OVERLAY } from '../../design/tokens.ets';
import type {
  ToolOutcomeResolution, CloudDialogueCardModel, VoiceCallCardModel,
  GenUiEventReceipt, GenUiSubmissionPayload,
} from '@amber/chat-domain';
type MsgRow = ChatTimelineRow;
const accentAlpha = (hex: string, alpha: number): string => {
  const value: string = hex.replace('#', '');
  if (value.length !== 6) return hex;
  const r: number = parseInt(value.substring(0, 2), 16);
  const g: number = parseInt(value.substring(2, 4), 16);
  const b: number = parseInt(value.substring(4, 6), 16);
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
};


// Actions can outlive a native row while a sheet is open. Resolve only when
// invoked; streaming frames update the observed item directly.
export function resolveChatTimelineRow(rows: MsgRow[], streamingTail: UIMessage[], seed: MsgRow): MsgRow {
  const current: MsgRow | undefined = rows.find((row: MsgRow): boolean =>
    seed.nodeId.length > 0 ? row.nodeId === seed.nodeId : row.message.id === seed.message.id);
  if (current !== undefined) return current;
  const message: UIMessage | undefined = streamingTail.find((item: UIMessage): boolean =>
    item.id === seed.message.id);
  if (message === undefined) return seed;
  return {
    nodeId: '', message: message, branchCount: 1, selectIndex: 0,
    isAssistant: message.role === 'assistant', isLastAssistant: true,
    displayRevision: 0, displaySignature: '',
  };
}

@Component
export struct ChatTimelineView {
  @ObjectLink timeline: ChatTimelineSession;
  @ObjectLink presentation: ChatConversationPresentation;
  @ObjectLink smartUi: ChatSmartUiSession;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @Prop activeArtifactInteraction: string = '';
  @Prop favoriteNodeIds: string[] = [];
  @Prop @Watch('syncTimelineItems') contextCompacts: ConversationCompact[] = [];
  @Prop @Watch('syncSpacerState') topSpacerHeight: number = 0;
  @Prop @Watch('syncSpacerState') bottomSpacerHeight: number = 0;
  onMessageCommand: (command: string, row: MsgRow, index: number) => void = (): void => {};
  onApprove: (id: string, locator?: ToolApprovalPartLocator) => void = (): void => {};
  onDeny: (id: string, locator?: ToolApprovalPartLocator) => void = (): void => {};
  onResolveToolOutcome: (id: string, toolName: string, resolution: ToolOutcomeResolution,
    locator?: ToolApprovalPartLocator) => void = (): void => {};
  onAnswer: (id: string, answer: string, locator?: ToolApprovalPartLocator) => void = (): void => {};
  onToolPreview: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator) => void = (): void => {};
  subjectHash: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator) => string = (): string => '';
  onRunDetails: (kind: string, id: string, tools: UIMessagePartTool[]) => void = (): void => {};
  onDocument: (part: UIMessagePartDocument) => void = (): void => {};
  onDraft: (text: string) => void = (): void => {};
  onModifyImage: (url: string) => void = (): void => {};
  onSmartUiDraft: (nodeId: string, key: string) => void = (): void => {};
  onSubmitGenUiEvent: (payload: GenUiSubmissionPayload) => Promise<boolean> =
    (_payload: GenUiSubmissionPayload): Promise<boolean> => Promise.resolve(false);
  onSubmitGenUiLiveMessage: (text: string) => Promise<boolean> =
    (_text: string): Promise<boolean> => Promise.resolve(false);
  genUiReceiptFor: (sourceMessageId: string, surfaceId: string, revision: number) => GenUiEventReceipt | null =
    (_src: string, _sid: string, _rev: number): GenUiEventReceipt | null => null;
  onShowCompact: (messageId: string) => void = (): void => {};
  onSendSuggestion: (text: string) => void = (): void => {};
  onNavigate: (kind: string, id: string) => void = (): void => {};
  onOpenTurnDetails: (headline: string, tools: UIMessagePartTool[], reasoning: string[]) => void =
    (_h: string, _t: UIMessagePartTool[], _r: string[]): void => {};
  @Prop busyCloudCardKey: string = '';
  @Prop busyCloudCardAction: string = '';
  onApproveCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onRejectCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onReviseCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onOpenTaskCenter: () => void = (): void => {};
  @Prop highlightedMessageId: string = '';
  @Prop animatedReactionMessageIds: string[] = [];
  @ObjectLink cloudDialogue: ChatCloudDialogueSession;
  @Prop agentDisplayName: string = 'Amber';
  @Prop specialistBotEmoji: string = '';
  onLocateReplyTarget: (reply: MessageReplyTo) => boolean = (_r: MessageReplyTo): boolean => false;
  onToggleUserReaction: (row: MsgRow, emoji: string | null) => void = (_row: MsgRow, _e: string | null): void => {};
  onReactionAnimationConsumed: (messageId: string) => void = (_id: string): void => {};
  onRetryMinutes: (card: VoiceCallCardModel) => void = (_card: VoiceCallCardModel): void => {};
  onOpenVoiceCall: (card: VoiceCallCardModel) => void = (_card: VoiceCallCardModel): void => {};
  @Prop busyCrossDeviceCardId: string = '';
  onCrossDeviceCardAction: (action: CrossDeviceCardAction) => void = (_action: CrossDeviceCardAction): void => {};
  onVisibleRangeChanged: (start: number, end: number) => void = (_start: number, _end: number): void => {};

  private previewScrollChanged(scrolling: boolean): void {
    if (AppStorage.get<boolean>('threePreviewScrolling') !== scrolling) {
      AppStorage.setOrCreate<boolean>('threePreviewScrolling', scrolling);
    }
  }

  aboutToDisappear(): void { this.previewScrollChanged(false); }
  aboutToAppear(): void {
    this.syncSpacerState();
    this.timeline.scheduleDataSourceSync();
  }
  private syncTimelineItems(): void { this.timeline.scheduleDataSourceSync(); }
  private syncSpacerState(): void {
    this.timeline.setSpacerMetrics(this.topSpacerHeight, this.bottomSpacerHeight);
  }

  @Builder
  chatTimelineRows(): void {
    LazyForEach(this.timeline.dataSource, (item: ChatTimelineItem): void => {
      ListItem() {
        ChatTimelineMessageItem({
          item: item, timeline: this.timeline, presentation: this.presentation, smartUi: this.smartUi,
          favoriteNodeIds: this.favoriteNodeIds,
          onMessageCommand: this.onMessageCommand, onApprove: this.onApprove, onDeny: this.onDeny,
          onResolveToolOutcome: this.onResolveToolOutcome,
          onAnswer: this.onAnswer, onToolPreview: this.onToolPreview, subjectHash: this.subjectHash,
          onRunDetails: this.onRunDetails, onDocument: this.onDocument, onDraft: this.onDraft,
          onModifyImage: this.onModifyImage, onSmartUiDraft: this.onSmartUiDraft,
          onSubmitGenUiEvent: this.onSubmitGenUiEvent,
          onSubmitGenUiLiveMessage: this.onSubmitGenUiLiveMessage,
          genUiReceiptFor: this.genUiReceiptFor,
          onShowCompact: this.onShowCompact, onNavigate: this.onNavigate,
          onOpenTurnDetails: this.onOpenTurnDetails,
          busyCloudCardKey: this.busyCloudCardKey,
          busyCloudCardAction: this.busyCloudCardAction,
          onApproveCloudCard: this.onApproveCloudCard,
          onRejectCloudCard: this.onRejectCloudCard,
          onReviseCloudCard: this.onReviseCloudCard,
          onOpenTaskCenter: this.onOpenTaskCenter,
          highlightedMessageId: this.highlightedMessageId,
          animatedReactionMessageIds: this.animatedReactionMessageIds,
          canReactToMessage: this.cloudDialogue.canReactToMessageInCurrentMode(item.message),
          agentDisplayName: this.agentDisplayName,
          specialistBotEmoji: this.specialistBotEmoji,
          onLocateReplyTarget: this.onLocateReplyTarget,
          onToggleUserReaction: this.onToggleUserReaction,
          onReactionAnimationConsumed: this.onReactionAnimationConsumed,
          onRetryMinutes: this.onRetryMinutes,
          onOpenVoiceCall: this.onOpenVoiceCall,
          busyCrossDeviceCardId: this.busyCrossDeviceCardId,
          onCrossDeviceCardAction: this.onCrossDeviceCardAction,
        })
      }
    }, (item: ChatTimelineItem): string => item.key)
  }

  @Builder
  chatTimelineActiveTail(): void {
    if (this.presentation.waitingHeadline.length > 0) {
      ListItem() {
        ChatTurnProgressRow({ headline: this.presentation.waitingHeadline, statusKind: 'thinking', streaming: true })
      }
    }
  }

  @Builder
  chatTimelineTopInset(): void {
    if (this.topSpacerHeight > 0) {
      ListItem() { Column().width('100%').height(this.topSpacerHeight) }
    }
  }

  @Builder
  chatTimelineBottomInset(): void {
    if (this.bottomSpacerHeight > 0) {
      ListItem() {
        Column().width('100%').height(this.bottomSpacerHeight)
      }
    }
  }

  build(): void {
    Stack({ alignContent: Alignment.Top }) {
      InteractiveMessageTimeline({
        scroller: this.timeline.scroller,
        scrollInteractionEnabled: this.activeArtifactInteraction.length === 0,
        horizontalGutter: 20,
        topPadding: 0,
        bottomPadding: 0,
        cachedItems: 5,
        preserveVisibleContent: false,
        showOlderLoader: this.timeline.hasOlderTimeline,
        showDivider: false,
        showScrollBar: false,
        topSpacer: (): void => { this.chatTimelineTopInset(); },
        rows: (): void => { this.chatTimelineRows(); },
        activeTail: (): void => { this.chatTimelineActiveTail(); },
        hostTail: (): void => { this.chatTimelineBottomInset(); },
        onTimelineAppear: (): void => {
          this.previewScrollChanged(false);
          this.timeline.syncDataSource();
          this.timeline.listReady = true;
          if (this.timeline.initialScrollArmed) this.timeline.performInitialScroll();
        },
        onViewportHeightChange: (height: number): void => { this.timeline.listViewportHeight = height; },
        onReachStart: (): void => { this.timeline.loadOlderTimeline(); },
        onVisibleRangeChange: (start: number, end: number): void => {
          this.timeline.firstVisibleListIndex = start;
          this.timeline.lastVisibleListIndex = end;
          this.onVisibleRangeChanged(start, end);
        },
        onTimelineTouch: (event: TouchEvent): void => {
          if (event.type === TouchType.Down) {
            this.timeline.cancelPrependRestore();
            this.timeline.userTouchActive = true;
            this.timeline.nativeFollow?.cancel();
          }
          if (event.type === TouchType.Up || event.type === TouchType.Cancel) {
            this.timeline.userTouchActive = false;
            this.timeline.finishTimelineTouch();
            if (this.timeline.generationEndScrollPending) this.timeline.reconcileAtEnd();
            if (this.timeline.followMode !== 'paused') this.timeline.requestNativeFollow();
          }
        },
        onTimelineWillScroll: (offset: number, _state: ScrollState, source: ScrollSource): void => {
          if (offset !== 0) this.previewScrollChanged(true);
          if (offset !== 0 && (source === ScrollSource.DRAG || source === ScrollSource.FLING)) {
            this.timeline.beginUserTimelineScroll();
            this.timeline.nativeFollow?.cancel();
            this.timeline.programmaticScrollPending = false;
            this.timeline.showScrollNavigation();
          }
        },
        onTimelineScroll: (_scrollOffset: number, scrollState: ScrollState): void => {
          if (this.timeline.programmaticScrollPending && scrollState === ScrollState.Idle) {
            this.timeline.programmaticScrollPending = false;
          } else if ((scrollState === ScrollState.Scroll || scrollState === ScrollState.Fling) &&
            (this.timeline.userTouchActive ||
              (!this.timeline.programmaticScrollPending && !this.timeline.nativeFollow?.isRunning()))) {
            this.timeline.handleUserScroll(this.timeline.isGenerationActive());
          }
        },
        onTimelineScrollStop: (): void => {
          this.previewScrollChanged(false);
          this.timeline.programmaticScrollPending = false;
          this.timeline.finishUserTimelineScroll();
          this.timeline.reconcileAtEnd();
        },
      })

      if (this.timeline.scrollNavigationVisible && this.timeline.jumpButtonVisible && this.timeline.showMessageJumper) {
        Stack() {
          Icon({ name: 'arrow_down_to_line', iconSize: 20, color: INK })
        }
        .width(40).height(40)
        .position(this.presentation.displaySettings.messageJumperOnLeft
          ? { left: 20, bottom: this.timeline.floatingControlsBottom() + this.bottomSpacerHeight }
          : { right: 20, bottom: this.timeline.floatingControlsBottom() + this.bottomSpacerHeight })
        .backgroundColor(SURFACE2)
        .borderRadius(20)
        .border({ width: 1, color: LINE })
        .shadow({ radius: 8, color: '#33000000', offsetY: 2 })
        .alignContent(Alignment.Center)
        .onClick((): void => { this.timeline.jumpToBottom(); })
        .accessibilityText('回到消息底部')
        .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: 8 }))
          .animation({ duration: MOTION_OVERLAY, curve: Curve.EaseOut }))
      }

      // 回到顶部：只在用户滚动时短暂显示，避开建议与跳底按钮。
      if (this.timeline.scrollNavigationVisible && this.timeline.showMessageJumper && this.timeline.jumpToTopVisible) {
        Stack() {
          Icon({ name: 'arrow_up', iconSize: 20, color: INK })
        }
        .width(40).height(40)
        .position(this.presentation.displaySettings.messageJumperOnLeft
          ? { left: 20, bottom: this.timeline.floatingControlsBottom() + this.bottomSpacerHeight + (this.timeline.jumpButtonVisible ? 48 : 0) }
          : { right: 20, bottom: this.timeline.floatingControlsBottom() + this.bottomSpacerHeight + (this.timeline.jumpButtonVisible ? 48 : 0) })
        .backgroundColor(SURFACE2)
        .borderRadius(20)
        .border({ width: 1, color: LINE })
        .shadow({ radius: 8, color: '#33000000', offsetY: 2 })
        .alignContent(Alignment.Center)
        .onClick((): void => {
          this.timeline.followMode = 'paused';
          this.timeline.atBottomApprox = false;
          this.timeline.cancelPrependRestore();
          this.timeline.nativeFollow?.cancel();
          this.timeline.beginProgrammaticScroll();
          this.timeline.scroller.scrollEdge(Edge.Top);
        })
        .accessibilityText('回到消息顶部')
        .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: 8 }))
          .animation({ duration: MOTION_OVERLAY, curve: Curve.EaseOut }))
      }

    }.width('100%').height('100%')
  }
}
