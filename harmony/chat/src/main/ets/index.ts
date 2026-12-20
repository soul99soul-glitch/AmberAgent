// @amber/chat-domain — Chat 核心领域层(纯 ArkTS,零 SDK 依赖)
// 基准:ai/ui/Message.kt, ai/core/{MessageRole,Usage}.kt, core/model/Conversation.kt

export type { JsonValue, JsonObject } from './chat/json.ts';
export { newId, nowIso } from './chat/ids.ts';
export type { ImageExportPage } from './chat/image_export_pages.ts';
export { imageExportPages } from './chat/image_export_pages.ts';

export type { TokenUsage } from './chat/usage.ts';
export { mergeUsage } from './chat/usage.ts';
export type { ContextTokenBatchCounter } from './chat/native_context_tokens.ts';
export { nativeTokenizerForModel, countNativeContextFootprint, estimateImageTokens } from './chat/native_context_tokens.ts';

export type {
  MessageRole, StreamTransportState, ToolApprovalState,
  CrossDeviceCardKind, CrossDeviceCardStatus,
  UIMessagePart, UIMessagePartText, UIMessagePartImage, UIMessagePartVideo,
  UIMessagePartAudio, UIMessagePartDocument, UIMessagePartMiniApp, UIMessagePartCrossDeviceCard,
  UIMessagePartReasoning, UIMessagePartTool,
  UIMessageUrlContextAnnotation, UIMessageGoogleSearchSuggestionsAnnotation,
  UIMessageAnnotation,
  MessageOriginRef, MessageReplyTo, MessageReactionActor, MessageReactionValue, MessageReactions,
  UIMessage, UIMessageOpts, UIMessageChoice, MessageChunk,
} from './chat/message.ts';
export {
  makeUIMessage, cloneUIMessageWithParts, makeSystemMessage, makeUserMessage, makeAssistantMessage, finishAssistantMessage,
  canResumeToolExecution, isToolExecuted, isToolPending, canToolResumeExecution,
  toolInputAsJson, toText, reasoningPartText, summaryAsText, getTools, isValidToUpload,
  hasBase64Part, isEmptyInputMessage, isEmptyUIMessage,
} from './chat/message.ts';

export type { MessageNode, Conversation } from './chat/conversation.ts';
export {
  DEFAULT_ASSISTANT_ID, makeMessageNode, toMessageNode, nodeCurrentMessage, nodeRole,
  makeConversation, patchConversation, currentMessages, getMessageNodeByMessageId, updateCurrentMessages,
  limitContext, finishReasoning, finishPendingTools, collectFileUrls,
} from './chat/conversation.ts';

export {
  STREAM_TOOL_INDEX_METADATA_KEY, STREAM_TOOL_ARGS_REPLACE_METADATA_KEY,
  REASONING_CONTENT_PRESENT_METADATA_KEY,
  streamToolIndex, withStreamToolIndex, withStreamArgsReplace, isStreamArgsReplace,
  withoutStreamArgsReplace, findToolMergeTarget, mergeTool, hasExplicitReasoningContentField,
} from './chat/tool_merge.ts';

export {
  MessageStreamAccumulator, appendChunkToMessage, handleMessageChunk, coalesceStreamParts,
} from './chat/stream_accumulator.ts';

export { normalizeOpenAIStreamDataLines } from './chat/openai_normalize.ts';
export {
  parseChatCompletionMessage, parseOpenAiAnnotations, parseOpenAiTokenUsage,
  parseOpenAiErrorDetail, parseOpenAiStreamEventData, OpenAiStreamError,
} from './chat/openai_parse.ts';
export type { OpenAiStreamEventResult } from './chat/openai_parse.ts';


export type {
  TransformerClock, TransformerContext,
  MessageTransformer, OutputMessageTransformer, TailSafeOutputMessageTransformer,
} from './chat/transformer_pipeline.ts';
export {
  defaultTransformerClock, clockOf, validateTransformerInvariants,
  applyInputTransformers, applyVisualTransformers,
  applyVisualTransformersStreamingTail, applyOnGenerationFinish,
} from './chat/transformer_pipeline.ts';

export type { TemplateVars } from './chat/transformers.ts';
export {
  applyTemplate, createTemplateTransformer,
  thinkTagTransformer, createThinkTagTransformer, regexOutputTransformer, replaceRegexes,
} from './chat/transformers.ts';

export type {
  ChatStreamProvider, ConversationStore, MemoryConversationStore, ChatTurnDeps, StreamOpts,
} from './chat/chat_turn.ts';
export { createMemoryConversationStore, runChatTurn, runAppendUserMessage, runAssistantReply } from './chat/chat_turn.ts';
export type {
  InteractiveTurnSnapshot, InteractiveTurnHooks, InteractiveTurnRunResult,
  InteractiveTurnOperation,
} from './chat/interactive_turn_runtime.ts';
export { runInteractiveTurn } from './chat/interactive_turn_runtime.ts';
export { selectMessageBranch, runRegenerateAt } from './chat/regenerate.ts';
export { deleteMessage } from './chat/delete_message.ts';
export { editMessage } from './chat/edit_message.ts';
export { forkConversation } from './chat/fork.ts';
export type { ForkDeps } from './chat/fork.ts';
export { DEFAULT_TITLE_PROMPT, buildTitlePrompt, runAutoTitle } from './chat/auto_title.ts';
export {
  DEFAULT_SUGGESTION_PROMPT, buildSuggestionPrompt, runSuggestion,
  SUGGESTION_CONTEXT_BUDGET, MAX_COMPOSER_SUGGESTIONS,
  excerptSuggestionText, buildTurnBudgetedSuggestionContext,
  buildLocalSuggestionContext, isUpfrontCloudAcknowledgement,
  buildCloudSuggestionContext, filterSuggestionCandidates,
  runContextAwareSuggestions,
} from './chat/suggestion.ts';
export type {
  SuggestionDeps, SuggestionContextEntry, SuggestionContextOptions,
  BuiltSuggestionContext, CloudSuggestionEventLike, ContextAwareSuggestionDeps,
} from './chat/suggestion.ts';
export type { AutoTitleDeps } from './chat/auto_title.ts';
export type { RegenerateDeps } from './chat/regenerate.ts';

// ===== 生成重试(D-050,GenerationRetry.kt 全文) =====
export type {
  GenerationRetrySetting, GenerationFailureCategory, GenerationFailureClassification,
  GenerationRetryDecision,
} from './chat/generation_retry.ts';
export {
  RETRY_STATUS_TEMPLATE, makeGenerationRetrySetting,
  classifyGenerationFailure, decideGenerationRetry, delayForAttempt,
} from './chat/generation_retry.ts';

// ===== 发送排队(D-048,PendingUserMessage.kt / ConversationSession.kt:110-232) =====
export type {
  PendingUserMessageMode, PendingUserMessage, PendingUserMessageOpts,
  EnqueueResult, DequeueNextResult, DequeueManyResult, ChangedList, DispatchPreparation,
} from './chat/pending_queue.ts';
export {
  MAX_PENDING_USER_MESSAGES,
  makePendingUserMessage, isCollectablePending, pendingAsFollowup,
  pendingPreviewText, buildCollectedPendingUserMessage,
  enqueuePendingUserMessage, dequeueNextPendingUserMessage,
  dequeueSteerPendingUserMessages, dequeueLeadingCollectableMessages,
  cancelPendingUserMessage, movePendingUserMessage, convertSteerToFollowup,
  preparePendingMessageForDispatch,
} from './chat/pending_queue.ts';
export type {
  InboundTurnRoute, InboundTurnTriage, FastLocalTriageResult,
  FollowupReceiptState, FollowupReceiptInfo, InterjectionKind,
  ActiveTaskPhaseKind, ActiveTaskStatusSummary, LiveInterjectionDecision,
  FastInterjectionClassifier, ResolveLiveInterjectionInput,
} from './chat/inbound_turn_triage.ts';
export {
  CHAT_FOLLOWUP_STATE_KEY, CHAT_FOLLOWUP_ID_KEY, CHAT_FOLLOWUP_RUN_ID_KEY,
  CHAT_INTERJECTION_KIND_KEY, FAST_INTERJECTION_TIMEOUT_MS, FAST_INTERJECTION_MAX_TOKENS,
  classifyInboundTurnFastLocal, triageInboundTurn,
  buildLocalInterjectionReply, buildFastInterjectionPrompt, parseFastInterjectionResponse,
  resolveLiveInterjection, withFollowupReceiptMetadata, readFollowupReceipt,
  withInterjectionMetadata, readInterjectionKind, normalizeProviderMessages,
} from './chat/inbound_turn_triage.ts';

// ===== 队列持久化(D-052,PendingMessageStore.kt 全文) =====
export type { PendingQueueAuditEvent } from './chat/pending_queue_store.ts';
export {
  pendingQueueKey, pendingQueueAuditKey,
  serializePendingUserMessage, serializePendingQueue, parsePendingQueue,
  persistPendingQueue, persistPendingQueueWithEvent, loadPendingQueue, clearPendingQueueStorage,
  buildAuditEventLine, recordPendingQueueEvent,
} from './chat/pending_queue_store.ts';

// ===== reasoning 卡片显示(D-053,ChatMessageReasoning.kt 全文) =====
export type { ReasoningCardState } from './chat/reasoning_display.ts';
export {
  REASONING_PREVIEW_CHAR_LIMIT, REASONING_EXPANDED_STREAM_CHAR_LIMIT,
  REASONING_EXPANDED_FINAL_CHAR_LIMIT,
  reasoningCardStateExpanded, onReasoningExpandedChange,
  reasoningDisplayLimit, toDisplayReasoningText, isReasoningTailTrimmed,
  reasoningDurationMs, formatThoughtSeconds, reasoningBudgetLabel,
  extractThinkingTitle, resolveOnStreamStart, resolveOnStreamEnd,
} from './chat/reasoning_display.ts';

export { createReasoningLevelMetadataTransformer } from './chat/reasoning_level_metadata.ts';

// ===== 上下文压缩纯逻辑(D-054,Planner/Estimator/Payload/Models 全文) =====
export type {
  ConversationCompact, CompactPolicy, CompactPlan, CompactSummaryPayload, CompactResult,
} from './chat/context_compact.ts';
export { formatNumberInt, formatContextTokens } from './chat/format_number.ts';
export {
  COMPACT_SCHEMA_VERSION, makeCompactPolicy, compactPlanSourceMessageCount,
  weightedTokenChars, partEstimatedChars, partInputFootprintChars,
  estimateTokens, estimateContextWindow, estimateMessagesFootprint,
  takeMiddle, toolResultSummarize, partSummaryLine, buildCompressionInput,
  cleanRaw, cleanMarkdown, cleanHumanText, ensureTerminalPeriod, looksLikeJsonFragment,
  parseCompactSummary, compactTimelineSummary, compactSearchableText,
  compactInjectionText, compactInjectionTextParts,
  validCompletedCompacts, selectCompactsForInjection,
  compactSentenceCount, isHighQualityPayload,
  normalizeCompactModelOutput, compactFallbackPayload, remapCoveredCompactIds,
  planCompaction, planForceCompaction, prepareMessagesWithCompacts,
  fitMessagesToTokenBudget, estimateConversationInputTokens,
  MAX_COMPACT_TIMELINE_SUMMARY_CHARS, MAX_COMPACT_HANDOFF_CHARS,
  DEFAULT_COMPACT_CONTEXT_WINDOW_TOKENS,
} from './chat/context_compact.ts';

// ===== 上下文压缩引擎执行(D-055,ConversationContextEngine/PreparedContextEditor) =====
export type {
  CompressionPromptInput, ContextPreparationStepTrace, ContextPreparationTrace,
  PreparedContextEditResult, CompactStore, MemoryCompactStore,
  CompactEngineDeps, PreparedContext, PrepareContextDeps,
} from './chat/context_engine.ts';
export {
  DEFAULT_COMPRESS_PROMPT, applyPlaceholders, buildCompressionPrompt,
  COMPACT_RETRY_SUFFIX, emptyContextPreparationTrace, editPreparedContext,
  createMemoryCompactStore, invalidateCompacts, copyValidCompactsToConversation,
  compactConversation, ContextCompactionFailedError,
  conversationWithMessagesAsNodes,
  withEffectiveMessages, prepareContext, effectiveContextNextAction,
} from './chat/context_engine.ts';

// ===== 工具执行核心(D-056,Tool/ToolRegistry 策略/PermissionDecisionResolver/
//   AgentToolDispatcher/ToolInvocationHooks/ToolFailure/AgentLoopBudgetPrompt 全文) =====
export type { InputSchemaObj, AgentTool, AgentToolOpts, McpToolIdentity } from './chat/tool.ts';
export {
  makeInputSchemaObj, makeAgentTool, toolParametersToJson, toChatToolDefinition,
} from './chat/tool.ts';
export type { ToolRisk, ToolRiskTier, ToolInvocationPolicy, ToolTierPolicyInput } from './chat/tool_policy.ts';
export {
  toolCategory, toolMutatesState, toolRiskProfile, toolAlwaysAsk, classifyToolTier,
  requiresFailClosedAutoApproval, toolConcurrencySafe, toolSensitiveRead,
  toolForegroundPackageRequirement, toolSpeculativeBlockReason,
  toolOutputBudgetChars, toolInvocationPolicy, toolInvocationPolicyFromText,
  isPrivateNetworkTarget, inputStringValue, inputBooleanValue,
  containsExternalCliCouncilSeat, allowsExternalCliCouncil,
  enforceOutputBudget, truncatedEnvelope, withDisplayTitleHint,
  DEFAULT_TOOL_OUTPUT_BUDGET_CHARS, MODEL_COUNCIL_TOOL_OUTPUT_BUDGET_CHARS,
  SUB_AGENT_TOOL_OUTPUT_BUDGET_CHARS, EXTERNAL_CLI_COUNCIL_RUNNER_TYPES,
} from './chat/tool_policy.ts';
export type {
  ToolInvocationContext, ToolExecutionMode, PerToolPolicyOverride, ExecutionModeFlags,
  PermissionDecisionAction, PermissionDecision,
  PermissionDecisionTrace, PermissionResolverOpts, PairedCrossDeviceTargets,
} from './chat/tool_permission.ts';
export {
  PermissionDecisionResolver, permissionDecisionTraceToJson,
  resolveExecutionMode, executionModeToFlags, executionModeLabel, executionModeSummary,
  approvalStateSimpleName, toolHasSessionGrant, policyRequiresSubAgentApproval,
  isPairedCrossDeviceTarget,
  HISTORY_READ_TOOLS_AUTO_APPROVED_FOR_SUBAGENT, ASK_USER_TOOL_NAME, THEME_PACK_IMPORT_TOOL_NAME,
} from './chat/tool_permission.ts';
export type {
  ToolInvocationRequest, ToolInvocationResult, ToolInvocationHook,
  AgentToolDispatcherDeps, AutoApprovalReview,
} from './chat/tool_dispatcher.ts';
export {
  AgentToolDispatcher, ToolInvocationBarrierError, defaultToolInvocationHooks,
  buildSkippedReplanToolPart,
  createToolTraceHook, createToolArgumentValidationHook, createToolFailureNormalizeHook,
  sanitizedToolFailureMessage, isRecoverableToolFailure,
  toAgentToolFailurePayload, toAgentToolFailureJson,
  withPermissionTrace, withHookMetadata, TOOL_DISPLAY_METADATA_KEYS,
} from './chat/tool_dispatcher.ts';
export type { AgentLoopBudgetStage } from './chat/agent_loop_budget.ts';
export {
  agentLoopBudgetStage, buildAgentLoopBudgetPrompt, agentLoopShouldHideTools,
} from './chat/agent_loop_budget.ts';

// ===== D-057:agentic 工具循环 + 审批 + 首个内置工具 =====
export type { ToolLoopOptions, ToolLoopExecutionStage } from './chat/tool_loop.ts';
export {
  MIN_AGENT_TOOL_LOOP_STEPS, MAX_AGENT_TOOL_LOOP_STEPS, DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS,
  AGENT_TOOL_LOOP_STEP_OPTIONS, normalizeAgentToolLoopSteps,
  runAgenticToolLoop, runChatTurnWithTools, runVoiceDelegationWithTools, runToolLoopContinuation, runRegenerateAtWithTools,
} from './chat/tool_loop.ts';
export type { RegenerateSeed } from './chat/regenerate.ts';
export { prepareRegenerateSeed } from './chat/regenerate.ts';
export type { ToolApprovalVerdict, ToolApprovalPartLocator, IdleToolBlockerResult } from './chat/tool_approval.ts';
export {
  TOOL_APPROVAL_CONTINUATION_WORDS, isToolApprovalContinuation,
  findToolNameInConversation, conversationHasPendingOrUnexecutedTools,
  resolveApprovalState, collectToolApprovalCandidates, applyToolApprovalToConversation, conversationHasPendingTools,
  cancelToolForNewUserMessage, skipStaleToolForContinuation, resolveIdleToolBlocker,
} from './chat/tool_approval.ts';
export { createTimeTool } from './chat/builtin_time_tool.ts';
export { createHealthSummaryTool } from './chat/builtin_local_tools.ts';
export { createPersonalContextTools, createContactsPickTool, createPhotosPickTool } from './chat/personal_context_tools.ts';
export type { PersonalContextPort, PersonalContextDeps, PickResult, PickStatus, PickedContact, PickedPhoto } from './chat/personal_context_tools.ts';
export { createCurrentLocationTool, createWeatherReadTool } from './chat/weather_tool.ts';
export type { LocationWeatherPort, WeatherPort, WeatherHttpResult, DeviceLocationResult, WeatherLanguage, WeatherToolOptions } from './chat/weather_tool.ts';
export {
  createDeviceScheduleTools, DeviceScheduleError, DEVICE_SCHEDULE_TOOL_NAMES, ALARM_WEEKDAY_ORDER,
  parseIsoDateTime, formatIsoDateTime, encodeReminderEventDescription, decodeReminderEventDescription,
  encodeReminderEventTitle, decodeReminderEventTitle, reminderEventWindow,
} from './chat/device_schedule_tools.ts';
export type {
  DeviceSchedulePort, DeviceScheduleErrorCode, DeviceRecurrenceFrequency, DeviceRecurrenceRule,
  DeviceCalendarEvent, DeviceCalendarEventDraft, DeviceReminder, DeviceReminderDraft,
  DeviceNotificationRequest, DeviceScheduledNotification, DeviceAlarmKind, DeviceAlarmRequest, DeviceAlarm,
  ReminderEventMeta, DecodedReminderDescription, ReminderEventWindow,
} from './chat/device_schedule_tools.ts';
export type { HealthReadPort } from './chat/builtin_local_tools.ts';

// ===== D-058:内置工具首批 + ToolRegistry 包装层 =====
export type { ToolMetadata, ToolRegistry } from './chat/tool_registry.ts';
export { toToolMetadata, createToolRegistry } from './chat/tool_registry.ts';
export { createAskUserTool } from './chat/builtin_ask_user_tool.ts';

// ===== D-105:ask_user 问题解析/应答载荷(ChatMessageAskUserStep.kt) =====
export {
  parseAskUserQuestions, buildAskUserAnswerPayload,
  parseAskedAnswers, askAnswerDisplayText,
  isAskUserSubmittable, hasAnyAskAnswer,
} from './chat/ask_user_questions.ts';
export type { AskUserQuestion, AskedAnswers } from './chat/ask_user_questions.ts';
export type { ConversationContextToolsDeps } from './chat/builtin_conversation_tools.ts';
export { createConversationContextTools } from './chat/builtin_conversation_tools.ts';
export type { ConversationHistoryToolsDeps } from './chat/builtin_session_tools.ts';
export { createConversationHistoryTools } from './chat/builtin_session_tools.ts';

// ===== D-059:conversation_queue_* 工具对 =====
export type { ConversationQueueToolsDeps } from './chat/builtin_queue_tools.ts';
export { createConversationQueueTools } from './chat/builtin_queue_tools.ts';

// ===== D-060:自省/发现工具组(tools_list/tool_policy_explain/tool_search) =====
export {
  isResidentTool, createToolsListTool, createToolPolicyExplainTool,
  createToolSearchTool, createRegistryIntrospectionTools,
  TOOL_SEARCH_TOOL_NAME, TOOL_SEARCH_AUTO_THRESHOLD, TOOL_SEARCH_DEFAULT_LIMIT,
} from './chat/builtin_introspection_tools.ts';

// ===== D-061:本地工具三件(run_plan_update/clipboard_tool/deep_read_open) =====
export type {
  ClipboardPort, DeepReadOpenEvent, DeepReadOpenBus, DeepReadOpenToolDeps,
} from './chat/builtin_local_tools.ts';
export {
  createRunPlanUpdateTool, createClipboardTool, createDeepReadOpenTool,
  createDeepReadOpenEvent, DEEP_READ_TITLE_MAX_CHARS,
  parseDeepReadSlashCommand, DEEP_READ_ROUTE_TAG, DEEP_READ_FORCE_FLAGS,
} from './chat/builtin_local_tools.ts';

// ===== D-062:ToolExposureState 懒暴露 =====
export type { ToolExposureState } from './chat/tool_exposure.ts';
export { createToolExposureState } from './chat/tool_exposure.ts';

