package app.amber.feature.macgateway

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Frozen Peer Direct v1 wire codec & Draft-07 strict validator (Contract §4.1, §4.2, §4.3).
 */
object PeerDirectWire {
    const val MAX_TEXT_FRAME_BYTES = 131_072
    const val MAX_RPC_PAYLOAD_BYTES = 65_536
    const val MAX_SCREEN_FRAME_PAYLOAD_BYTES = 524_288
    const val MAX_TRANSFER_CHUNK_BYTES = 65_536
    const val MAX_TRANSFER_SIZE_BYTES = 536_870_912L
    const val MAX_TOOL_SPECS_BYTES = 16_384
    const val BINARY_HEADER_BYTES = 48

    const val WS_CLOSE_PROTOCOL_ERROR = 1002
    const val WS_CLOSE_MESSAGE_TOO_BIG = 1009

    const val BINARY_KIND_SCREEN_FRAME: Byte = 1
    const val BINARY_KIND_TRANSFER_CHUNK: Byte = 2

    private val BINARY_MAGIC = byteArrayOf(0x41, 0x50, 0x44, 0x31) // "APD1"
    private const val MAX_JSON_SAFE_INT = 9_007_199_254_740_991L
    private const val MAX_SEQ = 4_294_967_295L

    private val ID_REGEX = Regex("^[^\\u0000-\\u001f\\u007f]+$")
    private val UUID_V4_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    private val NONCE_REGEX = Regex("^[A-Za-z0-9+/]{43}=$")
    private val SIG_REGEX = Regex("^[A-Za-z0-9+/]+={0,2}$")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

    private val PLATFORMS = setOf("ios", "android")
    private val FEATURES = setOf("rpc", "transfer", "screen")
    private val RPC_STAGES = setOf("accepted", "running")
    private val RESPONSE_STATUSES = setOf("pending", "completed", "failed")
    private val UNSUB_REASONS = setOf("hidden", "stop", "ended", "denied", "timeout", "unavailable")
    private val TRANSFER_KINDS = setOf("file", "screenshot")
    private val TRANSFER_STATES = setOf("ready", "received", "committed")
    private val TRANSFER_CANCEL_CODES = setOf(
        "cancelled", "denied", "invalid", "no_space", "checksum", "timeout", "conflict", "busy",
    )

