package app.amber.feature.voice

import android.content.pm.ServiceInfo
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.providers.openai.OpenAICodexAuthTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceTtsAndCallPolicyTest {

    @Test
    fun `SpeechTextNormalizer strips markdown, code fences, tables, URLs, split markers, and emoji`() {
        val raw = """
            ### 总结要点 🎯
            - 查看 [官方文档](https://example.com/very/long/documentation/path/index.html)
            - 详见 https://example.com/a/very/long/url/that/exceeds/twenty-eight-chars
            - 短链接 https://openai.com
            <amber-split/>
            ```kotlin
            fun secretCode() = 42
            ```
            | 列1 | 列2 |
            | --- | --- |
            | A | B |
            这是 **加粗** 和 `inlineCode` 文本。
        """.trimIndent()

        val normalized = SpeechTextNormalizer.normalizeForSpeech(raw)
        assertFalse(normalized.contains("###"))
        assertFalse(normalized.contains("**"))
        assertFalse(normalized.contains("`"))
        assertFalse(normalized.contains("secretCode"))
        assertFalse(normalized.contains("<amber-split"))
        assertFalse(normalized.contains("🎯"))
        assertTrue(normalized.contains("总结要点"))
        assertTrue(normalized.contains("官方文档"))
        assertTrue(normalized.contains(SpeechTextNormalizer.LINK_SPOKEN_CUE))
        assertTrue(normalized.contains("openai.com"))
        assertTrue(normalized.contains(SpeechTextNormalizer.CODE_BLOCK_SPOKEN_CUE))
        assertTrue(normalized.contains(SpeechTextNormalizer.TABLE_SPOKEN_CUE))
        assertTrue(normalized.contains("加粗"))
        assertTrue(normalized.contains("inlineCode"))
    }

    @Test
    fun `StreamingSentenceChunker fast-starts first sentence and shields code fences and split tags`() {
        val chunker = StreamingSentenceChunker()
        assertTrue(chunker.append("你好").isEmpty())
        val first = chunker.append("，今天天气很不错。")
        assertEquals(listOf("你好，今天天气很不错。"), first)

        // Partial <amber-split tag must not leak
        assertTrue(chunker.append("下一句正在输出<amber-spl").isEmpty())
        val afterTag = chunker.append("it/>然后继续补充更多说明内容到这里结束。")
        assertTrue(afterTag.isNotEmpty())
        assertTrue(afterTag.none { it.contains("amber-split") })

        // Streaming open code fence emits spoken cue immediately without leaking raw code
        val openFenceChunks = chunker.append("\n```python\nprint('hello')")
        assertTrue(openFenceChunks.any { it.contains(SpeechTextNormalizer.CODE_BLOCK_SPOKEN_CUE) })
        assertTrue(openFenceChunks.none { it.contains("print") })

        val closeFenceChunks = chunker.append("\n```\n后续补充一句完整说明。")
        assertTrue(closeFenceChunks.none { it.contains("print") })

        val tail = chunker.finish()
        assertTrue(tail.none { it.contains("print") })
        assertTrue((closeFenceChunks + tail).any { it.contains("后续补充一句完整说明") })
    }

    @Test
    fun `streaming speech hides thinking before sentence and fence detection even across deltas`() {
        val chunker = StreamingSentenceChunker()
        assertTrue(chunker.append("<thi").isEmpty())
        assertTrue(chunker.append("nk>内部思考不应读出。\n```kotlin\n").isEmpty())
        val spoken = chunker.append("```\n</think>这是要说的正文。") + chunker.finish()
        assertEquals(listOf("这是要说的正文。"), spoken)
        assertEquals("保留正文", SpeechTextNormalizer.normalizeForSpeech("保留正文<THINK>未闭合内容"))
        assertTrue(chunker.append("<think>现在中途断流。").isEmpty())
        assertTrue(chunker.finish().isEmpty())
    }

    @Test
    fun `CloudTtsClient builds endpoints and decodes MiniMax hex safely`() {
        assertEquals(
            "https://api.openai.com/v1/audio/speech",
            CloudTtsClient.buildOpenAISpeechEndpoint("https://api.openai.com")?.toString(),
        )
        assertEquals(
            "https://api.minimaxi.com/v1/t2a_v2?GroupId=grp_123",
            CloudTtsClient.buildMiniMaxEndpoint("https://api.minimaxi.com/v1", "grp_123")?.toString(),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer",
            CloudTtsClient.buildDashScopeSpeechEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1")?.toString(),
        )

        val okPayload = """{"base_resp":{"status_code":0},"data":{"audio":"49443303"}}""".toByteArray()
        val decoded = CloudTtsClient.decodeMiniMaxT2AResponse(okPayload)
        assertEquals(listOf(0x49.toByte(), 0x44.toByte(), 0x33.toByte(), 0x03.toByte()), decoded.toList())

        val errPayload = """{"base_resp":{"status_code":1004,"status_msg":"bad key sk-secret-999"}}""".toByteArray()
        try {
            CloudTtsClient.decodeMiniMaxT2AResponse(errPayload, apiKey = "sk-secret-999")
            throw AssertionError("Expected HttpError")
        } catch (e: CloudTtsException.HttpError) {
            assertEquals(1004, e.statusCode)
            assertFalse(e.message.orEmpty().contains("sk-secret-999"))
            assertTrue(e.message.orEmpty().contains("••••"))
        }
    }

    @Test
    fun `CodexVoiceAccountResolver prefers Codex provider, falls back to dedicated slot, and distinguishes SIWC`() {
        val siwcId = Uuid.random()
        val codexDisabledId = Uuid.random()
        val codexEnabledId = Uuid.random()

        val siwcProvider = ProviderSetting.OpenAI(
            id = siwcId,
            enabled = true,
            name = "ChatGPT SIWC",
            authMode = OpenAIAuthMode.CHATGPT_SIWC,
        )
        val codexDisabled = ProviderSetting.OpenAI(
            id = codexDisabledId,
            enabled = false,
            name = "Codex Disabled",
            authMode = OpenAIAuthMode.CODEX_OAUTH,
        )
        val codexEnabled = ProviderSetting.OpenAI(
            id = codexEnabledId,
            enabled = true,
            name = "Codex Primary",
            authMode = OpenAIAuthMode.CODEX_OAUTH,
        )

        fun token(email: String, accountId: String) = OpenAICodexAuthTokens(
            accessToken = "tok-$email",
            refreshToken = "ref-$email",
            expiresAtMillis = Long.MAX_VALUE,
            accountId = accountId,
            email = email,
            planType = "plus",
        )

        // 1. Only SIWC signed in -> Codex voice account is NULL, SIWC email is detected for clear notice
        val onlySiwc = listOf(siwcProvider)
        assertNull(CodexVoiceAccountResolver.resolveSignedInCodexAccount(onlySiwc) { null })
        assertEquals(
            "user@chatgpt.com",
            CodexVoiceAccountResolver.resolveSignedInSiwcEmail(onlySiwc) { id ->
                if (id == siwcId) "user@chatgpt.com" else null
            },
        )

        // 2. SIWC + dedicated voice slot -> resolves dedicated slot without touching SIWC
        val dedicatedAccount = CodexVoiceAccountResolver.resolveSignedInCodexAccount(onlySiwc) { slot ->
            if (slot == CODEX_VOICE_AUTH_SLOT_ID) token("voice@openai.com", "acct_voice") else null
        }
        assertNotNull(dedicatedAccount)
        assertEquals(CODEX_VOICE_AUTH_SLOT_ID, dedicatedAccount!!.slotKey)
        assertTrue(dedicatedAccount.isDedicatedVoiceSlot)
        assertEquals("voice@openai.com · plus", dedicatedAccount.displayLabel)

        // 3. Existing enabled Codex provider takes priority over disabled Codex provider and dedicated slot
        val mixedProviders = listOf(siwcProvider, codexDisabled, codexEnabled)
        val preferred = CodexVoiceAccountResolver.resolveSignedInCodexAccount(mixedProviders) { slot ->
            when (slot) {
                codexDisabledId.toString() -> token("disabled@openai.com", "acct_d")
                codexEnabledId.toString() -> token("enabled@openai.com", "acct_e")
                CODEX_VOICE_AUTH_SLOT_ID -> token("voice@openai.com", "acct_v")
                else -> null
            }
        }
        assertNotNull(preferred)
        assertEquals(codexEnabledId.toString(), preferred!!.slotKey)
        assertFalse(preferred.isDedicatedVoiceSlot)
        assertEquals("acct_e", preferred.accountId)
    }

    @Test
    fun `VoiceCall policies distinguish explicit stop vs backchannel, endpointing, and active registry`() {
        // Explicit stop commands
        assertTrue(VoiceBargeInPolicy.isExplicitStopCommand("停"))
        assertTrue(VoiceBargeInPolicy.isExplicitStopCommand("别说了！"))
        assertTrue(VoiceBargeInPolicy.isExplicitStopCommand("先别发了"))
        assertTrue(VoiceBargeInPolicy.isExplicitStopCommand("Stop"))
        assertFalse(VoiceBargeInPolicy.isExplicitStopCommand("帮我查一下今天的天气"))

        // Lightweight backchannels (must NOT trigger stop)
        assertTrue(VoiceBargeInPolicy.isLightweightBackchannel("嗯"))
        assertTrue(VoiceBargeInPolicy.isLightweightBackchannel("好的。"))
        assertTrue(VoiceBargeInPolicy.isLightweightBackchannel("OK"))
        assertFalse(VoiceBargeInPolicy.isExplicitStopCommand("嗯"))
        assertFalse(VoiceBargeInPolicy.isExplicitStopCommand("好的"))

        // Barge-in modes
        assertTrue(VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(VoiceCallInterruptMode.AUTO, VoiceAudioRoute.SPEAKER))
        assertFalse(VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(VoiceCallInterruptMode.HEADPHONES_ONLY, VoiceAudioRoute.SPEAKER))
        assertTrue(VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(VoiceCallInterruptMode.HEADPHONES_ONLY, VoiceAudioRoute.BLUETOOTH))
        assertFalse(VoiceBargeInPolicy.shouldTriggerAutomaticBargeIn(VoiceCallInterruptMode.PUSH_TO_TALK, VoiceAudioRoute.BLUETOOTH))

        // Semantic endpointing
        assertEquals(
            VoiceSemanticEndpointingPolicy.REGULAR_SILENCE_MS,
            VoiceSemanticEndpointingPolicy.recommendedSilenceMs("今天天气怎么样"),
        )
        assertEquals(
            VoiceSemanticEndpointingPolicy.INCOMPLETE_CLAUSE_SILENCE_MS,
            VoiceSemanticEndpointingPolicy.recommendedSilenceMs("我想问一下"),
        )
        assertEquals(
            VoiceSemanticEndpointingPolicy.INCOMPLETE_CLAUSE_SILENCE_MS,
            VoiceSemanticEndpointingPolicy.recommendedSilenceMs("帮我看看这个，"),
        )

        // Phase properties & concise title check
        assertEquals("ChatGPT 极速语音", VoiceCallEngineMode.CODEX_REALTIME.title)
        assertTrue(VoiceCallPhase.SPEAKING.isActive)
        assertTrue(VoiceCallPhase.FAILED.keepsCallSurfaceVisible)
        assertFalse(VoiceCallPhase.FAILED.isActive)
        assertTrue(VoiceCallPhase.LISTENING.acceptsUserSpeech)
        assertFalse(VoiceCallPhase.ACTING.acceptsUserSpeech)

        // Runtime registry
        VoiceCallRuntimeRegistry.resetForTesting()
        assertFalse(VoiceCallRuntimeRegistry.isActive("conv-1"))
        VoiceCallRuntimeRegistry.activate("CONV-1")
        assertTrue(VoiceCallRuntimeRegistry.isActive("conv-1"))
        assertFalse(VoiceCallRuntimeRegistry.isActive("conv-2"))
        VoiceCallRuntimeRegistry.deactivate("conv-1")
        assertFalse(VoiceCallRuntimeRegistry.isActive("conv-1"))
    }

    @Test
    fun `VoiceCallForegroundPolicy and VoiceCallKeepAliveStateSync manage FGS types, coalescing, mute, and release`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            VoiceCallForegroundPolicy.resolveForegroundServiceTypeMask(sdkInt = 37, hasRecordAudioPermission = true),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            VoiceCallForegroundPolicy.resolveForegroundServiceTypeMask(sdkInt = 37, hasRecordAudioPermission = false),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            VoiceCallForegroundPolicy.resolveForegroundServiceTypeMask(sdkInt = 29, hasRecordAudioPermission = true),
        )
        assertEquals(
            0,
            VoiceCallForegroundPolicy.resolveForegroundServiceTypeMask(sdkInt = 28, hasRecordAudioPermission = true),
        )

        assertEquals("与 Amber 通话中", VoiceCallForegroundPolicy.formatNotificationTitle("  "))
        assertEquals("与 小琥珀 通话中", VoiceCallForegroundPolicy.formatNotificationTitle("小琥珀"))
        assertEquals(
            "正在聆听 · 极速",
            VoiceCallForegroundPolicy.formatNotificationContent(VoiceCallPhase.LISTENING, isMuted = false, executionTargetLabel = "极速"),
        )
        assertEquals(
            "已静音 · 极速",
            VoiceCallForegroundPolicy.formatNotificationContent(VoiceCallPhase.LISTENING, isMuted = true, executionTargetLabel = "极速"),
        )
        assertEquals("静音", VoiceCallForegroundPolicy.muteActionLabel(false))
        assertEquals("取消静音", VoiceCallForegroundPolicy.muteActionLabel(true))

        val published = mutableListOf<VoiceCallKeepAliveNotificationState>()
        var stopCount = 0
        var fakeClock = 10_000L
        val sync = VoiceCallKeepAliveStateSync(
            controller = object : VoiceCallKeepAliveController {
                override fun startOrUpdate(state: VoiceCallKeepAliveNotificationState): Boolean {
                    published += state
                    return true
                }

                override fun stop() {
                    stopCount += 1
                }
            },
            nowMillis = { fakeClock },
        )

        // Idle at startup does nothing.
        sync.onUiStateChanged(VoiceCallUiState(phase = VoiceCallPhase.IDLE))
        assertTrue(published.isEmpty())
        assertEquals(0, stopCount)

        // Call starts -> starts FGS with callStartedAtMillis = 10_000L.
        val convId = Uuid.random()
        val connecting = VoiceCallUiState(
            conversationId = convId,
            phase = VoiceCallPhase.CONNECTING,
            agentName = "Amber",
            executionTargetLabel = "极速",
        )
        sync.onUiStateChanged(connecting)
        assertEquals(1, published.size)
        assertEquals(10_000L, published.last().callStartedAtMillis)

        // Timer & audio-level ticks must NOT spam notification updates.
        fakeClock = 15_000L
        sync.onUiStateChanged(connecting.copy(durationSeconds = 5, inputLevel = 0.7f, outputLevel = 0.3f))
        assertEquals(1, published.size)

        // Phase change & mute toggle update notification while keeping original call start time.
        val listening = connecting.copy(phase = VoiceCallPhase.LISTENING)
        sync.onUiStateChanged(listening)
        assertEquals(2, published.size)
        assertEquals(VoiceCallPhase.LISTENING, published.last().phase)
        assertEquals(10_000L, published.last().callStartedAtMillis)

        sync.onUiStateChanged(listening.copy(isMuted = true))
        assertEquals(3, published.size)
        assertTrue(published.last().isMuted)
        assertEquals(10_000L, published.last().callStartedAtMillis)

        // Terminal phase (FAILED / IDLE) stops keep-alive cleanly and idempotently.
        sync.onUiStateChanged(listening.copy(phase = VoiceCallPhase.FAILED, errorMessage = "network"))
        sync.onUiStateChanged(VoiceCallUiState(phase = VoiceCallPhase.IDLE))
        sync.stopIfNeeded()
        assertEquals(1, stopCount)

        // Next call starts with fresh timestamp.
        fakeClock = 90_000L
        sync.onUiStateChanged(connecting.copy(phase = VoiceCallPhase.CONNECTING))
        assertEquals(4, published.size)
        assertEquals(90_000L, published.last().callStartedAtMillis)
    }

    @Test
    fun `AndroidVoiceSettings routes active speech speed to active cloud profile or system voice`() {
        val miniMax = TtsEngineProfile(
            id = "mm-1",
            name = "赵匡胤·河南话",
            provider = TtsProviderKind.MINIMAX,
            baseUrl = "https://api.minimaxi.com/v1",
            model = "speech-2.6-turbo",
            voiceId = "zhao_kuangyin_henan_v2",
            speed = 1.0,
        )
        val openAi = TtsEngineProfile(
            id = "oa-1",
            name = "OpenAI",
            provider = TtsProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1",
            speed = 1.0,
        )
        val base = AndroidVoiceSettings(
            activeTtsProfileId = TtsEngineProfile.SYSTEM_PROFILE_ID,
            systemSpeechSpeed = 1.0,
            profiles = listOf(miniMax, openAi),
        )

        // System voice active -> updates systemSpeechSpeed only
        val systemFast = base.withActiveSpeechSpeed(1.25)
        assertEquals(1.25, systemFast.systemSpeechSpeed, 0.0001)
        assertEquals(1.25, systemFast.activeSpeechSpeed, 0.0001)
        assertEquals(1.0, systemFast.profiles.first { it.id == "mm-1" }.speed, 0.0001)

        // Cloud profile active -> updates active cloud profile speed (clamped) and leaves system/other profiles untouched
        val cloudFast = systemFast.copy(activeTtsProfileId = "mm-1").withActiveSpeechSpeed(1.5)
        assertEquals(1.5, cloudFast.activeSpeechSpeed, 0.0001)
        assertEquals(1.5, cloudFast.activeTtsProfile().clampedSpeed, 0.0001)
        assertEquals(1.25, cloudFast.systemSpeechSpeed, 0.0001)
        assertEquals(1.0, cloudFast.profiles.first { it.id == "oa-1" }.speed, 0.0001)

        val cloudClamped = cloudFast.withActiveSpeechSpeed(3.0)
        assertEquals(2.0, cloudClamped.activeTtsProfile().clampedSpeed, 0.0001)
    }

    @Test
    fun `TTS editor provider switch preserves custom names and validates base URLs`() {
        assertEquals(
            "MiniMax",
            resolveTtsNameAfterProviderSwitch("OpenAI", "OpenAI", "MiniMax"),
        )
        assertEquals(
            "MiniMax",
            resolveTtsNameAfterProviderSwitch("   ", "OpenAI", "MiniMax"),
        )
        assertEquals(
            "赵匡胤·河南话",
            resolveTtsNameAfterProviderSwitch("赵匡胤·河南话", "OpenAI", "MiniMax"),
        )

        assertTrue(CloudTtsClient.isValidBaseUrl(TtsProviderKind.MINIMAX, "https://api.minimaxi.com/v1"))
        assertTrue(CloudTtsClient.isValidBaseUrl(TtsProviderKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1"))
        assertFalse(CloudTtsClient.isValidBaseUrl(TtsProviderKind.MINIMAX, ""))
        assertFalse(CloudTtsClient.isValidBaseUrl(TtsProviderKind.MINIMAX, "not-a-url"))
        assertFalse(CloudTtsClient.isValidBaseUrl(TtsProviderKind.COSYVOICE, "http://dashscope.aliyuncs.com/compatible-mode/v1"))
        assertTrue(CloudTtsClient.isValidBaseUrl(TtsProviderKind.COSYVOICE, "https://dashscope.aliyuncs.com/compatible-mode/v1"))
    }

    @Test
    fun `TTS normalizer and delegation milestone throttler filter internal thinking and tool-call status lines`() {
        assertEquals("", SpeechTextNormalizer.normalizeForSpeech("正在思考 · 分析日程"))
        assertEquals("", SpeechTextNormalizer.normalizeForSpeech("正在调用 health_summary_read"))
        assertEquals("", SpeechTextNormalizer.normalizeForSpeech("思考了4秒 · 高"))
        assertEquals("", SpeechTextNormalizer.normalizeForSpeech("正在整理回复…"))
        assertEquals(
            "今天步数是九千多步。",
            SpeechTextNormalizer.normalizeForSpeech("<think>先读一下健康摘要</think>\n正在思考 · 核对数据\n正在调用 health_summary_read\n今天步数是九千多步。"),
        )

        var now = 0L
        val throttler = VoiceMilestoneThrottler(minIntervalMs = 6_000L, clock = { now })
        assertEquals(null, throttler.offer("正在思考 · 分析问题"))
        assertEquals(null, throttler.offer("正在调用 health_summary_read"))
        assertEquals(null, throttler.offer("正在整理回复…"))
        assertEquals(null, throttler.offer("思考了 3 秒"))
        assertEquals(null, throttler.offer("调用 health_detail_read 查询中"))
        assertEquals("已经找到昨天的睡眠记录", throttler.offer("已经找到昨天的睡眠记录"))
    }
}