// ===== D-063:SpeculativeToolRunner 推测执行 =====
export type {
  SpeculativeToolStatus, SpeculativeToolState,
  SpeculativeToolRunnerDeps, SpeculativeToolRunner,
} from './chat/speculative_tool_runner.ts';
export { createSpeculativeToolRunner } from './chat/speculative_tool_runner.ts';
export type { SessionAccessGrant, GrantValidation } from './chat/session_grant_store.ts';
export {
  SessionAccessGrantStore,
  GRANT_DEFAULT_TTL_MS, GRANT_MAX_GRANT_CHARS, GRANT_MAX_SESSIONS,
} from './chat/session_grant_store.ts';
export type { ContextSearchResult } from './chat/context_engine.ts';
export {
  previewAround, searchConversationContext, expandConversationContext,
  conversationContextStatus,
} from './chat/context_engine.ts';

export {
  serializeUIMessage, parseUIMessage, serializePart, parsePart,
  serializeMessageList, parseMessageList,
} from './chat/serialize.ts';

export type { ChatBlobPort, ExternalizedConversation } from './chat/conversation_blobs.ts';
export {
  CHAT_BLOB_PREFIX, CHAT_BLOB_MISSING_URL, CHAT_BLOB_MISSING_METADATA_KEY,
  CHAT_BLOB_MISSING_DATA_URL, CHAT_BLOB_MIN_CHARS, isMissingBlobImage, isMissingBlobMedia,
  collectBlobHashes, collectConversationBlobHashes, externalizeConversation,
  resolveConversation, resolveMessages, hasStoredBlob, pruneOrphanBlobs, removeBlobs,
} from './chat/conversation_blobs.ts';

export {
  CHAT_SCHEMA_SQL, conversationToRow, rowToConversation,
  messageNodeToRow, rowToMessageNode, createMemoryConversationRepository,
  messageNodeRowPlainText, snippetAround, searchMessageHitsIn,
} from './chat/persistence.ts';
export type {
  ConversationRow, MessageNodeRow, ConversationSummary, ConversationRepository,
  ConversationWindow, MessageSearchHit,
} from './chat/persistence.ts';

export {
  makeChatModel, makeProviderSettingOpenAI, makeTextGenerationParams,
  reasoningLevelIsEnabled, reasoningLevelEffort, reasoningLevelBudgetTokens,
} from './chat/provider_model.ts';
export type {
  ModelAbility, Modality, ChatModel, ReasoningLevel,
  OpenAIAuthMode, OpenAIBrand, ProviderSettingOpenAI,
  ChatToolDefinition, CustomBody, TextGenerationParams,
} from './chat/provider_model.ts';

export {
  hostOf, isMiMoProvider, shouldForceReasoningContentForToolCalls, isModelAllowTemperature,
  groupPartsByToolBoundary, buildMessages, mergeCustomBody, buildChatCompletionRequest,
} from './chat/openai_request.ts';
export type {
  ImageEncoder, PartGroup, BuildMessagesOpts, BuildChatCompletionRequestInput,
} from './chat/openai_request.ts';

export { createOpenAIChatApi, asChatStreamProvider, openAIAuthHeaders } from './chat/openai_chat_api.ts';
export { prepareProviderRuntime, prepareProviderAuth } from './chat/provider_runtime.ts';
export type {
  ProviderRuntimeSnapshot, ProviderRuntimeOptions, ProviderOAuthSnapshot, ProviderAuthOptions, ProviderAuthSnapshot,
} from './chat/provider_runtime.ts';
export type { OpenAIChatApiDeps, OpenAIChatApi, CallOpts } from './chat/openai_chat_api.ts';

// OpenAI Responses API + Grok + Google OAuth 契约 (harmony-agent-core-spiral Phase 1)
export {
  buildResponsesRequestBody, buildResponsesInput, supportsResponsesResume,
  resolveResponseProviderCapabilities, openAIResponsesReasoningEffort,
  SIWC_PREVIEW_FORBIDDEN_FIELDS, sanitizeSiwcResponsesRequestBody,
} from './chat/openai_responses_request.ts';
export type {
  ResponseProviderCapabilities, ResponseCursor, ResponseResumeStore, ResponsesResumeRequest,
  BuildResponsesRequestOpts,
} from './chat/openai_responses_request.ts';
export {
  parseResponsesStreamEvent, parseResponsesOutput, ResponseStreamReconciler,
  OPENAI_TOOL_CALL_ID_METADATA_KEY,
} from './chat/openai_responses_parse.ts';
export { createKvResponseResumeStore, responsesResumeKey } from './chat/openai_responses_resume_store.ts';
export {
  createOpenAIResponsesApi, asResponsesChatStreamProvider,
  responsesEndpointUrl, isOfficialOpenAIHost,
} from './chat/openai_responses_api.ts';
export type { OpenAIResponsesApi, OpenAIResponsesApiDeps } from './chat/openai_responses_api.ts';
export {
  grokAuthStatusFrom, grokNeedsRefresh, resolveGrokBearer, buildGrokCliChatRequest,
  GrokAuthError,
  GROK_OAUTH_AUTHORIZATION_ENDPOINT, GROK_OAUTH_TOKEN_ENDPOINT, GROK_CLI_PROXY_BASE_URL,
  GROK_OAUTH_REDIRECT_URI, GROK_OAUTH_SCOPE, GROK_REFRESH_SKEW_MS,
} from './chat/grok_oauth.ts';
export type { GrokOAuthTokens, GrokAuthStatus, GrokAuthStatusCode, GrokTokenStore } from './chat/grok_oauth.ts';
export {
  SIWC_ISSUER, SIWC_AUTHORIZATION_ENDPOINT, SIWC_TOKEN_ENDPOINT,
  SIWC_OPENID_CONFIG_ENDPOINT, SIWC_JWKS_ENDPOINT, SIWC_DEFAULT_REVOCATION_ENDPOINT,
  SIWC_RESOURCE, SIWC_MODELS_ENDPOINT, SIWC_USAGE_SETTINGS_URL, SIWC_CALLBACK_PATH,
  SIWC_DYNAMIC_CLIENT_ID, SIWC_AGENT_NAME_HINT, SIWC_DIRECT_SCOPE,
  SIWC_SCOPES, SIWC_SCOPE_STRING, SIWC_REFRESH_SKEW_MS, SIWC_FALLBACK_TOKEN_LIFETIME_MS,
  SIWC_USAGE_LIMIT_EXCEEDED_CODE, SIWC_USAGE_UNAVAILABLE_CODE,
  SIWC_HOST_ID_STORAGE_KEY, siwcTokenStorageKey, siwcClientIdStorageKey, siwcSubjectStorageKey, siwcFirstConfirmShownKey,
  ChatGptSiwcAuthError, ChatGptSiwcSessionManager,
  formEncodeFields, parseSiwcScopes, hasSiwcDirectScope, isIssuedSiwcClientId,
  isValidSiwcHostId, generateSiwcHostId, ensureSiwcHostId,
  isValidSiwcLoopbackRedirectUri, buildSiwcAuthorizationRequest,
  parseLoopbackHttpRequest, parseSiwcCallbackTarget, buildSiwcCallbackHtmlResponse,
  decodeJwtParts, jwkRsaToSpkiDer, jwkEcToSpkiDer, ecdsaRawSignatureToDer,
  parseJwksDocument, verifySiwcIdToken, parseSiwcModelsResponse,
  extractSiwcUsageErrorCode, formatSiwcUsageErrorMessage, generatePkceRandomString,
} from './chat/chatgpt_siwc_oauth.ts';
export type {
  ChatGptSiwcAuthErrorCode, ChatGptSiwcTokens, SiwcModelItem, SiwcJwk,
  SiwcJwtSignatureVerifyInput, SiwcJwtSignatureVerifier,
  SiwcAuthorizationBuildOpts, SiwcAuthorizationRequest,
  SiwcCallbackParseResult, LoopbackHttpParseResult, VerifiedSiwcIdTokenClaims,
  SiwcSignOutResult, SiwcExchangeParams, SiwcSessionManagerDeps,
  DecodedJwtParts, RsaSpkiResult, EcSpkiResult,
} from './chat/chatgpt_siwc_oauth.ts';

// Kernel façade (Phase 3)
export {
  createChatKernelHost, isKernelTerminalPhase,
} from './chat/chat_kernel_host.ts';
export type {
  KernelPhase, KernelPhaseContext, KernelTerminalCause, ChatKernelHost, ChatKernelHostDeps,
  ApprovalRequest,
} from './chat/chat_kernel_host.ts';

// 会话导出 + Cron 执行器 (completion spiral Phase 2-3)
export {
  exportConversationMarkdown, exportConversationJson, exportConversationJsonString,
  messageImageExportText, messageArchiveMarkdown, messageArchiveSource,
  exportFileNameFor, maskSensitiveJsonObject, maskSensitiveJsonText,
} from './chat/conversation_export.ts';
export type { ConversationExportOptions, ConversationExportJson, ChatMessageArchiveSource } from './chat/conversation_export.ts';
// 工具输入脱敏(持久化 / 导出 / 审批复核 / Council 席位共用同一套规则)
export {
  redactStoredToolInput, restoreStoredToolInput, toolInputNeedsStoredRedaction, STORED_TOOL_INPUT_REDACTED,
} from './chat/tool_input_redaction.ts';
export type { StoredToolInputRestore } from './chat/tool_input_redaction.ts';
export { redactCouncilConversationInputs, redactCouncilStartedInput } from './chat/council_seat_redaction.ts';
export {
  captureSecretToolInput, restoreSecretToolInput, clearSecretToolInput, clearSecretToolPart,
  clearAllSecretToolInputs, clearSecretsForConversation, secretToolInputCount, SECRET_TOOL_INPUT_MAX_ENTRIES,
} from './chat/tool_input_vault.ts';
export type { SecretToolInputRestore } from './chat/tool_input_vault.ts';
export { setApprovalTargetProfiles, approvalTargetProfile } from './chat/tool_approval_target_cache.ts';
export type { ApprovalTargetProfile } from './chat/tool_approval_target_cache.ts';
export { parseGenerativeWidgets, widgetDocument, widgetActionPrompt, sanitizeWidgetHtml } from './chat/generative_widget.ts';
export type { GenerativeWidget, GenerativeWidgetAction, GenerativeWidgetSegment } from './chat/generative_widget.ts';
export type { ThreeSceneSpec, ThreeSceneObject, ThreeSceneObjectType } from './chat/three_scene.ts';
export { renderThreeSceneCover } from './chat/three_scene.ts';
export { GENERATIVE_WIDGET_INSTRUCTION } from './chat/generative_widget_prompt.ts';

// Smart UI capability public surface.
export * from './public/smart_ui.ts';
export { parseResponseContent, validateResponseContentReferences, stripDeclaredResponseBlocks, applySvgValidation,
  declaredResponseContentIds } from './chat/response_content.ts';
export type {
  ResponseContentSegment, ResponseContentDiagnostic, VisualArtifact, ResponseContentAssetRegistry,
  ResponseContentStatus, ResponseContentSegmentType, VisualArtifactType,
} from './chat/response_content.ts';
export {
  createSyncBackup, restoreSyncBackup, inspectSyncArchive, buildSyncPayload, decodeArchive,
  conversationFromSyncDto, settingsFromSyncPayload,
  SYNC_ARCHIVE_VERSION, MANIFEST_ENTRY, PAYLOAD_ENTRY,
} from './chat/sync_snapshot.ts';
export { buildSyncSettingsBlob, applySyncRestoreSettings } from './chat/settings_backup.ts';
export type {
  SyncManifest, SyncCryptoPort, SyncPayload, SyncBackupInput, SyncInspectPreview, SyncRestoreResult,
  SyncConversationDto, SyncRestoreSettings,
} from './chat/sync_snapshot.ts';
export {
  createWebDavClient, webDavBuildUrl, webDavBackupFileName,
} from './chat/sync_webdav.ts';
export type { WebDavConfig, WebDavClient, WebDavRemoteFile, WebDavRequest, WebDavResponse, WebDavTransport } from './chat/sync_webdav.ts';
export {
  createWebMountPkce, buildFeishuAuthorizationUrl, buildFeishuTokenBody,
  parseFeishuTokenResponse, webMountTokenUsable, defaultFeishuRedirectUri,
  feishuTokenEndpoint, feishuAuthorizationEndpoint,
} from './chat/webmount_oauth.ts';
export type {
  WebMountCryptoPort, WebMountPkce, WebMountOAuthToken, WebMountOAuthTokenStore,
} from './chat/webmount_oauth.ts';
export { assertWebMountRequestActive, fetchWebMountRequest } from './chat/webmount_request.ts';
export type { WebMountEnabledCheck } from './chat/webmount_request.ts';
export {
  validateWebMountOAuthApplication, canonicalWebMountOAuthBinding,
  buildWebMountAuthorizationUrl, buildWebMountTokenRequest, parseWebMountTokenResponse,
  webMountOAuthAllowsApiOrigin,
} from './chat/webmount/oauth.ts';
export type {
  WebMountPkceChallenge, WebMountTokenGrant, WebMountTokenRequestSpec,
} from './chat/webmount/oauth.ts';
export {
  parseWebMountHar, webMountHarTemplates, webMountReplayAllowed,
  WEBMOUNT_HAR_MAX_BYTES, WEBMOUNT_HAR_MAX_ENTRIES,
} from './chat/webmount/har.ts';
export {
  WEBMOUNT_READONLY_SITE_PROFILES, webMountSiteProfile, webMountSiteMatchesUrl,
  buildWebMountSiteAdapterScript,
  WEBMOUNT_SITE_ADAPTER_DEFAULT_LIMIT, WEBMOUNT_SITE_ADAPTER_MAX_LIMIT,
} from './chat/webmount/profiles.ts';
export type { WebMountSiteProfile, WebMountSiteField } from './chat/webmount/profiles.ts';
export {
  webMountOriginOf, webMountRedactedDisplayUrl, isWebMountAbsoluteHttpUrl,
  isWebMountMutatingReplayUrl,
} from './chat/webmount/url.ts';
export {
  createWebMountGoalTool, createWebMountGoalAdapter, webMountGoalPendingPart,
  recoverInterruptedWebMountGoals, buildWebMountGoalCandidates,
  webMountGoalRequestHash, webMountGoalRequestHashJson,
} from './chat/webmount/goal.ts';
export type { WebMountGoalCandidate, WebMountGoalHostPorts } from './chat/webmount/goal.ts';
export {
  parseWebMountGetRequest, buildWebMountGetScript, buildWebMountVisualSnapshotScript,
  buildWebMountFindRefScript, planWebMountAct, buildWebMountActStepArgs, webMountActPlainWaitMs,
  webMountActStepMutates, webMountActStepTarget, classifyWebMountStepOutput, webMountTargetSelector,
  parseWebMountCookieNames, webMountCookieExpiryValues, webMountClearTargets,
  webMountRedactCredentials, webMountPngSize, webMountVisualReadSystemPrompt, webMountVisualReadUserText,
  webMountJsonLiteral, webMountActApprovalClass, webMountActHasTap, webMountActHasTapText,
  WEBMOUNT_ACT_MAX_STEPS, WEBMOUNT_VISUAL_READ_DEFAULT_QUESTION, WEBMOUNT_VISUAL_READ_MAX_QUESTION,
  WEBMOUNT_VISUAL_READ_MAX_ANALYSIS,
  checkWebMountActSnapshot, webMountActNeedsSnapshot, webMountActStepChangesPage, webMountActTapSelector,
  webMountThrownErrorCode, webMountVisionTargetSize, webMountWwwTwin,
  WEBMOUNT_VISION_MAX_EDGE, WEBMOUNT_FIND_REF_BASE,
} from './chat/webmount/parity.ts';
export type {
  WebMountActPlan, WebMountActStep, WebMountClearTargets, WebMountGetRequest, WebMountImageSize,
  WebMountRedaction, WebMountStepOutcome, WebMountActApprovalClass,
  WebMountActSnapshotCheck, WebMountVisionScale,
} from './chat/webmount/parity.ts';
export type {
  WebMountDocumentToken, WebMountElement, WebMountObservation,
  WebMountOAuthApplication, WebMountOAuthApplicationDraft, WebMountOAuthState, WebMountOAuthStatus,
  WebMountHarArchive, WebMountReplayTemplate, WebMountNetworkSummary,
  WebMountSiteAdapterResult, WebMountGoalRequest, WebMountGoalDecision, WebMountGoalCheckpoint,
} from './chat/webmount/models.ts';
export { FeishuDocsClient, FEISHU_APP_ID_KEY, FEISHU_APP_SECRET_KEY } from './chat/feishu_docs_client.ts';
export type { FeishuDocsTokenStore, FeishuDocsClientDependencies } from './chat/feishu_docs_client.ts';
export {
  mergeContinueCandidates, continueStatusText, STATUS_RANK, SOURCE_LABEL,
} from './chat/continue_candidate.ts';
export type { ContinueCandidate, ContinueRoute, ContinueSourceKind, ContinueStatus } from './chat/continue_candidate.ts';
export { buildHealthSummary, healthSummaryToolJson } from './chat/health_summary.ts';
export type { HealthMetricRecord, HealthDailySummary, HealthWeeklySummary, HealthSummary, HealthRecordType } from './chat/health_summary.ts';
export {
  CLOUD_HEALTH_DETAIL_DOMAINS, CLOUD_HEALTH_SUMMARY_MAX_DAYS, CLOUD_HEALTH_SUMMARY_DEFAULT_DAYS,
  CLOUD_HEALTH_DETAIL_MAX_SPAN_DAYS, CLOUD_HEALTH_DETAIL_DEFAULT_LIMIT, CLOUD_HEALTH_DETAIL_MAX_LIMIT,
  isValidHealthDetailDomain, isValidHealthDateString, clampHealthDetailDateRange,
  buildCloudHealthSummaryPath, buildCloudHealthDetailPath, createCloudHealthTools,
} from './chat/cloud_health_sync.ts';
export type {
  CloudHealthDetailDomain, CloudHealthSummaryQuery, CloudHealthDetailQuery, CloudHealthReadPort,
} from './chat/cloud_health_sync.ts';

// Claude(D-044):请求构建 + 解析 + API 组装
// (SYSTEM_PROMPT_CACHE_* 常量由 context_assembly 导出,claude_request 复用)
export {
  buildClaudeMessageRequest, buildClaudeMessages, insertMessagesCacheControl,
  toClaudeContentBlock, toClaudeToolUseBlock, toClaudeToolResultBlock,
} from './chat/claude_request.ts';
export type {
  ClaudeEncodedImage, ClaudeImageEncoder, BuildClaudeMessageRequestInput,
} from './chat/claude_request.ts';
export {
  parseClaudeMessage, parseClaudeTokenUsage, parseClaudeResponseBody,
  parseClaudeStreamEvent,
} from './chat/claude_parse.ts';
export type { ClaudeStreamEventResult } from './chat/claude_parse.ts';
export {
  createClaudeChatApi, asClaudeChatStreamProvider, ANTHROPIC_VERSION,
} from './chat/claude_chat_api.ts';
export type { ClaudeChatApiDeps } from './chat/claude_chat_api.ts';

// Google(D-045):请求构建 + 解析 + API 组装
export {
  buildGoogleCompletionRequestBody, buildGoogleContents, toGooglePart,
  toGoogleFunctionCallPart, toGoogleFunctionResponsePart,
  removeJsonElements, isGemini3Series, isGemini25Pro, commonRoleToGoogleRole,
} from './chat/google_request.ts';
export type {
  GoogleImageEncoder, GoogleEncodedImage, BuildGoogleCompletionRequestInput,
} from './chat/google_request.ts';
export {
  parseGoogleMessagePart, parseGoogleMessage, parseGoogleUsageMeta,
  parseGoogleResponseBody, parseGoogleStreamEventData,
  createGoogleStreamToolIdAllocator, googleRoleToCommonRole,
  parseSearchGroundingMetadata,
} from './chat/google_parse.ts';
export type { GoogleToolIdAllocator } from './chat/google_parse.ts';
export {
  createGoogleChatApi, asGoogleChatStreamProvider,
} from './chat/google_chat_api.ts';
export type { GoogleChatApiDeps } from './chat/google_chat_api.ts';

export {
  makeAssistant, patchAssistant, makeAssistantRegex, reasoningLevelForModel,
  withReasoningLevelForModel,
} from './chat/assistant.ts';
export type {
  Assistant, AssistantRegex, AssistantAffectScope, Avatar,
  LocalToolOption, MainAgentToolProfile, CustomHeader,
} from './chat/assistant.ts';

// M2.1:模型感知推理档位段集(ModelList.kt:1097-1133)
export { reasoningLevelsForModel } from './chat/reasoning_levels.ts';
export type { ReasoningLevelOption } from './chat/reasoning_levels.ts';

// 模型默认参数注册表（前沿模型与国产开源模型：多模态、上下文窗口、推理/工具能力）
export {
  resolveModelDefaults, resolveModelInputModalities, resolveModelOutputModalities,
  resolveModelAbilities, resolveModelContextWindow, resolveEffectiveModelContextWindow,
} from './chat/model_registry.ts';
export type { ModelRegistryDefaults } from './chat/model_registry.ts';

// M2.3:代码块语法高亮(HighlightCodeBlock.kt)
export { highlightCode, tokenizeCode, HIGHLIGHT_COLORS } from './chat/code_highlight.ts';
export type { HighlightToken, HighlightTokenType } from './chat/code_highlight.ts';

// G1-S4:@mention 角色逻辑(MentionRoles.kt + ChatInputComposers.kt mention 段)
export {
  buildMentionRoleItems, filterMentionRoleItems,
  detectMentionContext, replaceMention,
} from './chat/mention_roles.ts';
export type { MentionRoleItem, MentionRoleKind, MentionContext } from './chat/mention_roles.ts';

