// ChatPage — 聊天页:消息流(text/reasoning/tool)+ 输入发送 + 流式更新
// 回路: runChatTurn(chat-domain) + OpenAIChatApi(RcpHttpClient)+ RDB 仓库(D-021)
// D-024:assistant 分支 — ◀ n/m ▶ 切换(selectMessageBranch) + 末条「重新生成」
//   (runRegenerateAt);D-041:regenerate 流式预览落地(目标节点行下渲染流式
//   快照,visual transforms 与 send 路径一致),MVP spinner 裁剪项清零
// D-038:图片输入 — PhotoViewPicker 选图 → data: URL → UIMessagePart[] 发送
//   (文本可空,图片不可空);渲染 Image(p.url)
// D-079b:物化即压缩(ImageCompress.compressImageAsDataUrl),对齐 FileEncoder 载荷
import {
  ACCENT, ACCENT_INK, accentSoftBg, BG, BODY, BODY2, ERROR, HEADER, INK, INK2, INK3,
  INK4, LABEL, LINE, LINE2, META, MONO_SMALL, OVERLAY, RADIUS, SIGNAL, STATUS_AMBER, STATUS_BLUE, SURFACE,
  SURFACE2, TEXT_STYLES, USER_BG, USER_INK, MOTION_OVERLAY,
} from '../design/tokens.ets';

