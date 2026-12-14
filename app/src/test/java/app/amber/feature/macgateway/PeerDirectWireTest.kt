package app.amber.feature.macgateway

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PeerDirectWireTest {

    companion object {
        // Exact §7 cross-platform shared JSONL test vectors (line endings excluded).
        const val HELLO_PHONE_A =
            """{"type":"hello","v":1,"from":"phone-a","to":"phone-b","nonce":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","platform":"ios","name":"iPhone","features":["rpc","transfer"],"tools":[],"consent":{}}"""
        const val HELLO_PHONE_B =
            """{"type":"hello","v":1,"from":"phone-b","to":"phone-a","nonce":"AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=","platform":"android","name":"Xiaomi","features":["rpc","transfer","screen"],"tools":["android_virtual_screen_run"],"consent":{"virtualScreen":true}}"""
        const val RPC_REQUEST_LINE =
            """{"type":"rpc.request","invocationId":"11111111-1111-4111-8111-111111111111","deadlineAt":1800000060000,"request":{"tool":"android_virtual_screen_run","arguments":{"action":"open","appPackage":"example.test"},"waitSeconds":20,"conversationId":"c1"}}"""
        const val RPC_PROGRESS_LINE =
            """{"type":"rpc.progress","invocationId":"11111111-1111-4111-8111-111111111111","stage":"running","runId":"remote-vd-1"}"""
        const val RPC_RESPONSE_LINE =
            """{"type":"rpc.response","invocationId":"11111111-1111-4111-8111-111111111111","response":{"callId":"11111111-1111-4111-8111-111111111111","status":"completed","result":{"runId":"remote-vd-1"},"error":null}}"""
        const val TRANSFER_INIT_LINE =
            """{"type":"transfer.init","transferId":"00112233-4455-4677-8899-aabbccddeeff","kind":"file","filename":"abc.txt","mimeType":"text/plain","sizeBytes":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"}"""

        const val EXPECTED_SIGNING_INPUT_SHA256 =
            "4ad09aaed5e4e3579e8df461bc01e074cf9fd5319992cdf988e7e4879314f91d"

        const val EXPECTED_51_BYTE_BINARY_HEX =
            "41504431" +
                "02000030" +
                "00112233445546778899aabbccddeeff" +
                "00000001" +
                "0000000000000000" +
                "00000003" +
                "00000000" +
                "00000000" +
                "616263"
    }

    @Test
    fun `shared handshake signing input sha256 matches frozen contract vector exactly`() {
        val rawA = HELLO_PHONE_A.toByteArray(Charsets.UTF_8)
        val rawB = HELLO_PHONE_B.toByteArray(Charsets.UTF_8)

        val signingInput = PeerDirectCrypto.buildHandshakeSigningInput(
            signerHelloRawUtf8 = rawA,
            peerHelloRawUtf8 = rawB,
        )
        assertEquals(12 + 1 + 32 + 32, signingInput.size)
        assertEquals(0x00.toByte(), signingInput[12])
        assertEquals(EXPECTED_SIGNING_INPUT_SHA256, PeerDirectCrypto.sha256Hex(signingInput))

        // Real P-256 self-signed X.509 v3 cert sign & verify round-trip
        val now = 1_800_000_000_000L
        val identityProvider = InMemoryPeerDirectIdentityProvider(nowMs = { now })
        val domainA = PeerDirectDomainKey("cloud-1:fp", "phone-a")
        val idA = identityProvider.getOrCreateIdentity(domainA)

        assertEquals(3, idA.certificate.version)
        assertEquals(-1, idA.certificate.basicConstraints)
        assertTrue(idA.certificate.keyUsage[0])
        assertTrue("1.3.6.1.5.5.7.3.1" in idA.certificate.extendedKeyUsage)
        assertTrue("1.3.6.1.5.5.7.3.2" in idA.certificate.extendedKeyUsage)
        assertTrue(PeerDirectCrypto.isValidSpkiSha256(idA.spkiSha256))

        val sig = PeerDirectCrypto.signHandshake(idA.privateKey, rawA, rawB)
        assertTrue(PeerDirectCrypto.verifyHandshake(idA.certificate.publicKey, rawA, rawB, sig))
        // Swapped order MUST fail verification
        assertFalse(PeerDirectCrypto.verifyHandshake(idA.certificate.publicKey, rawB, rawA, sig))

        // Renewal before expiry preserves the exact SPKI fingerprint
        var fakeClock = now
        val renewProvider = InMemoryPeerDirectIdentityProvider(nowMs = { fakeClock })
        val initial = renewProvider.getOrCreateIdentity(domainA)
        fakeClock = now + 350L * 24L * 60L * 60L * 1_000L // within 30d renewal window
        val renewed = renewProvider.getOrCreateIdentity(domainA)
        assertEquals(initial.spkiSha256, renewed.spkiSha256)
        assertTrue(renewed.certificate.notAfter.time > initial.certificate.notAfter.time)
    }

    @Test
    fun `shared 51 byte binary transfer chunk vector encodes and decodes identically`() {
        val frame = PeerDirectWire.BinaryFrame(
            kind = PeerDirectWire.BINARY_KIND_TRANSFER_CHUNK,
            id = "00112233-4455-4677-8899-aabbccddeeff",
            seq = 1L,
            value = 0L,
            width = 0,
            height = 0,
            payload = "abc".toByteArray(Charsets.US_ASCII),
        )
        val encoded = PeerDirectWire.encodeBinaryFrame(frame)
        assertEquals(51, encoded.size)
        val hex = encoded.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        assertEquals(EXPECTED_51_BYTE_BINARY_HEX, hex)

        val decoded = PeerDirectWire.decodeBinaryFrame(encoded)
        assertEquals(frame.kind, decoded.kind)
        assertEquals(frame.id, decoded.id)
        assertEquals(frame.seq, decoded.seq)
        assertEquals(frame.value, decoded.value)
        assertEquals(0, decoded.width)
        assertEquals(0, decoded.height)
        assertArrayEquals(frame.payload, decoded.payload)
    }

    @Test
    fun `all six shared jsonl vectors decode and re-encode cleanly`() {
        val h1 = PeerDirectWire.decodeTextFrame(HELLO_PHONE_A.toByteArray(Charsets.UTF_8)) as PeerDirectWire.Hello
        assertEquals("phone-a", h1.from)
        assertEquals("phone-b", h1.to)
        assertEquals("ios", h1.platform)
        assertEquals(listOf("rpc", "transfer"), h1.features)

        val h2 = PeerDirectWire.decodeTextFrame(HELLO_PHONE_B.toByteArray(Charsets.UTF_8)) as PeerDirectWire.Hello
        assertEquals("phone-b", h2.from)
        assertEquals("android", h2.platform)
        assertEquals(listOf("rpc", "transfer", "screen"), h2.features)
        assertEquals(mapOf("virtualScreen" to true), h2.consent)

        val req = PeerDirectWire.decodeTextFrame(RPC_REQUEST_LINE.toByteArray(Charsets.UTF_8)) as PeerDirectWire.RpcRequest
        assertEquals("11111111-1111-4111-8111-111111111111", req.invocationId)
        assertEquals(1_800_000_060_000L, req.deadlineAt)
        assertEquals("android_virtual_screen_run", req.request.tool)
        assertEquals(20, req.request.waitSeconds)
        assertEquals("c1", req.request.conversationId)

        val prog = PeerDirectWire.decodeTextFrame(RPC_PROGRESS_LINE.toByteArray(Charsets.UTF_8)) as PeerDirectWire.RpcProgress
        assertEquals("running", prog.stage)
        assertEquals("remote-vd-1", prog.runId)

        val resp = PeerDirectWire.decodeTextFrame(RPC_RESPONSE_LINE.toByteArray(Charsets.UTF_8)) as PeerDirectWire.RpcResponse
        assertEquals("completed", resp.response.status)
        assertNull(resp.response.error)
        assertNotNull(resp.response.result)

        val init = PeerDirectWire.decodeTextFrame(TRANSFER_INIT_LINE.toByteArray(Charsets.UTF_8)) as PeerDirectWire.TransferInit
        assertEquals("00112233-4455-4677-8899-aabbccddeeff", init.transferId)
        assertEquals("file", init.kind)
        assertEquals(3L, init.sizeBytes)
        assertNull(init.invocationId)

        // Round-trip encode of all remaining frame types
        val extraFrames = listOf(
            PeerDirectWire.HelloAck(nonce = h1.nonce, sig = "AAAA"),
            PeerDirectWire.Ping(1L),
            PeerDirectWire.Pong(1L),
            PeerDirectWire.ScreenSubscribe(
                streamId = "22222222-2222-4222-8222-222222222222",
                runId = "remote-vd-1",
                invocationId = "11111111-1111-4111-8111-111111111111",
                maxEdgePx = 960,
                maxFps = 10,
            ),
            PeerDirectWire.ScreenAck("22222222-2222-4222-8222-222222222222", 7L),
            PeerDirectWire.ScreenUnsubscribe("22222222-2222-4222-8222-222222222222", "hidden"),
            PeerDirectWire.TransferAck("00112233-4455-4677-8899-aabbccddeeff", "ready", 0L),
            PeerDirectWire.TransferCommit("00112233-4455-4677-8899-aabbccddeeff"),
            PeerDirectWire.TransferCancel("00112233-4455-4677-8899-aabbccddeeff", "checksum"),
        )
        for (frame in extraFrames) {
            val bytes = PeerDirectWire.encodeTextFrame(frame)
            val parsed = PeerDirectWire.decodeTextFrame(bytes)
            assertEquals(frame.type, parsed.type)
        }
    }

    @Test
    fun `strict draft-07 validator rejects BOM, duplicate keys, schema violations, and oversize frames`() {
        // 1. UTF-8 BOM
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            """{"type":"ping","seq":1}""".toByteArray(Charsets.UTF_8)
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) { PeerDirectWire.decodeTextFrame(bomBytes) }

        // 2. Duplicate keys (top-level and nested)
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.decodeTextFrame("""{"type":"ping","seq":1,"seq":2}""".toByteArray())
        }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.decodeTextFrame(
                """{"type":"rpc.request","invocationId":"11111111-1111-4111-8111-111111111111","deadlineAt":1800000060000,"request":{"tool":"device_status","arguments":{"a":1,"a":2},"waitSeconds":10}}""".toByteArray(),
            )
        }

        // 3. Unknown frame type & extra properties
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.decodeTextFrame("""{"type":"unknown","seq":1}""".toByteArray())
        }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.decodeTextFrame("""{"type":"ping","seq":1,"extra":true}""".toByteArray())
        }

        // 4. oneOf violations on transfer.init & rpc.response
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            // file MUST NOT include invocationId
            PeerDirectWire.decodeTextFrame(
                """{"type":"transfer.init","transferId":"00112233-4455-4677-8899-aabbccddeeff","kind":"file","filename":"a.txt","mimeType":"text/plain","sizeBytes":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","invocationId":"11111111-1111-4111-8111-111111111111"}""".toByteArray(),
            )
        }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            // screenshot MUST be image/jpeg
            PeerDirectWire.decodeTextFrame(
                """{"type":"transfer.init","transferId":"00112233-4455-4677-8899-aabbccddeeff","kind":"screenshot","filename":"a.png","mimeType":"image/png","sizeBytes":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","invocationId":"11111111-1111-4111-8111-111111111111"}""".toByteArray(),
            )
        }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            // failed response MUST have result=null and non-null error
            PeerDirectWire.decodeTextFrame(
                """{"type":"rpc.response","invocationId":"11111111-1111-4111-8111-111111111111","response":{"callId":"11111111-1111-4111-8111-111111111111","status":"failed","result":{"x":1},"error":{"code":"err","message":"bad"}}}""".toByteArray(),
            )
        }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            // uppercase UUID forbidden
            PeerDirectWire.decodeTextFrame(
                """{"type":"transfer.commit","transferId":"00112233-4455-4677-8899-AABBCCDDEEFF"}""".toByteArray(),
            )
        }

        // 5. Text frame exceeding 131,072 bytes -> close 1009 MESSAGE_TOO_BIG
        val huge = ByteArray(PeerDirectWire.MAX_TEXT_FRAME_BYTES + 1) { ' '.code.toByte() }
        assertWireError(PeerDirectWire.WireErrorKind.MESSAGE_TOO_BIG) {
            PeerDirectWire.decodeTextFrame(huge)
        }

        // 6. Binary frame rejections: bad magic, non-zero flags, non-zero width on transfer, 0 width on screen
        val validChunk = PeerDirectWire.encodeBinaryFrame(
            PeerDirectWire.BinaryFrame(
                kind = PeerDirectWire.BINARY_KIND_TRANSFER_CHUNK,
                id = "00112233-4455-4677-8899-aabbccddeeff",
                seq = 1L,
                value = 0L,
                width = 0,
                height = 0,
                payload = byteArrayOf(1, 2, 3),
            ),
        )
        val badMagic = validChunk.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) { PeerDirectWire.decodeBinaryFrame(badMagic) }
        val badFlags = validChunk.copyOf().apply { this[5] = 1 }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) { PeerDirectWire.decodeBinaryFrame(badFlags) }
        val badTransferWidth = validChunk.copyOf().apply { this[41] = 1 }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) { PeerDirectWire.decodeBinaryFrame(badTransferWidth) }
        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.encodeBinaryFrame(
                PeerDirectWire.BinaryFrame(
                    kind = PeerDirectWire.BINARY_KIND_SCREEN_FRAME,
                    id = "00112233-4455-4677-8899-aabbccddeeff",
                    seq = 1L,
                    value = 100L,
                    width = 0,
                    height = 480,
                    payload = byteArrayOf(1, 2, 3),
                ),
            )
        }
    }

    @Test
    fun `trust store enforces bijection, self pin match, conflict rejection, and removal on full sync`() {
        val domain = PeerDirectDomainKey("cloud-1:fp", "android-1")
        val idProvider = InMemoryPeerDirectIdentityProvider()
        val selfPin = idProvider.getOrCreateIdentity(domain).spkiSha256
        val peerPinA = idProvider.getOrCreateIdentity(PeerDirectDomainKey("cloud-1:fp", "iphone-a")).spkiSha256
        val peerPinB = idProvider.getOrCreateIdentity(PeerDirectDomainKey("cloud-1:fp", "iphone-b")).spkiSha256

        val store = PeerDirectTrustStore()
        // Initial valid full sync
        val ok = store.replaceFromFullSync(
            domain = domain,
            localSpkiSha256 = selfPin,
            snapshots = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "android-1", platform = "android", peerDirect = PeerDirectInfo(1, selfPin)),
                DeviceCapabilitiesSnapshot(deviceId = "iphone-a", deviceName = "iPhone", platform = "ios", peerDirect = PeerDirectInfo(1, peerPinA)),
            ),
        )
        assertTrue(ok.accepted)
        assertEquals("iphone-a", store.findByPin(domain, peerPinA)?.deviceId)

        // Same deviceId attempting to swap pin MUST be rejected
        val pinSwap = store.replaceFromFullSync(
            domain = domain,
            localSpkiSha256 = selfPin,
            snapshots = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "iphone-a", platform = "ios", peerDirect = PeerDirectInfo(1, peerPinB)),
            ),
        )
        assertFalse(pinSwap.accepted)
        assertEquals("peer_pin_conflict", pinSwap.rejectionReason)
        assertEquals(peerPinA, store.findByDeviceId(domain, "iphone-a")?.spkiSha256)

        // Duplicate pin across two deviceIds MUST be rejected
        val dupPin = store.replaceFromFullSync(
            domain = domain,
            localSpkiSha256 = selfPin,
            snapshots = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "iphone-a", platform = "ios", peerDirect = PeerDirectInfo(1, peerPinA)),
                DeviceCapabilitiesSnapshot(deviceId = "iphone-b", platform = "ios", peerDirect = PeerDirectInfo(1, peerPinA)),
            ),
        )
        assertFalse(dupPin.accepted)
        assertEquals("duplicate_spki_pin", dupPin.rejectionReason)

        // Full sync omitting removed peer deletes it and reports removedPeerIds
        val removed = store.replaceFromFullSync(
            domain = domain,
            localSpkiSha256 = selfPin,
            snapshots = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "android-1", platform = "android", peerDirect = PeerDirectInfo(1, selfPin)),
            ),
        )
        assertTrue(removed.accepted)
        assertEquals(setOf("iphone-a"), removed.removedPeerIds)
        assertNull(store.findByDeviceId(domain, "iphone-a"))
    }

    @Test
    fun `full membership without our pin cannot revoke or replace trust`() {
        val domain = PeerDirectDomainKey("cloud", "self")
        val store = PeerDirectTrustStore()
        val pin = InMemoryPeerDirectIdentityProvider().getOrCreateIdentity(domain).spkiSha256
        for (snapshots in listOf(emptyList(), listOf(DeviceCapabilitiesSnapshot(deviceId = "self")))) {
            assertFalse(store.replaceFromFullSync(domain, pin, snapshots).accepted)
        }
    }

    @Test
    fun `reject conflicting RPC identities and incomplete hello capabilities`() {
        val mismatched = RPC_RESPONSE_LINE.replaceFirst("11111111-", "22222222-")
        for (raw in listOf(mismatched, HELLO_PHONE_A.replace("rpc", "screen"), HELLO_PHONE_A.replace("transfer", "screen"))) {
            assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) { PeerDirectWire.decodeTextFrame(raw.toByteArray()) }
        }
    }

    @Test
    fun `empty error message encodes safely and empty binary payload returns protocol error 1002`() {
        val inv = "11111111-1111-4111-8111-111111111111"
        val encoded = PeerDirectWire.encodeTextFrame(
            PeerDirectWire.RpcResponse(
                invocationId = inv,
                response = DeviceCallStatusResponse(
                    callId = inv,
                    status = CrossDeviceUnifiedContract.CALL_STATUS_FAILED,
                    error = DeviceCallError(code = "device_error", message = ""),
                ),
            ),
        )
        val decoded = PeerDirectWire.decodeTextFrame(encoded) as PeerDirectWire.RpcResponse
        assertTrue(decoded.response.error!!.message.isNotEmpty())

        assertWireError(PeerDirectWire.WireErrorKind.PROTOCOL_ERROR) {
            PeerDirectWire.encodeBinaryFrame(
                PeerDirectWire.BinaryFrame(
                    kind = PeerDirectWire.BINARY_KIND_TRANSFER_CHUNK,
                    id = "00112233-4455-4677-8899-aabbccddeeff",
                    seq = 1L,
                    value = 0L,
                    width = 0,
                    height = 0,
                    payload = ByteArray(0),
                ),
            )
        }
    }

    private fun assertWireError(expected: PeerDirectWire.WireErrorKind, block: () -> Unit) {
        try {
            block()
            fail("Expected WireException($expected) but succeeded")
        } catch (ex: PeerDirectWire.WireException) {
            assertEquals(expected, ex.kind)
        }
    }
}