// Phase 3:Markdown 增量解析缓存(精确 + 前缀/增量,代码围栏/表格边界安全回退)
export {
  MarkdownCache,
  markdownCacheKey,
  markdownPrefixReuseSafe,
  MARKDOWN_CACHE_MAX_ENTRIES,
  MARKDOWN_CACHE_MAX_CHARS,
} from './chat/markdown_cache.ts';
export type {
  MarkdownCacheEntry, MarkdownCacheResult, MarkdownCacheStats,
} from './chat/markdown_cache.ts';

// G3-S1:显示偏好设置(PreferencesStore.kt:315-355)
export {
  makeDisplaySetting, loadDisplaySetting, saveDisplaySetting, DISPLAY_SETTING_KEY,
} from './chat/display_setting.ts';
export type { DisplaySetting } from './chat/display_setting.ts';

export {
  serializeAssistant, parseAssistant, serializeAssistantList, parseAssistantList,
} from './chat/assistant_serialize.ts';

export {
  createMemoryKeyValueStore, saveAssistants, loadAssistants, ASSISTANTS_KEY,
  saveProviders, loadProviders, PROVIDERS_KEY,
  saveMcpServers, loadMcpServers, MCP_SERVERS_KEY,
} from './chat/kv_store.ts';
export type { KeyValueStore, MemoryKeyValueStore } from './chat/kv_store.ts';

// 静息凭据边界:providers blob 落盘前剥离 apiKey/privateKey,读取后回填
// (设备端 adapter 调用;D-016/D-017 存储形态由 adapter 决定)
export {
  sealSecretFields, migrateSecretFields, openSecretFields, stripSecretFields,
  blobHasInlineSecrets, pruneNamespace, sealScalarSecret, openScalarSecret,
  isRedactedSecretPlaceholder, SECRET_RECOVERY_NOTICE_KEY,
} from './chat/secret_fields_blob.ts';
export type { SecretField, SecretFieldStore } from './chat/secret_fields_blob.ts';

// D-116:MCP 配置模型/线格式/导入解析器(McpConfig.kt+McpStatus.kt+McpImportParser.kt)
export {
  makeMcpCommonOptions, makeMcpTool, makeMcpSseServer, makeMcpStreamableHttpServer,
  cloneMcpServerConfig,
  MCP_STATUS_IDLE, MCP_STATUS_CONNECTING, MCP_STATUS_CONNECTED,
  mcpStatusReconnecting, mcpStatusError,
} from './chat/mcp_config.ts';
export type {
  McpCommonOptions, McpTool, McpServerConfig, McpSseServerConfig,
  McpStreamableHttpServerConfig, McpServerKind, McpStatus,
} from './chat/mcp_config.ts';
export {
  serializeMcpServerConfigList, parseMcpServerConfigList,
} from './chat/mcp_config_serialize.ts';
export { parseMcpServersFromJson } from './chat/mcp_import.ts';

// D-117:MCP JSON-RPC client 核(kotlin-sdk 0.8.4 Protocol/Client 使用面子集)
export {
  McpClient, McpError, McpTimeoutError,
  JSONRPC_VERSION, MCP_LATEST_PROTOCOL_VERSION, MCP_SUPPORTED_PROTOCOL_VERSIONS,
  MCP_DEFAULT_REQUEST_TIMEOUT_MS,
  MCP_ERROR_CONNECTION_CLOSED, MCP_ERROR_REQUEST_TIMEOUT, MCP_ERROR_METHOD_NOT_FOUND,
} from './chat/mcp_protocol.ts';
export type {
  McpTransport, McpClientInfo, McpContentBlock, McpCallToolResult, McpServerTool,
} from './chat/mcp_protocol.ts';

// D-118:MCP 两 transport(SseClientTransport/StreamableHttpClientTransport 全文)
export {
  McpSseClientTransport, McpStreamableHttpTransport,
  StreamableHttpError, McpSseOpenError,
} from './chat/mcp_transports.ts';
export type {
  McpHttpPort, McpHttpResponse, McpSseEvent, McpSseStream,
  McpPostStreamResponse, McpSseLineStream,
} from './chat/mcp_transports.ts';

// D-119:McpManager 全文(生命周期/sync 合并/退避重连/callTool×2)
export {
  McpManager, mcpCalculateBackoffDelay, base64Decode,
  MCP_MAX_RECONNECT_ATTEMPTS, MCP_BASE_RECONNECT_DELAY_MS, MCP_MAX_RECONNECT_DELAY_MS,
} from './chat/mcp_manager.ts';
export type {
  McpSettingsPort, McpFilesPort, McpManagerDeps, McpMessagePart,
} from './chat/mcp_manager.ts';

// D-120:MCP 工具桥接(管理三件 + createRunTools mcp__ 组)
export {
  createMcpManagementTools, createMcpServerTools,
  mcpArgumentsObject, mcpStatusToString, mcpImportKey, toolOutputPreview,
} from './chat/mcp_tools.ts';
export type {
  McpManagementToolsDeps, McpServerToolsDeps, McpToolActivityPort, McpSkillManagerPort,
} from './chat/mcp_tools.ts';

// D-123:skills 子系统域层(SkillManager.kt/SkillPaths.kt/SkillsTools.kt 全文;
//   mcp_import_from_skill 并入 mcp_tools.ts)
export {
  SkillManager, makeSkillMetadata, skillParseFrontmatter, skillEnsureDescription,
  skillResolveDescription, skillIsPlaceholderDescription, skillExtractBody,
  resolveSkillDirPath, resolveSkillFilePath, isLikelyTextSkillFile,
  canonicalSkillFileName, buildSkillMobileRuntimePrompt, createSkillTools,
  collectSkillFilesFromDirectory, collectWorkspaceSkillFiles, unzipSkillFiles,
  MAX_SKILL_FILE_BYTES,
} from './chat/skills.ts';
export type {
  SkillMetadata, SkillScanIssue, SkillFilePort, SkillDirEntry, SkillManagerDeps,
  SkillWorkspacePort, SkillWorkspaceEntry, CreateSkillToolsDeps, BuiltinSkillAssetPort,
} from './chat/skills.ts';

// D-124:workspace 子系统域层(WorkspaceManager.kt/WorkspacePaths.kt/
//   WorkspaceTools.kt/ToolJson.kt 全文;SAF → POSIX 镜像,
//   configured 恒 true 登记偏差)
export {
  PosixWorkspaceManager, normalizeWorkspacePath, joinWorkspacePath,
  textMimeTypeForPath, toolInputString, toolInputRequiredString, toolInputBoolean,
  toolInputInt, normalizeFileReadMaxChars, buildFileReadJson,
  workspaceActivityInputPreview, createWorkspaceTools,
  FILE_READ_DEFAULT_MAX_CHARS, FILE_READ_HARD_MAX_CHARS,
} from './chat/workspace.ts';
export type {
  WorkspaceEntry, WorkspaceEditResult, WorkspaceSearchResult,
  WorkspaceFsEntry, WorkspaceFsPort, PosixWorkspaceManagerDeps,
} from './chat/workspace.ts';

// D-125:workspace artifact 十一件(WorkspaceArtifactTools.kt 全文;
//   pdf 两件平台阻断显式抛错登记;ExternalFileTools 留 P1)
export {
  createWorkspaceArtifactTools, requireHttpUrl, fileNameFromUrl, safeFileName,
  safeBaseName, mimeFromName, gunzipSplit, safeArchiveTarget, archiveTypeOf,
  crc32, buildZipBytes, dosTimeDate, stripXml, parseXlsxText, artifactScaleDims,
  OFFICE_UNSUPPORTED, PDF_BLOCKED_MESSAGE,
  MAX_HTTP_BODY_BYTES, MAX_DOWNLOAD_BYTES, MAX_ARCHIVE_BYTES,
  MAX_ARCHIVE_ENTRY_BYTES, MAX_IMAGE_BYTES, MAX_WORKSPACE_TEMP_FILE_BYTES,
} from './chat/workspace_artifacts.ts';
export type {
  ArtifactHttpRequest, ArtifactHttpResponse, ArtifactHttpPort,
  ArtifactImageInfo, ArtifactImagePort, DeflateRawPort,
  WorkspaceArtifactToolsDeps, ArchiveType, ZipWriteEntry, ArtifactScaleResult,
} from './chat/workspace_artifacts.ts';

export {
  makeProviderModel, makeBalanceOption,
  makeProviderSettingOpenAIVariant, makeProviderSettingGoogle, makeProviderSettingClaude,
  openAIBrandAvailableAuthModes, openAIAuthModeFixedBaseUrl, googleAuthModeFixedBaseUrl,
  hasUsableAuth, copyProviderSettingWithModels, findProviderForModel,
} from './chat/provider_settings.ts';
export type {
  ProviderModel, BalanceOption, ProviderSetting, ProviderSettingOpenAIVariant,
  ProviderSettingGoogle, ProviderSettingClaude, ModelType, ModalityFull, BuiltInTools,
  GoogleAuthMode,
} from './chat/provider_settings.ts';

export {
  serializeProviderSetting, parseProviderSetting,
  serializeProviderSettingList, parseProviderSettingList,
} from './chat/provider_settings_serialize.ts';
export { providerFromImportJson } from './chat/provider_import.ts';
export { providerBalanceRequestIdentity } from './chat/provider_balance.ts';

// D-133:TopModelMenu 顶部模型快速切换菜单的数据装配纯逻辑
//   (Android feature/ui/components/ai/TopModelMenu.kt)
export { buildTopModelMenuGroups } from './chat/top_model_menu.ts';
export type { TopModelMenuModel, TopModelMenuGroup } from './chat/top_model_menu.ts';

export {
  SYSTEM_PROMPT_CACHE_CONTROL_METADATA, SYSTEM_PROMPT_CACHE_DISABLED, SYSTEM_PROMPT_CACHE_EPHEMERAL,
  buildStaticSystemPromptParts, buildToolSystemPrompt, assembleInternalMessages,
  defaultReasoningLevelForModel, resolveSessionDefaults, mergeCustomParams,
  toChatModel, seedConversationWithPresets,
} from './chat/context_assembly.ts';
export {
  TOOL_IMAGE_KEEP_RECENT, SCREEN_OR_VOICE_TOOL_IMAGE_KEEP_RECENT,
  TOOL_IMAGE_PLACEHOLDER_PREFIX, MISSING_TOOL_IMAGE_TEXT,
  isScreenOrVisualControlToolName, resolveToolImageKeepRecent,
  toolImagePlaceholderText, applyToolImageRequestBudget, applyUserMediaRequestBudget, countToolImageParts,
} from './chat/tool_image_budget.ts';
export type {
  AssembleInternalInput, SessionGroupDefault, ResolvedSessionDefaults, MergedCustomParams,
} from './chat/context_assembly.ts';

// ===== D-065:搜索 SDK 核心(SearchService.kt + KeyRoulette.kt) =====
export type {
  SearchCommonOptions, SearchResult, SearchResultItem,
  ScrapedResult, ScrapedResultUrl, ScrapedResultMetadata,
  SearchServiceOptions, SearchServiceOptionsType,
  BingLocalOptions, ZhipuOptions, TavilyOptions, ExaOptions, SearXNGOptions,
  LinkUpOptions, BraveOptions, SerperOptions, SerpApiOptions, MetasoOptions,
  OllamaOptions, PerplexityOptions, FirecrawlOptions, JinaOptions, BochaOptions,
  AmberAgentSearchOptions, GrokOptions,
  SearchService, SearchSdkRuntime, KeyRoulette, LruKeyRouletteStore,
} from './search/search_service.ts';
export {
  DEFAULT_SEARCH_COMMON_OPTIONS, MAX_SEARCH_RESULTS, SEARCH_SERVICE_TYPES, GROK_DEFAULT_SYSTEM_PROMPT,
  DEFAULT_SEARCH_SERVICE_OPTIONS,
  makeSearchServiceOptions, searchServiceOptionsToJson, searchServiceOptionsFromJson,
  searchResultToJson, scrapedResultToJson,
  initSearchSdk, searchSdkRuntime,
  createDefaultKeyRoulette, createLruKeyRoulette,
} from './search/search_service.ts';

// ===== D-066:免费/内置搜索源(JSON 协议三件 + URL 编解码) =====
export { javaUrlEncodeForm, javaUrlDecodeForm, buildQuery } from './search/url_codec.ts';
export { wikipediaSearch } from './search/wikipedia_service.ts';
export { hackerNewsSearch } from './search/hackernews_service.ts';
export { jinaSearchService } from './search/jina_service.ts';

// ===== D-067:mini-DOM + HTML 抓取源(Bing/DuckDuckGo) =====
export type { HtmlElement, HtmlDocument } from './search/html_dom.ts';
export {
  parseHtml, select, selectFirst, elementText, attr, hasClass,
  parentsOf, parentOf, nextElementSiblingOf,
} from './search/html_dom.ts';
export { bingSearchService } from './search/bing_service.ts';
export { duckDuckGoSearch } from './search/duckduckgo_service.ts';

// ===== D-068a:需 key 搜索源批次 A(AmberAgent/Ollama/Serper/SerpAPI/智谱) =====
export { amberAgentSearchService } from './search/amberagent_service.ts';
export { ollamaSearchService } from './search/ollama_service.ts';
export { serperSearchService } from './search/serper_service.ts';
export { serpApiSearchService } from './search/serpapi_service.ts';
export { zhipuSearchService } from './search/zhipu_service.ts';

// ===== D-068b:需 key 搜索源批次 B(Brave/秘塔/LinkUp/Perplexity/Exa) =====
export { braveSearchService } from './search/brave_service.ts';
export { metasoSearchService } from './search/metaso_service.ts';
export { linkUpService } from './search/linkup_service.ts';
export { perplexitySearchService } from './search/perplexity_service.ts';
export { exaSearchService } from './search/exa_service.ts';

// ===== D-068c:需 key 搜索源批次 C(Tavily/博查/SearXNG/Grok/Firecrawl)+ getService 分派 =====
export { tavilySearchService } from './search/tavily_service.ts';
export { bochaSearchService } from './search/bocha_service.ts';
export { searXNGService } from './search/searxng_service.ts';
export { grokSearchService } from './search/grok_service.ts';
export { firecrawlSearchService } from './search/firecrawl_service.ts';
export { getSearchService } from './search/service_registry.ts';

// ===== D-069:搜索聚合器 + 编排器(变体查询/内置源/webview 兜底) =====
export type { SearchSettings, SearchExecutor, SearchSourceResult, AggregatorDeps } from './search/search_aggregator.ts';
export {
  enabledServices, buildServiceParams, canonicalizeUrl, normalizedTitle, searchAggregatorSearch,
} from './search/search_aggregator.ts';
export type {
  OrchestratorSource, SourceSearchRequest, SourceSearchResult,
  OrchestratorSearchExecutor, OrchestratorDeps,
} from './search/search_orchestrator.ts';
export {
  buildSources, buildQueryVariants, orchestratorCanonicalizeUrl,
  searchOrchestratorSearch, searchOrchestratorStatus, searchOrchestratorExplain,
} from './search/search_orchestrator.ts';
// 免费网页引擎(DDG/Brave/Bing/360/夸克 + Wikipedia/HN)+ 验证码熔断;深度阅读预抓复用
export type { FreeEngineId } from './search/free_web_engines.ts';
export {
  FREE_ENGINE_NAMES, FREE_WEB_ENGINE_IDS, runFreeEngine, looksTechnicalQuery, freeEngineCoolingDown,
} from './search/free_web_engines.ts';

// ===== D-070:搜索工具组 + 搜索偏好持久化 + entry 接线面 =====
export {
  SEARCH_PREFS_KEYS, defaultSearchPrefs, loadSearchPrefs, saveSearchPrefs, updateSearchPrefs,
  initializeDeepReadSearchPrefs,
} from './search/search_prefs.ts';
export { createDeepReadSearchProviders } from './search/deepread_search_registry.ts';
export type { DeepReadSearchGoogle, DeepReadSearchProviderDependencies } from './search/deepread_search_registry.ts';
export { createSearchTools } from './search/search_tools.ts';

// ===== D-071a:视觉兜底(分类器/缓存/OcrTransformer/生成接线) =====
export {
  ImageEncodingError, VisualRecognitionError, hasImageParts,
  shouldFallbackToVisionRecognition, resolveVisionRecognitionPrompt,
  DEFAULT_VISION_RECOGNITION_PROMPT, DEFAULT_OCR_PROMPT, javaStringHashCode,
  runWithVisionFallback, VISION_FALLBACK_STATUS,
} from './chat/vision_fallback.ts';
export type { VisionFallbackHook } from './chat/vision_fallback.ts';
export { createVisionCache } from './chat/vision_cache.ts';
export type { VisionCache, VisionCacheFileStore } from './chat/vision_cache.ts';
export { createOcrTransformer, performImageRecognition } from './chat/ocr_transformer.ts';
export type { OcrTransformerDeps } from './chat/ocr_transformer.ts';

// ===== D-112:文档解析(DocxParser.kt 全文;XmlPull/ZIP 端口) =====
export { parseDocxDocumentXml, parseDocxFromZip } from './chat/docx_parser.ts';
export type {
  XmlPullEvent, XmlPullFactory, XmlPullPort, ZipEntryTextProvider,
} from './chat/xml_pull.ts';

// ===== D-113:ZIP 读取(中央目录序)+ PptxParser 全文 =====
export {
  extractZipEntryData, readZipEntries, readZipEntryBytes, readZipEntryText,
} from './chat/zip_archive.ts';
export type { InflateRawPort, ZipEntryRecord } from './chat/zip_archive.ts';
export { parsePptxFromZip, parsePptxNotesXml, parsePptxSlideXml } from './chat/pptx_parser.ts';

// ===== D-114:EpubParser 全文 =====
export {
  parseEpubContainerXml, parseEpubFromZip, parseEpubOpfXml, parseEpubXhtml,
} from './chat/epub_parser.ts';

// ===== D-111:视觉健康探测 + 图片附件发送守卫 =====
//   (VisionModelHealthChecker.kt / ImageAttachmentValidator.kt 全文)
export {
  checkingVisionModelHealth, isVisionHealthAvailable, probeVisionModelHealth,
  VISION_PROBE_SYSTEM_PROMPT, VISION_PROBE_TINY_PNG, VISION_PROBE_USER_TEXT,
} from './chat/vision_health.ts';
export type { VisionModelHealth, VisionModelHealthKind, VisionProbeDeps } from './chat/vision_health.ts';
export {
  checkingImageAttachment, firstImageBlockingIssue, firstImageBlockingIssueForSend, firstMediaBlockingIssue,
  imageAttachmentBlocksSend, inspectImageAttachment, MAX_IMAGES_PER_MESSAGE,
  readableImageError,
} from './chat/image_attachment_guard.ts';
export type {
  ImageAttachmentStatus, ImageAttachmentStatusKind, ImageEncodeCheck, ImageGuardSettings, MediaReadCheck,
} from './chat/image_attachment_guard.ts';
export {
  MAX_LOCAL_MEDIA_BYTES, MAX_CLOUD_MEDIA_BYTES, MAX_MEDIA_ATTACHMENTS_PER_MESSAGE,
  KEEP_RECENT_MEDIA_USER_TURNS, stripDataUrlPrefix, estimateDataUrlDecodedBytes,
  formatMediaSizeMb, formatMediaFileSize, formatDurationClock,
  mediaPartFileName, mediaPartDurationSeconds, mediaPartFileSizeBytes,
  normalizeAudioFormat, isOpenAIOfficialAudioFormat,
  formatHistoricalMediaPlaceholder, formatEarlierMediaPlaceholder,
  estimateVideoTokens, estimateAudioTokens,
} from './chat/media_attachment_utils.ts';
export type { DecodedDataUrlParts } from './chat/media_attachment_utils.ts';

// ===== D-072:时间提醒注入(TimeReminderTransformer.kt 全文) =====
export {
  TIME_GAP_THRESHOLD_SECONDS, applyTimeReminder, createTimeReminderTransformer,
  applyCurrentTimePerTurn, createCurrentTimePerTurnTransformer, localTimezoneLabel,
  formatGap, javaLocalDateTimeString, dayOfWeekFullName,
  DAY_OF_WEEK_FULL_EN, DAY_OF_WEEK_FULL_ZH,
} from './chat/time_reminder_transformer.ts';
export type {
  TimeReminderDeps, TimeReminderFormatters, CurrentTimeTurnDeps,
} from './chat/time_reminder_transformer.ts';

// ===== D-073:占位符替换(PlaceholderTransformer.kt 全文) =====
export {
  PLACEHOLDER_KEYS, createPlaceholderTransformer, replaceAllIgnoreCase,
  replacePlaceholders, resolvePlaceholderValue,
} from './chat/placeholder_transformer.ts';
export type { PlaceholderValues } from './chat/placeholder_transformer.ts';

// ===== D-074:文档内联 prompt(DocumentAsPromptTransformer.kt 全文) =====
export {
  MAX_INLINE_FILE_BYTES, MAX_INLINE_TEXT_CHARS, buildDocumentPrompt,
  createDocumentTransformer, isLikelyTextFile, readDocumentContent,
} from './chat/document_transformer.ts';
export type {
  DocumentFileHandle, DocumentReaderDeps,
} from './chat/document_transformer.ts';

// ===== D-077b:Recent Chats 动态块(GenerationPrompts.kt:219-241) =====
export {
  RECENT_CHATS_PROMPT_LIMIT, buildRecentChatsPrompt, prettyPrintRecentChatsJson,
} from './chat/recent_chats_prompt.ts';
export type { RecentChatItem } from './chat/recent_chats_prompt.ts';

