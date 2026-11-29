package app.amber.feature.macgateway

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.dialogueHostSource
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import app.amber.core.utils.ChatSendTransitionTracker
import app.amber.feature.ui.components.ai.CLOUD_MODEL_LOADING_LABEL
import app.amber.feature.ui.components.ai.CLOUD_MODEL_UNCONFIGURED_LABEL
import app.amber.feature.ui.components.ai.MAC_MODEL_READONLY_LABEL
import app.amber.feature.ui.components.ai.resolveComposerModelButtonLabel
import app.amber.feature.ui.components.message.resolveAgentPersonaDisplayName
import app.amber.feature.ui.pages.chat.resolveComposerPlaceholder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

class UnifiedCloudDialogueUxTest {

    @Test
    fun `assistant display name formats local cloud and mac attribution`() {
        assertEquals("amber", resolveAgentPersonaDisplayName(isDefault = true, displayName = "赵匡胤"))
        assertEquals("amber·云端", resolveAgentPersonaDisplayName(isDefault = true, displayName = "赵匡胤", hostSource = "cloud"))
        assertEquals("amber·Mac", resolveAgentPersonaDisplayName(isDefault = true, displayName = "赵匡胤", hostSource = "mac"))

        assertEquals("赵匡胤", resolveAgentPersonaDisplayName(isDefault = false, displayName = "赵匡胤"))
        assertEquals("赵匡胤·云端", resolveAgentPersonaDisplayName(isDefault = false, displayName = "赵匡胤", hostSource = "cloud"))
        assertEquals("赵匡胤·Mac", resolveAgentPersonaDisplayName(isDefault = false, displayName = "赵匡胤", hostSource = "mac"))
    }

