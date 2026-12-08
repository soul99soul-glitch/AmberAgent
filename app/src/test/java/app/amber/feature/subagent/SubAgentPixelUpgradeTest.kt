package app.amber.feature.subagent

import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.HttpException
import app.amber.core.ai.GenerationChunk
import app.amber.core.ai.GenerationRunSession
import app.amber.core.ai.ProviderFailureClassifier
import app.amber.core.ai.RunKernel
import app.amber.core.ai.toGenerationSettings
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.Settings
import app.amber.feature.proactive.ProactivePixelHelperStore
import app.amber.feature.ui.components.ai.SubAgentDockStatus
import app.amber.feature.ui.components.ai.SubAgentHumanStatus
import app.amber.feature.ui.components.ai.SubAgentReturnBatchFormatter
import app.amber.feature.ui.components.message.MessagePartBlock
import app.amber.feature.ui.components.message.ThinkingStep
import app.amber.feature.ui.components.message.collapseReturnedSubAgentBlocks
import app.amber.feature.ui.components.message.extractFinalSubAgentText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid

class SubAgentPixelUpgradeTest {

    @Test
    fun recoversFullwidthAndAsciiDsmlFromHistoricalReceipts() {
        for (pipe in listOf("|", "｜")) {
            val raw = rawReport(pipe, """["覆盖路径一","覆盖路径二"]""")
            val receipt = UIMessagePart.Tool(
                toolCallId = "old-receipt",
                toolName = "subagent_wait",
                input = "{}",
                output = listOf(UIMessagePart.Text(buildJsonObject {
                    put("result", buildJsonObject { put("summary", raw) }.toString())
                }.toString())),
            )
            assertEquals("检查完成。\n\n- 覆盖路径一\n- 覆盖路径二", extractFinalSubAgentText(listOf(receipt)))
        }
        val truncated = rawReport("｜", """["启动正常","配置有效","未完成""")
            .substringBefore("</｜DSML｜parameter></｜DSML｜invoke>")
        assertEquals("检查完成。\n\n- 启动正常\n- 配置有效", cleanSubAgentReportText(truncated))
        assertEquals("保留正文", cleanSubAgentReportText(
            """保留正文<|DSML|calls><|DSML|invoke name="other"><|DSML|parameter name="input">内部参数""",
        ))
        assertEquals("已完成", cleanSubAgentReportText("已完成<|DSM"))
    }