// ===== D-076:base64 图片落盘(Base64ImageToLocalFileTransformer.kt + FilesManager.kt:183-265) =====
export {
  FILE_FOLDER_UPLOAD, MAX_CHAT_ATTACHMENT_BYTES,
  convertBase64ImagePartToLocalFile, createBase64ImageToLocalFileTransformer,
  decodeBase64, extractBase64Payload, isDataImageUrl,
} from './chat/base64_image_transformer.ts';
export type { Base64ImageDeps } from './chat/base64_image_transformer.ts';

// ===== D-079a:图片压缩纯函数(FileEncoder.kt:14-30,53-66,236-303) =====
// PixelMap 解码/EXIF 归一化在 entry(ImageKit),HAR 只承载无平台依赖的部分。
export {
  AVIF_BRANDS, COMPRESS_JPEG_QUALITY, COMPRESS_MAX_DIMENSION, MAX_PICKER_IMAGE_BYTES,
  assertPickerImageSize, HEIF_BRANDS,
  SUPPORTED_IMAGE_TYPES,
  EXIF_ORIENTATION_FLIP_HORIZONTAL, EXIF_ORIENTATION_FLIP_VERTICAL,
  EXIF_ORIENTATION_NORMAL, EXIF_ORIENTATION_ROTATE_180, EXIF_ORIENTATION_ROTATE_270,
  EXIF_ORIENTATION_ROTATE_90, EXIF_ORIENTATION_TRANSPOSE, EXIF_ORIENTATION_TRANSVERSE,
  EXIF_ORIENTATION_UNDEFINED,
  calculateInSampleSize, guessImageMimeType, mapExifOrientationToTransform,
} from './chat/image_compress.ts';
export type { ExifTransformType } from './chat/image_compress.ts';

// ===== D-082:工具画像过滤(ToolProfileFilter.kt 全文 + ToolRegistry.kt:424-457) =====
export {
  PROFILE_CODING_CATEGORIES, PROFILE_MINIMAL_TOOLS, PROFILE_MOBILE_CONTROL_CATEGORIES,
  PROFILE_WEB_READ_TOOLS, PROFILE_WORKSPACE_READ_TOOLS,
  filterToolProfile,
} from './chat/tool_profile_filter.ts';
export type { ToolProfileFilterResult } from './chat/tool_profile_filter.ts';

// Memory capability public surface.
export * from './public/memory.ts';
export {
  AGENT_SOUL_STORAGE_KEY, DEFAULT_AGENT_SOUL_NAME, MAX_AGENT_SOUL_HISTORY,
  MAX_AGENT_SOUL_NAME_CHARS, MAX_AGENT_SOUL_TAGLINE_CHARS, MAX_AGENT_SOUL_MARKDOWN_CHARS,
  MAX_AGENT_SOUL_USER_ADDRESSING_CHARS, MAX_AGENT_SOUL_AVATAR_PRESET_CHARS,
  AGENT_SOUL_GET_TOOL_NAME, AGENT_SOUL_UPDATE_TOOL_NAME,
  normalizeAgentSoulDisplayName, normalizeAgentSoulTagline, normalizeAgentSoulMarkdown,
  normalizeAgentSoulUserAddressing, normalizeAgentSoulAvatarPresetId,
  computeIsAgentSoulDefault, defaultAgentSoulState, cloneAgentSoulState,
  parseAgentSoulState, serializeAgentSoulState, AgentSoulStore, createAgentSoulCoreTools,
} from './chat/agent_soul.ts';
export type {
  AgentSoulConflictReason, AgentSoulDraft, AgentSoulHistoryEntry,
  RemoteAgentSoulHistoryEntry, RemoteAgentSoulPayload, AgentSoulState,
  AgentSoulUpdatePatch, AgentSoulMutationResult, AgentSoulRemoteApplyResult,
  AgentSoulCoreToolsDeps,
} from './chat/agent_soul.ts';
export {
  buildAgentSoulPrompt, buildAgentPersonaPrompt,
  DEFAULT_AGENT_SOUL_MARKDOWN, AGENT_SOUL_SELF_SHAPING_RULE,
} from './chat/agent_soul_prompt.ts';
export {
  UNTRUSTED_INPUT_TAG_RE,
  isUntrustedTaintSourceTool,
  isTaintProtectedSinkTool,
  collectTurnTaintSourcesFromMessages,
  formatTaintGateReason,
} from './chat/taint_gate.ts';
export {
  DEFAULT_PROMPT_RENDERER_VERSION, normalizePromptRendererVersion, MANIFEST_REVISION,
  IMMEDIATE_ACK_CONTRACT_VERSION, IMMEDIATE_ACK_HOST_NOTICE, IMMEDIATE_ACK_CONTRACT,
  HOST_CORE_DISCIPLINE, DEFAULT_PERSONA_SOUL, OPERATING_GUIDE,
  DELEGATION_MODULE, VOICE_BOUNDARY_MODULE, SOUL_PROMPT_V2_CATALOG, renderOperatingGuideV2,
} from './chat/soul_prompt_v2.ts';
export type {
  PromptRendererVersion, SoulPromptV2CatalogEntry,
} from './chat/soul_prompt_v2.ts';
export {
  HARMONY_FROZEN_FACTORY_SOUL_V3_CURRENT, HARMONY_FROZEN_FACTORY_SOUL_V2_PRE_P01,
  HARMONY_FROZEN_FACTORY_SOUL_V1_ANDROID_PORT, HARMONY_FROZEN_FACTORY_SOUL_SNAPSHOTS,
  normalizeSoulSnapshotForExactMatch, matchFrozenFactoryAgentSoulSnapshotId,
  isFactoryDefaultAgentSoulMarkdown, resolveAgentSoulMarkdownReadOnly,
  resolveVoiceSoulMarkdownReadOnly, isAgentSoulPersonaDefaultReadOnly,
} from './chat/agent_soul_defaults.ts';
export type {
  FrozenFactorySoulSnapshot, AgentSoulMarkdownKind, ResolvedAgentSoulMarkdown,
} from './chat/agent_soul_defaults.ts';

// ===== D-086:FilesRepository 跟踪(managed_files) =====
export {
  createFilesRepository, deleteChatFiles, makeManagedFileEntity, trackUploadFile,
  conversationFileUris, removedFileUris,
  FILE_FOLDERS_CHAT_IMAGES, FILE_FOLDERS_IMAGES, FILE_FOLDERS_SKILLS, FILE_FOLDERS_UPLOAD,
} from './chat/managed_files.ts';
export type {
  DeleteChatFilesDeps, FilesRepository, ManagedFileDaoPort, ManagedFileEntity,
} from './chat/managed_files.ts';

// ===== D-087:任务模型解析链(worker/daydream/title/suggestion/compress) =====
export {
  decodeTaskModelReference, encodeTaskModelReference, taskModelReferenceId,
  taskModelReferenceFromId, findTaskProviderModel,
} from './chat/task_model_reference.ts';
export type {
  TaskModelPair, TaskModelAutoReference, TaskModelLegacyReference,
  TaskModelFixedReference, TaskModelReference, TaskProviderModel,
} from './chat/task_model_reference.ts';
export {
  daydreamModelCandidates, memoryWorkerModelCandidates, pickDaydreamModelId,
  pickMemoryWorkerModelId, DEFAULT_AUTO_MODEL_ID, DEFAULT_TASK_MODEL_WORKER_GATE,
  daydreamModelReferences, memoryWorkerModelReferences,
} from './chat/task_model.ts';
export type { TaskModelWorkerGate } from './chat/task_model.ts';

// D-122:AgentToolActivityStore + 沙盒活动时间线(AgentToolActivityStore.kt/
//   AgentRuntimeModels.kt/ChatPage.kt:1166-1470;ToolFailure.kt 复用
//   tool_dispatcher D-056 既有移植,不重复导出)
export {
  AgentToolActivityStore, makeSandboxActivityUiState, compactSandboxText,
  currentRunMessages, isSandboxActivityTool, sandboxActivityTools, toolOutputText,
  toolOutputJson, toolActivityStatus, indicatesFailure, toolActivityOutputTail,
  toolSandboxTitle, toolSandboxInputPreview, toolDefaultRuntime,
  toolDefaultWorkspace, deriveSandboxActivities, mergeSandboxTimeline,
  idleSandboxActivity, withStepProgress, isActiveOperation,
  ACTIVITY_MAX_INPUT_PREVIEW_CHARS, ACTIVITY_MAX_OUTPUT_TAIL_CHARS,
  MAX_SANDBOX_TIMELINE_ITEMS, MAX_SANDBOX_OUTPUT_TAIL_CHARS,
  MAX_SANDBOX_JSON_PARSE_CHARS, toolStaticDisplayTitle, toolDisplayTitle,
} from './chat/tool_activity.ts';
export type {
  ToolActivityStatus, SandboxActivityUiState, SandboxActivityUiStateOpts,
} from './chat/tool_activity.ts';
export {
  buildToolApprovalSummary, buildToolHumanDetail, humanToolTitle,
  registerCrossDeviceNameResolver, resolveCrossDeviceDisplayName, humanRemoteSubToolAction,
  toolStaticLabel, toolInputDisplayTitle, modelSlotLabel, modelSlotActionTitle,
  isDestructiveTool, formatApprovalTime, formatDurationSeconds, wmActStepsText,
} from './chat/tool_display.ts';
export type {
  CrossDeviceNameResolver, ToolApprovalSummary, ToolApprovalLine, ToolApprovalWarningLevel, ToolHumanDetail,
} from './chat/tool_display.ts';

// ===== D-128:agent_prompt_config(subagent 数据面 + 提示词配置仓库 + 工具) =====
export type {
  SubAgentMode, SubAgentOverride, SubAgentDefinition, SubAgentDefinitionInit,
  SubAgentRuntimeSetting, PromptConfigFilePort, CouncilSettingStrategy,
  ImagePromptInjectionConfig, PromptConfigWriteResult, AgentPromptSettingsPort,
  AgentPromptConfigToolDeps,
} from './chat/agent_prompt_config.ts';
export {
  AgentPromptConfigRepository, createAgentPromptConfigTool,
  makeSubAgentOverride, makeSubAgentDefinition, makeSubAgentRuntimeSetting,
  makeImagePromptInjectionConfig, subAgentApplyOverride, subAgentFindDefinition,
  subAgentExtractMentions, SUB_AGENT_BUILT_INS, SUB_AGENT_BUILT_IN_IDS,
  DEFAULT_SUB_AGENT_MAX_CONCURRENT_RUNS, DEFAULT_SUB_AGENT_TIMEOUT_MS,
  DEFAULT_SUB_AGENT_MAX_TURNS, DEFAULT_SUB_AGENT_OUTPUT_BUDGET_CHARS,
  DEFAULT_IMAGE_PROMPT_INJECTION, DEFAULT_IMAGE_NEGATIVE_PROMPT_INJECTION,
  DEFAULT_CONTEXT_COMPACTION_HANDOFF_PROMPT,
} from './chat/agent_prompt_config.ts';

// ===== D-132a Task 1:subagent 运行时模型与线格式 =====
export type {
  SubAgentToolProfile, SubAgentTaskSpec, SubAgentTaskSpecInit,
  SubAgentRunStatus, SubAgentResult, SubAgentResultInit,
  SubAgentRun, SubAgentRunInit, SubAgentValidationResult,
  SubAgentActivityPresentation,
  SubAgentExecutionMode, SubAgentCheckpointPolicy, EphemeralCleanupEligibilityInput,
} from './chat/subagent_models.ts';
export {
  EXTENDED_SUB_AGENT_TIMEOUT_MS, EXTENDED_SUB_AGENT_OUTPUT_BUDGET_CHARS,
  EPHEMERAL_SHORT_REPORT_MAX_CHARS,
  makeSubAgentTaskSpec, subAgentRunStatusRunning,
  makeSubAgentResult,
  makeSubAgentRun, makeSubAgentValidationResult,
  subAgentActivityPresentation,
  shouldCleanupEphemeralSubAgentRun,
} from './chat/subagent_models.ts';

// ===== D-132a Task 2:subagent 稳定名称与验证器 =====
export {
  DEFAULT_DYNAMIC_READ_ONLY_TOOLS, subAgentParseTask,
  subAgentResolveDefinition, subAgentValidateToolAllowlist,
} from './chat/subagent_validator.ts';

// ===== D-132a Task 3:subagent 结构化报告捕获 =====
export {
  SUBAGENT_REPORT_TOOL_NAME, SubAgentReportCapture,
} from './chat/subagent_report_tool.ts';

// ===== D-132a Task 4:subagent child-only 工具作用域 =====
export { scopedSubAgentTools } from './chat/subagent_tool_scope.ts';

// ===== D-132a Task 5:subagent JSONL 转录端口/manager 写入 =====
export type {
  SubAgentTranscriptPort, SubAgentTranscriptTail,
} from './chat/subagent_transcript.ts';
export {
  appendSubAgentTranscriptEvent, readSubAgentDisplayTextFromTranscript,
} from './chat/subagent_transcript.ts';
export {
  subAgentNameFromTools, subAgentPixelNicknameFromTools, subAgentResolvedIdentityFromTools,
  subAgentObjectiveFromTools, subAgentWorkSummary, subAgentStatusFromTools, subAgentStatusLabel,
  subAgentFinalTextFromTools, readSubAgentHistoricalText, applySubAgentReturns,
} from './chat/subagent_display.ts';

// ===== 像素子代理 6 项升级：422 风控 / 24 位 DQ 人设 / 活人白话 / 归队叠放 / 跨 Provider 模型池 =====
export type {
  DqPixelMotionPattern, SubAgentResolvedPixelIdentity, SubAgentPixelIdentityInput,
  SubAgentReturnBatchItem,
} from './chat/subagent_pixel_persona.ts';
export {
  CONTENT_SAFETY_FRIENDLY_MESSAGE, DQ_PIXEL_SPRITE_NAMES,
  extractProviderHttpStatus, providerErrorHttpStatus, isContentSafetyRejection, formatFriendlyProviderError,
  dqSpriteIndexForName, dqSpriteIndexForIdentity, dqSpriteNameForIdentity, dqSpriteMotionPattern,
  cleanSubAgentFallbackDisplayName, isMeaningfulChineseSubAgentName,
  resolveSubAgentPixelIdentity, pickRandomDqNickname,
  subAgentPixelPersonaFlavor, buildSubAgentPixelPersonaPrompt,
  subAgentHumanStatusPhrase, subAgentCompactResultSummary,
  formatSubAgentReturnBatchPreviewNames, stackedSubAgentAvatarIdentities,
  formatSubAgentReturnBatchTitle, formatSubAgentReturnBatchHeadline,
} from './chat/subagent_pixel_persona.ts';

export type {
  SubAgentPoolFallbackReason, SubAgentModelPoolCandidate,
  SubAgentModelPoolReservation, SubAgentPoolFallbackQuery,
} from './chat/subagent_model_pool.ts';
export {
  subAgentPoolFallbackReason, SubAgentModelPool,
} from './chat/subagent_model_pool.ts';

// ===== D-132b Task 6:isolated child runner =====
export type {
  SubAgentAssistantResolution, SubAgentGenerationRequest, SubAgentGenerationPort,
  ChatStreamSubAgentGenerationPortDeps, SubAgentRunner,
  SubAgentModelSelection, SubAgentRunExecutionOptions,
} from './chat/subagent_runner.ts';
export {
  ChatStreamSubAgentGenerationPort, GenerationSubAgentRunner,
} from './chat/subagent_runner.ts';

// ===== D-132b Task 7:SubAgent Manager =====
export type { SubAgentManagerDeps } from './chat/subagent_manager.ts';
export { SubAgentManager } from './chat/subagent_manager.ts';

// ===== D-132c Task 8:SubAgentTools 五件公共工具 =====
export type { SubAgentToolsDeps } from './chat/subagent_tools.ts';
export { SubAgentTools, buildSubAgentMentionOverrideDirective } from './chat/subagent_tools.ts';

// ===== D-129:permissions_status 工具 + AgentPermissionBroker/Registry =====
export type {
  AgentPermissionRisk, AgentPermissionStatus, AgentSpecialAccess,
  RuntimeGrantMode, RuntimePermissionSpec, AgentPermissionCapability,
  AgentPermissionCapabilityInit, AgentPermissionPlatformPort,
} from './chat/permission_status.ts';
export {
  AgentPermissionBroker, AGENT_PERMISSION_CAPABILITIES,
  makeRuntimePermissionSpec, makeAgentPermissionCapability,
  runtimePermissionSpecApplies, capabilityCurrentRuntimePermissions,
  createPermissionsStatusTool,
} from './chat/permission_status.ts';

// ===== D-130:agent_cron 域面 + feature/task 三件套 =====
export type {
  AgentTaskStatus, AgentTaskQueueState, AgentTaskRecoveryState,
  AgentTaskRetryPolicy, AgentTaskRetryPolicyInit,
  AgentTaskOutputRef, AgentTaskOutputRefInit,
  AgentTaskSnapshot, AgentTaskSnapshotInit, AgentTaskSnapshotPatch,
  TaskRecoveryAdapter, AgentTaskFilePort, AgentTaskStoreDeps,
} from './chat/agent_task.ts';
export {
  AgentTaskRecoveryManager, AgentTaskStore,
  makeAgentTaskRetryPolicy, makeAgentTaskOutputRef, makeAgentTaskSnapshot,
  copyAgentTaskSnapshot, agentTaskSnapshotToJson, agentTaskSnapshotFromJson,
  agentTaskStatusRunning, agentTaskStatusToQueueState, agentTaskStatusToRecoveryState,
} from './chat/agent_task.ts';
export type { AgentRuntimeStatus } from './chat/agent_task_scheduler.ts';
export { AgentTaskScheduler } from './chat/agent_task_scheduler.ts';
export type { AgentTaskOutputProbe } from './chat/agent_task_tools.ts';
export { AgentTaskTools } from './chat/agent_task_tools.ts';
export type {
  CronExpression, AgentCronTaskStatus, AgentCronTask, AgentCronTaskInit,
  AgentCronPersistencePort, AgentCronSchedulerPort,
} from './chat/agent_cron.ts';
export {
  AgentCronManager, AgentCronTools,
  cronExpressionParse, cronNextRunAfter, cronIsValidZoneId, cronSystemZoneId,
  makeAgentCronTask,
} from './chat/agent_cron.ts';

// ===== 阶段 A:消息 parts 分组与折叠纯逻辑(audit 1.4, ChatMessageCot.kt 全文) =====
export type {
  ThinkingStep, MessagePartBlock, SubAgentTaskStep, CouncilTaskStep,
} from './chat/message_grouping.ts';
export { groupMessageParts } from './chat/message_grouping.ts';

// ===== 阶段 B:Markdown→HTML 转换器(audit 1.1, ArkUI RichText + HTML 路径) =====
export { markdownToHtml } from './chat/markdown_html.ts';

// ===== P0:Markdown→block AST(替代 RichText,原生 ArkUI 渲染) =====
export { parseMarkdown, parseInline, orderedListLabel } from './chat/markdown_blocks.ts';
export { markdownToPlainText, textPartCopyText, messageCopyText } from './chat/message_copy.ts';
export type {
  MarkdownBlock,
  MarkdownBlockHeading,
  MarkdownBlockParagraph,
  MarkdownBlockCode,
  MarkdownBlockList,
  MarkdownBlockBlockquote,
  MarkdownBlockTable,
  MarkdownTableAlignment,
  MarkdownBlockHr,
  InlineToken,
  InlineTextToken,
  InlineBoldToken,
  InlineItalicToken,
  InlineCodeToken,
  InlineLinkToken,
  InlineImageToken,
  InlineMathToken,
} from './chat/markdown_blocks.ts';

// ===== Phase C5:Jev 判断服务 =====
export {
  makeJevSettings, makeJevNewPurposeSettings, loadJevSettings, saveJevSettings,
  JEV_TYPESAFE_ENDPOINT, JEV_VERCEL_DEFAULT_BASE, JEV_PROVIDERS, JEV_PROVIDER_ORDER,
  jevProviderStyle, jevEndpointOf, jevRequestUrlOf, switchJevProvider,
} from './chat/jev_models.ts';
export type {
  JevMode, JevApiMode, JevProvider, JevProviderStyle, JevSettings, JevSettingsInit, JevPurpose, JevNewPurpose, JevNewPurposeSettings, JevEvaluateResult,
  JevNoulQuestion, JevChoiceQuestion, JevQuestion,
  JevNoulAnswer, JevChoiceAnswer, JevAnswer,
  JevUsage, JevEvaluation, JevCallOutcome, JevCallOk, JevCallSkipped, JevCallFailed,
} from './chat/jev_models.ts';
export {
  buildJevRequest, decodeJevResponse, buildJevNoulBatch, readJevNoulBatchProbabilities,
} from './chat/jev_client.ts';
export type { ToolSearchReranker, ScoredTool } from './chat/builtin_introspection_tools.ts';
export type { JevRequestSpec, JevNoulBatchSpec } from './chat/jev_client.ts';

// ===== Phase 1:消息流跟随底部(纯逻辑,零 SDK 依赖) =====
export type { FollowMode } from './chat/timeline_follow.ts';
export {
  FOLLOW_BOTTOM_TOLERANCE_VP,
  transitionOnUserScroll,
  transitionOnStreamUpdate,
  transitionOnGenerateEnd,
  transitionOnJumpToBottom,
  shouldScrollOnStreamUpdate,
  shouldScrollOnGenerateEnd,
  shouldScrollOnAppend,
  isCloseEnoughToBottom,
  resolveInitialRowIndex,
} from './chat/timeline_follow.ts';

