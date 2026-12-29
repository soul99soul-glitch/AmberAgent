package app.amber.feature.macgateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Frozen Peer Direct v1 identity, SPKI pinning, mTLS 1.3 SSLContext, handshake signature,
 * nonce replay cache, and pairing-domain trust store (Contract §2).
 */
object PeerDirectContract {
    const val VERSION = 1
    const val PORT = 47824
    const val NSD_SERVICE_TYPE = "_amber-peer._tcp"
    const val BONJOUR_SERVICE_TYPE = "_amber-peer._tcp."
    const val HEADER_PEER_DIRECT = "X-Amber-Peer-Direct"

    const val SIGNATURE_DOMAIN_PREFIX = "amber-peer/1"
    const val NONCE_BYTES = 32
    const val NONCE_REPLAY_WINDOW_MS = 600_000L
    const val HANDSHAKE_TIMEOUT_MS = 1_200L
    const val ROUTE_CONNECT_BUDGET_MS = 1_200L
    const val IDLE_PING_INTERVAL_MS = 15_000L
    const val IDLE_PING_TIMEOUT_MS = 5_000L
    const val ACTIVE_RPC_PROBE_INTERVAL_MS = 500L
    const val ACTIVE_RPC_PROBE_TIMEOUT_MS = 1_200L
    const val DEDUP_RETENTION_AFTER_DEADLINE_MS = 600_000L
    const val TRANSFER_STALL_TIMEOUT_MS = 15_000L
    const val TRANSFER_COMMIT_RETENTION_MS = 600_000L
    const val SCREEN_ACK_TIMEOUT_MS = 2_000L
    const val NETWORK_COALESCE_MS = 300L

    const val CERT_VALIDITY_DAYS = 365L
    const val CERT_RENEW_BEFORE_EXPIRY_MS = 30L * 24L * 60L * 60L * 1_000L

    val DIRECT_SHARED_TOOLS: Set<String> = setOf(
        DeviceToolContract.TOOL_DEVICE_STATUS,
        DeviceToolContract.TOOL_CLIPBOARD_READ,
        DeviceToolContract.TOOL_CLIPBOARD_WRITE,
        DeviceToolContract.TOOL_MEDIA_SEARCH,
        DeviceToolContract.TOOL_MEDIA_LATEST,
        DeviceToolContract.TOOL_MEDIA_READ,
        DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
    )

    val DIRECT_ANDROID_TOOLS: Set<String> = DIRECT_SHARED_TOOLS + setOf(
        DeviceToolContract.TOOL_DEVICE_WAKE,
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
    )

    val DIRECT_IOS_TOOLS: Set<String> = DIRECT_SHARED_TOOLS + setOf(
        "local_calendar_list",
        "local_reminders_list",
    )

    fun directToolsForPlatform(platform: String): Set<String> = when (platform.trim().lowercase()) {
        "android" -> DIRECT_ANDROID_TOOLS
        "ios" -> DIRECT_IOS_TOOLS
        else -> emptySet()
    }

    fun defaultDeadlineWindowMs(tool: String): Long = when (tool.trim()) {
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN,
        DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
        DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
        -> 60_000L
        else -> 30_000L
    }
}

@Serializable
data class PeerDirectInfo(
    val v: Int = PeerDirectContract.VERSION,
    val spkiSha256: String,
) {
    fun isValidV1(): Boolean = v == PeerDirectContract.VERSION && PeerDirectCrypto.isValidSpkiSha256(spkiSha256)
}

@Serializable
data class PeerDirectDomainKey(
    val cloudInstanceId: String,
    val localDeviceId: String,
) {
    val storageKey: String
        get() = PeerDirectCrypto.sha256Hex("$cloudInstanceId|$localDeviceId".toByteArray(Charsets.UTF_8))

    companion object {
        fun fromConnection(connection: MacGatewayConnection): PeerDirectDomainKey = PeerDirectDomainKey(
            cloudInstanceId = "${connection.gatewayId.trim()}:${connection.fingerprint.trim()}",
            localDeviceId = connection.deviceId.trim(),
        )
    }
}

