package app.amber.feature.miniapp

import android.content.Context

class MiniAppStorage(context: Context) {
    private val prefs = context.getSharedPreferences("mini_app_storage", Context.MODE_PRIVATE)

    fun keys(appId: String): List<String> = prefs.all.keys
        .filter { it.startsWith("$appId:") }.map { it.removePrefix("$appId:") }.sorted()

    fun get(appId: String, key: String): String? {
        validateKey(key)
        return prefs.getString(storageKey(appId, key), null)
    }

    fun set(appId: String, key: String, value: String) {
        validateKey(key)
        val valueBytes = value.encodeToByteArray().size
        if (valueBytes > MAX_VALUE_BYTES) {
            throw MiniAppBridgeException("quota_exceeded", "Storage value is too large")
        }
        enforceAppQuota(appId, key, valueBytes)
        commit(storageKey(appId, key), value)
    }

    fun remove(appId: String, key: String) {
        validateKey(key)
        commit(storageKey(appId, key), null)
    }

    // commit() also updates the in-memory map on disk failure. Restore the previous
    // value before a later retry can mistake it for a successful append.
    private fun commit(key: String, value: String?) {
        val old = prefs.getString(key, null)
        if (!prefs.edit().putString(key, value).commit()) {
            prefs.edit().putString(key, old).commit()
            throw MiniAppBridgeException("storage_error", "Storage commit failed")
        }
    }

    private fun validateKey(key: String) {
        if (!keyPattern.matches(key)) {
            throw MiniAppValidationException("Invalid storage key")
        }
    }

    private fun storageKey(appId: String, key: String): String = "$appId:$key"

    private fun enforceAppQuota(appId: String, key: String, newValueBytes: Int) {
        val prefix = "$appId:"
        val targetKey = storageKey(appId, key)
        var count = 0
        var totalBytes = 0
        var oldValueBytes = 0
        prefs.all.forEach { (storedKey, storedValue) ->
            if (!storedKey.startsWith(prefix)) return@forEach
            count++
            val bytes = storedValue.toString().encodeToByteArray().size
            totalBytes += bytes
            if (storedKey == targetKey) oldValueBytes = bytes
        }
        if (oldValueBytes == 0 && count >= MAX_KEYS_PER_APP) {
            throw MiniAppBridgeException("quota_exceeded", "Storage key limit exceeded")
        }
        if (totalBytes - oldValueBytes + newValueBytes > MAX_TOTAL_BYTES_PER_APP) {
            throw MiniAppBridgeException("quota_exceeded", "Storage quota exceeded")
        }
    }

    private companion object {
        const val MAX_VALUE_BYTES = 32 * 1024
        const val MAX_KEYS_PER_APP = 128
        const val MAX_TOTAL_BYTES_PER_APP = 512 * 1024
        val keyPattern = Regex("""[a-zA-Z0-9._:-]{1,64}""")
    }
}
