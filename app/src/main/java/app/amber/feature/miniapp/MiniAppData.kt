package app.amber.feature.miniapp

import app.amber.agent.data.db.dao.MiniAppSharedDataDAO
import app.amber.agent.data.db.entity.MiniAppSharedDataEntity
import kotlinx.serialization.json.*

data class MiniAppCaller(val botId: String? = null, val canBind: Boolean = false)

internal fun failMini(code: String): Nothing = throw MiniAppBridgeException(code, code)
internal fun JsonObject.miniString(name: String): String? = this[name]?.let {
    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: failMini("invalid_request")
}
internal fun JsonObject.required(name: String) = miniString(name)?.takeIf { it.isNotBlank() } ?: failMini("invalid_request")
internal fun JsonObject.offset() = get("offset")?.let { it.jsonPrimitive.intOrNull ?: failMini("invalid_request") } ?: 0

private const val SEGMENT = 6000
internal fun segment(text: String, offset: Int): Pair<String, Int?> {
    if (offset !in 0..text.length || (offset < text.length && text[offset].isLowSurrogate())) failMini("invalid_request")
    var end = minOf(offset + SEGMENT, text.length)
    if (end < text.length && text[end].isLowSurrogate()) end--
    return text.substring(offset, end) to end.takeIf { it < text.length }
}

/** Runs inside MiniAppRepository's transaction, never opens a separate data store. */
internal class MiniAppData(
    private val id: String,
    private val storage: MiniAppStorage,
    private val shared: MiniAppSharedDataDAO,
    private val hash: (String) -> String,
) {
    private val validKey = Regex("[A-Za-z0-9._:-]{1,64}")

    suspend fun run(
        name: String, args: JsonObject, stores: List<MiniAppPermission>, legacy: Boolean, page: Boolean,
    ): JsonObject {
        val key = args.miniString("key")?.also { if (!validKey.matches(it)) failMini("invalid_request") }
        if (name == "miniapp_read" && args.required("view") == "keys") {
            return enumerate(stores, args, null, page)
        }
        val store = stores.singleOrNull { it.value == args.required("store") } ?: failMini("denied")
        if (name == "miniapp_read") {
            if (args.required("view") != "data") failMini("invalid_request")
            val prefix = args.miniString("prefix")
            if (key == null && prefix != null && validKey.matches(prefix)) return enumerate(listOf(store), args, prefix, page)
            if (key == null || prefix != null) failMini("invalid_request")
            return record(key, read(store, key), page, args.offset())
        }
        if (name != "miniapp_data_write" || key == null) failMini("invalid_request")
        val op = args.required("op")
        val old = read(store, key)
        val match = args.miniString("ifMatch")
        val value = args["value"]
        fun existing(): JsonElement {
            if (old == null) failMini("not_found")
            if (match != hash(old.toString())) failMini("conflict")
            return old
        }
        val next = when (op) {
            "append" -> {
                if (old != null && old != value) failMini("conflict")
                value ?: failMini("invalid_request")
            }
            "patch" -> {
                val base = existing()
                if (base !is JsonObject || value !is JsonObject) failMini("invalid_request")
                JsonObject(base + value)
            }
            "upsert" -> {
                if (match != (old?.let { hash(it.toString()) } ?: "absent")) failMini("conflict")
                value ?: failMini("invalid_request")
            }
            "delete" -> { existing(); null }
            "set", "remove" -> {
                if (!legacy) failMini("denied")
                if (op == "remove") null else value ?: JsonNull
            }
            else -> failMini("invalid_request")
        }
        if (old != next) write(store, key, next)
        val confirmed = read(store, key)
        if (confirmed != next) failMini("storage_error")
        return buildJsonObject {
            put("ok", true)
            put("appId", id)
            put("store", store.value)
            put("op", op)
            put("changed", old != next)
            record(key, confirmed, page, 0).forEach { (k, v) -> put(k, v) }
        }
    }

    private fun record(key: String, value: JsonElement?, page: Boolean, offset: Int) = buildJsonObject {
        put("found", value != null)
        put("key", key)
        // CAS is always bound to stored data. Only the owning page reads it verbatim.
        put("etag", value?.toString()?.let(hash) ?: "absent")
        if (value != null) {
            val visible = if (page) value else app.amber.feature.plugin.redactPluginField(key, value)
            val text = visible.toString()
            if (!page && (text.length > SEGMENT || offset != 0)) {
                put("segmented", true)
                val (chunk, nextOffset) = segment(text, offset)
                put("chunk", chunk)
                put("nextOffset", nextOffset)
            } else put("value", visible)
        }
    }

    private suspend fun enumerate(
        stores: List<MiniAppPermission>, args: JsonObject, prefix: String?, page: Boolean,
    ): JsonObject {
        val cursor = args.miniString("cursor").orEmpty()
        val items = mutableListOf<JsonObject>()
        var last = ""
        var size = 0
        var more = false
        loop@ for (store in stores) {
            val keys = if (store == MiniAppPermission.Storage) storage.keys(id) else shared.keys(id)
            for (key in keys) {
                val position = store.value + ":" + key
                if (position <= cursor || !key.startsWith(prefix.orEmpty())) continue
                val value = read(store, key) ?: failMini("storage_error")
                val item = if (prefix != null) record(key, value, page, 0) else buildJsonObject {
                    put("store", store.value)
                    put("key", key)
                    put("type", when {
                        value is JsonObject -> "object"
                        value is JsonArray -> "array"
                        value is JsonNull -> "null"
                        value.jsonPrimitive.isString -> "string"
                        value.jsonPrimitive.booleanOrNull != null -> "boolean"
                        else -> "number"
                    })
                }
                size += item.toString().length + 1
                if (items.isNotEmpty() && size > (if (page) 64000 else 14000)) {
                    more = true
                    break@loop
                }
                items.add(item)
                last = position
            }
        }
        return buildJsonObject {
            put("items", JsonArray(items))
            put("nextCursor", last.takeIf { more })
        }
    }

    private suspend fun read(store: MiniAppPermission, key: String): JsonElement? {
        val text = if (store == MiniAppPermission.Storage) storage.get(id, key) else shared.get(id, key)?.value
        return text?.let {
            try { Json.parseToJsonElement(it) } catch (_: IllegalArgumentException) { failMini("storage_error") }
        }
    }

    private suspend fun write(store: MiniAppPermission, key: String, value: JsonElement?) {
        if (store == MiniAppPermission.Storage) {
            if (value == null) storage.remove(id, key) else storage.set(id, key, value.toString())
            return
        }
        if (value == null) return shared.delete(id, key)
        val encoded = value.toString()
        val bytes = encoded.encodeToByteArray().size
        val old = shared.get(id, key)?.value?.encodeToByteArray()?.size ?: 0
        if (bytes > 32768 || shared.namespaceBytes(id) - old + bytes > 2 * 1024 * 1024) failMini("quota_exceeded")
        shared.upsert(MiniAppSharedDataEntity(id, key, encoded, id, System.currentTimeMillis()))
    }
}