@Serializable
data class TrustedPeerRecord(
    val deviceId: String,
    val spkiSha256: String,
    val name: String = "",
    val platform: String = "",
    val tools: List<String> = emptyList(),
    val consent: Map<String, Boolean> = emptyMap(),
    val toolSpecs: List<DeviceToolSpec> = emptyList(),
    val updatedAtMs: Long = 0L,
)

data class PeerDirectIdentityMaterial(
    val alias: String,
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val spkiSha256: String,
)

interface PeerDirectIdentityProvider {
    fun getOrCreateIdentity(domain: PeerDirectDomainKey): PeerDirectIdentityMaterial
    fun deleteIdentity(domain: PeerDirectDomainKey)
}

object PeerDirectCrypto {
    private val secureRandom = SecureRandom()
    private val STANDARD_BASE64_REGEX = Regex("^[A-Za-z0-9+/]{43}=$")

    // OIDs for X.509 v3 self-signed leaf cert
    private val OID_ECDSA_WITH_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_EKU_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
    private val OID_EKU_CLIENT_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 2)

    private val P256_PARAMS by lazy {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        (kpg.generateKeyPair().public as ECPublicKey).params
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String =
        sha256(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun spkiSha256(publicKey: PublicKey): String =
        Base64.getEncoder().encodeToString(sha256(publicKey.encoded))

    fun isValidSpkiSha256(pin: String): Boolean {
        if (!STANDARD_BASE64_REGEX.matches(pin)) return false
        val decoded = runCatching { Base64.getDecoder().decode(pin) }.getOrNull() ?: return false
        if (decoded.size != 32) return false
        return Base64.getEncoder().encodeToString(decoded) == pin
    }

    fun generateNonceBase64(): String {
        val bytes = ByteArray(PeerDirectContract.NONCE_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun decodeNonceStrict(nonceBase64: String): ByteArray? {
        if (!STANDARD_BASE64_REGEX.matches(nonceBase64)) return null
        val decoded = runCatching { Base64.getDecoder().decode(nonceBase64) }.getOrNull() ?: return null
        if (decoded.size != PeerDirectContract.NONCE_BYTES) return null
        if (Base64.getEncoder().encodeToString(decoded) != nonceBase64) return null
        return decoded
    }

    /**
     * Contract §2 handshake signature input:
     * `ASCII("amber-peer/1") || 0x00 || SHA256(signerHelloRawUtf8) || SHA256(peerHelloRawUtf8)`
     */
    fun buildHandshakeSigningInput(
        signerHelloRawUtf8: ByteArray,
        peerHelloRawUtf8: ByteArray,
    ): ByteArray {
        val prefix = PeerDirectContract.SIGNATURE_DOMAIN_PREFIX.toByteArray(Charsets.US_ASCII)
        val signerHash = sha256(signerHelloRawUtf8)
        val peerHash = sha256(peerHelloRawUtf8)
        val out = ByteArray(prefix.size + 1 + signerHash.size + peerHash.size)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        out[prefix.size] = 0x00
        System.arraycopy(signerHash, 0, out, prefix.size + 1, signerHash.size)
        System.arraycopy(peerHash, 0, out, prefix.size + 1 + signerHash.size, peerHash.size)
        return out
    }

    fun signHandshake(
        privateKey: PrivateKey,
        signerHelloRawUtf8: ByteArray,
        peerHelloRawUtf8: ByteArray,
    ): String {
        val input = buildHandshakeSigningInput(signerHelloRawUtf8, peerHelloRawUtf8)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(input)
        }.sign()
        return Base64.getEncoder().encodeToString(sig)
    }

    fun verifyHandshake(
        peerPublicKey: PublicKey,
        signerHelloRawUtf8: ByteArray,
        peerHelloRawUtf8: ByteArray,
        signatureBase64: String,
    ): Boolean {
        if (!isEcP256PublicKey(peerPublicKey)) return false
        val sigBytes = runCatching { Base64.getDecoder().decode(signatureBase64) }.getOrNull() ?: return false
        if (sigBytes.isEmpty() || Base64.getEncoder().encodeToString(sigBytes) != signatureBase64) return false
        val input = buildHandshakeSigningInput(signerHelloRawUtf8, peerHelloRawUtf8)
        return runCatching {
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(peerPublicKey)
                update(input)
            }.verify(sigBytes)
        }.getOrDefault(false)
    }

    fun isEcP256PublicKey(publicKey: PublicKey): Boolean {
        val ecKey = publicKey as? ECPublicKey ?: return false
        val params = ecKey.params ?: return false
        val expected = P256_PARAMS
        return params.curve == expected.curve &&
            params.generator == expected.generator &&
            params.order == expected.order &&
            params.cofactor == expected.cofactor
    }

    fun validateSelfSignedP256LeafCert(
        cert: X509Certificate,
        nowMs: Long,
    ) {
        cert.checkValidity(Date(nowMs))
        if (!isEcP256PublicKey(cert.publicKey)) {
            throw CertificateException("Peer certificate is not EC P-256")
        }
        if (cert.subjectX500Principal != cert.issuerX500Principal) {
            throw CertificateException("Peer certificate must be self-signed")
        }
        try {
            cert.verify(cert.publicKey)
        } catch (e: Exception) {
            throw CertificateException("Peer self-signed certificate verification failed", e)
        }
        val keyUsage = cert.keyUsage
        val eku = cert.extendedKeyUsage.orEmpty()
        if (cert.basicConstraints >= 0 || "1.3.6.1.5.5.7.3.1" !in eku || "1.3.6.1.5.5.7.3.2" !in eku) {
            throw CertificateException("Peer certificate must be a dual-use TLS leaf")
        }
        if (keyUsage == null || keyUsage.isEmpty() || !keyUsage[0]) {
            throw CertificateException("Peer certificate missing digitalSignature key usage")
        }
    }

    fun generateEphemeralP256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        }.generateKeyPair()

    /**
     * Generates a standards-compliant X.509 v3 self-signed P-256 leaf certificate with
     * `BasicConstraints(CA=false)`, `KeyUsage(digitalSignature)`, and `EKU(serverAuth, clientAuth)`.
     * Works with both AndroidKeyStore and JVM EC private keys so certificates can be renewed
     * before expiry without rotating the underlying private key or SPKI fingerprint.
     */
    fun generateSelfSignedLeafCertificate(
        publicKey: PublicKey,
        privateKey: PrivateKey,
        commonName: String = "AmberPeerDirect",
        nowMs: Long = System.currentTimeMillis(),
        validityDays: Long = PeerDirectContract.CERT_VALIDITY_DAYS,
    ): X509Certificate {
        val notBefore = Date(nowMs - 5L * 60L * 1_000L)
        val notAfter = Date(nowMs + validityDays * 24L * 60L * 60L * 1_000L)

        val serialBytes = ByteArray(16).also(secureRandom::nextBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes[0].toInt() == 0) serialBytes[0] = 0x01
        val serial = BigInteger(1, serialBytes)

        val sigAlg = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName),
                ),
            ),
        )
        val validity = derSequence(derTime(notBefore), derTime(notAfter))
        val spki = publicKey.encoded

        // Extensions: BasicConstraints(CA=false, critical), KeyUsage(digitalSignature, critical), EKU(serverAuth, clientAuth)
        val basicConstraintsExt = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derBoolean(true),
            derOctetString(derSequence()),
        )
        // digitalSignature = bit 0 (MSB of first byte = 0x80, 7 unused trailing bits)
        val keyUsageExt = derSequence(
            derOid(OID_KEY_USAGE),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7)),
        )
        val ekuExt = derSequence(
            derOid(OID_EXT_KEY_USAGE),
            derOctetString(
                derSequence(
                    derOid(OID_EKU_SERVER_AUTH),
                    derOid(OID_EKU_CLIENT_AUTH),
                ),
            ),
        )
        val extensions = derExplicitTag(3, derSequence(basicConstraintsExt, keyUsageExt, ekuExt))

        val tbsCertificate = derSequence(
            derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serial),
            sigAlg,
            name,
            validity,
            name,
            spki,
            extensions,
        )

        val sigBytes = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(tbsCertificate)
        }.sign()

        val certDer = derSequence(
            tbsCertificate,
            sigAlg,
            derBitString(sigBytes, unusedBits = 0),
        )

        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    fun needsRenewal(cert: X509Certificate, nowMs: Long): Boolean {
        if (nowMs < cert.notBefore.time) return true
        val remaining = cert.notAfter.time - nowMs
        return remaining < PeerDirectContract.CERT_RENEW_BEFORE_EXPIRY_MS
    }

    // ---- Minimal RFC 5280 DER encoding helpers ----

    private fun derLength(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len <= 0xFF -> byteArrayOf(0x81.toByte(), len.toByte())
        len <= 0xFFFF -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), len.toByte())
        else -> byteArrayOf(
            0x83.toByte(),
            (len ushr 16).toByte(),
            (len ushr 8).toByte(),
            len.toByte(),
        )
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val len = derLength(content.size)
        return ByteArray(1 + len.size + content.size).apply {
            this[0] = tag.toByte()
            System.arraycopy(len, 0, this, 1, len.size)
            System.arraycopy(content, 0, this, 1 + len.size, content.size)
        }
    }

    private fun derConcat(parts: Array<out ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray = derTlv(0x30, derConcat(parts))
    private fun derSet(vararg parts: ByteArray): ByteArray = derTlv(0x31, derConcat(parts))
    private fun derExplicitTag(tagNum: Int, inner: ByteArray): ByteArray = derTlv(0xA0 or tagNum, inner)
    private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())
    private fun derBoolean(value: Boolean): ByteArray = derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))
    private fun derOctetString(bytes: ByteArray): ByteArray = derTlv(0x04, bytes)
    private fun derUtf8String(value: String): ByteArray = derTlv(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val body = ByteArray(1 + bytes.size)
        body[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, body, 1, bytes.size)
        return derTlv(0x03, body)
    }

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val tmp = ByteArray(5)
            var n = 0
            tmp[n++] = (v and 0x7F).toByte()
            v = v ushr 7
            while (v > 0) {
                tmp[n++] = ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            for (j in n - 1 downTo 0) out.write(tmp[j].toInt())
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val yearFmt = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = utc }
        val year = yearFmt.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }
}

