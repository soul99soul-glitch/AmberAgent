package app.amber.core.ai.tools

import android.app.Application
import app.amber.feature.tools.videoOnlineAsr
import app.amber.feature.voice.VoiceSettingsStore
import app.amber.feature.modelcouncil.ModelCouncilSeat
import app.amber.feature.prompts.AgentPromptConfigRepository
import app.amber.feature.runtime.ExecutionPolicy
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import app.amber.core.infra.PreferencesKeys
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.amber.agent.R
import app.amber.ai.core.Tool
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.OpenAIBrand
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.GoogleAuthMode
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthTokens
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.localization.OAuthDisplayLocalizer
import app.amber.core.infra.AppScope
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.settings.DEFAULT_AUTO_MODEL_ID
import app.amber.core.settings.prefs.AgentPrefs
import app.amber.core.settings.prefs.ChatPrefs
import app.amber.core.settings.prefs.ExtensionPrefs
import app.amber.core.settings.prefs.ProviderPrefs
import app.amber.core.settings.prefs.SearchPrefs
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.prefs.UIPrefs
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretDescriptor
import app.amber.core.settings.secret.SecretRedactor
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import app.amber.core.agent.utils.JsonInstant
import app.amber.core.utils.withSettledCredentialsRedacted
import app.amber.core.utils.withUnapprovedCredentialsWithheld
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.subagent.SubAgentDefinitions
import app.amber.feature.subagent.SubAgentValidator
import app.amber.feature.tools.Capability
import app.amber.feature.tools.ToolEffectClass
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.ToolSearchIndex
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid
import java.util.concurrent.atomic.AtomicReference

