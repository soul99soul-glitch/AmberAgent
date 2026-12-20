// AgentMessageRow — chat/novel 共用的完整 agent 消息行。
// host 通过静态 capabilities 决定可交互入口，并用具名 hostFooter slot 注入宿主尾部。

import { MOTION_OVERLAY, INK, INK3, SURFACE, SURFACE2, USER_BG, USER_INK, ACCENT, accentSoftBg, LINE } from '../design/tokens.ets';
import type {
  AskUserQuestion, MessagePartBlock, MessageReplyTo, ReasoningCardState, SubAgentTaskStep, ThinkingStep, UIMessage, UIMessagePart,
  UIMessagePartDocument, UIMessagePartReasoning, UIMessagePartTool,
} from '@amber/chat-domain';
import {
  ASK_USER_TOOL_NAME, buildAskUserAnswerPayload, groupMessageParts, mightContainMiniApp,
  miniAppStatusProjection, parseAskUserQuestions, parseIncomingDeviceSourceName, streamToolIndex, stripInternalCloudMessageSuffix,
  isProcessScreenshot, isProcessScreenCard, isToolScreenFileCard, readHandoffCardPayload, getReturnResultTimingGate,
  subAgentStatusFromTools, hasTopLevelGenUiOrWidgetFence,
} from '@amber/chat-domain';
import type { UIMessagePartCrossDeviceCard } from '@amber/chat-domain';
import { CrossDeviceCardView, type CrossDeviceCardAction } from './CrossDeviceCardView.ets';
import {
  committedSegmentedReplyPrefix,
  splitCommittedSegmentedAssistantBubbles,
  splitExplicitAssistantBubbles,
  stripAssistantBubbleSplitMarkers,
} from '../platform_impl/chat/AssistantBubbleSplit.ets';
import type { ToolApprovalPartLocator, UIMessagePartMiniApp, ToolOutcomeResolution } from '@amber/chat-domain';
import { MarkdownText } from './MarkdownText.ets';
import { ChatMessageReasoning } from './ChatMessageReasoning.ets';
import { ChatMessageTools } from './ChatMessageTools.ets';
import { JevApprovalFacts } from './JevApprovalFacts.ets';
import { ChatMessageAskUserStep } from './ChatMessageAskUserStep.ets';
import { recipeAskUserPart } from './RecipeApprovalSummary.ets';
import { pluginAskUserPart } from './PluginApprovalSummary.ets';
import { ChatMessageAvatar } from './ChatMessageAvatar.ets';
import { ChatTurnProgressRow } from './chat/ChatTurnProgressRow.ets';
import { ChatMessageSubAgentStep } from './ChatMessageSubAgentStep.ets';
import { SubAgentReturnStackCapsule } from './SubAgentResultCard.ets';
import { ChatMessageCouncilStep } from './ChatMessageCouncilStep.ets';
import { WidgetMessageContent } from './WidgetMessageContent.ets';
import { GENUI_LIVE_ARKWEB_RELEASED } from '../platform_impl/GenUiLivePool.ets';
import { parseResponseContent, applySvgValidation, declaredResponseContentIds } from '@amber/chat-domain';
import type {
  SmartUiDocument, SmartUiDraftSource, SmartUiScalar, SmartUiStateAccessor, SmartUiStateValue,
  SmartUiWeatherProjection, VisualArtifact, CloudDialogueCardModel,
  GenUiEventReceipt, GenUiSubmissionPayload, GenUiSurfaceSnapshot, JsonObject,
} from '@amber/chat-domain';
import {
  GENUI_MODE_LIVE, GENUI_MODE_NATIVE, readCloudDialogueCardFromMetadata,
  readGenUiSurfaceRawFromMetadata, validatePersistedGenUiSurface,
} from '@amber/chat-domain';
import { GenUiNativeSurface } from './GenUiNativeSurface.ets';
import { GenUiLiveSurface } from './GenUiLiveSurface.ets';
import { ChatMessageActionFooter, resolveActionFooterMode } from './ChatMessageActionFooter.ets';
import { ContentAttachmentChip, urlBasename } from './ContentAttachmentChip.ets';
import { MiniAppChatCard } from './MiniAppChatCard.ets';
import { CloudDialogueSmartCard } from './CloudDialogueSmartCard.ets';
import { UIAvatar } from './UIAvatar.ets';
import { ChatUserBubble } from './ChatUserBubble.ets';
import { ImagePreviewDialog } from './ui/ImagePreviewDialog.ets';
import { MediaImage } from './MediaImage.ets';
import { Icon } from './ui/Icon.ets';
import { MessageVideoCard } from './MessageVideoCard.ets';
import { MessageAudioCard } from './MessageAudioCard.ets';
import { MessageRowViewState } from './MessageRowViewState.ets';
import { MessageReactionBadges, MessageReplyQuoteCard } from './chat/MessageInteractionParts.ets';

const EMPTY_SMART_UI_ACCESSOR: SmartUiStateAccessor = {
  get: (_sourceKey: string, _stateId: string): SmartUiScalar | undefined => undefined,
  set: (_sourceKey: string, _stateId: string, _value: SmartUiScalar): void => {},
};

interface MessageSvgValidation {
  partIndex: number;
  start: number;
  id: string;
  snapshot: string;
  ok: boolean;
  error: string;
}

interface MessageResponseText {
  partIndex: number;
  text: string;
}

interface MessageResponseProjection {
  messageId: string;
  streaming: boolean;
  texts: MessageResponseText[];
  assets: VisualArtifact[];
  declaredIds: string[];
}

export interface AgentMessageRowHostCapabilities {
  copy: boolean;
  fork: boolean;
  branchSwitch: boolean;
  edit: boolean;
  regenerate: boolean;
  favorite: boolean;
  openActions: boolean;
  approveTool: boolean;
  denyTool: boolean;
  answerTool: boolean;
  openToolPreview: boolean;
  openSubAgentRun: boolean;
  openCouncilRun?: boolean;
  runMiniApp: boolean;
  modifyMiniApp: boolean;
  openMiniAppList: boolean;
  // F44:文档附件是否可打开(宿主提供真实 open 路径时置 true)
  openDocument: boolean;
}

export const NO_AGENT_MESSAGE_ROW_CAPABILITIES: AgentMessageRowHostCapabilities = {
  copy: false,
  fork: false,
  branchSwitch: false,
  edit: false,
  regenerate: false,
  favorite: false,
  openActions: false,
  approveTool: false,
  denyTool: false,
  answerTool: false,
  openToolPreview: false,
  openSubAgentRun: false,
  runMiniApp: false,
  modifyMiniApp: false,
  openMiniAppList: false,
  openDocument: false,
};

@Component
struct ParagraphBubbleCard {
  @StorageProp('themeEpoch') themeEpoch: number = 0;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  viewState: MessageRowViewState | null = null;
  @Prop content: string = '';
  @Prop fontSize: number = 15;
  @Prop chatFontFamily: string = 'DEFAULT';
  @Prop enableLatexRendering: boolean = true;
  @Prop codeBlockAutoCollapse: boolean = false;
  @Prop showLineNumbers: boolean = false;
  @Prop streamKey: string = '';
  @Prop revealKey: string = '';
  @Prop animateReveal: boolean = false;
  @Prop conversationId: string = '';
  @Prop trackRevealForTimingGate: boolean = false;
  onVisibleGrow: () => void = (): void => {};

  @State private revealOpacity: number = 1;
  @State private revealOffsetY: number = 0;
  @State private revealScale: number = 1;
  private shouldAnimateReveal: boolean = false;
  private revealTimer: number = -1;
  private revealLeaseId: number = 0;

  private markBubbleRevealed(): void {
    if (this.viewState !== null && this.revealKey.length > 0) {
      this.viewState.revealedBubbleKeys.add(this.revealKey);
    }
  }

  private finishRevealLease(): void {
    if (this.revealLeaseId > 0 && this.conversationId.length > 0) {
      const leaseId: number = this.revealLeaseId;
      this.revealLeaseId = 0;
      getReturnResultTimingGate().endBubbleReveal(this.conversationId, leaseId);
    }
  }

  aboutToAppear(): void {
    const alreadyRevealed: boolean = this.viewState !== null && this.revealKey.length > 0
      && this.viewState.revealedBubbleKeys.has(this.revealKey);
    this.shouldAnimateReveal = this.animateReveal && !this.reduceMotion && !alreadyRevealed;
    if (this.shouldAnimateReveal) {
      this.revealOpacity = 0;
      this.revealOffsetY = 16;
      this.revealScale = 0.97;
      if (this.trackRevealForTimingGate && this.conversationId.length > 0) {
        this.revealLeaseId = getReturnResultTimingGate().beginBubbleReveal(this.conversationId);
      }
    } else {
      this.revealOpacity = 1;
      this.revealOffsetY = 0;
      this.revealScale = 1;
      this.markBubbleRevealed();
    }
  }

  aboutToDisappear(): void {
    if (this.revealTimer !== -1) {
      clearTimeout(this.revealTimer);
      this.revealTimer = -1;
    }
    this.finishRevealLease();
  }