// ===== Phase 5:历史分页窗口加载(纯逻辑,零 SDK 依赖) =====
export type { ConversationTimelineLoadState } from './chat/timeline_load.ts';
export type { ChatTimelineRow } from './chat/timeline_rows.ts';
export { buildChatTimelineRows, messageSignature } from './chat/timeline_rows.ts';
export {
  createInitialTimelineLoadState, applyTailWindow, beginLoadOlder,
  applyOlderPage, canLoadOlder, coversIndex, nextOlderPageOffset,
  mergeOlderNodes,
} from './chat/timeline_load.ts';

// ===== Phase 2:停止生成收口(ChatService.stopGeneration :2408-2455) =====
export {
  CANCEL_TOOL_BY_USER_OUTPUT, CANCEL_TOOL_BY_USER_REASON,
  cancelToolByUser, stopGenerationUpdatedMessage, applyStopGeneration,
} from './chat/stop_generation.ts';

// ===== Phase 2:流式 checkpoint 纯逻辑判定(StreamCheckpoints.kt) =====
export {
  STREAM_CHECKPOINT_INTERVAL_MS, STREAM_CHECKPOINT_MIN_GROWTH_CHARS,
  streamContentLength, streamPartsCanonical, defaultStreamPartsHash,
  streamPartsHash, shouldCheckpoint, checkpointConversationTail,
  checkpointRegenerateConversation,
} from './chat/stream_checkpoint.ts';

// ===== MiniApp 子系统纯领域逻辑(MiniApp*.kt 移植) =====
export {
  MINI_APP_MAX_HTML_BYTES, MINI_APP_VERSION_KEEP_LIMIT, MINI_APP_BOARD_SUMMARY_MAX_CHARS,
  MINI_APP_TITLE_MAX_CHARS, MINI_APP_DESCRIPTION_MAX_CHARS, MINI_APP_ICON_MAX_CHARS,
  MINI_APP_RENAME_TITLE_MAX_CHARS, MINI_APP_RENAME_DESCRIPTION_MAX_CHARS,
  MINI_APP_AUDIT_SUMMARY_MAX_CHARS, MINI_APP_CHANGE_NOTE_MAX_CHARS,
  MINI_APP_SHARED_VALUE_BYTES, MINI_APP_SHARED_NAMESPACE_BYTES,
  MINI_APP_V2_PERMISSIONS, MINI_APP_V3_PERMISSIONS, MINI_APP_V1_PERMISSIONS,
  MINI_APP_CATEGORIES, MINI_APP_PERMISSION_ALIASES,
  MiniAppValidationException, MiniAppSecurityException, MiniAppParseException,
  utf8ByteLength,
} from './chat/miniapp/miniapp_models.ts';
export type {
  MiniAppPermission, MiniAppGrantDecision, MiniAppGeneratedOutput, MiniAppCardRef,
  MiniAppBridgeRequest, MiniAppBridgeResponse, MiniAppRecord, MiniAppVersionRecord,
  MiniAppAuditEntry,
} from './chat/miniapp/miniapp_models.ts';
export {
  makeMiniAppSetting, serializeMiniAppSetting, parseMiniAppSetting,
  loadMiniAppSetting, saveMiniAppSetting, MINI_APP_SETTING_KEY,
  isPermissionGloballyEnabled,
} from './chat/miniapp/miniapp_setting.ts';
export type { MiniAppSetting } from './chat/miniapp/miniapp_setting.ts';
export { validateMiniAppHtml } from './chat/miniapp/miniapp_html_validator.ts';
export { MiniAppOutputParser } from './chat/miniapp/miniapp_output_parser.ts';
export { MiniAppSandbox } from './chat/miniapp/miniapp_sandbox.ts';
export type { MiniAppSandboxDeps } from './chat/miniapp/miniapp_sandbox.ts';
export {
  MINI_APP_SHELL_BASE_URL, injectMiniAppShell,
} from './chat/miniapp/miniapp_shell.ts';
export { BRIDGE_JS } from './chat/miniapp/miniapp_bridge_js.ts';
export { MiniAppUrlGuard, resolveRedirectUrl, isIpLiteralHost } from './chat/miniapp/miniapp_url_guard.ts';
export type { MiniAppUrlRecord, MiniAppHostResolver } from './chat/miniapp/miniapp_url_guard.ts';
export {
  MINI_APP_USER_AGENT, MINI_APP_MAX_REQUEST_BODY_BYTES, MINI_APP_MAX_RESPONSE_BYTES,
  MINI_APP_MAX_TEXT_CHARS, MINI_APP_MAX_IMAGE_BYTES, MINI_APP_MAX_REDIRECTS,
  MINI_APP_ACCEPT_HEADER, MINI_APP_IMAGE_ACCEPT_HEADER,
  isAllowedRequestHeader, buildMiniAppRequestPlan, resolveMiniAppResponseType,
} from './chat/miniapp/miniapp_network_policy.ts';
export type { MiniAppRequestPlan, MiniAppResponseType } from './chat/miniapp/miniapp_network_policy.ts';
export { MiniAppStorage } from './chat/miniapp/miniapp_storage.ts';
export type { MiniAppStorageSnapshot, MiniAppStorageOpts } from './chat/miniapp/miniapp_storage.ts';
export {
  MINI_APP_EVENT_BUS_MAX_SUBSCRIPTIONS_PER_APP,
  MINI_APP_LAUNCH_WINDOW_MS, MINI_APP_LAUNCH_MAX_IN_WINDOW,
  MINI_APP_AI_DAILY_BUDGET,
  createMiniAppEventBus, createMiniAppLaunchLimiter, createMiniAppAiBudget,
  defaultMiniAppAiDayKey,
} from './chat/miniapp/miniapp_runtime.ts';
export type {
  MiniAppEventBus, MiniAppLaunchLimiter, MiniAppAiBudget, MiniAppAiBudgetDeps,
} from './chat/miniapp/miniapp_runtime.ts';
export {
  createMemoryMiniAppRepository, miniAppToCardRef, miniAppMinimalHostContext,
} from './chat/miniapp/miniapp_repository.ts';
export type {
  MiniAppRepository, MiniAppRepositoryDeps, MemoryMiniAppRepository,
  MiniAppSharedDataRecord, MiniAppHostContext,
} from './chat/miniapp/miniapp_repository.ts';
export {
  MINI_APP_INSTRUCTION, MINI_APP_REVISION_HTML_CONTEXT_CHARS,
  isExplicitMiniAppRequest, revisionAppId, revisionVersion,
  createMiniAppPromptTransformer,
} from './chat/miniapp/miniapp_prompt_transformer.ts';
export type { MiniAppPromptTransformerDeps } from './chat/miniapp/miniapp_prompt_transformer.ts';
export {
  mightContainMiniApp, revisionChangeNote, createMiniAppOutputTransformer,
} from './chat/miniapp/miniapp_output_transformer.ts';
export type { MiniAppOutputTransformerDeps } from './chat/miniapp/miniapp_output_transformer.ts';
export {
  MiniAppStreamingCodePreview, MINI_APP_STREAM_PREVIEW_LIMIT, miniAppStatusProjection,
} from './chat/miniapp/miniapp_streaming_preview.ts';
export type { MiniAppStatusProjection } from './chat/miniapp/miniapp_streaming_preview.ts';

// E2 Remote SSH shared domain and platform contracts.
export type {
  SSHAuthMethod, SSHHandleKind, SSHReadState, SSHCloseReason,
  SSHNativeErrorCode, SSHNativeError, SSHHandle, SSHProbeOptions,
  SSHProbeResult, SSHConnectionOptions, SSHExecOptions, SSHPtyOptions,
  SSHOutputChunk, SSHReadPacket, SSHCredentialBinding, SSHCredential,
  SSHProfileDraft, SSHProfile, SSHProfileSettings, SSHTrustProbe, SSHKey, SSHKeyProtection,
  SSHGeneratedKeyMaterial, SSHInspectedKeyMaterial, SSHHopConnectionOptions, SSHRouteHopSummary,
  SSHTargetSnapshot, TerminalCommandRequest, TerminalSessionRequest, TerminalJobSnapshot,
  TerminalSessionSnapshot, TerminalSessionEvent,
} from './chat/terminal/models.ts';
export type { SSHTransportPort, SSHCredentialStorePort, SSHKeyCryptoPort, TerminalLogPort } from './chat/terminal/ports.ts';
export { SSHKeyStore } from './chat/terminal/key_store.ts';
export { createSSHHostTrustTool } from './chat/terminal/host_trust_tool.ts';
export { createSSHKeyTools } from './chat/terminal/key_tools.ts';
export { resolveSSHRoute, formatApprovalRouteText, buildRouteHopSummaries } from './chat/terminal/route_resolver.ts';
export { SSHProfileStore } from './chat/terminal/profile_store.ts';
export type { SSHProfileStoreDeps } from './chat/terminal/profile_store.ts';
export { encodeSSHCredential, decodeSSHCredential } from './chat/terminal/credential_codec.ts';
export { TerminalRuntime } from './chat/terminal/runtime.ts';
export type { TerminalRuntimeDeps } from './chat/terminal/runtime.ts';
export { createTerminalTools } from './chat/terminal/tools.ts';
export { createSSHProfileTools, redactSSHProfileToolInput, SSH_PROFILE_TOOL_NAMES,
  SSH_PROFILE_SECRET_FIELDS, SSH_PROFILE_MAIN_SESSION_ONLY_TOOLS,
  isSSHProfileMainSessionOnly } from './chat/terminal/profile_tools.ts';
export type { SSHProfileToolsDeps } from './chat/terminal/profile_tools.ts';
export { createTerminalApprovalGuard } from './chat/terminal_approval.ts';
export { recordSSHHostTrustConfirmation, clearSSHHostTrustConfirmation } from './chat/terminal/host_trust_approval.ts';
export type { TerminalApprovalGuard } from './chat/terminal_approval.ts';
export type { TerminalToolsDeps } from './chat/terminal/tools.ts';

// E3 local CPython and authenticated Mosh domain contracts.
export { SSHTargetResolver } from './chat/terminal/target_resolver.ts';
export type { PythonNativeStatus, PythonExecuteOptions, PythonNativeResult,
  PythonExecuteRequest, PythonSnapshot } from './chat/python/models.ts';
export type { PythonTransportPort } from './chat/python/ports.ts';
export { PythonRuntime } from './chat/python/runtime.ts';
export { createPythonTool } from './chat/python/tools.ts';
export type { MoshHandle, MoshOptions, MoshPacket, MoshCloseReason, MoshServerLocale,
  MoshSessionRequest, MoshSessionSnapshot, MoshSessionEvent } from './chat/mosh/models.ts';
export type { MoshTransportPort } from './chat/mosh/ports.ts';
export { MoshRuntime } from './chat/mosh/runtime.ts';
export { createMoshTools } from './chat/mosh/tools.ts';

// E4 declarative Recipes share storage, validation and per-step dispatch.
export type { RecipeInputType, RecipeStep, RecipeManifest, RecipeIssue, RecipeEnvelope,
  RecipeDescriptor, InstalledRecipe, RecipeBinding, RecipeRunCheckpoint,
  RecipeImportCheckpoint } from './chat/recipes/models.ts';
export { RECIPE_SCHEMA, RECIPE_MAX_STEPS, RECIPE_DEFAULT_TIMEOUT_SECONDS,
  RECIPE_MAX_TIMEOUT_SECONDS } from './chat/recipes/models.ts';
export type { RecipeImportPreview, RecipeStore, RecipeExecutionPort,
  RecipeLoopAdapter } from './chat/recipes/ports.ts';
export { decodeRecipe, validateRecipe, canonicalRecipeJSON, recipeEnvelope,
  parseRecipeBinding, normalizeRecipeInputs, RecipeValidationError } from './chat/recipes/validation.ts';
export { createRecipeRun, nextRecipeStep, acceptRecipeStep,
  createRecipeLoopAdapter, recoverInterruptedRecipes } from './chat/recipes/runner.ts';
export type { RecipeLoopAdapterDeps } from './chat/recipes/runner.ts';
export { createRecipeTools } from './chat/recipes/tools.ts';
export type { RecipeToolDeps } from './chat/recipes/tools.ts';

export type { PluginOutputType, PluginHttpMethod, PluginEnvelope, PluginIssue, PluginRemoteManifest,
  PluginCommandManifest, PluginToolManifest, PluginCapabilities, PluginDirectoryMetadata, PluginManifest,
  PluginFile, PluginImplementation, PluginResolvedTool, PluginDescriptor, PluginPackage, PluginValidationResult,
  PluginSource, PluginSignature, PluginTrust, PluginTrustedKey, PluginFailureKind, PluginDiagnostic, PluginHealth,
  InstalledPlugin, PluginReadResult, PluginImportPreview, PluginReceipt, PluginTestContext, PluginTestPlan,
  PluginRunCheckpoint, PluginImportCheckpoint, PluginCheckpoint, PluginJsRequest, PluginJsEvent,
  PluginHttpRequest, PluginHttpResult, PluginJsHttpFetchRequest, PluginJsHttpFetchResult } from './chat/plugins/models.ts';
export { PLUGIN_SCHEMA, PLUGIN_ARCHIVE_SCHEMA, PLUGIN_MAX_FILES, PLUGIN_MAX_FILE_BYTES,
  PLUGIN_MAX_PACKAGE_BYTES, PLUGIN_MAX_ARCHIVE_BYTES, PLUGIN_HTTP_FETCH_MAX_RESPONSE_BYTES,
  PLUGIN_PACKAGE_HASH_DOMAIN, PLUGIN_SIGNATURE_DOMAIN, PluginHttpError } from './chat/plugins/models.ts';
export type { PluginExecutionPort, PluginLoopAdapter, PluginStore, PluginHashPort, PluginSignaturePort,
  PluginArchivePort, PluginJsPort, PluginHttpPort, PluginWebMountPort, PluginMcpPort } from './chat/plugins/ports.ts';
export { decodePlugin, validatePlugin, canonicalPluginJSON, isCanonicalPluginPath, pluginPathCompare,
  isAllowedPluginFilePath, pluginFileText, pluginPackageHashBytes, preparePluginPackage,
  normalizePluginInputs, validatePluginOutput, PluginValidationError } from './chat/plugins/validation.ts';
export { pluginSchemaIssues, pluginInputSchemaIssues, pluginSchemaValueIssues,
  canonicalPluginValue, pluginJSONEqual } from './chat/plugins/json_schema.ts';
export { pluginNetworkURLAllowed, supportedPluginWebMountActions, validatePluginFetchRequest } from './chat/plugins/broker.ts';
export { PLUGIN_KV_MAX_BYTES, InMemoryPluginKvStore, validatePluginKvValueJson, serializedKvBytes } from './chat/plugins/kv_store.ts';
export type { PluginKvStorePort } from './chat/plugins/kv_store.ts';
export {
  OBSERVABILITY_MAX_RECENT_CALLS, OBSERVABILITY_MAX_EVENTS,
  OBSERVABILITY_DEFAULT_HISTORY_LIMIT, OBSERVABILITY_MAX_HISTORY_LIMIT, OBSERVABILITY_DEFAULT_EVENTS_LIMIT,
  RuntimeObservabilityStore, sharedRuntimeObservability, RunExecutionObserver,
  buildHostPluginsSnapshot, buildHostCatalogSnapshot, extractExecutionOutcomeFromToolPart,
} from './chat/plugins/observability.ts';
export type {
  HostExecutionStatus, HostVerificationStatus, HostRuntimeEventKind,
  HostExecutionHistoryRecord, HostPluginSummary, HostMetricsToolSummary,
  HostMetricsSnapshot, HostRuntimeEvent, HostCatalogEntry, RecordExecutionMetadataInput,
} from './chat/plugins/observability.ts';
export { createPluginRun, createPluginLoopAdapter, recoverInterruptedPlugins, pluginSourceFromInput } from './chat/plugins/runner.ts';
export type { PluginLoopAdapterDeps } from './chat/plugins/runner.ts';
export { createPluginTools, getPluginSDK } from './chat/plugins/tools.ts';
export type { PluginToolDeps } from './chat/plugins/tools.ts';

// E9 separate Google authentication identities and protocol ports.
export * from './chat/google_auth.ts';

export type { JevFact, JevApprovalLocator, JevApprovalTriage, JevApprovalSubject, JevApprovalPolicy,
  JevPendingApproval, JevApprovalBatch } from './chat/jev_approval.ts';
export { resolveJevPurposeMode, jevPurposeSettings, jevPurposeConsentUnchanged,
  jevFactFromProbability, buildJevApprovalSubject, readJevApprovalTriage,
  listJevPendingApprovals, jevTaskIntent, buildJevApprovalBatch, completeJevApprovalFacts } from './chat/jev_approval.ts';

export type { JevWebCandidate, JevWebObservation, JevWebDecision } from './chat/jev_web.ts';
export { buildJevWebChoice } from './chat/jev_web.ts';

export type { JevAutoApprovalReviewDeps } from './chat/jev_auto_approval.ts';
export { buildJevAutoApprovalBatch, jevAutoApprovalRiskReasons, jevAutoApprovalReason,
  createJevAutoApprovalReview } from './chat/jev_auto_approval.ts';
export type { JevContextPolicy, JevContextPurpose, JevContextEvaluation, JevContextRuntimeDeps,
  JevPreparedToolResults, JevContextBlock } from './chat/jev_context.ts';
export { JevContextRuntime, JevContextRun, splitJevContextBlocks } from './chat/jev_context.ts';
export type { JevCompletionFacts, JevCompletionNotice, JevCompletionBatch,
  JevVerificationComposerAction } from './chat/jev_completion.ts';
export { JEV_VERIFICATION_PROMPT, jevUnverifiedChanges, jevCompletionBindingMatches,
  jevCompletionNeedsVerification, buildJevCompletionBatch,
  jevVerificationComposerAction } from './chat/jev_completion.ts';
export { ConversationRecapService, recapMessages, recapEligible, recapBranchId, recapIsStale,
  projectRecap, makeRecapInput, parseRecap, decodeStoredRecap } from './chat/conversation_recap.ts';
export type { ConversationRecap, ConversationRecapNode, RecapNodeKind, RecapInput,
  RecapState, RecapServiceDeps } from './chat/conversation_recap.ts';
export { recapCustomBody } from './chat/recap_request.ts';

export { applyUserInputRegexes } from './chat/user_input.ts';

export { createCouncilTools } from './chat/council_tools.ts';
export type { CouncilToolsDeps } from './chat/council_tools.ts';
export { councilRunFromTools } from './chat/council_display.ts';

export { createProviderManagementTools } from './chat/provider_tools.ts';
export type { ProviderManagementToolsDeps } from './chat/provider_tools.ts';
export { createModelSlotTool, MODEL_SLOTS, resolveModelSlotTarget } from './chat/model_slot_tool.ts';
export type { ModelSlotPort, ModelSlotToolDeps } from './chat/model_slot_tool.ts';
export { createMcpDescribeTool } from './chat/mcp_describe_tool.ts';
export type { McpDescribeToolDeps } from './chat/mcp_describe_tool.ts';
export {
  collectConversationArtifacts, artifactSourceNodeIndex, widgetArtifactExport,
  svgArtifactExport, sceneArtifactExport, uiSnapshotArtifactExport,
} from './chat/conversation_artifacts.ts';
export type {
  ConversationArtifactIndex, ConversationArtifactSource, ConversationImageArtifact, ConversationVideoArtifact,
  ConversationDocumentArtifact, ConversationMiniAppArtifact, ConversationWidgetArtifact, WidgetArtifactExport,
  ConversationDeclaredArtifactProtocol, ConversationDeclaredArtifactSource,
  ConversationSvgValidationProof, ConversationSvgArtifact, ConversationSceneArtifact,
  ConversationUiDefinition, ConversationUiSnapshotArtifact, ArtifactFileExport, SceneArtifactExport,
} from './chat/conversation_artifacts.ts';

