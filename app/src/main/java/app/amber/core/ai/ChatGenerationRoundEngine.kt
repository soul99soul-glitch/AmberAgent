package app.amber.core.ai

import app.amber.feature.voice.voiceClip
import app.amber.feature.cron.cronAssignment
import app.amber.core.ai.generative.GenerativeUiWidgetRequirement
import android.content.Context
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import app.amber.ai.core.MessageRole
import app.amber.ai.core.SYSTEM_PROMPT_CACHE_CONTROL_METADATA
import app.amber.ai.core.SYSTEM_PROMPT_CACHE_EPHEMERAL
import app.amber.ai.core.merge
import app.amber.ai.provider.Modality
import app.amber.ai.provider.magpie.isMagpie
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.MessageStreamAccumulator
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.handleMessageChunk
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.ai.util.ImageEncodingException
import app.amber.ai.util.MediaEncodingException
import app.amber.ai.util.earlierTurnMediaPlaceholder
import app.amber.ai.util.historicalMediaPlaceholder
import app.amber.ai.util.localFileFromUrl
import app.amber.ai.util.generatedImagePreview
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.core.ai.transformers.transforms
import app.amber.core.ai.transformers.OcrStrings
import app.amber.core.ai.generative.GenerativeUiPlanner
import app.amber.core.ai.generative.GenerativeWidgetCopy
import app.amber.core.ai.generative.GenerativeUiRepairPolicy.visibleWidgetIssue
import app.amber.core.ai.generative.GenerativeUiRepairPolicy.hasMeaningfulVisibleAssistantText
import app.amber.core.ai.generative.GenerativeUiRepairPolicy.withDocumentProseOrNotice
import app.amber.core.ai.generative.GenerativeUiRepairPolicy.withGenerativeUiVisibleFallbackPrompt
import app.amber.core.ai.generative.GenerativeUiRepairPolicy.withLocalGenerativeUiFallbackWidget
import app.amber.core.automation.isVisibleMainChatMediaDelivery
import app.amber.core.automation.mainChatScreenProjection
import app.amber.core.context.ConversationContextEngine
import app.amber.feature.macgateway.CrossDeviceContinuityBuilder
import app.amber.feature.macgateway.CrossDeviceContinuityStore
import app.amber.core.context.PreparedContextEditor
import app.amber.core.context.quotePreview
import app.amber.core.utils.appLocale
import app.amber.core.memory.recall.MemoryRecallStore
import app.amber.core.repository.ConversationRepository
import app.amber.agent.BuildConfig
import app.amber.agent.R
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

private const val TAG = "GenerationRoundEngine"
private const val PERF_TAG = "AmberChatPerf"
internal const val LOCAL_REPLY_CONTEXT_METADATA = "local_reply_context"
// 2026-05-15 — flush cadence rationale.
//
// Was 200ms historically. User feedback after that: "一坨一坨蹦出来", not
// "一个字一个字蹦出来 like Claude Code CLI". Tried 16ms in 1.8.12 — fixed
// the chunk-reveal feel but user reported "往上滚动的帧数好像变低了". Root
// cause of the regression: 16ms means up to 60 Compose recompose +
// Markdown parse schedule + LazyColumn item re-layout + animateScrollBy
// cancel-and-restart cycles per second. Even with Markdown parse off the
// main thread (mapLatest on Dispatchers.Default), the recompose+layout
// chain itself eats enough budget on a mid-range device to choke user
// gesture scroll and the streaming auto-scroll animation.
//
// 33ms (~30Hz) is the sweet spot:
//   - SSE chunks from real providers arrive every 50-200ms (5-20 tokens
//     each on the fast end). 33ms is below that floor, so a chunk-arrival
//     reaches the UI on the very next 33ms tick — practically immediate.
//     The only case where 33ms differs from 16ms is when two chunks land
//     <33ms apart, which is rare and not perceptually distinguishable
//     anyway (one tick visually = one font row).
//   - Halves the per-second recompose budget vs 16ms, freeing CPU for
//     scroll animation interpolation and gesture handling.
//
// If a future profile shows this is still too aggressive, the next stop
// is 50ms. Do not tie this producer-side flush to 120Hz: high-refresh
// smoothness should come from the lightweight display/reveal layer, while
// Markdown parse/layout stays on a lower-frequency budget.
private const val STREAM_UI_FLUSH_INTERVAL_MS = 33L
/**
 * The production [GenerationRoundEngine]: one model round end-to-end —
 * session defaults, memory recall, system-prompt assembly, context-engine
 * preparation, input transforms, provider streaming/completion with retry,
 * and the Generative-UI / vision fallbacks.
 *
 * The loop policy around the round (budget, exposure, approval, ledger,
 * dispatch) lives in [DefaultRunKernel]; this engine never makes loop
 * decisions.
 */
