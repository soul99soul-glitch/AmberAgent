package app.amber.feature.voice

import app.amber.feature.macgateway.GatewayEndpointRole
import java.util.Locale

enum class VoiceExecutionHost(val displayName: String) {
    LOCAL("本机"),
    MAC("Mac"),
    CLOUD("云端"),
    ;

    fun toGatewayRoleOrNull(): GatewayEndpointRole? = when (this) {
        LOCAL -> null
        MAC -> GatewayEndpointRole.MAC
        CLOUD -> GatewayEndpointRole.CLOUD
    }

    companion object {
        fun fromGatewayRole(role: GatewayEndpointRole?): VoiceExecutionHost = when (role) {
            GatewayEndpointRole.MAC -> MAC
            GatewayEndpointRole.CLOUD -> CLOUD
            null -> LOCAL
        }
    }
}

data class VoiceHostRouteDecision(
    val targetHost: VoiceExecutionHost,
    val requestedExplicitly: Boolean,
    val fallbackNotice: String? = null,
)

/**
 * Per-delegation cross-device host intent router for voice calls.
 *
 * Invariant:
 * - Only routes the single delegation; NEVER mutates the user's persisted bottom-bar host choice.
 * - Falls back gracefully to [VoiceExecutionHost.LOCAL] with a clear notice when an explicitly
 *   named remote host (Mac / Cloud) is not paired/configured.
 */
object VoiceHostIntentRouter {
    private val macIntentPatterns = listOf(
        Regex("(?:让|叫|在|用|发给|转交|交给|去|切到|通过)\\s*(?:我|家里|办公室|电脑上的|那台)?\\s*(?:的)?\\s*(?:mac|苹果电脑|电脑)", RegexOption.IGNORE_CASE),
        Regex("(?:mac|苹果电脑)\\s*(?:上|里)?\\s*(?:帮我|去|来|执行|跑|查|看|打开|处理)", RegexOption.IGNORE_CASE),
        Regex("on\\s+(?:my\\s+)?mac\\b", RegexOption.IGNORE_CASE),
    )

    private val cloudIntentPatterns = listOf(
        Regex("(?:让|叫|在|用|发给|转交|交给|去|切到|通过)\\s*(?:我的)?\\s*(?:云端|云服务器|云主机|云端助手)"),
        Regex("(?:云端|云服务器)\\s*(?:帮我|去|来|执行|跑|查|看|处理)"),
        Regex("on\\s+(?:the\\s+)?cloud\\b", RegexOption.IGNORE_CASE),
    )

    private val localIntentPatterns = listOf(
        Regex("(?:在|用|切到|通过)\\s*(?:本机|手机|本地|手机虚拟屏|虚拟屏)"),
        Regex("(?:本机|手机|本地)\\s*(?:上|里)?\\s*(?:帮我|执行|打开|操作|处理)"),
        Regex("on\\s+(?:this\\s+)?(?:phone|device|local)\\b", RegexOption.IGNORE_CASE),
    )

    fun resolve(
        prompt: String,
        defaultRole: GatewayEndpointRole?,
        isMacConfigured: Boolean,
        isCloudConfigured: Boolean,
    ): VoiceHostRouteDecision {
        val text = prompt.trim()
        val defaultHost = VoiceExecutionHost.fromGatewayRole(defaultRole)
        if (text.isEmpty()) {
            return VoiceHostRouteDecision(targetHost = defaultHost, requestedExplicitly = false)
        }

        val explicitHost = detectExplicitHost(text) ?: return VoiceHostRouteDecision(
            targetHost = defaultHost,
            requestedExplicitly = false,
        )

        return when (explicitHost) {
            VoiceExecutionHost.LOCAL -> VoiceHostRouteDecision(
                targetHost = VoiceExecutionHost.LOCAL,
                requestedExplicitly = true,
            )
            VoiceExecutionHost.MAC -> {
                if (isMacConfigured) {
                    VoiceHostRouteDecision(
                        targetHost = VoiceExecutionHost.MAC,
                        requestedExplicitly = true,
                    )
                } else {
                    VoiceHostRouteDecision(
                        targetHost = VoiceExecutionHost.LOCAL,
                        requestedExplicitly = true,
                        fallbackNotice = "Mac 尚未配对连接，已先在本机为你处理。",
                    )
                }
            }
            VoiceExecutionHost.CLOUD -> {
                if (isCloudConfigured) {
                    VoiceHostRouteDecision(
                        targetHost = VoiceExecutionHost.CLOUD,
                        requestedExplicitly = true,
                    )
                } else {
                    VoiceHostRouteDecision(
                        targetHost = VoiceExecutionHost.LOCAL,
                        requestedExplicitly = true,
                        fallbackNotice = "云端尚未配对连接，已先在本机为你处理。",
                    )
                }
            }
        }
    }

    private val negatedHostPrefix = Regex("(?:不要|不用|不必|不想|不能|别|do not|don't|not)\\s*(?:(?:让|叫|在|用|通过|on|use)\\s*)?(?:(?:家里|办公室|我的?)\\s*)?$")

    internal fun detectExplicitHost(text: String): VoiceExecutionHost? {
        val lowered = text.trim().lowercase(Locale.ROOT)
        if (lowered.isEmpty()) return null
        val candidates = listOf(
            VoiceExecutionHost.MAC to macIntentPatterns,
            VoiceExecutionHost.CLOUD to cloudIntentPatterns,
            VoiceExecutionHost.LOCAL to localIntentPatterns,
        )
        return candidates.flatMap { (host, patterns) ->
            patterns.flatMap { regex ->
                regex.findAll(lowered)
                    .filterNot { negatedHostPrefix.containsMatchIn(lowered.substring(0, it.range.first)) }
                    .map { it.range.first to host }
                    .toList()
            }
        }.minByOrNull { it.first }?.second
    }
}
