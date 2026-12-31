package app.amber.feature.voice

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Only the transport adds authentication and model parameters. */
internal fun realtimeBase(value: String, default: String): HttpUrl {
    val raw = value.trim().ifBlank { default }
    val http = when {
        raw.startsWith("wss://", true) -> "https://" + raw.drop(6)
        raw.startsWith("ws://", true) -> "http://" + raw.drop(5)
        "://" !in raw -> "https://$raw"
        else -> raw
    }
    val url = requireNotNull(http.toHttpUrlOrNull()) { "接口地址无效" }
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
        "接口地址不能包含凭据、查询参数或片段"
    }
    return url
}

@Serializable
data class DashScopeVoiceOptions(
    val model: String = AUDIO,
    val voice: String = "",
    val baseUrl: String = "",
    val workspaceId: String = "",
    val region: String = "cn-beijing",
    val semanticVad: Boolean = true,
) {
    val live get() = model.lowercase() in listOf(LIVE, SERVICE, "qwen-audio-4-live")
    val omni get() = model.startsWith("qwen3.8-omni", true)
    val voices get() = when {
        live -> liveVoices
        omni -> omniVoices
        else -> audioVoices
    }
    val effectiveVoice get() = voice.trim().takeUnless {
        it.isEmpty() || (it in presets && it !in voices)
    } ?: voices.first()

    val detection get() = when {
        live -> "duplex"
        !semanticVad -> "server_vad"
        model.startsWith("qwen-audio-3.1-") -> "smart_turn_v2"
        else -> "semantic_vad"
    }

    internal fun socketTarget(): HttpUrl {
        val base = realtimeBase(baseUrl, DEFAULT_BASE)
        val builder = base.newBuilder()
        val workspace = workspaceId.trim()
        if (base.host in shared && (live || omni)) {
            require(!live || workspace.isNotEmpty()) { "请填写百炼业务空间 ID 或专属接口地址" }
            if (workspace.isNotEmpty()) {
                require(validWorkspace(workspace) && region in regions) { "百炼业务空间 ID 或地域无效" }
                builder.scheme("https").host("$workspace.$region.maas.aliyuncs.com")
            }
        }
        return builder.build()
    }

    internal fun socketUrl(base: HttpUrl = socketTarget()): String {
        val prefix = base.encodedPath.substringBefore("/api-ws/").substringBefore("/compatible-mode/").trimEnd('/')
        val route = if (live) "live" else "realtime"
        return base.newBuilder().encodedPath("$prefix/api-ws/v1/$route")
            .addQueryParameter("model", if (live) SERVICE else model)
            .build().toString().replaceFirst("http", "ws")
    }

    companion object {
        const val DEFAULT_BASE = "wss://dashscope.aliyuncs.com"
        const val AUDIO = "qwen-audio-3.1-realtime-flash"
        const val OMNI = "qwen3.8-omni-flash-realtime"
        const val LIVE = "qwen-audio-4.0-realtime-preview"
        const val SERVICE = "qwen-audio-3.1-live"
        val models = listOf(AUDIO, OMNI, LIVE)
        val regions = listOf("cn-beijing", "ap-southeast-1")
        private val sharedByRegion = mapOf(
            "cn-beijing" to "dashscope.aliyuncs.com",
            "ap-southeast-1" to "dashscope-intl.aliyuncs.com",
            "us-east-1" to "dashscope-us.aliyuncs.com",
        )
        internal val shared = sharedByRegion.values
        private val liveVoices = listOf("yunshu", "zhixia", "xiaoman", "wanfeng", "qingyou", "poxiao", "maiya", "wulong", "xuesong")
        private val omniVoices = listOf("Tina", "Cindy", "Raymond", "Serena", "longanlingxin")
        private val audioVoices = listOf("longanqian_v3.1")
        private val presets = liveVoices + omniVoices + audioVoices

        fun validWorkspace(value: String) = value.matches(Regex("[a-zA-Z0-9-]{1,63}")) &&
            !value.startsWith('-') && !value.endsWith('-')

        internal fun credentialHosts(target: HttpUrl): List<String> {
            if (!target.isHttps || target.port != 443) return emptyList()
            val host = target.host
            if (host in shared) return listOf(host)
            if (!host.endsWith(".maas.aliyuncs.com")) return emptyList()
            val parts = host.removeSuffix(".maas.aliyuncs.com").split('.')
            if (parts.size != 2 || !validWorkspace(parts.first())) return emptyList()
            // Never reuse a sibling workspace's key, even in the same region.
            return listOfNotNull(host, sharedByRegion[parts.last()])
        }

        fun official(address: String): Boolean =
            runCatching { credentialHosts(realtimeBase(address, DEFAULT_BASE)).isNotEmpty() }.getOrDefault(false)
    }
}

internal fun AndroidVoiceSettings.withRealtimeOption(key: String, input: String): AndroidVoiceSettings {
    val value = input.trim()
    val dash = dashScopeVoice
    return when (key) {
        "asrMode" -> copy(asrMode = requireNotNull(VoiceAsrMode.selectableModes.find { it.name.equals(value, true) }))
        "callEngineMode" -> {
            val engine = VoiceCallEngineMode.valueOf(value.uppercase())
            copy(callEngineMode = engine, lastRealtimeEngineMode = if (engine.isRealtime) engine else lastRealtimeEngineMode)
        }
        "geminiLiveModel" -> copy(geminiLiveModel = requireNotNull(GeminiLiveModel.entries.find { it.id == value }))
        "geminiLiveVoice" -> copy(geminiLiveVoice = requireNotNull(GeminiLiveVoice.entries.find { it.wireId == value }))
        "geminiVoiceBaseUrl" -> {
            realtimeBase(value, GeminiLiveCredentialResolver.DEFAULT_BASE_URL)
            copy(geminiVoiceBaseUrl = value)
        }
        else -> copy(dashScopeVoice = when (key) {
            "dashScopeModel" -> dash.copy(model = value.ifEmpty { DashScopeVoiceOptions.AUDIO })
            "dashScopeVoice" -> dash.copy(voice = value)
            "dashScopeWorkspaceId" -> {
                require(value.isEmpty() || DashScopeVoiceOptions.validWorkspace(value))
                dash.copy(workspaceId = value)
            }
            "dashScopeRegion" -> dash.copy(region = value.also { require(it in DashScopeVoiceOptions.regions) })
            "dashScopeBaseUrl" -> {
                realtimeBase(value, DashScopeVoiceOptions.DEFAULT_BASE)
                dash.copy(baseUrl = value)
            }
            "dashScopeSemanticVad" -> dash.copy(semanticVad = value.toBooleanStrict())
            else -> error("unsupported")
        })
    }
}