class ChatGenerationRoundEngine(
    private val context: Context,
    private val providerCatalog: ProviderCatalog,
    private val json: Json,
    private val memoryRecallStore: MemoryRecallStore,
    private val conversationRepo: ConversationRepository,
    private val aiLoggingManager: AILoggingManager,
    private val conversationContextEngine: ConversationContextEngine,
    private val agentSoulStore: app.amber.feature.prompts.AgentSoulStore? = null,
) : GenerationRoundEngine {

    override suspend fun generateRound(
        request: GenerationRoundRequest,
        onUpdateMessages: suspend (GenerationUpdate) -> Unit,
    ): GenerationRoundOutcome {
        val settings = request.settings
        val transformers = request.transformers
        val model = request.model
        val provider = settings.provider ?: error("Provider not found")
        val providerImpl = providerCatalog.text(provider)
        // Magpie already exhausted the safe pre-body retries. Never replay a partial stream.
        val magpie = providerImpl.isMagpie
        val tools = request.tools
        val memories = request.memories
        val stream = request.stream
        val processingStatus = request.processingStatus
        val conversation = request.conversation
        val speculativeRunner = request.speculativeRunner
        val loopBudgetPrompt = request.loopBudgetPrompt
        val responsesResume = request.responsesResume
        val perfEnabled = BuildConfig.DEBUG && runCatching { Log.isLoggable(PERF_TAG, Log.DEBUG) }.getOrDefault(false)
        val ocrStrings = OcrStrings.from(context)
        val generativeWidgetCopy = GenerativeWidgetCopy.from(context)

        var messages: List<UIMessage> = request.messages
        val sessionDefaults = settings.defaults
        val contextStartedAt = if (perfEnabled) System.nanoTime() else 0L
        val triggerIndex = messages.indexOfLast { it.id == request.firstTurnUserId }
        val scheduled = messages.getOrNull(triggerIndex)?.cronAssignment() != null
        // Only the provider copy starts at this trigger. With no earlier IDs in scope, prior
        // execution summaries are ineligible for injection by ConversationContextEngine too.
        val historySource = if (scheduled) messages.drop(triggerIndex) else messages
        val history = if (conversation != null) {
            PreparedContextEditor.projectHistory(historySource, request.firstTurnUserId)
        } else {
            historySource
        }
        val vision = Modality.IMAGE in model.inputModalities
        val withObservations = withScreenCaptureForModel(history, vision, request.firstTurnUserId, historySource)
        val observation = withObservations.getOrNull(history.size)?.let {
            materializeGeneratedImages(it, conversation?.id?.let { id -> File(context.filesDir, "chat_images/$id") })
        }
        val preparedContext = conversationContextEngine.prepareContext(
            conversation = conversation,
            settings = settings.context,
            messages = if (observation == null) withObservations else withObservations.dropLast(1),
            tools = tools,
            contextMessageSize = sessionDefaults.contextMessageSize,
            currentUserId = request.firstTurnUserId,
            jevRunKey = request.runId,
        )
        if (perfEnabled) {
            Log.d(PERF_TAG, "round.prepareContext step=${request.stepIndex} messages=${preparedContext.messages.size} elapsedMs=${(System.nanoTime() - contextStartedAt) / 1_000_000.0}")
        }

        // Persistent continuity background: injected on every turn while active (compact 800-char
        // budget once context compaction has produced a summary, full 2,400-char budget otherwise).
        val continuityContextPrompt = conversation?.id?.takeIf { request.useConversationContinuity }?.let { convId ->
            CrossDeviceContinuityStore.activeRecord(context, convId.toString())?.let { record ->
                CrossDeviceContinuityBuilder.formatSystemContextBlock(
                    record = record,
                    compact = preparedContext.compressionApplied,
                )
            }
        }.orEmpty()

        val quotedInputs = mutableMapOf<Uuid, MutableList<UIMessage>>()
        var providerCurrentUserId: Uuid? = null
        val promptMessages = sanitizeMessagesForModelRound(preparedContext.messages.map { it.withChatSyncSource() }) { user, providerUserId ->
            if (user.id == request.firstTurnUserId) providerCurrentUserId = providerUserId
            val reply = user.replyTo
            if (providerCurrentUserId != null && reply != null && !reply.unavailable && reply.conversationId == conversation?.id?.toString()) {
                quotedInputs.getOrPut(providerUserId) { mutableListOf() }.add(user)
            }
        }
        val memoryStartedAt = if (perfEnabled) System.nanoTime() else 0L
        val memoryContextPrompt = memoryRecallStore.buildPrompt(
            settings = settings.memory,
            messages = promptMessages.filterNot { it.role == MessageRole.SYSTEM },
            locale = context.appLocale(),
            runKey = request.runId,
            allowSemantic = conversation == null,
            recordUsage = !settings.isolateAgentPersona,
            conversationId = conversation?.id?.toString(),
        )
        if (perfEnabled) {
            Log.d(PERF_TAG, "round.memory step=${request.stepIndex} elapsedMs=${(System.nanoTime() - memoryStartedAt) / 1_000_000.0}")
        }
        // Number only the outbound copy, before adjacent user messages lose their individual ids.
        val outbound = request.projectQuoteIds?.takeIf {
            tools.any { tool -> tool.name == app.amber.core.ai.tools.QUOTE_REPLY_TOOL_NAME }
        }?.let { project ->
            sanitizeMessagesForModelRound(project(preparedContext.messages).map { it.withChatSyncSource() })
        } ?: promptMessages
        val baseObservedPrompt = observation?.let { sanitizeMessagesForModelRound(outbound + it) } ?: outbound
        val transientPrompt = request.transientInternalUserPrompt?.trim()?.takeIf { it.isNotEmpty() }
        val observedPrompt = if (transientPrompt != null) {
            val prefix = if (baseObservedPrompt.none { it.role == MessageRole.USER }) {
                emptyList()
            } else {
                baseObservedPrompt
            }
            sanitizeMessagesForModelRound(
                prefix + UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(transientPrompt))),
            )
        } else {
            baseObservedPrompt
        }
        val systemParts = buildSystemPromptParts(
            settings = settings,
            model = model,
            messages = promptMessages,
            scheduled = scheduled,
            tools = tools,
            memoryContextPrompt = memoryContextPrompt,
            loopBudgetPrompt = loopBudgetPrompt,
            continuityContextPrompt = continuityContextPrompt,
            extraSystemPrompt = request.extraSystemPrompt.orEmpty(),
        )
        suspend fun prepareInternalMessages(forceImageToText: Boolean = false): List<UIMessage> =
            buildList {
                if (systemParts.isNotEmpty()) add(UIMessage(role = MessageRole.SYSTEM, parts = systemParts))
                addAll(
                    prepareOutboundMediaMessages(
                        messages = observedPrompt,
                        model = model,
                        provider = provider,
                        currentUserId = providerCurrentUserId,
                        compressionApplied = preparedContext.compressionApplied,
                    )
                )
            }.transforms(
                transformers = transformers,
                context = context,
                model = model,
                settings = settings.transformers,
                processingStatus = processingStatus,
                forceImageToText = forceImageToText,
            )

        val internalMessages = prepareInternalMessages()
        val canUseVisionFallback = model.inputModalities.contains(Modality.IMAGE) && internalMessages.hasImageParts()

        val attempts = ProviderAttemptExecutor(
            model = model,
            provider = provider,
            gateway = providerImpl,
            json = json,
            conversationId = conversation?.id?.toString(),
            systemParts = systemParts,
            runId = request.runId,
            stepIndex = request.stepIndex,
            events = request.events,
            // The internal trigger is request-only and must stay out of durable prompt previews.
            durablePath = request.durablePath && transientPrompt == null,
            perfEnabled = perfEnabled,
            currentUserId = providerCurrentUserId,
            budgetOwnerId = request.budgetOwnerId,
            withReplyContext = { providerMessages ->
                if (quotedInputs.isEmpty() || conversation == null) providerMessages
                else {
                    // Recheck the selected targets on every wire attempt, including retries after deletion.
                    val visible = conversationRepo.getConversationById(conversation.id)?.currentMessages.orEmpty()
                    providerMessages.map { message ->
                        val inputs = quotedInputs[message.id]
                        if (inputs == null || message.role != MessageRole.USER) message
                        else message.copy(parts = message.parts + inputs.mapNotNull { it.replyContextPart(visible) })
                    }
                }
            },
        )

        val baseMessages: List<UIMessage> = messages
        messages = baseMessages
        val params = TextGenerationParams(
            model = model,
            temperature = settings.temperature,
            topP = settings.topP,
            maxTokens = sessionDefaults.maxTokens,
            tools = tools,
            reasoningLevel = sessionDefaults.reasoningLevel,
            customHeaders = buildList {
                addAll(settings.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(settings.customBodies)
                addAll(model.customBodies)
            },
            responsesResume = responsesResume,
            // Stable conversation owner; standalone calls get a fresh UUID here.
            sessionId = conversation?.id?.toString() ?: Uuid.random().toString(),
        )
        val requirement = if (scheduled) GenerativeUiWidgetRequirement.None else
            GenerativeUiPlanner.widgetRequirement(settings.generativeUi, messages)
        suspend fun runAttempt(
            providerMessages: List<UIMessage>,
            attemptParams: TextGenerationParams,
            kind: String,
        ) {
            // When driven by an ephemeral internal user prompt (no persisted user node at the tail),
            // seed a fresh assistant message so chunks never merge into a preceding assistant/card node.
            val attemptBaseMessages = if (transientPrompt != null) {
                baseMessages + UIMessage(modelId = model.id, role = MessageRole.ASSISTANT, parts = emptyList())
            } else {
                baseMessages
            }
            if (!stream) {
                val chunk = attempts.complete(providerMessages, attemptParams, kind)
                messages = attemptBaseMessages.handleMessageChunk(chunk = chunk, model = model)
                chunk.usage?.let { usage ->
                    messages = messages.mapIndexed { index, message ->
                        if (index == messages.lastIndex) {
                            message.copy(
                                usage = message.usage.merge(usage)
                            )
                        } else {
                            message
                        }
                    }
                }
                return
            }
            val chunks = attempts.stream(providerMessages, attemptParams, kind)
            val accumulator = MessageStreamAccumulator(attemptBaseMessages, model)
            val toolsByName = if (speculativeRunner != null) tools.associateBy { it.name } else emptyMap()
            var lastFlushAt = 0L
            chunks.collect { chunk ->
                accumulator.append(chunk)
                val now = System.currentTimeMillis()
                if (lastFlushAt == 0L || now - lastFlushAt >= STREAM_UI_FLUSH_INTERVAL_MS) {
                    messages = accumulator.snapshot()
                    speculativeRunner?.observe(
                        messages.lastOrNull()?.getTools().orEmpty(),
                        toolsByName,
                    )
                    onUpdateMessages(GenerationUpdate.streamingTail(messages))
                    lastFlushAt = now
                }
            }
            messages = accumulator.snapshot()
            speculativeRunner?.observe(
                messages.lastOrNull()?.getTools().orEmpty(),
                toolsByName,
            )
        }

        var outputLimitReached = false
        runProviderCallWithRetry(
            retrySetting = if (magpie) settings.generationRetry.copy(enabled = false) else settings.generationRetry,
            processingStatus = processingStatus,
            providerName = provider.name,
            modelName = model.displayName,
            onBeforeRetry = {
                messages = baseMessages
                onUpdateMessages(GenerationUpdate.full(messages))
            },
        ) {
            aiLoggingManager.addLog(
                AILogging.Generation(
                    params = params,
                    messages = baseMessages,
                    providerSetting = provider,
                    stream = stream,
                )
            )
            try {
                runAttempt(internalMessages, params, "primary")
            } catch (error: Throwable) {
                if (magpie || !canUseVisionFallback || !shouldFallbackToVisionRecognition(error)) throw error
                processingStatus.value = ocrStrings.visionFallback
                runAttempt(prepareInternalMessages(forceImageToText = true), params, "vision_fallback")
            }
            outputLimitReached = attempts.outputLimitReached
            val issue = messages.visibleWidgetIssue(requirement, generativeWidgetCopy)
            if (issue != null && !messages.hasPendingToolCalls()) {
                val primary = messages
                val documentRequested = requirement.expectFullHtmlDeck || requirement.expectSlides
                processingStatus.value = if (requirement.expectSlides) {
                    generativeWidgetCopy.repairingPresentation
                } else {
                    generativeWidgetCopy.switchingToVisibleOutput
                }
                // Both transports retry once, without replaying tools from the original turn.
                try {
                    runAttempt(
                        internalMessages.withGenerativeUiVisibleFallbackPrompt(requirement, issue),
                        params.copy(tools = emptyList()),
                        "generative_ui_repair",
                    )
                } catch (error: java.io.IOException) {
                    currentCoroutineContext().ensureActive()
                    if (!documentRequested || !primary.hasMeaningfulVisibleAssistantText()) throw error
                    messages = primary.withDocumentProseOrNotice(model, generativeWidgetCopy.incompleteFullHtmlMessage)
                    onUpdateMessages(GenerationUpdate.full(messages))
                    return@runProviderCallWithRetry
                }
                val primaryOutputLimit = outputLimitReached
                outputLimitReached = attempts.outputLimitReached
                if (!messages.hasPendingToolCalls() && messages.visibleWidgetIssue(requirement, generativeWidgetCopy) != null) {
                    if (documentRequested) {
                        if (!messages.hasMeaningfulVisibleAssistantText() && primary.hasMeaningfulVisibleAssistantText()) {
                            messages = primary
                            outputLimitReached = primaryOutputLimit
                        }
                        messages = messages.withDocumentProseOrNotice(model, generativeWidgetCopy.incompleteFullHtmlMessage)
                    } else if (!messages.hasMeaningfulVisibleAssistantText()) {
                        messages = messages.withLocalGenerativeUiFallbackWidget(baseMessages, model, requirement)
                    }
                }
            }
            onUpdateMessages(GenerationUpdate.full(messages))
        }
        return GenerationRoundOutcome(outputLimitReached = outputLimitReached)
    }

    private suspend fun buildSystemPromptParts(
        settings: GenerationSettings,
        model: app.amber.ai.provider.Model,
        messages: List<UIMessage>,
        scheduled: Boolean,
        tools: List<app.amber.ai.core.Tool>,
        memoryContextPrompt: String,
        loopBudgetPrompt: String,
        continuityContextPrompt: String = "",
        extraSystemPrompt: String = "",
    ): List<UIMessagePart> {
        val identitySections = agentPromptIdentityRendererFor().render(
            executionGuideMarkdown = settings.agentSoulMarkdown,
            soul = agentSoulStore?.state?.value,
            isolateAgentPersona = settings.isolateAgentPersona,
            includePersona = settings.specialistBotPrompt == null &&
                agentSoulStore != null &&
                (settings.agentSoulMarkdown.isNotBlank() || tools.any { it.name == "agent_soul_update" }),
        )

        val lastUserText = messages.lastOrNull { it.role == MessageRole.USER }?.toText().orEmpty()
        val hasMediaTools = tools.any { it.name == "search_web" || it.name == "generate_image" }
        val staticPrompt = listOf(
            identitySections.executionDisciplinePrompt,
            settings.systemPrompt,
            settings.specialistBotPrompt.orEmpty(),
            "可播放的 HTTP(S) 视频直链（mp4、mov、m4v、m3u8）可单独成段，用 [视频说明](视频直链) 展示播放卡片。其他视频网页保留普通链接，遵守用户要求的输出格式。",
            if (hasMediaTools) LINKED_MEDIA_GUIDANCE else "",
            ASSISTANT_BUBBLE_SPLIT_PROMPT,
        ).filter { it.isNotBlank() }.joinToString("\n\n")

        val dynamicPrompt = buildList {
            if (!hasMediaTools && requestsLinkedMedia(lastUserText)) add(LINKED_MEDIA_GUIDANCE)
            identitySections.personaPrompt.takeIf { it.isNotBlank() }?.let(::add)
            if (memoryContextPrompt.isNotBlank()) add(memoryContextPrompt)
            if (continuityContextPrompt.isNotBlank()) add(continuityContextPrompt)
            if (extraSystemPrompt.isNotBlank()) add(extraSystemPrompt)
            if (loopBudgetPrompt.isNotBlank()) add(loopBudgetPrompt)
            if (!scheduled) buildGenerativeUiPrompt(settings.generativeUi, model).takeIf { it.isNotBlank() }?.let(::add)
            val hasImageGenTool = tools.any { it.name == "generate_image" }
            val hasNativeUiTool = tools.any {
                it.name == app.amber.core.ai.generative.GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME
            }
            val hasLiveWidgetTool = tools.any {
                it.name == app.amber.core.ai.generative.GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME
            }
            val hasMiniAppCompetition = settings.transformers.miniAppEnabled &&
                app.amber.core.ai.transformers.MiniAppPromptTransformer.isExplicitMiniAppRequest(lastUserText)
            val hasActiveSurfaceInTurn = run {
                val userIdx = messages.indexOfLast { it.role == MessageRole.USER }
                if (userIdx < 0) false else messages.drop(userIdx + 1).any { msg ->
                    msg.role == MessageRole.ASSISTANT && msg.parts.any { part ->
                        when (part) {
                            is UIMessagePart.Text -> app.amber.core.ai.generative.GenUiAndroidRuntime.textSurfaceJson(part) != null
                            is UIMessagePart.Tool -> app.amber.core.ai.generative.GenUiAndroidRuntime.toolSurfaceJson(part) != null
                            else -> false
                        }
                    }
                }
            }
            val allowGenUiFence = app.amber.ai.provider.ModelAbility.TOOL !in model.abilities && tools.isEmpty()
            val allowLiveFence = allowGenUiFence && settings.generativeUi.enableLiveWidgets &&
                app.amber.feature.ui.components.message.GenUiLiveSandbox.supportsMessageChannel()
            if (!scheduled) GenerativeUiPlanner.buildPrompt(
                setting = settings.generativeUi,
                messages = messages,
                hasImageGenTool = hasImageGenTool,
                settingsPath = context.getString(R.string.setting_page_model_and_services) +
                    " → " + context.getString(R.string.setting_model_page_image_gen_model),
                hasNativeUiTool = hasNativeUiTool,
                allowGenUiFence = allowGenUiFence,
                hasCompetingPrimarySurface = hasMiniAppCompetition || hasActiveSurfaceInTurn,
                hasLiveWidgetTool = hasLiveWidgetTool,
                allowLiveFence = allowLiveFence,
            ).takeIf { it.isNotBlank() }?.let(::add)
            if (!settings.isolateAgentPersona && settings.enableRecentChatsReference) {
                add(buildRecentChatsPrompt(conversationRepo, context.appLocale()))
            }
        }.joinToString("\n\n")

        val toolPrompt = tools.mapNotNull { tool ->
            tool.systemPrompt(model, messages).takeIf { it.isNotBlank() }
        }.joinToString("\n\n")

        return buildList {
            if (staticPrompt.isNotBlank()) {
                add(
                    UIMessagePart.Text(
                        text = staticPrompt,
                        metadata = buildJsonObject {
                            put(SYSTEM_PROMPT_CACHE_CONTROL_METADATA, SYSTEM_PROMPT_CACHE_EPHEMERAL)
                            put("system_prompt_block", "static")
                        },
                    )
                )
            }
            if (dynamicPrompt.isNotBlank()) {
                add(
                    UIMessagePart.Text(
                        text = dynamicPrompt,
                        metadata = buildJsonObject { put("system_prompt_block", "dynamic") },
                    )
                )
            }
            if (toolPrompt.isNotBlank()) {
                add(
                    UIMessagePart.Text(
                        text = toolPrompt,
                        metadata = buildJsonObject { put("system_prompt_block", "tool_prompts") },
                    )
                )
            }
        }
    }

    private suspend fun runProviderCallWithRetry(
        retrySetting: GenerationRetrySetting,
        processingStatus: MutableStateFlow<String?>,
        providerName: String,
        modelName: String,
        onBeforeRetry: suspend () -> Unit,
        block: suspend () -> Unit,
    ) {
        var retryAttempt = 1
        while (true) {
            try {
                currentCoroutineContext().ensureActive()
                block()
                processingStatus.value = null
                return
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                val decision = GenerationFailureClassifier.decide(
                    error = error,
                    attempt = retryAttempt,
                    setting = retrySetting,
                )
                if (!decision.retryable) {
                    processingStatus.value = null
                    throw error
                }
                onBeforeRetry()
                val seconds = (decision.delayMs / 1_000L).coerceAtLeast(1L)
                val status = context.getString(
                    R.string.generation_retry_status,
                    seconds,
                    retryAttempt,
                    retrySetting.maxRetries,
                    decision.reason,
                )
                processingStatus.value = status
                Log.w(
                    TAG,
                    "Provider call failed; retrying $retryAttempt/${retrySetting.maxRetries} " +
                        "after ${decision.delayMs}ms category=${decision.category} provider=$providerName model=$modelName",
                    error,
                )
                delay(decision.delayMs)
                retryAttempt++
            }
        }
    }

    private fun List<UIMessage>.hasImageParts(): Boolean =
        any { message -> message.parts.any { it is UIMessagePart.Image && it.url.isNotBlank() } }

    private fun List<UIMessage>.hasPendingToolCalls(): Boolean =
        lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.getTools()
            ?.any { !it.isExecuted } == true

    private fun shouldFallbackToVisionRecognition(error: Throwable): Boolean {
        if (error is MediaEncodingException) return false
        if (error is ImageEncodingException) return true
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        return listOf(
            "image",
            "vision",
            "modalit",
            "unsupported url",
            "unsupported file",
            "invalid file",
            "invalid mime",
            "decode",
            "base64"
        ).any { it in message }
    }
}

