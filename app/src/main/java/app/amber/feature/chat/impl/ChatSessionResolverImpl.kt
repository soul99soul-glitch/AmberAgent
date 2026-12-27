package app.amber.feature.chat.impl

import app.amber.core.settings.voiceModel
import app.amber.core.settings.enabledModel
import app.amber.feature.macgateway.cloudStorylineTool
import app.amber.core.automation.mainChatScreenProjection
import android.content.Context
import android.util.Log
import app.amber.agent.R
import app.amber.agent.BuildConfig
import app.amber.feature.chat.api.ChatTurnInput
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.core.ai.transformers.Base64ImageToLocalFileTransformer
import app.amber.core.ai.transformers.DocumentAsPromptTransformer
import app.amber.core.ai.transformers.MiniAppOutputTransformer
import app.amber.core.ai.transformers.MiniAppGenerationPrompt
import app.amber.core.ai.transformers.MiniAppTurn
import app.amber.feature.miniapp.MiniAppCaller
import app.amber.feature.miniapp.MiniAppRepository
import app.amber.feature.miniapp.MiniAppTools
import app.amber.feature.bot.MiniAppCreationRequest
import app.amber.feature.bot.MINIAPP_REQUEST_ID
import app.amber.feature.bot.MINIAPP_REQUEST_TEXT
import app.amber.feature.bot.RELAY_TARGET_BOT_ID
import app.amber.core.ai.transformers.MiniAppPromptTransformer
import app.amber.core.ai.transformers.OcrTransformer
import app.amber.core.ai.transformers.PlaceholderTransformer
import app.amber.core.ai.transformers.PromptInjectionTransformer
import app.amber.core.ai.transformers.RegexOutputTransformer
import app.amber.core.ai.transformers.TemplateTransformer
import app.amber.core.ai.transformers.CurrentTimeTransformer
import app.amber.core.ai.transformers.ThinkTagTransformer
import app.amber.core.ai.transformers.TimeReminderTransformer
import app.amber.core.settings.Settings
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.memory.store.MemoryRepository
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.canResumeToolExecution
import app.amber.ai.ui.isEphemeralInterjectionMessage
import app.amber.ai.ui.isVoiceCallTranscript
import app.amber.ai.ui.voiceCallTranscriptCallId
import app.amber.ai.ui.isVoiceCallSummary
import app.amber.core.model.Conversation
import app.amber.core.service.BackgroundScreenStatusTransformer
import app.amber.core.service.hasRemoteDialogueSource
import app.amber.core.service.ChatRunCoordinator
import app.amber.core.service.ChatRunHooksFactory
import app.amber.core.service.ChatErrorStore
import app.amber.core.service.ConversationStore
import app.amber.core.service.LocalAsyncTaskCoordinator
import app.amber.core.service.PendingMessageQueue
import app.amber.core.service.PendingUserMessageDisplayCopy
import app.amber.core.service.tools.RunToolCatalogFactory
import app.amber.feature.bot.BotCollaborationCoordinator
import app.amber.feature.bot.CRON_SPECIALIST_BOT_ID_METADATA_KEY
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.bot.buildSpecialistBotSystemPrompt
import app.amber.feature.bot.extractRelayHopFromMessages
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.notes.NoteAuthorDescriptor
import app.amber.feature.notes.createLeaveNoteTool
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.todo.createPersonalTodoTools
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.uuid.Uuid

