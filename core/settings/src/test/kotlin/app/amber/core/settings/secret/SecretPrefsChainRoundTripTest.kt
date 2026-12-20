package app.amber.core.settings.prefs

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.Model
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.ai.provider.CustomHeader
import app.amber.core.ai.mcp.McpCommonOptions
import app.amber.core.ai.mcp.McpOAuthState
import app.amber.core.ai.mcp.McpServerConfig
import app.amber.core.agent.utils.JsonInstant
import app.amber.core.infra.AppScope
import app.amber.core.infra.PreferencesKeys
import app.amber.core.settings.Settings
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.DisplaySetting
import app.amber.core.settings.DEFAULT_AMBER_SYSTEM_PROMPT
import app.amber.core.settings.DEFAULT_AGENT_SOUL_MARKDOWN
import app.amber.core.settings.PREVIOUS_DEFAULT_AMBER_SYSTEM_PROMPT
import app.amber.core.settings.PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN
import app.amber.core.settings.secret.SecretDescriptor
import app.amber.core.settings.secret.SecretRedactor
import app.amber.core.settings.secret.SecretReference
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SettingsSecretMigrator
import app.amber.core.settings.secret.inMemoryBackend
import app.amber.core.settings.secret.fakeSecretStore
import app.amber.core.settings.ssh.SshProfileStore
import app.amber.feature.terminal.SshAuthMethod
import app.amber.feature.terminal.SshProfile
import app.amber.search.SearchCommonOptions
import androidx.datastore.core.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import java.io.File