private fun recentGeneratedImages(messages: List<UIMessage>): List<UIMessagePart.Image> {
    // projectHistory turns old tool receipts into text. Read only visible image deliveries
    // from the originals, counting user turns even when they contain no generation.
    val images = mutableListOf<UIMessagePart.Image>()
    var userTurns = 0
    for (message in messages.asReversed()) {
        if (message.isEphemeralInterjectionMessage || message.isVoiceCallSummary) continue
        val visible = message.mainChatScreenProjection(showPending = false) ?: continue
        if (visible.role == MessageRole.USER && ++userTurns == 2) break
        if (visible.role != MessageRole.ASSISTANT) continue
        for (tool in visible.getTools().asReversed()) {
            if (tool.toolName != "generate_image" || !tool.isVisibleMainChatMediaDelivery()) continue
            for (part in tool.output.asReversed()) {
                if (part is UIMessagePart.Image) images.add(part)
                if (images.size == 4) return images.asReversed()
            }
        }
    }
    return images.asReversed()
}

/** Tool-result image support varies by provider. Deliver only the newest screen frame and compact historical screen steps. */
internal fun withScreenCaptureForModel(
    messages: List<UIMessage>,
    vision: Boolean,
    currentUserId: Uuid? = null,
    originalMessages: List<UIMessage> = messages,
): List<UIMessage> {
    val currentStart = messages.indexOfFirst { it.id == currentUserId }.takeIf { it >= 0 } ?: messages.lastIndex
    var latestScreen: UIMessagePart.Image? = null
    val viewedImages = mutableListOf<UIMessagePart.Image>()
    val generatedImages = if (vision) recentGeneratedImages(originalMessages) else emptyList()

    // Locate the most recent completed screen-control tool call across messages so earlier
    // historical screen-control steps can be slimmed into compact 1-line text summaries.
    var latestScreenToolMsgIndex = -1
    var latestScreenToolPartIndex = -1
    messages.forEachIndexed { msgIdx, message ->
        if (message.role != MessageRole.ASSISTANT) return@forEachIndexed
        message.parts.forEachIndexed { partIdx, part ->
            if (part is UIMessagePart.Tool &&
                app.amber.core.automation.ScreenVisionFrameSlimmer.isScreenControlTool(part.toolName) &&
                !part.isPending
            ) {
                latestScreenToolMsgIndex = msgIdx
                latestScreenToolPartIndex = partIdx
            }
        }
    }

    val prompt = messages.mapIndexed { index, message ->
        if (message.role != MessageRole.ASSISTANT) return@mapIndexed message
        val hasRelevantTool = message.getTools().any { tool ->
            (tool.toolName in MODEL_TOOL_IMAGE_HANDLING_TOOLS && tool.output.any { part -> part is UIMessagePart.Image }) ||
                app.amber.core.automation.ScreenVisionFrameSlimmer.isScreenControlTool(tool.toolName)
        }
        if (!hasRelevantTool) return@mapIndexed message

        message.copy(parts = message.parts.mapIndexed { partIdx, part ->
            if (part !is UIMessagePart.Tool) return@mapIndexed part
            val isImageTool = part.toolName in MODEL_TOOL_IMAGE_HANDLING_TOOLS
            val isScreenTool = app.amber.core.automation.ScreenVisionFrameSlimmer.isScreenControlTool(part.toolName)
            if (!isImageTool && !isScreenTool) return@mapIndexed part

            val imgs = part.output.filterIsInstance<UIMessagePart.Image>()
            val active = index >= currentStart && !part.isPending &&
                part.approvalState !is app.amber.ai.ui.ToolApprovalState.Denied
            if (active && imgs.isNotEmpty() && isImageTool) {
                when (part.toolName) {
                    "screen_screenshot", "device_call", "device_screen_snapshot" -> latestScreen = imgs.last()
                    "view_image" -> viewedImages.addAll(imgs)
                }
            }
            val textOutput = part.output.filterNot { it is UIMessagePart.Image }
            val isHistoricalScreenStep = isScreenTool && !part.isPending &&
                latestScreenToolMsgIndex >= 0 &&
                (index < latestScreenToolMsgIndex || (index == latestScreenToolMsgIndex && partIdx < latestScreenToolPartIndex))

            val output = when {
                active && !vision && part.toolName == "generate_image" && imgs.isNotEmpty() ->
                    textOutput + UIMessagePart.Text("当前主模型不支持看图，仅收到生成结果和 URI，不能声称已检视图片。")
                active && !vision && part.toolName == "view_image" && imgs.isNotEmpty() ->
                    textOutput + UIMessagePart.Text("The current model cannot see images. Use ocr_image for text in the image.")
                isHistoricalScreenStep -> {
                    val combinedText = textOutput.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                    if (combinedText.isNotBlank()) {
                        listOf(
                            UIMessagePart.Text(
                                app.amber.core.automation.ScreenVisionFrameSlimmer.compactHistoricalToolOutput(
                                    toolName = part.toolName,
                                    rawText = combinedText,
                                )
                            )
                        )
                    } else if (imgs.isNotEmpty()) {
                        listOf(UIMessagePart.Text("[历史控屏摘要] ${part.toolName}(frame=omitted)"))
                    } else {
                        textOutput
                    }
                }
                imgs.isNotEmpty() && textOutput.isEmpty() ->
                    listOf(UIMessagePart.Text("Image result is available in the original tool receipt."))
                else -> textOutput
            }
            part.copy(output = output)
        })
    }
    if (!vision || (latestScreen == null && viewedImages.isEmpty() && generatedImages.isEmpty())) return prompt
    return prompt + UIMessage(
        role = MessageRole.USER,
        parts = buildList {
            latestScreen?.let {
                add(UIMessagePart.Text("Observation from screen_screenshot:"))
                add(it)
            }
            if (viewedImages.isNotEmpty()) {
                add(UIMessagePart.Text("Observation from view_image:"))
                addAll(viewedImages.takeLast(4))
            }
            if (generatedImages.isNotEmpty()) {
                add(UIMessagePart.Text("Observation from generate_image (recent results, in image_uris order):"))
                generatedImages.forEach { image ->
                    add(image.copy(metadata = buildJsonObject { put("generated_preview", true) }))
                }
            }
        },
    )
}

