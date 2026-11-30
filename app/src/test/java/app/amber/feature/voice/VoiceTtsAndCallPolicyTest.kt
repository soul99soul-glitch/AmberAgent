package app.amber.feature.voice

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
}