import { router, promptAction, window, KeyboardAvoidMode } from '@kit.ArkUI';
import { clearArtifactInteractionOutside } from '../platform_impl/ArtifactInteraction.ets';
import { picker } from '@kit.CoreFileKit';
import { camera, cameraPicker } from '@kit.CameraKit';
import { util } from '@kit.ArkTS';
import type { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { FONT_MONO, FONT_SANS, FONT_SANS_MEDIUM, FONT_SANS_SEMIBOLD } from '../design/fonts.ets';
import { inputMethod } from '@kit.IMEKit';
import { photoAccessHelper } from '@kit.MediaLibraryKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { systemShare } from '@kit.ShareKit';
import { uniformTypeDescriptor as utd } from '@kit.ArkData';
import type {
  Conversation, MessageNode, UIMessage, UIMessagePart, UIMessagePartDocument, UIMessagePartImage,
  UIMessagePartMiniApp, Assistant, PendingUserMessage, PendingUserMessageMode, DisplaySetting,
  MessageSearchHit, UIMessagePartTool, ToolApprovalPartLocator,
  AgentTool, MessageChunk, OpenAIChatApi, AskedAnswers, ConversationCompact, ImageGuardSettings,
  VisionModelHealth, VisionProbeDeps, ProviderModel, ProviderSetting, SandboxActivityUiState,
  InteractiveTurnRunResult, ChatTimelineRow, SmartUiDocument, SmartUiDraftSource, SmartUiScalar,
  SmartUiStateValue, ChatEpisodeLedger, ChatEpisodeRecord, MessageReplyTo, ComposerReplyDraft, SpecialistBot,
  VoiceCallCardModel, VoiceCallRecapResult, VoiceHostAvailability, ReturnResultDeliveryStatus,
  GenUiEventReceipt, GenUiSubmissionPayload,
} from '@amber/chat-domain';
import {
  projectVoiceCallTimeline, currentMessages, makeConversation, newId, seedConversationWithPresets, nodeCurrentMessage,
  selectMessageBranch, deleteMessage, editMessage, buildChatTimelineRows, messageSignature, forkConversation, patchConversation,
  runAutoTitle, makeUserMessage, toText, messageCopyText, makeTextGenerationParams, pendingPreviewText, convertSteerToFollowup,
  invalidateCompacts, copyValidCompactsToConversation, ContextCompactionFailedError, recoverInterruptedRecipes,
  recoverInterruptedPlugins, recoverInterruptedSideEffectTools, recoverInterruptedWebMountGoals, estimateConversationInputTokens, formatNumberInt,
  formatContextTokens, nativeTokenizerForModel, loadSearchPrefs, SearchSettings, toolInputDisplayTitle, toolStaticLabel, humanToolTitle, toolInputAsJson,
  buildMentionRoleItems, MentionRoleItem, ConversationSummary, toChatModel,
  firstImageBlockingIssueForSend, inspectImageAttachment, imageAttachmentBlocksSend,
  reasoningLevelForModel, withReasoningLevelForModel, defaultReasoningLevelForModel, reasoningLevelsForModel,
  deriveSandboxActivities, mergeSandboxTimeline, idleSandboxActivity, withStepProgress, isActiveOperation,
  buildTopModelMenuGroups, loadProviders, loadDisplaySetting, makeDisplaySetting, isCloseEnoughToBottom,
  FOLLOW_BOTTOM_TOLERANCE_VP, makeMiniAppSetting, loadMiniAppSetting, runInteractiveTurn, type KernelPhase,
  appendSmartUiDraft, appendSmartUiContinuation, isExplicitSmartUiContinuation,
  buildCloudSuggestionContext, runContextAwareSuggestions,
  buildComposerReplyDraft, findLoadedMessageIndexByReplyTo,
  GENUI_EVENT_METADATA_KEY, findMatchingGenUiReceipts, canSubmitGenUiReceipt,
} from '@amber/chat-domain';
import type { MiniAppSetting } from '@amber/chat-domain';
import type { ConversationRecap, ConversationRecapNode, RecapState } from '@amber/chat-domain';
import { projectRecap, recapEligible, recapIsStale } from '@amber/chat-domain';
import { getConversationRecapService } from '../platform_impl/ConversationRecapSupport.ets';
import { ChatRecapPanel } from '../components/ChatRecapPanel.ets';
import { MarkdownText } from '../components/MarkdownText.ets';
import type { TopModelMenuGroup, ReasoningLevelOption, ReasoningLevel } from '@amber/chat-domain';
import {
  getChatRepository, getChatAssistants, resolveChatRuntime, ChatRuntime, getConversationRunService,
  getConversationTaskRunner,
  getChatKvStore, getCompactStore, ChatProviderChoice, prepareProviderApi, readTaskModelReference, TASK_TITLE_MODEL_KEY, TASK_SUGGESTION_MODEL_KEY, TASK_COMPRESS_MODEL_KEY,
  resolveTaskModelReference, loadTaskPrompts, TaskPrompts, initMcpManager, getAgentTaskTools,
  getAgentCronTools, hydrateSubAgentSetting, getSubAgentManager, isModelCouncilEnabled,
  APP_STORAGE_TASK_INBOX_SUB_AGENT_RUNS,
} from '../di/AppContainer.ets';
import type { SubAgentRun } from '@amber/chat-domain';
// Phase 1:消息流跟随底部(纯逻辑 helper,零 SDK 依赖;ChatPage 侧只做状态接线)
import {
  transitionOnUserScroll, transitionOnStreamUpdate, transitionOnGenerateEnd,
  transitionOnJumpToBottom, shouldScrollOnStreamUpdate,
  shouldScrollOnAppend,
} from '@amber/chat-domain';
import type { FollowMode } from '@amber/chat-domain';
// Phase 5:历史分页窗口加载(纯逻辑 helper;ChatPage 侧只做状态接线)
import {
  createInitialTimelineLoadState, applyTailWindow, beginLoadOlder,
  applyOlderPage, canLoadOlder, coversIndex, nextOlderPageOffset,
  mergeOlderNodes,
} from '@amber/chat-domain';
import type { ConversationTimelineLoadState } from '@amber/chat-domain';

import { compressImageAsDataUrl } from '../platform_impl/ImageCompress.ets';
import type { TokenUsage } from '@amber/chat-domain';
import { EntryAbortController } from '../platform_impl/EntryAbortController.ets';
import { JevCompletionNoticeView } from '../components/JevCompletionNotice.ets';
import { jevUnverifiedChanges, jevVerificationComposerAction } from '@amber/chat-domain';
import type { JevCompletionNotice, JevCompletionFacts, JevVerificationComposerAction } from '@amber/chat-domain';
import { currentJevApprovalSubjectHash } from '../platform_impl/JevApprovalTriage.ets';
import { beginConversationRun, beginConversationRestore, hasActiveConversationRuns,
  conversationRestoreVersion } from '../platform_impl/ConversationRunGuard.ets';
import { resolveEffectiveChatChoice, saveEffectiveChatChoice } from '../platform_impl/ChatModelSelectionSupport.ets';
import { countNativeContextTokens } from '../platform_impl/NativeTokenCounter.ets';
import { mutateAssistant } from '../platform_impl/AssistantMutation.ets';
import { DotText } from '../components/ui/DotMatrix.ets';
import { markWantRoutingReady } from '../entryability/EntryAbility.ets';
import { ChatProgressiveEdgeBlur } from '../components/chat/ChatProgressiveEdgeBlur.ets';
import { ChatTopBarOverlay } from '../components/chat/ChatTopBarOverlay.ets';
import type { BottomDockTab } from '../components/chat/AmberBottomModeBar.ets';
import {
  loadEpisodeLedger, subscribeEpisodeLedger, startNewEpisode, sealIfIdleTimeoutExceeded,
  getCachedEpisodeLedger, activeEpisodeHeaderTitle, refineEpisodeSummaryInBackground,
  type RefinedEpisodeSummary,
} from '../platform_impl/chat/ChatEpisodeStore.ets';
import { listFavoriteNodeIds, setNodeFavorite } from '../platform_impl/FavoriteStore.ets';
import { ChatArtifactShelf } from '../components/ChatArtifactShelf.ets';
import type { ConversationArtifactIndex, ConversationArtifactSource, ConversationDocumentArtifact } from '@amber/chat-domain';
import { collectConversationArtifacts, artifactSourceNodeIndex } from '@amber/chat-domain';

import { vibrator } from '@kit.SensorServiceKit';
import { WebMountHost, getWebMountSession, WebMountSurface } from '../platform_impl/WebMountSession.ets';
import type { WebMountHookBinding } from '../platform_impl/WebMountSession.ets';

import { ChatInput } from '../components/ChatInput.ets';
import type { ManualCompactionOutcome } from '../platform_impl/ContextCompactionSupport.ets';
import type { QuickMessage } from '../components/SlashCommandPanel.ets';
import { AgentMessageRow } from '../components/AgentMessageRow.ets';
import type { AgentMessageRowHostCapabilities } from '../components/AgentMessageRow.ets';
import { StreamingFrameRate } from '../components/StreamingFrameRate.ets';
import { NativeTimelineFollow } from '../components/NativeTimelineFollow.ets';
import { InteractiveMessageTimeline } from '../components/InteractiveMessageTimeline.ets';
import { SubAgentRunSheet } from '../components/SubAgentRunSheet.ets';
import { ChatMessageCopySheet } from '../components/ChatMessageCopySheet.ets';
import { ChatExportSheet } from '../components/ChatExportSheet.ets';
import { ChatCouncilRunSheet } from '../components/ChatCouncilRunSheet.ets';
import { ChatWorkspacePanel } from '../components/ChatWorkspacePanel.ets';
import type { ChatMessageArchiveSource } from '@amber/chat-domain';
import { ChatMessageToolPreviewSheet } from '../components/ChatMessageToolPreviewSheet.ets';
import { ChatMessageActionsSheet } from '../components/ChatMessageActionsSheet.ets';
import { AgentMessageActionsSheet } from '../components/AgentMessageActionsSheet.ets';
import {
  composerHorizontalPadding, conversationOffsetX, FOLD_TICK_KEY, headerEdgeBlurHeight,
  headerTopSpacerHeight, resolveShellLayout, WIDE_STAGE_PINNED_KV_KEY,
  WINDOW_HEIGHT_VP_KEY, WINDOW_WIDTH_VP_KEY, type ShellLayout,
} from '../design/adaptive.ets';
import {
  ChatStageSession, type PersonaStageTab, type StageArtifactSubKind, type StageContentKind, type StageRunSubKind,
} from '../platform_impl/chat/ChatStageSession.ets';
import { ChatStageHost } from '../components/chat/ChatStageHost.ets';
import { sha256HexUtf8 } from '../platform_impl/EntryLocalToolPorts.ets';
import { ensureSearchSdk } from '../platform_impl/SearchSdkInit.ets';
import {
  probeEntryOcrHealth, loadOcrSeed, OcrSeed,
} from '../platform_impl/OcrSupport.ets';
import { encodeImageDetailed } from '../platform_impl/EntryImageEncoder.ets';
import {
  AgentRuntimeSnapshot, defaultAgentRuntimeSnapshot, loadAgentRuntimeSnapshot,
} from '../platform_impl/AgentRuntimePrefs.ets';

import { readDocumentPreview } from '../platform_impl/DocumentSupport.ets';

import type { MiniAppPlatform } from '../platform_impl/MiniAppPlatform.ets';
import { imageGenToolAvailable } from '../platform_impl/ImageGenTool.ets';

import { JsSandboxHost } from '../platform_impl/JsSandboxTool.ets';

import { createNativePluginJsTransport } from '../platform_impl/NativePluginJsTransport.ets';
import type { ConversationRunSnapshot, ConversationRunHandle, ConversationRunCommand,
  ConversationSendCommand, ConversationRegenerateCommand, ConversationResumeCommand,
  ConversationEditCommand, ConversationVerdictCommand } from '../platform_impl/ConversationRunService.ets';
import { bindConversationBrowserPage } from '../platform_impl/ConversationBrowserGuard.ets';
import { SubAgentActivityStrip } from '../components/SubAgentActivityStrip.ets';
import { cleanupDeletedConversation } from '../platform_impl/ManagedFileStore.ets';
import { ChatSmartUiSession } from '../platform_impl/chat/ChatSmartUiSession.ets';
import type { ChatSmartUiSourceContext, SmartUiContinuationCapture } from '../platform_impl/chat/ChatSmartUiSession.ets';
import { ChatComposerPane } from '../components/chat/ChatComposerPane.ets';
import { ChatTimelineView, resolveChatTimelineRow } from '../components/chat/ChatTimelineView.ets';
import type { ChatPresentationPorts } from '../platform_impl/chat/ChatConversationPresentation.ets';
import type { ChatComposerPorts } from '../platform_impl/chat/ChatComposerSession.ets';
import type { ChatTimelineCallbacks } from '../platform_impl/chat/ChatTimelineSession.ets';
import { chatCompactionErrorText } from '../platform_impl/chat/ChatCompactionSupport.ets';
import { ChatConversationPresentation } from '../platform_impl/chat/ChatConversationPresentation.ets';
import { ChatComposerSession } from '../platform_impl/chat/ChatComposerSession.ets';
import type { PendingDoc } from '../platform_impl/chat/ChatComposerSession.ets';
import { ChatCloudDialogueSession, shortWorkItemId } from '../platform_impl/chat/ChatCloudDialogueSession.ets';
import {
  MacGatewayClient, MacGatewayError, loadDualSlotGateways, sameApprovalPairing, setActiveDialogueHost,
  type CloudDialogueEvent, type MacGatewaySession, type DualSlotGatewayConfig, type MacGatewayConnection,
} from '../platform_impl/MacGatewayClient.ets';
import type { CloudDialogueCardModel, MacDecisionTrustContext } from '@amber/chat-domain';
import { Icon } from '../components/ui/Icon.ets';
import {
  authenticateForMacDecision,
  isMacDecisionUnlockedForeground,
  describeCrossDeviceApprovalResult,
  describeCrossDeviceApprovalError,
  FOREGROUND_BIOMETRIC_WAITING_FEEDBACK,
  REMOTE_L3_SUSPENDED_FEEDBACK,
  type CrossDeviceApprovalUiFeedback,
} from '../platform_impl/MacGatewayTrustAuth.ets';
import { ChatModelContextSession } from '../platform_impl/chat/ChatModelContextSession.ets';
import { ChatModelMenuOverlay, ChatContextMeterOverlay, ChatCompactSummaryHost } from '../components/chat/ChatModelContextView.ets';
import { CloudModelPickerOverlay } from '../components/chat/CloudModelPickerSheet.ets';
import { ChatRunDetailsSession } from '../platform_impl/chat/ChatRunDetailsSession.ets';
import { ChatRunDetailsView, ChatSandboxStrip, ChatRunActivityStrip, ChatToolDenyOverlay } from '../components/chat/ChatRunDetailsView.ets';
import { ChatMessageActionsSession } from '../platform_impl/chat/ChatMessageActionsSession.ets';
import { ChatMessageActionsView } from '../components/chat/ChatMessageActionsView.ets';
import { ChatConversationDrawerSession } from '../platform_impl/chat/ChatConversationDrawerSession.ets';
import { ChatConversationDrawerView } from '../components/chat/ChatConversationDrawerView.ets';
import { ChatArtifactSession } from '../platform_impl/chat/ChatArtifactSession.ets';
import { ChatArtifactPanels } from '../components/chat/ChatArtifactPanels.ets';
import { ChatTimelineSession, buildRows, buildRowsFromNodes, TIMELINE_PAGE_SIZE } from '../platform_impl/chat/ChatTimelineSession.ets';
import { getChatSmartUiDraftStore } from '../platform_impl/SmartUiDraftSupport.ets';
import { mimeByName, readUriBytes, loadAttachDataUrl } from '../platform_impl/chat/ChatAttachmentIO.ets';
import { getAgentSoulSynchronizer, observeGatewaySoulRevision, syncAgentSoulFromCloud } from '../platform_impl/AgentSoulSync.ets';
import { observeGatewayMemoryRev, syncMemoryNow } from '../platform_impl/MemorySync.ets';
import { AgentEmbodimentSheet } from '../components/soul/AgentEmbodimentSheet.ets';
import {
  SpecialistBotEditorSheet, type SpecialistBotDraft,
} from '../components/chat/SpecialistBotEditorSheet.ets';
import {
  APP_STORAGE_MAIN_CONVERSATION_ID, APP_STORAGE_SPECIALIST_BOTS_EPOCH,
  ensureBotTargetConversation, getMainConversationIdSync, getSpecialistBotStore,
  hydrateMainConversationId, hydrateSpecialistBotStore, setMainConversationId, syncCachedMainSoulState,
} from '../platform_impl/SpecialistBotRuntime.ets';
import {
  consecutiveTurnToolFailures, projectEpisodeLedger, PersonaMoodStabilizer, resolvePersonaAvatarActivity,
  applyToolOutcomeResolutionToConversation,
  buildTaskInboxProjection, buildNotesWallProjection,
  cloudTodoExternalId, localTodoExternalId, macTodoExternalId, subAgentTodoExternalId,
  sanitizeNoteBody, stripNoteMarkdownSyntax,
  type AmberPersonaMood, type PersonaAvatarActivityKind, type ToolOutcomeResolution,
  type PersonalTodoItem, type NotesWallEntry, type ExternalTaskProjectionInput,
  type TaskInboxProjection,
} from '@amber/chat-domain';
import {
  APP_STORAGE_PERSONAL_TODOS_EPOCH, getPersonalTodoStore, hydratePersonalTodoStore,
} from '../platform_impl/PersonalTodoRuntime.ets';
import {
  APP_STORAGE_AGENT_NOTES_EPOCH, getAgentNotesStore, hydrateAgentNotesStore,
} from '../platform_impl/AgentNotesRuntime.ets';
import { VoiceCallController, type VoiceCallRecapPersistOutcome, type VoiceCallTextDocument } from '../platform_impl/voice/VoiceCallController.ets';
import {
  loadVoiceCoreMemories,
  pickVoiceImagesFromGallery,
  takeVoicePhotoWithCamera,
  pickVoiceDocumentInCall,
  readPreservedVoiceAttachmentText,
  readVoiceHostAvailability,
  dispatchVoiceRemoteHostPrompt,
  persistVoiceCallRecapItems,
  generateVoiceCallRecapText,
  fetchVoiceRemotePendingApprovals,
  resolveVoiceRemotePendingApproval,
} from '../platform_impl/voice/VoiceCallHostWiring.ets';
import {
  autoAcceptIncomingHandoff,
  continueCheckpointInConversation,
  continueHandoffInConversation,
  handleIncomingReturnResultHandoff,
  refreshPendingCrossDeviceDelegations,
  sendStoredConversationHandoff,
  persistCloudDeviceCallReceipt,
  trySubmitCloudMacTask,
  type AcceptHandoffConversationResult,
} from '../platform_impl/CrossDeviceToolsRuntime.ets';
import {
  APP_STORAGE_CONTINUITY_EVENT_TICK,
  getCrossDeviceContinuityRuntime,
  setActiveChatConversationId,
  takeInitialHandoffConversationId,
  type TopBarHandoffPreviewSignal,
  type TopBarWhisperSignal,
} from '../platform_impl/CrossDeviceContinuityRuntime.ets';
import type {
  PendingApprovalItem, ApprovalResolveDecision, ApprovalResolveResponse, CloudDialogueAttachmentInput,
  ConversationHandoffItem, UIMessagePartCrossDeviceCard, HandoffRecentMessage,
  AmberRelayItemDetail, AmberRelayItemMeta, CrossDeviceCardStatus, JsonObject,
  DeviceCapabilitiesSnapshot, CrossDeviceSseEnvelope, CrossDeviceSseState,
  HandoffOriginPointer, CrossDeviceDeepLinkTarget, CrossDeviceCallReceipt,
  RawPendingApprovalItem, RawConversationHandoffItem,
  DeviceEvent, RawHandoffContinuityPacket, TopBarDynamicSlotModel,
} from '@amber/chat-domain';
import {
  canApprovePendingWithBiometrics, needsBiometricForPendingApproval,
  pendingApprovalSourceLabel, isCrossDeviceEndpointUnsupportedStatus,
  extractHandoffOriginFromConversation, selectDefaultHandoffTarget,
  humanPlatformLabel,
  normalizePendingApprovalItem, normalizeConversationHandoffItem,
  normalizeHandoffContinuityPacket,
  normalizeRelayItemMeta, resolveTopBarDynamicSlot,
  canRefreshScreenCard, collectProcessScreenshots,
  parseSseDialogueProcess,
  makeApprovalCrossDeviceCard, makeFileCrossDeviceCard,
  makeUserHandoffOutboundAuthorization,
  readApprovalCardPayload, readFileCardPayload, readHandoffCardPayload, readScreenCardPayload,
  updateCrossDeviceCardStatus, upsertCrossDeviceCardInConversation, findCrossDeviceCardInConversation,
  CrossDeviceInboxDeduper, sameGatewaySlotPairing,
} from '@amber/chat-domain';
import {
  fetchCrossDeviceInbox,
  getCachedOnlineDevices,
  refreshCachedOnlineDevices,
  resolveCrossDeviceApproval,
  reportHarmonyDeviceContext,
  dismissIncomingHandoff,
  requestRemoteScreenPeek,
  screenRelayTracker,
  saveBase64MediaToLocalFile,
  type CrossDeviceInboxPollResult,
  type RemoteScreenPeekResult,
} from '../platform_impl/CrossDeviceWave2Runtime.ets';
import { getCrossDeviceSseRuntime } from '../platform_impl/CrossDeviceSseRuntime.ets';
import { WANT_XDEV_DEEPLINK_KEY, WANT_XDEV_DEEPLINK_SEQ_KEY } from '../entryability/EntryAbility.ets';
import type { CrossDeviceCardAction } from '../components/CrossDeviceCardView.ets';
import { fileIo } from '@kit.CoreFileKit';
import { setVoiceCallPageVisible, startVisibleVoiceCall, voiceCallOwnedByAnotherPage } from '../platform_impl/voice/VoiceCallTools.ets';
import { VoiceWebRtcBridgeHost } from '../platform_impl/voice/WebRtcAudioBridge.ets';
import { VoiceCallTranscriptSheet } from '../components/voice/VoiceCallTranscriptSheet.ets';
import { sharedUnifiedTtsEngine } from '../platform_impl/voice/UnifiedStreamingTtsEngine.ets';

// D-122:沙盒 sheet 代码块底色(设置面 ROW 惯例同值)
interface ChatArchiveRouteParams { conversationId: string; nodeId: string; }

const ROW: string = SURFACE2;

// accent rgba 混色(建议 chips 描边等;与 tokens 令牌 #RRGGBB 配合)
// 1:1 原型空态 hero 轮换句(3.2s 淡入淡出)
const GREETINGS: string[] = [
  '今天想一起推进什么？', '随时告诉我，我来拆解处理。', '描述一下，就搭给你看。', '有需要我记住的事吗？', '让四个模型辩一场？',
];

const HILOG_DOMAIN: number = 0x0001;
const HILOG_TAG: string = 'DeepRead.ChatPage';

type MsgRow = ChatTimelineRow;

// holder 模式:跨 then 传递 runtime(ArkTS 闭包收窄限制 + arkts-no-obj-literals-as-types)
interface RuntimeHolder {
  rt: ChatRuntime | null;
}

// holder 模式:drain 的 append 失败时跨 then 回灌该 dispatch
interface PendingRequeueHolder {
  msg: PendingUserMessage | null;
}

interface KernelRunOutcome {
  conversation: Conversation;
  result: InteractiveTurnRunResult | null;
}

// Replacing ChatPage can overlap the previous page's last network request.
let crossDeviceInboxTail: Promise<void> = Promise.resolve();

interface CrossDeviceInboxCheckpoint {
  since: number;
  eventKeys: string[];
}

@Entry
@Component
struct ChatPage {
  @StorageProp('themeEpoch') themeEpoch: number = 0; // 主题重建订阅(勿删):epoch 递增即重读令牌
  @StorageProp('statusBarHeight') statusBarHeight: number = 44;
  // P4:底部导航条安全区高度(EntryAbility 全屏布局避让区 bottomRect,vp;0=手势导航全隐藏)
  @StorageProp('navBarHeight') navBarHeight: number = 0;
  // 主题切换时触发整页重建(build 重读可变令牌)
  @StorageProp('darkMode') darkMode: boolean = false;
  @StorageProp('accentColor') accentColorStore: string = ACCENT;
  @StorageProp('agentSoulDisplayName') agentSoulDisplayName: string = 'Amber';
  @StorageProp('agentSoulTagline') agentSoulTagline: string = '';
  @StorageProp('agentSoulIsDefault') agentSoulIsDefault: boolean = true;
  @StorageProp(APP_STORAGE_SPECIALIST_BOTS_EPOCH) specialistBotsEpoch: number = 0;
  @StorageProp(APP_STORAGE_MAIN_CONVERSATION_ID) mainConversationIdStore: string = '';
  @StorageProp('activeArtifactInteraction') activeArtifactInteraction: string = '';
  @StorageProp('chatStorageDegraded') storageDegraded: boolean = false;
  @StorageProp('reduceMotion') reduceMotion: boolean = false;
  // 折叠屏 / 宽屏三档布局订阅（design/adaptive.ets）：窗口尺寸与折叠态变化驱动无损迁移
  @StorageProp(WINDOW_WIDTH_VP_KEY) @Watch('onWindowMetricsChanged') windowWidthVp: number = 0;
  @StorageProp(WINDOW_HEIGHT_VP_KEY) @Watch('onWindowMetricsChanged') windowHeightVp: number = 0;
  @StorageProp(FOLD_TICK_KEY) @Watch('onFoldTickChanged') foldTick: number = 0;
  @State stage: ChatStageSession = new ChatStageSession();
  @State timelineReflowOpacity: number = 1;
  private foldAnchorAtBottom: boolean = true;
  private foldAnchorMessageId: string = '';
  private foldAnchorPending: boolean = false;
  private foldAnchorCapturedAt: number = 0;
  private foldRestoreTimer: number = -1;
  private lastObservedArtifactCount: number = -1;
  private lastObservedTaskBadge: number = -1;
  private lastObservedNotesBadge: number = -1;
  // 两栏左栏高亮的会话(conversation 非响应式,在 attachConversationRun 统一入口同步)
  // conversation 非响应式:尾窗先置 conversationLoaded,全量会话晚一拍才到;
  //   到达时递增,让空态 hero 的判断重算(否则两步间若有重绘,hero 永远不出现)
  // 产物架(iOS artifact shelf 对齐:消息 part 派生的图片/文档/小应用陈列)
  // D0-12:同名文档版本对比(soul diff 同款诚实行级摘要)
  // Return-to-page forces rebuild, reads latest theme tokens (background pages in stack don't receive StorageProp updates)
  @State themeTick: number = 0;
  // 1:1 原型 slideInR .28s ease-out:整页入场
  @State pageEnterOpacity: number = 0;
  @State pageEnterX: number = 20;
  // 头部悬浮层:scrollTop>4 玻璃化
  // 空态 hero 问候语轮换(3.2s 淡入淡出)
  @State greetIdx: number = 0;
  @State greetOpacity: number = 1;
  @State highlightedMessageId: string = '';
  private highlightTimer: number = -1;
  private greetTimer: number = -1;
  private cursorTimer: number = -1;
  private pageAlive: boolean = false;
  // 页面被子路由覆盖时仍存活；IME 和异步 UI 刷新必须遵守可见性。
  @State private pageVisible: boolean = false;
  private hasShownOnce: boolean = false;
  @State greetName: string = '';
  @State cursorOn: boolean = true;
  // Phase 5:历史分页窗口 — this.presentation.conversation 恒全量(生成/checkpoint/上下文),
  //   rows 只承载尾部窗口 + 已上滑加载的历史页(展示层)
  // 最近一次历史页前插计数(锚点补偿已在加载回调内就地执行,无需持久读)
  // D0-10:@Watch 驱动草稿持久化(任何赋值点 — 发送清空/手动输入 — 都落 KV)
  // P2: native Smart UI state stays page-owned and keyed by message source identity.
  @State @Watch('syncTopBarMood') presentation: ChatConversationPresentation = new ChatConversationPresentation();
  @State composer: ChatComposerSession = new ChatComposerSession();
  @State @Watch('syncTopBarMood') cloudDialogue: ChatCloudDialogueSession = new ChatCloudDialogueSession();
  @State modelContext: ChatModelContextSession = new ChatModelContextSession();
  @State runDetails: ChatRunDetailsSession = new ChatRunDetailsSession();
  @State messageActions: ChatMessageActionsSession = new ChatMessageActionsSession();
  @State drawer: ChatConversationDrawerSession = new ChatConversationDrawerSession();
  @State artifacts: ChatArtifactSession = new ChatArtifactSession();
  @State @Watch('syncTopBarMood') timeline: ChatTimelineSession = new ChatTimelineSession();
  @State smartUi: ChatSmartUiSession = new ChatSmartUiSession();
  @State voiceCall: VoiceCallController = new VoiceCallController();
  @State voiceCallSheetOpen: boolean = false;
  @State selectedVoiceCallCard: VoiceCallCardModel | null = null;
  private pendingVoiceCallConversationId: string = '';
  private pendingVoiceCallAllowsPermissionPrompt: boolean = false;
  // D-087:任务模型选择快照(compress/title/suggestion;aboutToAppear 异步加载,
  //   与 ocrSeed/searchSettings 同档;null = 未解析或无可用模型 → 回退 chat 运行态)
  private compressChoice: ChatProviderChoice | null = null;
  private taskChoicesLoaded: boolean = false;
  // D-094:任务提示词快照(compress 同步工具构建位使用;aboutToAppear 加载,
  //   与 compressChoice/ocrSeed 同档;title/suggestion 走调用时新取)
  private taskPromptsCache: TaskPrompts | null = null;
  // D-070:搜索偏好(aboutToAppear 异步加载;SearchTools 工具组输入)
  // D0-9:@State 化(输入区搜索开关图标态需随 toggle 重绘)
  // D-130:cron 四工具(aboutToAppear 异步水合,与 searchSettings 同档;
  //   水合完成前的极早轮次不带 cron 工具 — 异步加载时序等价先例)
  private agentCronToolsCache: AgentTool[] = [];
  // D-131:AgentTaskTools 六件,与 cron 共用 AgentTaskStore/调度器缓存。
  private agentTaskToolsCache: AgentTool[] = [];
  // D-132c:SubAgentTools 五件(每会话动态挂载)。parentToolsProvider 为惰性闭包,
  //   读 baseToolsCache(在 buildToolLoop 内 step-4 设置),保证只暴露已 profile
  //   的 parent base tools,不含 subagent_* 自身。subagentEnabled + 会话存在才挂载。
  // D0-8:@提及候选角色(aboutToAppear/onPageShow 装配;空数组 = 输入区不启用面板)
  // M2.1:ReasoningPicker 段集 + 当前档位(模型感知;aboutToAppear 装配,选档位时刷新)
  // 当前模型内部 id(ReasoningPicker 记忆 key;refreshReasoningPicker 设置)
  // D-108:拒绝理由弹窗态(ToolDenyReasonDialog;空 = 关闭)
  // D-110:上下文用量指示(ContextUsageIndicator)— compacts/窗口快照 + 压缩活动计数
  // TopModelMenu:顶部模型快速切换下拉(Android TopModelMenu.kt)
  @State composerHeight: number = 132;
  @State @Watch('syncMacTaskPolling') bottomDockTab: BottomDockTab = 'chat';
  @State private macTaskSessions: MacGatewaySession[] = [];
  private macTaskPollTimer: number = -1;
  private macTaskRefreshInFlight: boolean = false;
  @State private busyCrossDeviceCardId: string = '';
  private handoffSourceId: string = '';
  @State private handoffSheetOpen: boolean = false;
  @State private handoffTargetDevices: DeviceCapabilitiesSnapshot[] = [];
  @State private handoffSelectedDeviceId: string = '';
  @State private handoffOriginReturnBusy: boolean = false;
  @State private macUpgradeBannerDismissed: boolean = false;
  @StorageProp(WANT_XDEV_DEEPLINK_SEQ_KEY) @Watch('onCrossDeviceDeepLinkChanged') private xdevDeepLinkSeq: number = 0;
  private lastHandledDeepLinkSeq: number = 0;
  private crossDevicePollTimer: number = -1;
  private crossDeviceRefreshInFlight: boolean = false;
  private crossDevicePollEpoch: number = 0;
  private crossDeviceRefreshOnResume: boolean = false;
  @State private handoffBusy: boolean = false;
  private acceptingHandoffPreview: boolean = false;
  private unsubSseEvents: (() => void) | null = null;
  private unsubSseState: (() => void) | null = null;
  private unsubDeviceEvents: (() => void) | null = null;
  @StorageProp(APP_STORAGE_CONTINUITY_EVENT_TICK) private continuityEventTick: number = 0;
  @State private dismissedDynamicSlotKeys: string[] = [];
  @State private foregroundDewText: string = '';
  @State private foregroundDewKey: string = '';
  @State private offscreenArtifactKey: string = '';
  private offscreenArtifactNodeId: string = '';
  private lastSeenPasteboardText: string = '';
  private foregroundDewTimer: number = -1;
  @State private busyCloudCardKey: string = '';
  @State private busyCloudCardAction: string = '';
  @State episodeHeaderTitle: string = '';
  @State embodimentSheetOpen: boolean = false;
  @State botEditorOpen: boolean = false;
  @State editingSpecialistBot: SpecialistBot | null = null;
  private suspendedMainFollowupId: string = '';
  private viewedBotConversationId: string | null = null;
  @State turnStepsSheetOpen: boolean = false;
  @State turnStepsTitle: string = '';
  @State turnStepsTools: UIMessagePartTool[] = [];
  @State turnStepsReasoning: string[] = [];
  @State topBarMood: AmberPersonaMood = 'idle';
  private moodStabilizer: PersonaMoodStabilizer = new PersonaMoodStabilizer();
  private moodTimer: number = -1;
  private unsubEpisodeLedger: (() => void) | null = null;
  private boundEpisodeConvId: string = '';
  // 装配请求由关闭/离页失效，迟到回调不能重开菜单或覆盖下一次请求。
  // D-038:待发图片(data: URL 物化,发送后清空)
  // D-041:regenerate 流式预览(目标节点行下渲染;完成后清空)
  // D-048:发送排队;D-052:KV 持久化(进程死亡恢复,PendingMessageStore 语义)
  // D-122:沙盒活动时间线(ChatPage.kt:500-536)— live 单槽订阅 + 步骤选择
  //   (-1 = 最新,:523-527 coerceIn 等价)+ sheet 开关
  // SubAgent run sheet
  // Copy sheet
  // Phase 6:消息长按动作 sheet
  // Phase 6:会话抽屉
  // Tool preview sheet
  // D-050:重试状态文案(strings.xml:386;null = 清除)
  // Retain raw service references for comparison, rather than ArkUI-observed part proxies.
  // Phase 2:停止生成收口 + 流式 checkpoint
  // 最后一次 raw 快照(onRawFlushSnapshot;checkpoint 投影基)
  // checkpoint 保存 promise 尾(串行化落库,不阻塞 provider chunk 回调)
  @StorageProp('appBackgrounded') @Watch('onAppBackgroundChanged') private appBackgrounded: boolean = false;

  private onAppBackgroundChanged(): void {
    this.syncStreamingFrameRate();
    if (this.appBackgrounded) this.clearForegroundDew();
    else this.probeForegroundDew();
  }

  private syncStreamingFrameRate(): void {
    this.presentation.setAppBackgrounded(this.appBackgrounded);
    this.syncMacTaskPolling();
    const conversationId: string | null = this.presentation.conversation?.id ?? null;
    if (this.appBackgrounded) {
      this.clearBotConversationViewed();
      this.stopCrossDevicePolling();
    } else if (conversationId !== null) {
      this.markBotConversationViewed(conversationId);
    }
    if (this.appBackgrounded) this.resetTopBarMood();
    else {
      this.syncTopBarMood();
      this.tryAutoStartVoiceCall();
      this.startCrossDevicePolling();
    }
  }

  private clearForegroundDew(): void {
    if (this.foregroundDewTimer !== -1) {
      clearTimeout(this.foregroundDewTimer);
      this.foregroundDewTimer = -1;
    }
    this.foregroundDewText = '';
    this.foregroundDewKey = '';
  }

  private probeForegroundDew(): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    if (this.composer.inputText.trim().length > 0) return;
    try {
      const board: pasteboard.SystemPasteboard = pasteboard.getSystemPasteboard();
      if (!board.hasDataSync()) return;
      const data: pasteboard.PasteData = board.getDataSync();
      const rawText: string = (data.getPrimaryText() ?? '').trim();
      if (rawText.length === 0 || rawText.length > 4000) return;
      if (rawText === this.lastSeenPasteboardText) return;
      this.lastSeenPasteboardText = rawText;
      this.clearForegroundDew();
      this.foregroundDewText = rawText;
      this.foregroundDewKey = `dew:${Date.now()}`;
      this.foregroundDewTimer = setTimeout((): void => {
        this.foregroundDewTimer = -1;
        if (this.pageAlive) this.clearForegroundDew();
      }, 18000);
    } catch (_e) {
      // 剪贴板不可读或权限受限时静默忽略
    }
  }

  private tryAutoStartVoiceCall(): void {
    const id: string = this.pendingVoiceCallConversationId;
    if (id.length === 0 || !this.pageAlive || !this.pageVisible || this.appBackgrounded
      || this.presentation.conversation?.id !== id) return;
    this.pendingVoiceCallConversationId = '';
    startVisibleVoiceCall(id, this.pendingVoiceCallAllowsPermissionPrompt).then((status: string): void => {
      if (!this.pageAlive || !this.pageVisible) return;
      if (status === 'busy_in_other_conversation') {
        promptAction.showToast({ message: '另一个对话正在通话，请先结束那通电话。' });
      } else if (status === 'permission_required') {
        promptAction.showToast({ message: '请允许 Amber 使用麦克风后再发起通话。' });
      }
    }).catch((error: Error): void => {
      hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'auto start voice call failed: %{public}s', error.message);
    });
  }

  private markBotConversationViewed(conversationId: string): void {
    if (this.pageVisible && !this.appBackgrounded) {
      this.viewedBotConversationId = conversationId;
      getSpecialistBotStore().setActiveViewedConversation(conversationId).catch((): void => {});
    }
  }

  private clearBotConversationViewed(): void {
    getSpecialistBotStore().clearActiveViewedConversation(this.viewedBotConversationId);
    this.viewedBotConversationId = null;
  }
  // D-072:agent_runtime 快照(transform 调用时读 = Android settingsFlow.value 语义)
  private agentRuntime: AgentRuntimeSnapshot = defaultAgentRuntimeSnapshot();
  // generate_image 装配门(execute 仍实时解析;aboutToAppear/onPageShow 探测刷新)
  // MiniApp:miniapp setting 快照(enabled 门;aboutToAppear 加载,
  //   transform 调用时读 = Android ctx.settings.agentRuntime.miniApp 语义)
  private miniAppSetting: MiniAppSetting = makeMiniAppSetting();
  // 页面退订可见状态；运行服务继续持有会话，离页不取消正在生成的内容。
  aboutToDisappear(): void {
    this.clearComposerSuggestions();
    AppStorage.setOrCreate<string>('activeArtifactInteraction', '');
    this.pageAlive = false;
    this.pageVisible = false;
    setVoiceCallPageVisible(this.voiceCall, false);
    this.syncMacTaskPolling();
    this.clearBotConversationViewed();
    this.resetTopBarMood();
    this.presentation.dispose();
    this.composer.dispose();
    this.cloudDialogue.dispose();
    this.modelContext.dispose();
    this.runDetails.dispose();
    this.messageActions.dispose();
    this.drawer.dispose();
    this.artifacts.dispose();
    this.voiceCall.dispose();
    if (!voiceCallOwnedByAnotherPage(this.voiceCall) && sharedUnifiedTtsEngine.isSpeaking()) sharedUnifiedTtsEngine.stop();
    this.timeline.dispose();
    this.smartUi.dispose();
    if (this.unsubEpisodeLedger !== null) {
      this.unsubEpisodeLedger();
      this.unsubEpisodeLedger = null;
    }
    if (this.greetTimer !== -1) { clearInterval(this.greetTimer); this.greetTimer = -1; }
    if (this.cursorTimer !== -1) { clearInterval(this.cursorTimer); this.cursorTimer = -1; }
    if (this.highlightTimer !== -1) { clearTimeout(this.highlightTimer); this.highlightTimer = -1; }
    if (this.foldRestoreTimer !== undefined && this.foldRestoreTimer !== -1) {
      clearTimeout(this.foldRestoreTimer);
      this.foldRestoreTimer = -1;
    }
    this.clearForegroundDew();
    this.stopCrossDevicePolling();
  }

  private startCrossDevicePolling(): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    const sse = getCrossDeviceSseRuntime();
    if (this.unsubDeviceEvents === null) {
      this.unsubDeviceEvents = getCrossDeviceContinuityRuntime().subscribe(
        (ev: DeviceEvent, conn: MacGatewayConnection): void => { this.handleRealtimeDeviceEvent(ev, conn); },
      );
    }
    if (this.unsubSseEvents === null) {
      this.unsubSseEvents = sse.subscribe((env: CrossDeviceSseEnvelope): Promise<void> =>
        this.handleCrossDeviceSseEnvelope(env));
    }
    if (this.unsubSseState === null) {
      this.unsubSseState = sse.subscribeState((state: CrossDeviceSseState): void => {
        this.cloudDialogue.setSseConnected(!sse.shouldUseFallbackPolling());
        if (state === 'connected') {
          this.stopFallbackPollTimerOnly();
        } else if (this.pageAlive && this.pageVisible && !this.appBackgrounded) {
          this.ensureFallbackPollTimer();
        }
      });
    }
    this.cloudDialogue.setSseConnected(!sse.shouldUseFallbackPolling());
    if (this.crossDeviceRefreshInFlight) this.crossDeviceRefreshOnResume = true;
    else this.refreshCrossDeviceInbox();
    if (!sse.isConnected()) {
      this.ensureFallbackPollTimer();
    } else {
      this.stopFallbackPollTimerOnly();
    }
    this.onCrossDeviceDeepLinkChanged();
  }

  private ensureFallbackPollTimer(): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    if (this.crossDevicePollTimer !== -1) return;
    this.crossDevicePollTimer = setInterval((): void => {
      if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
      const sse = getCrossDeviceSseRuntime();
      if (sse.isConnected()) {
        this.stopFallbackPollTimerOnly();
        return;
      }
      if (sse.shouldUseFallbackPolling()) {
        this.refreshCrossDeviceInbox();
      }
    }, 10000);
  }

  private stopFallbackPollTimerOnly(): void {
    if (this.crossDevicePollTimer !== -1) {
      clearInterval(this.crossDevicePollTimer);
      this.crossDevicePollTimer = -1;
    }
  }

  private stopCrossDevicePolling(): void {
    this.crossDevicePollEpoch++;
    this.crossDeviceRefreshOnResume = false;
    this.stopFallbackPollTimerOnly();
    if (this.unsubSseEvents !== null) {
      this.unsubSseEvents();
      this.unsubSseEvents = null;
    }
    if (this.unsubSseState !== null) {
      this.unsubSseState();
      this.unsubSseState = null;
    }
    if (this.unsubDeviceEvents !== null) {
      this.unsubDeviceEvents();
      this.unsubDeviceEvents = null;
    }
  }

  private handleRealtimeDeviceEvent(ev: DeviceEvent, conn: MacGatewayConnection): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    if (ev.type === 'approval.resolved' && ev.payload !== undefined) {
      const envelope: CrossDeviceSseEnvelope = {
        eventSeq: ev.seq, eventId: `${ev.seq}`, type: ev.type, occurredAtMs: ev.createdAtMs, payload: ev.payload,
      };
      this.handleCrossDeviceSseEnvelope(envelope, conn).catch((): void => {});
    }
    if (ev.type === 'approval.pending' || ev.type === 'approval.resolved'
      || ev.type === 'handoff.created' || ev.type === 'relay.created') {
      if (this.crossDeviceRefreshInFlight) this.crossDeviceRefreshOnResume = true;
      else this.refreshCrossDeviceInbox();
    }
  }

  private isDeviceControlRunning(): boolean {
    const live = this.runDetails.liveActivity;
    return this.presentation.sending && live !== null && live.status === 'running'
      && (live.toolName === 'device_call' || live.toolName === 'device_screen_snapshot' || live.toolName === 'device_screen_record');
  }

  private updateOffscreenArtifactState(startIdx: number, endIdx: number): void {
    const conv: Conversation | null = this.presentation.conversation;
    const rows: MsgRow[] = this.timeline.rows;
    if (conv === null || rows.length === 0 || startIdx < 0 || endIdx < 0) {
      if (this.offscreenArtifactKey.length > 0) {
        this.offscreenArtifactKey = '';
        this.offscreenArtifactNodeId = '';
      }
      return;
    }
    let foundKey: string = '';
    let foundNodeId: string = '';
    for (let i: number = rows.length - 1; i >= 0; i--) {
      const row: MsgRow = rows[i];
      if (row.message.role !== 'assistant') continue;
      const listIdx: number = this.timeline.listIndexForRow(i);
      if (listIdx < 0 || (listIdx >= startIdx && listIdx <= endIdx)) continue;
      let hasHighValue: boolean = false;
      for (const part of row.message.parts) {
        if (part.type === 'document' || part.type === 'mini_app' || part.type === 'image') {
          hasHighValue = true;
          break;
        }
      }
      if (!hasHighValue) continue;
      foundKey = `art:${conv.id}:${row.nodeId}`;
      foundNodeId = row.nodeId;
      break;
    }
    if (foundKey !== this.offscreenArtifactKey) {
      this.offscreenArtifactKey = foundKey;
      this.offscreenArtifactNodeId = foundNodeId;
    }
  }

  private pendingSlotApproval(): MsgRow | null {
    const now: number = Date.now();
    for (let i: number = this.timeline.rows.length - 1; i >= 0; i--) {
      const row: MsgRow = this.timeline.rows[i];
      for (const part of row.message.parts) {
        if (part.type === 'tool' && part.approvalState.type === 'pending') return row;
        if (part.type === 'crossDeviceCard' && part.kind === 'approval' && part.status === 'pending') {
          const expiry: number = readApprovalCardPayload(part).expiresAt;
          if (expiry <= 0 || now < expiry) return row;
        }
      }
    }
    return null;
  }

  private retryableGenerationNode(): string {
    if (this.presentation.sending || this.presentation.errorMsg.trim().length === 0
      || this.presentation.currentRunId.length === 0) return '';
    for (let i: number = this.timeline.rows.length - 1; i >= 0; i--) {
      const row: MsgRow = this.timeline.rows[i];
      if ((row.message.role === 'assistant' || row.message.role === 'user')
        && !row.message.parts.some((part: UIMessagePart): boolean => part.type === 'crossDeviceCard')) return row.nodeId;
    }
    return '';
  }

  private positionDynamicSlotTarget(nodeId: string): boolean {
    const index: number = this.presentation.conversation?.messageNodes.findIndex(
      (node: MessageNode): boolean => node.id === nodeId,
    ) ?? -1;
    if (index < 0) return false;
    this.timeline.followMode = 'paused';
    this.timeline.positionToTargetNode(nodeId, index);
    return true;
  }

  private resolveCurrentTopBarDynamicSlot(): TopBarDynamicSlotModel | null {
    // 读取 continuityEventTick 触发 V1 响应式重算
    if (this.continuityEventTick < 0 || !this.pageVisible || this.appBackgrounded) return null;
    const runtime = getCrossDeviceContinuityRuntime();
    const handoffPreview: TopBarHandoffPreviewSignal | null = runtime.currentHandoffPreviewSignal();
    const whisper: TopBarWhisperSignal | null = runtime.currentWhisperSignal();
    const approval: MsgRow | null = this.pendingSlotApproval();
    const retryTarget: string = this.retryableGenerationNode();
    const hasForegroundDew: boolean = this.foregroundDewText.length > 0
      && this.foregroundDewKey.length > 0
      && this.composer.inputText.trim().length === 0;
    const dismissedSet: Set<string> = new Set<string>(this.dismissedDynamicSlotKeys);
    return resolveTopBarDynamicSlot({
      hasPendingApproval: approval !== null,
      approvalDismissKey: `approval:${approval?.message.id ?? ''}`,
      hasDeviceControlRunning: this.isDeviceControlRunning(),
      emergencyStopDismissKey: `stop:${this.presentation.currentRunId}:${this.runDetails.liveActivity?.toolCallId ?? ''}`,
      hasRecoverableFailure: retryTarget.length > 0,
      retryErrorDismissKey: `err:${this.presentation.currentRunId}:${retryTarget}`,
      hasHandoffReady: handoffPreview !== null,
      handoffDismissKey: handoffPreview?.id,
      handoffRemoteRunning: handoffPreview?.remoteRunning === true,
      hasForegroundDew,
      foregroundDewDismissKey: this.foregroundDewKey,
      hasWhisper: whisper !== null,
      whisperDismissKey: whisper?.id,
      hasOffscreenArtifact: this.offscreenArtifactKey.length > 0,
      offscreenArtifactDismissKey: this.offscreenArtifactKey,
      dismissedKeys: dismissedSet,
    });
  }

  private handleDismissDynamicSlot(slot: TopBarDynamicSlotModel): void {
    if (this.resolveCurrentTopBarDynamicSlot()?.dismissKey !== slot.dismissKey) return;
    if (slot.dismissKey.length > 0 && this.dismissedDynamicSlotKeys.indexOf(slot.dismissKey) < 0) {
      this.dismissedDynamicSlotKeys = this.dismissedDynamicSlotKeys.slice(-63).concat([slot.dismissKey]);
    }
    if (slot.kind === 'foreground_dew') {
      this.clearForegroundDew();
    } else if (slot.kind === 'handoff_ready') {
      getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(slot.dismissKey);
    } else if (slot.kind === 'whisper') {
      getCrossDeviceContinuityRuntime().clearWhisperSignal(slot.dismissKey);
    } else if (slot.kind === 'retry_error') {
      this.presentation.errorMsg = '';
    }
  }

  private handleTriggerDynamicSlot(slot: TopBarDynamicSlotModel): void {
    if (this.resolveCurrentTopBarDynamicSlot()?.dismissKey !== slot.dismissKey) return;
    if (slot.kind === 'approval') {
      const approval: MsgRow | null = this.pendingSlotApproval();
      if (approval !== null && !this.positionDynamicSlotTarget(approval.nodeId)) this.scrollToActiveTail();
      return;
    }
    if (slot.kind === 'emergency_stop') {
      this.presentation.requestStop();
      promptAction.showToast({ message: '已请求停止本次运行', duration: 1600 });
      return;
    }
    if (slot.kind === 'retry_error') {
      const nodeId: string = this.retryableGenerationNode();
      if (nodeId.length > 0) this.presentation.regenerate(nodeId);
      return;
    }
    if (slot.kind === 'foreground_dew') {
      const text: string = this.foregroundDewText;
      this.clearForegroundDew();
      if (text.length > 0) {
        const cur: string = this.composer.inputText;
        this.composer.setInputText(cur.trim().length > 0 ? `${cur}\n${text}` : text);
        promptAction.showToast({ message: '已填入输入框', duration: 1400 });
      }
      return;
    }
    if (slot.kind === 'offscreen_artifact') {
      if (!this.positionDynamicSlotTarget(this.offscreenArtifactNodeId)) {
        this.openArtifactShelfSurface();
      }
    }
  }

  private async handleAcceptHandoffPreview(signal: TopBarHandoffPreviewSignal): Promise<void> {
    const runtime = getCrossDeviceContinuityRuntime();
    if (this.acceptingHandoffPreview || !this.pageVisible || this.appBackgrounded
      || runtime.currentHandoffPreviewSignal()?.id !== signal.id) return;
    const kv = getChatKvStore();
    this.acceptingHandoffPreview = true;
    try {
      if (signal.kind === 'relay' && signal.relayItem !== undefined) {
        const relay: AmberRelayItemMeta = signal.relayItem;
        const card: UIMessagePartCrossDeviceCard = makeFileCrossDeviceCard({
          cardId: `file-in-${relay.id}`, sourceDeviceId: signal.sourceDeviceId, sourceDeviceName: signal.sourceDeviceName,
          title: signal.title, status: 'done', createdAt: signal.createdAtMs,
          name: relay.filename ?? signal.title, mimeType: relay.mimeType, sizeBytes: relay.byteSize,
          relayId: relay.id, direction: 'in',
        });
        await this.handleCrossDeviceCardAction({ type: 'open_file', card });
        return;
      }
      const curConv: Conversation | null = this.presentation.conversation;
      const targetConvId: string | undefined = curConv?.id;
      const assistantId: string | undefined = curConv?.assistantId;
      let res: AcceptHandoffConversationResult;
      if (signal.kind === 'handoff' && signal.handoffItem !== undefined) {
        res = await continueHandoffInConversation(signal.handoffItem, kv, targetConvId, assistantId);
      } else if (signal.kind === 'checkpoint' && signal.checkpoint !== undefined) {
        res = await continueCheckpointInConversation(signal.checkpoint, kv, targetConvId, assistantId);
      } else {
        return;
      }
      if (res.ok || res.expired === true) runtime.clearHandoffPreviewSignal(signal.id);
      if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
      if (!res.ok || res.conversationId === undefined) {
        promptAction.showToast({ message: '这条接续已过期或不可用', duration: 1800 });
        return;
      }
      if (res.conversationId !== (this.presentation.conversation?.id ?? '')) {
        this.composer.flushInputDraft();
        await router.replaceUrl({ url: 'pages/ChatPage', params: { conversationId: res.conversationId } });
      } else {
        this.scrollToActiveTail();
      }
    } catch (_e) {
      if (this.pageAlive && this.pageVisible) promptAction.showToast({ message: '跨端操作失败，请重试', duration: 1800 });
    } finally {
      this.acceptingHandoffPreview = false;
    }
  }

  private handlePeekHandoffSource(signal: TopBarHandoffPreviewSignal): void {
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null || signal.sourceDeviceId.trim().length === 0) return;
    requestRemoteScreenPeek(signal.sourceDeviceId, getChatKvStore(), {
      saveToFile: true,
      conversationId: conv.id,
      decodePixelMap: false,
    }).then((res: RemoteScreenPeekResult): void => {
      if (!this.pageAlive) return;
      if (res.status !== 'ok' && res.status !== 'unsupported') {
        promptAction.showToast({ message: res.message, duration: 2000 });
      }
    }).catch((): void => {});
  }

  private handleActOnWhisper(signal: TopBarWhisperSignal): void {
    const runtime = getCrossDeviceContinuityRuntime();
    if (runtime.currentWhisperSignal()?.id !== signal.id) return;
    runtime.clearWhisperSignal(signal.id);
    const prompt: string = signal.suggestedPrompt?.trim() ?? '';
    if (signal.conversationId !== undefined && signal.conversationId.length > 0
      && signal.conversationId !== (this.presentation.conversation?.id ?? '')) {
      this.composer.flushInputDraft();
      router.replaceUrl({
        url: 'pages/ChatPage', params: { conversationId: signal.conversationId, initialDraftText: prompt },
      }).catch((): void => {});
      return;
    }
    if (prompt.length > 0) {
      const draft: string = this.composer.inputText;
      this.composer.setInputText(draft.trim().length > 0 ? `${draft}\n${prompt}` : prompt);
      promptAction.showToast({ message: '已填入输入框，发送即可整理', duration: 1600 });
    }
  }

  private onCrossDeviceDeepLinkChanged(): void {
    if (!this.pageAlive || !this.pageVisible) return;
    if (this.xdevDeepLinkSeq <= 0 || this.xdevDeepLinkSeq === this.lastHandledDeepLinkSeq) return;
    this.lastHandledDeepLinkSeq = this.xdevDeepLinkSeq;
    const raw: string = AppStorage.get<string>(WANT_XDEV_DEEPLINK_KEY) ?? '';
    if (raw.length === 0) return;
    AppStorage.setOrCreate<string>(WANT_XDEV_DEEPLINK_KEY, '');
    try {
      const target: CrossDeviceDeepLinkTarget = JSON.parse(raw) as CrossDeviceDeepLinkTarget;
      this.refreshCrossDeviceInbox();
      if (target.kind === 'handoff') {
        getCrossDeviceContinuityRuntime().pullPendingHandoffsNow(getChatKvStore()).catch((): void => {});
      } else if (target.kind === 'proactive') {
        this.selectBottomDockTab('notes');
      } else if (target.kind === 'cloud_dialogue') {
        this.cloudDialogue.pollOnce(true).catch((): void => {});
      }
    } catch (_e) {
      this.refreshCrossDeviceInbox();
    }
  }

  private humanCrossDeviceApprovalSummary(detail: string, toolName: string): string {
    const trimmed: string = detail.trim();
    if (toolName === 'screen.record') {
      const first: string = trimmed.split(' · ')[0].trim();
      return first.length > 0 && !/^[a-z0-9_.:/-]+$/i.test(first) ? first : '允许这次屏幕录制？';
    }
    const isJsonOrCode: boolean = trimmed.length === 0
      || (trimmed.startsWith('{') && trimmed.endsWith('}'))
      || (trimmed.startsWith('[') && trimmed.endsWith(']'))
      || /^[a-z0-9_.:/-]+$/i.test(trimmed);
    const label: string = humanToolTitle(toolName);
    if (!isJsonOrCode) {
      return toolName.length > 0 ? trimmed.split(toolName).join(label) : trimmed;
    }
    return label !== '工具操作' ? `请求执行：${label}` : '请确认是否允许执行这项操作';
  }

  private async handleCrossDeviceSseEnvelope(env: CrossDeviceSseEnvelope, source?: MacGatewayConnection): Promise<void> {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    const conv: Conversation | null = this.presentation.conversation;
    const kv = getChatKvStore();
    if (env.type === 'stream.reset') {
      await this.refreshCrossDeviceInbox(true);
      await this.cloudDialogue.pollOnce(true);
      return;
    }
    if (env.type === 'dialogue.event' && env.payload !== null && typeof env.payload === 'object') {
      await this.cloudDialogue.ingestSseDialogueEvent(env.payload as Object);
      return;
    }
    if (env.type === 'dialogue.process') {
      const proc = parseSseDialogueProcess(env.payload);
      if (proc !== null && (proc.conversationId.length === 0 || proc.conversationId === conv?.id)) {
        this.cloudDialogue.ingestSseProcessEvent(proc.workItemId, proc.statusText, proc.updatedAtMs);
      }
      return;
    }
    if (conv === null) return;
    const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
    const cloud: MacGatewayConnection | null = cfg.cloud;
    if (cloud === null || (source !== undefined && !sameGatewaySlotPairing(cloud, source))
      || !this.pageAlive || !this.pageVisible || this.appBackgrounded || this.presentation.conversation?.id !== conv.id) return;

    if (env.type === 'approval.created') {
      const item: PendingApprovalItem | null = normalizePendingApprovalItem(
        env.payload as RawPendingApprovalItem, 'cloud',
      );
      if (item === null) return;
      item.gatewayId = cloud.gatewayId;
      item.pairedDeviceId = cloud.deviceId;
      const targetId: string = item.conversationId ?? env.conversationId ?? conv.id;
      const destination: Conversation | null = targetId === conv.id ? conv : await getChatRepository().getById(targetId);
      const card: UIMessagePartCrossDeviceCard = makeApprovalCrossDeviceCard({
        cardId: `approval-${item.id}`,
        sourceDeviceId: item.sourceDeviceId ?? 'cloud',
        sourceDeviceName: pendingApprovalSourceLabel(item),
        title: item.kind === 'ask_user' ? '等你回答' : humanToolTitle(item.toolName),
        status: 'pending',
        createdAt: item.createdAtMs > 0 ? item.createdAtMs : Date.now(),
        requestId: item.id,
        actionSummary: item.question ?? this.humanCrossDeviceApprovalSummary(item.detail, item.toolName),
        riskLevel: item.riskLevel,
        expiresAt: item.expiresAtMs ?? 0,
        requiresLocalApproval: item.requiresLocalApproval,
        highRisk: item.highRisk,
        kind: item.kind,
        toolName: item.toolName,
        question: item.question,
        options: item.options,
        slot: 'cloud',
        gatewayId: cloud.gatewayId,
        pairedDeviceId: cloud.deviceId,
      });
      await this.upsertCrossDeviceCards(destination ?? conv, [card], ['cloud-gateway']);
      return;
    }

    if (env.type === 'approval.resolved' && env.payload !== null && typeof env.payload === 'object' && !Array.isArray(env.payload)) {
      const pObj: JsonObject = env.payload as JsonObject;
      const aprId: string = typeof pObj['id'] === 'string' ? (pObj['id'] as string).trim() : '';
      const st: string = typeof pObj['status'] === 'string' ? (pObj['status'] as string).trim().toLowerCase() : '';
      if (aprId.length === 0) return;
      const targetId: string = env.conversationId ?? conv.id;
      const destination: Conversation = targetId === conv.id ? conv : await getChatRepository().getById(targetId) ?? conv;
      const existing: UIMessagePartCrossDeviceCard | null = findCrossDeviceCardInConversation(destination, `approval-${aprId}`);
      if (existing !== null) {
        const nextSt: CrossDeviceCardStatus = st === 'denied' ? 'failed' : (st === 'expired' ? 'expired' : 'done');
        await this.updatePersistedCardStatus(destination, existing, nextSt);
      }
      return;
    }

    if (env.type === 'handoff.created') {
      const item: ConversationHandoffItem | null = normalizeConversationHandoffItem(
        env.payload as RawConversationHandoffItem, 'cloud',
      );
      if (item === null || item.sourceDeviceId === cloud.deviceId) return;
      item.gatewayId = cloud.gatewayId;
      item.pairedDeviceId = cloud.deviceId;
      if (item.kind === 'return_result') {
        await crossDeviceInboxTail;
        await handleIncomingReturnResultHandoff(item, kv);
        return;
      }
      // 第一条验收：显式接力自动进入当前对话并主动接话一次，不再往时间线插入待接续大卡
      await autoAcceptIncomingHandoff(item, kv, conv.id, conv.assistantId);
      return;
    }

    if (env.type === 'handoff.deleted' && env.payload !== null && typeof env.payload === 'object' && !Array.isArray(env.payload)) {
      const hoId: string = typeof (env.payload as JsonObject)['id'] === 'string'
        ? ((env.payload as JsonObject)['id'] as string).trim() : '';
      if (hoId.length > 0) {
        const existing: UIMessagePartCrossDeviceCard | null = findCrossDeviceCardInConversation(conv, `handoff-in-${hoId}`);
        if (existing !== null && existing.status === 'pending') {
          await this.updatePersistedCardStatus(conv, existing, 'expired');
        }
      }
      return;
    }

    if (env.type === 'relay.created') {
      const r: AmberRelayItemMeta | null = normalizeRelayItemMeta(env.payload as Partial<AmberRelayItemMeta>);
      if (r === null || r.sourceDeviceId === cloud.deviceId) return;
      // A capture may still be resolving its relay ID. Keep the event stream free for approvals.
      this.makeInboxRelayCard(r).then(async (card: UIMessagePartCrossDeviceCard | null): Promise<void> => {
        if (card === null || !this.pageAlive || !this.pageVisible || this.appBackgrounded ||
          this.presentation.conversation?.id !== conv.id) return;
        await this.upsertCrossDeviceCards(conv, [card], ['cloud-gateway']);
      }).catch((): void => { this.refreshCrossDeviceInbox(); });
    }
  }

  private async makeInboxRelayCard(relay: AmberRelayItemMeta): Promise<UIMessagePartCrossDeviceCard | null> {
    if (!(await screenRelayTracker.shouldPresentInInbox(relay))) return null;
    return makeFileCrossDeviceCard({
      cardId: `file-in-${relay.id}`,
      sourceDeviceId: relay.sourceDeviceId,
      sourceDeviceName: relay.sourceDeviceName,
      title: relay.filename ?? (relay.kind === 'image' ? '图片' : '跨设备文件'),
      status: 'done',
      createdAt: relay.createdAtMs > 0 ? relay.createdAtMs : Date.now(),
      name: relay.filename ?? (relay.kind === 'image' ? 'image.jpg' : 'file.bin'),
      mimeType: relay.mimeType,
      sizeBytes: relay.byteSize,
      relayId: relay.id,
      direction: 'in',
    });
  }

  private async upsertCrossDeviceCards(
    conv: Conversation,
    cards: UIMessagePartCrossDeviceCard[],
    modelIds?: (string | null)[],
  ): Promise<void> {
    if (cards.length === 0) return;
    if (this.presentation.conversation?.id === conv.id && await getChatRepository().getById(conv.id) === null
      && this.presentation.conversation?.id === conv.id) await getChatRepository().save(conv);
    const convId: string = conv.id;
    await getConversationRunService().mutateStoredConversation(convId, (latest: Conversation): Conversation | null => {
      let cur: Conversation = latest;
      let changed: boolean = false;
      const screenRelays: string[] = cards.some((card: UIMessagePartCrossDeviceCard): boolean =>
        card.cardId.startsWith('file-in-') && readFileCardPayload(card).mimeType.startsWith('image/'))
        ? collectProcessScreenshots(currentMessages(latest)).relayIds : [];
      for (let i: number = 0; i < cards.length; i++) {
        const card: UIMessagePartCrossDeviceCard = cards[i];
        if (card.cardId.startsWith('file-in-')) {
          const relayId: string = readFileCardPayload(card).relayId;
          if (screenRelayTracker.has(relayId) || screenRelays.includes(relayId)) continue;
        }
        const prev: UIMessagePartCrossDeviceCard | null = findCrossDeviceCardInConversation(cur, card.cardId);
        // 已经结束的本地卡片（批准/拒绝/已接续/过期）不再被旧轮询覆写回 pending
        if (prev !== null && prev.status !== 'pending' && prev.status !== 'running' && card.status === 'pending') {
          continue;
        }
        if (prev !== null && prev.status === card.status && JSON.stringify(prev.payload) === JSON.stringify(card.payload)) {
          continue;
        }
        const mId: string | null = modelIds !== undefined && i < modelIds.length ? modelIds[i] : null;
        cur = upsertCrossDeviceCardInConversation(cur, card, { modelId: mId });
        changed = true;
      }
      return changed ? cur : null;
    });
  }

  private async refreshCrossDeviceInbox(reconcileFromSse: boolean = false): Promise<void> {
    if (this.crossDeviceRefreshInFlight) {
      await crossDeviceInboxTail;
      return;
    }
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null) return;
    this.crossDeviceRefreshInFlight = true;
    const epoch: number = this.crossDevicePollEpoch;
    const kv = getChatKvStore();
    const current = (): boolean => epoch === this.crossDevicePollEpoch && this.pageAlive && this.pageVisible
      && !this.appBackgrounded && this.presentation.conversation?.id === conv.id;
    const refresh = async (): Promise<void> => {
      const config: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
      if (!current()) return;
      const cloud: MacGatewayConnection | null = config.cloud;
      const mac: MacGatewayConnection | null = config.mac;
      if (cloud === null && mac === null) return;
      const scope: string = JSON.stringify([cloud?.gatewayId, cloud?.deviceId, mac?.gatewayId, mac?.deviceId]);
      const checkpointKey: string = `cross_device_inbox_v1/${scope}`;
      const rawCheckpoint: string | null = await kv.get(checkpointKey);
      const checkpoint: CrossDeviceInboxCheckpoint = rawCheckpoint === null
        ? { since: 0, eventKeys: [] }
        : JSON.parse(rawCheckpoint) as CrossDeviceInboxCheckpoint;
      if (!current()) return;
      const rawRes: CrossDeviceInboxPollResult = await fetchCrossDeviceInbox(checkpoint.since || undefined, kv);
      if (!current()) return;
      const latest: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
      const sameCloud: boolean = cloud === null ? latest.cloud === null : sameGatewaySlotPairing(latest.cloud, cloud);
      const sameMac: boolean = mac === null ? latest.mac === null : sameGatewaySlotPairing(latest.mac, mac);
      if (!current() || !sameCloud || !sameMac) return;
      const deduper = new CrossDeviceInboxDeduper(512, checkpoint.eventKeys);
      const res = deduper.filterNewEvents(rawRes);
      const cards: UIMessagePartCrossDeviceCard[] = [];
      const modelIds: (string | null)[] = [];

      for (let i: number = 0; i < res.approvals.length; i++) {
        const a: PendingApprovalItem = res.approvals[i];
        const srcLabel: string = pendingApprovalSourceLabel(a);
        const approvalCard: UIMessagePartCrossDeviceCard = makeApprovalCrossDeviceCard({
          cardId: `approval-${a.id}`,
          sourceDeviceId: a.sourceDeviceId ?? (a.slot ?? 'cloud'),
          sourceDeviceName: srcLabel,
          title: a.kind === 'ask_user' ? '等你回答' : humanToolTitle(a.toolName),
          status: 'pending',
          createdAt: a.createdAtMs > 0 ? a.createdAtMs : Date.now(),
          requestId: a.id,
          actionSummary: a.question ?? this.humanCrossDeviceApprovalSummary(a.detail, a.toolName),
          riskLevel: a.riskLevel,
          expiresAt: a.localExpiresAtMs ?? a.expiresAtMs ?? 0,
          requiresLocalApproval: a.requiresLocalApproval,
          highRisk: a.highRisk,
          kind: a.kind,
          toolName: a.toolName,
          question: a.question,
          options: a.options,
          slot: a.slot ?? 'cloud',
          gatewayId: a.gatewayId ?? '',
          pairedDeviceId: a.pairedDeviceId ?? '',
        });
        const modelId: string = a.slot === 'mac' ? 'mac-gateway' : 'cloud-gateway';
        const approvalConversation: Conversation | null = a.conversationId && a.conversationId !== conv.id
          ? await getChatRepository().getById(a.conversationId) : null;
        if (approvalConversation !== null) await this.upsertCrossDeviceCards(approvalConversation, [approvalCard], [modelId]);
        else {
          cards.push(approvalCard);
          modelIds.push(modelId);
        }
      }

      let unappliedHandoff: boolean = false;
      for (let i: number = 0; i < res.handoffs.length; i++) {
        if (!current()) return;
        const h: ConversationHandoffItem = res.handoffs[i];
        if (h.kind === 'return_result') {
          const status: ReturnResultDeliveryStatus = await handleIncomingReturnResultHandoff(h, kv)
            .catch((): ReturnResultDeliveryStatus => 'failed');
          if (status !== 'applied') unappliedHandoff = true;
          continue;
        }
        // 第一条验收：轮询降级发现的新显式接力也自动进入当前对话并触发 Agent 主动接话一次，不再插待接续大卡
        const autoRes: AcceptHandoffConversationResult = await autoAcceptIncomingHandoff(
          h, kv, conv.id, conv.assistantId,
        ).catch((): AcceptHandoffConversationResult => ({ ok: false }));
        if (!autoRes.ok && autoRes.expired !== true) unappliedHandoff = true;
      }

      for (let i: number = 0; i < res.relayItems.length; i++) {
        const card: UIMessagePartCrossDeviceCard | null = await this.makeInboxRelayCard(res.relayItems[i]);
        if (card === null) continue;
        cards.push(card);
        modelIds.push('cloud-gateway');
      }

      // 收件箱回执只带 callId，必须按发起时记下的本机会话归属投递。
      for (const receipt of res.callReceipts) {
        if (!current()) return;
        if (cloud === null) break;
        await persistCloudDeviceCallReceipt(receipt, cloud, kv);
      }

      if (cards.length > 0) {
        if (!current()) return;
        await this.upsertCrossDeviceCards(conv, cards, modelIds);
      }
      const since: number = Math.max(checkpoint.since, rawRes.now);
      if (!unappliedHandoff && (since !== checkpoint.since || cards.length > 0)) {
        const saved: CrossDeviceInboxCheckpoint = { since, eventKeys: deduper.eventKeys() };
        await kv.put(checkpointKey, JSON.stringify(saved));
      }
    };
    const pull: Promise<void> = crossDeviceInboxTail.then(refresh);
    crossDeviceInboxTail = pull.catch((): void => {
      // 下一轮从最后一次已写入的游标继续。
    });
    await Promise.all([
      reconcileFromSse ? pull : crossDeviceInboxTail,
      refreshPendingCrossDeviceDelegations(kv, current).catch((): void => {}),
    ]).finally((): void => {
      this.crossDeviceRefreshInFlight = false;
      if (this.crossDeviceRefreshOnResume) {
        this.crossDeviceRefreshOnResume = false;
        this.refreshCrossDeviceInbox();
      }
    });
    reportHarmonyDeviceContext('active', this.voiceCall.isCallActive() ? 'voice' : 'chat', false, kv).catch((): void => {});
  }

  private async updatePersistedCardStatus(
    conversation: Conversation,
    card: UIMessagePartCrossDeviceCard,
    status: CrossDeviceCardStatus,
    payloadPatch?: JsonObject,
  ): Promise<void> {
    const updated: UIMessagePartCrossDeviceCard = updateCrossDeviceCardStatus(card, status, payloadPatch);
    await this.upsertCrossDeviceCards(conversation, [updated]);
  }

  private activeHandoffOrigin(): HandoffOriginPointer | null {
    return extractHandoffOriginFromConversation(this.presentation.conversation);
  }

  private handleHandoffCurrentConversation(): void {
    const conv: Conversation | null = this.presentation.conversation;
    if (this.handoffBusy) return;
    if (conv === null) {
      promptAction.showToast({ message: '当前没有可接力的对话', duration: 1800 });
      return;
    }
    const kv = getChatKvStore();
    loadDualSlotGateways(kv).then(async (cfg: DualSlotGatewayConfig): Promise<void> => {
      const selfId: string = cfg.cloud?.deviceId ?? '';
      let devices: DeviceCapabilitiesSnapshot[] = getCachedOnlineDevices();
      if (devices.length === 0 && cfg.cloud !== null) {
        devices = await refreshCachedOnlineDevices(kv);
      }
      const others: DeviceCapabilitiesSnapshot[] = devices.filter(
        (d: DeviceCapabilitiesSnapshot): boolean => d.online !== false && (selfId.length === 0 || d.deviceId !== selfId),
      );
      const defaultTarget: DeviceCapabilitiesSnapshot | null = selectDefaultHandoffTarget(devices, selfId);
      if (!this.pageAlive || this.presentation.conversation?.id !== conv.id) return;
      this.handoffSourceId = conv.id;
      this.handoffTargetDevices = others;
      this.handoffSelectedDeviceId = defaultTarget?.deviceId ?? others[0]?.deviceId ?? '';
      this.handoffSheetOpen = true;
    }).catch((): void => {
      if (this.pageAlive) promptAction.showToast({ message: '无法获取接力目标，请稍后重试。', duration: 2000 });
    });
  }

  private executeHandoffToDevice(targetDeviceId?: string, targetDeviceName?: string): void {
    const conv: Conversation | null = this.presentation.conversation;
    if (this.handoffBusy || conv === null || conv.id !== this.handoffSourceId) return;
    this.handoffBusy = true;
    this.handoffSheetOpen = false;
    sendStoredConversationHandoff(
      conv,
      getChatKvStore(),
      targetDeviceId,
      undefined,
      'continue',
      makeUserHandoffOutboundAuthorization(conv.id, targetDeviceId, 'continue'),
    ).then((): void => {
      if (!this.pageAlive || !this.pageVisible) return;
      const tip: string = targetDeviceName !== undefined && targetDeviceName.length > 0
        ? `已接力给 ${targetDeviceName}`
        : '已发出接力，其他已连接设备可直接继续';
      promptAction.showToast({ message: tip, duration: 2200 });
    }).catch((err: Error): void => {
      if (!this.pageAlive) return;
      if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode)) return;
      promptAction.showToast({ message: '发起对话接力失败，请检查云端连接后重试。', duration: 2200 });
    }).finally((): void => {
      this.handoffBusy = false;
    });
  }

  private handleReturnHandoffResult(): void {
    const conv: Conversation | null = this.presentation.conversation;
    const origin: HandoffOriginPointer | null = this.activeHandoffOrigin();
    if (conv === null || origin === null || this.handoffOriginReturnBusy) return;
    this.handoffOriginReturnBusy = true;
    sendStoredConversationHandoff(
      conv,
      getChatKvStore(),
      origin.sourceDeviceId || undefined,
      undefined,
      'return_result',
      makeUserHandoffOutboundAuthorization(
        conv.id,
        origin.sourceDeviceId || undefined,
        'return_result',
        origin.sourceConversationId || undefined,
      ),
    )
      .then((): void => {
        if (!this.pageAlive || !this.pageVisible) return;
        promptAction.showToast({ message: `已将处理结果带回 ${origin.sourceDeviceName}`, duration: 2200 });
      })
      .catch((err: Error): void => {
        if (!this.pageAlive || !this.pageVisible) return;
        if (err instanceof MacGatewayError && isCrossDeviceEndpointUnsupportedStatus(err.statusCode)) return;
        const message = err.message === '当前还没有可带回的助手结果。' ? err.message : '带回结果失败，请检查云端连接后重试。';
        promptAction.showToast({ message, duration: 2200 });
      })
      .finally((): void => {
        if (this.pageAlive) this.handoffOriginReturnBusy = false;
      });
  }

  private async handleCrossDeviceCardAction(action: CrossDeviceCardAction): Promise<void> {
    const card: UIMessagePartCrossDeviceCard = action.card;
    const conversation: Conversation | null = this.presentation.conversation;
    if (conversation === null || this.busyCrossDeviceCardId.length > 0 || this.appBackgrounded) return;
    this.busyCrossDeviceCardId = card.cardId;
    const kv = getChatKvStore();
    try {
      if (action.type === 'peek_again') {
        if (!canRefreshScreenCard(card)) return;
        const p = readScreenCardPayload(card);
        const convId: string = conversation.id;
        const res: RemoteScreenPeekResult = await requestRemoteScreenPeek(p.targetDeviceId || undefined, kv, {
          saveToFile: true,
          conversationId: convId,
          decodePixelMap: false,
        });
        if (!this.pageAlive) return;
        if (res.status === 'ok' && res.imageUrl !== undefined) {
          await this.updatePersistedCardStatus(conversation, card, 'done', { imageRef: res.imageUrl });
        } else if (res.status !== 'unsupported') {
          promptAction.showToast({ message: res.message, duration: 2000 });
        }
        return;
      }

      if (action.type === 'play_video') {
        const sp = readScreenCardPayload(card);
        const videoRef: string = sp.videoRef.trim();
        if (videoRef.length === 0) return;
        const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
        const conn: MacGatewayConnection | null = cfg.cloud;
        if (conn === null) {
          promptAction.showToast({ message: '请先连接 Amber 云端后再播放远程视频', duration: 2000 });
          return;
        }
        const detail: AmberRelayItemDetail = await MacGatewayClient.of(conn).getRelayItem(videoRef);
        if (detail.kind === 'video' && detail.mimeType === 'video/mp4' && detail.dataBase64) {
          const localUrl: string = await saveBase64MediaToLocalFile(
            detail.dataBase64,
            detail.mimeType || 'video/mp4',
            'video',
            detail.filename ?? `screen_record_${Date.now()}.mp4`,
            conversation.id,
          );
          if (!this.pageAlive) return;
          await this.updatePersistedCardStatus(conversation, card, 'done', { videoRef: localUrl });
        } else if (this.pageAlive && this.pageVisible) {
          promptAction.showToast({ message: '视频已过期或暂不可用', duration: 2000 });
        }
        return;
      }

      if (action.type === 'open_file' || action.type === 'send_file_to_agent') {
        const fp = readFileCardPayload(card);
        let localPath: string = action.attachment?.localPath ?? fp.localPath;
        let mime: string = action.attachment?.mimeType ?? fp.mimeType;
        let name: string = action.attachment?.name ?? fp.name;
        const relayId: string = action.attachment?.relayId ?? fp.relayId;
        let base64Data: string = '';

        if (localPath.length === 0 && relayId.length > 0) {
          const cfg: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
          const conn: MacGatewayConnection | null = cfg.cloud;
          if (conn === null) {
            promptAction.showToast({ message: '请先连接 Amber 云端后再获取文件', duration: 2000 });
            return;
          }
          const detail: AmberRelayItemDetail = await MacGatewayClient.of(conn).getRelayItem(relayId);
          base64Data = detail.dataBase64 ?? '';
          if (base64Data.length === 0 && detail.text !== undefined) {
            const bytes: Uint8Array = util.TextEncoder.create('utf-8').encodeInto(detail.text);
            base64Data = new util.Base64Helper().encodeToStringSync(bytes);
          }
          mime = detail.mimeType || mime;
          name = detail.filename ?? name;
          if (base64Data.length > 0) {
            const saved: string = await saveBase64MediaToLocalFile(
              base64Data,
              mime,
              mime.startsWith('image/') ? 'image' : 'file',
              name,
              conversation.id,
            );
            localPath = saved.startsWith('file://') ? saved.substring(7) : saved;
            if (card.kind === 'file') await this.updatePersistedCardStatus(conversation, card, 'done', { localPath });
          }
        } else if (localPath.length > 0 && action.type === 'send_file_to_agent') {
          const plain: string = localPath.startsWith('file://') ? localPath.substring(7) : localPath;
          const stat: fileIo.Stat = fileIo.statSync(plain);
          const file: fileIo.File = fileIo.openSync(plain, fileIo.OpenMode.READ_ONLY);
          try {
            const buf: ArrayBuffer = new ArrayBuffer(stat.size);
            const n: number = fileIo.readSync(file.fd, buf);
            base64Data = new util.Base64Helper().encodeToStringSync(new Uint8Array(buf, 0, n));
          } finally {
            fileIo.closeSync(file);
          }
        }

        if (!this.pageAlive) return;
        if (action.type === 'open_file') {
          if (localPath.length === 0) {
            promptAction.showToast({ message: '文件已过期或不可用', duration: 1800 });
            return;
          }
          const docUrl: string = localPath.startsWith('file://') ? localPath : `file://${localPath}`;
          this.openDocumentPreviewSurface({
            type: 'document',
            url: docUrl,
            fileName: name,
            mime,
            metadata: null,
          });
        } else {
          if (base64Data.length === 0) {
            promptAction.showToast({ message: '无法读取文件内容', duration: 1800 });
            return;
          }
          if (!this.pageVisible || this.appBackgrounded || this.presentation.conversation?.id !== conversation.id) return;
          const sent: boolean = await this.composer.sendCrossDeviceFile(base64Data, name, mime);
          if (sent) promptAction.showToast({ message: `已将「${name}」交给 Agent 处理`, duration: 2200 });
        }
        return;
      }

      if (action.type === 'approve_request' || action.type === 'deny_request' || action.type === 'answer_request') {
        const ap = readApprovalCardPayload(card);
        const item: PendingApprovalItem = {
          id: ap.requestId,
          kind: ap.kind === 'ask_user' ? 'ask_user' : 'tool_approval',
          toolCallId: ap.requestId,
          toolName: ap.toolName || card.title,
          detail: ap.actionSummary,
          highRisk: ap.highRisk || ap.riskLevel.toUpperCase() === 'L2' || ap.riskLevel.toUpperCase() === 'L3',
          riskLevel: ap.riskLevel.toUpperCase() === 'L1' ? 'L1'
            : (ap.riskLevel.toUpperCase() === 'L2' ? 'L2' : 'L3'),
          requiresLocalApproval: ap.requiresLocalApproval || ap.riskLevel.toUpperCase() === 'L3',
          sourceDeviceId: card.sourceDeviceId,
          sourcePlatform: card.sourceDeviceName === 'Mac' ? 'macos' : undefined,
          question: ap.question || undefined,
          options: ap.options.length > 0 ? ap.options : undefined,
          createdAtMs: card.createdAt,
          localExpiresAtMs: ap.expiresAt > 0 ? ap.expiresAt : undefined,
          slot: ap.slot === 'mac' ? 'mac' : 'cloud',
          gatewayId: ap.gatewayId,
          pairedDeviceId: ap.pairedDeviceId,
        };
        const decision: ApprovalResolveDecision = action.type === 'approve_request'
          ? 'approve'
          : (action.type === 'deny_request' ? 'deny' : 'answer');
        let biometricVerified: boolean = false;
        if (decision === 'approve') {
          if (!canApprovePendingWithBiometrics(item)) {
            promptAction.showToast({ message: REMOTE_L3_SUSPENDED_FEEDBACK, duration: 2400 });
            return;
          }
          if (needsBiometricForPendingApproval(item)) {
            const ok: boolean = await authenticateForMacDecision(`验证身份以批准 ${ap.actionSummary || card.title}`);
            if (!ok) {
              promptAction.showToast({ message: FOREGROUND_BIOMETRIC_WAITING_FEEDBACK, duration: 2400 });
              return;
            }
            biometricVerified = true;
          }
        }
        if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
        let res: ApprovalResolveResponse;
        try {
          res = await resolveCrossDeviceApproval(
            item, decision, action.answerText, undefined, kv, false, biometricVerified,
          );
        } catch (aprErr) {
          const errObj: Error = aprErr instanceof Error ? aprErr : new Error(String(aprErr));
          const errFb: CrossDeviceApprovalUiFeedback = describeCrossDeviceApprovalError(errObj);
          if (!errFb.keepPending && errFb.nextCardStatus !== card.status) {
            await this.updatePersistedCardStatus(conversation, card, errFb.nextCardStatus);
          }
          if (this.pageAlive && this.pageVisible) {
            promptAction.showToast({ message: errFb.message, duration: 2600 });
          }
          return;
        }
        const fb: CrossDeviceApprovalUiFeedback = describeCrossDeviceApprovalResult(res);
        if (!fb.keepPending || fb.nextCardStatus !== card.status) {
          await this.updatePersistedCardStatus(conversation, card, fb.nextCardStatus);
        }
        if (!this.pageAlive || !this.pageVisible) return;
        promptAction.showToast({ message: fb.message, duration: fb.keepPending ? 2600 : 1800 });
        return;
      }

      if (action.type === 'return_handoff_result') {
        this.handleReturnHandoffResult();
        return;
      }

      if (action.type === 'continue_handoff' || action.type === 'dismiss_handoff') {
        const hp = readHandoffCardPayload(card);
        let parsedMsgs: HandoffRecentMessage[] = [];
        if (hp.messagesJson.length > 0) {
          try {
            const rawArr = JSON.parse(hp.messagesJson) as HandoffRecentMessage[];
            if (Array.isArray(rawArr)) parsedMsgs = rawArr;
          } catch (_e) {}
        }
        const handoffItem: ConversationHandoffItem = {
          id: hp.handoffId,
          sourceConversationId: hp.sourceConversationId || undefined,
          conversationId: hp.sourceConversationId || undefined,
          host: hp.slot === 'mac' ? 'mac' : 'cloud',
          title: hp.title || card.title,
          summary: hp.summary,
          messages: parsedMsgs,
          recentMessages: parsedMsgs,
          pendingTask: hp.pendingTask || undefined,
          continuity: normalizeHandoffContinuityPacket(hp.continuity as RawHandoffContinuityPacket | undefined),
          sourceDeviceId: card.sourceDeviceId,
          sourceDeviceName: card.sourceDeviceName || '其他设备',
          sourcePlatform: 'unknown',
          createdAtMs: card.createdAt,
          expiresAtMs: hp.expiresAt,
          slot: hp.slot === 'mac' ? 'mac' : 'cloud',
          gatewayId: hp.gatewayId || undefined,
          pairedDeviceId: hp.pairedDeviceId || undefined,
        };
        if (action.type === 'dismiss_handoff') {
          getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${handoffItem.id}`);
          await this.updatePersistedCardStatus(conversation, card, 'expired');
          dismissIncomingHandoff(handoffItem, kv).catch((): void => {});
          return;
        }
        // §1.1 唯一接续入口：在当前对话内接续，不新开会话
        const accepted: AcceptHandoffConversationResult = await continueHandoffInConversation(
          handoffItem,
          kv,
          conversation.id,
          conversation.assistantId,
        );
        if (!accepted.ok || accepted.conversationId === undefined) {
          await this.updatePersistedCardStatus(conversation, card, 'expired');
          promptAction.showToast({ message: '这条接力已结束，请从来源设备重新发起。', duration: 2200 });
          return;
        }
        getCrossDeviceContinuityRuntime().clearHandoffPreviewSignal(`ho:${handoffItem.id}`);
        if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
        this.scrollToActiveTail();
      }
    } catch (e) {
      if (this.pageAlive && this.pageVisible) {
        promptAction.showToast({ message: '操作未能完成，请重试', duration: 2200 });
      }
    } finally {
      if (this.pageAlive) this.busyCrossDeviceCardId = '';
    }
  }

  private stopGreetTimer(): void {
    if (this.greetTimer !== -1) clearInterval(this.greetTimer);
    this.greetTimer = -1;
    this.greetOpacity = 1;
  }

  private startGreetTimer(): void {
    if (!this.pageAlive || !this.pageVisible || this.greetTimer !== -1) return;
    this.greetTimer = setInterval((): void => {
      if (!this.pageAlive || !this.pageVisible) return;
      animateTo({ duration: 260, curve: Curve.EaseOut, onFinish: (): void => {
        if (!this.pageAlive || !this.pageVisible) return;
        this.greetIdx = (this.greetIdx + 1) % GREETINGS.length;
        animateTo({ duration: 260, curve: Curve.EaseOut }, (): void => { this.greetOpacity = 1; });
      } }, (): void => { this.greetOpacity = 0; });
    }, 3200);
  }

  onPageShow(): void {
    this.presentation.show();
    this.composer.show();
    this.cloudDialogue.show();
    this.modelContext.show();
    this.runDetails.show();
    this.messageActions.show();
    this.drawer.show();
    this.artifacts.show();
    this.timeline.show();
    this.smartUi.show();
    this.timeline.enableKeyboardAvoidance();
    this.pageVisible = true;
    setVoiceCallPageVisible(this.voiceCall, true);
    this.syncMacTaskPolling();
    markWantRoutingReady(this.getUIContext().getRouter());
    this.syncStreamingFrameRate();
    if (getCrossDeviceSseRuntime().isConnected()) this.cloudDialogue.pollOnce(true).catch((): void => {});
    if (this.presentation.conversation !== null) {
      setActiveChatConversationId(this.presentation.conversation.id);
      this.presentation.attachConversationRun(this.presentation.conversation.id, true);
    }
    this.startGreetTimer();
    this.presentation.refreshRestoredConversation().catch((e: Error): void => {
      if (this.pageAlive) this.presentation.errorMsg = e.message;
    });
    this.themeTick = Date.now();
    if (this.cursorTimer === -1) {
      this.cursorTimer = setInterval((): void => {
        if (this.pageAlive && this.pageVisible) this.cursorOn = !this.cursorOn;
      }, 525);
    }
    this.timeline.enableKeyboardAvoidance();
    this.timeline.attachKeyboardListener();
    // D-070 补:从搜索设置页返回后重载偏好,否则继续用旧工具组/旧开关
    this.composer.refreshSearchSettings();
    // 从任务模型页返回后重探生图槽(工具装配门)
    imageGenToolAvailable().then((ok: boolean): void => {
      if (this.pageAlive) this.composer.imageGenConfigured = ok;
    }).catch((): void => {});
    if (!this.hasShownOnce) {
      this.hasShownOnce = true;
      return;
    }
    // P4:页面回到前台/从子页返回时刷新模型/上下文/显示设置快照
    //   (onPageShow 每次入页触发,与 aboutToAppear 同异步 helper;pageAlive 守卫防离页写 UI)
    this.modelContext.refreshEffectiveModelState();
    loadDisplaySetting(getChatKvStore()).then((setting: DisplaySetting): void => {
      if (!this.pageAlive) return;
      this.presentation.displaySettings = setting;
      this.presentation.userNickname = setting.userNickname;
      this.presentation.userAvatar = setting.userAvatar;
      this.timeline.enableAutoScroll = setting.enableAutoScroll;
      this.timeline.showMessageJumper = setting.showMessageJumper;
      this.presentation.enableGenerationNotification = setting.enableNotificationOnMessageGeneration;
      this.runDetails.loadWebMountGlobalToggles();
      this.presentation.autoCloseThinking = setting.autoCloseThinking;
    });
    // MiniApp:设置页改 enabled 后返回,刷新快照(transform enabled 门;
    //   aboutToAppear 仅首载,Android settingsFlow collect 持续语义的页面级近似)
    loadMiniAppSetting(getChatKvStore()).then((setting: MiniAppSetting): void => {
      if (this.pageAlive) this.miniAppSetting = setting;
    });
    // D-110:压缩/会话可能已变更,刷新足迹(生成中仅更新展示,不打断)
    this.modelContext.refreshContextCompacts();
    this.composer.refreshMentionRoles();
  }

  onPageHide(): void {
    this.clearComposerSuggestions();
    AppStorage.setOrCreate<string>('activeArtifactInteraction', '');
    this.pageVisible = false;
    this.clearForegroundDew();
    this.stopCrossDevicePolling();
    setVoiceCallPageVisible(this.voiceCall, false);
    this.syncMacTaskPolling();
    this.clearBotConversationViewed();
    this.resetTopBarMood();
    if (this.stage.content === 'run' && (this.stage.runSubKind === 'subagent' || this.stage.runSubKind === 'council')) {
      this.closeStageSurface();
    }
    this.presentation.hide();
    this.composer.hide();
    this.cloudDialogue.hide();
    this.modelContext.hide();
    this.runDetails.hide();
    this.messageActions.hide();
    this.drawer.hide();
    this.artifacts.hide();
    this.timeline.hide();
    this.smartUi.hide();
    this.stopGreetTimer();
    if (this.cursorTimer !== -1) { clearInterval(this.cursorTimer); this.cursorTimer = -1; }
  }

  onBackPress(): boolean {
    if (this.messageActions.workspacePanelOpen) { this.messageActions.workspacePanelOpen = false; return true; }
    if (this.runDetails.denyDialogOpen) { this.runDetails.dismissDenyDialog(); return true; }
    if (this.messageActions.exportSheetOpen) { this.messageActions.exportSheetOpen = false; return true; }
    if (this.modelContext.modelMenuOpen || this.modelContext.modelMenuLoading) { this.modelContext.closeModelMenu(); return true; }
    if (this.modelContext.contextMeterOpen) { this.modelContext.contextMeterOpen = false; return true; }
    if (this.botEditorOpen) { this.botEditorOpen = false; return true; }
    if (this.embodimentSheetOpen) { this.embodimentSheetOpen = false; return true; }
    if (this.drawer.drawerOpen) { this.drawer.closeDrawer(); return true; }
    if (this.stage.isOpen()) {
      const inArtifactDetail: boolean = (this.stage.content === 'artifacts'
        || (this.stage.content === 'persona' && this.stage.personaTab === 'artifacts'))
        && this.stage.artifactSubKind !== 'shelf';
      if (inArtifactDetail) {
        this.returnToStageArtifactShelf();
      } else {
        this.closeStageSurface();
      }
      return true;
    }
    if (this.runDetails.councilSheetOpen) { this.runDetails.councilSheetOpen = false; return true; }
    if (this.presentation.recapOpen) { this.presentation.closeRecap(); return true; }
    if (this.artifacts.documentPreviewOpen) { this.artifacts.documentPreviewOpen = false; return true; }
    if (this.artifacts.artifactDiffOpen) { this.artifacts.artifactDiffOpen = false; return true; }
    if (this.artifacts.artifactShelfOpen) { this.artifacts.closeArtifactShelf(); return true; }
    if (this.bottomDockTab !== 'chat') { this.selectBottomDockTab('chat'); return true; }
    return false;
  }

  private navigateBack(): void {
    if (!this.onBackPress()) router.back();
  }

  private shellLayout(): ShellLayout {
    return resolveShellLayout(this.windowWidthVp, this.windowHeightVp);
  }

  private isInlineStageOpen(): boolean {
    return this.shellLayout().stageMode === 'inline' && this.stage.isOpen();
  }

  private activeArtifactSubKind(): StageArtifactSubKind | null {
    if (this.artifacts.documentPreviewOpen) return 'document';
    if (this.artifacts.artifactDiffOpen) return 'diff';
    if (this.artifacts.artifactShelfOpen) return 'shelf';
    return null;
  }

  private activeRunSubKind(): StageRunSubKind {
    if (this.runDetails.subAgentSheetOpen) return 'subagent';
    if (this.runDetails.councilSheetOpen) return 'council';
    if (this.runDetails.toolPreviewSheetOpen && this.runDetails.toolPreviewPart !== null) return 'tool';
    if (this.runDetails.sandboxSheetOpen) return 'sandbox';
    if (this.turnStepsSheetOpen) return 'turn_steps';
    return '';
  }

  private captureTimelineAnchor(): void {
    this.foldAnchorAtBottom = this.timeline.atBottomApprox;
    const rows: MsgRow[] = this.timeline.rows;
    if (rows.length === 0) {
      this.foldAnchorMessageId = '';
      this.foldAnchorPending = false;
      return;
    }
    const lastIdx: number = this.timeline.lastVisibleListIndex;
    let chosen: MsgRow = rows[rows.length - 1];
    if (lastIdx >= 0) {
      for (let i: number = rows.length - 1; i >= 0; i--) {
        if (this.timeline.listIndexForRow(i) <= lastIdx) {
          chosen = rows[i];
          break;
        }
      }
    }
    this.foldAnchorMessageId = chosen.message.id;
    this.foldAnchorCapturedAt = Date.now();
    this.foldAnchorPending = true;
  }

  private scheduleTimelineAnchorRestore(): void {
    if (!this.foldAnchorPending || !this.pageAlive) return;
    if (this.foldRestoreTimer !== -1) {
      clearTimeout(this.foldRestoreTimer);
      this.foldRestoreTimer = -1;
    }
    this.timelineReflowOpacity = 0.86;
    this.foldRestoreTimer = setTimeout((): void => {
      this.foldRestoreTimer = -1;
      if (!this.pageAlive) return;
      this.foldAnchorPending = false;
      if (!this.pageVisible || this.timeline.userTouchActive) {
        this.timelineReflowOpacity = 1;
        return;
      }
      if (this.foldAnchorAtBottom) {
        this.timeline.scrollToBottom();
      } else if (this.foldAnchorMessageId.length > 0) {
        const rowIdx: number = this.timeline.rows.findIndex(
          (r: MsgRow): boolean => r.message.id === this.foldAnchorMessageId,
        );
        if (rowIdx >= 0) {
          const listIdx: number = this.timeline.listIndexForRow(rowIdx);
          if (listIdx >= 0) {
            try {
              this.timeline.scroller.scrollToIndex(listIdx, false, ScrollAlign.END);
            } catch (_e) {}
          }
        }
      }
      animateTo({ duration: this.reduceMotion ? 100 : 180, curve: Curve.EaseOut }, (): void => {
        this.timelineReflowOpacity = 1;
      });
    }, 50);
  }

  private onFoldTickChanged(): void {
    if (!this.pageAlive) return;
    if (!this.foldAnchorPending || Date.now() - this.foldAnchorCapturedAt > 400) this.captureTimelineAnchor();
  }

  private clearUnderlyingStageOverlays(): void {
    this.artifacts.closeArtifactShelf();
    this.artifacts.documentPreviewOpen = false;
    this.artifacts.artifactDiffOpen = false;
    this.presentation.closeRecap();
    if (this.runDetails.subAgentSheetOpen) this.runDetails.finishSubAgentSheet();
    if (this.runDetails.councilSheetOpen) this.runDetails.closeCouncilSheet();
    if (this.runDetails.toolPreviewSheetOpen) this.runDetails.finishToolPreview();
    if (this.runDetails.sandboxSheetOpen) this.runDetails.closeSandboxSheet();
    this.turnStepsSheetOpen = false;
  }

  private onWindowMetricsChanged(): void {
    if (!this.pageAlive) return;
    const nextLayout: ShellLayout = this.shellLayout();
    const prevMode = this.stage.lastStageMode;
    if (this.foldRestoreTimer === -1 && Date.now() - this.foldAnchorCapturedAt > 400) this.foldAnchorPending = false;
    if (prevMode !== nextLayout.stageMode && !this.foldAnchorPending) {
      this.captureTimelineAnchor();
    }
    const preserveUserStage: boolean = this.stage.openedByUser;
    const res = this.stage.reconcileTransition(nextLayout.stageMode, {
      bottomDockTab: this.bottomDockTab,
      activeArtifactSubKind: this.activeArtifactSubKind(),
      recapOpen: this.presentation.recapOpen,
      activeRunSubKind: this.activeRunSubKind(),
    });
    if (res.clearPinOnlyOverlays) {
      this.clearUnderlyingStageOverlays();
    }
    if (res.nextBottomDockTab !== null && this.bottomDockTab !== res.nextBottomDockTab) {
      this.bottomDockTab = res.nextBottomDockTab;
    }
    if (prevMode !== nextLayout.stageMode && this.drawer.drawerOpen &&
      ((nextLayout.stageMode === 'overlay' && this.stage.isOpen()) ||
        (prevMode === 'inline' && nextLayout.stageMode === 'sheet' && preserveUserStage))) {
      this.drawer.closeDrawer();
    }
    if (res.openedStage !== null && this.isShowingStageArtifactShelf() && !this.artifacts.artifactShelfOpen) {
      this.artifacts.openArtifactShelf().catch((): void => {});
    }
    this.syncMacTaskPolling();
    if (this.foldAnchorPending) {
      this.scheduleTimelineAnchorRestore();
    }
  }

  private isShowingStageArtifactShelf(): boolean {
    if (this.shellLayout().stageMode === 'sheet') return false;
    return (this.stage.content === 'artifacts'
      || (this.stage.content === 'persona' && this.stage.personaTab === 'artifacts'))
      && this.stage.artifactSubKind === 'shelf';
  }

  private persistStagePinIfNeeded(): void {
    if (!this.stage.pinnedOnExpanded) return;
    this.stage.rememberPinnedContent();
    getChatKvStore().put(WIDE_STAGE_PINNED_KV_KEY, this.stage.serializePinPreference()).catch((): void => {});
  }

  private closeStageSurface(): void {
    this.updateStage((): void => { this.stage.close(); });
    this.clearUnderlyingStageOverlays();
  }

  private updateStage(action: () => void, tab: BottomDockTab = 'chat'): void {
    animateTo({ duration: this.reduceMotion ? 140 : 280, curve: Curve.FastOutSlowIn }, (): void => {
      action();
      if (this.bottomDockTab !== tab) this.bottomDockTab = tab;
    });
    this.syncMacTaskPolling();
  }

  private openConversationDrawer(): void {
    if (this.shellLayout().stageMode === 'overlay') this.closeStageSurface();
    this.drawer.openDrawer();
  }

  private prepareWideStage(): boolean {
    const mode = this.shellLayout().stageMode;
    if (mode === 'sheet') return false;
    if (mode === 'overlay' && this.drawer.drawerOpen) this.drawer.closeDrawer();
    if (this.stage.content === 'recap') this.stage.close();
    this.clearUnderlyingStageOverlays();
    return true;
  }

  private openPersonaEditorSheet(): void {
    const activeBot: SpecialistBot | null = this.activeSpecialistBot();
    if (activeBot !== null) this.openBotEditor(activeBot);
    else this.embodimentSheetOpen = true;
  }

  private openPersonaSurface(): void {
    if (this.shellLayout().stageMode === 'sheet') {
      this.openPersonaEditorSheet();
      return;
    }
    if (this.stage.content === 'persona') {
      this.closeStageSurface();
      return;
    }
    this.prepareWideStage();
    this.updateStage((): void => { this.stage.openPersona(); });
    if (this.stage.personaTab === 'artifacts') {
      this.artifacts.openArtifactShelf().catch((): void => {});
    }
    this.persistStagePinIfNeeded();
  }

  private selectPersonaStageTab(tab: PersonaStageTab): void {
    if (this.stage.content !== 'persona') return;
    if (this.stage.personaTab === tab && this.stage.artifactSubKind === 'shelf') return;
    this.artifacts.documentPreviewOpen = false;
    this.artifacts.artifactDiffOpen = false;
    this.stage.selectPersonaTab(tab);
    if (tab === 'artifacts') {
      this.artifacts.openArtifactShelf().catch((): void => {});
    } else if (this.artifacts.artifactShelfOpen) {
      this.artifacts.closeArtifactShelf();
    }
    this.persistStagePinIfNeeded();
    this.syncMacTaskPolling();
  }

  private personaStageStatusText(): string {
    if (this.cloudDialogue.uiTick < 0) return '本机';
    if (this.hasCurrentTurnActivity()) {
      const activeText: string = this.cloudDialogue.isActiveMode()
        ? this.cloudDialogue.activeProgressText.trim()
        : this.presentation.thinkingHeadline.trim();
      return activeText.length > 0 ? activeText : '正在思考';
    }
    const target: string = this.cloudDialogue.activeExecutionTarget();
    if (target === 'cloud') {
      const name: string = this.cloudDialogue.cloudGatewayName.trim();
      return name.length > 0 ? `云端 · ${name}` : '云端';
    }
    if (target === 'mac') {
      const name: string = this.cloudDialogue.macGatewayName.trim();
      return name.length > 0 ? `Mac · ${name}` : 'Mac';
    }
    return this.activeSpecialistBot() !== null ? '本机 · 专职助手' : '本机';
  }

  private openArtifactShelfSurface(): void {
    const wide: boolean = this.prepareWideStage();
    this.artifacts.openArtifactShelf().catch((): void => {});
    if (wide) {
      this.updateStage((): void => { this.stage.openArtifact('shelf'); });
      this.persistStagePinIfNeeded();
    }
  }

  private returnToStageArtifactShelf(): void {
    this.artifacts.documentPreviewOpen = false;
    this.artifacts.artifactDiffOpen = false;
    if (!this.artifacts.artifactShelfOpen) this.artifacts.openArtifactShelf().catch((): void => {});
    this.stage.openArtifact('shelf');
  }

  private openDocumentPreviewSurface(part: UIMessagePartDocument): void {
    const wide: boolean = this.prepareWideStage();
    this.artifacts.openDocumentPreview(part);
    if (wide) this.updateStage((): void => { this.stage.openArtifact('document'); });
  }

  private openRecapSurface(): void {
    if (this.stage.isOpen() && this.stage.content !== 'recap') this.closeStageSurface();
    this.presentation.openRecap();
  }

  private onRecapVisibilityChange(open: boolean): void {
    if (!open) {
      if (this.stage.content === 'recap') this.updateStage((): void => { this.stage.close(); });
      return;
    }
    if (this.shellLayout().stageMode === 'sheet') return;
    if (this.shellLayout().stageMode === 'overlay' && this.drawer.drawerOpen) this.drawer.closeDrawer();
    this.updateStage((): void => { this.stage.open('recap'); });
  }

  private openSubAgentSurface(runId: string, tools: UIMessagePartTool[]): void {
    const wide: boolean = this.prepareWideStage();
    this.runDetails.openSubAgentSheet(runId, tools);
    if (wide) this.updateStage((): void => { this.stage.openRun('subagent'); });
  }

  private openCouncilSurface(runId: string, tools: UIMessagePartTool[]): void {
    const wide: boolean = this.prepareWideStage();
    this.runDetails.openCouncilSheet(runId, tools);
    if (wide) this.updateStage((): void => { this.stage.openRun('council'); });
  }

  private openToolPreviewSurface(part: UIMessagePartTool, locator?: ToolApprovalPartLocator): void {
    const wide: boolean = this.prepareWideStage();
    this.runDetails.openToolPreview(part, locator);
    if (wide) this.updateStage((): void => { this.stage.openRun('tool'); });
  }

  private openSandboxSurface(): void {
    const wide: boolean = this.prepareWideStage();
    this.runDetails.sandboxSheetOpen = true;
    if (wide) this.updateStage((): void => { this.stage.openRun('sandbox'); });
  }

  private openTurnStepsSurface(headline: string, tools: UIMessagePartTool[], reasoning: string[]): void {
    const wide: boolean = this.prepareWideStage();
    this.turnStepsTitle = headline;
    this.turnStepsTools = tools;
    this.turnStepsReasoning = reasoning;
    this.turnStepsSheetOpen = true;
    if (wide) this.updateStage((): void => { this.stage.openRun('turn_steps'); });
  }

  private toggleStagePinned(): void {
    const pinned: boolean = this.stage.togglePinnedOnExpanded();
    getChatKvStore().put(WIDE_STAGE_PINNED_KV_KEY, this.stage.serializePinPreference()).catch((): void => {});
    const message: string = pinned
      ? (this.stage.content === 'persona' ? '已固定人设伴生舞台' : '已固定右侧舞台')
      : '已取消固定右侧舞台';
    promptAction.showToast({ message, duration: 1400 });
  }

  private openStageFromAmberSeam(): void {
    const target: StageContentKind = this.stage.unseenTarget;
    this.stage.clearUnseen();
    if (target === 'artifacts') {
      this.openArtifactShelfSurface();
      return;
    }
    if (target === 'tasks' || target === 'notes') {
      this.selectBottomDockTab(target);
      return;
    }
    if (target === 'recap') {
      this.openRecapSurface();
      return;
    }
    this.stage.open(target, true);
  }

  private observeQuietUnseenSignals(): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    const signal: boolean = this.shellLayout().stageMode !== 'sheet' && !this.stage.isOpen();
    const artifactCount: number = this.countTimelineArtifacts();
    if (signal && this.lastObservedArtifactCount >= 0 && artifactCount > this.lastObservedArtifactCount) {
      this.stage.markUnseen('artifacts', artifactCount - this.lastObservedArtifactCount);
    }
    this.lastObservedArtifactCount = artifactCount;

    const taskBadge: number = this.taskInboxProjectionSnapshot().badgeCount;
    if (signal && this.lastObservedTaskBadge >= 0 && taskBadge > this.lastObservedTaskBadge) {
      this.stage.markUnseen('tasks', taskBadge - this.lastObservedTaskBadge);
    }
    this.lastObservedTaskBadge = taskBadge;

    const notesBadge: number = this.unreadNotesBadgeCount();
    if (signal && this.lastObservedNotesBadge >= 0 && notesBadge > this.lastObservedNotesBadge) {
      this.stage.markUnseen('notes', notesBadge - this.lastObservedNotesBadge);
    }
    this.lastObservedNotesBadge = notesBadge;
  }

  aboutToAppear(): void {
    const presentationPorts: ChatPresentationPorts = {
      repository: getChatRepository(), runService: getConversationRunService(), recapService: getConversationRecapService(), compactStore: getCompactStore(),
      bindBrowserPage: bindConversationBrowserPage,
      bindBrowserHooks: (): void => { this.runDetails.bindWebmountHooks(); },
      refreshFavorites: (id: string): void => { this.messageActions.refreshFavorites(id); },
      refreshModel: (): void => { this.modelContext.refreshEffectiveModelState(); },
      refreshOcr: (): void => { this.composer.reloadOcrSeed(); },
      refreshPendingRows: (): void => { this.composer.syncPendingRows(); },
      publishRunDetails: (snapshot: ConversationRunSnapshot): void => { this.runDetails.applyRunSnapshot(snapshot); },
      publishModelContext: (snapshot: ConversationRunSnapshot): void => { this.modelContext.applyRunSnapshot(snapshot); },
      reconcileSmartUi: (conversation: Conversation): void => { this.smartUi.reconcileSmartUiSources(conversation); },
      clearSmartUi: (): void => { this.smartUi.clearSmartUiMemory(); },
      timelineState: (): ConversationTimelineLoadState => this.timeline.timelineLoadState,
      clearTimeline: (): void => { this.timeline.setRows([]); },
      syncTimeline: (): void => { this.timeline.syncDataSource(); },
      projectConversation: (previous: Conversation | null, next: Conversation): void => {
        if (!this.timeline.timelineLoadState.initialized) {
          const start: number = Math.max(0, next.messageNodes.length - TIMELINE_PAGE_SIZE);
          this.timeline.setRows(buildRowsFromNodes(next.messageNodes.slice(start), this.timeline.rows));
          this.timeline.timelineLoadState = applyTailWindow(this.timeline.timelineLoadState, start, next.messageNodes.length - start, next.messageNodes.length);
        } else this.timeline.refreshRowsAfterConversationChange(previous, next);
        if (this.isShowingStageArtifactShelf() && !this.artifacts.artifactShelfOpen) {
          this.artifacts.openArtifactShelf().catch((): void => {});
        }
        this.tryAutoStartVoiceCall();
      },
      resetTimeline: (conversation: Conversation): void => {
        this.timeline.setRows(buildRows(conversation, this.timeline.rows));
        this.timeline.timelineLoadState = applyTailWindow(this.timeline.timelineLoadState, 0, conversation.messageNodes.length, conversation.messageNodes.length);
      },
      followStreamingUpdate: (): void => { this.timeline.followStreamingUpdate(); },
      handleGenerateEnd: (): void => { this.timeline.handleGenerateEnd(this.timeline.atBottomApprox); },
      settleScroll: (): void => { if (!this.timeline.userTouchActive && this.timeline.followMode !== 'paused') this.timeline.scrollToBottom(); },
      isGenerationActive: (): boolean => this.timeline.isGenerationActive(),
      closeModelMenu: (): void => { this.modelContext.closeModelMenu(); },
      onRecapVisibilityChange: (open: boolean): void => { this.onRecapVisibilityChange(open); },
      locateRecap: (full: Conversation, nodeId: string, index: number): void => {
        this.timeline.followMode = 'paused';
        if (index < this.timeline.timelineLoadState.oldestLoadedIndex) {
          this.timeline.setRows(buildRowsFromNodes(full.messageNodes.slice(index), this.timeline.rows));
          this.timeline.timelineLoadState = applyTailWindow(this.timeline.timelineLoadState, index, full.messageNodes.length - index, full.messageNodes.length);
        }
        this.timeline.positionToTargetNode(nodeId, index);
      },
      loadTaskPrompts: loadTaskPrompts,
      resolveTitleChoice: (): Promise<ChatProviderChoice | null> => readTaskModelReference(TASK_TITLE_MODEL_KEY).then((reference): Promise<ChatProviderChoice | null> => resolveTaskModelReference(reference)),
      prepareProviderApi: prepareProviderApi,
    };
    this.presentation.start(presentationPorts);
    const composerPorts: ChatComposerPorts = {
      kvStore: getChatKvStore(), runService: getConversationRunService(),
      currentConversation: (): Conversation | null => this.presentation.conversation,
      isSending: (): boolean => this.presentation.sending,
      currentQueue: (): PendingUserMessage[] => this.presentation.pendingQueue,
      currentCompletionNotice: (): JevCompletionNotice | null => this.presentation.completionNotice,
      setCompletionNotice: (notice: JevCompletionNotice | null): void => { this.presentation.completionNotice = notice; },
      error: (message: string): void => { this.presentation.errorMsg = message; },
      resolveChoice: resolveEffectiveChatChoice,
      loadOcrSeed: (): Promise<OcrSeed> => loadOcrSeed(getChatKvStore()), probeOcrHealth: probeEntryOcrHealth,
      submit: (command: ConversationRunCommand): boolean => this.presentation.submitConversationRun(command),
      dismissKeyboard: (): void => { this.timeline.dismissKeyboardAfterSend(); },
      autoScrollEnabled: (): boolean => this.timeline.enableAutoScroll,
      jumpToBottom: (): void => { this.timeline.jumpToBottom(); },
      captureContinuation: (text: string): SmartUiContinuationCapture | null => this.smartUi.captureSmartUiContinuation(text, this.smartUiSourceContext()),
      continuationAvailable: (): boolean => this.smartUi.latestSmartUiContinuationRuntime(this.smartUiSourceContext()) !== undefined,
      continuationCurrent: (capture: SmartUiContinuationCapture | null): boolean => this.smartUi.smartUiContinuationCurrent(capture, this.smartUiSourceContext()),
      loadMentionRoles: (): Promise<MentionRoleItem[]> => hydrateSubAgentSetting().then((setting): Promise<MentionRoleItem[]> =>
        isModelCouncilEnabled().then((enabled: boolean): MentionRoleItem[] => buildMentionRoleItems(setting.enabled, enabled, setting.mode, setting.customDefinitions))),
      abilityContext: (): common.UIAbilityContext => getContext(this) as common.UIAbilityContext,
      cloudDialogue: (): ChatCloudDialogueSession => this.cloudDialogue,
      sealIdleEpisode: async (conv: Conversation): Promise<void> => {
        if (getConversationTaskRunner().activeAndQueuedTasksForConversation(conv.id).length > 0) return;
        const messages: UIMessage[] = currentMessages(conv);
        const res = await sealIfIdleTimeoutExceeded(conv.id, messages, Date.now(), conv.messageNodes);
        if (res.sealed !== null) this.refineSealedEpisodeAsync(conv, res.sealed, messages);
      },
      clearSuggestions: (): void => { this.clearComposerSuggestions(); },
      requestInputFocus: (): void => {
        try { focusControl.requestFocus('chat_composer_textarea'); } catch (_e) {}
      },
    };
    this.composer.start(composerPorts);
    this.cloudDialogue.start({
      kvStore: getChatKvStore(),
      currentConversation: (): Conversation | null => this.presentation.conversation,
      mutateConversation: (id: string, update: (latest: Conversation) => Conversation | null): Promise<Conversation | null> =>
        getConversationRunService().mutateStoredConversation(id, update),
      error: (message: string): void => { this.presentation.errorMsg = message; },
      autoScrollEnabled: (): boolean => this.timeline.enableAutoScroll,
      jumpToBottom: (): void => { this.timeline.jumpToBottom(); },
      taskRunner: getConversationTaskRunner,
      onLocalTasksChanged: (): void => { this.timeline.syncDataSource(); },
      onDialogueConnected: (c): void => {
        syncAgentSoulFromCloud(c);
        syncMemoryNow('dialogue_connected', c).catch((): void => {});
      },
      beforeCloudMessage: (): Promise<void> => getAgentSoulSynchronizer().reconcileBeforeMessage(),
      submitMacViaCloud: async (conversationId: string, task: string,
        attachments: CloudDialogueAttachmentInput[] | undefined,
        recordInput: (callId: string) => Promise<void>): Promise<boolean> => {
        const kv = getChatKvStore();
        const config: DualSlotGatewayConfig = await loadDualSlotGateways(kv);
        return await trySubmitCloudMacTask(config.cloud, conversationId, task, kv, attachments, recordInput) !== null;
      },
      onSoulRevision: (rev, c): void => { observeGatewaySoulRevision(rev, c); },
      onMemoryRev: (rev, c): void => { observeGatewayMemoryRev(rev, c); },
      onCloudSuggestionEligible: (events, replyId, conversationId): void => {
        this.refreshCloudSuggestionsAsync(events, replyId, conversationId);
      },
      onRequestRevision: (prompt: string): void => {
        this.composer.setInputText(prompt);
        try { focusControl.requestFocus('chat_composer_textarea'); } catch (_e) {}
      },
      isSpecialistBotConversation: (conversationId: string): boolean =>
        getSpecialistBotStore().findByConversationId(conversationId) !== null,
      mainConversationId: getMainConversationIdSync,
    });
    this.modelContext.start({
      currentConversation: (): Conversation | null => this.presentation.conversation,
      error: (message: string): void => { this.presentation.errorMsg = message; },
      kvStore: getChatKvStore(), compactStore: getCompactStore(), getAssistants: getChatAssistants,
      resolveChoice: resolveEffectiveChatChoice, saveChoice: saveEffectiveChatChoice, mutateAssistant: mutateAssistant,
      compact: (id: string): Promise<ManualCompactionOutcome> => getConversationRunService().compact(id),
    });
    this.runDetails.start({
      loadSubAgentManager: getSubAgentManager,
      readSetting: (key: string): Promise<string | null> => getChatKvStore().get(key),
      runSnapshot: (id: string): ConversationRunSnapshot | null => getConversationRunService().snapshot(id),
      currentConversation: (): Conversation | null => this.presentation.conversation,
      currentStreamingTail: (): UIMessage[] => this.presentation.streamingTail,
      currentRegenTail: (): UIMessage | null => this.presentation.regenTail,
      sending: (): boolean => this.presentation.sending,
      error: (message: string): void => { this.presentation.errorMsg = message; },
      stop: (): void => { this.presentation.requestStop(); },
      submitVerdict: (command: ConversationVerdictCommand): boolean => this.presentation.submitConversationRun(command),
    });
    this.voiceCall.bind({
      remoteDialogueActive: (): boolean => this.cloudDialogue.isActiveMode(),
      runService: getConversationRunService(),
      currentConversation: (): Conversation | null => this.presentation.conversation,
      agentDisplayName: (): string => this.activeAgentDisplayName(),
      agentSoulMarkdown: (): string => this.agentRuntime.agentSoulMarkdown,
      onMinutesNotice: (message: string): void => {
        if (this.pageAlive && this.pageVisible) promptAction.showToast({ message: message });
      },
      onMinutesSaved: (saved: Conversation): void => {
        const selected = this.selectedVoiceCallCard;
        if (!this.pageAlive || !selected) return;
        projectVoiceCallTimeline(currentMessages(saved), '', this.activeAgentDisplayName()).cardsByIndex.forEach((card: VoiceCallCardModel): void => {
          if (card.callId === selected.callId) this.selectedVoiceCallCard = card;
        });
      },
      onSyncTimeline: (): void => { if (this.pageAlive) this.timeline.syncDataSource(); },
      userNickname: (): string => this.presentation.userNickname,
      loadCoreMemories: (messages: UIMessage[]): Promise<string[]> =>
        loadVoiceCoreMemories(getChatKvStore(), messages),
      onPickImageInCall: (): Promise<string[]> => pickVoiceImagesFromGallery(),
      onTakePhotoInCall: (): Promise<string | null> =>
        takeVoicePhotoWithCamera(getContext(this) as common.UIAbilityContext),
      onPickDocumentInCall: (): Promise<VoiceCallTextDocument | null> =>
        pickVoiceDocumentInCall(getContext(this) as common.UIAbilityContext),
      readPreservedAttachmentText: (rawPath: string): string | null =>
        readPreservedVoiceAttachmentText(getContext(this) as common.UIAbilityContext, rawPath),
      hostAvailability: (prompt: string): Promise<VoiceHostAvailability> =>
        readVoiceHostAvailability(this.cloudDialogue, prompt),
      dispatchRemoteHostMessage: (
        conversationId: string, target: 'mac' | 'cloud', prompt: string, gatewayId?: string,
      ): Promise<string> => dispatchVoiceRemoteHostPrompt(this.cloudDialogue, conversationId, target, prompt, gatewayId),
      persistRecapTodosAndMemories: (
        conversationId: string,
        recap: VoiceCallRecapResult,
      ): Promise<VoiceCallRecapPersistOutcome> =>
        persistVoiceCallRecapItems(getChatKvStore(), conversationId, recap),
      generateRecapText: (conversation: Conversation, prompt: string): Promise<string> =>
        generateVoiceCallRecapText(conversation, prompt),
      fetchRemotePendingApprovals: (): Promise<PendingApprovalItem[]> =>
        fetchVoiceRemotePendingApprovals(getChatKvStore()),
      resolveRemotePendingApproval: (
        item: PendingApprovalItem,
        decision: ApprovalResolveDecision,
        answer?: string,
        reason?: string,
      ): Promise<ApprovalResolveResponse> =>
        resolveVoiceRemotePendingApproval(getChatKvStore(), item, decision, answer, reason),
    });
    this.messageActions.start({
      repository: getChatRepository(), runService: getConversationRunService(), compactStore: getCompactStore(),
      currentConversation: (): Conversation | null => this.presentation.conversation,
      resolveRow: (row: MsgRow): MsgRow => resolveChatTimelineRow(this.timeline.rows, this.presentation.streamingTail, row),
      isSending: (): boolean => this.presentation.sending,
      ensureFullConversation: (): Promise<void> => this.presentation.ensureFullConversationForMutation(),
      listFavoriteNodeIds: listFavoriteNodeIds, setNodeFavorite: setNodeFavorite,
      onEdit: (row: MsgRow): void => { this.composer.startEditMessage(row); },
      canQuote: (row: MsgRow): boolean => this.cloudDialogue.canQuoteMessageInCurrentMode(row.message),
      canReact: (row: MsgRow): boolean => this.cloudDialogue.canReactToMessageInCurrentMode(row.message),
      isSpeakingMessage: (messageId: string): boolean => sharedUnifiedTtsEngine.activeMessageId() === messageId,
      onSpeak: (row: MsgRow): void => {
        sharedUnifiedTtsEngine.speakMessage(row.message.id, toText(row.message), {
          onFallbackToSystem: (reason: string): void => {
            promptAction.showToast({ message: `云端朗读已降级系统语音：${reason}`, duration: 2200 });
          },
          onError: (msg: string): void => {
            promptAction.showToast({ message: `朗读失败：${msg}`, duration: 2000 });
          },
        }).catch((err: Error): void => {
          promptAction.showToast({ message: `朗读失败：${err.message}`, duration: 2000 });
        });
      },
      onQuote: (row: MsgRow): void => {
        const convId: string = this.presentation.conversation?.id ?? '';
        const draft: ComposerReplyDraft | null = buildComposerReplyDraft(row.message, convId);
        if (draft !== null) {
          this.composer.setReplyDraft(draft);
        }
      },
      onReact: (row: MsgRow, emoji: string | null): void => {
        this.handleToggleMessageReaction(row, emoji);
      },
      onRegenerate: (nodeId: string): void => { this.presentation.regenerate(nodeId); },
      onForkSaved: (id: string): void => { router.pushUrl({ url: 'pages/ChatPage', params: { conversationId: id } }); },
      onLocateArchive: (full: Conversation, nodeId: string, index: number): void => {
        if (this.presentation.conversation?.id !== full.id) {
          router.pushUrl({ url: 'pages/ChatPage', params: { conversationId: full.id, nodeId: nodeId } });
          return;
        }
        this.presentation.conversation = full;
        this.smartUi.reconcileSmartUiSources(full);
        this.timeline.setRows(buildRows(full, this.timeline.rows));
        this.timeline.timelineLoadState = applyTailWindow(this.timeline.timelineLoadState, 0, full.messageNodes.length, full.messageNodes.length);
        this.timeline.followMode = 'paused';
        this.timeline.positionToTargetNode(nodeId, index);
      },
      onMessageCleanup: (id: string, messageId: string): void => {
        this.smartUi.cleanupSmartUiMessage(id, messageId);
        if (this.presentation.conversation?.id === id && this.composer.replyDraft?.sourceMessageId === messageId) {
          this.composer.clearReplyDraft();
        }
      },
      onError: (message: string): void => { this.presentation.errorMsg = message; },
      getShareContext: (): common.UIAbilityContext => getContext(this) as common.UIAbilityContext,
    });
    this.drawer.start({
      repository: getChatRepository(), runService: getConversationRunService(),
      currentConversationId: (): string => this.presentation.conversation?.id ?? '',
      closeModelMenu: (): void => { this.modelContext.closeModelMenu(); },
      suspendIME: (): void => {
        this.timeline.detachKeyboardListener(); this.timeline.imeKeyboardHeightVp = 0;
        try { inputMethod.getController().stopInputSession().catch((_e: Error): void => {}); } catch (_e) {}
      },
      resumeIME: (): void => {
        if (this.pageVisible) {
          this.timeline.enableKeyboardAvoidance();
          this.timeline.attachKeyboardListener();
        }
      },
      onNavigate: (target: string, id: string): void => {
        if (target === 'newChat') { this.newChat(); return; }
        if (target === 'conversation') { router.replaceUrl({ url: 'pages/ChatPage', params: { conversationId: id } }); return; }
        if (target === 'deletedCurrent') { router.replaceUrl({ url: 'pages/ChatPage' }); return; }
        if (target === 'tasks') { this.selectBottomDockTab('tasks'); return; }
        if (target === 'persona') {
          setTimeout((): void => {
            if (this.pageAlive) this.embodimentSheetOpen = true;
          }, 180);
          return;
        }
        const url: string = target === 'history' ? 'pages/HistoryPage'
          : target === 'council' ? 'pages/CouncilPage'
          : target === 'webmount' ? 'pages/SettingExperimentalWebMountPage'
          : target === 'apps' ? 'pages/MiniAppListPage'
          : target === 'settings' ? 'pages/SettingPage'
          : 'pages/ProfilePage';
        router.pushUrl({ url: url });
      },
      maybeAutoTitle: (conv: Conversation, force: boolean): Promise<void> => this.presentation.maybeAutoTitle(conv, force),
      cleanupConversation: (id: string): Promise<void> => this.smartUi.cleanupConversation(id),
      cleanupDeletedConversation: (full: Conversation): Promise<void> => cleanupDeletedConversation(full, getChatRepository(), getChatKvStore()),
      onError: (message: string): void => { this.presentation.errorMsg = message; },
    });
    this.artifacts.start(getChatRepository(), getConversationRunService(), {
      currentConversation: (): Conversation | null => this.presentation.conversation,
      fullyLoaded: (): boolean => this.timeline.timelineLoadState.fullyLoaded,
      enableGenerativeWidgets: (): boolean => this.presentation.displaySettings.enableGenerativeWidgets,
      error: (message: string): void => { this.presentation.errorMsg = message; },
      locateSource: (full: Conversation, nodeId: string, index: number): void => {
        if (this.stage.content === 'artifacts'
          || (this.stage.content === 'persona' && this.shellLayout().stageMode === 'overlay')) {
          this.closeStageSurface();
        }
        this.presentation.conversation = full;
        this.smartUi.reconcileSmartUiSources(full);
        this.timeline.setRows(buildRows(full, this.timeline.rows));
        this.timeline.timelineLoadState = applyTailWindow(this.timeline.timelineLoadState, 0, full.messageNodes.length, full.messageNodes.length);
        this.timeline.followMode = 'paused';
        this.timeline.positionToTargetNode(nodeId, index);
      },
    }, readDocumentPreview);
    const timelinePorts: ChatTimelineCallbacks = {
      currentConversation: (): Conversation | null => this.presentation.conversation,
      currentStreamingTail: (): UIMessage[] => this.presentation.streamingTail,
      currentRegenTail: (): UIMessage | null => this.presentation.regenTail,
      currentRegenNodeId: (): string => this.presentation.regenNodeId,
      waitingHeadline: (): string => this.presentation.waitingHeadline,
      personaHeadlines: (): Map<string, string> => {
        const id: string = this.presentation.conversation?.id ?? '';
        const headlines: Map<string, string> = getConversationTaskRunner().personaHeadlines(id);
        const headline: string = this.presentation.thinkingHeadline;
        if (headline.length > 0 && headline !== '正在思考') {
          const tail: UIMessage[] = this.presentation.streamingTail;
          const message: UIMessage | undefined = tail[tail.length - 1];
          if (message?.role === 'assistant') headlines.set(message.id, headline);
        }
        return headlines;
      },
      isSending: (): boolean => this.presentation.sending,
      currentSuggestions: (): string[] => this.presentation.suggestions,
      headerHeight: (): number => headerTopSpacerHeight(this.statusBarHeight, this.shellLayout().compactHeader) - this.statusBarHeight,
      statusBarHeight: (): number => this.statusBarHeight,
      activeArtifactInteraction: (): string => this.activeArtifactInteraction,
      compactBoundaryCount: (id: string): number => this.modelContext.compactBoundaryCount(id),
      currentCompacts: (): ConversationCompact[] => this.modelContext.contextCompacts,
      activeVoiceCallId: (): string => this.voiceCall.activeCallId(),
      agentDisplayName: (): string => this.activeAgentDisplayName(),
    };
    this.timeline.start(this.getUIContext(), getChatRepository(), timelinePorts);
    this.timeline.setActiveStreamingMessageIdsProvider((): ReadonlySet<string> => {
      const ids: Set<string> = new Set<string>();
      const convId: string = this.presentation.conversation?.id ?? '';
      if (convId.length > 0) {
        const active = getConversationTaskRunner().activeAndQueuedTasksForConversation(convId);
        for (const t of active) {
          if (t.assistantMessageId.length > 0) ids.add(t.assistantMessageId);
        }
      }
      return ids;
    });
    this.timeline.setEpisodeLedgerProvider((): ChatEpisodeLedger | null => {
      const conv: Conversation | null = this.presentation.conversation;
      const convId: string = conv?.id ?? '';
      if (convId.length > 0 && convId !== this.boundEpisodeConvId) {
        this.bindEpisodeLedger(convId);
      }
      return conv !== null ? projectEpisodeLedger(getCachedEpisodeLedger(conv.id), conv.messageNodes) : null;
    });
    this.timeline.enableKeyboardAvoidance();
    this.pageAlive = true;
    this.stage.lastStageMode = this.shellLayout().stageMode;
    getChatKvStore().get(WIDE_STAGE_PINNED_KV_KEY).then((raw: string | null): void => {
      if (!this.pageAlive) return;
      const mode = this.shellLayout().stageMode;
      const opened: boolean = this.stage.hydratePinned(raw, mode);
      if (opened) {
        if (this.stage.content === 'tasks' || this.stage.content === 'notes') {
          this.bottomDockTab = this.stage.content;
        } else if (this.stage.content === 'artifacts'
          || (this.stage.content === 'persona' && this.stage.personaTab === 'artifacts')) {
          this.artifacts.openArtifactShelf().catch((): void => {});
        }
        this.syncMacTaskPolling();
      }
    }).catch((): void => {});
    this.smartUi.start(getChatSmartUiDraftStore(getChatKvStore()), (message: string): void => {
      if (this.pageAlive) this.presentation.errorMsg = message;
    });
    this.modelContext.refreshNativeContextEstimate();
    this.pageVisible = true;
    this.syncStreamingFrameRate();
    this.timeline.initialJumpSuppressedUntilUserScroll = false;
    // WebMount 会话宿主:首次 open 时按需挂载(避免常驻隐藏 Web)
    this.runDetails.bindWebmountHooks();
    this.runDetails.loadWebMountGlobalToggles();
    // 空状态问候名(读 KV user_nickname, 缺省空)
    getChatKvStore().get('user_nickname').then((n: string | null): void => {
      if (this.pageAlive) this.greetName = n === null ? '' : n;
    });
    // amber 光标闪烁(525ms)
    if (this.cursorTimer !== -1) clearInterval(this.cursorTimer);
    this.cursorTimer = setInterval((): void => {
      if (this.pageAlive) this.cursorOn = !this.cursorOn;
    }, 525);
    // 1:1 原型空态 hero:问候句 3.2s 淡入淡出轮换
    this.startGreetTimer();
    // 水合专职 Bot 列表、主会话 ID、个人待办收件箱与动态便签墙
    hydrateSpecialistBotStore().catch((): void => {});
    hydrateMainConversationId(getChatKvStore()).catch((): void => {});
    syncCachedMainSoulState(getChatKvStore()).catch((): void => {});
    hydratePersonalTodoStore().catch((): void => {});
    getSubAgentManager().catch((): void => {});
    hydrateAgentNotesStore().catch((): void => {});
    // 每次进入(含从选择器返回)刷新模型标签
    this.composer.refreshQuickMessages();
    hydrateSubAgentSetting().then((setting): void => {
      if (!this.pageAlive) return;
      this.composer.subAgentEnabled = setting.enabled; this.composer.subAgentMode = setting.mode;
    });
    // D-110:上下文窗口快照(ModelRegistry.MODEL_CONTEXT_WINDOW 注册表查询
    //   = P1 登记;取持久化 model.contextWindowTokens = Android 未知模型
    //   回退路径 :110-111)
    this.modelContext.refreshEffectiveModelState();
    // D-070:搜索 SDK 运行时装配(幂等)+ 搜索偏好加载(SearchTools 工具组接线)
    ensureSearchSdk();
    this.composer.refreshSearchSettings();
    // D-131:AgentTaskTools 水合(异步单例就绪后入目录;ChatService.kt:2299 无条件)
    getAgentTaskTools().then((tools: AgentTool[]): void => {
      if (!this.pageAlive) return;
      this.agentTaskToolsCache = tools;
    });
    // D-130:cron 四工具水合(异步单例就绪后入目录;LocalTools.kt:181 位)
    getAgentCronTools().then((tools: AgentTool[]): void => {
      if (!this.pageAlive) return;
      this.agentCronToolsCache = tools;
    });
    // D-071b:OCR 种子加载(providers/ocr_model/ocr_prompt 快照)
    this.composer.reloadOcrSeed();
    // D-087:compress 任务模型选择快照(resolveTaskChatModel(compressModelId),
    //   未设 = AUTO → findById 必失 → 回退当前 chat 模型,语义逐字)
    readTaskModelReference(TASK_COMPRESS_MODEL_KEY).then((reference): void => {
      if (!this.pageAlive) return;
      resolveTaskModelReference(reference).then((choice): void => {
        if (!this.pageAlive) return;
        this.compressChoice = choice;
        this.taskChoicesLoaded = true;
      });
    });
    // D-094:任务提示词快照(compress 同步位;缺失键 → DEFAULT_*)
    loadTaskPrompts().then((prompts: TaskPrompts): void => {
      if (!this.pageAlive) return;
      this.taskPromptsCache = prompts;
    });
    // D-072:agent_runtime 快照加载(enableTimeReminder 等;缺失/损坏 → 默认 false)
    loadAgentRuntimeSnapshot(getChatKvStore()).then((snap: AgentRuntimeSnapshot): void => {
      if (!this.pageAlive) return;
      this.agentRuntime = snap;
      this.runDetails.setOperationPreviewMode(snap.operationPreviewMode);
    });
    // generate_image 装配门:生图槽解析到 OpenAI 兼容 image 模型才注册工具
    imageGenToolAvailable().then((ok: boolean): void => {
      if (this.pageAlive) this.composer.imageGenConfigured = ok;
    }).catch((): void => {});
    // MiniApp:miniapp setting 快照(enabled 门;transform 调用时读,
    //   Android ctx.settings.agentRuntime.miniApp 语义)
    loadMiniAppSetting(getChatKvStore()).then((setting: MiniAppSetting): void => {
      if (!this.pageAlive) return;
      this.miniAppSetting = setting;
    });
    // D-120:MCP manager 初始化(settings hydrate → 订阅回放真值,
    //   Android settingsFlow collect 时序等价);assistant mcpServers 白名单
    //   provider 于 runtime 解析后接线(wireMcpAssistant — 会话绑定 assistant,
    //   Android settings.getCurrentAssistant() 的页面级等价,登记偏差)
    initMcpManager().catch((e: Error): void => {
      hilog.error(0x0001, 'Chat.Page', 'initMcpManager failed: %{public}s', e.message);
    });
    // D-073:display_setting 快照(placeholder nickname/user + Phase 1 滚动偏好)
    loadDisplaySetting(getChatKvStore()).then((setting: DisplaySetting): void => {
      if (!this.pageAlive || !this.pageVisible) return;
      this.presentation.displaySettings = setting;
      this.presentation.userNickname = setting.userNickname;
      this.presentation.userAvatar = setting.userAvatar;
      this.timeline.enableAutoScroll = setting.enableAutoScroll;
      this.timeline.showMessageJumper = setting.showMessageJumper;
      this.presentation.enableGenerationNotification = setting.enableNotificationOnMessageGeneration;
      this.runDetails.loadWebMountGlobalToggles();
      this.presentation.autoCloseThinking = setting.autoCloseThinking;
      if (!this.timeline.enableAutoScroll) this.timeline.followMode = 'idle';
    });
    this.composer.refreshMentionRoles();
    const params = router.getParams() as Record<string, string>;
    const initialHandoffId: string = takeInitialHandoffConversationId();
    const convId: string = (params?.['conversationId'] ?? '') || initialHandoffId;
    const voiceCallRoute: string = params ? (params['voiceCallRoute'] ?? '') : '';
    if (voiceCallRoute === 'invite' || voiceCallRoute === 'agent') {
      this.pendingVoiceCallConversationId = convId;
      this.pendingVoiceCallAllowsPermissionPrompt = voiceCallRoute === 'invite';
    }
    this.suspendedMainFollowupId = params ? (params['mainFollowupId'] ?? '') : '';
    const handoffWorkItemId: string = params ? (params['handoffWorkItemId'] ?? '') : '';
    if (convId.length > 0 && handoffWorkItemId.length > 0) this.cloudDialogue.toggleFollowupTarget(handoffWorkItemId);
    if (convId.length > 0 && convId === getMainConversationIdSync() && this.suspendedMainFollowupId.length > 0) {
      this.cloudDialogue.toggleFollowupTarget(this.suspendedMainFollowupId);
      this.suspendedMainFollowupId = '';
    }
    const recipeManualId: string = params ? (params['recipeManualToolCallId'] ?? '') : '';
    const pluginManualId: string = params ? (params['pluginManualToolCallId'] ?? '') : '';
    const manualId: string = recipeManualId.length > 0 ? recipeManualId : pluginManualId;
    this.presentation.loadedRestoreVersion = conversationRestoreVersion(convId);
    // Phase 1:首屏定位参数(最小兼容:initialMessageIndex 数字 index;nodeId 定位行)
    const initialIndexParam: string = params ? (params['initialMessageIndex'] ?? '') : '';
    const initialNodeIdParam: string = params ? (params['nodeId'] ?? '') : '';
    this.cloudDialogue.clearTurnProgress();
    if (convId.length > 0) {
      setActiveChatConversationId(convId);
      this.markBotConversationViewed(convId);
      setMainConversationId(getChatKvStore(), convId).catch((): void => {});
      this.composer.useExistingConversationDraft();
      const existingRun: ConversationRunSnapshot | null = getConversationRunService().snapshot(convId);
      this.presentation.attachConversationRun(convId);
      if (existingRun !== null && (existingRun.sending || existingRun.conversation !== null)) {
        this.composer.restoreInputDraft(`chat_input_draft/${convId}`);
        if (existingRun.conversation !== null && initialNodeIdParam.length > 0) {
          const index: number = existingRun.conversation.messageNodes.findIndex((node: MessageNode): boolean => node.id === initialNodeIdParam);
          if (index >= 0) this.timeline.positionToTargetNode(initialNodeIdParam, index); else this.timeline.applyInitialScroll(-1);
        } else if (existingRun.conversation !== null && initialIndexParam.length > 0) {
          const index: number = Number(initialIndexParam);
          const node: MessageNode | undefined = existingRun.conversation.messageNodes[index];
          if (Number.isInteger(index) && index >= 0 && node !== undefined) this.timeline.positionToTargetNode(node.id, index);
          else this.timeline.applyInitialScroll(-1);
        } else this.timeline.applyInitialScroll(-1);
        return;
      }
      // Phase 5:默认只加载尾部窗口(长会话首帧只渲染最近 TIMELINE_PAGE_SIZE 节点);
      //   this.presentation.conversation 仍经 getById 全量装载 — 生成/checkpoint/上下文引擎
      //   照旧读完整会话,rows 仅承载窗口(全量 invariant 见 ensureFullConversationLoaded)
      getChatRepository().getConversationTailWindow(convId, TIMELINE_PAGE_SIZE)
        .then((window): void => {
          if (!this.pageAlive || this.presentation.serviceOwnsConversation(convId)) return;
          this.timeline.timelineLoadState = applyTailWindow(
            this.timeline.timelineLoadState,
            window.oldestLoadedIndex, window.nodes.length, window.totalNodeCount);
          this.timeline.setRows(buildRowsFromNodes(window.nodes, this.timeline.rows));
          this.presentation.conversationLoaded = true;
        })
        .catch((e: Error): void => {
          hilog.warn(HILOG_DOMAIN, HILOG_TAG, 'load tail window failed: %{public}s', e.message);
        })
        .then((): Promise<Conversation | null> => this.presentation.ensureFullConversationLoaded(convId))
        .then(async (loaded: Conversation | null): Promise<void> => {
          let full: Conversation | null = loaded;
          this.refreshCrossDeviceInbox();
          if (!this.pageAlive || this.presentation.serviceOwnsConversation(convId)) return;
          this.presentation.conversationLoaded = true;
          if (full === null) {
            if (this.timeline.rows.length === 0) this.presentation.errorMsg = '会话不存在';
            return;
          }
          if (!hasActiveConversationRuns([full.id])) {
            try {
              const recovered: Conversation = recoverInterruptedSideEffectTools(recoverInterruptedPlugins(
                recoverInterruptedWebMountGoals(recoverInterruptedRecipes(full)),
                createNativePluginJsTransport().hasSession));
              if (recovered !== full) {
                const release: () => void = beginConversationRestore([full.id]);
                try { await getChatRepository().save(recovered); } finally { release(); }
                if (!this.pageAlive) return;
                full = recovered;
                this.timeline.setRows(buildRowsFromNodes(full.messageNodes.slice(this.timeline.timelineLoadState.oldestLoadedIndex), this.timeline.rows));
              }
            } catch (error) {
              if (this.pageAlive) this.presentation.errorMsg = error instanceof Error ? chatCompactionErrorText(error) : String(error);
              return;
            }
          }
          this.presentation.conversation = full;
          setActiveChatConversationId(full.id);
          this.tryAutoStartVoiceCall();
          this.smartUi.reconcileSmartUiSources(full);
          if (this.isShowingStageArtifactShelf() && !this.artifacts.artifactShelfOpen) {
            this.artifacts.openArtifactShelf().catch((): void => {});
          }
          this.presentation.conversationArrivedTick++;
          this.composer.restoreInputDraft(`chat_input_draft/${full.id}`);
          this.modelContext.refreshEffectiveModelState();
          if (this.timeline.rows.length === 0 && full.messageNodes.length > 0) {
            this.timeline.setRows(buildRows(full, this.timeline.rows));
            this.timeline.timelineLoadState = applyTailWindow(
              this.timeline.timelineLoadState, 0, full.messageNodes.length, full.messageNodes.length);
          }
          this.presentation.title = full.title.length > 0 ? full.title : '对话';
          this.modelContext.refreshContextCompacts();
          // Phase 5:首屏定位使用全量会话解析绝对节点索引，再让窗口层按需前插。
          // 这样 nodeId/initialMessageIndex 指向尾窗之外的旧消息时不会误滚到底部。
          let targetNodeId: string = '';
          let targetNodeIndex: number = -1;
          if (initialNodeIdParam.length > 0) {
            targetNodeIndex = full.messageNodes.findIndex(
              (n: MessageNode): boolean => n.id === initialNodeIdParam);
            if (targetNodeIndex >= 0) targetNodeId = initialNodeIdParam;
          } else if (initialIndexParam.length > 0) {
            const parsedIndex: number = Number(initialIndexParam);
            if (Number.isInteger(parsedIndex) && parsedIndex >= 0 &&
              parsedIndex < full.messageNodes.length) {
              targetNodeIndex = parsedIndex;
              targetNodeId = full.messageNodes[parsedIndex].id;
            }
          }
          if (targetNodeIndex < 0) {
            this.timeline.applyInitialScroll(-1);
          } else {
            this.timeline.positionToTargetNode(targetNodeId, targetNodeIndex);
          }
          if (manualId.length > 0) {
            const messages: UIMessage[] = currentMessages(full);
            const manual: UIMessagePartTool | undefined = messages.length > 0
              ? messages[messages.length - 1].parts.find((part: UIMessagePart): boolean =>
                part.type === 'tool' && (part as UIMessagePartTool).toolCallId === manualId) as UIMessagePartTool | undefined
              : undefined;
            if (manual !== undefined && (manual.metadata?.['recipe_manual'] === true
              || manual.metadata?.['plugin_manual'] === true)
              && manual.output.length === 0 && manual.approvalState.type === 'auto') this.presentation.resumeToolLoop(full);
          }
          this.composer.drainPendingQueue();
          const draftText: string = params?.['initialDraftText'] ?? '';
          if (draftText.length > 0) {
            const draftId: string = full.id;
            const saved: string | null = await getChatKvStore().get(`chat_input_draft/${draftId}`).catch((): null => null);
            if (this.pageAlive && this.presentation.conversation?.id === draftId) {
              const current: string = this.composer.inputText || saved || '';
              this.composer.setInputText(current.trim().length > 0 ? `${current}\n${draftText}` : draftText);
            }
          }
          const existingInitialText: string = params ? (params['initialText'] ?? '') : '';
          const existingSendMode: string = params ? (params['sendMode'] ?? 'send') : 'send';
          if (existingInitialText.length > 0 && this.pageAlive) {
            this.composer.setInputText(existingInitialText);
            if (existingSendMode === 'append') {
              this.composer.sendWithoutAnswer();
            } else {
              this.composer.send();
            }
          }
        });
    } else {
      // 新对话:支持 router 参数 assistantId 指定助手(D-028)
      const wantAssistantId: string = params ? (params['assistantId'] ?? '') : '';
      getChatAssistants().then((assistants): void => {
        // 加载完成时页面可能已销毁:不再写状态、更不得触发 send()(死页开生成)
        if (!this.pageAlive) return;
        const incomingChatId: string = takeInitialHandoffConversationId();
        if (incomingChatId.length > 0) {
          router.replaceUrl({ url: 'pages/ChatPage', params: { conversationId: incomingChatId } });
          return;
        }
        let picked: Assistant = assistants[0];
        for (const a of assistants) {
          if (a.id === wantAssistantId) {
            picked = a;
            break;
          }
        }
        const fresh = makeConversation(newId(), [], { assistantId: picked.id });
        setActiveChatConversationId(fresh.id);
        setMainConversationId(getChatKvStore(), fresh.id).catch((): void => {});
        this.markBotConversationViewed(fresh.id);
        this.presentation.conversation = seedConversationWithPresets(fresh, picked);
        this.presentation.unsavedConversationSeed = this.presentation.conversation;
        getConversationRunService().seedNewConversation(this.presentation.conversation);
        this.presentation.attachConversationRun(fresh.id);
        this.presentation.conversationLoaded = true;
        // 未发送新会话:恢复 __unsaved__ 稳定键草稿(fresh.id 每次进页都变,不可作键)
        this.composer.restoreInputDraft('chat_input_draft/__unsaved__');
        this.modelContext.refreshEffectiveModelState();
        // Phase 5:新会话空窗口 = fullyLoaded(rows 直接全量展示)
        this.timeline.setRows(buildRows(this.presentation.conversation, this.timeline.rows));
        this.timeline.timelineLoadState = applyTailWindow(
          this.timeline.timelineLoadState, 0, this.timeline.rows.length, this.timeline.rows.length);
        // Phase 1:新会话首帧滚底(无目标)
        this.timeline.applyInitialScroll(-1);
        // 消费首页传入的 initialText(首页输入框发送);无则显示空状态 hero(不自动发送)
        const initialText: string = params ? (params['initialText'] ?? '') : '';
        const sendMode: string = params ? (params['sendMode'] ?? 'send') : 'send';
        const openImagePicker: boolean = params ? params['openImagePicker'] === 'true' : false;
        if (initialText.length > 0) {
          this.composer.setInputText(initialText);
          if (sendMode === 'append') {
            this.composer.sendWithoutAnswer();
          } else {
            this.composer.send();
          }
        }
        if (openImagePicker && !this.composer.initialImagePickerConsumed && this.pageAlive) {
          this.composer.initialImagePickerConsumed = true;
          setTimeout((): void => {
            if (this.pageAlive && this.pageVisible) this.composer.pickImages();
          }, 0);
        }
      });
    }
    // P4:IME 键盘避让(RESIZE) + 高度监听(aboutToDisappear 注销)
    this.timeline.enableKeyboardAvoidance();
    this.timeline.attachKeyboardListener();
  }

  private clearComposerSuggestions(): void {
    const owner: string = this.presentation.conversation?.id ?? '';
    if (owner.length > 0) getConversationRunService().clearSuggestions(owner);
    this.presentation.suggestions = [];
  }

  private refreshCloudSuggestionsAsync(events: CloudDialogueEvent[], replyId: string, owner: string): void {
    if (!this.pageVisible || this.presentation.conversation?.id !== owner ||
      this.composer.inputText.trim().length > 0) return;
    const running = this.cloudDialogue.runningTasks().filter((task): boolean =>
      this.cloudDialogue.conversationIdForTask(task.workItemId, task.topicId) === owner);
    const pendingWork: string[] = running.slice(0, 8).map((t): string =>
      t.progressText.length > 0 ? t.progressText : `${t.title} 仍在执行中`,
    );
    const ctx = buildCloudSuggestionContext(events, replyId, pendingWork);
    if (ctx === null) return;
    const service = getConversationRunService();
    const epoch: number = service.beginSuggestions(owner);
    if (epoch < 0) return;
    Promise.all([
      loadTaskPrompts(),
      readTaskModelReference(TASK_SUGGESTION_MODEL_KEY).then((ref) => resolveTaskModelReference(ref)),
    ]).then(async (res): Promise<void> => {
      const prompts = res[0];
      const choice = res[1];
      if (choice === null || !this.pageAlive || !this.cloudDialogue.isActiveMode()) return;
      const suggestions = await runContextAwareSuggestions(ctx, {
        locale: '简体中文',
        template: prompts.suggestionPrompt,
        generateText: async (prompt: string): Promise<string> => {
          const headers: Record<string, string> = {};
          for (const h of choice.model.customHeaders) {
            const name: string = h.name.trim();
            if (name.length > 0) headers[name] = h.value.trim();
          }
          const api: OpenAIChatApi = await prepareProviderApi(choice.provider, headers);
          const chunk = await api.generateText([makeUserMessage(prompt)], makeTextGenerationParams({
            model: toChatModel(choice.model), reasoningLevel: 'off', customBody: choice.model.customBodies,
          }));
          const msg = chunk.choices.length > 0 ? chunk.choices[0].message : null;
          return msg !== null ? toText(msg) : '';
        },
      });
      if (this.pageVisible && this.cloudDialogue.isActiveMode() && this.presentation.conversation?.id === owner &&
        this.composer.inputText.trim().length === 0) service.publishSuggestions(owner, epoch, suggestions);
    }).catch((): void => {});
  }

  // 「+」新对话: 重置为一个全新会话(替换当前页)
  private newChat(): void {
    router.replaceUrl({ url: 'pages/ChatPage' });
  }

  private delegateTodoSuggestionToMain(item: PersonalTodoItem): void {
    const curId: string = this.presentation.conversation?.id ?? '';
    const mainId: string = this.mainConversationIdStore.trim().length > 0
      ? this.mainConversationIdStore.trim()
      : (getMainConversationIdSync() || curId);
    const notePart: string = item.note.trim().length > 0 ? `\n补充说明：${item.note.trim()}` : '';
    const prompt: string = `请帮我处理这项待办：「${item.title}」${notePart}`;
    if (mainId.length > 0) {
      getPersonalTodoStore().adoptAndAttachConversation(item.id, mainId, '主对话').catch((): void => {});
    }
    if (mainId.length === 0 || mainId === curId) {
      this.composer.setInputText(prompt);
      this.composer.send();
      return;
    }
    ensureBotTargetConversation(mainId, getChatRepository(), getChatAssistants)
      .then((): void => {
        if (!this.pageAlive) return;
        router.replaceUrl({
          url: 'pages/ChatPage',
          params: { conversationId: mainId, initialText: prompt, sendMode: 'send' },
        });
      })
      .catch((err: Error): void => {
        if (this.pageAlive) this.presentation.errorMsg = err.message;
      });
  }

  private continueNoteInChat(entry: NotesWallEntry): void {
    const curId: string = this.presentation.conversation?.id ?? '';
    const mainId: string = this.mainConversationIdStore.trim().length > 0
      ? this.mainConversationIdStore.trim()
      : getMainConversationIdSync();
    const targetConvId: string = (entry.conversationId !== null && entry.conversationId.trim().length > 0)
      ? entry.conversationId.trim()
      : (mainId.length > 0 ? mainId : curId);
    const explicitPrompt: string = entry.cloudCard !== null && typeof entry.cloudCard.checkPrompt === 'string'
      ? entry.cloudCard.checkPrompt.trim()
      : '';
    const cleanBody: string = stripNoteMarkdownSyntax(sanitizeNoteBody(entry.body));
    const snippet: string = cleanBody.length > 360 ? `${cleanBody.substring(0, 359)}…` : cleanBody;
    const prompt: string = explicitPrompt.length > 0
      ? explicitPrompt
      : (snippet.length > 0 && snippet !== entry.title
        ? `关于动态「${entry.title}」：\n${snippet}\n\n我们接着聊这个。`
        : `关于动态「${entry.title}」，我们接着聊这个。`);
    if (targetConvId.length === 0 || targetConvId === curId) {
      this.composer.setInputText(prompt);
      this.composer.send();
      return;
    }
    router.replaceUrl({
      url: 'pages/ChatPage',
      params: { conversationId: targetConvId, initialText: prompt, sendMode: 'send' },
    });
  }

  private countTimelineArtifacts(): number {
    let count: number = 0;
    for (const row of this.timeline.rows) {
      for (const part of row.message.parts) {
        if (part.type === 'image' || part.type === 'document' || part.type === 'mini_app') count++;
      }
    }
    return count;
  }

  @StorageProp(APP_STORAGE_TASK_INBOX_SUB_AGENT_RUNS) @Watch('observeQuietUnseenSignals') private taskInboxSubAgentRuns: SubAgentRun[] = [];
  @StorageProp(APP_STORAGE_PERSONAL_TODOS_EPOCH) @Watch('observeQuietUnseenSignals') private personalTodosEpoch: number = 0;
  @StorageProp(APP_STORAGE_AGENT_NOTES_EPOCH) @Watch('observeQuietUnseenSignals') private agentNotesEpoch: number = 0;

  private buildExternalInputs(): ExternalTaskProjectionInput[] {
    const out: ExternalTaskProjectionInput[] = [];
    const seenCloudIds: Set<string> = new Set<string>();
    for (const t of this.cloudDialogue.tasks) {
      seenCloudIds.add(t.workItemId);
      let status: 'running' | 'blocked' | 'failed' | 'completed' | 'cancelled' = 'completed';
      if (t.status === 'queued' || t.status === 'running') status = 'running';
      else if (t.status === 'blocked') status = 'blocked';
      else if (t.status === 'failed' || t.status === 'interrupted' || t.status === 'unknown' || t.outcomeUnknown === true) {
        status = 'failed';
      } else if (t.status === 'cancelled') status = 'cancelled';
      out.push({
        externalId: cloudTodoExternalId(t.workItemId),
        kind: 'cloud_task',
        title: t.title === `任务 ${shortWorkItemId(t.workItemId)}` ? '云端任务' : t.title,
        endpointLabel: '云端',
        conversationId: this.cloudDialogue.conversationIdForTask(t.workItemId, t.topicId),
        status,
        progressText: t.progressText,
        resultText: t.resultText,
        updatedAtMs: t.updatedAt,
      });
    }

    for (const s of this.macTaskSessions) {
      const stateLower: string = s.state.toLowerCase();
      let status: 'running' | 'blocked' | 'failed' | 'completed' | 'cancelled' = 'completed';
      if (s.pendingApproval !== undefined || stateLower === 'waiting' || stateLower === 'stalled') {
        status = 'blocked';
      } else if (s.abnormal || stateLower === 'failed' || stateLower === 'error') {
        status = 'failed';
      } else if (stateLower === 'running' || stateLower === 'working' || stateLower === 'active') {
        status = 'running';
      } else if (stateLower === 'cancelled') {
        status = 'cancelled';
      }
      out.push({
        externalId: macTodoExternalId(s.key),
        kind: 'mac_task',
        title: s.subject.trim().length > 0 ? s.subject : s.agent,
        endpointLabel: s.host && s.host.trim().length > 0 ? s.host.trim() : 'Mac',
        conversationId: '',
        status,
        progressText: s.waitReason ?? '',
        resultText: '',
        updatedAtMs: s.updatedAt,
      });
    }

    for (const lt of getConversationTaskRunner().recentTasks(24)) {
      if (seenCloudIds.has(lt.taskId)) continue;
      let status: 'running' | 'blocked' | 'failed' | 'completed' | 'cancelled' = 'completed';
      if (lt.status === 'queued' || lt.status === 'running') status = 'running';
      else if (lt.status === 'failed' || lt.status === 'interrupted') status = 'failed';
      else if (lt.status === 'cancelled') status = 'cancelled';
      out.push({
        externalId: localTodoExternalId(lt.taskId),
        kind: 'local_task',
        title: lt.title,
        endpointLabel: '本机',
        conversationId: lt.conversationId,
        status,
        progressText: lt.progressText,
        resultText: lt.resultText,
        updatedAtMs: lt.updatedAt,
      });
    }

    for (const run of this.taskInboxSubAgentRuns) {
      let status: 'running' | 'blocked' | 'failed' | 'completed' | 'cancelled' = 'completed';
      if (run.status === 'running') status = 'running';
      else if (run.status === 'approval_required') status = 'blocked';
      else if (run.status === 'failed' || run.status === 'interrupted' || run.status === 'timed_out') {
        status = 'failed';
      } else if (run.status === 'cancelled') status = 'cancelled';
      out.push({
        externalId: subAgentTodoExternalId(run.runId, run.startedAtMs),
        kind: 'sub_agent_task',
        title: run.task.objective.trim().length > 0 ? run.task.objective : run.definition.name,
        endpointLabel: '子代理',
        conversationId: run.parentConversationId,
        status,
        progressText: run.displayText ?? '',
        resultText: '',
        updatedAtMs: run.updatedAtMs,
      });
    }
    return out;
  }

  private taskInboxProjectionSnapshot(): TaskInboxProjection {
    if (this.personalTodosEpoch < 0 || this.cloudDialogue.uiTick < 0) {
      return {
        activeItems: [],
        suggestedItems: [],
        recentDoneItems: [],
        badgeCount: 0,
        attentionCount: 0,
        completedExternalIdsInView: [],
      };
    }
    return buildTaskInboxProjection({
      todoState: getPersonalTodoStore().snapshot(),
      externalTasks: this.buildExternalInputs(),
      mainConversationId: this.mainConversationIdStore.trim().length > 0
        ? this.mainConversationIdStore.trim()
        : getMainConversationIdSync(),
      specialistBots: this.specialistBotsSnapshot(),
    });
  }

  private unreadNotesBadgeCount(): number {
    if (this.agentNotesEpoch < 0 || this.cloudDialogue.uiTick < 0) return 0;
    return buildNotesWallProjection({
      notesState: getAgentNotesStore().snapshot(),
      cloudCards: this.cloudDialogue.proactiveCards,
      mainConversationId: this.mainConversationIdStore.trim().length > 0
        ? this.mainConversationIdStore.trim()
        : getMainConversationIdSync(),
      mainPersonaName: this.agentSoulDisplayName,
      specialistBots: this.specialistBotsSnapshot(),
    }).unreadCount;
  }

  private pendingApprovalCount(): number {
    let count: number = 0;
    for (const row of this.timeline.rows) {
      for (const part of row.message.parts) {
        if (part.type === 'tool' && (part as UIMessagePartTool).approvalState.type === 'pending') count++;
      }
    }
    return count;
  }

  private consecutiveErrorCount(): number {
    return consecutiveTurnToolFailures(this.timeline.rows.map((r: ChatTimelineRow): UIMessage => r.message));
  }

  private hasOverlaySheetOpen(): boolean {
    return !this.pageVisible || this.embodimentSheetOpen || this.botEditorOpen
      || this.turnStepsSheetOpen || this.voiceCallSheetOpen || this.handoffSheetOpen
      || this.presentation.recapOpen
      || this.modelContext.modelMenuOpen || this.modelContext.compactSummaryOpen || this.cloudDialogue.cloudModelMenuOpen
      || this.drawer.drawerOpen
      || this.messageActions.workspacePanelOpen
      || this.messageActions.exportSheetOpen || this.messageActions.copySheetOpen || this.messageActions.actionsSheetOpen
      || this.artifacts.artifactShelfOpen || this.artifacts.documentPreviewOpen || this.artifacts.artifactDiffOpen
      || this.runDetails.denyDialogOpen || this.runDetails.councilSheetOpen || this.runDetails.subAgentSheetOpen
      || this.runDetails.webmountSheetOpen || this.runDetails.toolPreviewSheetOpen
      || (this.shellLayout().stageMode === 'sheet' && this.runDetails.sandboxSheetOpen);
  }

  private resetTopBarMood(): void {
    if (this.moodTimer !== -1) {
      clearTimeout(this.moodTimer);
      this.moodTimer = -1;
    }
    this.moodStabilizer.reset('idle');
    this.topBarMood = 'idle';
  }

  private hasCurrentTurnActivity(): boolean {
    if (this.presentation.sending) return true;
    if (!this.cloudDialogue.isActiveMode()) return this.cloudDialogue.runningTasks().length > 0;
    if (this.cloudDialogue.activeProgressText.length > 0) return true;
    const owner: string = this.presentation.conversation?.id ?? '';
    return owner.length > 0 && this.cloudDialogue.runningTasks().some((task): boolean =>
      this.cloudDialogue.conversationIdForTask(task.workItemId, task.topicId) === owner);
  }

  private scrollToActiveTail(): void {
    const conversation: Conversation | null = this.presentation.conversation;
    if (conversation !== null && !this.presentation.sending && !this.cloudDialogue.isActiveMode()) {
      const active = getConversationTaskRunner().activeAndQueuedTasksForConversation(conversation.id)
        .filter((task): boolean => task.status === 'running');
      if (active.length > 0) {
        const nodeId: string = active[active.length - 1].assistantNodeId;
        const index: number = conversation.messageNodes.findIndex((node: MessageNode): boolean => node.id === nodeId);
        if (index >= 0) {
          this.timeline.positionToTargetNode(nodeId, index);
          return;
        }
      }
    }
    this.timeline.jumpToBottom();
  }

  private activeRunningToolNameForPersona(): string {
    const _v: number = this.runDetails.snapshotVersion;
    const live = this.runDetails.liveActivity;
    if (_v >= 0 && live !== null && live.status === 'running' && live.toolName.trim().length > 0) {
      return live.toolName.trim();
    }
    const tail: UIMessage[] = this.presentation.regenTail !== null
      ? [this.presentation.regenTail]
      : this.presentation.streamingTail;
    for (let i: number = tail.length - 1; i >= 0; i--) {
      const parts: UIMessagePart[] = tail[i].parts;
      for (let j: number = parts.length - 1; j >= 0; j--) {
        const part: UIMessagePart = parts[j];
        if (part.type === 'tool' && part.output.length === 0 && part.toolName.trim().length > 0) {
          return part.toolName.trim();
        }
      }
    }
    return '';
  }

  private resolveCurrentPersonaActivity(): PersonaAvatarActivityKind {
    const activeToolName: string = this.activeRunningToolNameForPersona();
    const crossDeviceActive: boolean = this.handoffBusy || this.busyCrossDeviceCardId.length > 0;
    return resolvePersonaAvatarActivity({
      mood: this.topBarMood,
      sending: this.hasCurrentTurnActivity(),
      activeToolName,
      crossDeviceActive,
    });
  }

  private syncTopBarMood(): void {
    if (!this.pageAlive || !this.pageVisible || this.appBackgrounded) return;
    if (this.moodTimer !== -1) {
      clearTimeout(this.moodTimer);
      this.moodTimer = -1;
    }
    const owner: string = this.presentation.conversation?.id ?? '';
    const hasBlocked: boolean = this.presentation.errorMsg.trim().length > 0 || this.consecutiveErrorCount() >= 4 ||
      (this.cloudDialogue.isActiveMode() && owner.length > 0 && this.cloudDialogue.tasks.some((task): boolean =>
        (task.status === 'failed' || task.status === 'blocked') &&
        this.cloudDialogue.conversationIdForTask(task.workItemId, task.topicId) === owner));
    const awaiting: boolean = this.pendingApprovalCount() > 0;
    const running: boolean = this.hasCurrentTurnActivity();
    const res = this.moodStabilizer.update({
      running,
      awaitingApproval: awaiting,
      hasBlockedError: hasBlocked,
    }, Date.now());
    if (res.mood !== this.topBarMood) this.topBarMood = res.mood;
    this.observeQuietUnseenSignals();
    if (res.recheckAfterMs !== null) {
      this.moodTimer = setTimeout((): void => {
        this.moodTimer = -1;
        this.syncTopBarMood();
      }, Math.max(50, res.recheckAfterMs));
    }
  }

  private shouldPollMacTasks(): boolean {
    return this.pageAlive && this.pageVisible && !this.appBackgrounded && (this.bottomDockTab === 'tasks'
      || (this.stage.content === 'persona' && this.stage.personaTab === 'tasks'));
  }

  private syncMacTaskPolling(): void {
    if (!this.shouldPollMacTasks()) {
      if (this.macTaskPollTimer !== -1) {
        clearInterval(this.macTaskPollTimer);
        this.macTaskPollTimer = -1;
      }
      return;
    }
    if (this.macTaskPollTimer === -1) {
      this.macTaskPollTimer = setInterval((): void => { this.refreshMacTaskSessions(); }, 3500);
      this.refreshMacTaskSessions();
    }
  }

  private async refreshMacTaskSessions(): Promise<void> {
    if (!this.shouldPollMacTasks() || this.macTaskRefreshInFlight) return;
    const timer: number = this.macTaskPollTimer;
    this.macTaskRefreshInFlight = true;
    try {
      const dualCfg: DualSlotGatewayConfig = await loadDualSlotGateways(getChatKvStore());
      const conn: MacGatewayConnection | null = dualCfg.mac;
      if (timer !== this.macTaskPollTimer || !this.shouldPollMacTasks()) return;
      if (conn === null) {
        this.macTaskSessions = [];
        return;
      }
      const status = await MacGatewayClient.of(conn).status();
      if (timer === this.macTaskPollTimer && this.shouldPollMacTasks() && Array.isArray(status.sessions)) {
        this.macTaskSessions = status.sessions;
      }
    } catch {
      // Keep the last successful snapshot when the Mac is temporarily unreachable.
    } finally {
      this.macTaskRefreshInFlight = false;
    }
  }

  private selectBottomDockTab(tab: BottomDockTab): void {
    const mode = this.shellLayout().stageMode;
    if (mode !== 'sheet') {
      if (tab === 'chat') {
        if (this.stage.isOpen() || this.bottomDockTab !== 'chat') {
          this.closeStageSurface();
        }
        return;
      }
      if (this.stage.content === tab && this.bottomDockTab === tab) return;
      this.prepareWideStage();
      this.updateStage((): void => { this.stage.open(tab); }, tab);
      this.persistStagePinIfNeeded();
      return;
    }
    if (this.bottomDockTab === tab) return;
    // 任务 ⇄ 动态在已展开浮层内切换时，由 ChatComposerPane 与 AmberBottomModeBar 各自独立驱动方向性滑动动画
    if (this.bottomDockTab !== 'chat' && tab !== 'chat') {
      this.bottomDockTab = tab;
      return;
    }
    const reduced: boolean = AppStorage.get<boolean>('reduceMotion') === true;
    animateTo({ duration: reduced ? 140 : 240, curve: Curve.FastOutSlowIn }, (): void => {
      this.bottomDockTab = tab;
    });
  }

  private bindEpisodeLedger(convId: string): void {
    if (convId.length === 0 || convId === this.boundEpisodeConvId) return;
    this.boundEpisodeConvId = convId;
    if (this.unsubEpisodeLedger !== null) {
      this.unsubEpisodeLedger();
      this.unsubEpisodeLedger = null;
    }
    this.unsubEpisodeLedger = subscribeEpisodeLedger(convId, (): void => {
      if (this.pageAlive) this.refreshEpisodeUi();
    });
    loadEpisodeLedger(convId).then((): void => {
      if (this.pageAlive && (this.presentation.conversation?.id ?? '') === convId) {
        this.refreshEpisodeUi();
      }
    }).catch((): void => {});
  }

  private refreshEpisodeUi(): void {
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null) {
      this.episodeHeaderTitle = '';
      return;
    }
    const ledger: ChatEpisodeLedger = projectEpisodeLedger(getCachedEpisodeLedger(conv.id), conv.messageNodes);
    this.episodeHeaderTitle = activeEpisodeHeaderTitle(ledger, currentMessages(conv), this.presentation.title);
    this.timeline.syncDataSource();
  }

  private startNewTopicAction(): void {
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null) {
      this.newChat();
      return;
    }
    if (this.composer.sendPrechecking || this.presentation.sending ||
      getConversationTaskRunner().activeAndQueuedTasksForConversation(conv.id).length > 0) {
      promptAction.showToast({ message: '请等当前任务结束后再开启新话题', duration: 1600 });
      return;
    }
    const msgs: UIMessage[] = currentMessages(conv);
    startNewEpisode(conv.id, msgs, Date.now(), conv.messageNodes).then((res): void => {
      if (!this.pageAlive || this.presentation.conversation?.id !== conv.id) return;
      if (res.sealed === null) {
        promptAction.showToast({ message: '当前已是新话题起点', duration: 1500 });
        return;
      }
      this.refreshEpisodeUi();
      promptAction.showToast({ message: '✦ 已开启新话题分段', duration: 1600 });
      const sealedEp: ChatEpisodeRecord = res.sealed;
      if (sealedEp.turnCount >= 2) {
        this.refineSealedEpisodeAsync(conv, sealedEp, msgs);
      }
    }).catch((err: Error): void => {
      if (this.pageAlive) this.presentation.errorMsg = err.message;
    });
  }

  private refineSealedEpisodeAsync(conv: Conversation, ep: ChatEpisodeRecord, msgs: UIMessage[]): void {
    refineEpisodeSummaryInBackground(conv.id, ep, msgs, async (segment: UIMessage[]): Promise<RefinedEpisodeSummary | null> => {
      const choice = await resolveEffectiveChatChoice(conv.assistantId);
      if (choice === null) return null;
      const api: OpenAIChatApi = await prepareProviderApi(choice.provider, {});
      const preview: string = segment.slice(0, 8).map((m: UIMessage): string =>
        `${m.role === 'user' ? '用户' : '助手'}: ${toText(m).substring(0, 120)}`).join('\n');
      const promptMsg: UIMessage = makeUserMessage(
        `请为以下对话分段提炼极简标题（不超过16字）和单行摘要（不超过50字），严格输出 JSON {"title":"...","summary":"..."}：\n\n${preview}`,
      );
      const params = makeTextGenerationParams({ model: toChatModel(choice.model) });
      const chunk: MessageChunk = await api.generateText([promptMsg], params);
      let collected: string = '';
      for (const c of chunk.choices) {
        const piece: UIMessage | null = c.delta ?? c.message;
        if (piece !== null) collected += toText(piece);
      }
      const match = /\{[\s\S]*\}/.exec(collected);
      if (match === null) return null;
      const parsed = JSON.parse(match[0]) as Record<string, string>;
      if (typeof parsed['title'] === 'string' && typeof parsed['summary'] === 'string') {
        const res: RefinedEpisodeSummary = { title: parsed['title'], summary: parsed['summary'] };
        return res;
      }
      return null;
    });
  }

  private toolStepDisplayTitle(part: UIMessagePartTool): string {
    try {
      const inputObj = toolInputAsJson(part);
      const dt: string | null = toolInputDisplayTitle(inputObj);
      if (dt !== null && dt.length > 0) return dt;
      const st: string | null = toolStaticLabel(part.toolName, inputObj);
      if (st !== null && st.length > 0) return st;
    } catch (_e) {}
    return toolStaticLabel(part.toolName) ?? part.toolName;
  }

  @Builder
  TurnStepsSheet(): void {
    Column({ space: 10 }) {
      Row() {
        Text(this.turnStepsTitle.length > 0 ? this.turnStepsTitle : '本轮步骤明细')
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .fontColor(INK)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('关闭')
          .fontSize(14)
          .fontColor(this.accentColorStore)
          .onClick((): void => { this.turnStepsSheetOpen = false; })
      }
      .width('100%')
      .padding({ left: 20, right: 20, top: 18, bottom: 6 })

      if (this.turnStepsTools.length === 0 && this.turnStepsReasoning.length === 0) {
        Text('暂无可查看的步骤明细。')
          .fontSize(13)
          .fontColor(INK3)
          .padding({ left: 20, right: 20, top: 8 })
      } else {
        Scroll() {
          Column({ space: 8 }) {
            ForEach(this.turnStepsReasoning, (reasoning: string): void => {
              Text(reasoning).fontSize(13).fontColor(INK2).width('100%')
            }, (_text: string, index: number): string => `reasoning-${index}`)
            ForEach(this.turnStepsTools, (tool: UIMessagePartTool): void => {
              Row({ space: 10 }) {
                Column()
                  .width(7)
                  .height(7)
                  .borderRadius(999)
                  .backgroundColor(tool.approvalState.type === 'denied' ? ERROR : (tool.output.length > 0 ? SIGNAL : this.accentColorStore))
                Column({ space: 2 }) {
                  Text(this.toolStepDisplayTitle(tool))
                    .fontSize(13.5)
                    .fontColor(INK)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                  Text(tool.toolName)
                    .fontSize(11)
                    .fontFamily(FONT_MONO)
                    .fontColor(INK3)
                    .maxLines(1)
                }
                .layoutWeight(1)
                .alignItems(HorizontalAlign.Start)
                Text('查看 ›')
                  .fontSize(12)
                  .fontColor(this.accentColorStore)
              }
              .width('100%')
              .padding({ left: 14, right: 14, top: 10, bottom: 10 })
              .borderRadius(14)
              .backgroundColor(SURFACE2)
              .onClick((): void => {
                this.turnStepsSheetOpen = false;
                this.runDetails.openToolPreview(tool);
              })
            }, (t: UIMessagePartTool): string => t.toolCallId)
          }
          .padding({ left: 20, right: 20, bottom: 24 })
        }
        .layoutWeight(1)
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(BG)
  }

  private retryMinutes(card: VoiceCallCardModel): void {
    this.voiceCall.retryMinutes(card).catch((): void => {
      promptAction.showToast({ message: '纪要保存失败' });
    });
  }

  private openVoiceCallSheet(card: VoiceCallCardModel): void {
    this.selectedVoiceCallCard = card;
    this.voiceCallSheetOpen = true;
  }

  @Builder
  VoiceCallDetailSheet(): void {
    if (this.selectedVoiceCallCard !== null) {
      VoiceCallTranscriptSheet({
        card: this.selectedVoiceCallCard,
        onRetry: (card: VoiceCallCardModel): void => { this.retryMinutes(card); },
        agentDisplayName: this.activeAgentDisplayName(),
        onClose: (): void => {
          this.voiceCallSheetOpen = false;
          this.selectedVoiceCallCard = null;
        },
      })
    }
  }

  // SandboxActivitySheet(:1113+;web 预览路径 = webview 子系统未移植 P1)
  //   头部 :796-870 + 工具内容 :873-899 + 代码块 :1070-1110
  private currentSmartUiMessages(): UIMessage[] {
    // Timeline resolves selected branches, regeneration and the active streaming tail.
    const messages: UIMessage[] = this.timeline.rows.map((row: MsgRow): UIMessage =>
      row.nodeId === this.presentation.regenNodeId && this.presentation.regenTail !== null ? this.presentation.regenTail : row.message);
    return [...messages, ...this.presentation.streamingTail];
  }

  private smartUiSourceContext(): ChatSmartUiSourceContext {
    return { conversationId: this.presentation.conversation?.id ?? '', messages: this.currentSmartUiMessages() };
  }

  private async handleApproveCloudSmartCard(card: CloudDialogueCardModel): Promise<void> {
    if (this.busyCloudCardKey.length > 0) return;
    const cardKey: string = `${card.conversationId}:${card.cardId}`;
    this.busyCloudCardKey = cardKey;
    this.busyCloudCardAction = 'approve';
    try {
      // D6 拍板：前台解锁 + 生物识别通过时允许远程批准 L2/L3，仅服务端明确 403 锁定时才拦截
      if (card.remoteBlockedBy403 === true) {
        await this.cloudDialogue.markSmartCardLocalOnlyBy403(card);
        return;
      }
      if (card.sessionKey.length > 0 && card.toolCallId.length > 0) {
        const source = this.cloudDialogue.approvalPairingFor(card);
        if (source === null) return;
        const verified: boolean = await authenticateForMacDecision(`批准执行 ${card.targetSummary || card.title}`);
        if (!verified) {
          this.presentation.errorMsg = FOREGROUND_BIOMETRIC_WAITING_FEEDBACK;
          return;
        }
        const trustContext: MacDecisionTrustContext = {
          surface: 'app',
          trustedForeground: true,
          biometricVerified: true,
          gatewayIdMatches: true,
        };
        await this.cloudDialogue.approveSmartCard(card, trustContext, async (): Promise<boolean> => {
          const latestDual: DualSlotGatewayConfig = await loadDualSlotGateways(getChatKvStore());
          const latestSlotConn: MacGatewayConnection | null = source.slot === 'mac' ? latestDual.mac : latestDual.cloud;
          return this.pageVisible && this.presentation.conversation?.id === card.conversationId
            && sameApprovalPairing(this.cloudDialogue.approvalPairingFor(card), source)
            && sameApprovalPairing(latestSlotConn, source)
            && await isMacDecisionUnlockedForeground();
        });
        return;
      }
      await this.cloudDialogue.approveSmartCard(card);
    } finally {
      if (this.pageAlive && this.busyCloudCardKey === cardKey) {
        this.busyCloudCardKey = '';
        this.busyCloudCardAction = '';
      }
    }
  }

  private async handleRejectCloudSmartCard(card: CloudDialogueCardModel): Promise<void> {
    if (this.busyCloudCardKey.length > 0) return;
    const cardKey: string = `${card.conversationId}:${card.cardId}`;
    this.busyCloudCardKey = cardKey;
    this.busyCloudCardAction = 'reject';
    try {
      await this.cloudDialogue.rejectSmartCard(card);
    } finally {
      if (this.pageAlive && this.busyCloudCardKey === cardKey) {
        this.busyCloudCardKey = '';
        this.busyCloudCardAction = '';
      }
    }
  }

  private handleToggleMessageReaction(row: MsgRow, emoji: string | null): void {
    const resolved: MsgRow = resolveChatTimelineRow(this.timeline.rows, this.presentation.streamingTail, row);
    this.cloudDialogue.setMessageReaction(resolved.message, emoji).then((outcome): void => {
      if (!this.pageAlive) return;
      if (outcome.notice !== undefined && outcome.notice.length > 0) {
        promptAction.showToast({ message: outcome.notice, duration: 2200 });
      } else if (outcome.conflict === true) {
        promptAction.showToast({ message: '已同步另一端最新表情状态', duration: 1600 });
      }
    }).catch((e: Error): void => {
      if (this.pageAlive) this.presentation.errorMsg = e.message;
    });
  }

  private handleLocateReplyTarget(reply: MessageReplyTo): boolean {
    const rowMessages: UIMessage[] = this.timeline.rows.map((r: MsgRow): UIMessage => r.message);
    const idx: number = findLoadedMessageIndexByReplyTo(rowMessages, reply, this.presentation.conversation?.id ?? '');
    if (idx < 0 || idx >= this.timeline.rows.length) return false;
    const targetRow: MsgRow = this.timeline.rows[idx];
    this.timeline.followMode = 'paused';
    this.timeline.applyInitialScroll(idx);
    this.highlightedMessageId = targetRow.message.id;
    if (this.highlightTimer >= 0) {
      clearTimeout(this.highlightTimer);
    }
    this.highlightTimer = setTimeout((): void => {
      this.highlightTimer = -1;
      if (this.pageAlive) this.highlightedMessageId = '';
    }, 1800);
    return true;
  }

  private onSmartUiDraft(nodeId: string, sourceKey: string): void {
    const draft: string | null = this.smartUi.draft(nodeId, sourceKey, this.smartUiSourceContext());
    if (draft === null) return;
    this.composer.setInputText(appendSmartUiDraft(this.composer.inputText, draft));
    promptAction.showToast({ message: '已填入输入框，确认后发送', duration: 1800 });
  }

  private findGenUiReceiptFor(sourceMessageId: string, surfaceId: string, revision: number): GenUiEventReceipt | null {
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null) return null;
    const matched: GenUiEventReceipt[] = findMatchingGenUiReceipts(
      currentMessages(conv), sourceMessageId, surfaceId, revision,
    );
    return matched.length > 0 ? matched[matched.length - 1] : null;
  }

  private async handleSubmitGenUiEvent(payload: GenUiSubmissionPayload): Promise<boolean> {
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null) return false;
    const convId: string = conv.id;
    const branchMessages: UIMessage[] = currentMessages(conv);
    if (!canSubmitGenUiReceipt(branchMessages, payload.receipt)) return false;
    const meta: JsonObject = {};
    meta[GENUI_EVENT_METADATA_KEY] = payload.receiptJson;
    const parts: UIMessagePart[] = [{ type: 'text', text: payload.summaryText, metadata: meta }];
    const service = getConversationRunService();
    try {
      await service.enqueue(convId, parts, true, 'FOLLOWUP');
      return true;
    } catch (_err) {
      return false;
    }
  }

  private async handleSubmitGenUiLiveMessage(text: string): Promise<boolean> {
    const trimmed: string = text.trim();
    const conv: Conversation | null = this.presentation.conversation;
    if (conv === null || trimmed.length === 0) return false;
    const parts: UIMessagePart[] = [{ type: 'text', text: trimmed, metadata: null }];
    const service = getConversationRunService();
    try {
      const snap = service.snapshot(conv.id);
      if (snap !== null && snap.sending) {
        await service.enqueue(conv.id, parts, true, 'FOLLOWUP');
      } else {
        service.send(conv.id, parts);
      }
      return true;
    } catch (_err) {
      return false;
    }
  }

  private specialistBotsSnapshot(): SpecialistBot[] {
    if (this.specialistBotsEpoch < 0) return [];
    return getSpecialistBotStore().list();
  }

  private activeSpecialistBot(): SpecialistBot | null {
    if (this.specialistBotsEpoch < 0) return null;
    const convId: string = this.presentation.conversation?.id ?? '';
    if (convId.length === 0) return null;
    return getSpecialistBotStore().findByConversationId(convId);
  }

  private activeAgentDisplayName(): string {
    const bot: SpecialistBot | null = this.activeSpecialistBot();
    return bot !== null ? bot.name : this.agentSoulDisplayName;
  }

  private activeSpecialistBotEmoji(): string {
    const bot: SpecialistBot | null = this.activeSpecialistBot();
    return bot !== null ? bot.avatarEmoji : '';
  }

  private botSlotCount(): number {
    return 1 + this.specialistBotsSnapshot().length;
  }

  private activeBotSlotIndex(): number {
    const bot: SpecialistBot | null = this.activeSpecialistBot();
    if (bot === null) return 0;
    const bots: SpecialistBot[] = this.specialistBotsSnapshot();
    const idx: number = bots.findIndex((b: SpecialistBot): boolean => b.id === bot.id);
    return idx >= 0 ? idx + 1 : 0;
  }

  private hasUnreadOtherBots(): boolean {
    if (this.specialistBotsEpoch < 0) return false;
    return getSpecialistBotStore().hasUnreadExcluding(this.presentation.conversation?.id ?? null);
  }

  private gatewaySummaryLabel(): string {
    if (this.cloudDialogue.uiTick < 0) return '';
    if (this.cloudDialogue.paired) {
      const name: string = this.cloudDialogue.gatewayName.trim();
      return name.length > 0 ? `已连接 ${name}` : '已连接其他设备';
    }
    return '未连接';
  }

  private openPrimaryMainConversation(): void {
    const mainId: string = this.mainConversationIdStore.trim().length > 0
      ? this.mainConversationIdStore.trim()
      : getMainConversationIdSync();
    const curId: string = this.presentation.conversation?.id ?? '';
    if (mainId.length > 0 && mainId === curId) return;
    if (mainId.length > 0) {
      this.openBotTargetConversation(mainId);
    } else {
      router.replaceUrl({ url: 'pages/ChatPage' });
    }
  }

  private openSpecialistBotConversation(bot: SpecialistBot): void {
    const curId: string = this.presentation.conversation?.id ?? '';
    if (curId === bot.conversationId) return;
    this.openBotTargetConversation(bot.conversationId);
  }

  private openBotTargetConversation(conversationId: string): void {
    const mainId: string = getMainConversationIdSync();
    if (conversationId !== mainId && this.presentation.conversation?.id === mainId) {
      this.suspendedMainFollowupId = this.cloudDialogue.isActiveMode()
        ? (this.cloudDialogue.followupTargetTask()?.workItemId ?? '') : '';
    }
    ensureBotTargetConversation(conversationId, getChatRepository(), getChatAssistants)
      .then((): void => {
        if (!this.pageAlive) return;
        router.replaceUrl({
          url: 'pages/ChatPage', params: { conversationId, mainFollowupId: this.suspendedMainFollowupId },
        });
      })
      .catch((err: Error): void => {
        if (this.pageAlive) this.presentation.errorMsg = err.message;
      });
  }

  private switchToBotSlot(delta: number): void {
    const bots: SpecialistBot[] = this.specialistBotsSnapshot();
    const total: number = 1 + bots.length;
    if (total <= 1) return;
    const currentIdx: number = this.activeBotSlotIndex();
    const nextIdx: number = ((currentIdx + delta) % total + total) % total;
    if (nextIdx === currentIdx) return;
    if (nextIdx === 0) {
      this.openPrimaryMainConversation();
      return;
    }
    const targetBot: SpecialistBot | undefined = bots[nextIdx - 1];
    if (targetBot !== undefined) {
      this.openSpecialistBotConversation(targetBot);
    }
  }

  private openBotEditor(bot: SpecialistBot | null): void {
    this.editingSpecialistBot = bot;
    this.botEditorOpen = true;
  }

  private async saveSpecialistBotDraft(draft: SpecialistBotDraft): Promise<void> {
    const store = getSpecialistBotStore();
    if (draft.id.length > 0) {
      await store.update(draft.id, {
        name: draft.name,
        avatarEmoji: draft.avatarEmoji,
        tagline: draft.tagline,
        instructions: draft.instructions,
      });
      promptAction.showToast({ message: `已保存「${draft.name}」`, duration: 1500 });
      return;
    }
    const created: SpecialistBot = await store.create({
      name: draft.name,
      avatarEmoji: draft.avatarEmoji,
      tagline: draft.tagline,
      instructions: draft.instructions,
    });
    if (this.pageAlive) {
      this.openSpecialistBotConversation(created);
    }
  }

  private async deleteSpecialistBot(bot: SpecialistBot): Promise<void> {
    await getSpecialistBotStore().delete(bot.id);
    if (this.pageAlive && this.presentation.conversation?.id === bot.conversationId) {
      this.openPrimaryMainConversation();
    }
    promptAction.showToast({ message: `已删除「${bot.name}」`, duration: 1500 });
  }

  @Builder
  BotEditorSheet(): void {
    SpecialistBotEditorSheet({
      editingBot: this.editingSpecialistBot,
      onClose: (): void => {
        this.botEditorOpen = false;
        this.editingSpecialistBot = null;
      },
      onSave: (draft: SpecialistBotDraft): Promise<void> => this.saveSpecialistBotDraft(draft),
      onDelete: (bot: SpecialistBot): Promise<void> => this.deleteSpecialistBot(bot),
    })
  }

  @Builder
  EmbodimentSheet(): void {
    AgentEmbodimentSheet({
      onClose: (): void => { this.embodimentSheetOpen = false; },
      onPickStarter: (prompt: string): void => {
        this.selectBottomDockTab('chat');
        this.composer.setInputText(prompt);
      },
      onOpenMemoryRecords: (): void => { router.pushUrl({ url: 'pages/MemoryRecordsPage' }); },
      onOpenMemoryTopics: (): void => { router.pushUrl({ url: 'pages/MemoryTopicsPage' }); },
    })
  }

  @Builder
  chatSheetHosts(): void {
    // bindSheet 按宿主节点注册；每张 sheet 保持独立且稳定的宿主。
    ChatMessageActionsView({ session: this.messageActions })

    ChatArtifactPanels({
      session: this.artifacts,
      useStageHost: this.shellLayout().stageMode !== 'sheet',
      onDraft: (text: string): void => { this.composer.setInputText(text); },
      onRunMiniApp: (appId: string): void => { router.pushUrl({ url: 'pages/MiniAppRunnerPage', params: { appId: appId } }); },
    })

    ChatCompactSummaryHost({ session: this.modelContext })

    Column() {}
      .width(0).height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet(this.shellLayout().stageMode === 'sheet' && this.turnStepsSheetOpen, this.TurnStepsSheet(), {
        height: SheetSize.MEDIUM,
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onWillDismiss: (action: DismissSheetAction): void => {
          if (this.shellLayout().stageMode === 'sheet') this.turnStepsSheetOpen = false;
          action.dismiss();
        },
      })

    Column() {}
      .width(0).height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet(this.embodimentSheetOpen, this.EmbodimentSheet(), {
        height: SheetSize.LARGE,
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onDisappear: (): void => { this.embodimentSheetOpen = false; },
      })

    Column() {}
      .width(0).height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet(this.botEditorOpen, this.BotEditorSheet(), {
        height: SheetSize.LARGE,
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onDisappear: (): void => {
          this.botEditorOpen = false;
          this.editingSpecialistBot = null;
        },
      })

    Column() {}
      .width(0).height(0)
      .hitTestBehavior(HitTestMode.None)
      .bindSheet(this.voiceCallSheetOpen, this.VoiceCallDetailSheet(), {
        height: SheetSize.LARGE,
        showClose: false,
        dragBar: true,
        backgroundColor: BG,
        onDisappear: (): void => {
          this.voiceCallSheetOpen = false;
          this.selectedVoiceCallCard = null;
        },
      })

  }

  @Builder
  sandboxContent(): void {
    ChatSandboxStrip({
      session: this.runDetails,
      onOpenSandbox: (): void => { this.openSandboxSurface(); },
    })
  }
  @Builder
  runtimeContent(): void { ChatRunActivityStrip({ session: this.runDetails }) }

  // §1.3 选择接力目标设备底部浮层（bindSheet + 自定义圆形关闭钮）
  @Builder
  private HandoffTargetSheetBuilder(): void {
    Column() {
      ForEach([this.themeEpoch], (_e: number): void => {
        Column({ space: 14 }) {
          Row() {
            Text('选择接力目标设备')
              .fontSize(17).fontFamily(FONT_SANS_SEMIBOLD).fontColor(INK).layoutWeight(1)
            Row() {
              Icon({ name: 'close', iconSize: 14, color: INK2 })
            }
            .width(34).height(34).borderRadius(17)
            .backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
            .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
            .accessibilityText('关闭')
            .onClick((): void => { this.handoffSheetOpen = false; })
          }
          .width('100%').padding({ left: 20, right: 16, top: 10 })
          .alignItems(VerticalAlign.Center)

          Column({ space: 8 }) {
            ForEach(this.handoffTargetDevices, (dev: DeviceCapabilitiesSnapshot): void => {
              Row({ space: 12 }) {
                Row() {
                  Icon({
                    name: dev.platform === 'macos' ? 'ph_laptop' : 'ph_cpu',
                    iconSize: 18,
                    color: this.accentColorStore,
                  })
                }
                .width(36).height(36).borderRadius(10)
                .backgroundColor(accentSoftBg(this.accentColorStore))
                .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)

                Column({ space: 2 }) {
                  Text(dev.deviceName)
                    .fontSize(15).fontFamily(FONT_SANS_MEDIUM).fontColor(INK)
                    .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  Text(`${humanPlatformLabel(dev.platform)} · 在线`)
                    .fontSize(12).fontFamily(FONT_SANS).fontColor(INK3)
                }
                .layoutWeight(1).alignItems(HorizontalAlign.Start)

                Row() {
                  if (this.handoffSelectedDeviceId === dev.deviceId) {
                    Column().width(10).height(10).borderRadius(5).backgroundColor(this.accentColorStore)
                  }
                }
                .width(20).height(20).borderRadius(10)
                .border({
                  width: this.handoffSelectedDeviceId === dev.deviceId ? 1.5 : 1,
                  color: this.handoffSelectedDeviceId === dev.deviceId ? this.accentColorStore : LINE2,
                })
                .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
              }
              .width('100%').padding({ left: 14, right: 14, top: 12, bottom: 12 })
              .borderRadius(16).backgroundColor(SURFACE)
              .border({
                width: this.handoffSelectedDeviceId === dev.deviceId ? 1.25 : 0.75,
                color: this.handoffSelectedDeviceId === dev.deviceId ? this.accentColorStore : LINE,
              })
              .alignItems(VerticalAlign.Center)
              .onClick((): void => { this.handoffSelectedDeviceId = dev.deviceId; })
            }, (dev: DeviceCapabilitiesSnapshot): string => `ho-target-${dev.deviceId}`)
          }
          .width('100%').padding({ left: 16, right: 16 })

          Row({ space: 10 }) {
            Text('任意已配对设备')
              .fontSize(13.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
              .padding({ left: 14, right: 14, top: 10, bottom: 10 })
              .borderRadius(999).backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
              .onClick((): void => { this.executeHandoffToDevice(undefined, undefined); })
            Blank()
            Text(this.handoffBusy ? '接力中…' : '发出接力')
              .enabled(this.handoffSelectedDeviceId.length > 0 && !this.handoffBusy)
              .fontSize(14).fontFamily(FONT_SANS_SEMIBOLD).fontColor(ACCENT_INK)
              .padding({ left: 20, right: 20, top: 10, bottom: 10 })
              .borderRadius(999).backgroundColor(this.accentColorStore)
              .onClick((): void => {
                const picked: DeviceCapabilitiesSnapshot | undefined = this.handoffTargetDevices.find(
                  (d: DeviceCapabilitiesSnapshot): boolean => d.deviceId === this.handoffSelectedDeviceId,
                );
                if (picked !== undefined) this.executeHandoffToDevice(picked.deviceId, picked.deviceName);
              })
          }
          .width('100%').padding({ left: 16, right: 16, bottom: 28 })
          .alignItems(VerticalAlign.Center)
        }
        .width('100%').backgroundColor(BG)
      }, (e: number): string => `ho-sheet-theme-${e}`)
    }
    .width('100%').backgroundColor(BG)
  }

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      Stack({ alignContent: Alignment.TopStart }) {
        // 主题纪元重挂载(勿拆):epoch 变化 → 整页子树销毁重建,全量重读令牌
        ForEach([this.themeEpoch], (_e: number): void => {
          Column().width('100%').height('100%').backgroundColor(BG).hitTestBehavior(HitTestMode.None)
          this.chatSheetHosts()
          ChatRunDetailsView({
            session: this.runDetails,
            useStageHost: this.shellLayout().stageMode !== 'sheet',
          })

          // ── 主对话列 Stack：宽屏固定 readingWidth，开合右侧并排舞台仅靠 translateX 零重排平移 ──
          Stack({ alignContent: Alignment.Top }) {
            Column() {
              ChatTimelineView({
                timeline: this.timeline, presentation: this.presentation, smartUi: this.smartUi,
                activeArtifactInteraction: this.activeArtifactInteraction,
                favoriteNodeIds: this.messageActions.favoriteNodeIds, contextCompacts: this.modelContext.contextCompacts,
                topSpacerHeight: headerTopSpacerHeight(this.statusBarHeight, this.shellLayout().compactHeader),
                bottomSpacerHeight: this.composerHeight,
                onMessageCommand: (command: string, row: MsgRow, index: number): void => {
                  if (command === 'switch') this.presentation.switchBranch(row.nodeId, index);
                  else if (command === 'regenerate') this.presentation.regenerate(row.nodeId);
                  else if (command === 'edit') this.composer.startEditMessage(row);
                  else if (command === 'actions') this.messageActions.openActionsSheet(row);
                  else if (command === 'fork') this.messageActions.forkAt(row);
                  else if (command === 'copy') this.messageActions.openCopySheet(row.nodeId === this.presentation.regenNodeId && this.presentation.regenTail !== null ? this.presentation.regenTail : row.message);
                  else if (command === 'favorite') this.messageActions.toggleFavorite(row);
                },
                onApprove: (id: string, locator?: ToolApprovalPartLocator): void => { this.runDetails.handleToolApproval(id, true, '', locator); },
                onDeny: (id: string, locator?: ToolApprovalPartLocator): void => { this.runDetails.openDenyDialog(id, locator); },
                onResolveToolOutcome: (id: string, toolName: string, resolution: ToolOutcomeResolution, locator?: ToolApprovalPartLocator): void => {
                  const convId: string = this.presentation.conversation?.id ?? '';
                  if (convId.length === 0) return;
                  getConversationRunService().mutateStoredConversation(convId, (latest: Conversation): Conversation =>
                    applyToolOutcomeResolutionToConversation(latest, id, resolution, locator),
                  ).catch((): void => {});
                  if (resolution === 'recheck_requested') {
                    this.composer.setInputText(`请先只读核查刚才中断的工具（${toolName}）当前实际状态，再决定下一步，不要直接重复执行写操作。`);
                    promptAction.showToast({ message: '已填入只读核查提示，可直接发送确认状态', duration: 1800 });
                  }
                },
                onAnswer: (id: string, answer: string, locator?: ToolApprovalPartLocator): void => { this.runDetails.handleToolAnswer(id, answer, locator); },
                onToolPreview: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator): void => { this.openToolPreviewSurface(part, locator); },
                subjectHash: (part: UIMessagePartTool, locator?: ToolApprovalPartLocator): string => this.runDetails.jevSubjectHash(part, locator),
                onRunDetails: (kind: string, id: string, tools: UIMessagePartTool[]): void => {
                  if (kind === 'council') this.openCouncilSurface(id, tools); else this.openSubAgentSurface(id, tools);
                },
                onDocument: (part: UIMessagePartDocument): void => { this.openDocumentPreviewSurface(part); },
                onDraft: (text: string): void => { this.composer.setInputText(text); },
                onModifyImage: (url: string): void => { this.composer.modifyGeneratedImage(url); },
                onSmartUiDraft: (nodeId: string, key: string): void => { this.onSmartUiDraft(nodeId, key); },
                onSubmitGenUiEvent: (payload: GenUiSubmissionPayload): Promise<boolean> =>
                  this.handleSubmitGenUiEvent(payload),
                onSubmitGenUiLiveMessage: (text: string): Promise<boolean> =>
                  this.handleSubmitGenUiLiveMessage(text),
                genUiReceiptFor: (sourceMessageId: string, surfaceId: string, revision: number): GenUiEventReceipt | null =>
                  this.findGenUiReceiptFor(sourceMessageId, surfaceId, revision),
                onShowCompact: (messageId: string): void => { this.modelContext.showCompactSummary(messageId); },
                onSendSuggestion: (text: string): void => { this.composer.sendSuggestion(text); },
                onNavigate: (kind: string, id: string): void => { router.pushUrl({ url: kind === 'miniApp' ? 'pages/MiniAppRunnerPage' : 'pages/MiniAppListPage', params: { appId: id } }); },
                onOpenTurnDetails: (headline: string, tools: UIMessagePartTool[], reasoning: string[]): void => {
                  this.openTurnStepsSurface(headline, tools, reasoning);
                },
                busyCloudCardKey: this.busyCloudCardKey,
                busyCloudCardAction: this.busyCloudCardAction,
                onApproveCloudCard: (card: CloudDialogueCardModel): void => {
                  this.handleApproveCloudSmartCard(card).catch((): void => {});
                },
                onRejectCloudCard: (card: CloudDialogueCardModel): void => {
                  this.handleRejectCloudSmartCard(card).catch((): void => {});
                },
                onReviseCloudCard: (card: CloudDialogueCardModel): void => {
                  this.cloudDialogue.requestSmartCardRevision(card);
                },
                onOpenTaskCenter: (): void => {
                  this.selectBottomDockTab('tasks');
                },
                highlightedMessageId: this.highlightedMessageId,
                animatedReactionMessageIds: this.cloudDialogue.animatedReactionMessageIds,
                cloudDialogue: this.cloudDialogue,
                agentDisplayName: this.activeAgentDisplayName(),
                specialistBotEmoji: this.activeSpecialistBotEmoji(),
                onLocateReplyTarget: (reply: MessageReplyTo): boolean => this.handleLocateReplyTarget(reply),
                onToggleUserReaction: (row: MsgRow, emoji: string | null): void => { this.handleToggleMessageReaction(row, emoji); },
                onReactionAnimationConsumed: (messageId: string): void => { this.cloudDialogue.clearAnimatedReaction(messageId); },
                onRetryMinutes: (card: VoiceCallCardModel): void => { this.retryMinutes(card); },
                onOpenVoiceCall: (card: VoiceCallCardModel): void => { this.openVoiceCallSheet(card); },
                busyCrossDeviceCardId: this.busyCrossDeviceCardId,
                onCrossDeviceCardAction: (action: CrossDeviceCardAction): void => {
                  this.handleCrossDeviceCardAction(action).catch((): void => {});
                },
                onVisibleRangeChanged: (start: number, end: number): void => {
                  this.updateOffscreenArtifactState(start, end);
                },
              })
            }
            .width('100%')
            .height('100%')
            .opacity(this.timelineReflowOpacity)

            // 空状态 hero：居中于消息舞台上，顶栏已展示形象徽章，此处不再重复渲染第二枚头像
            if (this.presentation.conversationArrivedTick >= 0 && this.presentation.conversationLoaded && this.presentation.conversation !== null
              && !this.timeline.hasRows && !this.presentation.sending) {
              Column() {
                Row() {
                  if (this.activeSpecialistBot() !== null) {
                    Text(this.activeSpecialistBot()!.name)
                      .fontSize(26).fontWeight(FontWeight.Bold).fontColor(INK)
                      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  } else if (this.agentSoulIsDefault || this.agentSoulDisplayName === 'Amber') {
                    DotText({ text: 'AMBER', dotScale: 3.4, color: INK, glow: true })
                  } else {
                    Text(this.agentSoulDisplayName)
                      .fontSize(28).fontWeight(FontWeight.Bold).fontColor(INK)
                      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                  Text('')
                    .width(11).height(28).backgroundColor(this.accentColorStore).borderRadius(2)
                    .margin({ left: 4 })
                    .opacity(this.cursorOn ? 1 : 0)
                }
                .constraintSize({ minHeight: 44 })
                .alignItems(VerticalAlign.Center)
                .accessibilityText(this.activeSpecialistBot() !== null ? '编辑专职 Bot' : '形象人设')
                .onClick((): void => {
                  this.openPersonaSurface();
                })

                Text(this.activeSpecialistBot() !== null
                  ? (this.activeSpecialistBot()!.tagline.trim().length > 0 ? this.activeSpecialistBot()!.tagline : '专职小 Bot 已就绪，直接交代任务即可')
                  : (this.agentSoulTagline.trim().length > 0 ? this.agentSoulTagline : GREETINGS[this.greetIdx]))
                  .fontSize(15).fontColor(INK3)
                  .margin({ top: 10 })
                  .opacity(this.activeSpecialistBot() !== null || this.agentSoulTagline.trim().length > 0 ? 1 : this.greetOpacity)
              }
              .alignItems(HorizontalAlign.Center)
              .width('100%')
              .position({ top: '34%' })
            }

            // 底部悬浮胶囊输入栏 + 原位双态底栏（宽屏跟随对话列宽且永不隐藏输入框）
            Column() {
              // §3.4 D4：纯 Mac 存量用户对话页「升级到 Amber 云端」迁移提示
              if (this.cloudDialogue.macPaired && !this.cloudDialogue.cloudPaired && !this.macUpgradeBannerDismissed) {
                Row({ space: 8 }) {
                  Icon({ name: 'ph_globe', iconSize: 14, color: this.accentColorStore })
                  Text('升级到 Amber 云端，开启跨设备实时协同')
                    .fontSize(12.5).fontFamily(FONT_SANS_MEDIUM).fontColor(INK2)
                    .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  Text('去升级')
                    .fontSize(12).fontFamily(FONT_SANS_MEDIUM).fontColor(ACCENT_INK)
                    .padding({ left: 11, right: 11, top: 5, bottom: 5 })
                    .borderRadius(999).backgroundColor(this.accentColorStore)
                    .onClick((): void => { router.pushUrl({ url: 'pages/SettingMacGatewayPage' }); })
                  Row() {
                    Icon({ name: 'close', iconSize: 12, color: INK3 })
                  }
                  .width(24).height(24).borderRadius(12)
                  .justifyContent(FlexAlign.Center).alignItems(VerticalAlign.Center)
                  .onClick((): void => { this.macUpgradeBannerDismissed = true; })
                }
                .width('100%')
                .padding({ left: 14, right: 10, top: 7, bottom: 7 })
                .margin({ left: 14, right: 14, bottom: 6 })
                .borderRadius(14).backgroundColor(SURFACE).border({ width: 0.75, color: LINE })
                .alignItems(VerticalAlign.Center)
              }

              ChatComposerPane({
                composer: this.composer, presentation: this.presentation, cloudDialogue: this.cloudDialogue,
                modelContext: this.modelContext, voiceCall: this.voiceCall,
                navBarHeight: this.navBarHeight,
                stageMode: this.shellLayout().stageMode,
                horizontalPadding: composerHorizontalPadding(this.shellLayout().tier),
                keyboardVisible: this.timeline.imeKeyboardHeightVp > 0,
                storageDegraded: this.storageDegraded,
                manualCompacting: this.modelContext.manualCompacting, retryStatus: this.runDetails.retryStatus,
                activeTab: this.bottomDockTab,
                taskInbox: this.taskInboxProjectionSnapshot(),
                unreadNotesCount: this.unreadNotesBadgeCount(),
                pendingApprovalCount: this.pendingApprovalCount(),
                consecutiveErrorCount: this.consecutiveErrorCount(),
                hasUnrecoveredError: this.consecutiveErrorCount() >= 4,
                onCompact: (): void => { this.modelContext.compactCurrentConversation(); },
                onRetryStorage: (): void => { getChatRepository().list().catch((error: Error): void => { this.presentation.errorMsg = error.message; }); },
                onSelectTab: (tab: BottomDockTab): void => { this.selectBottomDockTab(tab); },
                onOpenGatewaySettings: (): void => { router.pushUrl({ url: 'pages/SettingMacGatewayPage' }); },
                onOpenVoiceSettings: (): void => { router.pushUrl({ url: 'pages/SettingVoicePage' }); },
                onOpenTasksSettings: (): void => { router.pushUrl({ url: 'pages/SettingCronTasksPage' }); },
                onOpenConversation: (id: string): void => {
                  if (id.length > 0 && id !== (this.presentation.conversation?.id ?? '')) {
                    router.replaceUrl({ url: 'pages/ChatPage', params: { conversationId: id } });
                  }
                },
                onDelegateSuggestion: (item: PersonalTodoItem): void => {
                  this.delegateTodoSuggestionToMain(item);
                },
                onContinueNoteInChat: (entry: NotesWallEntry): void => {
                  this.continueNoteInChat(entry);
                },
                sandboxContent: (): void => { this.sandboxContent(); },
                runtimeContent: (): void => { this.runtimeContent(); },
              })
            }
            .width('100%')
            .position({ left: 0, bottom: 0 })
            .onAreaChange((_old: Area, area: Area): void => {
              const h: number = Number(area.height);
              if (Number.isFinite(h) && h > 0) {
                const grew: boolean = h > this.composerHeight + 4;
                this.composerHeight = h;
                if (grew && !this.timeline.userTouchActive && this.timeline.atBottomApprox) {
                  setTimeout((): void => {
                    if (this.pageAlive && !this.timeline.userTouchActive && this.timeline.atBottomApprox) {
                      this.timeline.scrollToBottom();
                    }
                  }, 40);
                }
              }
            })

            // ContextUsagePanel：锚定在底栏上下文胶囊正上方，绝不遮挡顶部状态栏与头像
            ChatContextMeterOverlay({ session: this.modelContext, bottomInset: this.composerHeight + 8 })
          }
          .width(this.shellLayout().tier === 'compact' ? '100%' : this.shellLayout().readingWidth)
          .height('100%')
          .translate({ x: conversationOffsetX(this.shellLayout(), this.isInlineStageOpen()) })
          .animation({ duration: this.reduceMotion ? 140 : 280, curve: Curve.FastOutSlowIn })

          // 底层窄渐进模糊带（随 compactHeader 自适应高度，不覆盖悬垂胶囊下方正文）
          ChatProgressiveEdgeBlur({
            top: true,
            bandHeight: headerEdgeBlurHeight(this.statusBarHeight, this.shellLayout().compactHeader),
            active: true,
          })

          // 上层 overlay 居中悬垂岛 + 左侧工作台圆钮 + 右上角 40vp 统一液态玻璃动态位（空闲 0vp 留空）
          ChatTopBarOverlay({
            compactHeader: this.shellLayout().compactHeader,
            pageVisible: this.pageVisible,
            viewportWidth: this.windowWidthVp,
            readingWidth: this.shellLayout().tier === 'compact' ? 0 : this.shellLayout().readingWidth,
            conversationOffsetX: conversationOffsetX(this.shellLayout(), this.isInlineStageOpen()),
            stageInlineOpen: this.isInlineStageOpen(),
            stageWidth: this.shellLayout().stageWidth,
            cloudPaired: this.cloudDialogue.cloudPaired,
            title: this.presentation.title,
            episodeTitle: this.episodeHeaderTitle,
            editingTitle: this.presentation.editingTitle,
            titleInput: this.presentation.titleInput,
            sending: this.hasCurrentTurnActivity(),
            mood: this.topBarMood,
            personaActivity: this.resolveCurrentPersonaActivity(),
            sheetOpen: this.hasOverlaySheetOpen(),
            recapLoading: this.presentation.recapState.loading,
            activityLabel: this.cloudDialogue.isActiveMode() ? this.cloudDialogue.activeProgressText : '',
            agentSoulDisplayName: this.agentSoulDisplayName,
            agentSoulIsDefault: this.agentSoulIsDefault,
            hasUnreadOtherBots: this.hasUnreadOtherBots(),
            activeSpecialistBot: this.activeSpecialistBot(),
            botSlotCount: this.botSlotCount(),
            activeBotSlotIndex: this.activeBotSlotIndex(),
            dynamicSlot: this.resolveCurrentTopBarDynamicSlot(),
            handoffPreview: this.continuityEventTick >= 0 ? getCrossDeviceContinuityRuntime().currentHandoffPreviewSignal() : null,
            whisperSignal: this.continuityEventTick >= 0 ? getCrossDeviceContinuityRuntime().currentWhisperSignal() : null,
            onOpenDrawer: (): void => { this.openConversationDrawer(); },
            onOpenPersona: (): void => { this.openPersonaSurface(); },
            onSwipeBot: (delta: number): void => { this.switchToBotSlot(delta); },
            onOpenRecap: (): void => {
              if (!this.presentation.editingTitle) this.openRecapSurface();
            },
            onScrollToActiveTail: (): void => { this.scrollToActiveTail(); },
            onStopGeneration: (): void => { this.presentation.requestStop(); },
            onTitleInputChange: (v: string): void => { this.presentation.titleInput = v; },
            onSaveTitle: (): void => { this.presentation.saveTitle(); },
            onCancelEditTitle: (): void => { this.presentation.editingTitle = false; },
            onOpenArtifactShelf: (): void => { this.openArtifactShelfSurface(); },
            onNewTopic: (): void => { this.startNewTopicAction(); },
            onNewChat: (): void => { this.newChat(); },
            onExportChat: (): void => { this.messageActions.exportSheetOpen = true; },
            onHandoffChat: (): void => { this.handleHandoffCurrentConversation(); },
            onTriggerDynamicSlot: (slot: TopBarDynamicSlotModel): void => { this.handleTriggerDynamicSlot(slot); },
            onDismissDynamicSlot: (slot: TopBarDynamicSlotModel): void => { this.handleDismissDynamicSlot(slot); },
            onAcceptHandoffPreview: (signal: TopBarHandoffPreviewSignal): void => {
              this.handleAcceptHandoffPreview(signal).catch((): void => {});
            },
            onPeekHandoffSource: (signal: TopBarHandoffPreviewSignal): void => { this.handlePeekHandoffSource(signal); },
            onActOnWhisper: (signal: TopBarWhisperSignal): void => { this.handleActOnWhisper(signal); },
          })

          // 右侧统一联动舞台宿主（inline 并排 / overlay 浮层）+ 琥珀缝指示器
          ChatStageHost({
            stage: this.stage,
            cloudDialogue: this.cloudDialogue,
            artifacts: this.artifacts,
            runDetails: this.runDetails,
            stageMode: this.shellLayout().stageMode,
            stageWidth: this.shellLayout().stageWidth,
            taskInbox: this.taskInboxProjectionSnapshot(),
            unreadNotesCount: this.unreadNotesBadgeCount(),
            artifactCount: this.countTimelineArtifacts(),
            recap: this.presentation.displayedRecap(),
            recapLoading: this.presentation.recapSourceLoading || this.presentation.recapState.loading,
            recapError: this.presentation.recapState.error,
            recapStale: this.presentation.recapNeedsRefresh(),
            turnStepsTitle: this.turnStepsTitle,
            turnStepsTools: this.turnStepsTools,
            turnStepsReasoning: this.turnStepsReasoning,
            agentDisplayName: this.activeAgentDisplayName(),
            agentSoulIsDefault: this.agentSoulIsDefault,
            activeSpecialistBot: this.activeSpecialistBot(),
            sending: this.hasCurrentTurnActivity(),
            mood: this.topBarMood,
            personaActivity: this.resolveCurrentPersonaActivity(),
            personaStatusText: this.personaStageStatusText(),
            personaIsLocal: this.cloudDialogue.activeExecutionTarget() === 'local',
            modalOverlayOpen: this.hasOverlaySheetOpen(),
            onClose: (): void => { this.closeStageSurface(); },
            onBackToArtifactShelf: (): void => { this.returnToStageArtifactShelf(); },
            onTogglePin: (): void => { this.toggleStagePinned(); },
            onOpenFromSeam: (): void => { this.openStageFromAmberSeam(); },
            onOpenPersonaEditor: (): void => { this.openPersonaEditorSheet(); },
            onSelectPersonaTab: (tab: PersonaStageTab): void => { this.selectPersonaStageTab(tab); },
            onJumpToConversation: (id: string): void => {
              if (id.length > 0 && id !== (this.presentation.conversation?.id ?? '')) {
                router.replaceUrl({ url: 'pages/ChatPage', params: { conversationId: id } });
              }
            },
            onDelegateSuggestion: (item: PersonalTodoItem): void => {
              this.delegateTodoSuggestionToMain(item);
            },
            onOpenProactiveSettings: (): void => { router.pushUrl({ url: 'pages/SettingCronTasksPage' }); },
            onContinueNoteInChat: (entry: NotesWallEntry): void => {
              this.continueNoteInChat(entry);
            },
            onDraft: (text: string): void => {
              if (this.stage.content === 'recap') this.closeStageSurface();
              this.composer.setInputText(text);
            },
            onRunMiniApp: (appId: string): void => { router.pushUrl({ url: 'pages/MiniAppRunnerPage', params: { appId: appId } }); },
            onRefreshRecap: (): void => { this.presentation.openRecap(true); },
            onLocateRecapNode: (node: ConversationRecapNode): void => { this.presentation.locateRecapNode(node); },
            onOpenToolFromTurnSteps: (tool: UIMessagePartTool): void => {
              this.turnStepsSheetOpen = false;
              this.openToolPreviewSurface(tool);
            },
          })

          // 模型与服务商底部悬浮面板（对齐 iOS ComposerModelSheet）
          ChatModelMenuOverlay({ session: this.modelContext,
            onOpenFullPicker: (assistantId: string): void => { router.pushUrl({ url: 'pages/ChatModelPickerPage', params: { assistantId: assistantId } }); },
            onOpenProviderSettings: (): void => { router.pushUrl({ url: 'pages/ChatProviderSettingsPage' }); },
          })

          // 云端目标下的独立模型切换面板（严禁改写本机聊天模型）
          CloudModelPickerOverlay({
            session: this.cloudDialogue,
            onOpenGatewaySettings: (): void => { router.pushUrl({ url: 'pages/SettingMacGatewayPage' }); },
          })

          if (this.presentation.recapOpen && this.shellLayout().stageMode === 'sheet') {
            ChatRecapPanel({
              recap: this.presentation.displayedRecap(),
              loading: this.presentation.recapSourceLoading || this.presentation.recapState.loading,
              error: this.presentation.recapState.error,
              stale: this.presentation.recapNeedsRefresh(),
              topInset: headerTopSpacerHeight(this.statusBarHeight, this.shellLayout().compactHeader),
              onClose: (): void => { this.presentation.closeRecap(); },
              onRefresh: (): void => { this.presentation.openRecap(true); },
              onLocate: (node: ConversationRecapNode): void => { this.presentation.locateRecapNode(node); },
              onNextStep: (text: string): void => { this.presentation.closeRecap(); this.composer.setInputText(text); },
            })
          }

          ChatConversationDrawerView({
            session: this.drawer,
            useSideDrawer: this.shellLayout().tier !== 'compact',
            currentConversationId: this.presentation.conversation?.id ?? '',
            isViewingMainConversation: this.presentation.conversation?.id === this.mainConversationIdStore,
            gatewaySummaryText: this.gatewaySummaryLabel(),
            specialistBots: this.specialistBotsSnapshot(),
            runningIds: this.presentation.runningConversationIds,
            userNickname: this.presentation.userNickname,
            userAvatar: this.presentation.userAvatar,
            onSelectMainConversation: (): void => { this.openPrimaryMainConversation(); },
            onSelectBot: (bot: SpecialistBot): void => { this.openSpecialistBotConversation(bot); },
            onCreateBot: (): void => {
              setTimeout((): void => {
                if (this.pageAlive) this.openBotEditor(null);
              }, 160);
            },
            onEditBot: (bot: SpecialistBot): void => {
              setTimeout((): void => {
                if (this.pageAlive) this.openBotEditor(bot);
              }, 160);
            },
            onDeleteBot: (bot: SpecialistBot): void => {
              AlertDialog.show({
                title: '删除专职 Bot',
                message: `确定删除「${bot.name}」吗？删除后如正在查看该会话会自动回到主对话。`,
                primaryButton: { value: '取消', action: (): void => {} },
                secondaryButton: {
                  value: '删除',
                  fontColor: ERROR,
                  action: (): void => {
                    this.deleteSpecialistBot(bot).catch((err: Error): void => {
                      if (this.pageAlive) this.presentation.errorMsg = err.message;
                    });
                  },
                },
              });
            },
            onOpenCronTasks: (): void => { router.pushUrl({ url: 'pages/SettingCronTasksPage' }); },
            onOpenGatewaySettings: (): void => { router.pushUrl({ url: 'pages/SettingMacGatewayPage' }); },
            onOpenArtifactShelf: (): void => { this.openArtifactShelfSurface(); },
            onOpenAppearance: (): void => { router.pushUrl({ url: 'pages/SettingAppearancePage' }); },
          })

          if (this.messageActions.workspacePanelOpen && this.presentation.conversation !== null) {
            ChatWorkspacePanel({ conversation: this.presentation.conversation, initialMessageId: this.messageActions.archiveInitialMessageId,
              onDismiss: (): void => { this.messageActions.workspacePanelOpen = false; },
              onOpenSource: (source: ChatMessageArchiveSource): void => {
                this.messageActions.openArchiveSource(source).catch((error: Error): void => { this.presentation.errorMsg = error.message; });
              },
            })
          }
          if (this.messageActions.exportSheetOpen && this.presentation.conversation !== null) {
            ChatExportSheet({
              show: true,
              conversation: this.presentation.conversation,
              messages: currentMessages(this.presentation.conversation),
              initialSelectedMessageIds: this.messageActions.exportInitialMessageIds,
              onDismiss: (): void => { this.messageActions.exportSheetOpen = false; },
            })
          }

          // ===== D-108:拒绝理由弹窗(ToolDenyReasonDialog :428-461 逐字) =====
          ChatToolDenyOverlay({ session: this.runDetails })
        }, (e: number): string => `theme-${e}`)
      }
      .enabled(this.themeEpoch >= 0)
      .width('100%').height('100%')
      // 1:1 原型 slideInR .28s ease-out:整页入场 translateX 20→0 + opacity 0→1
      //   乘 themeTick 读取建依赖:主题变更 onPageShow 后 build 重读令牌
      .opacity(this.pageEnterOpacity * (this.themeTick >= 0 ? 1 : 1))
      .translate({ x: this.pageEnterX })
      .onAppear((): void => {
        animateTo({ duration: 280, curve: Curve.EaseOut }, (): void => {
          this.pageEnterOpacity = 1;
          this.pageEnterX = 0;
        });
      })

      // 方案 B 极速语音轻量 1×1 隐藏 ArkWeb WebRTC 音频桥（固定挂载于最外层稳定槽位，折叠/展开及主题重挂载零中断）
      if (this.voiceCall.webRtcHostMounted) {
        VoiceWebRtcBridgeHost({ bridge: this.voiceCall.getWebRtcBridge() })
      }
    }
    .width('100%').height('100%')
    .onTouch((event: TouchEvent): void => { clearArtifactInteractionOutside(event); })
    .bindSheet($$this.handoffSheetOpen, this.HandoffTargetSheetBuilder(), {
      height: SheetSize.FIT_CONTENT,
      dragBar: true,
      showClose: false,
      backgroundColor: BG,
    })
  }
}