    @Test
    fun `dialogue host source annotation survives json round trip`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("来自云端")),
            annotations = listOf(UIMessageAnnotation.DialogueHostSource("cloud")),
        )
        val encoded = Json.encodeToString(UIMessage.serializer(), message)
        val decoded = Json.decodeFromString(UIMessage.serializer(), encoded)
        assertEquals("cloud", decoded.dialogueHostSource)

        val macMessage = message.copy(annotations = listOf(UIMessageAnnotation.DialogueHostSource("MAC")))
        assertEquals("mac", macMessage.dialogueHostSource)

        val localMessage = message.copy(annotations = emptyList())
        assertNull(localMessage.dialogueHostSource)
    }

    @Test
    fun `composer placeholder stays concise for local cloud and mac`() {
        assertEquals(
            "发消息给 Amber…",
            resolveComposerPlaceholder(null, hasFollowupTarget = false, localPlaceholder = "发消息给 Amber…"),
        )
        assertEquals(
            "发消息给 云端...",
            resolveComposerPlaceholder(GatewayEndpointRole.CLOUD, hasFollowupTarget = false, localPlaceholder = "发消息给 Amber…"),
        )
        assertEquals(
            "补充给 云端任务...",
            resolveComposerPlaceholder(GatewayEndpointRole.CLOUD, hasFollowupTarget = true, localPlaceholder = "发消息给 Amber…"),
        )
        assertEquals(
            "发消息给 Mac...",
            resolveComposerPlaceholder(GatewayEndpointRole.MAC, hasFollowupTarget = false, localPlaceholder = "发消息给 Amber…"),
        )
        assertEquals(
            "补充给 Mac任务...",
            resolveComposerPlaceholder(GatewayEndpointRole.MAC, hasFollowupTarget = true, localPlaceholder = "发消息给 Amber…"),
        )
    }

    @Test
    fun `composer model button label reflects host mode without leaking local model`() {
        assertNull(resolveComposerModelButtonLabel(null, CloudConfigurationUiState()))
        assertEquals(
            MAC_MODEL_READONLY_LABEL,
            resolveComposerModelButtonLabel(GatewayEndpointRole.MAC, CloudConfigurationUiState()),
        )
        assertEquals(
            CLOUD_MODEL_LOADING_LABEL,
            resolveComposerModelButtonLabel(GatewayEndpointRole.CLOUD, CloudConfigurationUiState(loading = true)),
        )
        assertEquals(
            CLOUD_MODEL_UNCONFIGURED_LABEL,
            resolveComposerModelButtonLabel(GatewayEndpointRole.CLOUD, CloudConfigurationUiState(loading = false)),
        )
        assertEquals(
            "openai · gpt-5.4",
            resolveComposerModelButtonLabel(
                GatewayEndpointRole.CLOUD,
                CloudConfigurationUiState(
                    configuration = CloudDetailConfiguration(
                        model = CloudDetailConfiguration.Model(provider = "openai", modelId = "gpt-5.4"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `live assistant arrival tracker is one-shot and skips cold history`() {
        val liveId = "live-remote-msg-1"
        val coldId = "cold-history-msg-1"
        ChatSendTransitionTracker.markLiveAssistantArrival(liveId)

        assertTrue(ChatSendTransitionTracker.consumeLiveAssistantArrival(liveId))
        assertFalse(ChatSendTransitionTracker.consumeLiveAssistantArrival(liveId))
        assertFalse(ChatSendTransitionTracker.consumeLiveAssistantArrival(coldId))
    }

    @Test
    fun `jwe sealing and import key validation match rfc 7516 and rfc 7638`() {
        val keyPair = generateTestRsaKeyPair()
        val importKey = buildImportKey(keyPair, gatewayId = "gw-cloud-1", deviceId = "dev-android-1")

        val validatedPub = CloudConfigurationCrypto.validateAndExtractPublicKey(
            importKey = importKey,
            expectedGatewayId = "gw-cloud-1",
            expectedDeviceId = "dev-android-1",
            pinnedKid = null,
        )

        // Pin mismatch must fail loudly rather than silently overwriting.
        val pinMismatch = runCatching {
            CloudConfigurationCrypto.validateAndExtractPublicKey(
                importKey = importKey,
                expectedGatewayId = "gw-cloud-1",
                expectedDeviceId = "dev-android-1",
                pinnedKid = "different-pinned-kid",
            )
        }.exceptionOrNull()
        assertTrue(pinMismatch is MacGatewayException.Conflict)

        val payload = CloudConfigEnvelopePayload(
            gatewayId = "gw-cloud-1",
            deviceId = "dev-android-1",
            requestId = "req-123",
            expectedRevision = 7,
            issuedAt = "2026-11-29T01:00:00Z",
            expiresAt = "2026-11-29T01:05:00Z",
            configuration = CloudConfigEnvelopePayload.ConfigurationPatch(
                model = CloudConfigEnvelopePayload.ModelPatch(
                    provider = "openai",
                    modelId = "gpt-5.4",
                    baseUrl = "https://api.openai.com/v1",
                ),
            ),
            credentials = CloudConfigEnvelopePayload.CredentialsPatch(
                modelApiKey = CloudConfigEnvelopePayload.CredentialMutation(
                    action = "replace",
                    value = "sk-test-secret",
                ),
            ),
        )
        val compactJwe = CloudConfigurationCrypto.sealCompactJwe(
            kid = importKey.kid,
            publicKey = validatedPub,
            payload = payload,
        )

        val decryptedJson = decryptCompactJwe(compactJwe, keyPair.private as RSAPrivateKey, expectedKid = importKey.kid)
        val root = Json.parseToJsonElement(decryptedJson).jsonObject
        assertEquals(1, root["version"]!!.jsonPrimitive.content.toInt())
        assertEquals("gw-cloud-1", root["gatewayId"]!!.jsonPrimitive.content)
        assertEquals("dev-android-1", root["deviceId"]!!.jsonPrimitive.content)
        assertEquals(7, root["expectedRevision"]!!.jsonPrimitive.content.toInt())
        val modelObj = root["configuration"]!!.jsonObject["model"]!!.jsonObject
        assertEquals("openai", modelObj["provider"]!!.jsonPrimitive.content)
        assertEquals("gpt-5.4", modelObj["modelId"]!!.jsonPrimitive.content)
        val credObj = root["credentials"]!!.jsonObject["modelApiKey"]!!.jsonObject
        assertEquals("replace", credObj["action"]!!.jsonPrimitive.content)
        assertEquals("sk-test-secret", credObj["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun `exportable cloud models filter out oauth disabled and unsupported providers`() {
        val providers = listOf(
            ProviderSetting.OpenAI(
                enabled = true,
                name = "OpenAI Key",
                apiKey = "sk-openai",
                baseUrl = "https://api.openai.com/v1",
                authMode = OpenAIAuthMode.API_KEY,
                models = listOf(Model(modelId = "gpt-5.4", displayName = "GPT-5.4")),
            ),
            ProviderSetting.OpenAI(
                enabled = true,
                name = "OpenAI OAuth",
                apiKey = "",
                authMode = OpenAIAuthMode.CODEX_OAUTH,
                models = listOf(Model(modelId = "gpt-5.3-codex", displayName = "Codex")),
            ),
            ProviderSetting.Claude(
                enabled = true,
                name = "Anthropic",
                apiKey = "sk-ant",
                baseUrl = "https://api.anthropic.com/v1",
                models = listOf(Model(modelId = "claude-sonnet-4-5", displayName = "Claude Sonnet")),
            ),
            ProviderSetting.Google(
                enabled = true,
                name = "Gemini",
                apiKey = "AIza-test",
                models = listOf(Model(modelId = "gemini-2.5-pro", displayName = "Gemini")),
            ),
        )

        val exportable = CloudConfigurationCrypto.buildExportableModelOptions(
            providers = providers,
            supportedModelProviders = listOf("openai", "claude"),
        )
        assertEquals(2, exportable.size)
        assertEquals("openai", exportable[0].providerKey)
        assertEquals("gpt-5.4", exportable[0].modelId)
        assertEquals("claude", exportable[1].providerKey)
        assertEquals("claude-sonnet-4-5", exportable[1].modelId)
    }

    @Test
    fun `repository updates cloud model via jwe and refreshes without touching local settings`() = runBlocking {
        val dir = Files.createTempDirectory("cloud-config-repo-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "prefs.preferences_pb") }
            val secretStore = SecretStore(InMemorySecretBackend(), IdentitySecretCipher())
            val connection = MacGatewayConnection(
                gatewayId = "gw-cloud-cfg",
                name = "Amber Cloud",
                addrs = listOf("127.0.0.1"),
                port = 18080,
                fingerprint = "pin-cloud",
                deviceId = "dev-android-cfg",
                role = GatewayEndpointRole.CLOUD,
            )
            GatewayTokenVault(secretStore).write(connection.gatewayId, "cloud-token")
            store.edit {
                it[stringPreferencesKey("connection")] =
                    MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), connection)
            }
            val repo = MacGatewayRepository(
                context = ContextWrapper(null),
                appScope = scope,
                secretStore = secretStore,
                dataStore = store,
                foregroundFlow = MutableStateFlow(false),
                clientFactory = { conn, token ->
                    MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, scheme = "http", endpointRole = conn.role)
                },
            )
            repo.awaitReady()

            val keyPair = generateTestRsaKeyPair()
            val importKey = buildImportKey(keyPair, gatewayId = connection.gatewayId, deviceId = connection.deviceId)
            var currentConfig = CloudDetailConfiguration(
                gatewayId = connection.gatewayId,
                revision = 3,
                model = CloudDetailConfiguration.Model(provider = "openai", modelId = "gpt-4.1", baseUrl = "https://api.openai.com/v1"),
                credentials = CloudDetailConfiguration.Credentials(
                    modelApiKey = CloudDetailConfiguration.Credential(configured = true),
                ),
            )
            var lastDecryptedPayload: String? = null
            var getConfigCount = 0

            val mockTransport: CloudEndpointRequest = { method, segments, body ->
                when {
                    method == "GET" && segments == listOf("v2", "configuration") -> {
                        getConfigCount++
                        MacGatewayJson.encodeToString(CloudDetailConfiguration.serializer(), currentConfig)
                    }
                    method == "GET" && segments == listOf("v2", "configuration", "import-key") -> {
                        MacGatewayJson.encodeToString(CloudConfigImportKey.serializer(), importKey)
                    }
                    method == "POST" && segments == listOf("v2", "configuration") -> {
                        val jwe = body?.get("jwe") as String
                        lastDecryptedPayload = decryptCompactJwe(jwe, keyPair.private as RSAPrivateKey, expectedKid = importKey.kid)
                        currentConfig = currentConfig.copy(
                            revision = currentConfig.revision + 1,
                            model = CloudDetailConfiguration.Model(
                                provider = "claude",
                                modelId = "claude-sonnet-4-5",
                                baseUrl = "https://api.anthropic.com/v1",
                            ),
                        )
                        MacGatewayJson.encodeToString(CloudDetailConfiguration.serializer(), currentConfig)
                    }
                    else -> error("Unexpected request: $method $segments")
                }
            }

            val initial = repo.refreshCloudConfiguration(force = true, transport = mockTransport).getOrThrow()
            assertEquals("gpt-4.1", initial.model?.modelId)
            assertEquals(1, getConfigCount)

            val updated = repo.updateCloudModelConfiguration(
                provider = "claude",
                modelId = "claude-sonnet-4-5",
                baseUrl = "https://api.anthropic.com/v1",
                apiKey = "sk-ant-new",
                transport = mockTransport,
            ).getOrThrow()

            assertEquals("claude", updated.model?.provider)
            assertEquals("claude-sonnet-4-5", updated.model?.modelId)
            assertEquals(4, updated.revision)
            assertEquals("claude-sonnet-4-5", repo.cloudConfigurationState.value.configuration?.model?.modelId)
            assertEquals(2, getConfigCount) // refreshed via GET /v2/configuration after POST
            assertTrue(lastDecryptedPayload!!.contains("\"expectedRevision\":3"))
            assertTrue(lastDecryptedPayload!!.contains("\"sk-ant-new\""))

            // MAC slot must refuse cloud configuration updates.
            val macResult = repo.slot(GatewayEndpointRole.MAC).updateCloudModelConfiguration(
                provider = "openai",
                modelId = "gpt-5.4",
                baseUrl = "",
                transport = mockTransport,
            )
            assertTrue(macResult.exceptionOrNull() is MacGatewayException.Forbidden)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private fun generateTestRsaKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048)
        return gen.generateKeyPair()
    }

    private fun buildImportKey(keyPair: KeyPair, gatewayId: String, deviceId: String): CloudConfigImportKey {
        val pub = keyPair.public as RSAPublicKey
        val n = base64Url(pub.modulus.toUnsignedBytes())
        val e = base64Url(pub.publicExponent.toUnsignedBytes())
        val kid = CloudConfigurationCrypto.computeRsaJwkThumbprint(n, e)
        return CloudConfigImportKey(
            version = 1,
            gatewayId = gatewayId,
            deviceId = deviceId,
            kid = kid,
            alg = "RSA-OAEP-256",
            enc = "A256GCM",
            publicJwk = CloudConfigImportKey.RsaPublicJwk(kty = "RSA", n = n, e = e),
            publicKeySpkiDerBase64 = Base64.getEncoder().encodeToString(pub.encoded),
            serverTime = "2026-11-29T01:00:00Z",
            maxEnvelopeLifetimeSeconds = 300,
        )
    }

    private fun decryptCompactJwe(compactJwe: String, privateKey: RSAPrivateKey, expectedKid: String): String {
        val parts = compactJwe.split(".")
        assertEquals(5, parts.size)
        val headerJson = String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8)
        val header = Json.parseToJsonElement(headerJson).jsonObject
        assertEquals("RSA-OAEP-256", header["alg"]!!.jsonPrimitive.content)
        assertEquals("A256GCM", header["enc"]!!.jsonPrimitive.content)
        assertEquals(expectedKid, header["kid"]!!.jsonPrimitive.content)
        assertEquals("amber-config+jwe", header["typ"]!!.jsonPrimitive.content)

        val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        rsa.init(
            Cipher.DECRYPT_MODE,
            privateKey,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
        )
        val cek = rsa.doFinal(Base64.getUrlDecoder().decode(parts[1]))
        val iv = Base64.getUrlDecoder().decode(parts[2])
        val ciphertext = Base64.getUrlDecoder().decode(parts[3])
        val tag = Base64.getUrlDecoder().decode(parts[4])

        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, iv))
        aes.updateAAD(parts[0].toByteArray(Charsets.US_ASCII))
        return String(aes.doFinal(ciphertext + tag), Charsets.UTF_8)
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun BigInteger.toUnsignedBytes(): ByteArray {
        val raw = toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }

    private class InMemorySecretBackend : SecretStoreBackend {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private class IdentitySecretCipher : SecretCipher {
        override fun encrypt(plaintext: String): String = "enc:$plaintext"
        override fun decrypt(stored: String): String? = stored.removePrefix("enc:").takeIf { stored.startsWith("enc:") }
    }
}
