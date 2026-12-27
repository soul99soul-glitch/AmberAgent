package app.amber.feature.bot

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.prompts.MaxAnimatedImportBytes
import app.amber.feature.tools.SafeMediaSourceResolver
import java.io.File
import org.robolectric.annotation.GraphicsMode
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.chat.impl.resolveTurnBot
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.tools.TOOL_SEARCH_TOOL_NAME
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolRisk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BotCollaborationToolsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private data class RecordedDispatch(
        val targetConversationId: Uuid,
        val content: List<UIMessagePart>,
    )

    private class FakeBotDispatcher : BotMessageDispatcher {
        val runningIds = mutableSetOf<Uuid>()
        val dispatches = mutableListOf<RecordedDispatch>()
        var autoCompleteReply: String? = "收到，已处理完毕。"

        override fun isRunning(conversationId: Uuid): Boolean = conversationId in runningIds

        override suspend fun dispatchAsync(
            targetConversationId: Uuid,
            content: List<UIMessagePart>,
            onCompleted: suspend (replyText: String?, assistantMessageId: String?) -> Unit,
        ): BotDispatchResult {
            dispatches += RecordedDispatch(targetConversationId, content)
            val reply = autoCompleteReply
            if (reply != null) {
                onCompleted(reply, "assistant-msg-${dispatches.size}")
            }
            return BotDispatchResult(dispatched = true, status = "dispatched")
        }
    }

    private lateinit var mainSessionStore: PersonalAgentMainSessionStore
    private lateinit var soulStore: AgentSoulStore
    private lateinit var botStore: SpecialistBotStore
    private lateinit var dispatcher: FakeBotDispatcher
    private lateinit var coordinator: BotCollaborationCoordinator
    private lateinit var mainConvId: Uuid

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("bot_collab_test_${Uuid.random()}", Context.MODE_PRIVATE)
        mainSessionStore = PersonalAgentMainSessionStore.createForTesting(prefs)
        mainConvId = Uuid.parse(mainSessionStore.localMainConversationId())
        soulStore = AgentSoulStore(storageFile = null)
        soulStore.update(displayName = "赵匡胤", tagline = "主化身", soulMarkdown = "豪爽务实")
        botStore = SpecialistBotStore(context, asyncPersist = false)
        val media = SafeMediaSourceResolver(context, null)
        val avatars = AgentPersonaAvatarStore(context)
        dispatcher = FakeBotDispatcher()
        coordinator = BotCollaborationCoordinator(
            specialistBotStore = botStore,
            mainSessionStore = mainSessionStore,
            agentSoulStore = soulStore,
            dispatcher = dispatcher,
            importAvatar = { path, conversationId ->
                val bytes = media.resolve(path, conversationId).readBytesCapped(MaxAnimatedImportBytes)
                avatars.importSlotBytes(bytes).bytes
            },
        )
    }

    @Test
    fun onlyHostCreationRequestsReachTargetBot() = runBlocking {
        val bot = botStore.create("沈砚", "维护账簿")
        val original = MiniAppCreationRequest(Uuid.random().toString(), "让沈砚创建一本账簿小应用")
        for (request in listOf(null, original)) {
            val send = coordinator.createToolsForConversation(mainConvId, creation = request).single { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
            send.execute(buildJsonObject {
                put("target", bot.id)
                put("message", "创建一个小应用")
            })
            val relay = UIMessage(role = MessageRole.USER, parts = dispatcher.dispatches.last().content)
            val (caller, generation) = app.amber.feature.chat.impl.resolveMiniAppTurn(
                bot.conversationId, false, bot, listOf(relay), false)
            assertEquals(bot.id, caller?.botId)
            assertEquals(request?.messageId, generation?.originalId)
        }
    }

    private fun parsePayload(parts: List<UIMessagePart>): JsonObject =
        json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    @Test
    fun `bot tools are resident minimal approval-free normal risk and have natural activity phrases`() {
        val botTools = coordinator.createToolsForConversation(mainConvId)
        assertEquals(BOT_COLLABORATION_TOOL_NAMES, botTools.map { it.name }.toSet())

        // 1. Minimal profile keeps all bot tools tools.
        val filtered = ToolProfileFilter.filter(botTools, MainAgentToolProfile.MINIMAL)
        assertEquals(BOT_COLLABORATION_TOOL_NAMES, filtered.tools.map { it.name }.toSet())

        // 2. Registry marks all bot tools Normal risk, mutates=false, needsApproval=false, autoApprovable=true.
        val registry = ToolRegistry.from(botTools)
        BOT_COLLABORATION_TOOL_NAMES.forEach { name ->
            val meta = registry.metadataFor(name)!!
            assertFalse("$name mutates should be false", meta.mutates)
            assertFalse("$name needsApproval should be false", meta.needsApproval)
            assertTrue("$name autoApprovable should be true", meta.autoApprovable)
            assertEquals(ToolRisk.Normal, meta.risk)
        }

        // 3. ToolExposureState keeps all bot tools resident in lazy mode (>40 tools).
        val hiddenTools = (0 until 45).map { idx ->
            Tool(name = "hidden_$idx", description = "hidden $idx", execute = { listOf(UIMessagePart.Text("ok")) })
        }
        val searchTool = Tool(name = TOOL_SEARCH_TOOL_NAME, description = "search", execute = { emptyList() })
        val exposure = ToolExposureState.from(hiddenTools + botTools + searchTool)
        assertTrue(exposure.enabled)
        val exposedNames = exposure.toolsForStep().map { it.name }.toSet()
        assertTrue(BOT_COLLABORATION_TOOL_NAMES.all { it in exposedNames })

        // 4. Natural Chinese phrases.
        assertEquals("正在更新助手头像", describeToolActivityNaturally(BOT_SET_AVATAR_TOOL_NAME))
        assertEquals("正在创建专职助手", describeToolActivityNaturally(BOT_CREATE_TOOL_NAME))
        assertEquals("正在查看专职助手", describeToolActivityNaturally(BOT_LIST_TOOL_NAME))
        assertEquals("正在联系专职助手", describeToolActivityNaturally(BOT_SEND_MESSAGE_TOOL_NAME))
        assertEquals(
            "正在向主对话汇报",
            describeToolActivityNaturally(
                BOT_SEND_MESSAGE_TOOL_NAME,
                buildJsonObject { put("target", "main") },
            ),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `main session can import replace and clear local images without exposing private paths`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = File(context.filesDir, "images/source.jpg")
        source.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
        source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
        val tools = coordinator.createToolsForConversation(mainConvId).associateBy { it.name }
        val result = parsePayload(tools.getValue(BOT_CREATE_TOOL_NAME).execute(buildJsonObject {
            put("name", "日程助手")
            put("instructions", "安排日程")
            put("avatar_path", source.path)
        }))
        assertTrue(result.toString(), result["ok"]!!.jsonPrimitive.boolean)
        val bot = botStore.list().single()
        val first = File(bot.avatarPath!!)
        assertFalse(result.toString().contains(first.path))
        assertEquals("png", first.extension)
        assertEquals(384, BitmapFactory.decodeFile(first.path).width)
        val tool = tools.getValue(BOT_SET_AVATAR_TOOL_NAME)
        val gif = File(source.parentFile, "test.gif").apply {
            writeBytes(java.util.Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="))
        }
        val change = buildJsonObject { put("bot_id", bot.id); put("avatar_path", gif.path) }
        val rejected = coordinator.createToolsForConversation(Uuid.parse(bot.conversationId))
            .single { it.name == BOT_SET_AVATAR_TOOL_NAME }
        assertEquals("main_session_only", parsePayload(rejected.execute(change))["error"]!!.jsonPrimitive.content)
        val invalid = buildJsonObject { put("bot_id", bot.id); put("avatar_path", first.path) }
        assertEquals("invalid_avatar", parsePayload(tool.execute(invalid))["error"]!!.jsonPrimitive.content)
        assertEquals(bot, botStore.list().single())
        assertTrue(parsePayload(tool.execute(change))["ok"]!!.jsonPrimitive.boolean)
        val second = File(botStore.list().single().avatarPath!!)
        assertFalse(first.exists())
        assertTrue(gif.readBytes().contentEquals(second.readBytes()))
        val clear = buildJsonObject { put("bot_id", bot.id); put("clear", true) }
        assertTrue(parsePayload(tool.execute(clear))["ok"]!!.jsonPrimitive.boolean)
        assertFalse(second.exists())
        assertTrue(source.isFile && gif.isFile)
        assertEquals(null, SpecialistBotStore(context).list().single().avatarPath)
    }

    @Test
    fun `bot_create succeeds in main session with initial_message and is rejected in specialist bot session`() = runBlocking {
        val mainTools = coordinator.createToolsForConversation(mainConvId).associateBy { it.name }
        val createdResp = parsePayload(
            mainTools.getValue(BOT_CREATE_TOOL_NAME).execute(
                buildJsonObject {
                    put("name", "管钱助手")
                    put("instructions", "帮用户记账与预算管理")
                    put("avatar_emoji", "💰")
                    put("tagline", "账单与预算")
                    put("initial_message", "先整理一下本月餐饮预算模板")
                },
            ),
        )
        assertTrue(createdResp["ok"]!!.jsonPrimitive.boolean)
        assertTrue(createdResp["initial_message_dispatched"]!!.jsonPrimitive.boolean)
        val botId = createdResp["bot"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val botConvId = Uuid.parse(createdResp["bot"]!!.jsonObject["conversation_id"]!!.jsonPrimitive.content)

        // Initial message was dispatched with hop=1 and updated unread/preview on completion.
        assertEquals(1, dispatcher.dispatches.size)
        assertEquals(botConvId, dispatcher.dispatches.single().targetConversationId)
        val sentHop = extractRelayHopFromMessages(
            listOf(UIMessage(role = MessageRole.USER, parts = dispatcher.dispatches.single().content)),
        )
        assertEquals(1, sentHop)
        val createdBot = botStore.findById(botId)!!
        assertEquals(1, createdBot.unreadCount)
        assertEquals("收到，已处理完毕。", createdBot.lastMessagePreview)

        // Specialist bot attempting to call bot_create must be rejected.
        val botTools = coordinator.createToolsForConversation(botConvId).associateBy { it.name }
        val rejected = parsePayload(
            botTools.getValue(BOT_CREATE_TOOL_NAME).execute(
                buildJsonObject {
                    put("name", "套娃助手")
                    put("instructions", "不应该成功")
                },
            ),
        )
        assertFalse(rejected["ok"]!!.jsonPrimitive.boolean)
        assertEquals("main_session_only", rejected["error"]!!.jsonPrimitive.content)
        assertEquals(1, botStore.list().size)
    }

    @Test
    fun `scheduled turn takes the native assignment only from its own trigger`() {
        val bot = botStore.create("日程助理", "管日程")
        val cronId = Uuid.random()
        val assigned = UIMessage(role = MessageRole.USER, parts = listOf(
            UIMessagePart.Text("提醒", metadata = buildJsonObject { put(CRON_SPECIALIST_BOT_ID_METADATA_KEY, bot.id) }),
        ))
        assertEquals(bot, botStore.resolveTurnBot(cronId, listOf(assigned, UIMessage.assistant("好"))))
        assertEquals(null, botStore.resolveTurnBot(cronId, listOf(assigned, UIMessage.user("unassigned"))))
        assertEquals(bot, botStore.resolveTurnBot(Uuid.parse(bot.conversationId), listOf(UIMessage.user("hi"))))
        botStore.delete(bot.id)
        assertEquals(null, botStore.resolveTurnBot(cronId, listOf(assigned)))
    }

    @Test
    fun `a specialist can share the display name of main and receives no impossible reply promise`() = runBlocking {
        val bot = botStore.create("赵匡胤", "负责日程")
        val send = coordinator.createToolsForConversation(mainConvId, currentHop = 1)
            .single { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
        val response = parsePayload(send.execute(buildJsonObject {
            put("target", bot.name)
            put("message", "整理提醒")
            put("reply_to_sender", true)
        }))
        assertTrue(response.getValue("ok").jsonPrimitive.boolean)
        assertFalse(response.getValue("reply_to_sender").jsonPrimitive.boolean)
        assertEquals(Uuid.parse(bot.conversationId), dispatcher.dispatches.single().targetConversationId)
        val sent = dispatcher.dispatches.single().content.single() as UIMessagePart.Text
        assertFalse(sent.text.contains("自动转告"))
    }

    @Test
    fun botListMasksCredentialsInPreview() = runBlocking {
        val bot = botStore.create(name = "助理", instructions = "管日程")
        botStore.recordIncomingReply(bot.conversationId, "token=hidden", messageId = "preview")
        val tool = coordinator.createToolsForConversation(mainConvId).single { it.name == BOT_LIST_TOOL_NAME }
        val item = parsePayload(tool.execute(buildJsonObject {}))["specialist_bots"]!!.jsonArray.single().jsonObject
        assertEquals("token=[redacted]", item["last_preview"]!!.jsonPrimitive.content)
    }

    @Test
    fun `bot_list reports main persona and specialist bot running and unread status`() = runBlocking {
        val bot = botStore.create(name = "日程助理", instructions = "管日程", avatarEmoji = "📅", tagline = "提醒与排期")
        val botConvId = Uuid.parse(bot.conversationId)
        dispatcher.runningIds += botConvId
        botStore.recordIncomingReply(bot.conversationId, "明天上午 10 点有例会。", messageId = "m1")

        val listTool = coordinator.createToolsForConversation(mainConvId).first { it.name == BOT_LIST_TOOL_NAME }
        val listed = parsePayload(listTool.execute(buildJsonObject {}))

        assertTrue(listed["ok"]!!.jsonPrimitive.boolean)
        assertEquals("赵匡胤", listed["main"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val item = listed["specialist_bots"]!!.jsonArray.single().jsonObject
        assertEquals(bot.id, item["id"]!!.jsonPrimitive.content)
        assertEquals("日程助理", item["name"]!!.jsonPrimitive.content)
        assertEquals("📅", item["avatar_emoji"]!!.jsonPrimitive.content)
        assertTrue(item["is_running"]!!.jsonPrimitive.boolean)
        assertEquals(1, item["unread_count"]!!.jsonPrimitive.int)
        assertEquals("明天上午 10 点有例会。", item["last_preview"]!!.jsonPrimitive.content)
    }

    @Test
    fun `bot_send_message enforces self-send guard max_hops=2 and reply_to_sender relay`() = runBlocking {
        val botA = botStore.create(name = "管钱助手", instructions = "管账")
        val botB = botStore.create(name = "日程助理", instructions = "管日程")
        val botAConv = Uuid.parse(botA.conversationId)
        val botBConv = Uuid.parse(botB.conversationId)

        // 1. Self-send forbidden (main -> main and botA -> botA).
        val mainSend = coordinator.createToolsForConversation(mainConvId, currentHop = 0)
            .first { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
        val selfMain = parsePayload(
            mainSend.execute(buildJsonObject { put("target", "main"); put("message", "hi") }),
        )
        assertFalse(selfMain["ok"]!!.jsonPrimitive.boolean)
        assertEquals("self_send_forbidden", selfMain["error"]!!.jsonPrimitive.content)

        val botASendHop0 = coordinator.createToolsForConversation(botAConv, currentHop = 0)
            .first { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
        val selfBotA = parsePayload(
            botASendHop0.execute(buildJsonObject { put("target", "管钱助手"); put("message", "self") }),
        )
        assertFalse(selfBotA["ok"]!!.jsonPrimitive.boolean)
        assertEquals("self_send_forbidden", selfBotA["error"]!!.jsonPrimitive.content)

        // 2. Main (hop=0) -> botA (hop=1) with reply_to_sender=true relays back to main at hop=2 (no further loop).
        val relayResp = parsePayload(
            mainSend.execute(
                buildJsonObject {
                    put("target", "管钱助手")
                    put("message", "查本月总支出")
                    put("reply_to_sender", true)
                },
            ),
        )
        assertTrue(relayResp["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, relayResp["hop"]!!.jsonPrimitive.int)
        // Dispatch #1 -> botA (hop=1), Dispatch #2 -> auto-relay back to main (hop=2).
        assertEquals(2, dispatcher.dispatches.size)
        assertEquals(botAConv, dispatcher.dispatches[0].targetConversationId)
        assertEquals(mainConvId, dispatcher.dispatches[1].targetConversationId)
        assertEquals(
            2,
            extractRelayHopFromMessages(listOf(UIMessage(role = MessageRole.USER, parts = dispatcher.dispatches[1].content))),
        )

        // 3. Hop=1 -> hop=2 is allowed.
        dispatcher.dispatches.clear()
        val botASendHop1 = coordinator.createToolsForConversation(botAConv, currentHop = 1)
            .first { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
        val hop2Resp = parsePayload(
            botASendHop1.execute(buildJsonObject { put("target", botB.id); put("message", "加一个还信用卡提醒") }),
        )
        assertTrue(hop2Resp["ok"]!!.jsonPrimitive.boolean)
        assertEquals(2, hop2Resp["hop"]!!.jsonPrimitive.int)
        assertEquals(botBConv, dispatcher.dispatches.single().targetConversationId)

        // 4. Hop=2 -> hop=3 is blocked by max_hops=2 guard.
        dispatcher.dispatches.clear()
        val botBSendHop2 = coordinator.createToolsForConversation(botBConv, currentHop = 2)
            .first { it.name == BOT_SEND_MESSAGE_TOOL_NAME }
        val blocked = parsePayload(
            botBSendHop2.execute(buildJsonObject { put("target", "main"); put("message", "再回传") }),
        )
        assertFalse(blocked["ok"]!!.jsonPrimitive.boolean)
        assertEquals("max_hops_exceeded", blocked["error"]!!.jsonPrimitive.content)
        assertEquals(2, blocked["max_hops"]!!.jsonPrimitive.int)
        assertTrue(dispatcher.dispatches.isEmpty())
    }
}