    private val strictJson = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
    }

    enum class WireErrorKind(val wsCloseCode: Int) {
        PROTOCOL_ERROR(WS_CLOSE_PROTOCOL_ERROR),
        MESSAGE_TOO_BIG(WS_CLOSE_MESSAGE_TOO_BIG),
    }

    class WireException(
        val kind: WireErrorKind,
        message: String,
    ) : IllegalArgumentException(message)

    sealed interface Frame {
        val type: String
    }

    data class Hello(
        val v: Int = PeerDirectContract.VERSION,
        val from: String,
        val to: String,
        val nonce: String,
        val platform: String,
        val name: String,
        val features: List<String>,
        val tools: List<String>,
        val consent: Map<String, Boolean>,
        val toolSpecs: List<JsonObject>? = null,
        val rawUtf8: ByteArray? = null,
    ) : Frame {
        override val type: String = "hello"
    }

    data class HelloAck(
        val nonce: String,
        val sig: String,
    ) : Frame {
        override val type: String = "hello_ack"
    }

    data class Ping(val seq: Long) : Frame {
        override val type: String = "ping"
    }

    data class Pong(val seq: Long) : Frame {
        override val type: String = "pong"
    }

    data class RpcRequest(
        val invocationId: String,
        val deadlineAt: Long,
        val request: DeviceCallCreateRequest,
    ) : Frame {
        override val type: String = "rpc.request"
    }

    data class RpcProgress(
        val invocationId: String,
        val stage: String,
        val runId: String? = null,
    ) : Frame {
        override val type: String = "rpc.progress"
    }

    data class RpcResponse(
        val invocationId: String,
        val response: DeviceCallStatusResponse,
        val transferId: String? = null,
    ) : Frame {
        override val type: String = "rpc.response"
    }

    data class ScreenSubscribe(
        val streamId: String,
        val runId: String,
        val invocationId: String,
        val maxEdgePx: Int,
        val maxFps: Int,
    ) : Frame {
        override val type: String = "screen.subscribe"
    }

    data class ScreenAck(
        val streamId: String,
        val seq: Long,
    ) : Frame {
        override val type: String = "screen.ack"
    }

    data class ScreenUnsubscribe(
        val streamId: String,
        val reason: String,
    ) : Frame {
        override val type: String = "screen.unsubscribe"
    }

    data class TransferInit(
        val transferId: String,
        val kind: String,
        val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256: String,
        val invocationId: String? = null,
    ) : Frame {
        override val type: String = "transfer.init"
    }

    data class TransferAck(
        val transferId: String,
        val state: String,
        val nextOffset: Long,
    ) : Frame {
        override val type: String = "transfer.ack"
    }

    data class TransferCommit(
        val transferId: String,
    ) : Frame {
        override val type: String = "transfer.commit"
    }

    data class TransferCancel(
        val transferId: String,
        val code: String,
    ) : Frame {
        override val type: String = "transfer.cancel"
    }

    data class BinaryFrame(
        val kind: Byte,
        val id: String,
        val seq: Long,
        val value: Long,
        val width: Int,
        val height: Int,
        val payload: ByteArray,
    )

    // -------------------------------------------------------------------------
    // Text Frame Encoding
    // -------------------------------------------------------------------------

    fun encodeTextFrame(frame: Frame): ByteArray {
        val obj = when (frame) {
            is Hello -> buildJsonObject {
                put("type", "hello")
                put("v", frame.v)
                put("from", frame.from)
                put("to", frame.to)
                put("nonce", frame.nonce)
                put("platform", frame.platform)
                put("name", frame.name)
                put("features", buildJsonArray { frame.features.forEach { add(JsonPrimitive(it)) } })
                put("tools", buildJsonArray { frame.tools.forEach { add(JsonPrimitive(it)) } })
                put("consent", buildJsonObject { frame.consent.forEach { (k, v) -> put(k, v) } })
                if (frame.toolSpecs != null) {
                    put("toolSpecs", JsonArray(frame.toolSpecs))
                }
            }
            is HelloAck -> buildJsonObject {
                put("type", "hello_ack")
                put("nonce", frame.nonce)
                put("sig", frame.sig)
            }
            is Ping -> buildJsonObject {
                put("type", "ping")
                put("seq", frame.seq)
            }
            is Pong -> buildJsonObject {
                put("type", "pong")
                put("seq", frame.seq)
            }
            is RpcRequest -> buildJsonObject {
                put("type", "rpc.request")
                put("invocationId", frame.invocationId)
                put("deadlineAt", frame.deadlineAt)
                put(
                    "request",
                    buildJsonObject {
                        put("tool", frame.request.tool)
                        put("arguments", frame.request.arguments)
                        put("waitSeconds", frame.request.waitSeconds)
                        if (frame.request.conversationId != null) {
                            put("conversationId", frame.request.conversationId)
                        }
                    },
                )
            }
            is RpcProgress -> buildJsonObject {
                put("type", "rpc.progress")
                put("invocationId", frame.invocationId)
                put("stage", frame.stage)
                if (frame.runId != null) put("runId", frame.runId)
            }
            is RpcResponse -> buildJsonObject {
                put("type", "rpc.response")
                put("invocationId", frame.invocationId)
                put("response", encodeRpcResponseBody(frame.response))
                if (frame.transferId != null) put("transferId", frame.transferId)
            }
            is ScreenSubscribe -> buildJsonObject {
                put("type", "screen.subscribe")
                put("streamId", frame.streamId)
                put("runId", frame.runId)
                put("invocationId", frame.invocationId)
                put("maxEdgePx", frame.maxEdgePx)
                put("maxFps", frame.maxFps)
            }
            is ScreenAck -> buildJsonObject {
                put("type", "screen.ack")
                put("streamId", frame.streamId)
                put("seq", frame.seq)
            }
            is ScreenUnsubscribe -> buildJsonObject {
                put("type", "screen.unsubscribe")
                put("streamId", frame.streamId)
                put("reason", frame.reason)
            }
            is TransferInit -> buildJsonObject {
                put("type", "transfer.init")
                put("transferId", frame.transferId)
                put("kind", frame.kind)
                put("filename", frame.filename)
                put("mimeType", frame.mimeType)
                put("sizeBytes", frame.sizeBytes)
                put("sha256", frame.sha256)
                if (frame.invocationId != null) put("invocationId", frame.invocationId)
            }
            is TransferAck -> buildJsonObject {
                put("type", "transfer.ack")
                put("transferId", frame.transferId)
                put("state", frame.state)
                put("nextOffset", frame.nextOffset)
            }
            is TransferCommit -> buildJsonObject {
                put("type", "transfer.commit")
                put("transferId", frame.transferId)
            }
            is TransferCancel -> buildJsonObject {
                put("type", "transfer.cancel")
                put("transferId", frame.transferId)
                put("code", frame.code)
            }
        }
        val raw = obj.toString().toByteArray(Charsets.UTF_8)
        if (raw.size > MAX_TEXT_FRAME_BYTES) {
            throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "Encoded text frame exceeds $MAX_TEXT_FRAME_BYTES bytes")
        }
        // Validate outgoing frame against our own strict schema so we never emit non-conforming wire bytes.
        decodeTextFrame(raw)
        return raw
    }

    private fun encodeRpcResponseBody(response: DeviceCallStatusResponse): JsonObject = buildJsonObject {
        put("callId", response.callId)
        put("status", response.status)
        when (response.status) {
            CrossDeviceUnifiedContract.CALL_STATUS_PENDING -> {
                put("result", JsonNull)
                put("error", JsonNull)
            }
            CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED -> {
                put("result", response.result ?: JsonObject(emptyMap()))
                put("error", JsonNull)
            }
            CrossDeviceUnifiedContract.CALL_STATUS_FAILED -> {
                put("result", JsonNull)
                val err = response.error ?: DeviceCallError("error", "failed")
                put(
                    "error",
                    buildJsonObject {
                        put("code", err.code.take(64).ifBlank { "error" })
                        put("message", err.message.take(240).ifBlank { "failed" })
                    },
                )
            }
            else -> {
                put("result", response.result ?: JsonNull)
                put("error", JsonNull)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Text Frame Decoding & Strict Draft-07 Schema Validation
    // -------------------------------------------------------------------------

    fun decodeTextFrame(rawUtf8: ByteArray): Frame {
        if (rawUtf8.size > MAX_TEXT_FRAME_BYTES) {
            throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "Text frame exceeds $MAX_TEXT_FRAME_BYTES bytes")
        }
        if (rawUtf8.isEmpty()) {
            throw WireException(WireErrorKind.PROTOCOL_ERROR, "Empty text frame")
        }
        // Reject UTF-8 BOM
        if (rawUtf8.size >= 3 &&
            rawUtf8[0] == 0xEF.toByte() &&
            rawUtf8[1] == 0xBB.toByte() &&
            rawUtf8[2] == 0xBF.toByte()
        ) {
            throw WireException(WireErrorKind.PROTOCOL_ERROR, "UTF-8 BOM is forbidden")
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawUtf8))
                .toString()
        } catch (_: Exception) {
            throw WireException(WireErrorKind.PROTOCOL_ERROR, "Malformed UTF-8")
        }
        if (text.startsWith('\uFEFF')) {
            throw WireException(WireErrorKind.PROTOCOL_ERROR, "BOM is forbidden")
        }

        // Strict JSON scan: rejects duplicate keys at every nesting level, non-finite numbers, trailing tokens.
        StrictJsonValidator.validateObject(text)

        val root = try {
            strictJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            throw WireException(WireErrorKind.PROTOCOL_ERROR, "Invalid JSON: ${e.message}")
        } ?: throw WireException(WireErrorKind.PROTOCOL_ERROR, "Root must be a JSON object")

        val type = root.reqString("type")
        return when (type) {
            "hello" -> parseHello(root, rawUtf8)
            "hello_ack" -> parseHelloAck(root)
            "ping" -> parsePing(root)
            "pong" -> parsePong(root)
            "rpc.request" -> parseRpcRequest(root)
            "rpc.progress" -> parseRpcProgress(root)
            "rpc.response" -> parseRpcResponse(root)
            "screen.subscribe" -> parseScreenSubscribe(root)
            "screen.ack" -> parseScreenAck(root)
            "screen.unsubscribe" -> parseScreenUnsubscribe(root)
            "transfer.init" -> parseTransferInit(root)
            "transfer.ack" -> parseTransferAck(root)
            "transfer.commit" -> parseTransferCommit(root)
            "transfer.cancel" -> parseTransferCancel(root)
            else -> throw WireException(WireErrorKind.PROTOCOL_ERROR, "Unknown frame type: $type")
        }
    }

    private fun parseHello(obj: JsonObject, rawUtf8: ByteArray): Hello {
        obj.requireKeys(
            required = setOf("type", "v", "from", "to", "nonce", "platform", "name", "features", "tools", "consent"),
            optional = setOf("toolSpecs"),
        )
        val v = obj.reqSafeInt("v")
        if (v != 1L) protocolError("hello.v must be 1")
        val from = obj.reqId("from")
        val to = obj.reqId("to")
        val nonce = obj.reqNonce("nonce")
        val platform = obj.reqString("platform")
        if (platform !in PLATFORMS) protocolError("Invalid platform")
        val name = obj.reqString("name")
        if (name.isEmpty() || name.length > 160) protocolError("Invalid hello.name length")
        val featuresArr = obj.reqArray("features")
        if (featuresArr.size > 3) protocolError("Too many features")
        val features = featuresArr.map { elem ->
            val s = elem.asStrictString("features[]")
            if (s !in FEATURES) protocolError("Invalid feature: $s")
            s
        }
        if (features.toSet().size != features.size) protocolError("Duplicate features")
        if ("rpc" !in features || "transfer" !in features || ("screen" in features && platform != "android")) {
            protocolError("Invalid platform capabilities")
        }
        val toolsArr = obj.reqArray("tools")
        if (toolsArr.size > 64) protocolError("Too many tools")
        val tools = toolsArr.map { elem ->
            val s = elem.asStrictString("tools[]")
            if (!isValidId(s)) protocolError("Invalid tool id: $s")
            s
        }
        if (tools.toSet().size != tools.size) protocolError("Duplicate tools")
        val consentObj = obj.reqObject("consent")
        val consent = LinkedHashMap<String, Boolean>(consentObj.size)
        consentObj.forEach { (k, vElem) ->
            val prim = vElem as? JsonPrimitive ?: protocolError("consent.$k must be boolean")
            if (prim.isString) protocolError("consent.$k must be boolean")
            val b = prim.booleanOrNull ?: protocolError("consent.$k must be boolean")
            consent[k] = b
        }
        val toolSpecs: List<JsonObject>? = if ("toolSpecs" in obj) {
            val arr = obj.reqArray("toolSpecs")
            if (arr.size > 64) protocolError("Too many toolSpecs")
            val specsBytes = arr.toString().toByteArray(Charsets.UTF_8).size
            if (specsBytes > MAX_TOOL_SPECS_BYTES) {
                throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "toolSpecs exceeds $MAX_TOOL_SPECS_BYTES bytes")
            }
            arr.map { item -> item as? JsonObject ?: protocolError("toolSpecs item must be object") }
        } else null

        return Hello(
            v = 1,
            from = from,
            to = to,
            nonce = nonce,
            platform = platform,
            name = name,
            features = features,
            tools = tools,
            consent = consent,
            toolSpecs = toolSpecs,
            rawUtf8 = rawUtf8.copyOf(),
        )
    }

    private fun parseHelloAck(obj: JsonObject): HelloAck {
        obj.requireKeys(required = setOf("type", "nonce", "sig"))
        val nonce = obj.reqNonce("nonce")
        val sig = obj.reqString("sig")
        if (sig.isEmpty() || sig.length > 96 || !SIG_REGEX.matches(sig)) {
            protocolError("Invalid hello_ack.sig")
        }
        return HelloAck(nonce = nonce, sig = sig)
    }

    private fun parsePing(obj: JsonObject): Ping {
        obj.requireKeys(required = setOf("type", "seq"))
        return Ping(seq = obj.reqSeq("seq"))
    }

    private fun parsePong(obj: JsonObject): Pong {
        obj.requireKeys(required = setOf("type", "seq"))
        return Pong(seq = obj.reqSeq("seq"))
    }

    private fun parseRpcRequest(obj: JsonObject): RpcRequest {
        obj.requireKeys(required = setOf("type", "invocationId", "deadlineAt", "request"))
        val invocationId = obj.reqUuidV4("invocationId")
        val deadlineAt = obj.reqSafeInt("deadlineAt")
        if (deadlineAt < 1L || deadlineAt > MAX_JSON_SAFE_INT) protocolError("Invalid deadlineAt")
        val reqObj = obj.reqObject("request")
        val reqBytes = reqObj.toString().toByteArray(Charsets.UTF_8).size
        if (reqBytes > MAX_RPC_PAYLOAD_BYTES) {
            throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "rpc.request.request exceeds $MAX_RPC_PAYLOAD_BYTES bytes")
        }
        reqObj.requireKeys(
            required = setOf("tool", "arguments", "waitSeconds"),
            optional = setOf("conversationId"),
        )
        val tool = reqObj.reqId("tool")
        val arguments = reqObj.reqObject("arguments")
        val waitSeconds = reqObj.reqSafeInt("waitSeconds")
        if (waitSeconds !in 0L..25L) protocolError("waitSeconds out of range 0..25")
        val conversationId: String? = if ("conversationId" in reqObj) {
            val elem = reqObj["conversationId"]
            if (elem == JsonNull) null else {
                val s = elem.asStrictString("conversationId")
                if (!isValidId(s)) protocolError("Invalid conversationId")
                s
            }
        } else null
        return RpcRequest(
            invocationId = invocationId,
            deadlineAt = deadlineAt,
            request = DeviceCallCreateRequest(
                tool = tool,
                arguments = arguments,
                waitSeconds = waitSeconds.toInt(),
                conversationId = conversationId,
            ),
        )
    }

    private fun parseRpcProgress(obj: JsonObject): RpcProgress {
        obj.requireKeys(required = setOf("type", "invocationId", "stage"), optional = setOf("runId"))
        val invocationId = obj.reqUuidV4("invocationId")
        val stage = obj.reqString("stage")
        if (stage !in RPC_STAGES) protocolError("Invalid rpc.progress.stage")
        val runId = if ("runId" in obj) obj.reqId("runId") else null
        return RpcProgress(invocationId = invocationId, stage = stage, runId = runId)
    }

    private fun parseRpcResponse(obj: JsonObject): RpcResponse {
        obj.requireKeys(required = setOf("type", "invocationId", "response"), optional = setOf("transferId"))
        val invocationId = obj.reqUuidV4("invocationId")
        val transferId = if ("transferId" in obj) obj.reqUuidV4("transferId") else null
        val respObj = obj.reqObject("response")
        val respBytes = respObj.toString().toByteArray(Charsets.UTF_8).size
        if (respBytes > MAX_RPC_PAYLOAD_BYTES) {
            throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "rpc.response.response exceeds $MAX_RPC_PAYLOAD_BYTES bytes")
        }
        respObj.requireKeys(required = setOf("callId", "status", "result", "error"))
        val callId = respObj.reqUuidV4("callId")
        if (callId != invocationId) protocolError("Mismatched response callId")
        val status = respObj.reqString("status")
        if (status !in RESPONSE_STATUSES) protocolError("Invalid response.status")
        val resultElem = respObj["result"] ?: protocolError("Missing response.result")
        val errorElem = respObj["error"] ?: protocolError("Missing response.error")

        val parsedError: DeviceCallError? = when (errorElem) {
            JsonNull -> null
            is JsonObject -> {
                errorElem.requireKeys(required = setOf("code", "message"))
                val code = errorElem.reqString("code")
                if (code.isEmpty() || code.length > 64) protocolError("Invalid error.code")
                val msg = errorElem.reqString("message")
                if (msg.isEmpty() || msg.length > 240) protocolError("Invalid error.message")
                DeviceCallError(code = code, message = msg)
            }
            else -> protocolError("response.error must be object or null")
        }

        // Draft-07 oneOf constraint on response status / result / error
        when (status) {
            "pending" -> {
                if (resultElem != JsonNull || parsedError != null) {
                    protocolError("pending response must have result=null and error=null")
                }
            }
            "completed" -> {
                if (parsedError != null) {
                    protocolError("completed response must have error=null")
                }
            }
            "failed" -> {
                if (resultElem != JsonNull || parsedError == null) {
                    protocolError("failed response must have result=null and non-null error")
                }
            }
        }

        return RpcResponse(
            invocationId = invocationId,
            response = DeviceCallStatusResponse(
                callId = callId,
                status = status,
                result = resultElem.takeUnless { it == JsonNull },
                error = parsedError,
            ),
            transferId = transferId,
        )
    }

    private fun parseScreenSubscribe(obj: JsonObject): ScreenSubscribe {
        obj.requireKeys(required = setOf("type", "streamId", "runId", "invocationId", "maxEdgePx", "maxFps"))
        val streamId = obj.reqUuidV4("streamId")
        val runId = obj.reqId("runId")
        val invocationId = obj.reqUuidV4("invocationId")
        val maxEdgePx = obj.reqSafeInt("maxEdgePx")
        if (maxEdgePx !in 360L..1280L) protocolError("maxEdgePx out of range 360..1280")
        val maxFps = obj.reqSafeInt("maxFps")
        if (maxFps !in 1L..12L) protocolError("maxFps out of range 1..12")
        return ScreenSubscribe(
            streamId = streamId,
            runId = runId,
            invocationId = invocationId,
            maxEdgePx = maxEdgePx.toInt(),
            maxFps = maxFps.toInt(),
        )
    }

    private fun parseScreenAck(obj: JsonObject): ScreenAck {
        obj.requireKeys(required = setOf("type", "streamId", "seq"))
        return ScreenAck(streamId = obj.reqUuidV4("streamId"), seq = obj.reqSeq("seq"))
    }

    private fun parseScreenUnsubscribe(obj: JsonObject): ScreenUnsubscribe {
        obj.requireKeys(required = setOf("type", "streamId", "reason"))
        val reason = obj.reqString("reason")
        if (reason !in UNSUB_REASONS) protocolError("Invalid screen.unsubscribe.reason")
        return ScreenUnsubscribe(streamId = obj.reqUuidV4("streamId"), reason = reason)
    }

    private fun parseTransferInit(obj: JsonObject): TransferInit {
        obj.requireKeys(
            required = setOf("type", "transferId", "kind", "filename", "mimeType", "sizeBytes", "sha256"),
            optional = setOf("invocationId"),
        )
        val transferId = obj.reqUuidV4("transferId")
        val kind = obj.reqString("kind")
        if (kind !in TRANSFER_KINDS) protocolError("Invalid transfer.kind")
        val filename = obj.reqString("filename")
        if (filename.isEmpty() || filename.length > 200) protocolError("Invalid filename length")
        val mimeType = obj.reqString("mimeType")
        if (mimeType.isEmpty() || mimeType.length > 128) protocolError("Invalid mimeType length")
        val sizeBytes = obj.reqSafeInt("sizeBytes")
        if (sizeBytes !in 1L..MAX_TRANSFER_SIZE_BYTES) protocolError("sizeBytes out of range")
        val sha256 = obj.reqString("sha256")
        if (!SHA256_HEX_REGEX.matches(sha256)) protocolError("Invalid sha256 hex")
        val hasInvocationId = "invocationId" in obj
        val invocationId = if (hasInvocationId) obj.reqUuidV4("invocationId") else null

        // Draft-07 oneOf: file MUST NOT have invocationId; screenshot MUST have invocationId AND mimeType=image/jpeg
        when (kind) {
            "file" -> if (hasInvocationId) protocolError("file transfer must not include invocationId")
            "screenshot" -> {
                if (!hasInvocationId) protocolError("screenshot transfer requires invocationId")
                if (mimeType != "image/jpeg") protocolError("screenshot transfer requires mimeType image/jpeg")
            }
        }
        return TransferInit(
            transferId = transferId,
            kind = kind,
            filename = filename,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            invocationId = invocationId,
        )
    }

    private fun parseTransferAck(obj: JsonObject): TransferAck {
        obj.requireKeys(required = setOf("type", "transferId", "state", "nextOffset"))
        val state = obj.reqString("state")
        if (state !in TRANSFER_STATES) protocolError("Invalid transfer.ack.state")
        val nextOffset = obj.reqSafeInt("nextOffset")
        if (nextOffset !in 0L..MAX_TRANSFER_SIZE_BYTES) protocolError("nextOffset out of range")
        return TransferAck(
            transferId = obj.reqUuidV4("transferId"),
            state = state,
            nextOffset = nextOffset,
        )
    }

    private fun parseTransferCommit(obj: JsonObject): TransferCommit {
        obj.requireKeys(required = setOf("type", "transferId"))
        return TransferCommit(transferId = obj.reqUuidV4("transferId"))
    }

    private fun parseTransferCancel(obj: JsonObject): TransferCancel {
        obj.requireKeys(required = setOf("type", "transferId", "code"))
        val code = obj.reqString("code")
        if (code !in TRANSFER_CANCEL_CODES) protocolError("Invalid transfer.cancel.code")
        return TransferCancel(transferId = obj.reqUuidV4("transferId"), code = code)
    }

    // -------------------------------------------------------------------------
    // Binary Frame Codec (§4.3)
    // -------------------------------------------------------------------------

    fun encodeBinaryFrame(frame: BinaryFrame): ByteArray {
        validateBinaryFields(
            kind = frame.kind,
            id = frame.id,
            seq = frame.seq,
            value = frame.value,
            payloadBytes = frame.payload.size,
            width = frame.width,
            height = frame.height,
        )
        val idBytes = uuidToBytesBigEndian(frame.id)
        val out = ByteArray(BINARY_HEADER_BYTES + frame.payload.size)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        buf.put(BINARY_MAGIC)                        // 0..3
        buf.put(frame.kind)                          // 4
        buf.put(0.toByte())                          // 5 flags
        buf.putShort(BINARY_HEADER_BYTES.toShort())  // 6..7
        buf.put(idBytes)                             // 8..23
        buf.putInt(frame.seq.toInt())                // 24..27
        buf.putLong(frame.value)                     // 28..35
        buf.putInt(frame.payload.size)               // 36..39
        buf.putShort(frame.width.toShort())          // 40..41
        buf.putShort(frame.height.toShort())         // 42..43
        buf.putInt(0)                                // 44..47 reserved
        buf.put(frame.payload)                       // 48..
        return out
    }

    fun decodeBinaryFrame(bytes: ByteArray): BinaryFrame {
        if (bytes.size < BINARY_HEADER_BYTES) {
            protocolError("Binary frame shorter than $BINARY_HEADER_BYTES bytes")
        }
        val maxAllowed = BINARY_HEADER_BYTES + MAX_SCREEN_FRAME_PAYLOAD_BYTES
        if (bytes.size > maxAllowed) {
            throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "Binary frame exceeds max size")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until 4) {
            if (buf.get() != BINARY_MAGIC[i]) protocolError("Invalid binary magic")
        }
        val kind = buf.get()
        val flags = buf.get()
        if (flags != 0.toByte()) protocolError("Non-zero binary flags")
        val headerBytes = buf.short.toInt() and 0xFFFF
        if (headerBytes != BINARY_HEADER_BYTES) protocolError("Invalid headerBytes: $headerBytes")
        val idBytes = ByteArray(16)
        buf.get(idBytes)
        val id = bytesToUuidBigEndian(idBytes)
        val seq = buf.int.toLong() and 0xFFFF_FFFFL
        val value = buf.long
        val payloadBytesLong = buf.int.toLong() and 0xFFFF_FFFFL
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        val reserved = buf.int
        if (reserved != 0) protocolError("Non-zero reserved field")
        val expectedPayloadBytes = (bytes.size - BINARY_HEADER_BYTES).toLong()
        if (payloadBytesLong != expectedPayloadBytes) {
            protocolError("payloadBytes mismatch: header=$payloadBytesLong actual=$expectedPayloadBytes")
        }
        val payloadBytes = payloadBytesLong.toInt()
        validateBinaryFields(kind, id, seq, value, payloadBytes, width, height)
        val payload = ByteArray(payloadBytes)
        buf.get(payload)
        return BinaryFrame(
            kind = kind,
            id = id,
            seq = seq,
            value = value,
            width = width,
            height = height,
            payload = payload,
        )
    }

    private fun validateBinaryFields(
        kind: Byte,
        id: String,
        seq: Long,
        value: Long,
        payloadBytes: Int,
        width: Int,
        height: Int,
    ) {
        if (!isValidUuidV4(id)) protocolError("Binary frame id must be lowercase UUIDv4")
        if (seq !in 1L..MAX_SEQ) protocolError("Binary frame seq out of range: $seq")
        if (value < 0L) protocolError("Binary frame value must be non-negative")
        when (kind) {
            BINARY_KIND_SCREEN_FRAME -> {
                if (payloadBytes < 1) protocolError("Screen frame payload must be non-empty")
                if (payloadBytes > MAX_SCREEN_FRAME_PAYLOAD_BYTES) {
                    throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "Screen frame payload size out of range: $payloadBytes")
                }
                if (width !in 1..65535 || height !in 1..65535) {
                    protocolError("Screen frame requires positive width/height")
                }
            }
            BINARY_KIND_TRANSFER_CHUNK -> {
                if (payloadBytes < 1) protocolError("Transfer chunk payload must be non-empty")
                if (payloadBytes > MAX_TRANSFER_CHUNK_BYTES) {
                    throw WireException(WireErrorKind.MESSAGE_TOO_BIG, "Transfer chunk size out of range: $payloadBytes")
                }
                if (width != 0 || height != 0) {
                    protocolError("Transfer chunk width/height must be 0")
                }
            }
            else -> protocolError("Unknown binary kind: $kind")
        }
    }

    fun uuidToBytesBigEndian(uuid: String): ByteArray {
        val hex = uuid.replace("-", "")
        require(hex.length == 32) { "Invalid UUID length" }
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = hexVal(hex[i * 2])
            val lo = hexVal(hex[i * 2 + 1])
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToUuidBigEndian(bytes: ByteArray): String {
        require(bytes.size == 16)
        val sb = StringBuilder(36)
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> protocolError("Invalid hex char in UUID")
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    fun isValidId(value: String): Boolean =
        value.length in 1..128 && ID_REGEX.matches(value)

    fun isValidUuidV4(value: String): Boolean =
        UUID_V4_REGEX.matches(value)

    fun generateUuidV4(): String =
        java.util.UUID.randomUUID().toString().lowercase()

    private fun JsonObject.requireKeys(
        required: Set<String>,
        optional: Set<String> = emptySet(),
    ) {
        for (req in required) {
            if (req !in this) protocolError("Missing required key: $req")
        }
        for (key in keys) {
            if (key !in required && key !in optional) {
                protocolError("Unexpected key: $key")
            }
        }
    }

    private fun JsonElement?.asStrictString(label: String): String {
        val prim = this as? JsonPrimitive ?: protocolError("$label must be string")
        if (!prim.isString) protocolError("$label must be string")
        return prim.content
    }

    private fun JsonObject.reqString(key: String): String = this[key].asStrictString(key)

    private fun JsonObject.reqId(key: String): String {
        val v = reqString(key)
        if (!isValidId(v)) protocolError("Invalid id for $key")
        return v
    }

    private fun JsonObject.reqUuidV4(key: String): String {
        val v = reqString(key)
        if (!isValidUuidV4(v)) protocolError("Invalid UUIDv4 for $key")
        return v
    }

    private fun JsonObject.reqNonce(key: String): String {
        val v = reqString(key)
        if (!NONCE_REGEX.matches(v) || PeerDirectCrypto.decodeNonceStrict(v) == null) {
            protocolError("Invalid nonce for $key")
        }
        return v
    }

    private fun JsonObject.reqSafeInt(key: String): Long {
        val prim = this[key] as? JsonPrimitive ?: protocolError("$key must be integer")
        if (prim.isString) protocolError("$key must be integer, not string")
        val raw = prim.content
        if ('.' in raw || 'e' in raw || 'E' in raw) protocolError("$key must be integer")
        val value = raw.toLongOrNull() ?: protocolError("$key is not a valid integer")
        if (value < -MAX_JSON_SAFE_INT || value > MAX_JSON_SAFE_INT) {
            protocolError("$key out of JSON safe integer range")
        }
        return value
    }

    private fun JsonObject.reqSeq(key: String): Long {
        val v = reqSafeInt(key)
        if (v !in 1L..MAX_SEQ) protocolError("Invalid seq: $v")
        return v
    }

    private fun JsonObject.reqObject(key: String): JsonObject =
        this[key] as? JsonObject ?: protocolError("$key must be object")

    private fun JsonObject.reqArray(key: String): JsonArray =
        this[key] as? JsonArray ?: protocolError("$key must be array")

    private fun protocolError(message: String): Nothing =
        throw WireException(WireErrorKind.PROTOCOL_ERROR, message)

    /**
     * Recursive-descent RFC 8259 JSON validator rejecting duplicate keys at any depth,
     * non-finite numbers, invalid escapes, or trailing data before kotlinx.serialization parses.
     */
    private object StrictJsonValidator {
        fun validateObject(src: String) {
            val parser = Parser(src)
            parser.skipWs()
            if (parser.peek() != '{') protocolError("Root must be JSON object")
            parser.parseObject(depth = 0)
            parser.skipWs()
            if (!parser.eof()) protocolError("Trailing characters after JSON object")
        }

        private class Parser(private val s: String) {
            private var i = 0
            private val n = s.length

            fun eof(): Boolean = i >= n
            fun peek(): Char = if (i < n) s[i] else '\u0000'

            fun skipWs() {
                while (i < n && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
            }

            fun parseValue(depth: Int) {
                if (depth > 64) protocolError("JSON nesting too deep")
                skipWs()
                if (eof()) protocolError("Unexpected EOF")
                when (s[i]) {
                    '{' -> parseObject(depth + 1)
                    '[' -> parseArray(depth + 1)
                    '"' -> parseString()
                    't' -> consumeLiteral("true")
                    'f' -> consumeLiteral("false")
                    'n' -> consumeLiteral("null")
                    '-', in '0'..'9' -> parseNumber()
                    else -> protocolError("Unexpected JSON token at $i")
                }
            }

            fun parseObject(depth: Int) {
                i++ // '{'
                skipWs()
                if (peek() == '}') {
                    i++
                    return
                }
                val keys = HashSet<String>()
                while (true) {
                    skipWs()
                    if (peek() != '"') protocolError("Expected string key at $i")
                    val key = parseString()
                    if (!keys.add(key)) protocolError("Duplicate JSON key: $key")
                    skipWs()
                    if (peek() != ':') protocolError("Expected ':' at $i")
                    i++
                    parseValue(depth)
                    skipWs()
                    when (peek()) {
                        ',' -> i++
                        '}' -> {
                            i++
                            return
                        }
                        else -> protocolError("Expected ',' or '}' at $i")
                    }
                }
            }

            private fun parseArray(depth: Int) {
                i++ // '['
                skipWs()
                if (peek() == ']') {
                    i++
                    return
                }
                while (true) {
                    parseValue(depth)
                    skipWs()
                    when (peek()) {
                        ',' -> i++
                        ']' -> {
                            i++
                            return
                        }
                        else -> protocolError("Expected ',' or ']' at $i")
                    }
                }
            }

            private fun parseString(): String {
                i++ // '"'
                val sb = StringBuilder()
                while (i < n) {
                    val c = s[i++]
                    when {
                        c == '"' -> return sb.toString()
                        c == '\\' -> {
                            if (i >= n) protocolError("Unterminated escape")
                            when (val esc = s[i++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (i + 4 > n) protocolError("Short unicode escape")
                                    val hex = s.substring(i, i + 4)
                                    val code = hex.toIntOrNull(16) ?: protocolError("Bad unicode escape")
                                    sb.append(code.toChar())
                                    i += 4
                                }
                                else -> protocolError("Invalid escape \\$esc")
                            }
                        }
                        c.code < 0x20 -> protocolError("Unescaped control character in JSON string")
                        else -> sb.append(c)
                    }
                }
                protocolError("Unterminated JSON string")
            }

            private fun consumeLiteral(lit: String) {
                if (!s.startsWith(lit, i)) protocolError("Expected $lit at $i")
                i += lit.length
            }

            private fun parseNumber() {
                val start = i
                if (peek() == '-') i++
                if (eof()) protocolError("Invalid number")
                if (s[i] == '0') {
                    i++
                } else if (s[i] in '1'..'9') {
                    while (i < n && s[i] in '0'..'9') i++
                } else {
                    protocolError("Invalid number at $i")
                }
                if (i < n && s[i] == '.') {
                    i++
                    if (i >= n || s[i] !in '0'..'9') protocolError("Invalid fraction")
                    while (i < n && s[i] in '0'..'9') i++
                }
                if (i < n && (s[i] == 'e' || s[i] == 'E')) {
                    i++
                    if (i < n && (s[i] == '+' || s[i] == '-')) i++
                    if (i >= n || s[i] !in '0'..'9') protocolError("Invalid exponent")
                    while (i < n && s[i] in '0'..'9') i++
                }
                val numStr = s.substring(start, i)
                val asDouble = numStr.toDoubleOrNull() ?: protocolError("Invalid number: $numStr")
                if (!asDouble.isFinite()) protocolError("Non-finite number: $numStr")
            }
        }
    }
}