export { resolveGenerativeWidgetInstruction } from './chat/generative_widget_prompt.ts';
export {
  CONVERSATIONAL_PROGRESS_RULE, buildConversationalProgressPrompt,
} from './chat/agent_soul_prompt.ts';
export {
  EPISODE_IDLE_TIMEOUT_SECONDS, EPISODE_IDLE_TIMEOUT_MS,
  RECENT_EPISODES_MAX_ITEMS, RECENT_EPISODES_MAX_TOKENS,
  EPISODE_TITLE_MAX_CHARS, EPISODE_SUMMARY_MAX_CHARS,
  createEmptyEpisodeLedger, parseEpisodeLedger, estimateEpisodeIndexTokens,
  findLatestEpisodeBoundaryIndex, unsealedSegmentMessages, activeEpisodeMessages,
  deterministicEpisodeSummary, sealEpisodeIfEligible, updateEpisodeSummary,
  formatRecentEpisodesIndex, searchEpisodeMessages,
} from './chat/episode_models.ts';
export type {
  ChatEpisodeSealReason, ChatEpisodeRecord, ChatEpisodeLedger,
  ChatEpisodeSealResult, ChatEpisodeSearchHit,
} from './chat/episode_models.ts';
export { projectEpisodeLedger } from './chat/episode_models.ts';
export { EPISODE_RECALL_TOOL_NAME, createEpisodeRecallTool } from './chat/builtin_episode_recall_tool.ts';
export type { EpisodeRecallToolDeps } from './chat/builtin_episode_recall_tool.ts';
export {
  consecutiveTurnToolFailures, projectAssistantTurns, humanToolActivityPhrase,
  splitCompletedParagraphs,
} from './chat/turn_tool_grouping.ts';
export type {
  AssistantTurnRole, TurnProgressStatusKind, TurnProgressSummary, MessageTurnProjection,
} from './chat/turn_tool_grouping.ts';
export { buildMemoryPortrait, buildMemoryStarterPrompts } from './chat/memory_portrait.ts';
export type {
  MemoryPortrait, MemoryPortraitBucketFilter, MemoryPortraitDimension,
  MemoryPortraitDimensionKey, MemoryPortraitItem, MemoryPortraitOptions,
} from './chat/memory_portrait.ts';
export {
  PERSONA_KEYFRAME_COUNT, PERSONA_FRAME_INTERVAL_MS, PERSONA_SETTLE_DEBOUNCE_MS,
  PERSONA_BLOCKED_DWELL_MS, resolveRawPersonaMood, shouldFreezeMedallionAnimation,
  computeMedallionFrameIndex, PersonaMoodStabilizer, detectPersonaSpriteSheetLayout,
  moodRowIndex, spriteSheetRegionForMoodFrame,
  PERSONA_AVATAR_SLOT_KEYS, MUSE_IDLE_REST_MIN_MS, MUSE_IDLE_REST_MAX_MS,
  GIF_MIN_FRAME_DELAY_MS, GIF_DEFAULT_FRAME_DELAY_MS, GIF_MAX_FRAME_DELAY_MS,
  PERSONA_STATE_CROSSFADE_MS,
  createEmptyPersonaStateAvatarMap, clonePersonaStateAvatarEntry, clonePersonaStateAvatarMap,
  getPersonaStateAvatarEntry, withPersonaStateAvatarEntry, countConfiguredPersonaStateAvatars,
  hasAnyPersonaStateAvatar, normalizePersonaStateAvatarMap, serializePersonaStateAvatarMap,
  parsePersonaStateAvatarMap, detectImageFileTypeFromName, detectImageFileTypeFromHeader,
  classifyPersonaActivityFromToolName, resolvePersonaAvatarActivity, resolveCustomStateAvatar,
  shouldUseMuseIdleRhythm, normalizeGifFrameDelayMs, computeGifCycleDurationMs,
  computeNextMuseIdleRestMs, computeAspectPreservingDecodeSize,
} from './chat/persona_medallion.ts';
export type {
  AmberPersonaMood, AmberPersonaCanvasPreset, AmberPersonaMoodSignals,
  PersonaMoodUpdate, SpriteSheetLayoutSpec, SpriteSheetRegion,
  PersonaAvatarSlotKey, PersonaAvatarActivityKind, PersonaStateAvatarEntry,
  PersonaStateAvatarMap, PersonaActivitySignals, PersonaStateAvatarResolution,
  DetectedImageFileType, AspectPreservingSize,
} from './chat/persona_medallion.ts';
export {
  normalizePendingApproval, buildMacDecisionTrustHeaders, isVerifiedForegroundBiometricTrust,
  base64EncodeBytes, base64DecodeBytes, base64UrlEncodeBytes, base64UrlDecodeBytes,
  utf8EncodeAsciiOrText, extractRsaPublicNumbersFromSpki, computeRsaJwkThumbprint,
  verifyCloudImportKey, buildCompactJwe, normalizedCloudModelBaseUrl,
  isValidCloudModelBaseUrl, mapLocalProviderTypeToCloudKind, describeCloudConfigErrorCode,
} from './chat/cloud_config.ts';
export type {
  CloudModelProviderKind, CloudSearchMode, MacDecisionSurface,
  CloudConfigViewModelDto, CloudConfigViewSearchDto, CloudConfigConfiguredFlagDto,
  CloudConfigViewCredentialsDto, CloudConfigViewDto, CloudImportKeyJwkDto,
  CloudImportKeyDto, CloudConfigApplyReceipt, CloudConfigCredentialMutation,
  CloudConfigCredentialsPatch, CloudConfigPatch, CloudConfigPlaintextPayload,
  VerifiedCloudImportKey, RsaSpkiNumbers, GcmEncryptedResult, CloudConfigCryptoPort,
  MacDecisionTrustContext, MacGatewayPendingApproval,
} from './chat/cloud_config.ts';
export {
  WORKSPACE_UNDO_MAX_BYTES, WORKSPACE_UNDO_MAX_PER_PATH, WORKSPACE_UNDO_TTL_MS,
  DIFF_PREVIEW_MAX_LINES, DIFF_PREVIEW_MAX_CHARS, TOOL_OUTCOME_METADATA_KEY,
  OUTCOME_UNKNOWN_OUTPUT_JSON, OUTCOME_UNKNOWN_REASON,
  isSideEffectToolName, buildUnifiedLineDiff, buildWorkspaceDiffPreview,
  buildMemoryDiffPreview, WorkspaceUndoStore, extractUndoReceiptFromToolPart,
  readToolOutcomeState, markInterruptedSideEffectToolsUnknown, recoverInterruptedSideEffectTools,
  applyToolOutcomeResolutionToConversation, utf8BytesForUndoSha,
} from './chat/tool_safety_net.ts';
export type {
  ToolOutcomeState, ToolOutcomeResolution, WorkspaceUndoOperation,
  WorkspaceUndoSnapshot, WorkspaceUndoPreState, WorkspaceUndoResult,
  WorkspaceUndoStoreDeps,
} from './chat/tool_safety_net.ts';
export {
  CLOUD_DIALOGUE_VERSION_HEADER, CLOUD_DIALOGUE_CONTRACT_VERSION,
  CLOUD_DIALOGUE_FEATURES_HEADER, CLOUD_DIALOGUE_FEATURE_REPLY_REF,
  CLOUD_DIALOGUE_FEATURE_REACTION, CLOUD_DIALOGUE_FEATURE_ATTACHMENTS, CLOUD_DIALOGUE_DEFAULT_FEATURES,
  CLOUD_LOCAL_APPROVAL_NOTICE, CLOUD_DIALOGUE_CARD_METADATA_KEY,
  PROACTIVE_SIGNAL_METADATA_KEY,
  AMBER_RELAY_MAX_BYTES, AMBER_RELAY_DEFAULT_TTL_SECONDS, AMBER_RELAY_MAX_TTL_SECONDS,
  MAX_DIALOGUE_ATTACHMENTS,
  isKnownCloudDialogueEventKind, buildCloudDialogueHeaders,
  parseNegotiatedDialogueFeatures, normalizeCloudDialogueReplyTo,
  normalizeCloudDialogueOriginRef, normalizeCloudDialogueReactionResult,
  estimateBase64DecodedBytes, estimateUtf8Bytes, validateRelayCreateRequest,
  normalizeDialogueAttachmentInput, normalizeRelayItemMeta, normalizeRelayItemDetail,
  normalizeRelayListResponse,
  buildProactiveSignalMetadata, readProactiveSignalId,
  normalizeCloudDialogueRiskLevel, isRemoteApprovalForbidden,
  isStopTooLate, stripInternalCloudMessageSuffix, isOutcomeUnknown, extractCloudDialogueSources,
  normalizeCloudDialogueReceipt, normalizeCloudDialogueEvent,
  extractCloudDialogueCard, lockCloudDialogueCardForLocalApproval,
  updateCloudDialogueCardStatus, buildCloudDialogueCardMetadata,
  readCloudDialogueCardFromMetadata,
  isMacExecutorKind, resolveAssistantMessageSource, formatAssistantSenderLabel,
  resolveCloudComposerPlaceholder, formatTargetModelPillLabel, sortCloudDialogueEventsAscending,
} from './chat/cloud_dialogue_contract.ts';
export type {
  CloudExecutionTarget,
  CloudDialogueFeatureSupport, CloudDialogueAttachmentInput,
  AmberRelayItemKind, AmberRelayTargetPlatform,
  AmberRelayCreateRequest, AmberRelayItemMeta, AmberRelayListResponse,
  AmberRelayItemDetail, AmberRelayDeleteResponse,
  CloudDialogueReplyRefInput,
  CloudDialogueReactionRequest, CloudDialogueReactionResult,
  CloudDialogueInputState, CloudDialogueKnownEventKind, CloudDialogueEventKind,
  CloudDialogueEventRole, CloudDialogueRiskLevel, CloudDialogueSourceRefInput,
  CloudDialogueSourceRefEntry, CloudDialogueSourceChip, CloudDialogueApprovalPayload, CloudDialogueProactiveMeta,
  CloudDialogueReceipt, CloudDialogueEvent, CloudDialogueEventsPage,
  CloudDialogueCardKind, CloudDialogueCardStatus, CloudDialogueCardModel,
} from './chat/cloud_dialogue_contract.ts';

export {
  LOCAL_ORIGIN_LEDGER_ID, DEFAULT_CLOUD_ORIGIN_LEDGER_ID,
  MAX_REPLY_PREVIEW_GRAPHEMES,
  REACTION_EMOJI_WHITELIST, PROACTIVE_FEEDBACK_EMOJIS,
  PROACTIVE_REACTION_WITHDRAW_NOTICE,
  canonicalAnchorKey, sameOriginRef, sanitizeReplyPreview,
  isAllowedReactionEmoji, reactionChoicesForMessage,
  extractProactiveSignalIdFromMessage, resolveProactiveFeedbackActionForEmoji,
  buildComposerReplyDraft, validateReplyDraftForExecutionTarget,
  buildLocalReplyToFromDraft, foldReactionEvent, projectFoldedReactionsForTarget,
  mergeReactionsWithFolded, applyReactionToUIMessage,
  applyFoldedReactionsToConversation, markReplyTargetsUnavailableInConversation,
  findLoadedMessageIndexByReplyTo, describeMessageReactionsAccessibility,
  groupMessageReactions, applyLocalAgentReactionToConversation,
  preserveExistingReactionsOnConversation,
} from './chat/message_interactions.ts';
export type {
  ComposerReplyDraft, ReplyDraftValidation, FoldedReactionSlot,
  FoldedReactionEntry, FoldReactionResult, ApplyReactionMessageResult,
  ApplyFoldedReactionsConversationResult, GroupedReactionBadge,
  ApplyLocalAgentReactionOutcome,
} from './chat/message_interactions.ts';

export {
  HEARTBEAT_INTERVAL_PRESETS, HEARTBEAT_RECOMMENDED_INTERVAL_MINUTES,
  HEARTBEAT_MIN_ACTIVE_INTERVAL_MINUTES, HEARTBEAT_MAX_INTERVAL_MINUTES,
  HEARTBEAT_MAX_DIGS_PER_DAY_MAX, HEARTBEAT_MAX_TOKENS_PER_DAY_MAX,
  HEARTBEAT_MAX_DELIVERIES_PER_DAY_MAX,
  validateHeartbeatIntervalInput, normalizeProactiveRestraintSnapshot,
  normalizeProactiveSummary, buildProactiveRestraintPatch,
  formatHeartbeatIntervalLabel,
  NOTES_WALL_INSIGHT_RETENTION_MS, NOTES_WALL_PREP_CARD_TTL_MS,
  NOTES_WALL_CLOUD_MAX_AGE_MS, NOTES_WALL_MAX_GRID_NOTES,
  RECOGNIZED_PROACTIVE_SOURCE_LABELS,
  isInsightProactiveMeta, isScheduleProactiveMeta, isCountdownPrepProactive,
  extractCountdownMinutes, isProactiveCardExpired, isNearDuplicateProactiveEvent,
} from './chat/proactive_contract.ts';
export type {
  ProactiveMutedTopicDto, ProactiveRestraintSnapshot, ProactiveSummaryDto,
  ProactiveRestraintDraft, ProactiveRestraintPatchPayload,
  ProactiveRestraintPatchBuildResult, HeartbeatIntervalValidation,
  ProactiveFeedbackResultDto, RawProactiveSummaryPayload,
  ProactiveEventMetaLike, ProactiveDedupCandidate,
} from './chat/proactive_contract.ts';

export {
  buildPersonaStatusPrompt, cleanPersonaStatus, PersonaStatusRequest,
  PERSONA_STATUS_MAX_TOKENS, PERSONA_STATUS_TEMPERATURE,
  PERSONA_STATUS_TIMEOUT_MS, PERSONA_STATUS_APPEND_DEBOUNCE_MS,
  PERSONA_STATUS_STREAM_MAX_CHARS,
  ImmediateAckRequest, buildImmediateAckPrompt, cleanImmediateAck,
  mergeImmediateAckIntoAssistantMessage,
  IMMEDIATE_ACK_MAX_TOKENS, IMMEDIATE_ACK_TIMEOUT_MS, IMMEDIATE_ACK_TEMPERATURE,
  IMMEDIATE_ACK_STREAM_MAX_CHARS,
} from './chat/persona_status.ts';

export {
  DEFAULT_SPECIALIST_BOT_EMOJI, SPECIALIST_BOT_MAX_NAME_LENGTH,
  SPECIALIST_BOT_MAX_TAGLINE_LENGTH, SPECIALIST_BOT_MAX_INSTRUCTIONS_LENGTH,
  SPECIALIST_BOT_MAX_PREVIEW_LENGTH,
  isReservedMainBotName, normalizeSpecialistBotEmoji, sanitizeSpecialistBotPreview,
  serializeSpecialistBotsEnvelope, parseSpecialistBotsEnvelope,
  SpecialistBotStore, buildSpecialistBotSystemPrompt,
} from './chat/specialist_bot.ts';
export type {
  SpecialistBot, SpecialistBotCreateInput, SpecialistBotUpdateInput,
  RecordIncomingReplyInput, SpecialistBotPersistencePort, SpecialistBotStoreOptions,
} from './chat/specialist_bot.ts';

export {
  BOT_CREATE_TOOL_NAME, BOT_LIST_TOOL_NAME, BOT_SEND_MESSAGE_TOOL_NAME,
  BOT_COLLABORATION_TOOL_NAMES, CRON_SPECIALIST_BOT_ID_METADATA_KEY,
  MAX_BOT_RELAY_HOPS, BOT_RELAY_HOP_METADATA_KEY, BOT_RELAY_FROM_ID_METADATA_KEY,
  BOT_RELAY_FROM_NAME_METADATA_KEY,
  PerTargetBotMessageDispatcher, extractRelayHopFromMessages, extractRelayHopFromParts,
  BotCollaborationCoordinator,
} from './chat/bot_collaboration_tools.ts';
export type {
  BotDispatchResult, BotRelayCompletion, BotMessageDispatcher,
  BotCollaborationCoordinatorDeps,
} from './chat/bot_collaboration_tools.ts';

export {
  REACT_TO_MESSAGE_TOOL_NAME, createMessageReactionTool,
} from './chat/message_reaction_tool.ts';
export type { LocalMessageReactionResult } from './chat/message_reaction_tool.ts';

export {
  PROACTIVE_BRIDGE_MAX_MESSAGES, PROACTIVE_BRIDGE_MAX_PER_MESSAGE_CHARS,
  PROACTIVE_BRIDGE_MAX_TOTAL_CHARS, PROACTIVE_BRIDGE_MAX_REPLY_CHARS,
  formatRecentConversationContext, resolveCronRoutingTarget,
  extractProactiveRunReplyText, isSilentProactiveReply,
  formatProjectedProactiveMessage, deterministicLocalProactiveMessageId,
  projectLocalProactiveResultToConversation, preserveLocalProactiveResults, isLocalProactiveResult,
} from './chat/local_proactive_bridge.ts';
export type {
  CronRoutingTarget, ProjectLocalProactiveParams, ProjectLocalProactiveResult,
} from './chat/local_proactive_bridge.ts';
export type { AgentCronBotResolver } from './chat/agent_cron_tools.ts';

export {
  TODO_ADD_TOOL_NAME, TODO_COMPLETE_TOOL_NAME, TODO_LIST_TOOL_NAME,
  PERSONAL_TODO_TOOL_NAMES,
  TODO_MAX_TITLE_LENGTH, TODO_MAX_NOTE_LENGTH, TODO_MAX_SUMMARY_LENGTH,
  TODO_MAX_SOURCE_LABEL_LENGTH, TODO_MAX_STORED_ITEMS, TODO_MAX_TRACKED_EXTERNAL_IDS,
  RECENT_DONE_COMPACT_LIMIT,
  cloudTodoExternalId, macTodoExternalId, localTodoExternalId, subAgentTodoExternalId,
  parsePersonalTodoKind, isPersonalTodoDoneBucket,
  sanitizeTodoSingleLine, sanitizeTodoMultiLine,
  emptyPersonalTodoState, serializePersonalTodoEnvelope, parsePersonalTodoEnvelope,
  PersonalTodoStore, createPersonalTodoTools,
  parseTodoIso8601EpochMs, formatTodoIso8601EpochMs,
  isPlaceholderTaskTitle, sanitizeExternalTaskDisplayText, resolveReadableConversationSource,
  buildTaskInboxProjection, computeTaskInboxBadgeCount,
  formatRelativeTaskTime, isTodoOverdue, formatTodoDeadlineLabel,
} from './chat/personal_todo.ts';
export type {
  PersonalTodoKind, PersonalTodoItem, PersonalTodoState,
  PersonalTodoAddInput, PersonalTodoCompleteQuery,
  PersonalTodoPersistencePort, PersonalTodoStoreOptions, PersonalTodoToolsDeps,
  TaskInboxEntryKind, TaskInboxStatusTone, ExternalTaskProjectionInput,
  TaskInboxEntry, TaskInboxProjection, BuildTaskInboxProjectionParams,
} from './chat/personal_todo.ts';

export {
  LEAVE_NOTE_TOOL_NAME,
  NOTE_MAX_TITLE_LENGTH, NOTE_MAX_BODY_LENGTH, NOTE_MAX_AUTHOR_LENGTH,
  NOTE_MAX_DEDUP_KEY_LENGTH, NOTE_MAX_STORED_NOTES, NOTE_MAX_TRACKED_CLOUD_IDS,
  NOTE_DEDUP_WINDOW_MS, NOTE_MAX_AUTO_NOTES_PER_DAY, NOTE_TITLE_SIMILARITY_THRESHOLD,
  parseAgentNoteCategory, agentNoteCategoryBadge, AgentNotesStoreError,
  sanitizeNoteSingleLine, sanitizeNoteMultiLine, deriveNoteTitleFromBody,
  normalizedNoteTitleForDedup, noteTitleSimilarity, isSimilarNoteTitle,
  emptyAgentNotesState, serializeAgentNotesEnvelope, parseAgentNotesEnvelope,
  AgentNotesStore, createLeaveNoteTool,
  sanitizeNoteBody, parseNotePreviewMarkdown, flattenNotePreviewSpans,
  stripNoteMarkdownSyntax, buildContinueNotePrompt, isNearDuplicateNotesWallEntry,
  findNotesWallEntryById, buildNotesWallProjection,
} from './chat/agent_notes.ts';
export type {
  AgentNoteSourceKind, AgentNoteCategory, AgentNotesStoreErrorCode,
  AgentNoteItem, AgentNotesState, AgentNoteAddInput,
  AgentNotesPersistencePort, AgentNotesStoreOptions, NoteAuthorDescriptor,
  CloudProactiveCardItem, LeaveNoteToolDeps,
  NotePreviewSpanKind, NotePreviewInlineSpan, NotePreviewLine,
  NotesWallEntry, NotesWallProjection, BuildNotesWallProjectionParams,
} from './chat/agent_notes.ts';

export {
  ASSISTANT_BUBBLE_SPLIT_TAG, ASSISTANT_BUBBLE_SPLIT_PROMPT,
  SEGMENTED_STREAMING_COMMIT_THRESHOLDS, SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE,
  splitExplicitAssistantBubbles, splitCompletedExplicitAssistantBubbles,
  committedSegmentedReplyPrefix, splitCommittedSegmentedAssistantBubbles,
  stripAssistantBubbleSplitMarkers, isStandaloneAssistantBubbleSplitLine,
} from './chat/assistant_bubble_split.ts';

export {
  INLINE_STATUS_MIN_UPDATE_INTERVAL_MS, INITIAL_INLINE_STATUS_PACER_STATE,
  reduceInlineStatusInput, nextInlineStatusUpdateDelayMs, reduceInlineStatusTimerElapsed,
} from './chat/inline_status_pacer.ts';
export type { InlineStatusPacerState } from './chat/inline_status_pacer.ts';

// ===== 统一流式 TTS + 全双工语音通话 + 方案 B Codex Realtime v3 =====
export {
  CODE_BLOCK_SPOKEN_CUE, TABLE_SPOKEN_CUE, LINK_SPOKEN_CUE,
  STREAMING_TTS_FIRST_CHUNK_MIN_CHARS, STREAMING_TTS_FIRST_CHUNK_CLAUSE_THRESHOLD,
  STREAMING_TTS_SUBSEQUENT_MIN_CHARS, STREAMING_TTS_SUBSEQUENT_MAX_CHARS,
  normalizeForSpeech, isInternalVoiceStatusLine, StreamingSentenceChunker,
} from './voice/speech_text_normalizer.ts';

export {
  SYSTEM_TTS_PROFILE_ID, VOICE_SETTINGS_KEY, CODEX_VOICE_AUTH_SLOT_ID,
  TTS_PROVIDER_KINDS, CLOUD_TTS_PROVIDER_KINDS, CODEX_REALTIME_VOICES,
  GEMINI_LIVE_VOICES, GEMINI_LIVE_MODELS, DEFAULT_GEMINI_LIVE_MODEL, DEFAULT_GEMINI_LIVE_VOICE,
  VOICE_ASR_MODES, DEFAULT_VOICE_ASR_MODE, voiceAsrModeTitle, voiceAsrModeSubtitle,
  isRealtimeVoiceEngineMode,
  clampSpeechSpeed, ttsProviderDisplayName, ttsProviderSubtitle,
  ttsProviderDefaultBaseUrl, ttsProviderDefaultModel, ttsProviderModelPresets,
  ttsProviderVoicePresets, ttsProviderDefaultVoiceId, codexRealtimeVoiceLabel,
  geminiLiveVoiceLabel, geminiLiveVoiceTrait, geminiLiveModelTitle, geminiLiveModelDetail,
  voiceCallEngineModeTitle, voiceCallEngineModeShortBadge, voiceCallEngineModeDetail,
  voiceCallInterruptModeTitle, makeSystemTtsProfile, makeTtsProfile, makeVoiceSettings,
  cloneTtsProfile, resolveActiveTtsProfile, activeSpeechSpeed, updateActiveSpeechSpeed,
  resolveProfileNameOnProviderSwitch, upsertVoiceTtsProfile, deleteVoiceTtsProfile,
  parseVoiceSettings, serializeVoiceSettings, loadVoiceSettings, saveVoiceSettings,
  formatCodexVoiceAccountLabel,
} from './voice/voice_settings.ts';
export type {
  TtsProviderKind, TtsVoicePreset, TtsEngineProfile,
  VoiceCallInterruptMode, VoiceCallEngineMode, VoiceAsrMode, CodexRealtimeVoice,
  GeminiLiveVoice, GeminiLiveModelId,
  VoiceSettings, CodexVoiceAccountSummary,
} from './voice/voice_settings.ts';