class ChatSessionResolverImpl(
    private val context: Context,
    private val miniAppRepository: MiniAppRepository,
    private val mainSessionStore: app.amber.agent.PersonalAgentMainSessionStore,
    private val settingsStore: SettingsAggregator,
    private val memoryRepository: MemoryRepository,
    private val templateTransformer: TemplateTransformer,
    private val runCoordinator: ChatRunCoordinator,
    private val hooksFactory: ChatRunHooksFactory,
    private val conversationStore: ConversationStore,
    private val pendingMessageQueue: PendingMessageQueue,
    private val errorStore: ChatErrorStore,
    private val toolCatalogFactory: RunToolCatalogFactory,
    private val localAsyncTaskCoordinator: LocalAsyncTaskCoordinator? = null,
    private val specialistBotStore: SpecialistBotStore? = null,
    private val agentSoulStore: AgentSoulStore? = null,
    private val botCollaborationCoordinator: BotCollaborationCoordinator? = null,
    private val personalTodoStore: PersonalTodoStore? = null,
    private val agentNotesStore: AgentNotesStore? = null,
    private val screenAutomation: app.amber.feature.tools.ScreenAutomationTools? = null,
    private val cloudGateway: app.amber.feature.macgateway.MacGatewayRepository? = null,
) : ChatSessionResolver {

    override suspend fun resolve(
        input: ChatTurnInput,
        runId: String,
        events: app.amber.core.agent.runtime.AgentEventWriter?,
    ): ChatSession {
        val conversationId = Uuid.parse(input.conversationId.value)
        val anchorNodeId = runCatching { Uuid.parse(input.messageNodeId.value) }.getOrNull()
        val managedTask = localAsyncTaskCoordinator?.bindRunToAnchorNode(anchorNodeId, runId)
        val hasConcurrentTasks = localAsyncTaskCoordinator?.hasActiveOrQueuedTasks(
            conversationId = conversationId,
            excludingRunId = runId,
        ) == true
        val voiceBot = if (managedTask?.isVoiceTask == true) {
            specialistBotStore?.findByConversationId(conversationId.toString())
        } else null
        val defaults = settingsStore.settingsFlow.value.forVoiceBot(voiceBot)
        val voiceConversation = managedTask?.spokenCallId != null
        val perfEnabled = BuildConfig.DEBUG && runCatching { Log.isLoggable("AmberChatPerf", Log.DEBUG) }.getOrDefault(false)
        // Same source as the legacy loop: the full (window-merged) conversation
        // so long histories are not truncated to the loaded window.
        val loadStartedAt = if (perfEnabled) System.nanoTime() else 0L
        val conversation = try {
            conversationStore.conversationForGeneration(
                conversationId = conversationId,
                preserveActiveTurns = hasConcurrentTasks || input.crossDeviceRoundtripId != null,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            errorStore.addError(error, conversationId, title = context.getString(R.string.error_title_send_message))
            throw error
        }
        if (perfEnabled) {
            Log.d("AmberChatPerf", "resolve.conversation nodes=${conversation.messageNodes.size} elapsedMs=${(System.nanoTime() - loadStartedAt) / 1_000_000.0}")
        }
        val hooks = hooksFactory.create(
            conversationId = conversationId,
            cancelGeneration = { convId, cancelRunId ->
                if (managedTask != null && localAsyncTaskCoordinator != null) {
                    localAsyncTaskCoordinator.stopTask(convId, cancelRunId ?: runId)
                } else {
                    runCoordinator.stopGeneration(convId, cancelRunId)
                }
            },
            runIdHint = runId,
            allowMemoryExtraction = voiceBot == null,
            anchorNodeId = anchorNodeId,
        )

        val memories = if (defaults.agentRuntime.enableCoreMemory) {
            // resolve 已是挂起函数：直接挂起读取，不再 runBlocking 阻塞 runner 线程
            runCatching { memoryRepository.getGlobalMemories() }.getOrElse {
                if (it is CancellationException) throw it
                emptyList()
            }
        } else {
            emptyList()
        }

        // Legacy messageRange parity (variant regenerate): generate from a
        // window of the conversation instead of the whole message list.
        val provisionalAckId = conversationStore.sessionOrNull(conversationId)?.immediateAck?.currentEmitted?.messageId
        val messages = conversation.currentMessages.let { all ->
            val start = input.messageRangeStart
            val end = input.messageRangeEndExclusive
            if (start != null && end != null) {
                val clampedEnd = end.coerceAtMost(all.size)
                all.subList(start.coerceAtMost(clampedEnd), clampedEnd)
                    .filterNot { it.isEphemeralInterjectionMessage || it.isVoiceCallSummary }
            } else if (managedTask != null && anchorNodeId != null) {
                resolveMessagesForAnchoredTask(conversation, anchorNodeId)
            } else if (anchorNodeId != null) {
                resolveMessagesAroundIncomingHandoffs(conversation, anchorNodeId, input.crossDeviceRoundtripId != null)
            } else {
                all.filterNot { it.isEphemeralInterjectionMessage || it.isVoiceCallSummary }
            }
        }.let { selected ->
            // An unusually fast ack can publish before the session snapshot is loaded.
            if (provisionalAckId == null) selected else selected.filterNot { it.id == provisionalAckId }
        }

        val specialistBot = voiceBot ?: specialistBotStore?.resolveTurnBot(conversationId, messages)
        val settings = if (voiceConversation) defaults else defaults.forChatBot(specialistBot)
        val model = (if (voiceConversation) settings.voiceModel() else settings.getCurrentChatModel())
            ?: throw IllegalStateException("No chat model configured")
        val voiceDelivery = managedTask?.voiceDelivery?.takeIf { it.isCurrent() }
        val specialistPrompt = listOfNotNull(
            specialistBot?.let {
                buildSpecialistBotSystemPrompt(
                    it, agentSoulStore?.state?.value?.displayName.orEmpty(), shareMemory = voiceBot == null,
                )
            },
            if (app.amber.feature.voice.VoiceCallRuntimeRegistry.companionActive(managedTask?.spokenCallId))
                app.amber.feature.voice.COMPANION_STYLE + " 仍须按需调用 send_to_chat 实际交付。"
            else app.amber.feature.voice.VoiceCallPromptPolicy.writtenDeliveryPrompt
                .takeIf { voiceDelivery != null },
        ).joinToString("\n\n").takeIf { it.isNotBlank() }
        val currentRelayHop = extractRelayHopFromMessages(messages)
        val (miniCaller, miniTurn) = if (settings.agentRuntime.miniApp.enabled && input.crossDeviceRoundtripId == null) {
            resolveMiniAppTurn(conversationId.toString(), mainSessionStore.localMainConversationId() == conversationId.toString(),
                specialistBot, messages, input.transientInternalUserPrompt != null)
        } else null to null
        val inputTransformers = buildList {
            add(TimeReminderTransformer)
            add(CurrentTimeTransformer)
            add(PromptInjectionTransformer)
            if (miniTurn != null) add(MiniAppGenerationPrompt({ miniAppRepository }, miniTurn))
            add(PlaceholderTransformer)
            add(app.amber.core.ai.transformers.CrossDeviceCardContextTransformer)
            add(DocumentAsPromptTransformer)
            add(OcrTransformer)
            if (localAsyncTaskCoordinator != null && managedTask?.backgroundScreen != true) {
                add(
                    BackgroundScreenStatusTransformer {
                        localAsyncTaskCoordinator.activeBackgroundScreenSummaries(
                            conversationId = conversationId,
                            excludingRunId = runId,
                        )
                    },
                )
            }
        }
        val outputTransformers = listOfNotNull(
            ThinkTagTransformer,
            Base64ImageToLocalFileTransformer,
            miniTurn?.let { MiniAppOutputTransformer(miniAppRepository, it) },
            RegexOutputTransformer,
        )

        val botTools = botCollaborationCoordinator?.createToolsForConversation(
            conversationId = specialistBot?.let { Uuid.parse(it.conversationId) } ?: conversationId,
            currentHop = currentRelayHop,
            creation = miniTurn?.takeIf { currentRelayHop == 0 && MiniAppPromptTransformer.revisionAppId(it.request) == null }
                ?.let { MiniAppCreationRequest(it.originalId, it.request) },
        ).orEmpty()
        val todoTools = personalTodoStore?.let { store ->
            createPersonalTodoTools(
                todoStore = store,
                conversationId = conversationId,
                sourceLabelProvider = { specialistBot?.name ?: "主对话" },
            )
        }.orEmpty()
        val noteTools = agentNotesStore?.let { store ->
            listOf(
                createLeaveNoteTool(
                    notesStore = store,
                    conversationId = conversationId,
                    authorDescriptorProvider = {
                        if (specialistBot != null) {
                            NoteAuthorDescriptor(
                                botId = specialistBot.id,
                                name = specialistBot.name,
                                avatarEmoji = specialistBot.avatarEmoji,
                                isMainPersona = false,
                            )
                        } else {
                            NoteAuthorDescriptor(
                                name = agentSoulStore?.state?.value?.displayName?.trim()
                                    ?.takeIf { it.isNotEmpty() } ?: AgentSoulStore.DEFAULT_DISPLAY_NAME,
                                isMainPersona = true,
                            )
                        }
                    },
                ),
            )
        }.orEmpty()

        // Per-run tool surface: identical gates to the legacy loop (capability
        // audit, recipe runtime, thread graph, JS cell), keyed by this runId.
        // Step 6: the run's sandbox policy is created here and shared by the
        // session (kernel -> dispatcher) and the recipe context (nested steps)
        // so both enforce exactly the same boundary.
        // v1: default codifies no new restriction; narrowing arrives via
        // sub-agent payloads.
        val isCrossDeviceRoundtrip = input.crossDeviceRoundtripId != null
        val disableTools = input.disableTools || input.toolChoice == app.amber.feature.chat.api.ToolChoicePolicy.NONE
        val executionPolicy = app.amber.feature.runtime.ExecutionPolicy.permissive()
        val toolsStartedAt = if (perfEnabled) System.nanoTime() else 0L
        // Both cascaded finals and confirmed Realtime delegations arrive here after host routing.
        val voiceCommand = if (!disableTools && !isCrossDeviceRoundtrip && !hasConcurrentTasks &&
            managedTask?.isVoiceTask == true && !managedTask.cancelledByUser
        ) screenAutomation?.voiceCommand(managedTask.anchorUserNode.currentMessage, conversation.currentMessages)
        else null
        val quotes = app.amber.core.ai.tools.TurnQuotes(conversationId, messages) {
            conversationStore.getConversationFlow(conversationId).value
        }
        val primary = conversationId.toString() == mainSessionStore.localMainConversationId()
        val ordinaryChat = (primary || specialistBot != null) && !isCrossDeviceRoundtrip &&
            managedTask?.isVoiceTask != true && managedTask?.isVirtualScreenHandoff != true &&
            managedTask?.botCompletion == null && currentRelayHop == 0 && miniTurn == null &&
            messages.lastOrNull { it.role == MessageRole.USER }?.parts.orEmpty().none {
                it.metadata?.containsKey("cron_task_id") == true || it.metadata?.containsKey(CRON_SPECIALIST_BOT_ID_METADATA_KEY) == true
            } &&
            input.transientInternalUserPrompt == null && input.messageRangeStart == null &&
            !app.amber.feature.voice.VoiceCallRuntimeRegistry.hasActiveCall
        val tools = if (disableTools) {
            emptyList()
        } else {
            val excluded = input.excludedToolNames
            toolCatalogFactory.createKernelRunTools(
                miniApps = miniCaller?.let { MiniAppTools(miniAppRepository, it) },
                excluded = excluded,
                memoryConversationId = specialistBot?.conversationId ?: conversationId.toString(),
                enableControls = primary && specialistBot == null && !isCrossDeviceRoundtrip && currentRelayHop == 0 &&
                    input.transientInternalUserPrompt == null && managedTask?.isVirtualScreenHandoff != true,
                storylineTool = if (ordinaryChat && primary && specialistBot == null) {
                    cloudGateway?.let { gateway ->
                        val pairing = gateway.state.value
                        cloudStorylineTool(pairing.connection, conversationId, messages, gateway.storylines) { connection ->
                            gateway.clientForPairing(connection.gatewayId, connection.deviceId, pairing.generation)
                        }
                    }
                } else null,
                isVoiceTask = managedTask?.isVoiceTask == true,
                isSpecialistVoice = voiceBot != null,
                settings = settings,
                conversationId = conversationId,
                runId = runId,
                conversation = conversation,
                screenRunId = voiceCommand?.owner ?: managedTask?.taskId ?: runId,
                durablePath = hooks.durable,
                conversationProvider = { conversationStore.getConversationFlow(conversationId).value },
                conversationQueueTools = pendingMessageQueue.createTools(
                    conversationId,
                    PendingUserMessageDisplayCopy.from(context),
                ) + app.amber.core.ai.tools.createMessageReactionTool { targetMessageId, emoji ->
                    conversationStore.applyLocalAgentReaction(
                        conversationId = conversationId,
                        targetMessageId = targetMessageId?.let { quotes.target(it)?.toString() ?: it },
                        emoji = emoji,
                    )
                } + quotes.tool + botTools + todoTools + noteTools + listOfNotNull(voiceDelivery?.tool(managedTask.streamedMessageIds)),
                autoApprovedToolNames = hooks.autoApprovedToolNames,
                events = events,
                executionPolicy = executionPolicy,
                crossDeviceRoundtrip = isCrossDeviceRoundtrip,
            ).let { resolved ->
                if (excluded.isEmpty()) resolved else resolved.filterNot { it.name in excluded }
            }
        }
        if (perfEnabled) {
            Log.d("AmberChatPerf", "resolve.tools count=${tools.size} elapsedMs=${(System.nanoTime() - toolsStartedAt) / 1_000_000.0}")
        }

        val guidance = if (ordinaryChat) {
            val state = cloudGateway?.state?.value
            val connection = state?.connection
            val online = connection != null && state.reachable == true
            val peers = if (primary && connection != null) cloudGateway.projectPairedDevices().filter {
                it.deviceId != connection.deviceId && (it.peerDirectConnected || online && it.live)
            } else emptyList()
            val facts = if (connection != null && settings.agentRuntime.enableCoreMemory)
                cloudGateway.storylines.feed.value?.context(connection.deviceId, conversationId.toString(), primary) else null
            if (primary) chatTurnGuidance(tools.mapTo(hashSetOf()) { it.name }, online, peers, facts) else facts
        } else null

        return ChatSession(
            voiceConversation = voiceConversation,
            mayContinueInCloud = mayContinueInCloud(primary, ordinaryChat, hasConcurrentTasks, input.regenerateOf != null, tools),
            localVoiceRound = voiceCommand?.takeIf { cmd -> tools.any { it.name == cmd.tool } }?.let { it::round },
            settings = settings,
            model = model,
            messages = messages,
            inputTransformers = buildList {
                addAll(inputTransformers)
                add(templateTransformer)
            },
            outputTransformers = outputTransformers,
            memories = memories,
            tools = tools,
            projectQuoteIds = quotes::project,
            attachQuote = quotes::attach,
            maxSteps = if (disableTools) {
                1
            } else {
                settings.agentRuntime.maxToolLoopSteps.coerceIn(
                    app.amber.core.settings.MIN_AGENT_TOOL_LOOP_STEPS,
                    app.amber.core.settings.MAX_AGENT_TOOL_LOOP_STEPS,
                )
            },
            // Paired roundtrips have a dailyAuto floor and inherit this device's high-risk setting.
            autoApproveTools = resolveAutoApproveToolsForTurn(
                settingsAutoApproveAll = settings.agentRuntime.autoApproveAllToolCalls,
                conversationAutoApprove = conversation.autoApproveToolCalls,
                crossDeviceRoundtrip = isCrossDeviceRoundtrip,
            ),
            autoApproveHighRiskTools = settings.agentRuntime.autoApproveHighRiskToolCalls,
            smartRiskReviewEnabled = settings.agentRuntime.smartRiskReviewEnabled,
            autoApprovedToolNames = emptySet(),
            invocationContext = ToolInvocationContext.Normal,
            conversation = conversation,
            executionPolicy = executionPolicy,
            // Turn hooks (terminal store, ledger reconcile, steer, responses
            // resume, and the notification / keep-alive / generation-task
            // orchestration) — always present on the chat path; the durable
            // parts self-gate on the runtime flags.
            hooks = hooks,
            specialistBotPrompt = specialistPrompt,
            transientInternalUserPrompt = input.transientInternalUserPrompt,
            extraSystemPrompt = listOfNotNull(input.extraSystemPrompt, guidance).joinToString("\n").ifEmpty { null },
            crossDeviceRoundtrip = isCrossDeviceRoundtrip,
        )
    }

}

internal fun mayContinueInCloud(
    primary: Boolean,
    ordinaryChat: Boolean,
    hasConcurrentTasks: Boolean,
    regenerating: Boolean,
    tools: List<app.amber.ai.core.Tool>,
): Boolean = primary && ordinaryChat && !hasConcurrentTasks && !regenerating &&
    tools.any { it.name == app.amber.feature.tools.TOOL_DELEGATE_TO }

internal fun Settings.forChatBot(bot: SpecialistBot?): Settings {
    val preferred = bot?.modelId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?.let { enabledModel(it) }?.takeIf { it.type == app.amber.ai.provider.ModelType.CHAT } ?: return this
    return copy(chatModelId = preferred.id)
}

internal fun Settings.forVoiceBot(bot: SpecialistBot?): Settings {
    if (bot == null) return this
    return copy(agentRuntime = agentRuntime.copy(
        enableCoreMemory = false,
        enableShortTermMemory = false,
        enableLongTermMemory = false,
        enableRecentChatsReference = false,
    ))
}

internal fun resolveAutoApproveToolsForTurn(
    settingsAutoApproveAll: Boolean,
    conversationAutoApprove: Boolean,
    crossDeviceRoundtrip: Boolean,
): Boolean = settingsAutoApproveAll || conversationAutoApprove || crossDeviceRoundtrip

internal fun resolveMiniAppTurn(
    conversationId: String,
    localMain: Boolean,
    specialistBot: SpecialistBot?,
    messages: List<UIMessage>,
    internalPrompt: Boolean,
): Pair<MiniAppCaller?, MiniAppTurn?> {
    val currentRelayHop = extractRelayHopFromMessages(messages)
    val anchor = messages.lastOrNull { it.role == MessageRole.USER }
    val parts = anchor?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
    fun metadata(key: String) = parts.firstNotNullOfOrNull { (it.metadata?.get(key) as? JsonPrimitive)?.contentOrNull }
    val scheduled = metadata("cron_task_id") != null || metadata(CRON_SPECIALIST_BOT_ID_METADATA_KEY) != null
    val targetId = metadata(RELAY_TARGET_BOT_ID) ?: metadata(CRON_SPECIALIST_BOT_ID_METADATA_KEY)
    val miniCaller = when {
        metadata("cron_lost_target_bot") == "true" -> null
        targetId != null && specialistBot?.id != targetId -> null
        specialistBot != null -> MiniAppCaller(specialistBot.id)
        localMain || scheduled -> MiniAppCaller(canBind = localMain && currentRelayHop == 0 && !scheduled)
        else -> null
    }
    val original = when {
        scheduled || internalPrompt || anchor == null || miniCaller == null -> null
        currentRelayHop == 0 -> MiniAppCreationRequest(anchor.id.toString(), parts.joinToString("\n") { it.text })
        currentRelayHop == 1 && targetId != null -> metadata(MINIAPP_REQUEST_ID)?.let { id ->
            metadata(MINIAPP_REQUEST_TEXT)?.let { text -> MiniAppCreationRequest(id, text) }
        }
        else -> null
    }?.takeIf { MiniAppPromptTransformer.isExplicitMiniAppRequest(it.text) }
    val turn = if (miniCaller != null && anchor != null && original != null) {
        MiniAppTurn(miniCaller, conversationId, anchor.id, original.messageId, original.text)
    } else null
    return miniCaller to turn
}

internal fun SpecialistBotStore.resolveTurnBot(
    conversationId: Uuid,
    messages: List<UIMessage>,
): SpecialistBot? {
    findByConversationId(conversationId.toString())?.let { return it }
    val trigger = messages.lastOrNull { it.role == MessageRole.USER } ?: return null
    val assignedId = trigger.parts.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull {
        (it.metadata?.get(CRON_SPECIALIST_BOT_ID_METADATA_KEY) as? JsonPrimitive)?.contentOrNull
    }
    return findById(assignedId)
}

internal fun resolveMessagesAroundIncomingHandoffs(
    conversation: Conversation,
    anchorNodeId: Uuid,
    isRoundtrip: Boolean,
): List<UIMessage> {
    val nodes = conversation.messageNodes
    val anchorIndex = nodes.indexOfFirst { it.id == anchorNodeId }
    val messages = conversation.currentMessages
    val tail = if (anchorIndex >= 0) messages.subList(anchorIndex + 1, messages.size) else emptyList()
    val selected = if (anchorIndex >= 0 && (isRoundtrip || tail.any { it.hasRemoteDialogueSource() })) {
        messages.take(anchorIndex + 1) + tail.filterNot { it.hasRemoteDialogueSource() }
            .takeWhile { it.role != MessageRole.USER }
    } else {
        messages
    }
    return selected.filterNot { it.isEphemeralInterjectionMessage || it.isVoiceCallSummary }
}

internal fun resolveMessagesForAnchoredTask(
    conversation: Conversation,
    anchorNodeId: Uuid,
): List<UIMessage> {
    val nodes = conversation.messageNodes
    val anchorIndex = nodes.indexOfFirst { it.id == anchorNodeId }
    if (anchorIndex < 0) return conversation.currentMessages

    val anchorCallId = nodes[anchorIndex].currentMessage.voiceCallTranscriptCallId
    fun skipUnrelated(message: UIMessage) = message.syncOrigin != null ||
        (message.isVoiceCallTranscript && message.voiceCallTranscriptCallId != anchorCallId)

    var endInclusive = anchorIndex
    for (idx in (anchorIndex + 1) until nodes.size) {
        val message = nodes[idx].currentMessage
        if (skipUnrelated(message)) continue
        if (message.role == MessageRole.ASSISTANT) {
            endInclusive = idx
        } else {
            break
        }
    }

    val result = ArrayList<UIMessage>(endInclusive + 1)
    for (idx in 0..endInclusive) {
        val stored = nodes[idx].currentMessage
        // Realtime speech after this anchor belongs to the call. A streaming reply
        // would otherwise continue the spoken assistant node and inherit its annotation.
        if (idx > anchorIndex && skipUnrelated(stored)) continue
        val msg = if (idx < anchorIndex) stored.mainChatScreenProjection(showPending = false) ?: continue else stored
        if (msg.isEphemeralInterjectionMessage || msg.isVoiceCallSummary) continue
        if (idx < anchorIndex && msg.role == MessageRole.ASSISTANT) {
            // Sanitize in-flight unexecuted tool parts from earlier concurrent tasks
            // so this task's prompt remains valid without mutating ConversationStore.
            val validParts = msg.parts.filter { part ->
                part !is UIMessagePart.Tool ||
                    part.isExecuted ||
                    part.isPending ||
                    part.approvalState.canResumeToolExecution()
            }
            if (validParts.isNotEmpty()) {
                result += if (validParts.size == msg.parts.size) msg else msg.copy(parts = validParts)
            }
        } else {
            result += msg
        }
    }
    return result
}
