package app.amber.core.sync.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.decodeSettingsDroppingLegacySearchService

private const val SECRET_MASK = "__MASKED_BY_AMBERAGENT_SYNC__"

class SyncRedactor(private val json: Json) {
    fun encodeSettings(settings: Settings, mode: SyncMode): String {
        val raw = json.parseToJsonElement(json.encodeToString(settings))
        val output = if (mode == SyncMode.STANDARD) redact(raw) else raw
        return output.toString()
    }

    fun encodeSecrets(snapshot: SyncSecretSnapshot, mode: SyncMode): String {
        if (mode == SyncMode.STANDARD) {
            return json.encodeToString(SyncSecretSnapshot())
        }
        val raw = json.parseToJsonElement(json.encodeToString(snapshot))
        return raw.toString()
    }

    fun decodeSettingsForRestore(
        settingsJson: String,
        mode: SyncMode,
        localSettings: Settings,
    ): Settings {
        val exported = json.parseToJsonElement(settingsJson)
        val merged = if (mode == SyncMode.STANDARD) {
            // baseUrl alone cannot identify every destination that receives the provider key.
            // Exclude mismatches before the generic array matcher restores any masked fields.
            val routes = exported.jsonObject["magpieRoutes"]?.let {
                json.decodeFromJsonElement<Map<String, MagpieRoute>>(it)
            }.orEmpty()
            val trustedProviders = localSettings.providers.filter { provider ->
                val id = provider.id.toString()
                routes[id]?.takeIf { it.isMagpieGateway } ==
                    localSettings.magpieRoutes[id]?.takeIf { it.isMagpieGateway }
            }
            val trustedSettings = localSettings.copy(providers = trustedProviders)
            val local = json.parseToJsonElement(json.encodeToString(trustedSettings)).jsonObject
            restoreLocalSecrets(
                exported = exported,
                local = local.legacyAssistantRestoreShape(exported),
                trustLocalSecret = true,
            )
        } else {
            exported
        }
        return json.decodeSettingsDroppingLegacySearchService(merged.toString())
    }

    /**
     * v1 STANDARD archives may still store the single runtime header under the
     * removed `assistants` array. Give the generic merger a same-shaped local
     * view before PrefsDecode removes that legacy container; otherwise a masked
     * nested value sees no local array item and is replaced with an empty string.
     */
    private fun JsonObject.legacyAssistantRestoreShape(exported: JsonElement): JsonObject {
        val exportedObject = exported as? JsonObject ?: return this
        val exportedAssistants = exportedObject["assistants"] as? JsonArray ?: return this
        val localHeaders = this["customHeaders"] as? JsonArray ?: return this
        val localHeadersByName = localHeaders.mapNotNull { element ->
            val header = element as? JsonObject ?: return@mapNotNull null
            header.customHeaderName()?.let { it to header }
        }.toMap()
        val localAssistants = exportedAssistants.map { element ->
            val profile = element as? JsonObject
            if (profile == null) {
                element
            } else {
                val exportedHeaders = profile["customHeaders"] as? JsonArray
                if (exportedHeaders == null) {
                    element
                } else {
                    val shapedHeaders = JsonArray(exportedHeaders.map { headerElement ->
                        val header = headerElement as? JsonObject
                        if (header == null) {
                            headerElement
                        } else {
                            localHeadersByName[header.customHeaderName()] ?: header
                        }
                    })
                    val shapedProfile = mutableMapOf<String, JsonElement>(
                        "customHeaders" to shapedHeaders,
                    )
                    profile["id"]?.let { shapedProfile["id"] = it }
                    JsonObject(shapedProfile)
                }
            }
        }
        return JsonObject(toMutableMap().apply {
            this["assistants"] = JsonArray(localAssistants)
        })
    }

    private fun JsonObject.customHeaderName(): String? =
        this["name"]?.jsonPrimitive?.contentOrNull
            ?: this["first"]?.jsonPrimitive?.contentOrNull

    private fun redact(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.mapValues { (key, value) ->
                when {
                    key.isSensitiveFieldName() -> JsonPrimitive(SECRET_MASK)
                    key.equals("headers", ignoreCase = true) -> redactHeaderCollection(value)
                    key.equals("customHeaders", ignoreCase = true) -> redactHeaderCollection(value)
                    else -> redact(value)
                }
            }
        )