/**
 * Production AndroidKeyStore-backed P-256 identity provider (one non-exportable key per pairing domain).
 * Self-signed X.509 v3 leaf certificate is stored in `noBackupFilesDir` and renewed with the same
 * private key before expiry so the SPKI fingerprint remains stable.
 */
class AndroidPeerDirectIdentityProvider(
    context: Context,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : PeerDirectIdentityProvider {
    private val certDir = File(context.noBackupFilesDir, "peer-direct-certs").apply { mkdirs() }
    private val lock = Any()

    override fun getOrCreateIdentity(domain: PeerDirectDomainKey): PeerDirectIdentityMaterial = synchronized(lock) {
        val alias = "amber-peer-direct-${domain.storageKey.take(24)}"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(alias)) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512,
                )
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(spec)
            }.generateKeyPair()
        }
        val entry = keyStore.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        val privateKey = entry.privateKey
        val publicKey = entry.certificate.publicKey
        val spki = PeerDirectCrypto.spkiSha256(publicKey)
        val certFile = File(certDir, "$alias.der")
        val now = nowMs()
        val cachedCert = readValidCertificate(certFile, publicKey, now)
        val leafCert = cachedCert ?: PeerDirectCrypto.generateSelfSignedLeafCertificate(
            publicKey = publicKey,
            privateKey = privateKey,
            nowMs = now,
        ).also { fresh -> writeCertificateAtomically(certFile, fresh.encoded) }
        PeerDirectIdentityMaterial(
            alias = alias,
            privateKey = privateKey,
            certificate = leafCert,
            spkiSha256 = spki,
        )
    }

    override fun deleteIdentity(domain: PeerDirectDomainKey) = synchronized(lock) {
        val alias = "amber-peer-direct-${domain.storageKey.take(24)}"
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
        runCatching { File(certDir, "$alias.der").delete() }
        Unit
    }

    private fun readValidCertificate(
        certFile: File,
        expectedPublicKey: PublicKey,
        now: Long,
    ): X509Certificate? {
        if (!certFile.isFile) return null
        return runCatching {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
            if (PeerDirectCrypto.spkiSha256(cert.publicKey) != PeerDirectCrypto.spkiSha256(expectedPublicKey)) {
                return null
            }
            PeerDirectCrypto.validateSelfSignedP256LeafCert(cert, now)
            if (PeerDirectCrypto.needsRenewal(cert, now)) return null
            cert
        }.getOrNull()
    }

    private fun writeCertificateAtomically(target: File, encoded: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(encoded)
        if (!tmp.renameTo(target)) {
            target.writeBytes(encoded)
            tmp.delete()
        }
    }
}