/**
 * P1-01: 真实设置保存/读取链路 round-trip（Robolectric）。
 * - 保存边界（ProviderPrefs.writeTo / SettingsAggregator.writeSettings）redaction：
 *   DataStore 里只有掩码 + reference，无明文。
 * - 读取边界（readFrom）rehydration：业务/UI 拿到的是完整运行时值。
 * - orphan 回收：删除配置后只删确认无引用的 secret。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SecretPrefsChainRoundTripTest {
    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var secretStore: SecretStore
    private lateinit var secretRedactor: SecretRedactor
    private lateinit var scope: AppScope
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        context = RuntimeEnvironment.getApplication()
        tempDir = File(context.cacheDir, "secret-prefs-chain-${System.nanoTime()}").apply { mkdirs() }
        dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        ) {
            File(tempDir, "settings.preferences_pb")
        }
        secretStore = fakeSecretStore()
        secretRedactor = SecretRedactor(secretStore)
        scope = AppScope()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    /**
     * Main uses the test dispatcher so the collector can release its write lock
     * even while a test is runBlocking on Robolectric's paused SDK Main thread.
     * Wait for the requested state without polling or assuming publication means
     * that an Android Looper continuation has already run.
     */
    private suspend fun <T> StateFlow<T>.awaitUntil(
        timeoutMs: Long = 5_000,
        predicate: (T) -> Boolean,
    ): T = withTimeout(timeoutMs) { first(predicate) }

    // ---------------- SettingsAggregator（生产保存路径） ----------------

    private fun buildAggregator(): SettingsAggregator = SettingsAggregator(
        dataStore = dataStore,
        uiPrefs = UIPrefs(dataStore, scope),
        searchPrefs = SearchPrefs(dataStore, scope, secretStore),
        agentPrefs = AgentPrefs(dataStore, scope),
        providerPrefs = ProviderPrefs(dataStore, scope, secretStore),
        chatPrefs = ChatPrefs(dataStore, scope, secretStore),
        extensionPrefs = ExtensionPrefs(dataStore, scope, secretStore),
        scope = scope,
        secretRedactor = secretRedactor,
    )

    @Test
    fun magpieVaultFailureDoesNotWritePlaintext() = runBlocking {
        secretStore = SecretStore(inMemoryBackend(), object : SecretCipher by CountingCipher() {
            override fun encrypt(plaintext: String): String = error("vault unavailable")
        })
        secretRedactor = SecretRedactor(secretStore)
        val store = buildAggregator()
        store.settingsFlow.awaitUntil { !it.init }
        val provider = ProviderSetting.OpenAI(apiKey = "test-gateway-key", baseUrl = "https://gateway.example/v1")
        val failure = runCatching {
            store.update { it.copy(
                providers = listOf(provider),
                magpieRoutes = mapOf(provider.id.toString() to MagpieRoute(publicTunnelURL = provider.baseUrl)),
            ) }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertNull(dataStore.data.first()[PreferencesKeys.PROVIDERS])
        assertNull(dataStore.data.first()[PreferencesKeys.MAGPIE_ROUTES])
    }

    @Test
    fun hiddenModelsRoundTripAndFollowModelAndProviderDeletion() = runBlocking {
        val store = buildAggregator()
        store.settingsFlow.awaitUntil { !it.init }
        assertTrue(store.settingsFlow.value.hiddenModelIds.isEmpty())
        val first = Model(modelId = "group/first")
        val second = Model(modelId = "auto/second")
        val provider = ProviderSetting.OpenAI(models = listOf(first, second))
        val id = provider.id.toString()
        val hidden = mapOf(id to setOf(first.modelId, second.modelId))
        store.update { it.copy(providers = listOf(provider), hiddenModelIds = hidden) }
        assertEquals(hidden, store.settingsFlow.value.hiddenModelIds)
        assertEquals(hidden, ProviderPrefs(dataStore, scope, secretStore).readFrom(dataStore.data.first()).hiddenModelIds)
        store.update { it.copy(providers = listOf(provider.copy(models = listOf(second)))) }
        assertEquals(mapOf(id to setOf(second.modelId)), store.settingsFlow.value.hiddenModelIds)
        store.update { it.copy(providers = emptyList()) }
        assertTrue(store.settingsFlow.value.hiddenModelIds.isEmpty())
        assertNull(dataStore.data.first()[PreferencesKeys.HIDDEN_MODEL_IDS])
    }

    @Test
    fun magpieRoutesFollowProviderAndKeepKeyInSecretStore() = runBlocking {
        val store = buildAggregator()
        store.settingsFlow.awaitUntil { !it.init }
        val key = "test-gateway-key"
        val route = MagpieRoute(lanPrimaryURL = "http://mini.local:3425", publicTunnelURL = "https://example.org")
            .normalized(key)
        val provider = ProviderSetting.OpenAI(apiKey = key, baseUrl = route.baseUrl)
        val routes = mapOf(provider.id.toString() to route)
        store.update { it.copy(providers = listOf(provider), magpieRoutes = routes) }
        val raw = dataStore.data.first()
        assertFalse(raw[PreferencesKeys.MAGPIE_ROUTES]!!.contains(key))
        assertFalse(raw[PreferencesKeys.PROVIDERS]!!.contains(key))
        assertEquals(routes, store.settingsFlow.value.magpieRoutes)
        assertEquals(key, (store.settingsFlow.value.providers.single() as ProviderSetting.OpenAI).apiKey)
        store.update { it.copy(providers = emptyList()) }
        assertNull(dataStore.data.first()[PreferencesKeys.MAGPIE_ROUTES])
        assertTrue(store.settingsFlow.value.magpieRoutes.isEmpty())
    }

    @Test
    fun `SettingsAggregator save keeps DataStore plaintext-free and rehydrates for business`() = runBlocking {
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }
        val provider = ProviderSetting.OpenAI(apiKey = "sk-agg-chain-44")
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(headers = listOf("Authorization" to "Bearer agg-mcp-token")),
        )

        aggregator.update(
            Settings(
                providers = listOf(provider),
                mcpServers = listOf(server),
            )
        )

        val providersPersisted = dataStore.data.first()[PreferencesKeys.PROVIDERS]!!
        assertFalse("DataStore providers must not contain plaintext", providersPersisted.contains("sk-agg-chain-44"))
        val mcpPersisted = dataStore.data.first()[PreferencesKeys.MCP_SERVERS]!!
        assertFalse("DataStore MCP must not contain plaintext", mcpPersisted.contains("agg-mcp-token"))

        // 业务使用边界：settingsFlow 读取时按需 rehydrate
        val rehydrated = aggregator.settingsFlow.awaitUntil {
            !it.init &&
                it.providers.firstOrNull()?.let { p -> (p as ProviderSetting.OpenAI).apiKey } == "sk-agg-chain-44"
        }
        assertEquals("sk-agg-chain-44", (rehydrated.providers.first() as ProviderSetting.OpenAI).apiKey)
        assertEquals(
            "Bearer agg-mcp-token",
            rehydrated.mcpServers.first().commonOptions.headers.single().second,
        )
    }

    @Test
    fun `SettingsAggregator write round trips removed display controls as canonical values`() = runBlocking {
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }

        aggregator.update(
            Settings(
                displaySetting = DisplaySetting(
                    autoCloseThinking = false,
                    enableLatexRendering = false,
                    sendOnEnter = true,
                ),
            )
        )

        val persisted = JsonInstant.decodeFromString<DisplaySetting>(
            dataStore.data.first()[PreferencesKeys.DISPLAY_SETTING]!!,
        )
        assertTrue(persisted.autoCloseThinking)
        assertTrue(persisted.enableLatexRendering)
        assertTrue("unrelated display settings must survive normalization", persisted.sendOnEnter)

        val loaded = aggregator.settingsFlow.awaitUntil {
            !it.init && it.displaySetting.sendOnEnter
        }
        assertTrue(loaded.displaySetting.autoCloseThinking)
        assertTrue(loaded.displaySetting.enableLatexRendering)
    }

    @Test
    fun `unchanged credentials are not re-encrypted while another setting changes`() = runBlocking {
        val countingCipher = CountingCipher()
        secretStore = SecretStore(inMemoryBackend(), countingCipher)
        secretRedactor = SecretRedactor(secretStore)
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }

        val provider = ProviderSetting.OpenAI(apiKey = "sk-unchanged-credential-11")
        aggregator.update(Settings(providers = listOf(provider)))
        val afterProviderSave = countingCipher.encryptCalls
        assertTrue("initial credential must be encrypted", afterProviderSave > 0)

        val persisted = aggregator.settingsFlow.awaitUntil {
            !it.init && it.providers.firstOrNull()?.id == provider.id
        }
        aggregator.update(persisted.copy(systemPrompt = "changed without credential edit"))

        assertEquals(
            "a non-secret setting change must not re-encrypt unchanged credentials",
            afterProviderSave,
            countingCipher.encryptCalls,
        )
        val afterNonSecretSave = aggregator.settingsFlow.awaitUntil {
            !it.init && it.systemPrompt == "changed without credential edit"
        }
        assertEquals(
            "sk-unchanged-credential-11",
            (afterNonSecretSave.providers.single() as ProviderSetting.OpenAI).apiKey,
        )

        aggregator.update(
            afterNonSecretSave.copy(
                providers = listOf(provider.copy(apiKey = "sk-changed-credential-22")),
            )
        )
        assertTrue(
            "an actual credential change must still be encrypted",
            countingCipher.encryptCalls > afterProviderSave,
        )
        val afterCredentialSave = aggregator.settingsFlow.awaitUntil {
            !it.init &&
                (it.providers.single() as ProviderSetting.OpenAI).apiKey == "sk-changed-credential-22"
        }
        assertEquals(
            "sk-changed-credential-22",
            (afterCredentialSave.providers.single() as ProviderSetting.OpenAI).apiKey,
        )
    }

    @Test
    fun `saved factory prompts upgrade on read and persist with the next settings update`() = runBlocking {
        dataStore.edit { prefs ->
            prefs[PreferencesKeys.AMBER_SYSTEM_PROMPT] = PREVIOUS_DEFAULT_AMBER_SYSTEM_PROMPT
            prefs[PreferencesKeys.AGENT_RUNTIME] = JsonInstant.encodeToString(
                AgentRuntimeSetting(agentSoulMarkdown = PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN),
            )
        }
        val aggregator = buildAggregator()
        val loaded = aggregator.settingsFlow.awaitUntil { !it.init }
        assertEquals(DEFAULT_AMBER_SYSTEM_PROMPT, loaded.systemPrompt)
        assertEquals(DEFAULT_AGENT_SOUL_MARKDOWN, loaded.agentRuntime.agentSoulMarkdown)

        aggregator.update { it.copy(contextMessageSize = 321) }

        val persisted = dataStore.data.first()
        assertEquals(DEFAULT_AMBER_SYSTEM_PROMPT, persisted[PreferencesKeys.AMBER_SYSTEM_PROMPT])
        assertEquals(
            DEFAULT_AGENT_SOUL_MARKDOWN,
            JsonInstant.decodeFromString<AgentRuntimeSetting>(persisted[PreferencesKeys.AGENT_RUNTIME]!!)
                .agentSoulMarkdown,
        )
        assertEquals(321, persisted[PreferencesKeys.AMBER_CONTEXT_MESSAGE_SIZE])
    }

    @Test
    fun `custom system and deliberately empty soul survive reading and saving`() = runBlocking {
        val customPrompt = "My task-specific instructions.\n  Preserve this formatting.\n"
        dataStore.edit { prefs ->
            prefs[PreferencesKeys.AMBER_SYSTEM_PROMPT] = customPrompt
            prefs[PreferencesKeys.AGENT_RUNTIME] = JsonInstant.encodeToString(
                AgentRuntimeSetting(agentSoulMarkdown = ""),
            )
        }
        val aggregator = buildAggregator()
        val loaded = aggregator.settingsFlow.awaitUntil { !it.init }
        assertEquals(customPrompt, loaded.systemPrompt)
        assertEquals("", loaded.agentRuntime.agentSoulMarkdown)

        aggregator.update { it.copy(contextMessageSize = 123) }

        val persisted = dataStore.data.first()
        assertEquals(customPrompt, persisted[PreferencesKeys.AMBER_SYSTEM_PROMPT])
        assertEquals(
            "",
            JsonInstant.decodeFromString<AgentRuntimeSetting>(persisted[PreferencesKeys.AGENT_RUNTIME]!!)
                .agentSoulMarkdown,
        )
    }

    @Test
    fun `consecutive transforms preserve the persisted snapshot and clamp values`() = runBlocking {
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }

        aggregator.update(Settings(systemPrompt = "first update"))
        aggregator.update { current -> current.copy(contextMessageSize = 321) }
        aggregator.update { current -> current.copy(systemPrompt = "second update") }

        val persisted = dataStore.data.first()
        assertEquals("second update", persisted[PreferencesKeys.AMBER_SYSTEM_PROMPT])
        assertEquals(321, persisted[PreferencesKeys.AMBER_CONTEXT_MESSAGE_SIZE])

        val current = aggregator.settingsFlow.awaitUntil {
            !it.init && it.systemPrompt == "second update" && it.contextMessageSize == 321
        }
        aggregator.update(
            current.copy(searchCommonOptions = SearchCommonOptions(resultSize = 999))
        )
        val clamped = dataStore.data.first()[PreferencesKeys.SEARCH_COMMON]
        assertEquals(
            30,
            clamped?.let { JsonInstant.decodeFromString<SearchCommonOptions>(it).resultSize } ?: -1,
        )
    }

    @Test
    fun `clearing a provider key reclaims its orphan secret through the real save path`() = runBlocking {
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }
        val provider = ProviderSetting.OpenAI(apiKey = "sk-orphan-chain-55")

        aggregator.update(Settings(providers = listOf(provider)))
        val descriptor = SecretDescriptor("provider", provider.id.toString(), "apiKey")
        assertEquals("sk-orphan-chain-55", secretStore.read(descriptor))

        // 用户清空 key → 保存 → secret 无引用 → 回收
        aggregator.update(Settings(providers = listOf(provider.copy(apiKey = ""))))
        assertNull("orphan secret must be reclaimed after ref removal", secretStore.read(descriptor))
    }

    @Test
    fun `unrelated save preserves an unreadable credential until it can be read again`() = runBlocking {
        val cipher = TemporarilyUnreadableCipher()
        secretStore = SecretStore(inMemoryBackend(), cipher)
        secretRedactor = SecretRedactor(secretStore)
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }
        val provider = ProviderSetting.OpenAI(apiKey = "sk-retain-on-read-failure")
        val descriptor = SecretDescriptor("provider", provider.id.toString(), "apiKey")
        val server = McpServerConfig.StreamableHTTPServer(
            url = "https://mcp.example.test?token=keep-query-secret",
            commonOptions = McpCommonOptions(
                headers = listOf("Authorization" to "Bearer keep-header-secret"),
                oauth = McpOAuthState(
                    accessToken = "keep-access-token",
                    tokenEndpoint = "https://auth.example.test/token?client_secret=keep-endpoint-secret",
                ),
            ),
        )
        aggregator.update(Settings(
            providers = listOf(provider),
            customHeaders = listOf(CustomHeader("Authorization", "Bearer keep-custom-header")),
            mcpServers = listOf(server),
        ))
        val references = secretRedactor.readRefs(dataStore.data.first())
        val credentials = references.values.associate { it.descriptor() to secretStore.read(it.descriptor()) }
        assertTrue(descriptor in credentials)

        cipher.readable = false
        aggregator.update { it.copy(developerMode = !it.developerMode) }
        cipher.readable = true

        credentials.forEach { (key, value) ->
            assertEquals("An unrelated save must retain unreadable ciphertext for ${key.key}", value, secretStore.read(key))
        }
        assertEquals(references, secretRedactor.readRefs(dataStore.data.first()))
        aggregator.update { it.copy(developerMode = !it.developerMode) }
        assertEquals("sk-retain-on-read-failure", (aggregator.settingsFlow.value.providers.single() as ProviderSetting.OpenAI).apiKey)

        aggregator.update { it.copy(providers = emptyList()) }
        assertNull("Removing the owner must still remove its credential", secretStore.read(descriptor))
    }

    @Test
    fun `settings update preserves SSH profile credentials while reclaiming settings orphans`() = runBlocking {
        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }
        val sshStore = SshProfileStore(dataStore, secretStore)
        val sshProfile = SshProfile(
            id = "server-1",
            name = "Server 1",
            host = "example.com",
            username = "alice",
            authMethod = SshAuthMethod.PASSWORD,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )
        sshStore.save(sshProfile, password = "ssh-password")
        val storedSshProfile = sshStore.snapshot().profiles.single()
        val provider = ProviderSetting.OpenAI(apiKey = "sk-settings-orphan-66")
        val providerSecret = SecretDescriptor("provider", provider.id.toString(), "apiKey")

        aggregator.update(Settings(providers = listOf(provider)))
        assertEquals("ssh-password", sshStore.readCredentials(storedSshProfile).password)
        assertEquals("sk-settings-orphan-66", secretStore.read(providerSecret))

        aggregator.update(Settings(providers = listOf(provider.copy(apiKey = ""))))

        assertNull("settings-owned orphan must be reclaimed", secretStore.read(providerSecret))
        assertEquals("ssh-password", sshStore.readCredentials(sshStore.snapshot().profiles.single()).password)
        assertEquals("server-1", sshStore.snapshot().defaultProfileId)
    }

    @Test
    fun `direct settings update preserves legacy refs and secrets while migration is pending`() = runBlocking {
        val oldId = kotlin.uuid.Uuid.random()
        val descriptor = SecretDescriptor("assistant", oldId.toString(), "customHeader:Authorization")
        val reference = SecretReference(
            scope = descriptor.scope,
            ownerId = descriptor.ownerId,
            fieldName = descriptor.fieldName,
            mask = SecretRedactor.MASK_STRING,
        )
        secretStore.update(descriptor, "Bearer legacy-secret")
        dataStore.edit {
            it[PreferencesKeys.AMBER_PROFILE] = "{broken"
            it[PreferencesKeys.LEGACY_ASSISTANTS] = "[]"
            secretRedactor.writeRefs(it, mapOf(descriptor.key to reference))
        }

        val migrator = SettingsSecretMigrator(dataStore, secretStore, secretRedactor)
        assertEquals(SettingsSecretMigrator.MIGRATION_FAILED, migrator.migrateIfNeeded())

        val aggregator = buildAggregator()
        aggregator.settingsFlow.awaitUntil { !it.init }
        aggregator.update(Settings(systemPrompt = "updated while retrying"))

        val persisted = dataStore.data.first()
        assertEquals("{broken", persisted[PreferencesKeys.AMBER_PROFILE])
        assertEquals("[]", persisted[PreferencesKeys.LEGACY_ASSISTANTS])
        assertEquals(reference, secretRedactor.readRefs(persisted)[descriptor.key])
        assertEquals("Bearer legacy-secret", secretStore.read(descriptor))
        assertEquals("updated while retrying", persisted[PreferencesKeys.AMBER_SYSTEM_PROMPT])
    }

    private class CountingCipher : SecretCipher {
        var encryptCalls: Int = 0

        override fun encrypt(plaintext: String): String {
            encryptCalls += 1
            return "enc:$encryptCalls:$plaintext"
        }

        override fun decrypt(stored: String): String = stored.substringAfter(":").substringAfter(":")
    }

    private class TemporarilyUnreadableCipher : SecretCipher {
        var readable: Boolean = true

        override fun encrypt(plaintext: String): String = "enc:$plaintext"

        override fun decrypt(stored: String): String? =
            stored.removePrefix("enc:").takeIf { readable }
    }
}