        is JsonArray -> JsonArray(element.map { redact(it) })
        else -> element
    }

    private fun redactHeaderCollection(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> JsonArray(element.map { redactHeaderEntry(it) })
        else -> redact(element)
    }

    private fun redactHeaderEntry(element: JsonElement): JsonElement {
        if (element is JsonObject) {
            val name = element["first"]?.jsonPrimitive?.contentOrNull
                ?: element["name"]?.jsonPrimitive?.contentOrNull
                ?: element["key"]?.jsonPrimitive?.contentOrNull
            if (name.isSensitiveHeaderName()) {
                return JsonObject(
                    element.mapValues { (key, value) ->
                        if (key == "second" || key == "value") JsonPrimitive(SECRET_MASK) else redact(value)
                    }
                )
            }
        }
        return redact(element)
    }

    private fun restoreLocalSecrets(
        exported: JsonElement,
        local: JsonElement?,
        trustLocalSecret: Boolean,
    ): JsonElement = when {
        exported is JsonPrimitive && exported.contentOrNull == SECRET_MASK -> {
            if (trustLocalSecret) local ?: JsonPrimitive("") else JsonPrimitive("")
        }

        exported is JsonObject -> JsonObject(
            exported.mapValues { (key, value) ->
                val localObject = local as? JsonObject
                val localValue = localObject?.get(key)
                restoreLocalSecrets(
                    exported = value,
                    local = localValue,
                    trustLocalSecret = trustLocalSecret && exported.hasSameSecretScopeAs(localObject),
                )
            }
        )

        exported is JsonArray -> JsonArray(
            exported.map { value ->
                val localItem = if (value is JsonObject) {
                    (local as? JsonArray)?.firstOrNull { candidate ->
                        candidate is JsonObject && value.hasSameSecretScopeAs(candidate)
                    }
                } else {
                    null
                }
                restoreLocalSecrets(
                    exported = value,
                    local = localItem,
                    trustLocalSecret = trustLocalSecret && localItem != null,
                )
            }
        )

        else -> exported
    }

    private fun JsonObject.hasSameSecretScopeAs(local: JsonObject?): Boolean {
        if (local == null) return false
        val keys = secretScopeKeys.filter { key ->
            containsKey(key) || local.containsKey(key)
        }
        if (keys.isEmpty()) return true
        return keys.all { key ->
            val exportedValue = this[key]?.jsonPrimitive?.contentOrNull
            // STANDARD masks usernames too; only the remaining, nonsecret scope can match them.
            (key.isSensitiveFieldName() && exportedValue == SECRET_MASK) ||
                exportedValue == local[key]?.jsonPrimitive?.contentOrNull
        }
    }

    private fun String.isSensitiveFieldName(): Boolean {
        val normalized = lowercase().replace("-", "").replace("_", "")
        return normalized in sensitiveFieldNames
    }

    private fun String?.isSensitiveHeaderName(): Boolean {
        val normalized = this?.lowercase()?.replace("-", "")?.replace("_", "").orEmpty()
        return normalized in sensitiveHeaderNames
    }

    companion object {
        private val sensitiveFieldNames = setOf(
            "apikey",
            "password",
            "secret",
            "secretaccesskey",
            "clientsecret",
            "appsecret",
            // P1-01: Vertex service account 私钥与凭据用户名同样不应明文进入导出 JSON
            "privatekey",
            "username",
            "accesskeyid",
            "accesstoken",
            "refreshtoken",
            "idtoken",
            "token",
            "bearertoken",
            "authorization",
            "cookie",
            "webserveraccesspassword",
        )

        private val sensitiveHeaderNames = setOf(
            "authorization",
            "proxyauthorization",
            "xapikey",
            "apikey",
            "xauthkey",
            "xauthtoken",
            "cookie",
            "setcookie",
        )

        private val secretScopeKeys = listOf(
            "type",
            "id",
            "name",
            "key",
            "first",
            "baseUrl",
            "url",
            "endpoint",
            "bucket",
            "region",
            "path",
            "username",
            "projectId",
            "serviceAccountEmail",
        )
    }
}
