package app.amber.feature.bot

import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.runtime.RunStatus
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ChatService
import app.amber.core.service.ConversationStore
import app.amber.feature.chat.api.ChatTurnArtifact
import app.amber.feature.cron.proactiveRunReplyText
import app.amber.feature.prompts.AgentSoulStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

const val BOT_CREATE_TOOL_NAME = "bot_create"
const val BOT_LIST_TOOL_NAME = "bot_list"
const val BOT_SEND_MESSAGE_TOOL_NAME = "bot_send_message"

val BOT_COLLABORATION_TOOL_NAMES: Set<String> = setOf(
    BOT_CREATE_TOOL_NAME,
    BOT_LIST_TOOL_NAME,
    BOT_SEND_MESSAGE_TOOL_NAME,
)

const val MAX_BOT_RELAY_HOPS = 2
const val BOT_RELAY_HOP_METADATA_KEY = "bot_relay_hop"
const val BOT_RELAY_FROM_ID_METADATA_KEY = "bot_relay_from_id"
const val BOT_RELAY_FROM_NAME_METADATA_KEY = "bot_relay_from_name"

data class BotDispatchResult(
    val dispatched: Boolean,
    val status: String,
    val error: String? = null,
)

/**
 * Execution seam for launching asynchronous cross-bot turns on independent conversations.
 */
interface BotMessageDispatcher {
    fun isRunning(conversationId: Uuid): Boolean

    suspend fun dispatchAsync(
        targetConversationId: Uuid,
        content: List<UIMessagePart>,
        onCompleted: suspend (replyText: String?, assistantMessageId: String?) -> Unit,
    ): BotDispatchResult
}

/**
 * Production dispatcher backed by [ChatService.startTaskMessage] so each specialist bot runs
 * concurrently on its own independent conversation without blocking the sender.
 */