export {
  buildCloudHttpEndpoint, buildOpenAISpeechEndpoint, buildMiniMaxEndpoint,
  buildDashScopeSpeechEndpoint, buildCloudTtsRequest, decodeHexAudio,
  extractCloudTtsErrorMessage, decodeMiniMaxT2AResponse, extractDashScopeAudioUrl,
} from './voice/cloud_tts_protocol.ts';
export type { CloudTtsResponseMode, CloudTtsHttpRequestSpec } from './voice/cloud_tts_protocol.ts';

export {
  isVoiceCallPhaseActive, keepsVoiceCallSurfaceVisible, acceptsUserSpeechInPhase,
  isHeadwornAudioRoute, voiceCallPhaseTitle,
  VoiceBargeInPatience, VOICE_REGULAR_SILENCE_MS, VOICE_INCOMPLETE_CLAUSE_SILENCE_MS, recommendedEndpointSilenceMs,
  VOICE_SUSTAINED_SPEECH_MS, VOICE_INTERRUPT_FADE_OUT_MS, VOICE_INTERRUPTED_BANNER_MS,
  VOICE_FALLBACK_NOTICE_AUTO_CLEAR_MS,
  shouldTriggerAutomaticBargeIn, isLightweightBackchannel, isExplicitStopCommand,
  classifySpokenDirective, VOICE_CALL_SPOKEN_STYLE_PROMPT,
  VoiceCallPromptRegistry, sharedVoiceCallPromptRegistry,
  VoiceCallStateMachine, formatCallDuration, formatCallTimelineSummary,
} from './voice/voice_call_state.ts';

export { SEND_TO_CHAT_DESCRIPTION, isVoiceChatDelivery, mergeVoiceChatDeliveries, withoutVoiceChatEcho }
  from './voice/voice_chat_delivery.ts';
export {
  VoiceReading, isVoiceReadableTextFileName, stripVoiceReadingExtension,
  parseVoiceReadingCommand, isVoiceReadingRecallRequest, extractLongTextReadingRequest,
  extractVoiceReadingAttachmentFromText, isPathWithinPreservedAttachmentDir,
  splitMarkdownForVoiceReading,
} from './voice/voice_reading.ts';
export type {
  VoiceReadingState, VoiceReadingCommand, VoiceReadingAttachmentRef,
} from './voice/voice_reading.ts';

export { VoiceCallHangup } from './voice/voice_call_hangup.ts';
export type {
  VoiceCallPhase, VoiceAudioRoute, SpokenDirectiveKind, VoiceCallStateSnapshot,
} from './voice/voice_call_state.ts';

export {
  CODEX_REALTIME_DEFAULT_BASE_URL, CODEX_REALTIME_DEFAULT_MODEL, CODEX_REALTIME_MODEL_FALLBACK_CHAIN,
  CODEX_REALTIME_ALPHA_HEADER, CODEX_REALTIME_ALPHA_VALUE, CODEX_REALTIME_ORIGINATOR,
  CODEX_REALTIME_SIDEBAND_BASE_URL, CODEX_REALTIME_SIDEBAND_404_RETRY_DELAYS_MS,
  CODEX_REALTIME_MAX_CONTEXT_CHUNK_BYTES,
  CodexRealtimeError, CodexRealtimeWebSocketConnectError, CodexRealtimeSignalingClient,
  codexUtf8ByteLength, chunkUtf8Safe, makeCodexRealtimeCreateCallUrl,
  buildCodexRealtimeAuthHeaders, buildCodexRealtimeCreateCallRequest,
  decodeAnswerSDP, isValidCodexCallId, extractCallIdFromLocation,
  makeCodexRealtimeSidebandUrl, buildCodexRealtimeSidebandRequest,
  parseCodexRealtimeServerEvent, makeDelegationContextAppendPayloads,
  makeSessionContextAppendPayloads, makeSessionClosePayload,
  localizeCodexRealtimeServerError,
  buildCodexRealtimeInstructions, buildCodexRealtimeInitialItems,
} from './voice/codex_realtime_protocol.ts';
export type {
  CodexRealtimeErrorCode, CodexRealtimeCredentials, CodexRealtimeInitialItem,
  CodexRealtimeCreateCallRequestSpec, CodexRealtimeSidebandRequestSpec,
  CodexRealtimeCallCreationResult, CodexRealtimeTurnRole, CodexRealtimeContextAppendChannel,
  CodexRealtimeServerEvent,
  BuildCreateCallRequestInput, BuildCodexRealtimeInstructionsOptions,
  CodexRealtimeHttpResponse, CodexRealtimeHttpTransport,
  CodexRealtimeWebSocketCallbacks, CodexRealtimeWebSocketConnection,
  CodexRealtimeWebSocketConnector, CodexRealtimeCredentialProvider,
  CodexRealtimeSignalingClientDeps,
} from './voice/codex_realtime_protocol.ts';

export {
  GEMINI_LIVE_DEFAULT_BASE_URL, GEMINI_LIVE_DELEGATE_TOOL_NAME,
  GEMINI_LIVE_INPUT_AUDIO_MIME, GEMINI_LIVE_INPUT_SAMPLE_RATE,
  GEMINI_LIVE_OUTPUT_SAMPLE_RATE, GEMINI_LIVE_SETUP_TIMEOUT_MS,
  GeminiLiveError, GeminiLiveVoiceTransport,
  buildGeminiLiveWebSocketUrl, buildGeminiLiveWebSocketRequest, normalizeGeminiLiveModelPath,
  buildGeminiLiveSetupMessage, buildGeminiLiveAudioInputMessage,
  buildGeminiLiveAudioStreamEndMessage, buildGeminiLiveTextInputMessage,
  buildGeminiLiveClientContentMessage, buildGeminiLiveToolResponseMessage,
  buildGeminiLiveInstructions, buildGeminiLiveInitialTurns,
  parseGeminiLiveServerMessage, localizeGeminiLiveError,
} from './voice/gemini_live_protocol.ts';
export type {
  GeminiLiveErrorCode, GeminiLiveCredentials, GeminiLiveCredentialProvider,
  GeminiLiveSetupOptions, GeminiLiveClientTurn, GeminiLiveInteractionStatus,
  GeminiLiveServerEvent, GeminiLiveConnectOptions, GeminiLiveTransportCallbacks,
  GeminiLiveTransportDeps,
} from './voice/gemini_live_protocol.ts';

export {
  GEMINI_TRANSCRIBE_MODEL_ID, GEMINI_TRANSCRIBE_MODEL_PATH,
  GEMINI_TRANSCRIBE_INPUT_SAMPLE_RATE, GEMINI_TRANSCRIBE_INPUT_MIME, GEMINI_TRANSCRIBE_BYTES_PER_MS,
  GEMINI_TRANSCRIBE_SETUP_TIMEOUT_MS, GEMINI_TRANSCRIBE_SERVER_FINAL_MERGE_MS,
  GEMINI_TRANSCRIBE_FINALIZE_FALLBACK_MS, GEMINI_TRANSCRIBE_ROLLOVER_INTERVAL_MS,
  GEMINI_TRANSCRIBE_RECONNECT_DELAYS_MS, GEMINI_TRANSCRIBE_RATE_LIMIT_RETRY_DELAY_MS,
  GEMINI_TRANSCRIBE_HANDSHAKE_PREBUFFER_MAX_BYTES, GEMINI_TRANSCRIBE_BARGE_IN_PREBUFFER_MAX_BYTES,
  GEMINI_TRANSCRIBE_AUDIO_CHUNK_BYTES, GEMINI_TRANSCRIBE_MAX_AUDIO_CHUNK_BYTES,
  GEMINI_TRANSCRIBE_CUSTOM_VOCAB_DEFAULT_LIMIT, GEMINI_TRANSCRIBE_CUSTOM_VOCAB_HARD_LIMIT,
  GEMINI_TRANSCRIBE_DEFAULT_SPEECH_RMS_THRESHOLD, GEMINI_TRANSCRIBE_DEFAULT_BARGE_IN_RMS_THRESHOLD,
  GEMINI_TRANSCRIBE_MISSING_KEY_NOTICE, GEMINI_TRANSCRIBE_AUTH_ERROR_NOTICE,
  GEMINI_TRANSCRIBE_UNSUPPORTED_NOTICE, GEMINI_TRANSCRIBE_RATE_LIMITED_NOTICE,
  GEMINI_TRANSCRIBE_NETWORK_FALLBACK_NOTICE, GEMINI_TRANSCRIBE_SYSTEM_UNAVAILABLE_NOTICE,
  redactGeminiApiKey, normalizeGeminiTranscribeBaseUrl, buildGeminiTranscribeWebSocketRequest,
  sanitizeCustomVocabularyTerms, buildCustomVocabulary,
  buildGeminiTranscribeSetupMessage, buildGeminiTranscribeAudioInputMessage,
  buildGeminiTranscribeAudioStreamEndMessage, parseGeminiTranscribeServerMessage,
  classifyGeminiTranscribeError, computePcm16Rms, encodePcmBytesBase64, joinTranscriptSegments,
  PcmByteRingBuffer, GeminiTranscribeSessionController,
} from './voice/gemini_transcribe_protocol.ts';
export type {
  CustomVocabularyInput, GeminiTranscribeSetupOptions, GeminiTranscribeServerEvent,
  GeminiTranscribeErrorKind, GeminiTranscribeClassifiedError, GeminiTranscribeTimerCancel,
  GeminiTranscribeSessionCallbacks, GeminiTranscribeSessionDeps, GeminiTranscribeSessionStartOptions,
} from './voice/gemini_transcribe_protocol.ts';

export {
  VOICE_CALL_ID_METADATA_KEY, VOICE_CALL_KIND_METADATA_KEY,
  VOICE_CALL_DURATION_SEC_METADATA_KEY, VOICE_CALL_ENGINE_MODE_METADATA_KEY,
  VOICE_CALL_STARTED_AT_METADATA_KEY, VOICE_CALL_ENDED_AT_METADATA_KEY,
  VOICE_CALL_RECAP_BULLETS_METADATA_KEY, VOICE_CALL_SAVED_TODOS_COUNT_METADATA_KEY,
  VOICE_CALL_SAVED_MEMORIES_COUNT_METADATA_KEY,
  makeVoiceCallTranscriptMetadata, makeVoiceCallSummaryMetadata, makeVoiceCallSummaryText,
  tagVoiceCallTranscriptParts, readVoiceCallMeta,
  isVoiceCallTranscriptMessage, isVoiceCallSummaryMessage, isVoiceCallMessage,
  isVoiceCallPureSpokenAssistantMessage,
  computeVoiceCallTurnCount, buildVoiceCallPreviewLines, formatVoiceCallEntryTime,
  buildVoiceCallTranscriptEntriesForCall, projectVoiceCallTimeline,
} from './voice/voice_call_record.ts';
export type {
  VoiceCallMessageKind, VoiceCallMessageMeta, VoiceCallSummaryMetaInput,
  VoiceCallTranscriptEntry, VoiceCallCardModel, VoiceCallTimelineProjection,
} from './voice/voice_call_record.ts';

export {
  isVoiceApprovalHighRiskBlocked, collectPendingVoiceInteractions,
  buildVoiceInteractionPrompt, buildVoiceInteractionSpokenLine,
  resolveSpokenInteractionDecision, VoiceInteractionTracker,
} from './voice/voice_interactive_decision.ts';
export type {
  PendingVoiceInteractionKind, PendingVoiceInteraction,
  VoiceInteractionDecisionKind, VoiceInteractionDecision,
} from './voice/voice_interactive_decision.ts';

export {
  VOICE_DUAL_TRACK_DEFAULT_MAX_CHARS,
  buildVoiceDualTrackSummary, formatDelegationOutcomeForRealtime,
} from './voice/voice_dual_track.ts';
export type { VoiceDualTrackSummary } from './voice/voice_dual_track.ts';

export {
  VOICE_MILESTONE_MIN_INTERVAL_MS,
  classifyInFlightDelegationIntent, classifyDelegationCreatedWhileBusy,
  formatMilestoneContextHint, isVoiceHangupDelegation, isVoiceHangupUtterance, VoiceMilestoneAnnouncer,
} from './voice/voice_delegation_router.ts';
export type {
  InFlightDelegationIntent, InFlightDelegationDecision,
} from './voice/voice_delegation_router.ts';

export {
  detectRequestedVoiceHost, voiceHostDisplayName, resolveVoiceHostRoute,
  resolveVoiceHostGatewayMeta,
} from './voice/voice_host_router.ts';
export type {
  VoiceHostTarget, VoiceHostAvailability, VoiceHostRoutePlan, VoiceHostTargetMeta,
} from './voice/voice_host_router.ts';

export {
  MAC_GATEWAY_SLOT_KEY, CLOUD_GATEWAY_SLOT_KEY, ACTIVE_DIALOGUE_HOST_KEY,
  LEGACY_GATEWAY_CONNECTION_KEY, LEGACY_CLOUD_DIALOGUE_ENABLED_KEY,
  gatewaySlotStorageKey, gatewaySlotDisplayName, classifyGatewaySlot,
  normalizeGatewaySlotConnection, parseActiveDialogueHost, resolveEffectiveDialogueHost,
  connectionForDialogueHost, primaryRemoteConnection, nextCycledDialogueHost,
  sameGatewaySlotPairing, loadDualSlotGatewayConfig, saveGatewaySlotConnection, saveActiveDialogueHost,
  removeGatewaySlotConnection,
} from './chat/gateway_slots.ts';
export type {
  RemoteGatewaySlot, ActiveDialogueHost, GatewaySlotConnection,
  GatewaySlotClassificationHint, DualSlotGatewayConfig, RemoveGatewaySlotResult,
} from './chat/gateway_slots.ts';

export { attachPeerAdvertisements } from './chat/peer_direct.ts';
export {
  DEVICE_TOOL_PROTOCOL_VERSION, DEVICE_TOOL_PLATFORM_HARMONY,
  DEVICE_TOOL_MAX_RESULT_BYTES, DEVICE_TOOL_DEFAULT_POLL_WAIT_SECONDS,
  DEVICE_TOOL_MAX_POLL_WAIT_SECONDS, DEVICE_TOOL_MAILBOX_CONSENT_KEY,
  DEVICE_TOOL_MAX_TOOL_SPECS_BYTES, HARMONY_DEVICE_TOOLS, HARMONY_DEVICE_TOOL_SPECS,
  defaultDeviceToolConsent, normalizeDeviceToolConsent, hasAnyDeviceToolConsentEnabled,
  requiredConsentForDeviceTool, isDeviceToolConsentGranted,
  buildDeviceCapabilitiesRequest, normalizeDeviceCallPollItem, normalizeDeviceCallPollItems,
  normalizeDeviceCapabilitiesSnapshot, normalizeDeviceCapabilitiesSnapshots,
  resolveDevicePresenceState, devicePresenceLabel, sortOnlineDevicesByPresence, upsertOnlineDevicePresence,
  formatOnlineDeviceToolSpecsForPrompt,
  clampDeviceToolResult, DeviceToolMailboxRunner,
} from './chat/device_tool_mailbox.ts';
export type {
  DeviceToolConsentKey, DeviceToolCallStatus, DeviceToolConsentState,
  DeviceToolSpec, DeviceLanAccelInfo, DevicePresenceState,
  DeviceCapabilitiesRegisterRequest, DeviceCallPollItem, DeviceCallResultPayload,
  DeviceCapabilitiesSnapshot, DeviceToolExecutionOutcome, DeviceToolExecutorPort,
  DeviceToolMailboxTransport, DeviceToolMailboxRunnerOptions,
} from './chat/device_tool_mailbox.ts';

export { createAmberDropTools } from './chat/amber_drop_tools.ts';
export type { AmberDropToolPort, AmberDropBinaryMaterialized } from './chat/amber_drop_tools.ts';

export {
  VOICE_RECONNECT_BACKOFF_DELAYS_MS, VOICE_DEFAULT_MEMORY_BUDGET_CHARS,
  VOICE_DEFAULT_RECENT_SUMMARY_BUDGET_CHARS, VOICE_DEFAULT_RECONNECT_DIGEST_BUDGET_CHARS,
  isVoiceErrorReconnectable, VoiceReconnectPolicy,
  formatVoiceMemoriesForPrompt, buildRecentConversationDigestForVoice,
  buildReconnectTranscriptDigest,
} from './voice/voice_reconnect.ts';
export type { VoiceReconnectScheduleResult } from './voice/voice_reconnect.ts';

export {
  VOICE_RECAP_SHORT_MIN_BULLETS, VOICE_RECAP_SHORT_MAX_BULLETS,
  VOICE_RECAP_LONG_MIN_BULLETS, VOICE_RECAP_LONG_MAX_BULLETS,
  VOICE_RECAP_MAX_BULLETS, VOICE_RECAP_SINGLE_PASS_MAX_CHARS, VOICE_RECAP_CHUNK_MAX_CHARS,
  VOICE_RECAP_MAX_TODOS, VOICE_RECAP_MAX_FACTS,
  resolveVoiceRecapBulletTarget, formatVoiceCallTranscriptForRecap, chunkVoiceCallTranscriptEntries,
  parseVoiceCallRecapLlmOutput, extractVoiceCallRecap, generateVoiceCallRecap,
  deduplicateVoiceTodos, deduplicateVoiceFacts,
} from './voice/voice_call_recap.ts';
export type {
  VoiceExtractedTodo, VoiceExtractedFact, VoiceCallRecapResult,
  VoiceRecapBulletTarget, VoiceCallTranscriptChunk, VoiceCallRecapGenerateOptions,
  ParsedVoiceRecapLlmOutput,
} from './voice/voice_call_recap.ts';

// ===== Cross-Device Wave 2 (#3 Approve Anywhere / #4 DeviceContext / #5 Todo+Rules Sync / #7 Peek+Handoff) =====
export {
  normalizePendingApprovalItem, normalizePendingApprovalsResponse, normalizeApprovalResolveResponse,
  isApprovalResolveWaitingOrSuspended, isApprovalResolveDeniedOrRejected,
  isPendingApprovalExpired, canApprovePendingRemotely, canApprovePendingWithBiometrics,
  needsBiometricForPendingApproval, canApprovePendingByVoice,
  buildApprovalResolveRequest, validateApprovalResolveAction, mergeDualSlotPendingApprovals,
  pendingApprovalSourceLabel, pendingApprovalToVoiceInteraction,
} from './chat/cross_device_approvals.ts';
export type {
  PendingApprovalKind, PendingApprovalRiskLevel, ApprovalResolveDecision, ApprovalResolveStatus,
  PendingApprovalItem, PendingApprovalsListResponse, ApprovalResolveRequest, ApprovalResolveResponse,
  RawPendingApprovalItem, RawPendingApprovalsEnvelope, RawApprovalResolveResponse,
} from './chat/cross_device_approvals.ts';

export {
  DEVICE_CONTEXT_REPORT_ENABLED_KEY, DEVICE_CONTEXT_MIN_INTERVAL_MS,
  DEVICE_CONTEXT_DEFAULT_TTL_SECONDS, DEVICE_CONTEXT_MAX_SUMMARY_CHARS,
  normalizeDeviceNetworkType, normalizeDeviceForegroundState, sanitizeDeviceActiveSummary,
  buildHarmonyDeviceContextPayload, normalizeDeviceContextStatusResponse,
  DeviceContextThrottleGate,
} from './chat/device_context_snapshot.ts';
export type {
  DeviceContextPlatform, DeviceForegroundState, DeviceNetworkType,
  DeviceContextEmptyDomains, DeviceContextSnapshotPutPayload, DeviceContextSnapshotInput,
  DeviceContextSnapshotStatusResponse, RawDeviceContextSnapshotStatus,
} from './chat/device_context_snapshot.ts';

export {
  normalizeSyncTodoItem, normalizeTodoSyncListResponse, normalizeTodoSyncBatchResponse,
  personalTodoToSyncItem, syncTodoToPersonalTodo, mergePersonalTodosLww,
  normalizeProceduralRuleItem, normalizeProceduralRuleListResponse, formatUnifiedSyncHumanSummary,
} from './chat/personal_todo_sync.ts';
export type {
  SyncTodoStatus, SyncTodoItem, TodoSyncListResponse, TodoSyncBatchRequest, TodoSyncBatchResponse,
  RawSyncTodoItem, RawTodoSyncListResponse, RawTodoSyncBatchResponse, PersonalTodoLwwMergeResult,
  ProceduralRuleStatus, ProceduralRuleItem, ProceduralRuleListResponse,
  RawProceduralRuleItem, RawProceduralRuleListResponse, UnifiedSyncSummaryInput,
} from './chat/personal_todo_sync.ts';