/** This synthetic observation is excluded from context storage and the streaming accumulator. */
internal suspend fun materializeGeneratedImages(observation: UIMessage, directory: File?): UIMessage {
    if (observation.parts.none { it.metadata?.containsKey("generated_preview") == true }) return observation
    return withContext(Dispatchers.IO) {
        observation.copy(parts = observation.parts.map { part ->
            if (part !is UIMessagePart.Image || part.metadata?.containsKey("generated_preview") != true) return@map part
            try {
                val file = requireNotNull(localFileFromUrl(part.url)).canonicalFile
                require(directory != null && file.parentFile == directory.canonicalFile && file.isFile)
                UIMessagePart.Image(file.generatedImagePreview())
            } catch (_: Exception) {
                UIMessagePart.Text("生成图预览不可用，请使用回执中的 URI，勿假设已看见图片。")
            }
        })
    }
}

private val MODEL_TOOL_IMAGE_HANDLING_TOOLS = setOf("generate_image", "screen_screenshot", "view_image", "send_to_chat", "device_call", "device_screen_snapshot")

private fun UIMessage.replyContextPart(visible: List<UIMessage>): UIMessagePart.Text? {
    val reply = replyTo ?: return null
    val ref = reply.toOriginRef()
    if (!ref.isValid()) return null
    val stored = visible.singleOrNull { it.id == id }
    if (stored != null) {
        val current = stored.replyTo ?: return null
        if (current.unavailable || current.toOriginRef() != ref || current.targetGatewayId != reply.targetGatewayId) return null
    }
    val target = visible.singleOrNull {
        if (ref.isLocalLedger()) it.id.toString() == ref.eventId
        else !reply.targetGatewayId.isNullOrBlank() && it.originGatewayId == reply.targetGatewayId && it.originRef == ref
    } ?: return null
    if (target.role != MessageRole.USER && target.role != MessageRole.ASSISTANT) return null
    val data = buildJsonObject {
        put("replyTo", buildJsonObject {
            put("role", target.role.name.lowercase())
            put("preview", target.quotePreview())
        })
    }
    return UIMessagePart.Text("\n\n$data", metadata = buildJsonObject { put(LOCAL_REPLY_CONTEXT_METADATA, true) })
}