  build(): void {
    Column() {
      MarkdownText({
        viewState: this.viewState,
        content: this.content,
        fontSize: this.fontSize,
        fontColor: INK,
        fillWidth: false,
        streaming: false,
        chatFontFamily: this.chatFontFamily,
        enableLatexRendering: this.enableLatexRendering,
        codeBlockAutoCollapse: this.codeBlockAutoCollapse,
        showLineNumbers: this.showLineNumbers,
        streamKey: this.streamKey,
        onVisibleGrow: (): void => { this.onVisibleGrow(); },
      })
    }
    .enabled(this.themeEpoch >= 0)
    .alignItems(HorizontalAlign.Start)
    .constraintSize({ maxWidth: '92%' })
    .padding({ left: 14, right: 14, top: 10, bottom: 10 })
    .backgroundColor(SURFACE)
    .border({ width: 0.75, color: LINE })
    .borderRadius(18)
    .opacity(this.revealOpacity)
    .translate({ y: this.revealOffsetY })
    .scale({ x: this.revealScale, y: this.revealScale, centerX: '0%', centerY: '50%' })
    .onAppear((): void => {
      if (this.revealTimer !== -1) return;
      if (!this.shouldAnimateReveal || this.reduceMotion) {
        this.markBubbleRevealed();
        this.finishRevealLease();
        return;
      }
      this.shouldAnimateReveal = false;
      this.markBubbleRevealed();
      // 延迟一帧确保首帧 opacity=0 已提交到合成器，再执行 520ms 柔和淡入上浮
      this.revealTimer = setTimeout((): void => {
        this.revealTimer = -1;
        this.getUIContext().animateTo({
          duration: 520,
          curve: Curve.EaseOut,
          onFinish: (): void => { this.finishRevealLease(); },
        }, (): void => {
          this.revealOpacity = 1;
          this.revealOffsetY = 0;
          this.revealScale = 1;
        });
      }, 16);
    })
  }
}