class ChatServiceBotMessageDispatcher(
    private val chatServiceProvider: () -> ChatService,
    private val conversationRepository: ConversationRepository,
    private val conversationStore: ConversationStore,
    private val appScope: CoroutineScope,
) : BotMessageDispatcher {
    override fun isRunning(conversationId: Uuid): Boolean {
        val service = chatServiceProvider()
        if (conversationId in service.activeConversationIds.value) return true
        return service.localAsyncTaskCoordinator?.hasActiveOrQueuedTasks(conversationId) == true
    }

    override suspend fun dispatchAsync(
        targetConversationId: Uuid,
        content: List<UIMessagePart>,
        onCompleted: suspend (replyText: String?, assistantMessageId: String?) -> Unit,
    ): BotDispatchResult {
        val service = chatServiceProvider()
        return try {
            val taskRun = service.startTaskMessage(
                conversationId = targetConversationId,
                content = content,
            )
            appScope.launch(Dispatchers.IO) {
                try {
                    val terminal = taskRun.awaitTerminal()
                    if (terminal.status == RunStatus.COMPLETED) {
                        val messageId = (terminal.artifact as? ChatTurnArtifact)?.assistantMessageId
                        val replyText = extractCompletedReplyText(targetConversationId, messageId)
                        onCompleted(replyText, messageId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Errors are already surfaced on the target bot's conversation error store.
                }
            }
            BotDispatchResult(dispatched = true, status = "dispatched")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (busyOrFailed: IllegalStateException) {
            // If the target bot is already mid-turn, enqueue into its own conversation so work is not lost.
            if (busyOrFailed.message?.contains("already has running or pending work", ignoreCase = true) == true) {
                val accepted = service.sendMessage(
                    conversationId = targetConversationId,
                    content = content,
                    answer = true,
                )
                if (accepted) {
                    BotDispatchResult(dispatched = true, status = "queued")
                } else {
                    BotDispatchResult(dispatched = false, status = "error", error = "目标 Bot 无法接收该消息")
                }
            } else {
                BotDispatchResult(
                    dispatched = false,
                    status = "error",
                    error = busyOrFailed.message ?: "启动目标 Bot 失败",
                )
            }
        } catch (error: Throwable) {
            BotDispatchResult(
                dispatched = false,
                status = "error",
                error = error.message ?: error::class.simpleName ?: "启动目标 Bot 失败",
            )
        }
    }

    private suspend fun extractCompletedReplyText(
        conversationId: Uuid,
        assistantMessageId: String?,
    ): String? {
        if (!assistantMessageId.isNullOrBlank()) {
            val fromRepo = runCatching {
                conversationRepository.getConversationById(conversationId)?.proactiveRunReplyText(assistantMessageId)
            }.getOrNull()
            if (!fromRepo.isNullOrBlank()) return fromRepo
        }
        val live = conversationStore.getConversationFlowOrNull(conversationId)?.value
            ?: runCatching { conversationRepository.getConversationById(conversationId) }.getOrNull()
            ?: return null
        val latestAssistant = live.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
        return latestAssistant.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n\n") { it.text.trim() }
            .trim()
            .takeIf { it.isNotEmpty() }
    }
}

/**
 * Extracts the relay hop depth of the current turn from the latest user message metadata.
 * Ordinary direct human messages have hop = 0.
 */
fun extractRelayHopFromMessages(messages: List<UIMessage>): Int {
    val lastUser = messages.lastOrNull { it.role == MessageRole.USER } ?: return 0
    return lastUser.parts
        .filterIsInstance<UIMessagePart.Text>()
        .mapNotNull { part -> part.metadata?.get(BOT_RELAY_HOP_METADATA_KEY)?.jsonPrimitive?.intOrNull }
        .maxOrNull()
        ?.coerceAtLeast(0)
        ?: 0
}

/**
 * Coordinates the 3 resident approval-free bot collaboration tools (`bot_create`, `bot_list`,
 * `bot_send_message`) with strict main-only creation, self-send prevention, and `max_hops = 2`.
 */
class BotCollaborationCoordinator(
    private val specialistBotStore: SpecialistBotStore,
    private val mainSessionStore: PersonalAgentMainSessionStore,
    private val agentSoulStore: AgentSoulStore,
    private val dispatcher: BotMessageDispatcher,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    fun createToolsForConversation(
        conversationId: Uuid,
        currentHop: Int = 0,
    ): List<Tool> = listOf(
        createBotCreateTool(conversationId = conversationId, currentHop = currentHop),
        createBotListTool(),
        createBotSendMessageTool(conversationId = conversationId, currentHop = currentHop),
    )

    private fun mainPersonaDisplayName(): String =
        agentSoulStore.state.value.displayName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }

    private fun senderDescriptor(conversationId: Uuid): Pair<String, String> {
        val convStr = conversationId.toString()
        val specialist = specialistBotStore.findByConversationId(convStr)
        return if (specialist != null) {
            specialist.id to specialist.name
        } else {
            "main" to mainPersonaDisplayName()
        }
    }

    private fun buildRelayParts(
        senderId: String,
        senderName: String,
        message: String,
        hop: Int,
        replyToSender: Boolean,
    ): List<UIMessagePart> {
        val body = buildString {
            appendLine("来自「$senderName」的协作消息：")
            append(message.trim())
            if (replyToSender) {
                appendLine()
                appendLine()
                append("（完成后请直接给出清晰简洁的结论，系统会自动转告「$senderName」。）")
            }
        }
        val metadata = buildJsonObject {
            put(BOT_RELAY_HOP_METADATA_KEY, hop)
            put(BOT_RELAY_FROM_ID_METADATA_KEY, senderId)
            put(BOT_RELAY_FROM_NAME_METADATA_KEY, senderName)
        }
        return listOf(UIMessagePart.Text(text = body, metadata = metadata))
    }

    private suspend fun dispatchBetweenBots(
        senderConversationId: Uuid,
        targetConversationId: Uuid,
        targetBot: SpecialistBot?,
        message: String,
        hop: Int,
        replyToSender: Boolean,
    ): BotDispatchResult {
        val (senderId, senderName) = senderDescriptor(senderConversationId)
        val senderBot = specialistBotStore.findByConversationId(senderConversationId.toString())
        val parts = buildRelayParts(
            senderId = senderId,
            senderName = senderName,
            message = message,
            hop = hop,
            replyToSender = replyToSender,
        )
        return dispatcher.dispatchAsync(
            targetConversationId = targetConversationId,
            content = parts,
            onCompleted = { replyText, assistantMessageId ->
                val cleanReply = replyText?.trim().orEmpty()
                if (targetBot != null && cleanReply.isNotEmpty()) {
                    specialistBotStore.recordIncomingReply(
                        conversationId = targetBot.conversationId,
                        preview = cleanReply,
                        timestampMs = clock(),
                        messageId = assistantMessageId,
                    )
                }
                if (replyToSender && cleanReply.isNotEmpty() && hop + 1 <= MAX_BOT_RELAY_HOPS) {
                    val responderId = targetBot?.id ?: "main"
                    val responderName = targetBot?.name ?: mainPersonaDisplayName()
                    val backParts = buildRelayParts(
                        senderId = responderId,
                        senderName = responderName,
                        message = cleanReply,
                        hop = hop + 1,
                        replyToSender = false,
                    )
                    dispatcher.dispatchAsync(
                        targetConversationId = senderConversationId,
                        content = backParts,
                        onCompleted = { backReply, backMsgId ->
                            if (senderBot != null && !backReply.isNullOrBlank()) {
                                specialistBotStore.recordIncomingReply(
                                    conversationId = senderBot.conversationId,
                                    preview = backReply,
                                    timestampMs = clock(),
                                    messageId = backMsgId,
                                )
                            }
                        },
                    )
                }
            },
        )
    }

    private fun createBotCreateTool(
        conversationId: Uuid,
        currentHop: Int,
    ): Tool = Tool(
        name = BOT_CREATE_TOOL_NAME,
        description = "Create a new persistent on-device Specialist Bot with its own independent conversation and tailored role instructions (main persona session only). Optionally send an initial_message so the new bot starts working immediately in parallel.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "Clear short name for the specialist bot (e.g. 管钱助手, 英语陪练, 日程助理).")
                    })
                    put("instructions", buildJsonObject {
                        put("type", "string")
                        put("description", "Complete role instructions / system prompt written specifically for this bot: responsibilities, workflow, boundaries, and speaking tone.")
                    })
                    put("avatar_emoji", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional single emoji avatar for the bot (e.g. 💰, 📅, 📚). Defaults to 🤖.")
                    })
                    put("tagline", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional concise one-line summary of what this bot handles.")
                    })
                    put("initial_message", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional initial task or handoff message sent asynchronously to start the new bot immediately.")
                    })
                },
                required = listOf("name", "instructions"),
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        systemPrompt = { _, _ ->
            val mainConvId = mainSessionStore.localMainConversationId()
            if (conversationId.toString() == mainConvId) {
                """
                Specialist Bot collaboration:
                - You are the main persona. When the user wants a dedicated specialist bot (e.g. 管钱助手, 日程助手) or wants multiple independent assistants working in parallel, call `bot_create` and write a clear, actionable `instructions` prompt covering its exact duties, boundaries, and tone.
                - Use `bot_list` to inspect existing specialist bots and their running/unread state, and `bot_send_message` to delegate or coordinate asynchronously across bots (max_hops=$MAX_BOT_RELAY_HOPS).
                """.trimIndent()
            } else {
                ""
            }
        },
        execute = { input ->
            val mainConvId = mainSessionStore.localMainConversationId()
            if (conversationId.toString() != mainConvId) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "main_session_only")
                    put("message", "只有主化身会话可以创建新的专职 Bot，专职 Bot 无法再创建下级 Bot。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }
            val obj = runCatching { input.jsonObject }.getOrNull()
            val name = obj?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val instructions = obj?.get("instructions")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val avatarEmoji = (obj?.get("avatar_emoji") ?: obj?.get("avatarEmoji"))
                ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val tagline = obj?.get("tagline")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val initialMessage = (obj?.get("initial_message") ?: obj?.get("initialMessage"))
                ?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

            if (name.isEmpty() || instructions.isEmpty()) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "invalid_arguments")
                    put("message", "创建专职 Bot 需要提供非空的 name 和 instructions。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            val created = try {
                specialistBotStore.create(
                    name = name,
                    instructions = instructions,
                    avatarEmoji = avatarEmoji.ifEmpty { SpecialistBotStore.DEFAULT_AVATAR_EMOJI },
                    tagline = tagline,
                )
            } catch (error: IllegalArgumentException) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "create_rejected")
                    put("message", error.message ?: "无法创建该专职 Bot。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            var initialDispatch: BotDispatchResult? = null
            if (initialMessage.isNotEmpty()) {
                val nextHop = currentHop + 1
                initialDispatch = if (nextHop <= MAX_BOT_RELAY_HOPS) {
                    dispatchBetweenBots(
                        senderConversationId = conversationId,
                        targetConversationId = Uuid.parse(created.conversationId),
                        targetBot = created,
                        message = initialMessage,
                        hop = nextHop,
                        replyToSender = false,
                    )
                } else {
                    BotDispatchResult(
                        dispatched = false,
                        status = "error",
                        error = "max_hops_exceeded",
                    )
                }
            }

            val payload = buildJsonObject {
                put("ok", true)
                put("status", "created")
                put("bot", buildJsonObject {
                    put("id", created.id)
                    put("name", created.name)
                    put("avatar_emoji", created.avatarEmoji)
                    put("tagline", created.tagline)
                    put("conversation_id", created.conversationId)
                    put("created_at_ms", created.createdAtMs)
                })
                put("initial_message_dispatched", initialDispatch?.dispatched == true)
                initialDispatch?.error?.let { put("initial_message_error", it) }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun createBotListTool(): Tool = Tool(
        name = BOT_LIST_TOOL_NAME,
        description = "List the main persona and all on-device Specialist Bots, including id, name, tagline, avatar_emoji, is_running, unread_count, and last_preview.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {},
                required = emptyList(),
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = {
            val mainConvIdStr = mainSessionStore.localMainConversationId()
            val mainConvId = Uuid.parse(mainConvIdStr)
            val mainSoul = agentSoulStore.state.value
            val bots = specialistBotStore.list()
            val payload = buildJsonObject {
                put("ok", true)
                put("status", "ok")
                put("main", buildJsonObject {
                    put("id", "main")
                    put("name", mainSoul.displayName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME })
                    put("tagline", mainSoul.tagline)
                    put("avatar_emoji", "✨")
                    put("is_main", true)
                    put("is_running", dispatcher.isRunning(mainConvId))
                    put("unread_count", 0)
                    put("last_preview", "")
                    put("conversation_id", mainConvIdStr)
                })
                put("specialist_bots", buildJsonArray {
                    bots.forEach { bot ->
                        val running = runCatching { dispatcher.isRunning(Uuid.parse(bot.conversationId)) }
                            .getOrDefault(false)
                        add(buildJsonObject {
                            put("id", bot.id)
                            put("name", bot.name)
                            put("tagline", bot.tagline)
                            put("avatar_emoji", bot.avatarEmoji)
                            put("is_main", false)
                            put("is_running", running)
                            put("unread_count", bot.unreadCount)
                            put("last_preview", bot.lastMessagePreview)
                            put("conversation_id", bot.conversationId)
                        })
                    }
                })
                put("total_specialist_bots", bots.size)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )

    private fun createBotSendMessageTool(
        conversationId: Uuid,
        currentHop: Int,
    ): Tool = Tool(
        name = BOT_SEND_MESSAGE_TOOL_NAME,
        description = "Send an asynchronous message or task to another Specialist Bot (by bot_id or name) or back to the main persona (target=\"main\"). Runs concurrently on the target's own conversation without blocking you. Guarded by max_hops=2 and forbids sending to yourself.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("target", buildJsonObject {
                        put("type", "string")
                        put("description", "Target bot_id, bot name, or \"main\" to message the main persona.")
                    })
                    put("message", buildJsonObject {
                        put("type", "string")
                        put("description", "Clear message, handoff instruction, or report to send to the target bot.")
                    })
                    put("reply_to_sender", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Optional. If true, automatically relay the target bot's reply back to your conversation when done (subject to max_hops=2). Defaults to false.")
                    })
                },
                required = listOf("target", "message"),
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            val obj = runCatching { input.jsonObject }.getOrNull()
            val targetRaw = obj?.get("target")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val message = obj?.get("message")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val replyToSender = (obj?.get("reply_to_sender") ?: obj?.get("replyToSender"))
                ?.jsonPrimitive?.let {
                    it.booleanOrNull ?: it.contentOrNull?.equals("true", ignoreCase = true)
                } ?: false

            if (targetRaw.isEmpty() || message.isEmpty()) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "invalid_arguments")
                    put("message", "需要提供非空的 target 和 message。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            val nextHop = currentHop + 1
            if (nextHop > MAX_BOT_RELAY_HOPS) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "max_hops_exceeded")
                    put("current_hop", currentHop)
                    put("max_hops", MAX_BOT_RELAY_HOPS)
                    put("message", "已达到 Bot 协作最大传递跳数（$MAX_BOT_RELAY_HOPS 跳），为防止循环已拒绝本次转发。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            val mainConvIdStr = mainSessionStore.localMainConversationId()
            val mainName = mainPersonaDisplayName()
            val targetIsMain = targetRaw.equals("main", ignoreCase = true) ||
                SpecialistBotStore.isReservedMainName(targetRaw) ||
                targetRaw.equals(mainName, ignoreCase = true)

            val targetBot = if (targetIsMain) null else specialistBotStore.findByIdOrName(targetRaw)
            if (!targetIsMain && targetBot == null) {
                val available = specialistBotStore.list().map { it.name }
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "target_not_found")
                    put("target", targetRaw)
                    put("available_targets", buildJsonArray {
                        add("main")
                        available.forEach { add(it) }
                    })
                    put("message", "未找到名为「$targetRaw」的专职 Bot，请先调用 bot_list 确认目标。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            val targetConvIdStr = targetBot?.conversationId ?: mainConvIdStr
            val targetConvId = Uuid.parse(targetConvIdStr)
            if (targetConvId == conversationId) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "self_send_forbidden")
                    put("message", "不能向当前自身会话发送协作消息。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }

            val dispatchResult = dispatchBetweenBots(
                senderConversationId = conversationId,
                targetConversationId = targetConvId,
                targetBot = targetBot,
                message = message,
                hop = nextHop,
                replyToSender = replyToSender,
            )

            val payload = buildJsonObject {
                put("ok", dispatchResult.dispatched)
                put("status", dispatchResult.status)
                put("target_id", targetBot?.id ?: "main")
                put("target_name", targetBot?.name ?: mainName)
                put("target_conversation_id", targetConvIdStr)
                put("hop", nextHop)
                put("max_hops", MAX_BOT_RELAY_HOPS)
                put("reply_to_sender", replyToSender)
                dispatchResult.error?.let { put("error", it) }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
}