internal fun prepareOutboundMediaMessages(
    messages: List<UIMessage>,
    model: app.amber.ai.provider.Model,
    provider: app.amber.ai.provider.ProviderSetting?,
    currentUserId: Uuid? = null,
    compressionApplied: Boolean = false,
): List<UIMessage> {
    if (messages.none { msg -> msg.parts.any { it is UIMessagePart.Video || it is UIMessagePart.Audio } }) {
        return messages
    }
    val userIndices = messages.indices.filter { messages[it].role == MessageRole.USER }
    val activeTurnStart = currentUserId
        ?.let { id -> messages.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
        ?: userIndices.lastOrNull()
        ?: messages.size
    val recentPreviousUserIndex = if (!compressionApplied) {
        userIndices.lastOrNull { it < activeTurnStart }
    } else {
        null
    }
    val supportsVideo = ImageAttachmentValidator.supportsOutboundVideo(model, provider)

    return messages.mapIndexed { index, message ->
        if (message.parts.none { it is UIMessagePart.Video || it is UIMessagePart.Audio }) {
            return@mapIndexed message
        }
        val isLatestTurn = index >= activeTurnStart
        val isRecentPreviousTurn = recentPreviousUserIndex != null && index == recentPreviousUserIndex
        message.copy(
            parts = message.parts.map { part ->
                when (part) {
                    is UIMessagePart.Video -> {
                        val missingLocalFile = part.url.startsWith("file:", ignoreCase = true) &&
                            localFileFromUrl(part.url)?.let { !it.exists() || !it.isFile } != false
                        when {
                            missingLocalFile -> UIMessagePart.Text(part.historicalMediaPlaceholder())
                            isLatestTurn -> part
                            !isRecentPreviousTurn -> UIMessagePart.Text(part.earlierTurnMediaPlaceholder())
                            !supportsVideo -> UIMessagePart.Text(part.historicalMediaPlaceholder())
                            else -> part
                        }
                    }

                    is UIMessagePart.Audio -> {
                        part.voiceClip()?.let { return@map UIMessagePart.Text(it.history()) }
                        val missingLocalFile = part.url.startsWith("file:", ignoreCase = true) &&
                            localFileFromUrl(part.url)?.let { !it.exists() || !it.isFile } != false
                        when {
                            missingLocalFile -> UIMessagePart.Text(part.historicalMediaPlaceholder())
                            isLatestTurn -> part
                            !isRecentPreviousTurn -> UIMessagePart.Text(part.earlierTurnMediaPlaceholder())
                            !ImageAttachmentValidator.supportsOutboundAudio(model, provider, part) ->
                                UIMessagePart.Text(part.historicalMediaPlaceholder())
                            else -> part
                        }
                    }

                    else -> part
                }
            }
        )
    }
}

/**
 * Strips timeline-only live-interjection messages (status replies / steer acks / stop acks)
 * and merges consecutive USER messages (e.g. after thinking-phase draft retraction) so
 * provider role alternation stays strictly valid without altering timeline bubbles.
 */
internal fun sanitizeMessagesForModelRound(
    messages: List<UIMessage>,
    onUser: (UIMessage, Uuid) -> Unit = { _, _ -> },
): List<UIMessage> {
    if (messages.isEmpty()) return emptyList()
    val result = ArrayList<UIMessage>(messages.size)
    for (message in messages) {
        if (message.isEphemeralInterjectionMessage || message.isVoiceCallSummary) continue
        val previous = result.lastOrNull()
        if (previous != null && previous.role == MessageRole.USER && message.role == MessageRole.USER) {
            val mergedParts = buildList {
                addAll(previous.parts)
                val lastPrev = previous.parts.lastOrNull()
                val firstNext = message.parts.firstOrNull()
                if (lastPrev is UIMessagePart.Text && firstNext is UIMessagePart.Text) {
                    removeAt(lastIndex)
                    val combined = listOf(lastPrev.text, firstNext.text)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    add(lastPrev.copy(text = combined))
                    addAll(message.parts.drop(1))
                } else {
                    addAll(message.parts)
                }
            }
            result[result.lastIndex] = previous.copy(parts = mergedParts)
        } else {
            result += message
        }
        // Adjacent user inputs share a provider message, including steer arriving mid-run.
        if (message.role == MessageRole.USER) onUser(message, result.last().id)
    }
    return result
}

/** Only the provider projection gets a prefix. The history and streamed writeback stay verbatim. */
internal fun UIMessage.withChatSyncSource(): UIMessage {
    val origin = syncOrigin ?: return this
    val first = parts.firstOrNull() as? UIMessagePart.Text ?: return this
    return copy(parts = listOf(first.copy(text = "[来自 ${origin.originDeviceName}] ${first.text}")) + parts.drop(1))
}

private const val LINKED_MEDIA_GUIDANCE =
    "YouTube 视频（watch、短链、Shorts）和独立音频直链直接给真实的 [标题](链接)，聊天会展示播放卡片。" +
        "不要重复贴链接或生成 show-widget、iframe、HTML。来源可能限制内嵌播放，可打开原链接，不提取 YouTube 音轨。"

private fun requestsLinkedMedia(lastUserText: String): Boolean {
    val requested = lastUserText.lowercase()
    return listOf("youtube", "youtu.be", "播放器", "视频", "音频", "图片", "video", "audio",
        ".mp3", ".m4a", ".wav", ".flac", ".aac", ".aiff", ".caf").any(requested::contains)
}