@Component
export struct AgentMessageRow {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('darkMode') darkMode: boolean = false;
  @Prop @Watch('onMessageChanged') message: UIMessage;
  viewState: MessageRowViewState | null = null;
  @Prop capabilities: AgentMessageRowHostCapabilities = NO_AGENT_MESSAGE_ROW_CAPABILITIES;
  @Prop branchCount: number = 1;
  @Prop selectIndex: number = 0;
  @Prop isLastAssistant: boolean = false;
  // D-053:本行是否属于活动流式尾部(reasoning loading 判定;
  //   Android messageLoading 语义,流式尾/regen 预览传 true)
  @Prop @Watch('onStreamingChange') streaming: boolean = false;
  // generationActive 与网络文本增量分离：reasoning/tool loading 跟随前者，
  // Markdown reveal 只在真实 live text delta 时启用，避免 one-shot 假流式。
  @Prop textDeltasLive: boolean = true;
  @Prop autoCloseThinking: boolean = true;
  // 显示与字体设置:思考内容总开关(关闭时隐藏 reasoning 步骤)
  @Prop showThinkingContent: boolean = true;
  // F16:显示设置消费(默认值 == 当前渲染行为,不改变既有外观)
  @Prop showAssistantBubble: boolean = false;
  @Prop paragraphBubbleMode: boolean = false;
  @Prop showModelName: boolean = true;
  @Prop showModelIcon: boolean = false;
  // D0-4:用户头像(DisplaySetting.showUserAvatar;默认 false = 1:1 原型无抬头)
  @Prop showUserAvatar: boolean = false;
  @Prop userAvatar: string = '';
  @Prop userNickname: string = '';
  @Prop fontSizeRatio: number = 1.0;
  @Prop codeBlockAutoCollapse: boolean = false;
  @Prop showLineNumbers: boolean = false;
  // 聊天字体族(DisplaySetting.chatFontFamily 三选,传递 MarkdownText)
  @Prop chatFontFamily: string = 'DEFAULT';
  // LaTeX 渲染开关(DisplaySetting.enableLatexRendering,传递 MarkdownText)
  @Prop enableLatexRendering: boolean = true;
  @Prop enableGenerativeWidgets: boolean = true;
  @Prop smartUiConversationId: string = '';
  @Prop smartUiNodeId: string = '';
  @Prop smartUiStateAccessor: SmartUiStateAccessor = EMPTY_SMART_UI_ACCESSOR;
  @Prop smartUiStateRevision: number = 0;
  @Prop smartUiProjections: SmartUiWeatherProjection[] = [];
  smartUiValuesFor: (sourceKey: string) => SmartUiStateValue[] = (_sourceKey: string): SmartUiStateValue[] => [];
  @State svgValidationResults: MessageSvgValidation[] = [];
  // 同一 message id 可同时出现在已提交行与工具续跑预览中；预览使用独立键命名空间。
  @Prop streamKeyTag: string = '';
  onSwitch: (idx: number) => void = (_idx: number): void => {};
  onRegenerate: () => void = (): void => {};
  onEdit: () => void = (): void => {};
  onOpenActions: () => void = (): void => {};
  onFork: () => void = (): void => {};
  // D-057/R08:工具审批回调(toolCallId + 可选精确 locator;旧调用只传 id)
  onApproveTool: (toolCallId: string, locator?: ToolApprovalPartLocator) => void =
    (_id: string, _loc?: ToolApprovalPartLocator): void => {};
  onDenyTool: (toolCallId: string, locator?: ToolApprovalPartLocator) => void =
    (_id: string, _loc?: ToolApprovalPartLocator): void => {};
  onResolveToolOutcome: (toolCallId: string, toolName: string, resolution: ToolOutcomeResolution,
    locator?: ToolApprovalPartLocator) => void =
    (_id: string, _name: string, _res: ToolOutcomeResolution, _loc?: ToolApprovalPartLocator): void => {};
  // D-105/R08:ask_user 应答回调(ChatMessageAskUserStep.kt onToolAnswer)
  onAnswerTool: (toolCallId: string, answer: string, locator?: ToolApprovalPartLocator) => void =
    (_id: string, _a: string, _loc?: ToolApprovalPartLocator): void => {};
  onOpenSubAgentRun: (runId: string, tools: UIMessagePartTool[]) => void =
    (_id: string, _t: UIMessagePartTool[]): void => {};
  onSubAgentResultToggle: () => void = (): void => {};
  onCopy: () => void = (): void => {};
  @Prop isFavorite: boolean = false;
  onFavorite: (text: string) => void = (_t: string): void => {};
  onOpenToolPreview: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator) => void =
    (_p: UIMessagePartTool, _l?: ToolApprovalPartLocator): void => {};
  jevSubjectHashForPart: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator) => string =
    (_p: UIMessagePartTool, _l?: ToolApprovalPartLocator): string => '';
  // generate_image 修改回调(edit 流程,宿主 ChatPage 注入)
  onModifyGeneratedImage: (url: string) => void = (_url: string): void => {};
  onWidgetAction: (prompt: string) => void = (_prompt: string): void => {};
  onSubmitGenUiEvent: (payload: GenUiSubmissionPayload) => Promise<boolean> =
    (_payload: GenUiSubmissionPayload): Promise<boolean> => Promise.resolve(false);
  onSubmitGenUiLiveMessage: (text: string) => Promise<boolean> =
    (_text: string): Promise<boolean> => Promise.resolve(false);
  genUiReceiptFor: (sourceMessageId: string, surfaceId: string, revision: number) => GenUiEventReceipt | null =
    (_src: string, _sid: string, _rev: number): GenUiEventReceipt | null => null;
  onSmartUiStateChange: (sourceKey: string, stateId: string, value: SmartUiScalar) => void =
    (_sourceKey: string, _stateId: string, _value: SmartUiScalar): void => {};
  onSmartUiDraft: (nodeId: string, sourceKey: string) => void = (_nodeId: string, _sourceKey: string): void => {};
  onSmartUiAssetView: (messageId: string, partIndex: number, ref: string, sourceStart: number) => void =
    (_messageId: string, _partIndex: number, _ref: string, _sourceStart: number): void => {};
  onSmartUiSourceReplaced: (sourcePrefix: string) => void = (_sourcePrefix: string): void => {};
  onSmartUiDocument: (sourceKey: string, document: SmartUiDocument, streaming: boolean,
    source: SmartUiDraftSource, complete: boolean) => void =
    (_sourceKey: string, _document: SmartUiDocument, _streaming: boolean,
      _source: SmartUiDraftSource, _complete: boolean): void => {};
  onSmartUiAssetArea: (partIndex: number, ref: string, sourceStart: number, area: Area) => void =
    (_partIndex: number, _ref: string, _sourceStart: number, _area: Area): void => {};
  onOpenCouncilRun: (runId: string, tools: UIMessagePartTool[]) => void =
    (_runId: string, _tools: UIMessagePartTool[]): void => {};
  // F44:文档附件打开(宿主未提供路径时 capabilities.openDocument=false → 纯展示)
  onOpenDocument: (part: UIMessagePartDocument) => void = (_p: UIMessagePartDocument): void => {};
  // P3:可见文本增长回调(逐字 reveal / 终态 drain 推进时触发;冒泡到 ChatPage
  //   复用既有 followStreamingUpdate,不新建第二套滚动状态机)
  onTextGrow: () => void = (): void => {};
  // MiniApp:卡片回调冒泡(onRun 进 Runner;onModify 组装修订 prompt 回填输入框;
  //   onOpenList 进列表页 — 均在 host 层实现,AgentMessageRow 仅透传)
  onRunMiniApp: (appId: string) => void = (_appId: string): void => {};
  onModifyMiniApp: (prompt: string) => void = (_prompt: string): void => {};
  onOpenMiniAppList: () => void = (): void => {};
  @Prop busyCloudCardKey: string = '';
  @Prop busyCloudCardAction: string = '';
  onApproveCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onRejectCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onReviseCloudCard: (card: CloudDialogueCardModel) => void = (_card: CloudDialogueCardModel): void => {};
  onOpenTaskCenter: () => void = (): void => {};
  @Prop busyCrossDeviceCardId: string = '';
  onCrossDeviceCardAction: (action: CrossDeviceCardAction) => void = (_action: CrossDeviceCardAction): void => {};
  @Prop highlighted: boolean = false;
  @Prop animateReaction: boolean = false;
  @Prop canReact: boolean = true;
  @Prop agentDisplayName: string = 'Amber';
  @Prop specialistBotEmoji: string = '';
  onLocateReplyTarget: (reply: MessageReplyTo) => boolean = (_r: MessageReplyTo): boolean => false;
  onToggleUserReaction: (emoji: string | null) => void = (_e: string | null): void => {};
  onReactionAnimationConsumed: () => void = (): void => {};
  @BuilderParam hostHeader: () => void;
  @BuilderParam hostFooter: () => void;
  // D-053:reasoning 卡片态(part 下标 → 用户显式选择;未选走默认迁移)
  @State reasoningStates: Record<string, string> = {};
  private cachedBlocks: MessagePartBlock[] | null = null;
  private cachedResponseProjection: MessageResponseProjection | null = null;
  // D-105:ask_user 草稿态(题 id → 文本/单选值;:102;题 id → 多选集;:104)
  @State askAnswers: Record<string, string> = {};
  @State askMultiAnswers: Record<string, string[]> = {};
  // MiniApp 流式原文在终态 transformer 替换 text part 后仍供同一卡片继续渲染。
  @State lastMiniAppStreamText: string = '';
  private lastMiniAppStreamMessageId: string = '';
  // D-053:本会话内见过流式(Android sawStreamingMessage:123 —
  //   流式结束后保持 Preview 不自动折叠)
  @State sawStream: boolean = false;
  // 1:1 原型 fadeRise .22s ease-out:行入场 opacity 0→1 + translateY 6→0
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  @Prop animateEntrance: boolean = true;
  @Prop isAssistantContinuation: boolean = false;
  @Prop turnRole: string = 'none';
  @Prop isTurnTail: boolean = false;
  @Prop standaloneToolIds: string[] = [];
  @Prop processScreenshotUrls: string[] = [];
  @Prop hiddenScreenFileIds: string[] = [];
  @Prop turnHeadline: string = '';
  @Prop turnStatusKind: string = 'completed';
  @Prop turnStepCount: number = 0;
  @Prop turnHasError: boolean = false;
  @Prop tailTurnHeadline: string = '';
  @Prop tailTurnStatusKind: string = 'completed';
  @Prop tailTurnStepCount: number = 0;
  @Prop tailTurnHasError: boolean = false;
  onOpenTurnDetails: () => void = (): void => {};
  onOpenTailTurnDetails: () => void = (): void => {};
  @State enterOpacity: number = 0;
  @State enterY: number = 6;
  @State imagePreviewOpen: boolean = false;
  @State imagePreviewUrls: string[] = [];
  @State imagePreviewIndex: number = 0;
  @State private screenshotsExpanded: boolean = false;

  private openImagePreview(url: string, gallery?: string[]): void {
    const urls: string[] = [];
    if (gallery !== undefined) {
      for (const imageUrl of gallery) urls.push(imageUrl);
    } else {
      for (const part of this.message.parts) {
        if (part.type === 'image') urls.push(part.url);
      }
    }
    if (!urls.includes(url)) urls.push(url);
    this.imagePreviewUrls = urls;
    this.imagePreviewIndex = Math.max(0, urls.indexOf(url));
    this.imagePreviewOpen = true;
  }

  @Builder
  private MessageImagePreview(): void {
    Column() {
      ImagePreviewDialog({ images: this.imagePreviewUrls, initialIndex: this.imagePreviewIndex,
        onDismiss: (): void => { this.imagePreviewOpen = false; } })
    }.width('100%').height('100%')
  }

  @Builder
  private ProcessScreenshotGroup(): void {
    Column({ space: 4 }) {
      Row({ space: 8 }) {
        Icon({ name: 'ph_imageSquare', iconSize: 15, color: INK3 })
        Text(this.processScreenshotUrls.length > 1 ? `过程截图 · ${this.processScreenshotUrls.length} 张` : '过程截图')
          .fontSize(13).fontColor(INK)
        Icon({ name: 'chevron_down', iconSize: 12, color: INK3 })
          .rotate({ angle: this.screenshotsExpanded ? 180 : 0 })
      }
      .height(40)
      .padding({ left: 12, right: 12 })
      .borderRadius(10)
      .backgroundColor(SURFACE2)
      .alignItems(VerticalAlign.Center)
      .accessibilityText(this.screenshotsExpanded ? '收起过程截图' : '展开过程截图')
      .onClick((): void => { this.screenshotsExpanded = !this.screenshotsExpanded; })

      if (this.screenshotsExpanded) {
        ForEach(this.processScreenshotUrls, (url: string): void => {
          MediaImage({
            url, frameWidth: 160, frameHeight: 168, radius: 8,
            onOpen: (selected: string): void => { this.openImagePreview(selected, this.processScreenshotUrls); },
          })
        }, (url: string): string => url)
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .margin({ bottom: 4 })
  }

  private shouldRenderCrossDeviceCard(card: UIMessagePartCrossDeviceCard): boolean {
    return !isToolScreenFileCard(card) && !this.hiddenScreenFileIds.includes(card.cardId)
      && (this.turnRole === 'none' || !isProcessScreenCard(card));
  }

  private hasOnlyHiddenScreenFiles(): boolean {
    return this.message.role === 'assistant' && this.processScreenshotUrls.length === 0 && this.message.parts.length > 0
      && this.message.parts.every((part: UIMessagePart): boolean =>
        part.type === 'crossDeviceCard' && part.kind === 'file' && !this.shouldRenderCrossDeviceCard(part));
  }

  aboutToAppear(): void {
    this.restoreViewState();
    if (this.streaming) this.sawStream = true;
    if (this.viewState !== null) this.viewState.sawStream = this.sawStream;
  }

  aboutToDisappear(): void {
    this.saveViewState();
  }

  private restoreViewState(): void {
    const state: MessageRowViewState | null = this.viewState;
    if (state === null) return;
    this.reasoningStates = MessageRowViewState.copyTextValues(state.reasoningStates);
    this.askAnswers = MessageRowViewState.copyTextValues(state.askAnswers);
    this.askMultiAnswers = MessageRowViewState.copySelections(state.askMultiAnswers);
    this.sawStream = state.sawStream;
    this.lastMiniAppStreamText = state.lastMiniAppStreamText;
    this.lastMiniAppStreamMessageId = state.lastMiniAppStreamMessageId;
  }

  private saveViewState(): void {
    const state: MessageRowViewState | null = this.viewState;
    if (state === null) return;
    state.reasoningStates = MessageRowViewState.copyTextValues(this.reasoningStates);
    state.askAnswers = MessageRowViewState.copyTextValues(this.askAnswers);
    state.askMultiAnswers = MessageRowViewState.copySelections(this.askMultiAnswers);
    state.sawStream = this.sawStream;
    state.lastMiniAppStreamText = this.lastMiniAppStreamText;
    state.lastMiniAppStreamMessageId = this.lastMiniAppStreamMessageId;
  }

  private onMessageChanged(): void {
    this.cachedBlocks = null;
    this.captureMiniAppStreamText();
  }

  private onStreamingChange(_propName: string): void {
    if (this.streaming) {
      this.sawStream = true;
      if (this.viewState !== null) this.viewState.sawStream = true;
      this.captureMiniAppStreamText();
    }
  }

  private captureMiniAppStreamText(): void {
    if (this.lastMiniAppStreamMessageId !== this.message.id) {
      this.lastMiniAppStreamMessageId = this.message.id;
      this.lastMiniAppStreamText = '';
    }
    for (let index: number = this.message.parts.length - 1; index >= 0; index--) {
      const part: UIMessagePart = this.message.parts[index];
      if (part.type === 'text' && mightContainMiniApp(part.text)) {
        this.lastMiniAppStreamText = part.text;
        if (this.viewState !== null) {
          this.viewState.lastMiniAppStreamText = this.lastMiniAppStreamText;
          this.viewState.lastMiniAppStreamMessageId = this.lastMiniAppStreamMessageId;
        }
        return;
      }
    }
  }

  // loading = messageLoading && finishedAt == null(ChatMessageReasoning.kt:107)
  private reasoningLoading(p: UIMessagePartReasoning): boolean {
    return this.streaming && p.finishedAt === null;
  }

  // 纯文本:text part 拼接 + 剥离分条标记 + 去 **/`(收藏等用途)
  private plainText(): string {
    let s: string = '';
    for (const p of this.message.parts) {
      if (p.type === 'text') s += p.text;
    }
    const cleaned: string = this.message.role === 'assistant' ? stripAssistantBubbleSplitMarkers(s) : s;
    return cleaned.replace(/\*\*([^*]+)\*\*/g, '$1').replace(/`([^`]+)`/g, '$1');
  }

  // :952-960 已拒绝展示:'已拒绝' + 非空白 reason → ': reason'(红色;
  //   chat_message_tool_denied zh 逐字,冒号为 ASCII ': ')
  private deniedLabel(t: UIMessagePartTool): string {
    if (t.approvalState.type !== 'denied') return '';
    const reason: string = t.approvalState.reason;
    return reason.trim().length > 0 ? `已拒绝: ${reason}` : '已拒绝';
  }

  private packageAskUserPart(t: UIMessagePartTool): UIMessagePartTool | null {
    return recipeAskUserPart(t) ?? pluginAskUserPart(t);
  }

  private askQuestionsOf(t: UIMessagePartTool): AskUserQuestion[] {
    return parseAskUserQuestions((this.packageAskUserPart(t) ?? t).input);
  }

  // R08:partIndex 必须是原 message.parts 索引。先 indexOf 原数组;
  //   group 复制体不在原数组时,仅用 metadata stream_tool_index 作为**匹配键**
  //   在原 parts 中唯一查找,取该候选的真实 parts 下标;不唯一则拒歧义不传。
  //   (streamToolIndex 是流内工具序号,可能与 parts 下标不同,不能直接当 partIndex)
  private locatorFor(t: UIMessagePartTool): ToolApprovalPartLocator | undefined {
    const index: number = this.message.parts.indexOf(t);
    if (index >= 0) return { messageId: this.message.id, partIndex: index };
    const sidx: number | null = streamToolIndex(t);
    if (sidx === null) return undefined;
    let found: number = -1;
    let count: number = 0;
    for (let i: number = 0; i < this.message.parts.length; i++) {
      const p = this.message.parts[i];
      if (p.type === 'tool' && streamToolIndex(p as UIMessagePartTool) === sidx) {
        if (found < 0) found = i;
        count++;
      }
    }
    if (count !== 1) return undefined;
    return { messageId: this.message.id, partIndex: found };
  }

  private setAskAnswer(qid: string, value: string): void {
    const copy: Record<string, string> = {};
    const keys: string[] = Object.keys(this.askAnswers);
    for (const k of keys) copy[k] = this.askAnswers[k];
    copy[qid] = value;
    this.askAnswers = copy;
    this.saveViewState();
  }

  private toggleAskMulti(qid: string, option: string): void {
    const copy: Record<string, string[]> = {};
    const keys: string[] = Object.keys(this.askMultiAnswers);
    for (const k of keys) copy[k] = this.askMultiAnswers[k].slice();
    const cur: string[] = copy[qid] !== undefined ? copy[qid] : [];
    const idx: number = cur.indexOf(option);
    if (idx >= 0) cur.splice(idx, 1);
    else cur.push(option);
    copy[qid] = cur;
    this.askMultiAnswers = copy;
    this.saveViewState();
  }

  private clearAskDrafts(): void {
    this.askAnswers = {};
    this.askMultiAnswers = {};
    this.saveViewState();
  }

  private submitAskAnswers(t: UIMessagePartTool): void {
    const qs: AskUserQuestion[] = this.askQuestionsOf(t);
    this.onAnswerTool(t.toolCallId,
      buildAskUserAnswerPayload(qs, this.askAnswers, this.askMultiAnswers),
      this.locatorFor(t));
  }

  private reasoningStateAt(idx: string): ReasoningCardState {
    const s: string | undefined = this.reasoningStates[idx];
    if (s === 'collapsed' || s === 'preview' || s === 'expanded') return s as ReasoningCardState;
    return (this.streaming || !this.autoCloseThinking) ? 'expanded' : 'collapsed';
  }

  private toggleReasoning(idx: string): void {
    const cur: ReasoningCardState = this.reasoningStateAt(idx);
    const next: ReasoningCardState = cur === 'collapsed' ? 'expanded' : 'collapsed';
    const copy: Record<string, string> = {};
    const keys: string[] = Object.keys(this.reasoningStates);
    for (const k of keys) copy[k] = this.reasoningStates[k];
    copy[idx] = next;
    this.reasoningStates = copy;
    this.saveViewState();
  }

  private autoCollapseReasoning(idx: string): void {
    if (this.reasoningStates[idx] !== undefined || this.reasoningStateAt(idx) !== 'expanded') return;
    const copy: Record<string, string> = {};
    const keys: string[] = Object.keys(this.reasoningStates);
    for (const k of keys) copy[k] = this.reasoningStates[k];
    copy[idx] = 'collapsed';
    this.reasoningStates = copy;
    this.saveViewState();
  }

  private thinkingStepsAt(bi: number): ThinkingStep[] {
    const block: MessagePartBlock = this.getBlocks()[bi];
    return (block as Record<string, Object>)['steps'] as ThinkingStep[];
  }

  private reasoningPartAt(bi: number, si: number): UIMessagePartReasoning {
    return (this.thinkingStepsAt(bi)[si] as Record<string, Object>)['reasoning'] as UIMessagePartReasoning;
  }

  // 稳定 ForEach key 保留 builder；工具属性和交互读取当前快照。
  private toolPartAt(bi: number, si: number): UIMessagePartTool {
    return (this.thinkingStepsAt(bi)[si] as Record<string, Object>)['tool'] as UIMessagePartTool;
  }

  private getBlocks(): MessagePartBlock[] {
    // Read on cache hits too: each existing Builder must retain its V1 dependency.
    const parts: UIMessagePart[] = this.message.parts;
    if (this.cachedBlocks === null) this.cachedBlocks = groupMessageParts(parts);
    return this.cachedBlocks;
  }

  // F16:字号比例应用到消息正文(默认 1.0 → 15,与既有渲染一致)
  private bodyFontSize(): number {
    const scaled: number = 15 * this.fontSizeRatio;
    return Math.round(scaled * 10) / 10;
  }

  private isLastTextBlock(blocks: MessagePartBlock[], index: number): boolean {
    for (let i: number = blocks.length - 1; i >= 0; i--) {
      const block: MessagePartBlock = blocks[i];
      if (block.kind === 'content' && block.part.type === 'text') return i === index;
    }
    return false;
  }

  // iOS shouldRenderMiniAppStreamingCard:活动流式尾部与终态 status+part 共用 MiniAppChatCard;
  //   解析失败仍回到普通 Markdown,持久化 transformer 不在 UI 层改写。
  private isLiveMiniAppStream(blocks: MessagePartBlock[], index: number, partIndex: number): boolean {
    return this.streaming && this.isLastTextBlock(blocks, index) &&
      mightContainMiniApp(this.contentTextAt(partIndex));
  }

  private shouldRenderToolStep(part: UIMessagePartTool): boolean {
    if (this.turnRole === 'none') return true;
    return part.approvalState.type === 'pending' || this.standaloneToolIds.indexOf(part.toolCallId) >= 0;
  }

  private isRetiredTool(part: UIMessagePartTool): boolean {
    return part.toolName.startsWith('novel_') || part.toolName.startsWith('deep_read_');
  }

  // 思考内容开关或回合单行折叠开启时，仅保留需要用户可见的豁免步骤（审批/ask_user/未恢复错误等）
  private hasVisibleThinkingSteps(block: MessagePartBlock): boolean {
    const steps: ThinkingStep[] = (block as Record<string, Object>)['steps'] as ThinkingStep[];
    const collapseRoutine: boolean = this.turnRole !== 'none';
    for (const step of steps) {
      if (step.kind === 'reasoning') {
        if (!collapseRoutine && this.showThinkingContent) return true;
      } else if (step.kind === 'tool') {
        const toolStep = step as Record<string, Object>;
        const toolPart = toolStep['tool'] as UIMessagePartTool;
        if (this.shouldRenderToolStep(toolPart)) return true;
      } else {
        return true;
      }
    }
    return false;
  }

  private contentTextAt(partIndex: number): string {
    for (const block of this.getBlocks()) {
      if (block.kind === 'content' && block.index === partIndex && block.part.type === 'text') {
        return this.message.role === 'user'
          ? stripInternalCloudMessageSuffix(block.part.text)
          : block.part.text;
      }
    }
    return '';
  }

  private responseAssets(): VisualArtifact[] {
    return this.responseProjection().assets;
  }

  private responseDeclaredIds(): string[] {
    return this.responseProjection().declaredIds;
  }

  private responseProjectionMatches(blocks: MessagePartBlock[], projection: MessageResponseProjection): boolean {
    if (projection.messageId !== this.message.id || projection.streaming !== this.streaming) return false;
    let textIndex: number = 0;
    for (const block of blocks) {
      if (block.kind !== 'content' || block.part.type !== 'text') continue;
      const previous: MessageResponseText | undefined = projection.texts[textIndex];
      if (previous === undefined || previous.partIndex !== block.index || previous.text !== block.part.text) return false;
      textIndex++;
    }
    return textIndex === projection.texts.length;
  }

  private responseProjection(): MessageResponseProjection {
    const blocks: MessagePartBlock[] = this.getBlocks();
    // Cache hits still read the V1 state so XML results retain their Builder dependency.
    const validations: MessageSvgValidation[] = this.svgValidationResults;
    // V1 @Prop copies message objects on parent updates; compare text values and source offsets.
    if (this.cachedResponseProjection !== null &&
      this.responseProjectionMatches(blocks, this.cachedResponseProjection)) return this.cachedResponseProjection;
    const assets: VisualArtifact[] = [];
    const texts: MessageResponseText[] = [];
    const declaredIds: string[] = declaredResponseContentIds(this.message.parts);
    for (let index: number = 0; index < blocks.length; index++) {
      const block: MessagePartBlock = blocks[index];
      if (block.kind !== 'content' || block.part.type !== 'text') continue;
      texts.push({ partIndex: block.index, text: block.part.text });
      const activeTail: boolean = this.streaming && this.isLastTextBlock(blocks, index);
      const displayText: string = this.message.role === 'assistant'
        ? stripAssistantBubbleSplitMarkers(block.part.text, activeTail)
        : block.part.text;
      let segments = parseResponseContent(displayText,
        activeTail, undefined, !this.streaming, declaredIds);
      for (const result of validations) {
        if (result.partIndex === block.index) segments = applySvgValidation(
          segments, result.start, result.id, result.snapshot, result.ok, result.error);
      }
      for (const segment of segments) {
        if (segment.artifact !== null) assets.push(segment.artifact);
      }
    }
    const projection: MessageResponseProjection = {
      messageId: this.message.id,
      streaming: this.streaming,
      texts,
      assets,
      declaredIds,
    };
    this.cachedResponseProjection = projection;
    return projection;
  }

  private validatedArtifact(partIndex: number, start: number, id: string,
    snapshot: string, ok: boolean, error: string): void {
    const previous: MessageSvgValidation | undefined = this.svgValidationResults.find(
      (result: MessageSvgValidation): boolean => result.partIndex === partIndex && result.start === start && result.id === id);
    if (previous?.snapshot === snapshot && previous.ok === ok && previous.error === error) return;
    const result: MessageSvgValidation = { partIndex, start, id, snapshot, ok, error };
    this.cachedResponseProjection = null;
    this.svgValidationResults = this.svgValidationResults.filter(
      (item: MessageSvgValidation): boolean => item.partIndex !== partIndex || item.start !== start || item.id !== id).concat([result]);
  }

  private isCompletedSubAgentBlock(block: MessagePartBlock | undefined): boolean {
    if (block === undefined || block.kind !== 'subagent') return false;
    return subAgentStatusFromTools(block.step.tools) === 'completed';
  }

  private isInCompletedSubAgentRun(blocks: MessagePartBlock[], index: number): boolean {
    if (!this.isCompletedSubAgentBlock(blocks[index])) return false;
    return this.isCompletedSubAgentBlock(blocks[index - 1]) || this.isCompletedSubAgentBlock(blocks[index + 1]);
  }

  private completedSubAgentBatchEndingAt(blocks: MessagePartBlock[], index: number): SubAgentTaskStep[] {
    if (!this.isCompletedSubAgentBlock(blocks[index])) return [];
    if (this.isCompletedSubAgentBlock(blocks[index + 1])) return [];
    let start: number = index;
    while (start > 0 && this.isCompletedSubAgentBlock(blocks[start - 1])) {
      start--;
    }
    if (index - start + 1 < 2) return [];
    const batch: SubAgentTaskStep[] = [];
    for (let i: number = start; i <= index; i++) {
      const b: MessagePartBlock = blocks[i];
      if (b.kind === 'subagent') {
        batch.push(b.step);
      }
    }
    return batch;
  }

  private miniAppStatusPartAt(blocks: MessagePartBlock[], index: number): UIMessagePartMiniApp | null {
    if (index + 1 >= blocks.length) return null;
    const block: MessagePartBlock = blocks[index];
    const next: MessagePartBlock = blocks[index + 1];
    if (block.kind !== 'content' || block.part.type !== 'text' ||
      next.kind !== 'content' || next.part.type !== 'mini_app') return null;
    const status = miniAppStatusProjection(block.part.text);
    if (status === null) return null;
    const part: UIMessagePartMiniApp = next.part;
    if (part.title.trim() !== status.title) return null;
    if (status.version !== null && part.version !== status.version) return null;
    return part;
  }

  private isMergedMiniAppPart(blocks: MessagePartBlock[], index: number): boolean {
    if (index <= 0) return false;
    return this.miniAppStatusPartAt(blocks, index - 1) !== null;
  }

  private miniAppPartAt(index: number): UIMessagePartMiniApp | null {
    const blocks: MessagePartBlock[] = this.getBlocks();
    const block: MessagePartBlock = blocks[index];
    return block.kind === 'content' && block.part.type === 'mini_app'
      ? block.part : this.miniAppStatusPartAt(blocks, index);
  }

  private miniAppTextAt(index: number): string {
    const blocks: MessagePartBlock[] = this.getBlocks();
    const block: MessagePartBlock = blocks[index];
    if (block.kind === 'content' && block.part.type === 'text' &&
      this.isLiveMiniAppStream(blocks, index, block.index)) return block.part.text;
    return this.lastMiniAppStreamText;
  }

  @Builder
  UserTextContent(partIndex: number): void {
    MarkdownText({
      viewState: this.viewState,
      content: this.contentTextAt(partIndex),
      fontSize: this.bodyFontSize(),
      fontColor: USER_INK,
      fillWidth: false,
      chatFontFamily: this.chatFontFamily,
      enableLatexRendering: this.enableLatexRendering,
      codeBlockAutoCollapse: this.codeBlockAutoCollapse,
      showLineNumbers: this.showLineNumbers,
      streamKey: `${this.streamKeyTag}${this.message.id}#${partIndex}`,
    })
  }

  @Builder
  private MiniAppCard(index: number): void {
    MiniAppChatCard({
      viewState: this.viewState,
      viewStateKey: `${this.message.id}#miniapp-${index}`,
      // Builder arguments capture values; read the current message through the stable index.
      part: this.miniAppPartAt(index),
      streamText: this.miniAppTextAt(index),
      onContentGrow: (): void => { this.onTextGrow(); },
      canRun: this.capabilities.runMiniApp,
      canModify: this.capabilities.modifyMiniApp,
      canOpenList: this.capabilities.openMiniAppList,
      onRun: (appId: string): void => { this.onRunMiniApp(appId); },
      onOpenList: (): void => { this.onOpenMiniAppList(); },
      onModify: (prompt: string): boolean => {
        this.onModifyMiniApp(prompt);
        return true;
      },
    })
  }

  private hasFollowingVisibleBlock(blocks: MessagePartBlock[], index: number): boolean {
    for (let i: number = index + 1; i < blocks.length; i++) {
      const next: MessagePartBlock = blocks[i];
      if (next.kind === 'content') {
        if (next.part.type === 'text') {
          if (next.part.text.trim().length > 0) return true;
        } else {
          return true;
        }
      } else if (next.kind === 'thinking') {
        const steps: ThinkingStep[] = (next as Record<string, Object>)['steps'] as ThinkingStep[];
        for (const step of steps) {
          if (step.kind === 'tool') return true;
          if (step.kind === 'reasoning' && this.turnRole === 'none' && this.showThinkingContent) return true;
        }
      } else {
        return true;
      }
    }
    return false;
  }

  private isActiveTailTextBlock(bi: number): boolean {
    const blocks: MessagePartBlock[] = this.getBlocks();
    return this.streaming && !this.hasFollowingVisibleBlock(blocks, bi) && this.isLastTextBlock(blocks, bi);
  }

  private shouldAnimateParagraphBubble(): boolean {
    return this.streaming || this.sawStream || (this.viewState !== null && this.viewState.sawStream) || this.animateEntrance;
  }

  private visibleParagraphsForBlock(bi: number, partIndex: number): string[] {
    const raw: string = this.contentTextAt(partIndex);
    const activeStreaming: boolean = this.isActiveTailTextBlock(bi);
    const commitKey: string = `${this.message.id}#${partIndex}`;
    const prevLen: number = this.viewState !== null
      ? (this.viewState.segmentedCommittedLengths.get(commitKey) ?? 0)
      : 0;
    if (activeStreaming) {
      const prefix: string = committedSegmentedReplyPrefix(raw, true, prevLen);
      if (this.viewState !== null && prefix.length > prevLen) {
        this.viewState.segmentedCommittedLengths.set(commitKey, prefix.length);
      }
    } else if (this.viewState !== null && raw.length > prevLen) {
      this.viewState.segmentedCommittedLengths.set(commitKey, raw.length);
    }
    return splitCommittedSegmentedAssistantBubbles(raw, activeStreaming, prevLen);
  }

  private explicitAssistantBubblesForBlock(bi: number, partIndex: number): string[] {
    const raw: string = this.contentTextAt(partIndex);
    return splitExplicitAssistantBubbles(raw, this.isActiveTailTextBlock(bi));
  }

  private cleanAssistantTextAt(bi: number, partIndex: number): string {
    const raw: string = this.contentTextAt(partIndex);
    return stripAssistantBubbleSplitMarkers(raw, this.isActiveTailTextBlock(bi));
  }

  @Builder
  private ExplicitBubbleTextBlock(bi: number, partIndex: number): void {
    if (this.explicitAssistantBubblesForBlock(bi, partIndex).length > 0) {
      Column({ space: 8 }) {
        ForEach(this.explicitAssistantBubblesForBlock(bi, partIndex), (segment: string, si: number): void => {
          Column() {
            MarkdownText({
              viewState: this.viewState,
              content: segment,
              fontSize: this.bodyFontSize(),
              fontColor: INK,
              fillWidth: false,
              streaming: this.isActiveTailTextBlock(bi) && this.textDeltasLive &&
                si === this.explicitAssistantBubblesForBlock(bi, partIndex).length - 1,
              chatFontFamily: this.chatFontFamily,
              enableLatexRendering: this.enableLatexRendering,
              codeBlockAutoCollapse: this.codeBlockAutoCollapse,
              showLineNumbers: this.showLineNumbers,
              streamKey: `${this.streamKeyTag}${this.message.id}#${partIndex}#b${si}`,
              onVisibleGrow: (): void => { this.onTextGrow(); },
            })
          }
          .alignItems(HorizontalAlign.Start)
          .padding({ left: 12, right: 12, top: 8, bottom: 8 })
          .backgroundColor(SURFACE2)
          .borderRadius(10)
        }, (_segment: string, si: number): string => `${this.message.id}-${partIndex}-b-${si}`)
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .margin({ bottom: 4 })
    }
  }

  private hasEmbeddedWidgetSyntax(partIndex: number): boolean {
    if (!this.enableGenerativeWidgets) return false;
    const raw: string = this.contentTextAt(partIndex);
    return hasTopLevelGenUiOrWidgetFence(raw);
  }

  private genUiMetadataAt(index: number): JsonObject | null {
    const block = this.getBlocks()[index];
    return block?.kind === 'content' && block.part.type === 'text' ? block.part.metadata ?? null : null;
  }

  private surfaceRaw: string = '';
  private surfacePreview: boolean = false;
  private surfaceCache: GenUiSurfaceSnapshot | null = null;

  private genUiSurfaceAt(index: number): GenUiSurfaceSnapshot | null {
    const metadata = this.genUiMetadataAt(index);
    const raw = readGenUiSurfaceRawFromMetadata(metadata);
    if (raw === null) return null;
    const preview = metadata?.['amber.genui.open'] === true;
    if (this.surfaceRaw !== raw || preview !== this.surfacePreview) {
      this.surfaceRaw = raw;
      this.surfacePreview = preview;
      this.surfaceCache = validatePersistedGenUiSurface(raw, undefined, preview).snapshot;
    }
    return this.surfaceCache;
  }

  private genUiFallbackTextOf(metadata: JsonObject | null | undefined, fallbackText: string): string {
    const raw: string | null = readGenUiSurfaceRawFromMetadata(metadata);
    if (raw === null) return fallbackText;
    const outcome = validatePersistedGenUiSurface(raw);
    return outcome.fallbackText.length > 0 ? outcome.fallbackText : fallbackText;
  }

  private cloudDialogueCardAt(partIndex: number): CloudDialogueCardModel | null {
    const part: UIMessagePart | undefined = this.message.parts[partIndex];
    if (part === undefined || part.type !== 'text') return null;
    return readCloudDialogueCardFromMetadata(part.metadata);
  }

  private isCloudCardBusy(card: CloudDialogueCardModel): boolean {
    if (this.busyCloudCardKey.length === 0) return false;
    return this.busyCloudCardKey === `${card.conversationId}:${card.cardId}`;
  }

  @Builder
  private ParagraphBubbleTextBlock(bi: number, partIndex: number): void {
    if (this.hasEmbeddedWidgetSyntax(partIndex)) {
      Column() {
        WidgetMessageContent({
          viewState: this.viewState,
          content: this.cleanAssistantTextAt(bi, partIndex),
          assets: this.responseAssets(), messageStreaming: this.streaming,
          declaredContentIds: this.responseDeclaredIds(),
          smartUiSourcePrefix: JSON.stringify([this.smartUiConversationId, this.message.id, partIndex]),
          smartUiNodeId: this.smartUiNodeId,
          smartUiStateAccessor: this.smartUiStateAccessor,
          smartUiStateRevision: this.smartUiStateRevision,
          smartUiProjections: this.smartUiProjections,
          smartUiValuesFor: (sourceKey: string): SmartUiStateValue[] => this.smartUiValuesFor(sourceKey),
          onArtifactValidation: (start: number, id: string, snapshot: string, ok: boolean, error: string): void => {
            this.validatedArtifact(partIndex, start, id, snapshot, ok, error);
          },
          fontSize: this.bodyFontSize(),
          fontColor: INK,
          streaming: this.isActiveTailTextBlock(bi),
          segmentedText: !this.textDeltasLive,
          chatFontFamily: this.chatFontFamily,
          enableLatexRendering: this.enableLatexRendering,
          codeBlockAutoCollapse: this.codeBlockAutoCollapse,
          showLineNumbers: this.showLineNumbers,
          streamKey: `${this.streamKeyTag}${this.message.id}#${partIndex}`,
          onVisibleGrow: (): void => { this.onTextGrow(); },
          onAction: (prompt: string): void => { this.onWidgetAction(prompt); },
          onSmartUiStateChange: (sourceKey: string, stateId: string, value: SmartUiScalar): void => {
            this.onSmartUiStateChange(sourceKey, stateId, value);
          },
          onSmartUiDraft: (nodeId: string, sourceKey: string): void => { this.onSmartUiDraft(nodeId, sourceKey); },
          onSmartUiAssetView: (ref: string, sourceStart: number): void => {
            this.onSmartUiAssetView(this.message.id, partIndex, ref, sourceStart);
          },
          onSmartUiSourceReplaced: (sourcePrefix: string): void => {
            this.onSmartUiSourceReplaced(sourcePrefix);
          },
          onSmartUiDocument: (sourceKey: string, document: SmartUiDocument, streaming: boolean,
            sourceStart: number, blockId: string, complete: boolean): void => {
            this.onSmartUiDocument(sourceKey, document, streaming, {
              conversationId: this.smartUiConversationId,
              nodeId: this.smartUiNodeId,
              messageId: this.message.id,
              blockId,
              blockIndex: partIndex,
              sourceStart,
            }, complete);
          },
          onSmartUiAssetArea: (ref: string, sourceStart: number, area: Area): void => {
            this.onSmartUiAssetArea(partIndex, ref, sourceStart, area);
          },
        })
      }
      .alignItems(HorizontalAlign.Start)
      .constraintSize({ maxWidth: '94%' })
      .padding({ left: 14, right: 14, top: 10, bottom: 10 })
      .backgroundColor(SURFACE)
      .border({ width: 0.75, color: LINE })
      .borderRadius(18)
      .margin({ bottom: 8 })
    } else if (this.visibleParagraphsForBlock(bi, partIndex).length > 0) {
      Column({ space: 8 }) {
        ForEach(this.visibleParagraphsForBlock(bi, partIndex), (para: string, pi: number): void => {
          ParagraphBubbleCard({
            viewState: this.viewState,
            content: para,
            fontSize: this.bodyFontSize(),
            chatFontFamily: this.chatFontFamily,
            enableLatexRendering: this.enableLatexRendering,
            codeBlockAutoCollapse: this.codeBlockAutoCollapse,
            showLineNumbers: this.showLineNumbers,
            streamKey: `${this.streamKeyTag}${this.message.id}#${partIndex}#p${pi}`,
            revealKey: `${this.message.id}:${partIndex}:p:${pi}`,
            animateReveal: this.shouldAnimateParagraphBubble(),
            conversationId: this.smartUiConversationId,
            trackRevealForTimingGate: this.shouldAnimateParagraphBubble()
              && !this.message.id.startsWith('xdev-return-'),
            onVisibleGrow: (): void => { this.onTextGrow(); },
          })
        }, (_para: string, pi: number): string => `${this.message.id}-${partIndex}-p-${pi}`)
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .margin({ bottom: 4 })
    }
  }

  @Builder
  private MessageBlocks(): void {
    ForEach(this.getBlocks(), (block: MessagePartBlock, bi: number): void => {
      if (block.kind === 'thinking' && this.hasVisibleThinkingSteps(block)) {
        Column() {
          ForEach(this.thinkingStepsAt(bi), (step: ThinkingStep, si: number): void => {
            if (step.kind === 'reasoning') {
              if (this.turnRole === 'none' && this.showThinkingContent) {
                ChatMessageReasoning({
                  part: this.reasoningPartAt(bi, si),
                  state: this.reasoningStateAt(`${bi}-${si}`),
                  loading: this.reasoningLoading(this.reasoningPartAt(bi, si)),
                  autoCloseThinking: this.autoCloseThinking,
                  allowAutoCollapse: this.reasoningStates[`${bi}-${si}`] === undefined,
                  onToggle: (): void => {
                    this.toggleReasoning(`${bi}-${si}`);
                  },
                  onAutoCollapse: (): void => { this.autoCollapseReasoning(`${bi}-${si}`); },
                })
              }
            } else if (step.kind === 'tool') {
              if (!this.shouldRenderToolStep(this.toolPartAt(bi, si))) {
                // 已折叠到回合头部的单行 ChatTurnProgressRow
              } else if (this.toolPartAt(bi, si).toolName === ASK_USER_TOOL_NAME) {
                ChatMessageAskUserStep({
                  part: this.toolPartAt(bi, si),
                  answers: this.askAnswers,
                  multiAnswers: this.askMultiAnswers,
                  interactive: this.capabilities.answerTool,
                  onSubmit: (_a: Record<string, string>, _m: Record<string, string[]>): void => {
                    this.submitAskAnswers(this.toolPartAt(bi, si));
                  },
                  onAnswer: (qid: string, value: string): void => { this.setAskAnswer(qid, value); },
                  onToggleMulti: (qid: string, opt: string): void => { this.toggleAskMulti(qid, opt); },
                  onClear: (): void => { this.clearAskDrafts(); },
                })
              } else {
                ChatMessageTools({
                  viewState: this.viewState,
                  part: this.toolPartAt(bi, si),
                  jevSubjectHash: this.jevSubjectHashForPart(this.toolPartAt(bi, si), this.locatorFor(this.toolPartAt(bi, si))),
                  canApprove: this.capabilities.approveTool && !this.isRetiredTool(this.toolPartAt(bi, si)) &&
                    this.packageAskUserPart(this.toolPartAt(bi, si)) === null,
                  canDeny: this.capabilities.denyTool && !this.isRetiredTool(this.toolPartAt(bi, si)),
                  canOpenPreview: this.capabilities.openToolPreview,
                  streaming: this.streaming,
                  onModifyImage: (url: string): void => { this.onModifyGeneratedImage(url); },
                  onApprove: (toolCallId: string): void => {
                    this.onApproveTool(toolCallId, this.locatorFor(this.toolPartAt(bi, si)));
                  },
                  onDeny: (toolCallId: string): void => {
                    this.onDenyTool(toolCallId, this.locatorFor(this.toolPartAt(bi, si)));
                  },
                  onResolveOutcome: (toolCallId: string, resolution: ToolOutcomeResolution): void => {
                    const tp: UIMessagePartTool = this.toolPartAt(bi, si);
                    this.onResolveToolOutcome(toolCallId, tp.toolName, resolution, this.locatorFor(tp));
                  },
                  onOpenPreview: (): void => { this.onOpenToolPreview(this.toolPartAt(bi, si), this.locatorFor(this.toolPartAt(bi, si))); },
                  deniedLabel: this.toolPartAt(bi, si).approvalState.type === 'denied' ? this.deniedLabel(this.toolPartAt(bi, si)) : '',
                })
                if (this.packageAskUserPart(this.toolPartAt(bi, si)) !== null) {
                  ChatMessageAskUserStep({
                    part: this.packageAskUserPart(this.toolPartAt(bi, si))!,
                    answers: this.askAnswers,
                    multiAnswers: this.askMultiAnswers,
                    interactive: this.capabilities.answerTool,
                    onSubmit: (_a: Record<string, string>, _m: Record<string, string[]>): void => {
                      this.submitAskAnswers(this.toolPartAt(bi, si));
                    },
                    onAnswer: (qid: string, value: string): void => { this.setAskAnswer(qid, value); },
                    onToggleMulti: (qid: string, opt: string): void => { this.toggleAskMulti(qid, opt); },
                    onClear: (): void => { this.clearAskDrafts(); },
                  })
                }
              }
            }
          }, (step: ThinkingStep, si: number): string => `${bi}-${si}-${step.kind}`)
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: -8 }))
          .animation({ duration: MOTION_OVERLAY, curve: Curve.EaseOut }))
        .clip(true)
      } else if (block.kind === 'content') {
        if (block.part.type === 'text') {
          if (this.message.role === 'user') {
            Column({ space: 4 }) {
              Row() {
                ChatUserBubble({
                  content: (): void => { this.UserTextContent(block.index); },
                })
                .constraintSize({ maxWidth: this.showUserAvatar ? '74%' : '82%' })
                if (this.showUserAvatar) {
                  UIAvatar({
                    name: this.userNickname,
                    imageUrl: this.userAvatar,
                    avatarSize: 28,
                    accentColor: ACCENT,
                  })
                    .margin({ left: 8 })
                }
              }
              .width('100%')
              .justifyContent(FlexAlign.End)
              .alignItems(VerticalAlign.Bottom)
            }
            .width('100%')
            .alignItems(HorizontalAlign.End)
            .margin({ bottom: 4 })
          } else if (readGenUiSurfaceRawFromMetadata(this.genUiMetadataAt(bi)) !== null) {
            if (this.genUiSurfaceAt(bi) !== null &&
              this.genUiSurfaceAt(bi)!.mode === GENUI_MODE_NATIVE) {
              GenUiNativeSurface({
                snapshot: this.genUiSurfaceAt(bi)!,
                preview: this.genUiMetadataAt(bi)?.['amber.genui.open'] === true,
                viewState: this.viewState,
                submittedReceipt: this.genUiReceiptFor(
                  this.genUiSurfaceAt(bi)!.sourceMessageId || this.message.id,
                  this.genUiSurfaceAt(bi)!.surfaceId,
                  this.genUiSurfaceAt(bi)!.revision,
                ),
                fontSize: this.bodyFontSize(),
                onSubmitEvent: (payload: GenUiSubmissionPayload): Promise<boolean> => this.onSubmitGenUiEvent(payload),
                onContentGrow: (): void => { this.onTextGrow(); },
              })
            } else if (GENUI_LIVE_ARKWEB_RELEASED && this.genUiSurfaceAt(bi) !== null &&
              this.genUiSurfaceAt(bi)!.mode === GENUI_MODE_LIVE) {
              GenUiLiveSurface({
                snapshot: this.genUiSurfaceAt(bi)!,
                onSubmitLiveMessage: (text: string): Promise<boolean> => this.onSubmitGenUiLiveMessage(text),
                onContentGrow: (): void => { this.onTextGrow(); },
              })
            } else {
              Text(this.genUiFallbackTextOf(this.genUiMetadataAt(bi), block.part.text))
                .fontSize(this.bodyFontSize())
                .fontColor(INK)
                .width('100%')
                .padding({ top: 6, bottom: 6 })
            }
          } else if (this.isLiveMiniAppStream(this.getBlocks(), bi, block.index) ||
            this.miniAppStatusPartAt(this.getBlocks(), bi) !== null) {
            this.MiniAppCard(bi)
          } else if (this.paragraphBubbleMode) {
            Column() {
              this.ParagraphBubbleTextBlock(bi, block.index)
              if (this.cloudDialogueCardAt(block.index) !== null) {
                CloudDialogueSmartCard({
                  card: this.cloudDialogueCardAt(block.index)!,
                  busy: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!),
                  busyAction: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!) ? this.busyCloudCardAction : '',
                  canOpenTaskCenter: true,
                  onApprove: (card: CloudDialogueCardModel): void => { this.onApproveCloudCard(card); },
                  onReject: (card: CloudDialogueCardModel): void => { this.onRejectCloudCard(card); },
                  onRequestRevision: (card: CloudDialogueCardModel): void => { this.onReviseCloudCard(card); },
                  onOpenTaskCenter: (): void => { this.onOpenTaskCenter(); },
                })
              }
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
          } else if (this.showAssistantBubble && !this.hasEmbeddedWidgetSyntax(block.index)) {
            Column() {
              this.ExplicitBubbleTextBlock(bi, block.index)
              if (this.cloudDialogueCardAt(block.index) !== null) {
                CloudDialogueSmartCard({
                  card: this.cloudDialogueCardAt(block.index)!,
                  busy: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!),
                  busyAction: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!) ? this.busyCloudCardAction : '',
                  canOpenTaskCenter: true,
                  onApprove: (card: CloudDialogueCardModel): void => { this.onApproveCloudCard(card); },
                  onReject: (card: CloudDialogueCardModel): void => { this.onRejectCloudCard(card); },
                  onRequestRevision: (card: CloudDialogueCardModel): void => { this.onReviseCloudCard(card); },
                  onOpenTaskCenter: (): void => { this.onOpenTaskCenter(); },
                })
              }
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
          } else {
            Column() {
              if (this.enableGenerativeWidgets) {
              WidgetMessageContent({
                viewState: this.viewState,
                content: this.cleanAssistantTextAt(bi, block.index),
                assets: this.responseAssets(), messageStreaming: this.streaming,
                declaredContentIds: this.responseDeclaredIds(),
                smartUiSourcePrefix: JSON.stringify([this.smartUiConversationId, this.message.id, block.index]),
                smartUiNodeId: this.smartUiNodeId,
                smartUiStateAccessor: this.smartUiStateAccessor,
                smartUiStateRevision: this.smartUiStateRevision,
                smartUiProjections: this.smartUiProjections,
                smartUiValuesFor: (sourceKey: string): SmartUiStateValue[] => this.smartUiValuesFor(sourceKey),
                onArtifactValidation: (start: number, id: string, snapshot: string, ok: boolean, error: string): void => {
                  this.validatedArtifact(block.index, start, id, snapshot, ok, error);
                },
                fontSize: this.bodyFontSize(),
                fontColor: INK,
                streaming: this.isActiveTailTextBlock(bi),
                segmentedText: !this.textDeltasLive,
                chatFontFamily: this.chatFontFamily,
                enableLatexRendering: this.enableLatexRendering,
                codeBlockAutoCollapse: this.codeBlockAutoCollapse,
                showLineNumbers: this.showLineNumbers,
                streamKey: `${this.streamKeyTag}${this.message.id}#${block.index}`,
                onVisibleGrow: (): void => { this.onTextGrow(); },
                onAction: (prompt: string): void => { this.onWidgetAction(prompt); },
                onSmartUiStateChange: (sourceKey: string, stateId: string, value: SmartUiScalar): void => {
                  this.onSmartUiStateChange(sourceKey, stateId, value);
                },
                onSmartUiDraft: (nodeId: string, sourceKey: string): void => { this.onSmartUiDraft(nodeId, sourceKey); },
                onSmartUiAssetView: (ref: string, sourceStart: number): void => {
                  this.onSmartUiAssetView(this.message.id, block.index, ref, sourceStart);
                },
                onSmartUiSourceReplaced: (sourcePrefix: string): void => {
                  this.onSmartUiSourceReplaced(sourcePrefix);
                },
                onSmartUiDocument: (sourceKey: string, document: SmartUiDocument, streaming: boolean,
                  sourceStart: number, blockId: string, complete: boolean): void => {
                  this.onSmartUiDocument(sourceKey, document, streaming, {
                    conversationId: this.smartUiConversationId,
                    nodeId: this.smartUiNodeId,
                    messageId: this.message.id,
                    blockId,
                    blockIndex: block.index,
                    sourceStart,
                  }, complete);
                },
                onSmartUiAssetArea: (ref: string, sourceStart: number, area: Area): void => {
                  this.onSmartUiAssetArea(block.index, ref, sourceStart, area);
                },
              })
              } else {
                MarkdownText({
                  viewState: this.viewState,
                  content: this.cleanAssistantTextAt(bi, block.index), fontSize: this.bodyFontSize(), fontColor: INK,
                  streaming: this.isActiveTailTextBlock(bi) && this.textDeltasLive,
                  chatFontFamily: this.chatFontFamily, enableLatexRendering: this.enableLatexRendering,
                  codeBlockAutoCollapse: this.codeBlockAutoCollapse, showLineNumbers: this.showLineNumbers,
                  streamKey: `${this.streamKeyTag}${this.message.id}#${block.index}`,
                  onVisibleGrow: (): void => { this.onTextGrow(); },
                })
              }
              if (this.cloudDialogueCardAt(block.index) !== null) {
                CloudDialogueSmartCard({
                  card: this.cloudDialogueCardAt(block.index)!,
                  busy: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!),
                  busyAction: this.isCloudCardBusy(this.cloudDialogueCardAt(block.index)!) ? this.busyCloudCardAction : '',
                  canOpenTaskCenter: true,
                  onApprove: (card: CloudDialogueCardModel): void => { this.onApproveCloudCard(card); },
                  onReject: (card: CloudDialogueCardModel): void => { this.onRejectCloudCard(card); },
                  onRequestRevision: (card: CloudDialogueCardModel): void => { this.onReviseCloudCard(card); },
                  onOpenTaskCenter: (): void => { this.onOpenTaskCenter(); },
                })
              }
            }
            .alignItems(HorizontalAlign.Start)
            .padding(this.showAssistantBubble ? { left: 12, right: 12, top: 8, bottom: 8 } : 0)
            .backgroundColor(this.showAssistantBubble ? SURFACE2 : Color.Transparent)
            .borderRadius(this.showAssistantBubble ? 10 : 0)
            .margin({ bottom: 4 })
          }
        } else if (block.part.type === 'image' && (this.turnRole === 'none' || !isProcessScreenshot(block.part))) {
          Column() {
            MediaImage({
              url: block.part.url, frameWidth: 160, radius: 8,
              onOpen: (url: string): void => { this.openImagePreview(url); },
            })
          }.margin({ bottom: 4 })
        } else if (block.part.type === 'video') {
          MessageVideoCard({
            url: block.part.url,
            mime: block.part.mime,
            metadata: block.part.metadata,
          })
        } else if (block.part.type === 'audio') {
          MessageAudioCard({
            url: block.part.url,
            fileName: block.part.fileName,
            mime: block.part.mime,
            metadata: block.part.metadata,
          })
        } else if (block.part.type === 'document') {
          ContentAttachmentChip({
            icon: '📄',
            label: block.part.fileName.length > 0 ? block.part.fileName :
              (urlBasename(block.part.url).length > 0 ? urlBasename(block.part.url) : '文档'),
            sublabel: block.part.mime,
            openable: this.capabilities.openDocument,
            onOpen: (): void => { this.onOpenDocument(block.part as UIMessagePartDocument); },
          })
        } else if (block.part.type === 'mini_app' && !this.isMergedMiniAppPart(this.getBlocks(), bi)) {
          this.MiniAppCard(bi)
        } else if (block.part.type === 'crossDeviceCard' && this.shouldRenderCrossDeviceCard(block.part)) {
          CrossDeviceCardView({
            card: block.part as UIMessagePartCrossDeviceCard,
            busyCardId: this.busyCrossDeviceCardId,
            onAction: (action: CrossDeviceCardAction): void => {
              if (action.type === 'preview_image' && action.imageUrl !== undefined && action.imageUrl.length > 0) {
                this.openImagePreview(action.imageUrl);
                return;
              }
              this.onCrossDeviceCardAction(action);
            },
          })
        }
      } else if (block.kind === 'subagent') {
        if (this.completedSubAgentBatchEndingAt(this.getBlocks(), bi).length >= 2) {
          SubAgentReturnStackCapsule({
            steps: this.completedSubAgentBatchEndingAt(this.getBlocks(), bi),
            viewState: this.viewState,
            canOpenRun: this.capabilities.openSubAgentRun,
            onToggleResult: (): void => { this.onSubAgentResultToggle(); },
            onOpenRun: (rid: string, tools: UIMessagePartTool[]): void => { this.onOpenSubAgentRun(rid, tools); },
          })
        } else if (!this.isInCompletedSubAgentRun(this.getBlocks(), bi)) {
          ChatMessageSubAgentStep({
            viewState: this.viewState,
            tools: block.step.tools,
            runId: block.step.runId,
            canOpenRun: this.capabilities.openSubAgentRun,
            onOpenRun: (rid: string): void => { this.onOpenSubAgentRun(rid, block.step.tools); },
            onResultToggle: (): void => { this.onSubAgentResultToggle(); },
          })
        }
      } else if (block.kind === 'council') {
        ChatMessageCouncilStep({
          viewState: this.viewState,
          tools: block.step.tools,
          runId: block.step.runId,
          canOpenRun: this.capabilities.openToolPreview,
          onOpenRun: (rid: string): void => {
            if (this.capabilities.openCouncilRun === true) this.onOpenCouncilRun(rid, block.step.tools);
            else if (block.step.tools.length > 0) this.onOpenToolPreview(block.step.tools[0], this.locatorFor(block.step.tools[0]));
          },
        })
      }
    }, (block: MessagePartBlock, bi: number): string => `block-${bi}-${block.kind}`)
  }

  @Builder
  private MessageContent(): void {
    if (this.message.role === 'user' && this.capabilities.edit && this.capabilities.openActions) {
      Column() { this.MessageBlocks(); }
        .width('100%').alignItems(HorizontalAlign.End)
        .gesture(GestureGroup(
          GestureMode.Exclusive,
          LongPressGesture().onAction((): void => { this.onOpenActions(); }),
          TapGesture().onAction((): void => { this.onEdit(); }),
        ))
    } else if (this.message.role === 'user' && this.capabilities.edit) {
      Column() { this.MessageBlocks(); }
        .width('100%').alignItems(HorizontalAlign.End)
        .gesture(TapGesture().onAction((): void => { this.onEdit(); }))
    } else if (this.message.role === 'user' && this.capabilities.openActions) {
      Column() { this.MessageBlocks(); }
        .width('100%').alignItems(HorizontalAlign.End)
        .gesture(LongPressGesture().onAction((): void => { this.onOpenActions(); }))
    } else if (this.message.role === 'assistant' && this.capabilities.openActions) {
      Column() { this.MessageBlocks(); }
        .width('100%').alignItems(HorizontalAlign.Start)
        // 正文的原生 Text 支持选区；先打开操作面板，再由「选择文字」进入选区页。
        .priorityGesture(LongPressGesture().onAction((): void => { this.onOpenActions(); }))
    } else {
      Column() { this.MessageBlocks(); }
        .width('100%')
        .alignItems(this.message.role === 'user' ? HorizontalAlign.End : HorizontalAlign.Start)
    }
  }

  private isCompactHandoffSourceRow(): boolean {
    if (this.message.role !== 'assistant' || this.message.parts.length !== 1) return false;
    const only: UIMessagePart = this.message.parts[0];
    if (only.type !== 'crossDeviceCard' || only.kind !== 'handoff' || only.status !== 'done') return false;
    return readHandoffCardPayload(only).direction === 'in';
  }

  private incomingDeviceSourceLabel(): string {
    if (this.message.role !== 'user') return '';
    const sourceName: string | null = parseIncomingDeviceSourceName(this.message.modelId);
    return sourceName !== null ? `来自 ${sourceName}` : '';
  }

  build(): void {
    Column() {
      if (this.incomingDeviceSourceLabel().length > 0) {
        Text(this.incomingDeviceSourceLabel())
          .fontSize(11)
          .fontColor(INK3)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .margin({ bottom: 4, right: 4 })
      }
      if (!this.isCompactHandoffSourceRow()) {
        ChatMessageAvatar({
          message: this.message,
          streaming: this.streaming,
          showModelName: this.showModelName,
          showModelIcon: this.showModelIcon,
          isAssistantContinuation: this.isAssistantContinuation,
          senderDisplayNameOverride: this.specialistBotEmoji.trim().length > 0 ? this.agentDisplayName : '',
        })
      }
      if (!this.paragraphBubbleMode && this.turnRole === 'head' && this.turnHeadline.length > 0) {
        ChatTurnProgressRow({
          statusKind: this.turnStatusKind,
          headline: this.turnHeadline,
          stepCount: this.turnStepCount,
          hasError: this.turnHasError,
          streaming: this.streaming,
          onOpenDetails: (): void => { this.onOpenTurnDetails(); },
        })
      }
      this.hostHeader()
      if (this.message.replyTo !== undefined) {
        MessageReplyQuoteCard({
          replyTo: this.message.replyTo,
          isUserBubble: this.message.role === 'user',
          agentDisplayName: this.agentDisplayName,
          onLocateReplyTarget: (reply: MessageReplyTo): boolean => this.onLocateReplyTarget(reply),
        })
      }
      this.MessageContent()
      if (this.processScreenshotUrls.length > 0) {
        this.ProcessScreenshotGroup()
      }
      if (this.message.reactions !== undefined
        && (this.message.reactions.user !== undefined || this.message.reactions.agent !== undefined)) {
        MessageReactionBadges({
          reactions: this.message.reactions,
          isUserBubble: this.message.role === 'user',
          canReact: this.canReact,
          animateArrival: this.animateReaction,
          agentDisplayName: this.agentDisplayName,
          specialistBotEmoji: this.specialistBotEmoji,
          overlappingBubble: true,
          onToggleUserReaction: (emoji: string | null): void => { this.onToggleUserReaction(emoji); },
          onAnimationConsumed: (): void => { this.onReactionAnimationConsumed(); },
        })
      }
      if (this.paragraphBubbleMode && this.isTurnTail && this.tailTurnHeadline.length > 0) {
        ChatTurnProgressRow({
          statusKind: this.tailTurnStatusKind,
          headline: this.tailTurnHeadline,
          stepCount: this.tailTurnStepCount,
          hasError: this.tailTurnHasError,
          streaming: this.streaming,
          onOpenDetails: (): void => { this.onOpenTailTurnDetails(); },
        })
      }
      if (!this.isCompactHandoffSourceRow()) {
        ChatMessageActionFooter({
          annotations: this.message.annotations,
          mode: resolveActionFooterMode(
            this.message.role, this.isLastAssistant, this.streaming, this.message.parts.length > 0,
          ),
          isUser: this.message.role === 'user',
          isLastAssistant: this.isLastAssistant,
          branchCount: this.branchCount,
          selectIndex: this.selectIndex,
          canCopy: this.capabilities.copy,
          canFork: this.capabilities.fork,
          canBranchSwitch: this.capabilities.branchSwitch,
          canEdit: this.capabilities.edit,
          canRegenerate: this.capabilities.regenerate,
          canFavorite: this.capabilities.favorite,
          isFavorite: this.isFavorite,
          onCopy: (): void => { this.onCopy(); },
          onFork: (): void => { this.onFork(); },
          onEdit: (): void => { this.onEdit(); },
          onRegenerate: (): void => { this.onRegenerate(); },
          onFavorite: (): void => { this.onFavorite(this.plainText()); },
          onSwitch: (idx: number): void => { this.onSwitch(idx); },
        })
      }
      this.hostFooter()
    }
      .enabled(this.themeEpoch >= 0)
    .visibility(this.hasOnlyHiddenScreenFiles() ? Visibility.None : Visibility.Visible)
    .width('100%')
    .onSizeChange((oldSize: SizeOptions, newSize: SizeOptions): void => {
      if (Number(oldSize.height) !== Number(newSize.height)) this.onTextGrow();
    })
    .alignItems(this.message.role === 'user' ? HorizontalAlign.End : HorizontalAlign.Start)
    .padding({ top: 8, bottom: 8, left: this.highlighted ? 6 : 0, right: this.highlighted ? 6 : 0 })
    .backgroundColor(this.highlighted ? accentSoftBg(ACCENT) : Color.Transparent)
    .borderRadius(this.highlighted ? 14 : 0)
    .opacity(this.animateEntrance && !this.reduceMotion ? this.enterOpacity : 1)
    .translate({ y: this.animateEntrance && !this.reduceMotion ? this.enterY : 0 })
    .bindContentCover(this.imagePreviewOpen, this.MessageImagePreview(), {
      onWillDismiss: (): void => { this.imagePreviewOpen = false; },
    })
    .onAppear((): void => {
      if (!this.animateEntrance || this.reduceMotion) {
        this.enterOpacity = 1;
        this.enterY = 0;
        return;
      }
      animateTo({ duration: 220, curve: Curve.EaseOut }, (): void => {
        this.enterOpacity = 1;
        this.enterY = 0;
      });
    })
  }
}
