package app.amber.feature.bot

import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.repository.ConversationRepository
import app.amber.core.service.ChatService
import app.amber.core.service.ConversationStore
import app.amber.feature.cron.proactiveRunReplyText
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.runtime.ColdStartRuntimeRecoveryGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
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
const val BOT_SET_AVATAR_TOOL_NAME = "bot_set_avatar"
const val BOT_LIST_TOOL_NAME = "bot_list"
const val BOT_SEND_MESSAGE_TOOL_NAME = "bot_send_message"

val BOT_COLLABORATION_TOOL_NAMES: Set<String> = setOf(
    BOT_CREATE_TOOL_NAME,
    BOT_SET_AVATAR_TOOL_NAME,
    BOT_LIST_TOOL_NAME,
    BOT_SEND_MESSAGE_TOOL_NAME,
)

const val CRON_SPECIALIST_BOT_ID_METADATA_KEY = "cron_specialist_bot_id"

data class MiniAppCreationRequest(val messageId: String, val text: String)
internal const val MINIAPP_REQUEST_ID = "miniapp_request_id"
internal const val MINIAPP_REQUEST_TEXT = "miniapp_request_text"
internal const val RELAY_TARGET_BOT_ID = "relay_target_bot_id"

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

/** Submits independent anchored turns to the existing local execution queue. */
class ChatServiceBotMessageDispatcher(
    private val chatServiceProvider: () -> ChatService,
    private val conversationRepository: ConversationRepository,
    private val conversationStore: ConversationStore,
    private val recoveryGate: ColdStartRuntimeRecoveryGate,
    private val appScope: CoroutineScope,
) : BotMessageDispatcher {
    override fun isRunning(conversationId: Uuid): Boolean {
        val service = chatServiceProvider()
        return conversationId in service.activeConversationIds.value ||
            service.localAsyncTaskCoordinator?.isBusyForBotDispatch(conversationId) == true
    }

    override suspend fun dispatchAsync(
        targetConversationId: Uuid,
        content: List<UIMessagePart>,
        onCompleted: suspend (replyText: String?, assistantMessageId: String?) -> Unit,
    ): BotDispatchResult = try {
        recoveryGate.awaitReady()
        val tasks = checkNotNull(chatServiceProvider().localAsyncTaskCoordinator)
        val dispatch = tasks.submitBotMessage(targetConversationId, content)
        appScope.launch(Dispatchers.IO) {
            val artifact = dispatch.completion.await() ?: return@launch
            val messageId = artifact.assistantMessageId
            try {
                val reply = conversationStore.getConversationFlowOrNull(targetConversationId)?.value
                    ?.proactiveRunReplyText(messageId)
                    ?: conversationRepository.getConversationById(targetConversationId)?.proactiveRunReplyText(messageId)
                onCompleted(reply, messageId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("BotMessageDispatcher", "Failed to deliver completed relay", error)
            }
        }
        BotDispatchResult(dispatched = true, status = if (dispatch.queued) "queued" else "dispatched")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        BotDispatchResult(dispatched = false, status = "error", error = error.message ?: "启动目标 Bot 失败")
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
 * Coordinates main-only profile changes, bot discovery and bounded cross-bot messaging.
 */
class BotCollaborationCoordinator(
    private val specialistBotStore: SpecialistBotStore,
    private val mainSessionStore: PersonalAgentMainSessionStore,
    private val agentSoulStore: AgentSoulStore,
    private val dispatcher: BotMessageDispatcher,
    private val importAvatar: suspend (path: String, conversationId: String) -> ByteArray,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    fun createToolsForConversation(
        conversationId: Uuid,
        currentHop: Int = 0,
        creation: MiniAppCreationRequest? = null,
    ): List<Tool> = listOf(
        createBotCreateTool(conversationId = conversationId, currentHop = currentHop, creation = creation),
        createBotSetAvatarTool(conversationId),
        createBotListTool(),
        createBotSendMessageTool(conversationId = conversationId, currentHop = currentHop, creation = creation),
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
        targetBotId: String?,
        creation: MiniAppCreationRequest? = null,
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
            if (targetBotId != null) {
                put(RELAY_TARGET_BOT_ID, targetBotId)
                if (creation != null && hop == 1) {
                    put(MINIAPP_REQUEST_ID, creation.messageId)
                    put(MINIAPP_REQUEST_TEXT, creation.text)
                }
            }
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
        creation: MiniAppCreationRequest?,
    ): BotDispatchResult {
        val (senderId, senderName) = senderDescriptor(senderConversationId)
        val senderBot = specialistBotStore.findByConversationId(senderConversationId.toString())
        val parts = buildRelayParts(
            targetBotId = targetBot?.id,
            creation = creation,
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
                if (replyToSender && cleanReply.isNotEmpty() && hop < MAX_BOT_RELAY_HOPS &&
                    (senderBot == null || specialistBotStore.findById(senderBot.id) != null)
                ) {
                    val responderId = targetBot?.id ?: "main"
                    val responderName = targetBot?.name ?: mainPersonaDisplayName()
                    val backParts = buildRelayParts(
                        targetBotId = senderBot?.id,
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
        creation: MiniAppCreationRequest?,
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
                    put("avatar_path", avatarPathSchema)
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

            val avatar = obj?.get("avatar_path")?.let {
                readAvatar(it as? JsonPrimitive, conversationId) ?: return@Tool avatarError("invalid_avatar")
            }
            val created = try {
                withContext(Dispatchers.IO) {
                    specialistBotStore.create(
                        name = name,
                        instructions = instructions,
                        avatarEmoji = avatarEmoji.ifEmpty { SpecialistBotStore.DEFAULT_AVATAR_EMOJI },
                        tagline = tagline,
                        avatarBytes = avatar,
                    )
                }
            } catch (error: java.io.IOException) {
                val payload = buildJsonObject {
                    put("ok", false)
                    put("error", "storage_error")
                    put("message", "无法保存该专职 Bot，请检查设备存储后重试。")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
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
                        creation = creation,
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
                    put("has_custom_avatar", created.avatarPath != null)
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

    private val avatarPathSchema = buildJsonObject {
        put("type", "string")
        put("description", "Local image path in /workspace or accessible chat media. A private copy is saved.")
    }

    private suspend fun readAvatar(path: JsonPrimitive?, conversationId: Uuid): ByteArray? {
        if (path == null || !path.isString || path.content.isBlank()) return null
        return try {
            importAvatar(path.content.trim(), conversationId.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Never echo private file paths or provider errors into the conversation.
        }
    }

    private fun avatarError(code: String) = listOf(UIMessagePart.Text(buildJsonObject {
        put("ok", false)
        put("error", code)
    }.toString()))

    private fun createBotSetAvatarTool(conversationId: Uuid) = Tool(
        name = BOT_SET_AVATAR_TOOL_NAME,
        description = "Set or replace a specialist bot portrait with avatar_path, or restore its emoji with clear=true. Main session only.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("bot_id", buildJsonObject { put("type", "string") })
                    put("avatar_path", avatarPathSchema)
                    put("clear", buildJsonObject { put("type", "boolean") })
                },
                required = listOf("bot_id"),
            )
        },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { input ->
            if (conversationId.toString() != mainSessionStore.localMainConversationId()) {
                return@Tool avatarError("main_session_only")
            }
            val obj = input.jsonObject
            val id = (obj["bot_id"] as? JsonPrimitive)?.contentOrNull
            val bot = specialistBotStore.findById(id) ?: return@Tool avatarError("bot_not_found")
            val clear = (obj["clear"] as? JsonPrimitive)?.booleanOrNull == true
            if (clear == ("avatar_path" in obj)) return@Tool avatarError("invalid_arguments")
            val bytes = if (clear) null else {
                readAvatar(obj["avatar_path"] as? JsonPrimitive, conversationId)
                    ?: return@Tool avatarError("invalid_avatar")
            }
            val updated = try {
                withContext(Dispatchers.IO) {
                    specialistBotStore.update(bot.id, avatarBytes = bytes, clearAvatar = clear)
                }
            } catch (_: java.io.IOException) {
                return@Tool avatarError("storage_error")
            } ?: return@Tool avatarError("bot_not_found")
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("bot_id", updated.id)
                put("has_custom_avatar", updated.avatarPath != null)
            }.toString()))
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
                            put("has_custom_avatar", bot.avatarPath != null)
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
            listOf(UIMessagePart.Text(app.amber.feature.plugin.redactPluginData(payload).toString()))
        },
    )

    private fun createBotSendMessageTool(
        conversationId: Uuid,
        currentHop: Int,
        creation: MiniAppCreationRequest?,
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
            val targetBot = specialistBotStore.findByIdOrName(targetRaw)?.takeUnless { it.archived }
            val targetIsMain = targetBot == null && (SpecialistBotStore.isReservedMainName(targetRaw) ||
                targetRaw.equals(mainName, ignoreCase = true))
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

            val canReply = replyToSender && nextHop < MAX_BOT_RELAY_HOPS
            val dispatchResult = dispatchBetweenBots(
                senderConversationId = conversationId,
                targetConversationId = targetConvId,
                targetBot = targetBot,
                creation = creation,
                message = message,
                hop = nextHop,
                replyToSender = canReply,
            )

            val payload = buildJsonObject {
                put("ok", dispatchResult.dispatched)
                put("status", dispatchResult.status)
                put("target_id", targetBot?.id ?: "main")
                put("target_name", targetBot?.name ?: mainName)
                put("target_conversation_id", targetConvIdStr)
                put("hop", nextHop)
                put("max_hops", MAX_BOT_RELAY_HOPS)
                put("reply_to_sender", canReply && dispatchResult.dispatched)
                dispatchResult.error?.let { put("error", it) }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
}