export {
  HANDOFF_MAX_RECENT_MESSAGES, HANDOFF_WIRE_RECENT_MESSAGES_LIMIT,
  HANDOFF_MAX_SUMMARY_CHARS, HANDOFF_MAX_MESSAGE_CHARS, HANDOFF_MAX_PAYLOAD_BYTES,
  HANDOFF_MAX_ROUNDTRIP_ID_CHARS, PENDING_ROUNDTRIP_RETENTION_MS, INCOMING_DEVICE_MODEL_PREFIX,
  HANDOFF_CONTINUITY_WHAT_MAX_CHARS, HANDOFF_CONTINUITY_MAX_TOOLS,
  HANDOFF_CONTINUITY_MAX_ARTIFACTS, HANDOFF_CONTINUITY_MAX_MEMORIES,
  HANDOFF_CONTINUITY_MAX_OPEN_LOOPS, HANDOFF_CONTINUITY_PROMPT_MAX_CHARS,
  normalizeRoundtripId, normalizePendingRoundtripReply,
  parseIncomingDeviceSourceName, extractIncomingRoundtripText,
  buildIncomingRoundtripUserMessage, buildCrossDeviceRoundtripSystemPrompt,
  splitRoundtripReplyMessages,
  normalizeHandoffContinuityPacket, serializeHandoffContinuityPacket,
  buildHandoffContinuityPacket, formatCrossDeviceContinuityBlock,
  HANDOFF_CONTINUITY_COMPACT_MAX_CHARS,
  normalizeHandoffRecentMessages, normalizeConversationHandoffItem, normalizeConversationHandoffListResponse,
  validateHandoffCreateRequest, buildHandoffCreateRequestFromMessages, serializeHandoffWirePayload,
  pickLatestIncomingHandoff, buildHandoffContinuationDraft, buildHandoffContinuationConversation,
  extractHandoffOriginFromConversation, extractMessagesAfterHandoffOrigin, selectDefaultHandoffTarget,
  latestHandoffResult, buildReturnResultHandoffRequest, buildReturnResultCrossDeviceCard,
  formatRemoteResultHumanText, buildRemoteResultAssistantMessage,
} from './chat/conversation_handoff.ts';
export type {
  FormatContinuityBlockAttachment, FormatContinuityBlockOptions, RemoteResultMessageInput,
  HandoffHost, HandoffKind, HandoffOriginPointer,
  PendingRoundtripReplyState, PendingRoundtripReply, RawPendingRoundtripReply,
  HandoffContinuityMode, HandoffActiveTaskStatus,
  HandoffToolSummary, HandoffArtifactRef, HandoffContinuityPacket,
  RawHandoffToolSummary, RawHandoffArtifactRef, RawHandoffContinuityPacket,
  BuildContinuityPacketOptions,
  HandoffMessageAttachment, HandoffRecentMessage, HandoffBuildOptions,
  ConversationHandoffCreateRequest, ConversationHandoffItem,
  ConversationHandoffListResponse, ConversationHandoffDeleteResponse,
  RawHandoffMessageAttachment, RawHandoffRecentMessage, RawConversationHandoffItem,
  RawConversationHandoffListResponse, RawConversationHandoffDeleteResponse,
} from './chat/conversation_handoff.ts';

// ===== Plan A Phase 1: Device Real-time Continuity & Top Bar 7-State Dynamic Slot =====
export {
  DEVICE_EVENTS_DEFAULT_WAIT_SECONDS, DEVICE_EVENTS_MAX_WAIT_SECONDS,
  DEVICE_CHECKPOINT_MAX_RECENT_MESSAGES, DEVICE_CHECKPOINT_TTL_MS, DEVICE_CHECKPOINT_FRESH_WINDOW_MS,
  normalizeDeviceEvent, normalizeDeviceEventsResponse,
  normalizeDeviceSessionCheckpoint, normalizeDeviceCheckpointsResponse,
  buildDeviceSessionCheckpointRequest, serializeDeviceSessionCheckpointRequest,
  deviceCheckpointFreshUntil, pickLatestFreshCheckpoint, checkpointToConversationHandoffItem,
  makeHandoffContinuityId, makeCheckpointContinuityId, buildHandoffAutoGreetPrompt,
  normalizePendingConversationContinuity,
} from './chat/device_continuity.ts';
export type {
  DeviceEventType, DeviceEvent, RawDeviceEvent, DeviceEventsResponse, RawDeviceEventsResponse,
  DeviceSessionCheckpoint, RawDeviceSessionCheckpoint, DeviceSessionCheckpointUpsertRequest,
  DeviceCheckpointsResponse, RawDeviceCheckpointsResponse,
  ContinuityLocalAttachment, RawPendingConversationContinuity, PendingConversationContinuity,
} from './chat/device_continuity.ts';

export { resolveTopBarDynamicSlot } from './chat/top_bar_dynamic_slot.ts';
export type {
  TopBarDynamicSlotKind, TopBarDynamicTintRole, TopBarDynamicSlotInput, TopBarDynamicSlotModel,
} from './chat/top_bar_dynamic_slot.ts';

// ===== Cross-Device Unified Contract (2026-12-03 P0 + 2026-12-04 Phase 2) =====
export {
  CROSS_DEVICE_CARD_KINDS, CROSS_DEVICE_CARD_STATUSES,
  normalizeCrossDeviceCardKind, normalizeCrossDeviceCardStatus,
  makeCrossDeviceCard, makeScreenCrossDeviceCard, makeResultCrossDeviceCard,
  makeFileCrossDeviceCard, makeApprovalCrossDeviceCard, makeHandoffCrossDeviceCard,
  makeOrchestrationCrossDeviceCard,
  serializeCardAttachments, crossDeviceResultMessageParts,
  readScreenCardPayload, readResultCardPayload, readFileCardPayload,
  readApprovalCardPayload, readHandoffCardPayload, readOrchestrationCardPayload,
  upsertOrchestrationStep, normalizeOrchestrationCardFromWire, readDeviceCallResult,
  updateCrossDeviceCardStatus, formatCrossDeviceCardForModel, formatCrossDeviceCardAttribution,
  findCrossDeviceCardInConversation, upsertCrossDeviceCardInConversation, preserveCrossDeviceCardWrites,
} from './chat/cross_device_card.ts';
export type {
  CrossDeviceCardAttachment, ScreenCardPayload, ResultCardPayload, FileCardPayload,
  ApprovalCardPayload, HandoffCardPayload,
  OrchestrationStepStatus, OrchestrationStep, OrchestrationFinalResult,
  OrchestrationCardPayload, OrchestrationCardInput,
  CrossDeviceCardInit,
  ScreenCardInput, ResultCardInput, FileCardInput, ApprovalCardInput, HandoffCardInput,
  UpsertCrossDeviceCardOptions,
} from './chat/cross_device_card.ts';

export {
  normalizeCrossDeviceCallResponse, normalizeCrossDeviceCallReceipt, normalizeCrossDeviceInboxResponse,
  CrossDeviceInboxDeduper,
  defaultCrossDeviceApiSupport, isCrossDeviceEndpointUnsupportedStatus, markCrossDeviceFeatureUnsupported,
  deviceSupportsScreenPeek, deviceSupportsScreenRecord, deviceSupportsSendFile, deviceSupportsHandoff,
  humanCapabilityLabel, humanPlatformLabel, buildRecentCrossDeviceActivities,
} from './chat/cross_device_contract.ts';
export type {
  CrossDeviceCallStatus, CrossDeviceCallRequest, CrossDeviceCallError, CrossDeviceCallResponse,
  RawCrossDeviceCallError, RawCrossDeviceCallResponse, CrossDeviceCallReceipt, RawCrossDeviceCallReceipt,
  RawCrossDeviceInboxResponse, CrossDeviceInboxResponse,
  CrossDeviceApiFeature, CrossDeviceApiSupportState, CrossDeviceActivityKind, CrossDeviceActivityItem,
} from './chat/cross_device_contract.ts';

export {
  createCrossDeviceTools,
  makeSendToDeviceOutboundAuthorization,
  makeUserHandoffOutboundAuthorization,
  makeDelegateOutboundAuthorization,
  buildCrossDeviceOutboundAuthorizationFromTool,
  matchesCrossDeviceOutboundAuthorization,
  describeCrossDeviceOutboundConfirmation,
} from './chat/cross_device_tools.ts';
export {
  ScreenRelayTracker, isScreenCaptureTool, readDeviceCallScreenshot,
  makeProcessScreenshot, isProcessScreenshot, isToolScreenFileCard, isProcessScreenCard,
  canRefreshScreenCard, collectProcessScreenshots,
} from './chat/screen_capture.ts';
export {
  HEAVY_LIST_APP_TREE_NODE_LIMIT, HEAVY_LIST_APP_TREE_TIMEOUT_MS,
  ACTION_WAIT_FAST_MS, ACTION_WAIT_MEDIUM_MS, ACTION_WAIT_LAUNCH_MS, ACTION_WAIT_DEFAULT_MS,
  HEAVY_LIST_APPS, matchHeavyListApp, isRemoteScreenControlToolName,
  resolveActionSettleWaitMs, enhanceCrossDeviceScreenCallArgs,
  isExplicitSingleStepScreenInstruction, tryBuildDeterministicScreenShortCircuit,
} from './chat/screen_fast_path.ts';
export type { HeavyListAppDescriptor } from './chat/screen_fast_path.ts';
export type { DeviceCallScreenshot } from './chat/screen_capture.ts';
export type {
  CrossDeviceOutboundAction, CrossDeviceOutboundScope, CrossDeviceOutboundAuthorization,
  CrossDeviceSendToDeviceInput, CrossDeviceSendToDeviceOutcome,
  CrossDeviceScreenSnapshotOutcome, CrossDeviceScreenRecordOutcome, CrossDeviceSendFileOutcome,
  CrossDeviceHandoffOutcome, CrossDeviceDelegateOutcome, CrossDeviceRelayReceiveOutcome,
  CrossDeviceToolPort,
} from './chat/cross_device_tools.ts';

export {
  SSE_IDLE_TIMEOUT_MS, SSE_POLL_FALLBACK_DELAY_MS, SSE_RECONNECT_BACKOFF_MS,
  normalizeCrossDeviceSseEnvelope, CrossDeviceSseParser, computeSseReconnectDelayMs,
  shouldFallbackToPolling,
  LAN_CONNECT_TIMEOUT_MS, LAN_MAX_FILE_BYTES, LAN_OVER_8MB_FALLBACK_MESSAGE,
  normalizeLanAccelInfo, normalizeLanTicketResponse, buildLanTicketHeaderValue,
  parseCrossDeviceDeepLinkUri, parseCrossDeviceDeepLink,
  findOnlineCloudMacDevice, evaluateMacMigrationStatus, shouldRouteMacViaCloud,
  parseSseSyncHint, parseSseDialogueProcess,
} from './chat/cross_device_events.ts';
export type {
  CrossDeviceSseEventType, CrossDeviceSseState, CrossDeviceSseEnvelope, RawCrossDeviceSseEnvelope,
  CrossDeviceSseFrame, CrossDeviceSseParserCallbacks,
  LanTicketScope, LanTicketRequest, LanTicketResponse, RawLanAccelInfo, RawLanTicketResponse,
  CrossDeviceDeepLinkKind, CrossDeviceDeepLinkTarget, MacMigrationStatus,
  SseSyncHintPayload, SseDialogueProcessPayload,
} from './chat/cross_device_events.ts';

export {
  DEFAULT_REVEAL_HANDOFF_TIMEOUT_MS, DEFAULT_BUBBLE_REVEAL_SAFETY_MS,
  returnResultDedupKey, hasPendingParagraphBubbleReveal,
  ReturnResultTimingGateController, getReturnResultTimingGate,
} from './chat/return_result_timing_gate.ts';
export type {
  ReturnResultDeliveryStatus, ReturnResultBusyChecker, ReturnResultApplier,
} from './chat/return_result_timing_gate.ts';

// ===== GenUI 2.0 Wave 1: Top-level fence classifier & streaming artifact triage =====
export {
  GENUI_FENCE_TAGS, STREAMING_FRONTEND_CLASSIFY_MAX_UTF8_BYTES,
  supportsInlineStreamingPreview, isGenUiFenceTag, isLegacyWidgetFenceTag,
  trimHorizontalWhitespace, parseGenUiOpeningFence, isGenUiClosingFence,
  mayStartGenUiFence, trailingLineMayBecomeClosingFence, GenUiBlockContext,
  scanTopLevelFences, displayGenUiFallbackText, utf8Prefix,
  extractStreamingWidgetBody, classifyStreamingFrontendArtifact,
  streamingFrontendArtifactTitle, hasTopLevelGenUiOrWidgetFence,
  stripTopLevelGenUiFences, isDeckHtmlDocument, extractDeckSlideDocuments,
} from './chat/genui_fence.ts';
export type {
  GenUiFenceTag, GenUiFenceMarker, StreamingFrontendArtifact,
  GenUiOpeningFence, ActiveGenUiFence, ScannedTopLevelFence,
} from './chat/genui_fence.ts';

// ===== GenUI 2.0 Wave 2: Native contract, validator, reducer, planner & turn arbiter =====
export {
  GENUI_PROTOCOL_VERSION, GENUI_MODE_NATIVE, GENUI_MODE_LIVE, GENUI_ROOT_NODE_ID,
  GENUI_SURFACE_METADATA_KEY, GENUI_EVENT_METADATA_KEY,
  RENDER_NATIVE_UI_TOOL_NAME, RENDER_LIVE_WIDGET_TOOL_NAME,
  GENUI_MAX_NODES, GENUI_MAX_DEPTH, GENUI_MAX_NATIVE_BYTES, GENUI_MAX_LIVE_BYTES,
  GENUI_ICONS, GENUI_DEFAULT_MAX_LIVE_CHARS, GENUI_MAX_LINE_BYTES, GENUI_MAX_PATCH_OPS,
  GENUI_MAX_FORMULA_DEPTH, GENUI_MAX_FORMULA_OPS, GENUI_MAX_ID_LENGTH,
  GENUI_FORMULA_ERROR_DISPLAY_TEXT, GENUI_FORBIDDEN_KEYS,
  GENUI_ALLOWED_FORMULA_FUNCTIONS, GENUI_ALLOWED_ACTIONS,
  GENUI_ALLOWED_CHART_KINDS, GENUI_ALLOWED_LIVE_RUNTIMES,
  GENUI_PRIMITIVES, RENDER_NATIVE_UI_TOP_LEVEL_KEYS, RENDER_LIVE_WIDGET_TOP_LEVEL_KEYS,
  isValidGenUiIdentifier, isGenUiRenderToolName, genUiPrimitiveFromWireName,
  supportedGenUiRenderKeys, renderNativeUiInputSchema, renderNativeUiToolSchemaJson,
  renderLiveWidgetInputSchema, renderLiveWidgetToolSchemaJson,
  createRenderNativeUiToolDeclaration, createRenderLiveWidgetToolDeclaration,
  buildGenUiPromptGuidance, serializeGenUiSurfaceSnapshot,
  parseGenUiSurfaceSnapshotObject, parseGenUiSurfaceSnapshot,
  serializeGenUiEventReceipt, parseGenUiEventReceiptObject, parseGenUiEventReceipt,
  readGenUiSurfaceRawFromMetadata, readGenUiEventFromMetadata,
  mergeGenUiSurfaceMetadata, removeGenUiSurfaceMetadata,
  validateGenUiFormula, hasGenUiFormulaCycle, getGenUiFormulaDataDependencies,
  genUiCondition, evaluateGenUiFormulas, collectVisibleGenUiBindings, buildGenUiEventSubmission,
} from './chat/genui_contract.ts';
export type {
  GenUiBindDirection, GenUiPrimitiveCategory, GenUiPrimitiveWireName, GenUiPrimitiveSpec,
  GenUiPromptGuidanceOptions, GenUiSurfaceSnapshot, GenUiEventReceipt,
  GenUiValidationDiagnostics, GenUiEvaluationResult, GenUiSubmissionPayload,
} from './chat/genui_contract.ts';

export {
  GENUI_MAX_JSON_NESTING, checkGenUiJsonSafety, validateAndAutoFixGenUi,
} from './chat/genui_validator.ts';
export type { GenUiValidationOutcome } from './chat/genui_validator.ts';

export {
  GenUiStreamReducer, fromRenderNativeToolInput, fromRenderLiveToolInput,
  validatePersistedGenUiSurface, splitTopLevelGenUiFences,
} from './chat/genui_reducer.ts';
export type {
  GenUiSurfaceLifecycle, GenUiReducerState, GenUiStreamReducerOptions, GenUiSplitTextSegment,
} from './chat/genui_reducer.ts';

export {
  GENUI_FULL_HTML_RENDERER, GENUI_LOCAL_RUNTIME_BASE,
  GENUI_LOCAL_MOTION_URL, GENUI_LOCAL_LUCIDE_URL, GENUI_LOCAL_THREE_URL,
  NO_WIDGET_REQUIREMENT, makeGenerativeUiSetting,
  stripVisualRouteTagsForDisplay, isGenUiToolMediatedRequest,
  classifyGenUiVisualRoute, isGenUiCasualOrSimpleFact,
  shouldOfferAutonomousNativeUi, shouldOfferAutonomousLiveWidget,
  genUiWidgetRequirement, buildGenUiPlannerPrompt,
} from './chat/genui_planner.ts';
export type {
  GenerativeUiSetting, VisualRoute, GenerativeUiWidgetRequirement, GenUiPlannerPromptOptions,
} from './chat/genui_planner.ts';

export {
  GENUI_ALREADY_HANDLED_TOOL_OUTPUT_JSON, GENUI_ALREADY_HANDLED_REASON,
  genUiSourcePriority, GenUiTurnArbiter, isDirectBindableTool,
  projectHarmonySearchOutput, bindDirectGenUiToolResult,
  formatGenUiToolFailureReason, executeRenderNativeUiToolCall,
  executeRenderLiveWidgetToolCall, attachDirectBoundSurfaceIfEligible,
  toolOutputSurfaceJson, finalizeAssistantGenUiFences, findMatchingGenUiReceipts, canSubmitGenUiReceipt,
} from './chat/genui_turn.ts';
export type {
  GenUiTurnOwnerKey, GenUiSurfaceSourceKind, GenUiTurnLockPhase,
  GenUiTurnCheckpoint, GenUiArbitrationDecision, GenUiToolExecutionResult,
} from './chat/genui_turn.ts';
export type { GenUiToolLoopConfig } from './chat/tool_loop.ts';

// ===== GenUI 2.0 Wave 3: Offline Live sandbox, height/pool policy & MCP Apps Bridge =====
export {
  GENUI_LIVE_DOC_BASE_URL, GENUI_LIVE_RUNTIME_BASE_URL, GENUI_LIVE_SCRIPT_SOURCE_POLICY,
  GENUI_LIVE_INLINE_MAX_HEIGHT_VP, GENUI_LIVE_INLINE_MIN_HEIGHT_VP,
  GENUI_LIVE_DEFAULT_HEIGHT_VP, GENUI_LIVE_HEIGHT_DELTA_THRESHOLD_VP,
  GENUI_POOL_MAX_INLINE_WEB, GENUI_POOL_MAX_INTERACTIVE_LIVE,
  GENUI_POOL_OFFSCREEN_RECLAIM_MS, GENUI_POOL_MAX_STATE_CACHE,
  GENUI_POOL_MAX_STATE_BYTES, GENUI_POOL_MAX_CRASH_REBUILDS,
  defaultGenUiLiveThemeTokens, genUiLiveThemeTokenMap, buildGenUiLiveThemeStyleBlock,
  genUiMediaRequestKey, allowedGenUiRuntime, resolveGenUiLiveRuntimeAsset, canonicalGenUiLiveRuntimeUrl, rewriteGenUiLiveRuntimeUrls,
  buildGenUiLiveMetaCsp, buildGenUiLiveHeaderCsp, buildGenUiLiveResponseHeaders,
  prepareGenUiLiveInlineDocument, GenUiLiveHeightPolicy, GenUiLivePoolPolicy,
} from './chat/genui_live.ts';
export type {
  GenUiLiveRuntimeName, GenUiLiveThemeTokens, GenUiLiveResponseHeader,
  GenUiLivePreparedDocument, GenUiLivePreparationOutcome, PrepareGenUiLiveOptions,
  GenUiPoolSlotKind, GenUiPoolSlotRecord, GenUiPoolAcquireResult,
} from './chat/genui_live.ts';

export {
  GENUI_MCP_HANDLER_NAME, GENUI_MCP_PROTOCOL_VERSION,
  GENUI_MCP_MAX_INBOUND_BYTES, GENUI_MCP_MAX_EXPORTED_STATE_BYTES,
  GENUI_MCP_MAX_MODEL_CONTEXT_BYTES, GENUI_MCP_MAX_MESSAGE_CHARS,
  hostContextToJsonObject, filterGenUiMcpModelContext, extractGenUiMcpUserMessageText,
  GenUiMcpAppsBridge, buildGenUiMcpPageBootstrapHtml,
} from './chat/genui_mcp_apps.ts';
export type {
  GenUiMcpDisplayMode, GenUiMcpHostContext, GenUiMcpPendingMessageConfirmation,
  GenUiMcpOutboundNotification, GenUiMcpBridgeCallbacks,
} from './chat/genui_mcp_apps.ts';
export { VoiceReceiptQueue, receiptReport, RECEIPT_TTL_MS, AWAITING_RETURNS_KEY, updateAwaitingReturn } from './chat/cross_device_receipts.ts';
export type { DeviceReceipt } from './chat/cross_device_receipts.ts';