/**
 * In-memory P-256 identity provider for pure JVM unit tests and loopback integration tests.
 */
class InMemoryPeerDirectIdentityProvider(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : PeerDirectIdentityProvider {
    private val lock = Any()
    private val keyPairs = LinkedHashMap<String, KeyPair>()
    private val certs = LinkedHashMap<String, X509Certificate>()

    override fun getOrCreateIdentity(domain: PeerDirectDomainKey): PeerDirectIdentityMaterial = synchronized(lock) {
        val key = domain.storageKey
        val pair = keyPairs.getOrPut(key) { PeerDirectCrypto.generateEphemeralP256KeyPair() }
        val now = nowMs()
        val existing = certs[key]
        val cert = if (existing != null && !PeerDirectCrypto.needsRenewal(existing, now)) {
            existing
        } else {
            PeerDirectCrypto.generateSelfSignedLeafCertificate(
                publicKey = pair.public,
                privateKey = pair.private,
                nowMs = now,
            ).also { certs[key] = it }
        }
        PeerDirectIdentityMaterial(
            alias = "test-peer-${key.take(12)}",
            privateKey = pair.private,
            certificate = cert,
            spkiSha256 = PeerDirectCrypto.spkiSha256(pair.public),
        )
    }

    override fun deleteIdentity(domain: PeerDirectDomainKey) = synchronized(lock) {
        val key = domain.storageKey
        keyPairs.remove(key)
        certs.remove(key)
        Unit
    }
}

/**
 * Per-peer 10-minute replay rejection cache for 32-byte handshake nonces (Contract §2).
 */
class PeerDirectNonceCache(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val windowMs: Long = PeerDirectContract.NONCE_REPLAY_WINDOW_MS,
    private val maxEntriesPerPeer: Int = 512,
) {
    private val lock = Any()
    private val seenByPeer = HashMap<String, LinkedHashMap<String, Long>>()

    fun checkAndConsume(peerDeviceId: String, nonceBase64: String): Boolean = synchronized(lock) {
        val now = nowMs()
        val map = seenByPeer.getOrPut(peerDeviceId) { LinkedHashMap() }
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value >= windowMs) {
                iterator.remove()
            }
        }
        if (nonceBase64 in map) return@synchronized false
        map[nonceBase64] = now
        while (map.size > maxEntriesPerPeer) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        true
    }

    fun clearPeer(peerDeviceId: String) = synchronized(lock) {
        seenByPeer.remove(peerDeviceId)
        Unit
    }

    fun clearAll() = synchronized(lock) {
        seenByPeer.clear()
    }
}

