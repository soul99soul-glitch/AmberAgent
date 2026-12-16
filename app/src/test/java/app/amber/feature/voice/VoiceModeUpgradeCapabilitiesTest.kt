package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryRecord
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.MemoryProfile
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.todo.PersonalTodoStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceModeUpgradeCapabilitiesTest {
    @Test
    fun `system timeout and empty results cannot submit partial decisions`() {
        val results = listOf(null, " ", "同意").map { CascadedTranscript.system(it, "同意") }
        assertEquals(listOf("同意", "同意", "同意"), results.map { it.text })
        assertEquals(listOf("同意"), results.mapNotNull { it.decisionText })
    }


    // ---- 1. Oral Tool Approval & ask_user ----

    @Test
    fun `standard tool approval matches explicit approve and deny but ignores ambiguous phrases`() {
        val pendingTool = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "web_search",
            input = """{"query":"天气"}""",
            approvalState = ToolApprovalState.Pending,
        )
        val interaction = VoiceInteractiveDecisionMatcher.extractPendingInteraction(pendingTool)
        assertTrue(interaction is PendingVoiceInteraction.ToolApproval)
        val approval = interaction as PendingVoiceInteraction.ToolApproval
        assertFalse(approval.isHighRisk)

        assertTrue(VoiceInteractiveDecisionMatcher.match("同意执行", approval) is VoiceDecisionMatch.Approve)
        assertTrue(VoiceInteractiveDecisionMatcher.match("算了取消吧", approval) is VoiceDecisionMatch.Deny)
        assertEquals(VoiceDecisionMatch.Unmatched, VoiceInteractiveDecisionMatcher.match("嗯", approval))
        assertEquals(VoiceDecisionMatch.Unmatched, VoiceInteractiveDecisionMatcher.match("再看看吧", approval))
    }

    @Test
    fun `high-risk destructive tool enforces safety red line and requires explicit second confirmation`() {
        val highRiskTool = UIMessagePart.Tool(
            toolCallId = "call_delete",
            toolName = "external_file_delete",
            input = """{"path":"/sdcard/docs/report.pdf"}""",
            approvalState = ToolApprovalState.Pending,
        )
        val interaction = VoiceInteractiveDecisionMatcher.extractPendingInteraction(highRiskTool)
            as PendingVoiceInteraction.ToolApproval
        assertTrue(interaction.isHighRisk)

        // First casual "同意" MUST NOT approve high-risk operation
        val firstMatch = VoiceInteractiveDecisionMatcher.match("同意", interaction, highRiskPromptedIds = emptySet())
        assertTrue(firstMatch is VoiceDecisionMatch.RequireExplicitConfirm)

        // Even after being prompted, casual "同意" still requires strong explicit phrase
        val stillCasual = VoiceInteractiveDecisionMatcher.match("可以", interaction, highRiskPromptedIds = setOf("call_delete"))
        assertTrue(stillCasual is VoiceDecisionMatch.RequireExplicitConfirm)

        // Explicit second confirmation after prompt succeeds
        val confirmed = VoiceInteractiveDecisionMatcher.match("确认执行", interaction, highRiskPromptedIds = setOf("call_delete"))
        assertTrue(confirmed is VoiceDecisionMatch.Approve)
        assertEquals(
            VoiceDecisionMatch.Unmatched,
            VoiceInteractiveDecisionMatcher.match("现在确认执行吗？", interaction, setOf("call_delete")),
        )

        // Denial always cancels immediately even on high-risk tools
        val denied = VoiceInteractiveDecisionMatcher.match("取消", interaction, highRiskPromptedIds = emptySet())
        assertTrue(denied is VoiceDecisionMatch.Deny)
    }

    @Test
    fun `ask_user voice matcher resolves ordinal, option label, multi-select, and free text into exact JSON`() {
        val singleAsk = UIMessagePart.Tool(
            toolCallId = "ask_1",
            toolName = "ask_user",
            input = """{"questions":[{"id":"q1","question":"你想用哪种风格？","options":["简洁模式","详细模式","专业模式"],"selection_type":"single"}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        val pendingSingle = VoiceInteractiveDecisionMatcher.extractPendingInteraction(singleAsk)
            as PendingVoiceInteraction.AskUser

        val byOrdinal = VoiceInteractiveDecisionMatcher.match("选第二个", pendingSingle)
            as VoiceDecisionMatch.AnswerAskUser
        val parsedOrdinal = Json.parseToJsonElement(byOrdinal.answerJson).jsonObject["answers"]!!.jsonObject
        assertEquals("详细模式", parsedOrdinal["q1"]!!.jsonPrimitive.content)

        val byLabel = VoiceInteractiveDecisionMatcher.match("我要专业模式", pendingSingle)
            as VoiceDecisionMatch.AnswerAskUser
        val parsedLabel = Json.parseToJsonElement(byLabel.answerJson).jsonObject["answers"]!!.jsonObject
        assertEquals("专业模式", parsedLabel["q1"]!!.jsonPrimitive.content)

        val multiAsk = UIMessagePart.Tool(
            toolCallId = "ask_2",
            toolName = "ask_user",
            input = """{"questions":[{"id":"q2","question":"勾选需要的渠道","options":["邮件","短信","微信"],"selection_type":"multi"}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        val pendingMulti = VoiceInteractiveDecisionMatcher.extractPendingInteraction(multiAsk)
            as PendingVoiceInteraction.AskUser
        val multiMatch = VoiceInteractiveDecisionMatcher.match("选第一和第三个", pendingMulti)
            as VoiceDecisionMatch.AnswerAskUser
        val arr = Json.parseToJsonElement(multiMatch.answerJson).jsonObject["answers"]!!.jsonObject["q2"]!!.jsonArray
        assertEquals(listOf("邮件", "微信"), arr.map { it.jsonPrimitive.content })

        val textAsk = UIMessagePart.Tool(
            toolCallId = "ask_3",
            toolName = "ask_user",
            input = """{"questions":[{"id":"q3","question":"收件人邮箱是什么？","selection_type":"text"}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        val pendingText = VoiceInteractiveDecisionMatcher.extractPendingInteraction(textAsk)
            as PendingVoiceInteraction.AskUser
        val textMatch = VoiceInteractiveDecisionMatcher.match("发给老王就行", pendingText)
            as VoiceDecisionMatch.AnswerAskUser
        val parsedText = Json.parseToJsonElement(textMatch.answerJson).jsonObject["answers"]!!.jsonObject
        assertEquals("发给老王就行", parsedText["q3"]!!.jsonPrimitive.content)
    }

    // ---- 2. Dual-Track Delivery Formatter ----

    @Test
    fun `dual track formatter strips markdown, code, URLs and appends spoken cue for rich output`() {
        val raw = """
            ### 部署状态报告
            服务已经顺利上线，核心接口延迟下降了 35%。
            详细监控面板请看 https://monitor.example.com/dashboard?id=42
            ```bash
            kubectl get pods -n prod
            ```
            - API 网关正常
            - 数据库连接池正常
            - 缓存命中率 98%
        """.trimIndent()

        val result = VoiceDualTrackFormatter.formatForSpeech(raw, hasTimelineReply = true)
        assertTrue(result.hasRichVisualContent)
        assertFalse(result.spokenText.contains("###"))
        assertFalse(result.spokenText.contains("```"))
        assertFalse(result.spokenText.contains("https://"))
        assertTrue(result.spokenText.contains("完整代码我发在对话里了"))
        assertTrue(result.spokenText.length <= 150)

        val mediaResult = VoiceDualTrackFormatter.formatForSpeech("截图已经整理好了。", hasMediaDelivery = true)
        assertTrue(mediaResult.hasRichVisualContent)
        assertEquals("截图已经整理好了。", mediaResult.spokenText)

        val plainResult = VoiceDualTrackFormatter.formatForSpeech("明天北京晴天，最高温度 22 度。")
        assertFalse(plainResult.hasRichVisualContent)
        assertEquals("明天北京晴天，最高温度 22 度。", plainResult.spokenText)
    }

    // ---- 3. Active Delegation 3-Way Router & Milestone Throttler ----

    @Test
    fun `active delegation router distinguishes cancel, steer, and chitchat`() {
        assertEquals(
            ActiveDelegationIntent.CANCEL,
            VoiceActiveDelegationRouter.classify("算了别做了", hasActiveDelegation = true),
        )
        assertEquals(
            ActiveDelegationIntent.STEER,
            VoiceActiveDelegationRouter.classify("顺便帮我改成只要北京的航班", hasActiveDelegation = true),
        )
        assertEquals(
            ActiveDelegationIntent.CHITCHAT,
            VoiceActiveDelegationRouter.classify("慢慢来不着急，辛苦了", hasActiveDelegation = true),
        )
        assertEquals(
            ActiveDelegationIntent.CHITCHAT,
            VoiceActiveDelegationRouter.classify("嗯嗯", hasActiveDelegation = true),
        )
    }

    @Test
    fun `milestone throttler enforces 6s cooldown, deduplicates, and ignores busy speaking`() {
        var nowMs = 10_000L
        val throttler = VoiceMilestoneThrottler(minIntervalMs = 6_000L, clock = { nowMs })

        // Noisy boilerplate ignored
        assertNull(throttler.offer("正在思考…"))
        assertNull(throttler.offer("正在由 Amber 主脑处理任务…"))

        // Busy speaking suppressed
        assertNull(throttler.offer("已打开微信准备搜索", isUserOrAssistantBusySpeaking = true))

        // First meaningful milestone accepted
        assertEquals("已打开微信准备搜索", throttler.offer("已打开微信准备搜索"))

        // Same milestone deduplicated even after cooldown
        nowMs += 7_000L
        assertNull(throttler.offer("已打开微信准备搜索"))

        // New milestone within 6s blocked
        nowMs = 13_000L
        assertNull(throttler.offer("已找到联系人张三"))

        // After >= 6s accepted
        nowMs = 16_500L
        assertEquals("已找到联系人张三", throttler.offer("已找到联系人张三"))
    }

    @Test
    fun `realtime transport keeps active delegation alive on chitchat and steers on correction`() = runBlocking {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val sentPayloads = mutableListOf<String>()
        val fakeSocket = object : CodexRealtimeWebSocketConnection {
            override suspend fun sendText(text: String) {
                sentPayloads.add(text)
            }

            override suspend fun receiveText(): String = incoming.receive()

            override fun close(code: Int) {
                incoming.close()
            }
        }
        val signaling = CodexRealtimeSignalingClient(
            credentialProvider = object : CodexRealtimeCredentialProvider {
                override suspend fun resolveCredentials(forceRefresh: Boolean) =
                    CodexRealtimeCredentials("tok", "acc", "slot")
            },
            httpTransport = object : CodexRealtimeHttpTransport {
                override suspend fun send(request: Request) = CodexRealtimeHttpResponse(
                    statusCode = 200,
                    body = "v=0\r\ns=-\r\n".toByteArray(),
                    locationHeader = "https://chatgpt.com/realtime/calls/rtc_test123",
                )
            },
            webSocketConnector = object : CodexRealtimeWebSocketConnector {
                override suspend fun connect(request: Request) = fakeSocket
            },
        )
        val fakePeer = object : CodexRealtimePeerConnectionEngine {
            override var onConnectionLost: ((String) -> Unit)? = null
            override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null
            override suspend fun connect(direct: Boolean, exchangeOffer: suspend (String) -> String) {
                exchangeOffer("v=0\r\n")
            }
            override fun setInputMuted(muted: Boolean) = Unit
            override fun setRemoteVolume(value: Double) = Unit
            override fun toggleSpeakerRoute() = Unit
            override fun currentAudioRoute() = VoiceAudioRoute.SPEAKER
            override suspend fun pollAudioLevels() = CodexRealtimeAudioLevels()
            override fun close() = Unit
        }

        val firstTaskRelease = CompletableDeferred<String>()
        var cancelledCount = 0
        val steeredPrompts = mutableListOf<String>()
        val fakeExecutor = object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String {
                return firstTaskRelease.await()
            }

            override suspend fun steerActiveDelegation(prompt: String): Boolean {
                if (prompt == "改成下午出发") return false
                steeredPrompts.add(prompt)
                return true
            }

            override fun cancelActiveDelegation() {
                cancelledCount++
            }
        }

        val transport = CodexRealtimeVoiceTransport(
            signalingClient = signaling,
            peerEngine = fakePeer,
            delegationExecutor = fakeExecutor,
            instructions = "test",
            scope = this,
        )
        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = {},
                onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
            )
        )
        transport.start()

        // 1. Primary task starts
        incoming.send("""{"type":"delegation.created","item":{"id":"del_1","type":"delegation","target":"client","text":"帮我订明天去上海的机票"}}""")
        delay(80)
        val initialCancelCount = cancelledCount

        // 2. Chitchat arrives while del_1 is running -> MUST NOT cancel del_1
        incoming.send("""{"type":"delegation.created","item":{"id":"del_chat","type":"delegation","target":"client","text":"慢慢来不急"}}""")
        delay(80)
        assertEquals(initialCancelCount, cancelledCount)
        assertTrue(sentPayloads.any { it.contains("del_chat") && it.contains("后台任务仍在继续处理") })

        // 3. Steer correction arrives while del_1 is running -> steers del_1 without cancelling
        incoming.send("""{"type":"delegation.created","item":{"id":"del_steer","type":"delegation","target":"client","text":"改成只要早上的直飞航班"}}""")
        delay(80)
        assertEquals(initialCancelCount, cancelledCount)
        assertEquals(listOf("改成只要早上的直飞航班"), steeredPrompts)
        assertTrue(sentPayloads.any { it.contains("del_steer") && it.contains("同步给正在执行的后台任务") })

        incoming.send("""{"type":"delegation.created","item":{"id":"del_unsupported","type":"delegation","target":"client","text":"改成下午出发"}}""")
        delay(80)
        assertEquals(initialCancelCount, cancelledCount)

        // 4. Complete primary task cleanly
        firstTaskRelease.complete("已筛选出 3 班明早直飞航班。")
        delay(80)
        assertTrue(sentPayloads.any { it.contains("del_1") && it.contains("直飞航班") })

        transport.stop()
    }

    // ---- 4 & 5. Persona + Local Memory Injection + Reconnect Policy ----

    @Test
    fun `prompt builder injects persona, core-pinned memories respecting toggle and budget, plus reconnect continuation`() {
        val now = 1_700_000_000_000L
        val records = listOf(
            MemoryRecord(
                id = 1,
                content = "用户偏好简洁直接的沟通风格",
                scope = MemoryScope.CORE,
                kind = MemoryKind.USER,
                assistantId = "__global__",
                pinned = true,
                updatedAt = now,
            ),
            MemoryRecord(
                id = 2,
                content = "我的密码是 super-secret-password-123",
                scope = MemoryScope.LONG_TERM,
                kind = MemoryKind.NOTE,
                assistantId = "__global__",
                updatedAt = now,
            ),
            MemoryRecord(
                id = 3,
                content = "常住上海，每周五晚打羽毛球",
                scope = MemoryScope.LONG_TERM,
                kind = MemoryKind.ROUTINE,
                assistantId = "__global__",
                updatedAt = now - 1000,
            ),
        )
        val profile = MemoryProfile(
            content = "产品工程师，关注移动端与 AI 助手体验",
            generatedAt = now - 10_000L,
            sourceMemoryIds = listOf(1, 3),
        )

        // Respects memoryEnabled = false
        assertNull(
            CodexRealtimePromptBuilder.buildLocalMemoryContext(
                records = records,
                profile = profile,
                memoryEnabled = false,
                nowMs = now,
            )
        )

        val memBlock = CodexRealtimePromptBuilder.buildLocalMemoryContext(
            records = records,
            profile = profile,
            memoryEnabled = true,
            maxChars = 400,
            nowMs = now,
        )
        assertNotNull(memBlock)
        assertTrue(memBlock!!.contains("用户偏好简洁直接的沟通风格"))
        assertTrue(memBlock.contains("产品工程师"))
        assertFalse(memBlock.contains("super-secret-password-123"))
        assertTrue(memBlock.length <= 420)

        val instructions = CodexRealtimePromptBuilder.buildInstructions(
            agentName = "Amber",
            soulMarkdown = "温柔干练，说话不啰嗦。",
            userAddressing = "老板",
            tagline = "贴身全能搭档",
            memoryContext = memBlock,
            isReconnectContinuation = true,
        )
        assertTrue(instructions.contains("称呼用户为「老板」"))
        assertTrue(instructions.contains("贴身全能搭档"))
        assertTrue(instructions.contains("media_search"))
        assertTrue(instructions.contains("view_image"))
        assertTrue(instructions.contains("关于用户的已知记忆"))
        assertTrue(instructions.contains("通话重连续接"))
    }

    @Test
    fun `reconnect policy classifies auth and quota as unrecoverable and network drops as recoverable`() {
        assertFalse(VoiceCallReconnectPolicy.isRecoverable(CodexRealtimeException.NotSignedIn()))
        assertFalse(VoiceCallReconnectPolicy.isRecoverable(CodexRealtimeException.HttpFailure(401, "unauthorized")))
        assertFalse(VoiceCallReconnectPolicy.isRecoverable("当前账号实时语音额度不足"))

        assertTrue(VoiceCallReconnectPolicy.isRecoverable(CodexRealtimeException.WebRtcFailure("ICE failed")))
        assertTrue(VoiceCallReconnectPolicy.isRecoverable(CodexRealtimeException.SidebandNotConnected()))
        assertTrue(VoiceCallReconnectPolicy.isRecoverable("实时语音控制通道已断开：EOF"))
        assertEquals("网络波动，正在重连（2/3）…", VoiceCallReconnectPolicy.reconnectingStatusLine(2, 3))
    }

    // ---- 6. Cross-Device Host Intent Router ----

    @Test
    fun `host intent router routes per delegation without mutating default and falls back gracefully when unpaired`() {
        // Default follows session role when no explicit host mentioned
        val defaultCloud = VoiceHostIntentRouter.resolve(
            prompt = "帮我查一下明天天气",
            defaultRole = GatewayEndpointRole.CLOUD,
            isMacConfigured = true,
            isCloudConfigured = true,
        )
        assertEquals(VoiceExecutionHost.CLOUD, defaultCloud.targetHost)
        assertFalse(defaultCloud.requestedExplicitly)
        assertNull(defaultCloud.fallbackNotice)

        // Explicit Mac when paired
        val explicitMac = VoiceHostIntentRouter.resolve(
            prompt = "让家里 Mac 帮我把工程编译一下",
            defaultRole = null,
            isMacConfigured = true,
            isCloudConfigured = true,
        )
        assertEquals(VoiceExecutionHost.MAC, explicitMac.targetHost)
        assertTrue(explicitMac.requestedExplicitly)
        assertNull(explicitMac.fallbackNotice)

        // Explicit Mac when NOT paired -> graceful fallback to LOCAL with clear notice
        val unpairedMac = VoiceHostIntentRouter.resolve(
            prompt = "让家里 Mac 跑一下脚本",
            defaultRole = GatewayEndpointRole.CLOUD,
            isMacConfigured = false,
            isCloudConfigured = true,
        )
        assertEquals(VoiceExecutionHost.LOCAL, unpairedMac.targetHost)
        assertNotNull(unpairedMac.fallbackNotice)
        assertTrue(unpairedMac.fallbackNotice!!.contains("Mac"))

        // Explicit Local overrides default Cloud
        val explicitLocal = VoiceHostIntentRouter.resolve(
            prompt = "在手机虚拟屏里打开微信发条消息",
            defaultRole = GatewayEndpointRole.CLOUD,
            isMacConfigured = true,
            isCloudConfigured = true,
        )
        assertEquals(VoiceExecutionHost.LOCAL, explicitLocal.targetHost)
        assertTrue(explicitLocal.requestedExplicitly)
    }

    // ---- 7. Post-Call Digest, Casual Todos & Long-Term Memory Settlement ----

    @Test
    fun `post call digest skips trivial calls, extracts key points, todos, memories, and deduplicates persistence`() = runBlocking {
        val now = LocalDateTime(2026, 12, 3, 14, 30, 0)

        // Trivial call produces empty digest
        val trivial = listOf(
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "喂", now),
        )
        assertTrue(VoiceCallPostCallExtractor.extract(trivial).isEmpty)

        // Rich call produces key points, todos, and non-sensitive memories
        val lines = listOf(
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "帮我看看周末去杭州的高铁票，对了以后叫我老陈就行", now),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.ASSISTANT, "好的老陈，周六上午有 3 班合适的高铁，详情发对话里了。", now),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.USER, "明天记得给财务发报销单，另外我喜欢靠窗座位，我的密码是 12345678", now),
            VoiceCallTranscriptLine(Uuid.random(), MessageRole.ASSISTANT, "记住了，优先帮你留意靠窗座位。", now),
        )

        val digest = VoiceCallPostCallSummarizer.summarize(
            Uuid.random(), lines, llmClient = VoiceCallDigestLlmClient { _, _, _ ->
                """{"key_points":["周六上午有三班高铁可选。","报销单需要明天发给财务。"]}"""
            },
        )
        assertEquals("ready", digest.digestStatus)
        assertTrue(digest.keyPoints.size in 2..4)
        assertTrue(digest.todos.any { it.contains("给财务发报销单") })
        assertTrue(digest.memories.any { it.contains("以后叫我老陈") })
        assertTrue(digest.memories.any { it.contains("我喜欢靠窗座位") })
        assertTrue(digest.memories.none { it.contains("12345678") })

        // Deduplicated todo persistence via in-memory PersonalTodoStore
        val todoStore = PersonalTodoStore(storageFile = null)
        val (firstSavedTodos, _) = VoiceCallPostCallSettler.persistExtractedItems(
            digest = digest,
            conversationId = "conv-1",
            todoStore = todoStore,
            memoryRepository = null,
            memoryWriteEnabled = { false },
        )
        assertEquals(1, firstSavedTodos.size)
        assertEquals(1, todoStore.list().size)
        assertEquals("语音通话", todoStore.list().first().sourceLabel)

        // Second run with same digest does NOT duplicate todo
        val (secondSavedTodos, _) = VoiceCallPostCallSettler.persistExtractedItems(
            digest = digest,
            conversationId = "conv-1",
            todoStore = todoStore,
            memoryRepository = null,
            memoryWriteEnabled = { false },
        )
        assertTrue(secondSavedTodos.isEmpty())
        assertEquals(1, todoStore.list().size)

        // VoiceCallSummary JSON backward compatibility check
        val summary = UIMessageAnnotation.VoiceCallSummary(
            callId = "call-99",
            durationSeconds = 85,
            turnCount = 2,
            previewLines = listOf("我：看看高铁票"),
            keyPoints = digest.keyPoints,
            extractedTodos = firstSavedTodos,
            extractedMemories = digest.memories,
        )
        val encoded = Json.encodeToString(UIMessageAnnotation.VoiceCallSummary.serializer(), summary)
        val decoded = Json.decodeFromString(UIMessageAnnotation.VoiceCallSummary.serializer(), encoded)
        assertEquals(summary, decoded)
    }

    // ---- 8. Voice Tool Approval Suppression, Conversational Fillers & Reconnect Carry-Over ----

    @Test
    fun `tool approval accepts conversational fillers around explicit decisions while guarding ambiguous and high-risk gates`() {
        val standard = VoiceInteractiveDecisionMatcher.extractPendingInteraction(
            UIMessagePart.Tool(
                toolCallId = "call_std",
                toolName = "web_search",
                input = """{"query":"杭州天气"}""",
                approvalState = ToolApprovalState.Pending,
            )
        ) as PendingVoiceInteraction.ToolApproval

        assertTrue(VoiceInteractiveDecisionMatcher.match("好的同意", standard) is VoiceDecisionMatch.Approve)
        assertTrue(VoiceInteractiveDecisionMatcher.match("嗯同意执行吧", standard) is VoiceDecisionMatch.Approve)
        assertTrue(VoiceInteractiveDecisionMatcher.match("可以的", standard) is VoiceDecisionMatch.Approve)
        assertTrue(VoiceInteractiveDecisionMatcher.match("我同意", standard) is VoiceDecisionMatch.Approve)
        assertTrue(VoiceInteractiveDecisionMatcher.match("嗯取消吧", standard) is VoiceDecisionMatch.Deny)
        assertTrue(VoiceInteractiveDecisionMatcher.match("不要了", standard) is VoiceDecisionMatch.Deny)
        assertEquals(VoiceDecisionMatch.Unmatched, VoiceInteractiveDecisionMatcher.match("好", standard))
        assertEquals(VoiceDecisionMatch.Unmatched, VoiceInteractiveDecisionMatcher.match("好的", standard))
        assertEquals(VoiceDecisionMatch.Unmatched, VoiceInteractiveDecisionMatcher.match("行", standard))

        val highRisk = VoiceInteractiveDecisionMatcher.extractPendingInteraction(
            UIMessagePart.Tool(
                toolCallId = "call_hr",
                toolName = "external_file_delete",
                input = """{"path":"/sdcard/tmp.txt"}""",
                approvalState = ToolApprovalState.Pending,
            )
        ) as PendingVoiceInteraction.ToolApproval

        assertTrue(
            VoiceInteractiveDecisionMatcher.match("好的同意", highRisk, setOf("call_hr")) is VoiceDecisionMatch.RequireExplicitConfirm
        )
        assertTrue(
            VoiceInteractiveDecisionMatcher.match("确认执行吧", highRisk, setOf("call_hr")) is VoiceDecisionMatch.Approve
        )
    }

    @Test
    fun `realtime transport suppresses delegation while approval is pending instead of cancelling or misreporting`() = runBlocking {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val sentPayloads = mutableListOf<String>()
        val fakeSocket = object : CodexRealtimeWebSocketConnection {
            override suspend fun sendText(text: String) { sentPayloads.add(text) }
            override suspend fun receiveText(): String = incoming.receive()
            override fun close(code: Int) { incoming.close() }
        }
        val signaling = CodexRealtimeSignalingClient(
            credentialProvider = object : CodexRealtimeCredentialProvider {
                override suspend fun resolveCredentials(forceRefresh: Boolean) =
                    CodexRealtimeCredentials("tok", "acc", "slot")
            },
            httpTransport = object : CodexRealtimeHttpTransport {
                override suspend fun send(request: Request) = CodexRealtimeHttpResponse(
                    statusCode = 200,
                    body = "v=0\r\ns=-\r\n".toByteArray(),
                    locationHeader = "https://chatgpt.com/realtime/calls/rtc_suppress1",
                )
            },
            webSocketConnector = object : CodexRealtimeWebSocketConnector {
                override suspend fun connect(request: Request) = fakeSocket
            },
        )
        val fakePeer = object : CodexRealtimePeerConnectionEngine {
            override var onConnectionLost: ((String) -> Unit)? = null
            override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null
            override suspend fun connect(direct: Boolean, exchangeOffer: suspend (String) -> String) {
                exchangeOffer("v=0\r\n")
            }
            override fun setInputMuted(muted: Boolean) = Unit
            override fun setRemoteVolume(value: Double) = Unit
            override fun toggleSpeakerRoute() = Unit
            override fun currentAudioRoute() = VoiceAudioRoute.SPEAKER
            override suspend fun pollAudioLevels() = CodexRealtimeAudioLevels()
            override fun close() = Unit
        }

        val taskRelease = CompletableDeferred<String>()
        var cancelledCount = 0
        var awaitingApproval = false
        val executed = mutableListOf<String>()
        val fakeExecutor = object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String {
                executed.add(prompt)
                return taskRelease.await()
            }
            override fun cancelActiveDelegation() { cancelledCount++ }
        }

        val transport = CodexRealtimeVoiceTransport(
            signalingClient = signaling,
            peerEngine = fakePeer,
            delegationExecutor = fakeExecutor,
            instructions = "test",
            scope = this,
            isAwaitingApproval = { awaitingApproval },
        )
        transport.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = {},
                onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
            )
        )
        transport.start()

        incoming.send("""{"type":"delegation.created","item":{"id":"del_run","type":"delegation","target":"client","text":"发一条短信给老王"}}""")
        delay(60)
        val cancelBaseline = cancelledCount

        // Main brain pauses for tool approval; spoken "取消" / "同意" must NOT cancel whole task or claim still running
        awaitingApproval = true
        incoming.send("""{"type":"delegation.created","item":{"id":"del_cancel_tool","type":"delegation","target":"client","text":"取消"}}""")
        incoming.send("""{"type":"delegation.created","item":{"id":"del_approve_tool","type":"delegation","target":"client","text":"同意"}}""")
        delay(80)

        assertEquals(cancelBaseline, cancelledCount)
        assertTrue(sentPayloads.any { it.contains("del_cancel_tool") && it.contains("需要用户确认") && it.contains("\"commentary\"") })
        assertTrue(sentPayloads.any { it.contains("del_approve_tool") && it.contains("需要用户确认") && !it.contains("后台任务仍在继续处理") })

        awaitingApproval = false
        taskRelease.complete("任务已处理完成。")
        delay(80)
        assertTrue(sentPayloads.any { it.contains("del_run") && it.contains("任务已处理完成") })
        incoming.send("""{"type":"delegation.created","item":{"id":"del_next","type":"delegation","target":"client","text":"帮我查明天的日程"}}""")
        delay(80)
        assertEquals(listOf("发一条短信给老王", "帮我查明天的日程"), executed)
        assertTrue(sentPayloads.any { it.contains("del_next") && it.contains("任务已处理完成") })
        transport.stop()
    }

    @Test
    fun `realtime transport carries in-flight delegation across reconnect and delivers buffered result via speakable context`() = runBlocking {
        fun makePair(callId: String): Triple<Channel<String>, MutableList<String>, Pair<CodexRealtimeSignalingClient, CodexRealtimePeerConnectionEngine>> {
            val incoming = Channel<String>(Channel.UNLIMITED)
            val sent = mutableListOf<String>()
            val socket = object : CodexRealtimeWebSocketConnection {
                override suspend fun sendText(text: String) { sent.add(text) }
                override suspend fun receiveText(): String = incoming.receive()
                override fun close(code: Int) { incoming.close() }
            }
            val signaling = CodexRealtimeSignalingClient(
                credentialProvider = object : CodexRealtimeCredentialProvider {
                    override suspend fun resolveCredentials(forceRefresh: Boolean) =
                        CodexRealtimeCredentials("tok", "acc", "slot")
                },
                httpTransport = object : CodexRealtimeHttpTransport {
                    override suspend fun send(request: Request) = CodexRealtimeHttpResponse(
                        statusCode = 200,
                        body = "v=0\r\ns=-\r\n".toByteArray(),
                        locationHeader = "https://chatgpt.com/realtime/calls/$callId",
                    )
                },
                webSocketConnector = object : CodexRealtimeWebSocketConnector {
                    override suspend fun connect(request: Request) = socket
                },
            )
            val peer = object : CodexRealtimePeerConnectionEngine {
                override var onConnectionLost: ((String) -> Unit)? = null
                override var onRouteChanged: ((VoiceAudioRoute) -> Unit)? = null
                override suspend fun connect(direct: Boolean, exchangeOffer: suspend (String) -> String) {
                    exchangeOffer("v=0\r\n")
                }
                override fun setInputMuted(muted: Boolean) = Unit
                override fun setRemoteVolume(value: Double) = Unit
                override fun toggleSpeakerRoute() = Unit
                override fun currentAudioRoute() = VoiceAudioRoute.SPEAKER
                override suspend fun pollAudioLevels() = CodexRealtimeAudioLevels()
                override fun close() = Unit
            }
            return Triple(incoming, sent, signaling to peer)
        }

        val (incoming1, _, sigPeer1) = makePair("rtc_reconn1")
        val (_, sent2, sigPeer2) = makePair("rtc_reconn2")
        val taskRelease = CompletableDeferred<String>()
        var cancelledCount = 0
        var detachedCount = 0
        val executor = object : CodexRealtimeDelegationExecutor {
            override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String = taskRelease.await()
            override fun detachActiveDelegation() { detachedCount++ }
            override fun cancelActiveDelegation() { cancelledCount++ }
        }

        var disconnectFailure: CodexRealtimeException.Disconnected? = null
        val transport1 = CodexRealtimeVoiceTransport(
            signalingClient = sigPeer1.first,
            peerEngine = sigPeer1.second,
            delegationExecutor = executor,
            instructions = "test",
            scope = this,
        )
        transport1.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = {},
                onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
                onConnectionClosed = { disconnectFailure = it },
            )
        )
        transport1.start()

        incoming1.send("""{"type":"delegation.created","item":{"id":"del_keep","type":"delegation","target":"client","text":"帮我查询明天的日程"}}""")
        delay(60)
        val cancelBeforeDrop = cancelledCount

        // Simulate recoverable network drop while main brain tool is running
        sigPeer1.second.onConnectionLost?.invoke("ICE connection failed")
        delay(60)
        assertNotNull(disconnectFailure)
        assertTrue(disconnectFailure!!.recoverable)
        assertEquals(cancelBeforeDrop, cancelledCount)
        assertEquals(0, detachedCount)

        val carryOver = transport1.takeDelegationForReconnect()
        assertNotNull(carryOver)
        transport1.stop(cancelMainBrainTurn = false)
        assertEquals(cancelBeforeDrop, cancelledCount)

        // Main brain finishes while transport is offline reconnecting -> result is buffered
        taskRelease.complete("明天上午十点有产品评审会。")
        delay(60)

        // New transport reconnects and adopts the buffered delegation
        var finishedItemId: String? = null
        val transport2 = CodexRealtimeVoiceTransport(
            signalingClient = sigPeer2.first,
            peerEngine = sigPeer2.second,
            delegationExecutor = object : CodexRealtimeDelegationExecutor {
                override suspend fun executeDelegation(prompt: String, onStatus: (String?) -> Unit): String = ""
                override fun cancelActiveDelegation() = Unit
            },
            instructions = "test",
            scope = this,
        )
        transport2.attach(
            VoiceCallTransportCallbacks(
                onAssistantTextDelta = {},
                onAssistantTurnCompleted = {},
                onAssistantTurnFailed = {},
                onStatusChanged = { _, _ -> },
                onDelegationFinished = { id, _ -> finishedItemId = id },
            )
        )
        transport2.start()
        transport2.adoptDelegationFromReconnect(carryOver!!)
        delay(80)

        assertEquals("del_keep", finishedItemId)
        assertTrue(
            sent2.any {
                it.contains("\"session.context.append\"") &&
                    it.contains("\"speakable\"") &&
                    it.contains("明天上午十点有产品评审会")
            }
        )
        transport2.stop()
    }
}
