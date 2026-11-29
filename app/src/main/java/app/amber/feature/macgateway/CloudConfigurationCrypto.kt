package app.amber.feature.macgateway

import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

@Serializable
data class CloudConfigImportKey(
    val version: Int,
    val gatewayId: String,
    val deviceId: String = "",
    val kid: String,
    val alg: String,
    val enc: String,
    val publicJwk: RsaPublicJwk,
    val publicKeySpkiDerBase64: String,
    val serverTime: String = "",
    val maxEnvelopeLifetimeSeconds: Int = 300,
) {
    @Serializable
    data class RsaPublicJwk(
        val kty: String,
        val n: String,
        val e: String,
    )
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class CloudConfigEnvelopePayload(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val version: Int = 1,
    val gatewayId: String,
    val deviceId: String,
    val requestId: String,
    val expectedRevision: Int,
    val issuedAt: String,
    val expiresAt: String,
    val configuration: ConfigurationPatch,
    val credentials: CredentialsPatch? = null,
) {
    @Serializable
    data class ConfigurationPatch(
        val model: ModelPatch,
    )

    @Serializable
    data class ModelPatch(
        val provider: String,
        val modelId: String,
        val baseUrl: String,
    )

    @Serializable
    data class CredentialsPatch(
        val modelApiKey: CredentialMutation? = null,
    )

    @Serializable
    data class CredentialMutation(
        val action: String,
        val value: String? = null,
    )
}

data class CloudConfigurationUiState(
    val gatewayId: String? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val configuration: CloudDetailConfiguration? = null,
    val error: String? = null,
)

data class ExportableCloudModelOption(
    val providerKey: String,
    val providerLabel: String,
    val modelId: String,
    val displayName: String,
    val baseUrl: String,
    val apiKey: String,
)

internal object CloudConfigurationCrypto {
    private const val EXPECTED_VERSION = 1
    private const val EXPECTED_ALG = "RSA-OAEP-256"
    private const val EXPECTED_ENC = "A256GCM"
    private const val ENVELOPE_TYP = "amber-config+jwe"
    private const val AES_KEY_BYTES = 32
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BYTES = 16
    private const val DEFAULT_LIFETIME_SECONDS = 300L
    private const val MAX_LIFETIME_SECONDS = 300L
    private const val MIN_LIFETIME_SECONDS = 30L

    private val envelopeJson = Json {
        encodeDefaults = false
        explicitNulls = false
    }

    private val secureRandom = SecureRandom()

    internal fun computeRsaJwkThumbprint(n: String, e: String): String {
        val canonical = """{"e":"$e","kty":"RSA","n":"$n"}"""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return base64UrlEncode(digest)
    }

    internal fun validateAndExtractPublicKey(
        importKey: CloudConfigImportKey,
        expectedGatewayId: String,
        expectedDeviceId: String,
        pinnedKid: String?,
    ): RSAPublicKey {
        if (importKey.version != EXPECTED_VERSION) {
            throw MacGatewayException.InvalidResponse()
        }
        if (importKey.alg != EXPECTED_ALG || importKey.enc != EXPECTED_ENC) {
            throw MacGatewayException.InvalidResponse()
        }
        if (importKey.gatewayId != expectedGatewayId) {
            throw MacGatewayException.Conflict("import_key_gateway_mismatch")
        }
        if (importKey.deviceId.isNotBlank() && importKey.deviceId != expectedDeviceId) {
            throw MacGatewayException.Conflict("import_key_device_mismatch")
        }
        if (importKey.publicJwk.kty != "RSA" || importKey.publicJwk.n.isBlank() || importKey.publicJwk.e.isBlank()) {
            throw MacGatewayException.InvalidResponse()
        }
        val expectedKid = computeRsaJwkThumbprint(importKey.publicJwk.n, importKey.publicJwk.e)
        if (importKey.kid != expectedKid) {
            throw MacGatewayException.InvalidResponse()
        }
        if (!pinnedKid.isNullOrBlank() && pinnedKid != importKey.kid) {
            throw MacGatewayException.Conflict("cloud_import_key_changed")
        }
        val spkiBytes = try {
            Base64.getDecoder().decode(importKey.publicKeySpkiDerBase64)
        } catch (_: IllegalArgumentException) {
            throw MacGatewayException.InvalidResponse()
        }
        val publicKey = try {
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spkiBytes)) as? RSAPublicKey
        } catch (_: Exception) {
            null
        } ?: throw MacGatewayException.InvalidResponse()

        val spkiN = base64UrlEncode(publicKey.modulus.toUnsignedBigEndianBytes())
        val spkiE = base64UrlEncode(publicKey.publicExponent.toUnsignedBigEndianBytes())
        if (spkiN != importKey.publicJwk.n || spkiE != importKey.publicJwk.e) {
            throw MacGatewayException.InvalidResponse()
        }
        return publicKey
    }

    internal fun computeEnvelopeWindow(
        serverTimeIso: String,
        maxEnvelopeLifetimeSeconds: Int,
        now: Instant = Instant.now(),
    ): Pair<String, String> {
        val baseInstant = runCatching {
            serverTimeIso.takeIf { it.isNotBlank() }?.let(Instant::parse)
        }.getOrNull() ?: now
        val lifetime = maxEnvelopeLifetimeSeconds
            .toLong()
            .takeIf { it > 0L }
            ?.coerceIn(MIN_LIFETIME_SECONDS, MAX_LIFETIME_SECONDS)
            ?: DEFAULT_LIFETIME_SECONDS
        return baseInstant.toString() to baseInstant.plusSeconds(lifetime).toString()
    }

    internal fun sealCompactJwe(
        kid: String,
        publicKey: RSAPublicKey,
        payload: CloudConfigEnvelopePayload,
    ): String {
        val protectedHeaderJson =
            """{"alg":"$EXPECTED_ALG","enc":"$EXPECTED_ENC","kid":"$kid","typ":"$ENVELOPE_TYP"}"""
        val protectedHeaderB64 = base64UrlEncode(protectedHeaderJson.toByteArray(Charsets.UTF_8))

        val cek = ByteArray(AES_KEY_BYTES).also(secureRandom::nextBytes)
        val iv = ByteArray(GCM_IV_BYTES).also(secureRandom::nextBytes)

        val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        rsaCipher.init(
            Cipher.ENCRYPT_MODE,
            publicKey,
            OAEPParameterSpec(
                "SHA-256",
                "MGF1",
                MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT,
            ),
        )
        val encryptedKey = rsaCipher.doFinal(cek)

        val plaintext = envelopeJson.encodeToString(CloudConfigEnvelopePayload.serializer(), payload)
            .toByteArray(Charsets.UTF_8)
        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
        aesCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(GCM_TAG_BYTES * 8, iv))
        aesCipher.updateAAD(protectedHeaderB64.toByteArray(Charsets.US_ASCII))
        val sealed = aesCipher.doFinal(plaintext)
        val ciphertextLen = sealed.size - GCM_TAG_BYTES
        val ciphertext = sealed.copyOfRange(0, ciphertextLen)
        val authTag = sealed.copyOfRange(ciphertextLen, sealed.size)

        return listOf(
            protectedHeaderB64,
            base64UrlEncode(encryptedKey),
            base64UrlEncode(iv),
            base64UrlEncode(ciphertext),
            base64UrlEncode(authTag),
        ).joinToString(".")
    }

    internal fun buildExportableModelOptions(
        providers: List<ProviderSetting>,
        supportedModelProviders: List<String>,
    ): List<ExportableCloudModelOption> {
        val allowed = supportedModelProviders
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf("openai", "claude") }
            .toSet()
        val results = mutableListOf<ExportableCloudModelOption>()
        for (provider in providers) {
            if (!provider.enabled) continue
            val (providerKey, apiKey, baseUrl) = when (provider) {
                is ProviderSetting.OpenAI -> {
                    if (provider.authMode != OpenAIAuthMode.API_KEY || provider.apiKey.isBlank()) continue
                    Triple("openai", provider.apiKey.trim(), provider.baseUrl.trim())
                }
                is ProviderSetting.Claude -> {
                    if (provider.apiKey.isBlank()) continue
                    Triple("claude", provider.apiKey.trim(), provider.baseUrl.trim())
                }
                else -> continue
            }
            if (providerKey !in allowed) continue
            for (model in provider.models) {
                val modelId = model.modelId.trim()
                if (modelId.isEmpty()) continue
                results += ExportableCloudModelOption(
                    providerKey = providerKey,
                    providerLabel = provider.name.trim().ifBlank { providerKey },
                    modelId = modelId,
                    displayName = model.displayName.trim().ifBlank { modelId },
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                )
            }
        }
        return results
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun BigInteger.toUnsignedBigEndianBytes(): ByteArray {
        val raw = toByteArray()
        return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    }
}