    @Test
    fun keepsRecoveredDsmlReportWithoutRepeatingTheProviderTurn() = runBlocking {
        val model = Model(id = Uuid.random(), modelId = "test-model", displayName = "Test model", type = ModelType.CHAT)
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(id = Uuid.random(), name = "Fixture", apiKey = "unused", models = listOf(model))),
            chatModelId = model.id,
        )
        val raw = rawReport("|", """["启动正常","配置有效"]""")
        var attempts = 0
        val kernel = object : RunKernel {
            override fun run(session: GenerationRunSession): Flow<GenerationChunk> = flow {
                attempts++
                emit(GenerationChunk.Messages(session.messages + UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(raw)),
                )))
            }
        }
        val liveText = MutableStateFlow("")
        val result = GenerationSubAgentRunner(kernel).run(
            settings = settings,
            definition = SubAgentDefinitions.find("explorer")!!,
            task = SubAgentTaskSpec(
                objective = "Check status",
                outputFormat = "Report",
                toolsAndSources = "None",
                boundaries = "Read only",
            ),
            tools = emptyList(),
            liveText = liveText,
            liveParts = MutableStateFlow(emptyList()),
        )
        assertEquals(1, attempts)
        assertEquals(SubAgentRunStatus.COMPLETED, result.status)
        assertEquals("检查完成。", result.summary)
        assertEquals(listOf("启动正常", "配置有效"), result.findings)
        assertEquals("检查完成。\n\n- 启动正常\n- 配置有效", liveText.value)
    }

    private fun rawReport(pipe: String, findings: String): String {
        val calls = pipe + "DSML" + pipe + "calls"
        val invoke = pipe + "DSML" + pipe + "invoke"
        val parameter = pipe + "DSML" + pipe + "parameter"
        return """<$calls><$invoke name="subagent_report">""" +
            """<$parameter name="summary" string="true">检查完成。</$parameter>""" +
            """<$parameter name="findings" string="false">$findings</$parameter></$invoke></$calls>"""
    }

    // ── 1. HTTP 422 safety copy & status-code-first classification ────────

    @Test
    fun classifies422SafetyCopyWithoutMisclassifyingOtherHttpStatuses() {
        val safety422 = IllegalStateException(
            """HTTP 422 {"error":{"code":"new_sensitive","message":"output blocked (1027)"}}"""
        )
        assertTrue(ProviderFailureClassifier.isContentSafetyRejection(safety422))
        assertEquals(
            ProviderFailureClassifier.FRIENDLY_CONTENT_SAFETY_MESSAGE,
            ProviderFailureClassifier.userFacingErrorMessage(safety422),
        )
        assertEquals(
            ProviderFailureClassifier.PoolFallbackReason.CONTENT_MODERATION_422,
            ProviderFailureClassifier.fallbackReason(safety422),
        )

        // Status-code-first: 401/403/429/500 must NEVER be misclassified as content safety
        val auth401 = IllegalStateException("HTTP 401 invalid api key; safety 1027")
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(auth401))
        assertNull(ProviderFailureClassifier.fallbackReason(auth401))

        val rate429 = IllegalStateException("HTTP 429 too many requests (safety)")
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(rate429))
        assertEquals(
            ProviderFailureClassifier.PoolFallbackReason.RATE_LIMITED_429,
            ProviderFailureClassifier.fallbackReason(rate429),
        )

        val server500 = IllegalStateException("HTTP 500 internal error new_sensitive")
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(server500))
        assertNull(ProviderFailureClassifier.fallbackReason(server500))

        val normal400 = IllegalStateException("Failed to get response: 400 Invalid model parameter")
        assertEquals(400, ProviderFailureClassifier.providerHttpStatus(normal400.message))
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(normal400))
        val provider422 = HttpException("new_sensitive", statusCode = 422, cause = IOException("response closed"))
        assertTrue(ProviderFailureClassifier.isContentSafetyRejection(provider422))
        assertTrue(ProviderFailureClassifier.collectErrorMessage(provider422).contains("new_sensitive"))
        val misleading403 = HttpException("proxy body says HTTP 422 new_sensitive", statusCode = 403)
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(misleading403))
        assertNull(ProviderFailureClassifier.fallbackReason(misleading403))

        // Transport/network IOException must not trigger safety copy or pool fallback
        val networkErr = IOException("Connection reset while reading an HTTP 422 new_sensitive response")
        assertFalse(ProviderFailureClassifier.isContentSafetyRejection(networkErr))
        assertNull(ProviderFailureClassifier.fallbackReason(networkErr))
    }

    // ── 2. DQ 24 sprites, random deduplication & naming priority ──────────

    @Test
    fun dqSpriteLibraryHas24ValidSpritesAndNamingStripsTrailingNumbers() {
        assertEquals(24, SubAgentPixelSpriteCatalog.spriteCount)
        assertEquals(24, SubAgentPixelSpriteCatalog.spriteNames.toSet().size)
        SubAgentPixelSpriteCatalog.arts.forEach { art ->
            assertEquals("Sprite ${art.name} must have 16 rows", 16, art.rows.size)
            art.rows.forEach { row ->
                assertEquals("Sprite ${art.name} row must be 16 chars", 16, row.length)
            }
        }

        // Priority 1: Explicit DQ nickname aligns 100% with sprite name
        val dqResolved = SubAgentPixelNaming.resolve(
            nickname = "魔王",
            roleName = "Explorer",
            rawIdentifier = "explorer_2",
            fallbackIdentity = "run-123",
        )
        assertEquals("魔王", dqResolved.displayName)
        assertEquals("魔王", SubAgentPixelSpriteCatalog.spriteName(dqResolved.avatarIdentity))
        assertEquals("explorer_2", dqResolved.debugIdentifier)

        // Priority 2: Meaningful Chinese role name preserved and trailing numbers stripped
        val cnResolved = SubAgentPixelNaming.resolve(
            nickname = null,
            roleName = "来源核查_2",
            rawIdentifier = "source_check_2",
            fallbackIdentity = "run-456",
        )
        assertEquals("来源核查", cnResolved.displayName)

        // Priority 3: English slug mapped to DQ sprite name, demoting raw slug to debugIdentifier
        val slugResolved = SubAgentPixelNaming.resolve(
            nickname = null,
            roleName = "explorer_2",
            rawIdentifier = "explorer_2",
            fallbackIdentity = "run-789",
        )
        assertTrue(slugResolved.displayName in SubAgentPixelSpriteCatalog.spriteNames)
        assertEquals(slugResolved.displayName, SubAgentPixelSpriteCatalog.spriteName(slugResolved.avatarIdentity))
        assertEquals("explorer_2", slugResolved.debugIdentifier)

        // Suffix cleaner
        assertEquals("explorer", SubAgentPixelSpriteCatalog.cleanFallbackDisplayName("explorer_2"))
        assertEquals("research", SubAgentPixelSpriteCatalog.cleanFallbackDisplayName("/root/research-3"))

        // Random picker avoids excluded siblings
        val excluded = SubAgentPixelSpriteCatalog.spriteNames.drop(1).toSet()
        assertEquals(
            SubAgentPixelSpriteCatalog.spriteNames.first(),
            SubAgentPixelSpriteCatalog.pickRandomNickname(excluding = excluded),
        )
    }

    // ── 3. Plain-language activity phrases & stacked return capsule ───────

    @Test
    fun humanStatusMapsToolsCleanlyAndReturnStackBatchesConsecutiveReturnedSubagents() {
        assertEquals("刚交卷", SubAgentHumanStatus.phrase(SubAgentDockStatus.COMPLETED))
        assertEquals("等你点个头", SubAgentHumanStatus.phrase(SubAgentDockStatus.APPROVAL_REQUIRED))
        assertEquals("正在查资料…", SubAgentHumanStatus.phrase(SubAgentDockStatus.RUNNING, latestToolOrStep = "search_web"))
        assertEquals("翻网页核对中…", SubAgentHumanStatus.phrase(SubAgentDockStatus.RUNNING, latestToolOrStep = "scrape_web"))
        assertEquals("翻旧记录中…", SubAgentHumanStatus.phrase(SubAgentDockStatus.RUNNING, latestToolOrStep = "session_read"))
        assertEquals("跑命令验证中…", SubAgentHumanStatus.phrase(SubAgentDockStatus.RUNNING, latestToolOrStep = "bash_exec"))

        // Return batch headline formatting
        assertEquals(
            "勇者、魔王 2 位帮手已归队 · 查看过程",
            SubAgentReturnBatchFormatter.headline(listOf("勇者", "魔王")),
        )
        assertEquals(
            "勇者、魔王等 4 位帮手已归队 · 查看过程",
            SubAgentReturnBatchFormatter.headline(listOf("勇者", "魔王", "史莱姆", "龙")),
        )

        // Consecutive >=2 completed SubAgentBlocks collapse into SubAgentReturnStackBlock; running stays standalone
        fun toolBlock(runId: String, status: String): MessagePartBlock.SubAgentBlock {
            val tool = UIMessagePart.Tool(
                toolCallId = "call-$runId",
                toolName = "subagent_start",
                input = """{"subagent_id":"explorer","task":{"objective":"check"}}""",
                output = listOf(UIMessagePart.Text("""{"run_id":"$runId","status":"$status","nickname":"勇者"}""")),
            )
            return MessagePartBlock.SubAgentBlock(ThinkingStep.SubAgentTaskStep(runId, listOf(tool)))
        }

        val blocks = listOf(
            toolBlock("r1", "completed"),
            toolBlock("r2", "completed"),
            toolBlock("r3", "running"),
        )
        val collapsed = blocks.collapseReturnedSubAgentBlocks()
        assertEquals(2, collapsed.size)
        val stack = collapsed[0] as MessagePartBlock.SubAgentReturnStackBlock
        assertEquals(listOf("r1", "r2"), stack.steps.map { it.runId })
        val running = collapsed[1] as MessagePartBlock.SubAgentBlock
        assertEquals("r3", running.step.runId)
    }

    // ── 4. Ephemeral vs durable policy & proactive pixel helper store ─────

    @Test
    fun ephemeralRetentionGuardsLongOpenPendingAndDescendantRunsAndProactiveStorePersistsAsync() = runBlocking {
        SubAgentEphemeralRetention.resetForTesting()
        try {
            val explorer = SubAgentDefinitions.find("explorer")!!
            assertEquals(
                SubAgentExecutionMode.EPHEMERAL,
                SubAgentValidator.parseExecutionMode(
                    buildJsonObject { put("execution_mode", "ephemeral") },
                    explorer,
                ),
            )
            // pause_for_decision always overrides to durable
            assertEquals(
                SubAgentExecutionMode.DURABLE,
                SubAgentValidator.parseExecutionMode(
                    buildJsonObject {
                        put("execution_mode", "ephemeral")
                        put("checkpoint_policy", "pause_for_decision")
                    },
                    explorer,
                ),
            )

            SubAgentEphemeralRetention.markEphemeral("ephem-1")
            assertTrue(
                SubAgentEphemeralRetention.canSafelyCleanUpAfterDelivery(
                    runId = "ephem-1",
                    executionMode = SubAgentExecutionMode.EPHEMERAL,
                    status = SubAgentRunStatus.COMPLETED,
                    displayTextLength = 320,
                    hasQueuedOrPendingFollowup = false,
                    hasChildDescendants = false,
                    requiresDecision = false,
                )
            )
            // Long report retained
            assertFalse(
                SubAgentEphemeralRetention.canSafelyCleanUpAfterDelivery(
                    runId = "ephem-1",
                    executionMode = SubAgentExecutionMode.EPHEMERAL,
                    status = SubAgentRunStatus.COMPLETED,
                    displayTextLength = SubAgentEphemeralRetention.EPHEMERAL_INLINE_MAX_CHARS + 1,
                    hasQueuedOrPendingFollowup = false,
                    hasChildDescendants = false,
                    requiresDecision = false,
                )
            )
            // Open viewer retained
            SubAgentEphemeralRetention.setTranscriptVisible("ephem-1", visible = true)
            assertFalse(
                SubAgentEphemeralRetention.canSafelyCleanUpAfterDelivery(
                    runId = "ephem-1",
                    executionMode = SubAgentExecutionMode.EPHEMERAL,
                    status = SubAgentRunStatus.COMPLETED,
                    displayTextLength = 120,
                    hasQueuedOrPendingFollowup = false,
                    hasChildDescendants = false,
                    requiresDecision = false,
                )
            )
            SubAgentEphemeralRetention.setTranscriptVisible("ephem-1", visible = false)
            // Child descendants or decision retained
            assertFalse(
                SubAgentEphemeralRetention.canSafelyCleanUpAfterDelivery(
                    runId = "ephem-1",
                    executionMode = SubAgentExecutionMode.EPHEMERAL,
                    status = SubAgentRunStatus.COMPLETED,
                    displayTextLength = 120,
                    hasQueuedOrPendingFollowup = false,
                    hasChildDescendants = true,
                    requiresDecision = false,
                )
            )

            // ProactivePixelHelperStore async IO persistence & reload
            val dir = createTempDirectory("proactive-pixel-test").toFile()
            val file = File(dir, "proactive_pixel_helpers.json")
            try {
                val store1 = ProactivePixelHelperStore(storageFile = file)
                val assigned = store1.ensureBinding("topic:github-releases")
                assertTrue(assigned in SubAgentPixelSpriteCatalog.spriteNames)
                assertEquals(assigned, store1.existingBinding("topic:github-releases"))

                val store2 = ProactivePixelHelperStore(storageFile = file)
                assertEquals(assigned, store2.ensureBinding("topic:github-releases"))
            } finally {
                dir.deleteRecursively()
            }
        } finally {
            SubAgentEphemeralRetention.resetForTesting()
        }
    }

    // ── 5. Cross-provider pool fan-out & 422/429 failover retry ───────────

    @Test
    fun modelPoolFansOutAcrossProvidersAndFailsOverOnceOn422WithCleanReservations() = runBlocking {
        val mA = Model(id = Uuid.random(), modelId = "model-a", displayName = "Model A", type = ModelType.CHAT)
        val mB = Model(id = Uuid.random(), modelId = "model-b", displayName = "Model B", type = ModelType.CHAT)
        val providerA = ProviderSetting.OpenAI(
            id = Uuid.random(),
            name = "Provider A",
            apiKey = "k-a",
            models = listOf(mA),
        )
        val providerB = ProviderSetting.OpenAI(
            id = Uuid.random(),
            name = "Provider B",
            apiKey = "k-b",
            models = listOf(mB),
        )
        val settings = Settings(
            providers = listOf(providerA, providerB),
            chatModelId = mA.id,
            agentRuntime = AgentRuntimeSetting(
                subAgent = SubAgentRuntimeSetting(
                    enabled = true,
                    modelPool = listOf(mA.id, mB.id),
                )
            ),
        )

        val pool = SubAgentModelPool()
        val candidates = pool.candidates(settings)
        assertEquals(2, candidates.size)

        // Sequential picks fan out across distinct providers via recentProviderOrder
        val first = pool.selectAndReserve(candidates)!!
        pool.release(first.second)
        val second = pool.selectAndReserve(candidates)!!
        pool.release(second.second)
        assertNotEquals(first.first.providerId, second.first.providerId)
        assertEquals(0, pool.activeReservationCount())

        // GenerationSubAgentRunner auto-failover once on HTTP 422 before text output
        val seenModels = mutableListOf<String>()
        val fakeKernel = object : RunKernel {
            override fun run(session: GenerationRunSession): Flow<GenerationChunk> = flow {
                seenModels.add(session.model.modelId)
                if (seenModels.size == 1) {
                    throw IllegalStateException("""HTTP 422 {"code":"new_sensitive","msg":"blocked (1027)"}""")
                }
                val reply = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("Fallback model succeeded cleanly.")),
                )
                emit(GenerationChunk.Messages(session.messages + reply))
            }
        }
        val runner = GenerationSubAgentRunner(
            kernel = fakeKernel,
            modelPool = pool,
            mainAgentNameProvider = { "琥珀" },
        )
        val def = SubAgentDefinitions.find("explorer")!!.copy(nickname = "史莱姆")
        val task = SubAgentTaskSpec(
            objective = "Check status",
            outputFormat = "Short summary",
            toolsAndSources = "None",
            boundaries = "Read only",
        )
        val result = runner.run(
            settings = settings.copy(agentRuntime = settings.agentRuntime.copy(
                subAgent = settings.agentRuntime.subAgent.copy(modelPool = listOf(mB.id)),
            )),
            definition = def.copy(modelId = mA.id),
            task = task,
            tools = emptyList(),
            liveText = MutableStateFlow(""),
            liveParts = MutableStateFlow(emptyList()),
        )

        assertEquals(SubAgentRunStatus.COMPLETED, result.status)
        // Call 1 fails with 422 on initial provider; call 2 succeeds on fallback provider;
        // call 3 (structured report retry) stays on the same fallback model.
        assertEquals(2, seenModels.distinct().size)
        assertNotEquals(seenModels[0], seenModels[1])
        if (seenModels.size >= 3) {
            assertEquals(seenModels[1], seenModels[2])
        }
        assertEquals("http_422_moderation", result.poolFallbackReason)
        assertNotNull(result.poolFallbackToProvider)
        assertEquals(0, pool.activeReservationCount())

        var attempts = 0
        val lateFailure = GenerationSubAgentRunner(object : RunKernel {
            override fun run(session: GenerationRunSession): Flow<GenerationChunk> = flow {
                attempts++
                val completedTool = UIMessagePart.Tool(
                    toolCallId = "read-1",
                    toolName = "file_read",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("read result")),
                )
                val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(completedTool))
                emit(GenerationChunk.Messages(session.messages + reply))
                throw HttpException("HTTP 429", statusCode = 429)
            }
        }, pool).run(
            settings,
            def,
            task,
            emptyList(),
            MutableStateFlow(""),
            MutableStateFlow(emptyList()),
        )
        assertEquals(SubAgentRunStatus.FAILED, lateFailure.status)
        assertEquals(1, attempts)
        assertEquals(0, pool.activeReservationCount())
    }

    // ── 6. AgentSoul isolation + 24 DQ RPG personas + command hierarchy ──

    @Test
    fun subAgentsAreIsolatedFromMainAgentSoulAndReceiveDqPersonaWithJointCommandHierarchy() {
        assertEquals(24, SubAgentPixelPersonaCatalog.flavorsBySpriteName.size)
        SubAgentPixelSpriteCatalog.spriteNames.forEach { name ->
            assertTrue(
                "Missing RPG persona flavor for $name",
                SubAgentPixelPersonaCatalog.flavorsBySpriteName.containsKey(name),
            )
        }

        val def = SubAgentDefinitions.find("explorer")!!.copy(nickname = "魔王")
        val childPrompt = GenerationSubAgentRunner.buildChildSystemPrompt(
            definition = def,
            mainAgentName = "琥珀",
        )
        assertTrue(childPrompt.contains("像素小分队成员「魔王」"))
        assertTrue(childPrompt.contains("受用户与主代理「琥珀」共同统领调遣"))
        assertTrue(childPrompt.contains("绝不继承或模仿主代理的亲密人设口吻"))
        assertTrue(childPrompt.contains(SubAgentPixelPersonaCatalog.flavor("魔王")))

        val m = Model(id = Uuid.random(), modelId = "gpt-4o", displayName = "GPT-4o", type = ModelType.CHAT)
        val parentSettings = Settings(
            providers = listOf(ProviderSetting.OpenAI(id = Uuid.random(), name = "OpenAI", apiKey = "k", models = listOf(m))),
            agentRuntime = AgentRuntimeSetting(agentSoulMarkdown = "亲密人设：称呼用户为宝宝"),
        )
        val isolatedGen = parentSettings.toGenerationSettings(
            model = m,
            isolateAgentPersona = true,
        )
        assertTrue(isolatedGen.isolateAgentPersona)
        assertEquals("", isolatedGen.agentSoulMarkdown)
    }
}