/**
 * P0–P2 agent provider-config tools contract tests（对齐 iOS §6 / §10-11）。
 *
 * 覆盖：
 *  - status：has_api_key 只读引用/掩码状态、悬空 chat 模型自愈为 auto 后不再上报悬空 issue、result 永不含 key 明文
 *  - apply：批准后经 SettingsAggregator 落 SecretStore；拒绝不写；非法 scheme 不部分提交；
 *           placeholder 拒绝；空串清除走审批
 *  - refresh_models：merge 保留已有模型；401 明确 key 无效且不清 models（fake fetcher）
 *  - set_model_slot：唯一匹配写入；多匹配返回 candidates；类型不符拒绝
 *  - 工具集隔离：SubAgent allowlist（built-in + dynamic default）不含四工具；
 *    注册元数据（effect class / risk / capability / 审批）固定
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderConfigToolsTest {

    private lateinit var context: Context
    private lateinit var testRoot: File
    private lateinit var settingsStore: SettingsAggregator
    private lateinit var settingsDataStore: PausingSettingsDataStore
    private lateinit var secretStore: SecretStore
    private lateinit var secretBackend: SecretStoreBackend
    private lateinit var providerCatalog: ProviderCatalog
    private lateinit var googleProvider: app.amber.ai.provider.providers.GoogleProvider
    private lateinit var openAICodexAuthStore: OpenAICodexAuthStore
    private val mainDispatcher = UnconfinedTestDispatcher()

    private val openAiProvider = ProviderSetting.OpenAI(
        id = Uuid.parse("1eeea727-0000-4000-8000-000000000001"),
        name = "TestOpenAI",
        enabled = true,
        models = listOf(
            Model(id = Uuid.parse("1eeea727-0000-4000-8000-000000000011"), modelId = "gpt-4o", displayName = "GPT-4o"),
            Model(id = Uuid.parse("1eeea727-0000-4000-8000-000000000012"), modelId = "gpt-image-2", displayName = "gpt-image-2", type = ModelType.IMAGE),
        ),
        apiKey = "",
        baseUrl = "https://api.testopenai.example.com/v1",
        brand = OpenAIBrand.GENERIC,
    )

    private val googleOAuthProvider = ProviderSetting.Google(
        id = Uuid.parse("1eeea727-0000-4000-8000-000000000021"),
        name = "TestGeminiOAuth",
        enabled = true,
        authMode = GoogleAuthMode.GEMINI_CODE_ASSIST_OAUTH,
        models = listOf(
            Model(
                id = Uuid.parse("1eeea727-0000-4000-8000-000000000022"),
                modelId = "gemini-3-pro-preview",
                displayName = "Gemini 3 Pro Preview",
            ),
        ),
    )

    private val codexOAuthProvider = openAiProvider.copy(
        id = Uuid.parse("1eeea727-0000-4000-8000-000000000031"),
        name = "TestCodexOAuth",
        authMode = OpenAIAuthMode.CODEX_OAUTH,
        apiKey = "",
    )

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(mainDispatcher)
        context = RuntimeEnvironment.getApplication()
        testRoot = File(context.cacheDir, "provider-config-tools-${System.nanoTime()}").apply { mkdirs() }
        val backend = object : SecretStoreBackend {
            private val map = mutableMapOf<String, String>()
            override fun get(key: String): String? = map[key]
            override fun put(key: String, value: String) {
                map[key] = value
            }

            override fun remove(key: String) {
                map.remove(key)
            }

            override fun keys(): Set<String> = map.keys.toSet()
        }
        secretBackend = backend
        secretStore = SecretStore(
            backend = backend,
            cipher = object : SecretCipher {
                override fun encrypt(plaintext: String): String = "enc:$plaintext"
                override fun decrypt(stored: String): String? = stored.removePrefix("enc:")
            },
        )
        val appScope = AppScope()
        val dataStore = PausingSettingsDataStore(PreferenceDataStoreFactory.create {
            File(testRoot, "settings.preferences_pb")
        }).also { settingsDataStore = it }
        settingsStore = SettingsAggregator(
            dataStore = dataStore,
            uiPrefs = UIPrefs(dataStore, appScope),
            searchPrefs = SearchPrefs(dataStore, appScope, secretStore),
            agentPrefs = AgentPrefs(dataStore, appScope),
            providerPrefs = ProviderPrefs(dataStore, appScope, secretStore),
            chatPrefs = ChatPrefs(dataStore, appScope, secretStore),
            extensionPrefs = ExtensionPrefs(dataStore, appScope, secretStore),
            scope = appScope,
            secretRedactor = SecretRedactor(secretStore),
        )
        withTimeout(5_000) { settingsStore.settingsFlow.first { !it.init } }
        val httpClient = OkHttpClient()
        googleProvider = app.amber.ai.provider.providers.GoogleProvider(
            client = httpClient,
            context = context,
            oauthCopy = OAuthDisplayLocalizer.googleGeminiOAuth(context),
        )
        openAICodexAuthStore = OpenAICodexAuthStore(context)
        openAICodexAuthStore.clear(codexOAuthProvider.id)
        providerCatalog = ProviderCatalog(
            openAIProvider = app.amber.ai.provider.providers.OpenAIProvider(httpClient, context),
            googleProvider = googleProvider,
            claudeProvider = app.amber.ai.provider.providers.ClaudeProvider(httpClient, context),
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private suspend fun seed(settings: app.amber.core.settings.Settings) {
        settingsStore.update {
            it.copy(
                providers = settings.providers,
                chatModelId = settings.chatModelId,
                titleModelId = settings.titleModelId,
                ocrModelId = settings.ocrModelId,
                compressModelId = settings.compressModelId,
                suggestionModelId = settings.suggestionModelId,
                imageGenerationModelId = settings.imageGenerationModelId,
            )
        }
        // IDs alone do not establish that baseUrl/models/auth and every slot are ready.
        // Compare serialized configuration so transient UI lambdas are excluded.
        val expectedProviders = JsonInstant.encodeToString(settings.providers)
        val modelIds = settings.providers.flatMap { it.models }.map { it.id }.toSet()
        fun expectedSlot(id: Uuid): Uuid = if (id in modelIds) id else DEFAULT_AUTO_MODEL_ID
        withTimeout(5_000) {
            settingsStore.settingsFlow.first { flow ->
                JsonInstant.encodeToString(flow.providers) == expectedProviders &&
                    flow.chatModelId == expectedSlot(settings.chatModelId) &&
                    flow.titleModelId == expectedSlot(settings.titleModelId) &&
                    flow.ocrModelId == expectedSlot(settings.ocrModelId) &&
                    flow.compressModelId == expectedSlot(settings.compressModelId) &&
                    flow.suggestionModelId == expectedSlot(settings.suggestionModelId) &&
                    flow.imageGenerationModelId == expectedSlot(settings.imageGenerationModelId)
            }
        }
    }

    private fun tools(modelFetcher: ProviderModelFetcher = ProviderModelFetcher { emptyList() }): List<Tool> =
        createProviderConfigTools(
            settingsStore,
            secretStore,
            providerCatalog,
            googleProvider,
            modelFetcher,
            openAICodexAuthStore,
        )

    private fun tool(name: String, modelFetcher: ProviderModelFetcher = ProviderModelFetcher { emptyList() }): Tool =
        tools(modelFetcher).first { it.name == name }

    private suspend fun runTool(tool: Tool, input: String): JsonObject {
        val parts = tool.execute(JsonInstant.parseToJsonElement(input))
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        return JsonInstant.parseToJsonElement(text).jsonObject
    }

    @Test
    fun residentBudgetUpgradesAndRoundTripsThroughAppConfig() = runBlocking {
        settingsDataStore.edit {
            it[PreferencesKeys.AGENT_RUNTIME] = """{"memoryRecall":{"maxItems":17,"maxPromptChars":2150,"debug":true}}"""
        }
        withTimeout(5_000) { settingsStore.settingsFlow.first { it.agentRuntime.memoryRecall.maxItems == 17 } }
        val voice = VoiceSettingsStore(context, secretStore)
        val control = AppConfigTool(context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        suspend fun get() = runTool(control, """{"action":"get","domain":"memory"}""").getValue("value").jsonObject
        suspend fun set(value: String) =
            runTool(control, """{"action":"set","domain":"memory","key":"residentBudget","value":$value}""")
        val before = get()
        assertEquals("4000", before["residentBudget"].toString())
        assertEquals("4000", before["residentBudgetDefault"].toString())
        assertEquals("4000", before["residentBudgetEffective"].toString())
        assertEquals("false", before["residentBudgetLocked"].toString())
        assertEquals("2000", before["residentBudgetMin"].toString())
        assertEquals("12000", before["residentBudgetMax"].toString())
        assertEquals("[2000,4000,8000]", before["residentBudgetPresets"].toString())
        assertEquals("default", before.field("residentBudgetReset"))
        for (chars in listOf(2000, 8000, 12000, 3197)) {
            val changed = set(chars.toString())
            assertEquals("ok", changed.field("status"))
            val read = get()
            assertEquals(read, changed["after"])
            assertEquals(chars.toString(), read["residentBudget"].toString())
            assertEquals(chars.toString(), read["residentBudgetEffective"].toString())
        }
        for (bad in listOf("1999", "12001", "2000.5", "true", "\"4000\"")) {
            assertEquals("invalid_arguments", set(bad).field("status"))
        }
        assertEquals("3197", get()["residentBudget"].toString())
        val reset = set("\"default\"")
        assertEquals("ok", reset.field("status"))
        assertEquals(before, reset["after"])
        assertEquals(before, get())
    }

    @Test
    fun residentBudgetSurvivesConcurrentPromptWrites() = runBlocking {
        val prompts = createAgentPromptConfigTool(settingsStore, AgentPromptConfigRepository(context))
        val control = AppConfigTool(context, settingsStore, VoiceSettingsStore(context, secretStore),
            app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        val seat = ModelCouncilSeat("review", "Review", "reviewer", openAiProvider.models.first().id)
        settingsStore.update { current ->
            val runtime = current.agentRuntime
            current.copy(agentRuntime = runtime.copy(modelCouncil = runtime.modelCouncil.copy(defaultSeats = listOf(seat))))
        }
        suspend fun lock(enabled: Boolean) {
            settingsStore.update { current ->
                val runtime = current.agentRuntime
                current.copy(agentRuntime = runtime.copy(memoryRecall = runtime.memoryRecall.copy(residentBudgetLocked = enabled)))
            }
        }
        val actions = listOf(
            """{"action":"update_subagent_prompt","subagent_id":"explorer","prompt":"Explore carefully"}""",
            """{"action":"update_council_seat_prompt","seat_id_or_role":"review","prompt":"Review carefully"}""",
            """{"action":"sync_markdown_to_settings"}""",
        )
        for (action in actions) {
            lock(false)
            // Read the old snapshot synchronously up to the Markdown IO dispatch. The user
            // then takes the settings write mutex before the tool can resume on this thread.
            val write = async(start = CoroutineStart.UNDISPATCHED) { runTool(prompts, action) }
            lock(true)
            assertTrue(settingsStore.settingsFlow.value.agentRuntime.memoryRecall.residentBudgetLocked)
            assertEquals("ok", write.await().field("status"))
            assertTrue(action, settingsStore.settingsFlow.value.agentRuntime.memoryRecall.residentBudgetLocked)
            for (value in listOf("8000", "\"default\"")) {
                val result = runTool(control, """{"action":"set","domain":"memory","key":"residentBudget","value":$value}""")
                assertEquals(action, "locked", result.field("status"))
            }
            assertEquals(4000, settingsStore.settingsFlow.value.agentRuntime.memoryRecall.residentBudget)
        }
        val saved = settingsStore.settingsFlow.value.agentRuntime
        assertEquals("Explore carefully", saved.subAgent.overrides["explorer"]?.systemPrompt)
        assertEquals("Review carefully", saved.modelCouncil.defaultSeats.single().systemPrompt)
    }

    @Test
    fun residentBudgetLockWinsAgainstQueuedAgentAndSurvivesReload() = runBlocking {
        val voice = VoiceSettingsStore(context, secretStore)
        val control = AppConfigTool(context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        suspend fun set(value: String, key: String = "residentBudget") =
            runTool(control, """{"action":"set","domain":"memory","key":"$key","value":$value}""").field("status")
        assertEquals("ok", set("6357"))
        val barrier = settingsDataStore.pauseNextWrite()
        val lock = async {
            settingsStore.update { settings ->
                val runtime = settings.agentRuntime
                settings.copy(agentRuntime = runtime.copy(memoryRecall = runtime.memoryRecall.copy(residentBudgetLocked = true)))
            }
        }
        withTimeout(5_000) { barrier.entered.await() }
        val agent = async(start = CoroutineStart.UNDISPATCHED) { set("2000") }
        barrier.release.complete(Unit)
        withTimeout(5_000) { lock.await() }
        assertEquals("locked", agent.await())
        assertEquals("unsupported", set("false", "residentBudgetLocked"))
        assertEquals("unsupported", set("8000", "residentBudgetEffective"))
        assertEquals("locked", set("8000"))
        assertEquals("locked", set("\"default\""))
        val read = runTool(control, """{"action":"get","domain":"memory"}""").getValue("value").jsonObject
        assertEquals("6357", read["residentBudget"].toString())
        assertEquals("true", read["residentBudgetLocked"].toString())
        // Reopen a copy of the isolated on-disk preferences with a fresh DataStore and decoder.
        val file = File(testRoot, "settings.preferences_pb").copyTo(File(testRoot, "reloaded.preferences_pb"))
        val reloaded = AgentPrefs(PreferenceDataStoreFactory.create { file }, AppScope())
        val saved = withTimeout(5_000) { reloaded.flow.first { it.agentRuntime.memoryRecall.residentBudgetLocked } }
        assertEquals(6357, saved.agentRuntime.memoryRecall.effectiveResidentBudget)
    }

    @Test
    fun appConfigControlsPacingProfilesBudgetsAndDisplayWithoutExposingSecrets() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val voice = app.amber.feature.voice.VoiceSettingsStore(context, secretStore)
        val custom = app.amber.feature.voice.TtsEngineProfile.systemDefault().copy(
            id = "narrator", name = "朗读", apiKeyRef = "private-ref", baseUrl = "https://private.test",
            linkedChatProviderId = "private-provider", instructions = "private-prompt",
        )
        voice.update { it.copy(profiles = listOf(custom)) }
        val control = AppConfigTool(
            context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools(),
            heartbeat = app.amber.feature.tools.LocalHeartbeatToolsTest().toolsForAppConfig(),
        ).tool()
        suspend fun set(domain: String, key: String, value: String, expected: String = "ok"): JsonObject {
            val result = runTool(control, """{"action":"set","domain":"$domain","key":"$key","value":$value}""")
            assertEquals(key, expected, result.field("status"))
            return result
        }
        val selected = set("voice_tts", "activeTtsProfileId", "\"narrator\"")
        assertFalse(selected.toString().contains("private"))
        val profiles = selected.getValue("after").jsonObject.getValue("ttsProfiles").jsonArray
        assertEquals(2, profiles.size)
        assertTrue(profiles.all { it.jsonObject.keys == setOf("id", "name") })
        set("voice_tts", "activeTtsProfileId", "\"unknown\"", "invalid_arguments")
        assertEquals("narrator", app.amber.feature.voice.VoiceSettingsStore(context, secretStore).current.activeTtsProfileId)
        set("voice_tts", "activeTtsProfileId", "\"system\"")
        val proactive = set("proactive", "check_in_interval_minutes", "91").getValue("after").jsonObject
        assertEquals("91", proactive["check_in_interval_minutes"].toString())
        assertEquals("60", proactive["interval_minutes"].toString())
        set("proactive", "check_in_interval_minutes", "29", "invalid_arguments")
        set("extensions", "subAgentMaxTurns", "8")
        set("extensions", "subAgentMaxTurns", "9", "invalid_arguments")
        set("extensions", "subAgentOutputBudgetChars", "200000")
        set("extensions", "subAgentOutputBudgetChars", "200001", "invalid_arguments")
        val chat = openAiProvider.models.first().id
        set("extensions", "subAgentModelPool", """["$chat"]""")
        set("extensions", "subAgentModelPool", """["$chat","${openAiProvider.models.last().id}"]""", "invalid_arguments")
        set("extensions", "subAgentModelPool", """["${Uuid.random()}"]""", "invalid_arguments")
        val limits = settingsStore.settingsFlow.value.agentRuntime.subAgent
        assertEquals(8, limits.maxTurns)
        assertEquals(200000, limits.outputBudgetChars)
        assertEquals(1200000L, limits.timeoutMs)
        assertEquals(listOf(chat), limits.modelPool)
        set("extensions", "subAgentModelPool", "[]")
        set("memory", "contextCompactionNotifyOnly", "true")
        assertFalse(settingsStore.settingsFlow.value.agentRuntime.contextCompaction.enabled)
        set("memory", "contextCompactionEnabled", "true")
        assertFalse(settingsStore.settingsFlow.value.agentRuntime.contextCompaction.notifyOnly)
        set("virtual_display", "windowMode", "\"docked\"")
        set("virtual_display", "windowMode", "\"invalid\"", "invalid_arguments")
        assertEquals("DOCKED", settingsStore.settingsFlow.value.agentRuntime.virtualDisplayWindowMode.name)
        set("virtual_display", "screenOff", "true", "requires_user_action")
        set("virtual_display", "screenOff", "false")
        set("virtual_display", "autoMute", "false")
        assertFalse(app.amber.core.automation.display.isPhoneUseVirtualDisplayAutoMuteEnabled(context))
    }

    @Test
    fun appConfigReadsAndPersistsMediaAsrIndependently() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false))
        val voice = VoiceSettingsStore(context, secretStore)
        val control = AppConfigTool(context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        suspend fun get() = runTool(control, """{"action":"get","domain":"voice_tts","key":"mediaAsrMode"}""").field("value")
        suspend fun set(mode: String) = runTool(control,
            """{"action":"set","domain":"voice_tts","key":"mediaAsrMode","value":"$mode"}""")
        assertEquals("online_first", get())
        val callMode = voice.current.asrMode
        for (mode in listOf("local_first", "online_first", "local_only")) {
            assertEquals("immediate", set(mode).field("effective"))
            assertEquals(mode, get())
            assertEquals(mode, VoiceSettingsStore(context, secretStore).current.mediaAsrMode.name.lowercase())
            assertEquals(callMode, voice.current.asrMode)
        }
        assertEquals("invalid_arguments", set("unknown").field("status"))
        assertEquals("local_only", get())
    }

    @Test
    fun videoAsrReusesOnlyConfiguredCredentialsAndAllowedOrigins() {
        val voice = VoiceSettingsStore(context, secretStore)
        val chat = openAiProvider.copy(apiKey = "chat-only-key")
        val dash = chat.copy(baseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1")
        val providers = listOf(chat, dash, googleOAuthProvider)
        fun sources(policy: ExecutionPolicy? = null) = voice.videoOnlineAsr(providers, policy).map { it.source }
        assertEquals(emptyList<String>(), sources())
        voice.update { it.copy(dashScopeVoice = it.dashScopeVoice.copy(workspaceId = "ws-test", region = "ap-southeast-1")) }
        assertEquals(listOf("dashscope"), sources())
        voice.setGeminiVoiceApiKey("dedicated-test-key")
        assertEquals(listOf("dashscope", "gemini"), sources())
        voice.setCloudAsrApiKey("whisper-test-key")
        assertEquals(listOf("whisper", "dashscope", "gemini"), sources())
        assertEquals(listOf("dashscope"), sources(ExecutionPolicy(allowedDomains = listOf("ws-test.ap-southeast-1.maas.aliyuncs.com"))))
        assertEquals(listOf("gemini"), sources(ExecutionPolicy(allowedDomains = listOf("generativelanguage.googleapis.com"))))
        assertTrue(sources(ExecutionPolicy(allowedDomains = emptyList())).isEmpty())
    }

    @Test
    fun appConfigSelectsCascadedAsrForNextCallAndReadsCanonicalMode() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false))
        val voice = app.amber.feature.voice.VoiceSettingsStore(context, secretStore)
        val control = AppConfigTool(context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        suspend fun set(mode: String) = runTool(control,
            """{"action":"set","domain":"voice_tts","key":"asrMode","value":"$mode"}""")
        for (mode in listOf("QWEN_AUDIO_4_ASR", "on_device_preferred", "Qwen_Audio_4_Asr", "gemini_transcribe_live", "qwen_audio_4_asr")) {
            val result = set(mode)
            assertEquals("ok", result.field("status"))
            assertEquals("next_call", result.field("effective"))
            assertEquals(mode.lowercase(), result.getValue("after").jsonObject.field("asrMode"))
            assertEquals(mode.uppercase(), app.amber.feature.voice.VoiceSettingsStore(context, secretStore).current.asrMode.name)
        }
        assertEquals("invalid_arguments", set("unknown").field("status"))
        val get = runTool(control, """{"action":"get","domain":"voice_tts","key":"asrMode"}""")
        assertEquals("qwen_audio_4_asr", get.field("value"))
    }

    @Test
    fun appConfigReadsPersistedValuesAndNeverProjectsProviderSecrets() = runBlocking {
        val key = "test-only-credential-p0"
        seed(app.amber.core.settings.Settings.dummy().copy(init = false,
            providers = listOf(openAiProvider.copy(apiKey = key))))
        val voice = app.amber.feature.voice.VoiceSettingsStore(context, secretStore)
        val control = AppConfigTool(context, settingsStore, voice, app.amber.feature.bot.SpecialistBotStore(), tools()).tool()
        suspend fun set(domain: String, key: String, value: String) =
            runTool(control, """{"action":"set","domain":"$domain","key":"$key","value":$value}""")
        val display = set("settings", "sendOnEnter", "true")
        assertEquals("ok", display.field("status"))
        assertTrue(settingsStore.settingsFlow.value.displaySetting.sendOnEnter)
        assertEquals("true", display["after"]!!.jsonObject["sendOnEnter"].toString())
        val modelId = openAiProvider.models.first().id
        assertEquals("ok", set("models", "voice", kotlinx.serialization.json.JsonPrimitive("$modelId").toString()).field("status"))
        assertEquals(modelId, settingsStore.settingsFlow.value.taskModels.voiceModelId)
        assertEquals("ok", set("models", "voiceReasoning", kotlinx.serialization.json.JsonPrimitive("low").toString()).field("status"))
        assertEquals("LOW", settingsStore.settingsFlow.value.taskModels.voice?.name)
        assertEquals("ok", set("voice_tts", "autoReadout", "false").field("status"))
        assertEquals("ok", set("voice_tts", "speakerPrivacy", "true").field("status"))
        val reloaded = app.amber.feature.voice.VoiceSettingsStore(context, secretStore).current
        assertTrue(!reloaded.autoReadout && reloaded.speakerPrivacy)
        assertEquals("unsupported", set("voice_tts", "silenceTimeout", "42").field("status"))
        assertEquals("invalid_arguments", set("settings", "fontSizeRatio", "10").field("status"))
        assertEquals("ok", set("settings", "enableAutoScroll", "false").field("status"))
        assertFalse(settingsStore.settingsFlow.value.displaySetting.enableAutoScroll)
        assertEquals("ok", set("memory", "maxItems", "23").field("status"))
        assertEquals(23, settingsStore.settingsFlow.value.agentRuntime.memoryRecall.maxItems)
        assertEquals("invalid_arguments", set("memory", "maxItems", "99").field("status"))
        assertEquals("ok", set("memory", "dreamMaxDailyRuns", "2").field("status"))
        assertEquals("ok", set("execution", "generationRetryMaxRetries", "3").field("status"))
        assertEquals(3, settingsStore.settingsFlow.value.agentRuntime.generationRetry.maxRetries)
        assertEquals("ok", set("extensions", "subAgentMaxConcurrentRuns", "3").field("status"))
        assertEquals("ok", set("voice_tts", "callInterruptMode", """"push_to_talk"""").field("status"))
        assertEquals("ok", set("voice_tts", "showLiveTranscriptInCall", "false").field("status"))
        assertEquals("ok", set("voice_tts", "customVocabulary", """"张三\n李四"""").field("status"))
        assertEquals(listOf("张三", "李四"), voice.current.customVocabulary)
        assertFalse(voice.current.showLiveTranscriptInCall)
        assertEquals("PUSH_TO_TALK", voice.current.callInterruptMode.name)
        assertEquals("ok", set("voice_tts", "callEngineMode", """"dashscope_realtime"""").field("status"))
        assertEquals("ok", set("voice_tts", "dashScopeModel", """"qwen-audio-4-live"""").field("status"))
        assertEquals("ok", set("voice_tts", "dashScopeVoice", """"free_voice_12"""").field("status"))
        assertEquals("ok", set("voice_tts", "dashScopeWorkspaceId", """"ws-123"""").field("status"))
        assertEquals("invalid_arguments", set("voice_tts", "dashScopeBaseUrl", """"proxy.test?key=test"""").field("status"))
        assertEquals("ok", set("voice_tts", "geminiLiveModel", """"gemini-live-duplex-1"""").field("status"))
        val restored = app.amber.feature.voice.VoiceSettingsStore(context, secretStore).current
        assertEquals("DASHSCOPE_REALTIME", restored.lastRealtimeEngineMode.name)
        assertEquals("free_voice_12", restored.dashScopeVoice.effectiveVoice)
        assertTrue(restored.dashScopeVoice.socketUrl().startsWith("wss://ws-123.cn-beijing."))
        assertEquals("DUPLEX", restored.geminiLiveModel.name)
        val provider = runTool(control, """{"action":"get","domain":"providers","id":"${openAiProvider.id}"}""")
        assertFalse(provider.toString().contains(key))
        assertEquals("true", provider["value"]!!.jsonObject["configured"].toString())
        assertEquals("unsupported", set("providers", "api_key", kotlinx.serialization.json.JsonPrimitive("ignored").toString()).field("status"))
        assertEquals("requires_user_action", set("permissions", "microphone", "true").field("status"))
    }

    private fun apiKeyDescriptor(providerId: Uuid) = SecretDescriptor("provider", providerId.toString(), "apiKey")

    // ------------------------------------------------------------------
    // provider_config_status
    // ------------------------------------------------------------------

    @Test
    fun `status reports has_api_key from secret ref without leaking key value`() = runBlocking {
        val key = "sk-real-secret-9876543210"
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(openAiProvider.copy(apiKey = key)),
            )
        )
        assertTrue(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), """{}""")
        val providerJson = result["providers"]!!.jsonArray.first()
        assertEquals(true, providerJson.jsonObject["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals("api.testopenai.example.com", providerJson.jsonObject["base_url_host"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1, providerJson.jsonObject["chat_model_count"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals(1, providerJson.jsonObject["image_model_count"]?.jsonPrimitive?.contentOrNull?.toInt())
        // iOS §6.2 契约：brand 与 auth_mode 必须输出（brand 仅 OpenAI-compatible 有概念）
        assertEquals("generic", providerJson.jsonObject["brand"]?.jsonPrimitive?.contentOrNull)
        assertEquals("api_key", providerJson.jsonObject["auth_mode"]?.jsonPrimitive?.contentOrNull)
        // 红线：result 永不含 key 明文 / apiKey 字段值
        val raw = result.toString()
        assertFalse(raw.contains(key))
        assertFalse(raw.contains("sk-real-secret"))
    }

    @Test
    fun `status reports no key and heals dangling chat model to auto`() = runBlocking {
        val danglingChatId = Uuid.random()
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(openAiProvider.copy(apiKey = "")),
                chatModelId = danglingChatId,
            )
        )
        // 悬空的 chatModelId 指向不存在的模型，读取管线自愈为“自动”哨兵
        settingsStore.settingsFlow.first { it.chatModelId == DEFAULT_AUTO_MODEL_ID }
        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), """{"provider_name_contains":"TestOpenAI"}""")
        val providerJson = result["providers"]!!.jsonArray.first().jsonObject
        assertEquals(false, providerJson["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        val issues = result["issues"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull.orEmpty() }
        assertTrue(issues.any { it.contains("has no API key") })
        val chatSlot = result["slots"]!!.jsonObject["chat"]!!.jsonObject
        assertEquals(DEFAULT_AUTO_MODEL_ID.toString(), chatSlot["model_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, chatSlot["resolved"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        // 自愈后悬空 id 不再以 issue 形式上报
        assertFalse(issues.any { it.contains("chat model id does not resolve") })
    }

    @Test
    fun `status has_api_key false when stored ciphertext cannot be decrypted`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val descriptor = apiKeyDescriptor(openAiProvider.id)
        // 模拟 Keystore 失效：密文条目存在但解密失败（密文损坏 / 密钥丢失）
        secretBackend.put(descriptor.key, "corrupted-ciphertext")
        assertTrue(secretStore.has(descriptor))
        val brokenStore = SecretStore(
            backend = secretBackend,
            cipher = object : SecretCipher {
                override fun encrypt(plaintext: String): String = "enc:$plaintext"
                override fun decrypt(stored: String): String? = null
            },
        )
        val result = runTool(
            createProviderConfigTools(
                settingsStore,
                brokenStore,
                providerCatalog,
                googleProvider,
                ProviderModelFetcher { emptyList() },
            )
                .first { it.name == TOOL_PROVIDER_CONFIG_STATUS },
            """{}""",
        )
        val providerJson = result["providers"]!!.jsonArray.first().jsonObject
        assertEquals(false, providerJson["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        // "has no API key" issue 随之正确出现
        val issues = result["issues"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull.orEmpty() }
        assertTrue(issues.any { it.contains("has no API key") })
    }

    @Test
    fun `status does not treat selected Gemini OAuth mode as a usable session`() = runBlocking {
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(googleOAuthProvider),
            )
        )
        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), "{\"provider_name_contains\":\"TestGeminiOAuth\"}")
        val providerJson = result["providers"]!!.jsonArray.first().jsonObject
        assertEquals(false, providerJson["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals(false, providerJson["auth_usable"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals("not_signed_in", providerJson["auth_status"]?.jsonPrimitive?.contentOrNull)
        val issues = result["issues"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull.orEmpty() }
        assertTrue(issues.any { it.contains("OAuth auth is not_signed_in") })
    }

    @Test
    fun `status reports Codex OAuth as not signed in when its token store is empty`() = runBlocking {
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(codexOAuthProvider),
            )
        )

        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), "{\"provider_name_contains\":\"TestCodexOAuth\"}")
        val providerJson = result["providers"]!!.jsonArray.first().jsonObject

        assertEquals(false, providerJson["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals(false, providerJson["auth_usable"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals("not_signed_in", providerJson["auth_status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(
            result["issues"]!!.jsonArray.any {
                it.jsonPrimitive.contentOrNull.orEmpty().contains("OAuth auth is not_signed_in")
            }
        )
    }

    @Test
    fun `expired Codex access token with refresh credential remains usable`() {
        val status = codexAuthStatus(
            OpenAICodexAuthTokens(
                accessToken = "expired-access-token",
                refreshToken = "refresh-token",
                expiresAtMillis = 1_000L,
            ),
            nowMillis = 2_000L,
        )

        assertEquals("token_expired", status.wireValue)
        assertTrue(status.usable)
    }

    @Test
    fun `refresh Gemini OAuth refuses before model catalog fetch when session is absent`() = runBlocking {
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(googleOAuthProvider),
            )
        )
        val refresh = createProviderConfigTools(settingsStore, secretStore, providerCatalog, googleProvider)
            .first { it.name == TOOL_PROVIDER_REFRESH_MODELS }
        val result = runTool(
            refresh,
            "{\"provider_name\":\"TestGeminiOAuth\",\"mode\":\"replace_chat\"}",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            result.toString(),
            false,
            result["models_modified"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
        )
        val error = result["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(
            error.contains(context.getString(R.string.setting_provider_page_gemini_oauth_session_missing))
        )
        assertEquals(
            listOf("gemini-3-pro-preview"),
            settingsStore.settingsFlow.value.providers.single().models.map { it.modelId },
        )
    }

    @Test
    fun `status result json never contains apiKey field name`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), """{"include_models":true}""")
        val raw = result.toString()
        assertFalse(raw.contains("apiKey"))
        assertFalse(raw.contains("sk-"))
        assertFalse(raw.contains("Authorization"))
    }

    @Test
    fun `status reports brand only for openai-compatible and auth_mode for every provider`() = runBlocking {
        val deepseek = openAiProvider.copy(
            id = Uuid.parse("1eeea727-0000-4000-8000-000000000002"),
            name = "TestDeepSeek",
            brand = OpenAIBrand.DEEPSEEK,
        )
        val google = ProviderSetting.Google(
            id = Uuid.parse("1eeea727-0000-4000-8000-000000000003"),
            name = "TestGoogle",
            enabled = true,
            apiKey = "",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
        )
        val claude = ProviderSetting.Claude(
            id = Uuid.parse("1eeea727-0000-4000-8000-000000000004"),
            name = "TestClaude",
            enabled = true,
            apiKey = "",
            baseUrl = "https://api.anthropic.com/v1",
        )
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(deepseek, google, claude)))
        val result = runTool(tool(TOOL_PROVIDER_CONFIG_STATUS), """{}""")
        val providers = result["providers"]!!.jsonArray.map { it.jsonObject }
        val deepseekJson = providers.first { it["name"]?.jsonPrimitive?.contentOrNull == "TestDeepSeek" }
        assertEquals("deepseek", deepseekJson["brand"]?.jsonPrimitive?.contentOrNull)
        assertEquals("api_key", deepseekJson["auth_mode"]?.jsonPrimitive?.contentOrNull)
        val googleJson = providers.first { it["name"]?.jsonPrimitive?.contentOrNull == "TestGoogle" }
        assertEquals(JsonNull, googleJson["brand"])
        assertEquals("api_key", googleJson["auth_mode"]?.jsonPrimitive?.contentOrNull)
        val claudeJson = providers.first { it["name"]?.jsonPrimitive?.contentOrNull == "TestClaude" }
        assertEquals(JsonNull, claudeJson["brand"])
        assertEquals("api_key", claudeJson["auth_mode"]?.jsonPrimitive?.contentOrNull)
    }

    // ------------------------------------------------------------------
    // provider_config_apply
    // ------------------------------------------------------------------

    @Test
    fun `apply writes key through SettingsAggregator into SecretStore`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val key = "sk-valid-key-abcdef123456"
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_id":"${openAiProvider.id}","api_key":"$key","enabled":true}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("updated", result["api_key_status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, result["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertTrue(result["changed_fields"]!!.jsonArray.any { it.jsonPrimitive.contentOrNull == "api_key" })
        // 写路径 = SettingsAggregator.update：明文进 SecretStore，DataStore 只留掩码 + reference
        assertTrue(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        val rehydrated = settingsStore.settingsFlow.value.providers.first().apiKeyValueForTest()
        assertEquals(key, rehydrated)
        // result 不含明文
        assertFalse(result.toString().contains(key))
    }

    @Test
    fun `apply denied by user writes nothing`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val key = "sk-valid-key-abcdef123456"
        val dispatcher = AgentToolDispatcher(
            json = Json { ignoreUnknownKeys = true },
            permissionDecisionResolver = PermissionDecisionResolver(),
        )
        val call = UIMessagePart.Tool(
            toolCallId = "call_apply_1",
            toolName = TOOL_PROVIDER_CONFIG_APPLY,
            input = """{"provider_id":"${openAiProvider.id}","api_key":"$key"}""",
            approvalState = ToolApprovalState.Denied("user said no"),
        )
        dispatcher.execute(
            tool = call,
            toolDef = tool(TOOL_PROVIDER_CONFIG_APPLY),
            autoApproveTools = false,
        )!!
        assertFalse(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        val provider = settingsStore.settingsFlow.value.providers.first()
        assertEquals("", provider.apiKeyValueForTest())
    }

    @Test
    fun `apply rejects non-https base_url without partial commit`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val key = "sk-valid-key-abcdef123456"
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_id":"${openAiProvider.id}","base_url":"http://evil.example.com/v1","api_key":"$key"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("https"))
        // 不部分提交：base_url 与 api_key 都未写入
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        assertEquals(openAiProvider.baseUrl, provider.baseUrl)
        assertEquals("", provider.apiKey)
        assertFalse(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
    }

    @Test
    fun `apply rejects base_url with embedded userinfo`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_id":"${openAiProvider.id}","base_url":"https://user:secret@evil.example.com/v1"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        assertEquals(openAiProvider.baseUrl, provider.baseUrl)
    }

    @Test
    fun `apply rejects placeholder and masked api keys`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        listOf(
            "sk-xxx",
            "sk-xxxx",
            "your_key",
            "your_api_key",
            "xxx",
            "sk-123",
            "••••1234",
            "••••",
            "<redacted>",
            "***",
            "******",
            "[REDACTED]",
            "__MASKED_BY_AMBERAGENT_BACKUP__",
            "********",
        ).forEach { placeholder ->
            val result = runTool(
                tool(TOOL_PROVIDER_CONFIG_APPLY),
                """{"provider_id":"${openAiProvider.id}","api_key":"$placeholder"}""",
            )
            assertEquals("placeholder $placeholder must be rejected", "failed", result["status"]?.jsonPrimitive?.contentOrNull)
            assertFalse(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        }
    }

    @Test
    fun `provider_config_apply credential arguments are withheld while pending and redacted when settled`() {
        val pendingCall = UIMessagePart.Tool(
            toolCallId = "call_pending",
            toolName = TOOL_PROVIDER_CONFIG_APPLY,
            input = """{"provider_id":"${openAiProvider.id}","api_key":"sk-live-secret-9999"}""",
            approvalState = ToolApprovalState.Pending,
        )
        val pendingMsg = app.amber.ai.ui.UIMessage(
            role = app.amber.ai.core.MessageRole.ASSISTANT,
            parts = listOf(pendingCall),
        )
        // Pending checkpoint withholds plaintext credential and marks Denied
        val withheldList = listOf(pendingMsg).withUnapprovedCredentialsWithheld()
        val withheldTool = withheldList.single().parts.single() as UIMessagePart.Tool
        assertFalse(withheldTool.input.contains("sk-live-secret-9999"))
        assertEquals("{}", withheldTool.input)
        assertTrue(withheldTool.approvalState is ToolApprovalState.Denied)

        // Settled call (executed or denied) redacts api_key to <redacted> while keeping provider_id
        val executedCall = pendingCall.copy(
            approvalState = ToolApprovalState.Approved,
            output = listOf(UIMessagePart.Text("""{"status":"ok"}""")),
        )
        val settledMsg = app.amber.ai.ui.UIMessage(
            role = app.amber.ai.core.MessageRole.ASSISTANT,
            parts = listOf(executedCall),
        )
        val redactedList = listOf(settledMsg).withSettledCredentialsRedacted()
        val redactedTool = redactedList.single().parts.single() as UIMessagePart.Tool
        assertFalse(redactedTool.input.contains("sk-live-secret-9999"))
        assertTrue(redactedTool.input.contains("<redacted>"))
        assertTrue(redactedTool.input.contains(openAiProvider.id.toString()))
    }

    @Test
    fun `apply empty api_key clears the stored key`() = runBlocking {
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(openAiProvider.copy(apiKey = "sk-valid-key-abcdef123456")),
            )
        )
        assertTrue(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_id":"${openAiProvider.id}","api_key":""}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("cleared", result["api_key_status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, result["has_api_key"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertFalse(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        assertEquals("", settingsStore.settingsFlow.value.providers.first().apiKeyValueForTest())
    }

    @Test
    fun `apply renames provider and reports changed fields in iOS order`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_id":"${openAiProvider.id}","name":"Renamed","base_url":"https://new.example.com/v1","use_response_api":true,"enabled":false}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        val changed = result["changed_fields"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }
        assertEquals(listOf("enabled", "name", "base_url", "use_response_api"), changed)
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        assertEquals("Renamed", provider.name)
        assertEquals("https://new.example.com/v1", provider.baseUrl)
        assertTrue(provider.useResponseApi)
        assertFalse(provider.enabled)
    }

    @Test
    fun `apply create_if_missing creates openai-compatible provider`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val key = "sk-new-provider-key-123456"
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_name":"BrandNew","base_url":"https://new.example.com/v1","api_key":"$key","create_if_missing":true}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        val created = settingsStore.settingsFlow.value.providers.first { it.name == "BrandNew" }
        assertTrue(created is ProviderSetting.OpenAI)
        assertEquals(OpenAIBrand.GENERIC, (created as ProviderSetting.OpenAI).brand)
        assertEquals("https://new.example.com/v1", created.baseUrl)
        assertEquals(key, created.apiKey)
        assertTrue(secretStore.has(apiKeyDescriptor(created.id)))
        assertFalse(result.toString().contains(key))
    }

    @Test
    fun `apply ambiguous name with create_if_missing returns candidates and writes nothing`() = runBlocking {
        val dupA = openAiProvider.copy(name = "Dup", id = Uuid.random())
        val dupB = openAiProvider.copy(name = "Dup", id = Uuid.random())
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(dupA, dupB)))
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_name":"Dup","create_if_missing":true,""" +
                """"base_url":"https://new.example.com/v1","api_key":"sk-new-key-123456"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("ambiguous"))
        assertEquals(2, result["candidates"]!!.jsonArray.size)
        // 未写入：provider 集合不变，也没有新建 provider
        assertEquals(2, settingsStore.settingsFlow.value.providers.size)
        assertFalse(secretBackend.keys().any { it.contains("provider/") })
    }

    @Test
    fun `apply name resolution prefers case-insensitive exact match over create_if_missing`() = runBlocking {
        // 大小写不敏感精确匹配优先：provider_name="openai" 精确命中 "OpenAI"，
        // 即使 create_if_missing=true 也绝不落入创建分支（也不会新建 provider）。
        val target = openAiProvider.copy(name = "OpenAI", id = Uuid.random())
        val other = openAiProvider.copy(name = "OpenAI2", id = Uuid.random())
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(target, other)))
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_name":"openai","create_if_missing":true,""" +
                """"base_url":"https://new.example.com/v1","api_key":"sk-new-key-123456"}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(target.id.toString(), result["provider_id"]?.jsonPrimitive?.contentOrNull)
        // 更新落在既有 "OpenAI" 上：未新建 "openai"
        assertEquals(2, settingsStore.settingsFlow.value.providers.size)
        assertFalse(settingsStore.settingsFlow.value.providers.any { it.name == "openai" })
        val updated = settingsStore.settingsFlow.value.providers.first { it.id == target.id } as ProviderSetting.OpenAI
        assertEquals("https://new.example.com/v1", updated.baseUrl)
        assertTrue(secretStore.has(apiKeyDescriptor(target.id)))
    }

    @Test
    fun `apply falls back to a unique substring match when no exact match exists`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        // "openai" 与 "TestOpenAI" 非精确同名，但子串唯一命中 → 仍允许写入（保持可用性）
        val result = runTool(
            tool(TOOL_PROVIDER_CONFIG_APPLY),
            """{"provider_name":"openai","enabled":false}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(openAiProvider.id.toString(), result["provider_id"]?.jsonPrimitive?.contentOrNull)
        assertFalse(settingsStore.settingsFlow.value.providers.first().enabled)
    }

    // ------------------------------------------------------------------
    // provider_refresh_models
    // ------------------------------------------------------------------

    @Test
    fun `queued apply preserves an unrelated settings change committed while it waited`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val barrier = settingsDataStore.pauseNextWrite()
        val unrelatedWriter = async {
            settingsStore.update { current -> current.copy(displaySetting = current.displaySetting.copy(userNickname = "Concurrent User")) }
        }
        withTimeout(5_000) { barrier.entered.await() }
        // Undispatched execution reaches the held write mutex after the real tool has read/prepared its input.
        val apply = async(start = CoroutineStart.UNDISPATCHED) {
            runTool(tool(TOOL_PROVIDER_CONFIG_APPLY), """{"provider_id":"${openAiProvider.id}","enabled":false}""")
        }
        barrier.release.complete(Unit)
        withTimeout(5_000) { unrelatedWriter.await() }

        val result = withTimeout(5_000) { apply.await() }

        val persisted = settingsStore.settingsFlow.value
        assertEquals("Concurrent User", persisted.displaySetting.userNickname)
        assertFalse(persisted.providers.single().enabled)
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `refresh merge keeps existing models and appends new ones`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val fetched = listOf(
            Model(modelId = "gpt-4o", displayName = "GPT-4o"),
            Model(modelId = "gpt-5", displayName = "GPT-5"),
            Model(modelId = "o3", displayName = "o3"),
        )
        val result = runTool(
            tool(TOOL_PROVIDER_REFRESH_MODELS, ProviderModelFetcher { fetched }),
            """{"provider_id":"${openAiProvider.id}","mode":"merge"}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(2, result["added"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals(2, result["kept"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals(4, result["total_models"]?.jsonPrimitive?.contentOrNull?.toInt())
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        val ids = provider.models.map { it.modelId }.toSet()
        assertEquals(setOf("gpt-4o", "gpt-image-2", "gpt-5", "o3"), ids)
        // IMAGE 模型仍保留
        assertTrue(provider.models.any { it.type == ModelType.IMAGE })
    }

    @Test
    fun `refresh 401 reports invalid key and never clears existing models`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val failing = ProviderModelFetcher {
            throw IllegalStateException("Failed to get models: 401 Unauthorized")
        }
        val result = runTool(
            tool(TOOL_PROVIDER_REFRESH_MODELS, failing),
            """{"provider_id":"${openAiProvider.id}"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("API key is invalid"))
        assertEquals(false, result["models_modified"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        assertEquals(openAiProvider.models.map { it.id }, provider.models.map { it.id })
    }

    @Test
    fun `refresh replace_chat replaces only chat models`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val fetched = listOf(Model(modelId = "gpt-5", displayName = "GPT-5"))
        val result = runTool(
            tool(TOOL_PROVIDER_REFRESH_MODELS, ProviderModelFetcher { fetched }),
            """{"provider_id":"${openAiProvider.id}","mode":"replace_chat"}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        val provider = settingsStore.settingsFlow.value.providers.first() as ProviderSetting.OpenAI
        assertEquals(listOf("gpt-5"), provider.models.filter { it.type == ModelType.CHAT }.map { it.modelId })
        assertTrue(provider.models.any { it.modelId == "gpt-image-2" && it.type == ModelType.IMAGE })
    }

    @Test
    fun `refresh reports provider-not-found when provider is deleted before the write`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        // 模拟并发删除：fetch 期间（resolve 之后、写事务之前）provider 被移除
        val deletingFetcher = ProviderModelFetcher {
            settingsStore.update { current ->
                current.copy(providers = current.providers.filterNot { it.id == openAiProvider.id })
            }
            listOf(Model(modelId = "gpt-5", displayName = "GPT-5"))
        }
        val result = runTool(
            tool(TOOL_PROVIDER_REFRESH_MODELS, deletingFetcher),
            """{"provider_id":"${openAiProvider.id}"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("provider not found"))
        assertEquals(false, result["written"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
    }

    @Test
    fun `refresh rejects a late catalog when the same provider endpoint changed`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fetcher = ProviderModelFetcher { requested ->
            assertEquals(openAiProvider.baseUrl, (requested as ProviderSetting.OpenAI).baseUrl)
            entered.complete(Unit)
            release.await()
            listOf(Model(modelId = "old-endpoint-model", displayName = "Old endpoint model"))
        }
        val refresh = async {
            runTool(tool(TOOL_PROVIDER_REFRESH_MODELS, fetcher), """{"provider_id":"${openAiProvider.id}"}""")
        }
        try {
            withTimeout(5_000) { entered.await() }
            settingsStore.update { current -> current.copy(providers = current.providers.map { provider ->
                if (provider.id == openAiProvider.id) {
                    (provider as ProviderSetting.OpenAI).copy(baseUrl = "https://new-endpoint.example.com/v1")
                } else provider
            }) }
        } finally {
            release.complete(Unit)
        }

        val result = withTimeout(5_000) { refresh.await() }

        val persisted = settingsStore.settingsFlow.value.providers.single() as ProviderSetting.OpenAI
        assertEquals("https://new-endpoint.example.com/v1", persisted.baseUrl)
        assertEquals(openAiProvider.models.map { it.id }, persisted.models.map { it.id })
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, result["written"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
    }

    @Test
    fun `refresh rejects a late catalog when the same provider secret changed`() = runBlocking {
        val oldKey = "sk-old-catalog-key-123456"
        val newKey = "sk-new-catalog-key-987654"
        seed(app.amber.core.settings.Settings.dummy().copy(
            init = false,
            providers = listOf(openAiProvider.copy(apiKey = oldKey)),
        ))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fetcher = ProviderModelFetcher { requested ->
            assertEquals(oldKey, (requested as ProviderSetting.OpenAI).apiKey)
            entered.complete(Unit)
            release.await()
            listOf(Model(modelId = "old-account-model", displayName = "Old account model"))
        }
        val refresh = async {
            runTool(tool(TOOL_PROVIDER_REFRESH_MODELS, fetcher), """{"provider_id":"${openAiProvider.id}"}""")
        }
        try {
            withTimeout(5_000) { entered.await() }
            settingsStore.update { current -> current.copy(providers = current.providers.map { provider ->
                if (provider.id == openAiProvider.id) {
                    (provider as ProviderSetting.OpenAI).copy(apiKey = newKey)
                } else provider
            }) }
        } finally {
            release.complete(Unit)
        }

        val result = withTimeout(5_000) { refresh.await() }

        val persisted = settingsStore.settingsFlow.value.providers.single() as ProviderSetting.OpenAI
        assertEquals(newKey, persisted.apiKey)
        assertTrue(secretStore.has(apiKeyDescriptor(openAiProvider.id)))
        assertEquals(openAiProvider.models.map { it.id }, persisted.models.map { it.id })
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, result["written"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertFalse(result.toString().contains(oldKey))
        assertFalse(result.toString().contains(newKey))
    }

    // ------------------------------------------------------------------
    // settings_set_model_slot
    // ------------------------------------------------------------------

    @Test
    fun `set_model_slot unique model_ref writes the slot`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val result = runTool(
            tool(TOOL_SETTINGS_SET_MODEL_SLOT),
            """{"slot":"chat","model_ref":"gpt-4o"}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("chat", result["slot"]?.jsonPrimitive?.contentOrNull)
        assertEquals("TestOpenAI", result["provider_name"]?.jsonPrimitive?.contentOrNull)
        val settings = settingsStore.settingsFlow.value
        assertEquals(openAiProvider.models.first().id, settings.chatModelId)
        assertEquals(openAiProvider.models.first().id.toString(), result["model_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `set_model_slot model_id writes the slot`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val modelId = openAiProvider.models.first().id
        val result = runTool(
            tool(TOOL_SETTINGS_SET_MODEL_SLOT),
            """{"slot":"title","model_id":"$modelId"}""",
        )
        assertEquals("ok", result["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals(modelId, settingsStore.settingsFlow.value.titleModelId)
    }

    @Test
    fun `set_model_slot ambiguous model_ref returns candidates and writes nothing`() = runBlocking {
        val other = ProviderSetting.OpenAI(
            id = Uuid.parse("1eeea727-0000-4000-8000-000000000002"),
            name = "OtherOpenAI",
            enabled = true,
            models = listOf(Model(modelId = "gpt-4o", displayName = "GPT-4o (Other)")),
            apiKey = "",
            baseUrl = "https://api.other.example.com/v1",
            brand = OpenAIBrand.GENERIC,
        )
        seed(
            app.amber.core.settings.Settings.dummy().copy(
                init = false,
                providers = listOf(openAiProvider, other),
                chatModelId = Uuid.parse("1eeea727-0000-4000-8000-000000000099"),
            )
        )
        val result = runTool(
            tool(TOOL_SETTINGS_SET_MODEL_SLOT),
            """{"slot":"chat","model_ref":"gpt-4o"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["candidates"]!!.jsonArray.size >= 2)
        // 未写入
        assertFalse(
            settingsStore.settingsFlow.value.providers.flatMap { it.models }
                .any { it.id == settingsStore.settingsFlow.value.chatModelId && it.modelId == "gpt-4o" }
        )
    }

    @Test
    fun `set_model_slot rejects type mismatch`() = runBlocking {
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(openAiProvider)))
        val imageModel = openAiProvider.models.first { it.type == ModelType.IMAGE }
        val result = runTool(
            tool(TOOL_SETTINGS_SET_MODEL_SLOT),
            """{"slot":"chat","model_ref":"gpt-image-2"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("CHAT model"))
        assertTrue(settingsStore.settingsFlow.value.chatModelId != imageModel.id)
    }

    @Test
    fun `set_model_slot rejects disabled uuid and override references`() = runBlocking {
        val disabled = openAiProvider.copy(enabled = false)
        val model = openAiProvider.models.first()
        for (source in listOf(disabled, openAiProvider.copy(models = listOf(model.copy(providerOverwrite = disabled))))) {
            seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(source)))
            val before = settingsStore.settingsFlow.value
            for (args in listOf("""{"slot":"compress","model_id":"${model.id}"}""", """{"slot":"ocr","model_ref":"gpt-4o"}""")) {
                val result = runTool(tool(TOOL_SETTINGS_SET_MODEL_SLOT), args)
                assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
            }
            assertEquals(before.compressModelId, settingsStore.settingsFlow.value.compressModelId)
            assertEquals(before.ocrModelId, settingsStore.settingsFlow.value.ocrModelId)
        }
    }

    @Test
    fun `set_model_slot ignores disabled providers for model_ref`() = runBlocking {
        val disabled = openAiProvider.copy(enabled = false)
        seed(app.amber.core.settings.Settings.dummy().copy(init = false, providers = listOf(disabled)))
        val result = runTool(
            tool(TOOL_SETTINGS_SET_MODEL_SLOT),
            """{"slot":"chat","model_ref":"gpt-4o"}""",
        )
        assertEquals("failed", result["status"]?.jsonPrimitive?.contentOrNull)
        assertTrue(result["error"]!!.jsonPrimitive.contentOrNull.orEmpty().contains("no enabled provider model matches"))
    }

    // ------------------------------------------------------------------
    // 工具集隔离 / 注册元数据 / tool_search 发现
    // ------------------------------------------------------------------

    @Test
    fun `subagent tool sets never include provider config tools`() {
        val providerToolNames = PROVIDER_CONFIG_TOOL_NAMES
        SubAgentDefinitions.builtIns.forEach { definition ->
            assertTrue(
                "${definition.id} allowlist must not include provider config tools",
                providerToolNames.none { it in definition.toolAllowlist },
            )
        }
        assertTrue(
            "dynamic subagent default tools must not include provider config tools",
            SubAgentValidator.defaultDynamicReadOnlyTools.none { it in providerToolNames },
        )
    }

    @Test
    fun `minimal tool profile filters out provider config write tools`() {
        // ChatService.createRunTools 现在把四把 provider 配置工具也送进
        // ToolProfileFilter：MINIMAL profile 下 effectiveRegistry 不得含
        // provider_config_apply 等写工具。
        val filtered = ToolProfileFilter.filter(tools(), MainAgentToolProfile.MINIMAL).tools
        assertTrue(filtered.none { it.name in PROVIDER_CONFIG_TOOL_NAMES })
        assertNull(ToolRegistry.from(filtered).metadataFor(TOOL_PROVIDER_CONFIG_APPLY))
    }

    @Test
    fun `registry metadata pins effect class risk and capability`() = runBlocking {
        val registry = ToolRegistry.from(tools())
        val apply = registry.metadataFor(TOOL_PROVIDER_CONFIG_APPLY)!!
        assertEquals(ToolEffectClass.NON_IDEMPOTENT_WRITE, apply.effectClass)
        assertEquals(ToolRisk.High, apply.risk)
        assertTrue(apply.mutates)
        assertTrue(apply.needsApproval)
        assertFalse(apply.autoApprovable)
        assertEquals(Capability.PROVIDER_CONFIG, apply.capability)

        val refresh = registry.metadataFor(TOOL_PROVIDER_REFRESH_MODELS)!!
        assertEquals(ToolEffectClass.IDEMPOTENT_WRITE, refresh.effectClass)
        assertEquals(ToolRisk.High, refresh.risk)
        assertTrue(refresh.mutates)
        assertTrue(refresh.needsApproval)
        assertEquals(Capability.PROVIDER_CONFIG, refresh.capability)

        val setSlot = registry.metadataFor(TOOL_SETTINGS_SET_MODEL_SLOT)!!
        assertEquals(ToolEffectClass.IDEMPOTENT_WRITE, setSlot.effectClass)
        assertEquals(ToolRisk.High, setSlot.risk)
        assertTrue(setSlot.needsApproval)
        assertEquals(Capability.PROVIDER_CONFIG, setSlot.capability)

        val status = registry.metadataFor(TOOL_PROVIDER_CONFIG_STATUS)!!
        assertEquals(ToolEffectClass.READ_ONLY, status.effectClass)
        assertEquals(ToolRisk.Normal, status.risk)
        assertFalse(status.mutates)
        assertFalse(status.needsApproval)
        assertTrue(status.autoApprovable)
        assertNull(status.capability)
    }

    @Test
    fun `apply resolves to ask approval even with plain auto-approve on`() = runBlocking {
        val resolver = PermissionDecisionResolver()
        val applyTool = tool(TOOL_PROVIDER_CONFIG_APPLY)
        val call = UIMessagePart.Tool(
            toolCallId = "call_apply_ask",
            toolName = TOOL_PROVIDER_CONFIG_APPLY,
            input = """{"provider_id":"${openAiProvider.id}","api_key":"sk-valid-key-abcdef123456"}""",
            approvalState = ToolApprovalState.Auto,
        )
        val decision = resolver.resolve(
            toolDef = applyTool,
            tool = call,
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
        )
        assertEquals(PermissionDecisionAction.ASK, decision.action)
    }

    @Test
    fun `tool search discovers provider config tools by chinese aliases`() = runBlocking {
        val registry = ToolRegistry.from(tools())
        val index = ToolSearchIndex(registry)
        val payload = index.searchPayload("配置提供商", null, 10)
        val expanded = payload["expanded_tools"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }
        assertTrue(expanded.contains(TOOL_PROVIDER_CONFIG_STATUS))
        assertTrue(expanded.contains(TOOL_PROVIDER_CONFIG_APPLY))
        val keyPayload = index.searchPayload("API Key", null, 10)
        val keyExpanded = keyPayload["expanded_tools"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }
        assertTrue(keyExpanded.contains(TOOL_PROVIDER_CONFIG_APPLY))
        val slotPayload = index.searchPayload("默认模型", null, 10)
        assertTrue(slotPayload["expanded_tools"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }.contains(TOOL_SETTINGS_SET_MODEL_SLOT))
        val refreshPayload = index.searchPayload("刷新模型列表", null, 10)
        assertTrue(refreshPayload["expanded_tools"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }.contains(TOOL_PROVIDER_REFRESH_MODELS))
    }
}

/** 测试专用：读取 rehydrate 后的 apiKey（仅断言用，不进入任何 tool result）。 */
private fun ProviderSetting.apiKeyValueForTest(): String = when (this) {
    is ProviderSetting.OpenAI -> apiKey
    is ProviderSetting.Google -> apiKey
    is ProviderSetting.Claude -> apiKey
}

/** Transparent real DataStore adapter; one test may hold an existing write before the next tool queues. */
private class PausingSettingsDataStore(
    private val delegate: DataStore<Preferences>,
) : DataStore<Preferences> by delegate {
    class WriteBarrier {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private val nextWrite = AtomicReference<WriteBarrier?>()

    fun pauseNextWrite(): WriteBarrier = WriteBarrier().also {
        check(nextWrite.compareAndSet(null, it))
    }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        nextWrite.getAndSet(null)?.let { barrier ->
            barrier.entered.complete(Unit)
            barrier.release.await()
        }
        return delegate.updateData(transform)
    }
}