/**
 * Isolated per-(Cloud instance, local deviceId) trust store holding pinned peer SPKI fingerprints,
 * display names, platforms, and latest capability summaries (Contract §2).
 */
class PeerDirectTrustStore(
    private val storageFile: File? = null,
) {
    @Serializable
    private data class PersistedTrustState(
        val domains: Map<String, Map<String, TrustedPeerRecord>> = emptyMap(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()
    private val domains = LinkedHashMap<String, LinkedHashMap<String, TrustedPeerRecord>>()

    init {
        loadFromDisk()
    }

    data class SyncResult(
        val accepted: Boolean,
        val removedPeerIds: Set<String> = emptySet(),
        val rejectionReason: String? = null,
    )

    fun peersFor(domain: PeerDirectDomainKey): List<TrustedPeerRecord> = synchronized(lock) {
        domains[domain.storageKey]?.values?.toList().orEmpty()
    }

    fun findByDeviceId(domain: PeerDirectDomainKey, deviceId: String): TrustedPeerRecord? = synchronized(lock) {
        domains[domain.storageKey]?.get(deviceId)
    }

    fun findByPin(domain: PeerDirectDomainKey, spkiSha256: String): TrustedPeerRecord? = synchronized(lock) {
        domains[domain.storageKey]?.values?.firstOrNull { it.spkiSha256 == spkiSha256 }
    }

    /**
     * Atomically replaces the trusted peer set for [domain] from a verified full-list response
     * (`GET /v2/devices/capabilities?peerDirect=1` with `X-Amber-Peer-Direct: 1`).
     *
     * Rejects the batch if:
     * - local device's advertised pin does not match [localSpkiSha256]
     * - any deviceId is blank
     * - duplicate deviceIds or non-bijective pin reuse across distinct deviceIds
     * - an existing trusted deviceId attempts to swap to a different pin within the same domain
     */
    fun replaceFromFullSync(
        domain: PeerDirectDomainKey,
        localSpkiSha256: String,
        snapshots: List<DeviceCapabilitiesSnapshot>,
    ): SyncResult = synchronized(lock) {
        if (!PeerDirectCrypto.isValidSpkiSha256(localSpkiSha256)) {
            return@synchronized SyncResult(accepted = false, rejectionReason = "invalid_local_pin")
        }
        val existing = domains[domain.storageKey].orEmpty()
        val seenIds = HashSet<String>()
        val seenPins = HashSet<String>()
        seenPins.add(localSpkiSha256)
        val nextMap = LinkedHashMap<String, TrustedPeerRecord>()

        var verifiedSelf = false
        for (snap in snapshots) {
            val id = snap.deviceId.trim()
            if (id.isEmpty()) {
                return@synchronized SyncResult(accepted = false, rejectionReason = "blank_device_id")
            }
            if (!seenIds.add(id)) {
                return@synchronized SyncResult(accepted = false, rejectionReason = "duplicate_device_id")
            }
            val peerInfo = snap.peerDirect ?: continue
            if (!peerInfo.isValidV1()) {
                return@synchronized SyncResult(accepted = false, rejectionReason = "invalid_peer_direct_info")
            }
            if (id == domain.localDeviceId) {
                if (peerInfo.spkiSha256 != localSpkiSha256) {
                    return@synchronized SyncResult(accepted = false, rejectionReason = "local_pin_mismatch")
                }
                verifiedSelf = true
                continue
            }
            if (!seenPins.add(peerInfo.spkiSha256)) {
                return@synchronized SyncResult(accepted = false, rejectionReason = "duplicate_spki_pin")
            }
            val prev = existing[id]
            if (prev != null && prev.spkiSha256 != peerInfo.spkiSha256) {
                return@synchronized SyncResult(accepted = false, rejectionReason = "peer_pin_conflict")
            }
            nextMap[id] = TrustedPeerRecord(
                deviceId = id,
                spkiSha256 = peerInfo.spkiSha256,
                name = snap.deviceName.trim(),
                platform = snap.platform.trim().lowercase(),
                tools = snap.tools,
                consent = snap.consent,
                toolSpecs = snap.toolSpecs,
                updatedAtMs = snap.updatedAtMs,
            )
        }

        if (!verifiedSelf) return@synchronized SyncResult(accepted = false, rejectionReason = "missing_local_pin")
        val removed = existing.keys - nextMap.keys
        domains[domain.storageKey] = nextMap
        persistToDiskLocked()
        SyncResult(accepted = true, removedPeerIds = removed)
    }

    /** Direct test/setup helper for in-memory offline loopback fixtures. */
    fun putTrustedPeerForTest(domain: PeerDirectDomainKey, peer: TrustedPeerRecord) = synchronized(lock) {
        require(peer.deviceId.isNotBlank() && peer.deviceId != domain.localDeviceId)
        require(PeerDirectCrypto.isValidSpkiSha256(peer.spkiSha256))
        val map = domains.getOrPut(domain.storageKey) { LinkedHashMap() }
        require(map.values.none { it.spkiSha256 == peer.spkiSha256 && it.deviceId != peer.deviceId }) {
            "Pin already assigned to another device"
        }
        map[peer.deviceId] = peer
        persistToDiskLocked()
    }

    internal fun removePeer(domain: PeerDirectDomainKey, deviceId: String) = synchronized(lock) {
        if (domains[domain.storageKey]?.remove(deviceId) != null) persistToDiskLocked()
    }

    fun clearDomain(domain: PeerDirectDomainKey) = synchronized(lock) {
        if (domains.remove(domain.storageKey) != null) {
            persistToDiskLocked()
        }
    }

    fun clearAll() = synchronized(lock) {
        domains.clear()
        persistToDiskLocked()
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.isFile) return
        val loaded = runCatching {
            json.decodeFromString<PersistedTrustState>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        synchronized(lock) {
            domains.clear()
            loaded.domains.forEach { (k, v) ->
                val clean = LinkedHashMap<String, TrustedPeerRecord>()
                v.forEach { (id, rec) ->
                    if (id.isNotBlank() && PeerDirectCrypto.isValidSpkiSha256(rec.spkiSha256)) {
                        clean[id] = rec
                    }
                }
                domains[k] = clean
            }
        }
    }

    private fun persistToDiskLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val payload = json.encodeToString(PersistedTrustState(domains))
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

/**
 * Builds dedicated TLS 1.3 mutual-authentication [SSLContext] strictly pinned to [trustStore]
 * for a single [PeerDirectDomainKey]. Never relaxes global/other SSL verification.
 */
object PeerDirectTlsFactory {
    fun createMutualTls13Context(
        identity: PeerDirectIdentityMaterial,
        domain: PeerDirectDomainKey,
        trustStore: PeerDirectTrustStore,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): SSLContext {
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == "EC" || keyType == "EC_EC") arrayOf(identity.alias) else null

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = identity.alias.takeIf { types ->
                keyType?.any { it.startsWith("EC") } == true
            }

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = chooseClientAlias(keyType, issuers, null)

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == "EC" || keyType == "EC_EC") arrayOf(identity.alias) else null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = identity.alias.takeIf { keyType?.startsWith("EC") == true }

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = chooseServerAlias(keyType, issuers, null)

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == identity.alias) arrayOf(identity.certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == identity.alias) identity.privateKey else null
        }

        val trustManager = object : X509ExtendedTrustManager() {
            private fun verifyPeerChain(chain: Array<out X509Certificate>?) {
                if (chain.isNullOrEmpty() || chain.size != 1) {
                    throw CertificateException("Peer Direct requires a single self-signed leaf certificate")
                }
                val leaf = chain[0]
                PeerDirectCrypto.validateSelfSignedP256LeafCert(leaf, nowMs())
                val pin = PeerDirectCrypto.spkiSha256(leaf.publicKey)
                if (pin == identity.spkiSha256) {
                    throw CertificateException("Peer certificate matches local device identity")
                }
                val trusted = trustStore.findByPin(domain, pin)
                    ?: throw CertificateException("Peer SPKI pin is not trusted in current pairing domain")
                if (trusted.deviceId == domain.localDeviceId) {
                    throw CertificateException("Peer deviceId cannot match local deviceId")
                }
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                verifyPeerChain(chain)

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                verifyPeerChain(chain)

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
                verifyPeerChain(chain)

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
                verifyPeerChain(chain)

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
                verifyPeerChain(chain)

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
                verifyPeerChain(chain)

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(keyManager), arrayOf(trustManager), SecureRandom())
            // Disable session cache so TLS resumption never bypasses full certificate verification.
            runCatching { serverSessionContext.sessionCacheSize = 1; serverSessionContext.sessionTimeout = 1 }
            runCatching { clientSessionContext.sessionCacheSize = 1; clientSessionContext.sessionTimeout = 1 }
        }
    }
}
