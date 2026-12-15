package app.amber.core.jev

import app.amber.core.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * app 层 Jev 运行时入口：把 Settings.jev 解析为协调器配置快照，
 * 并在异步返回后重验配置，防止旧结果串入新任务。
 */
class JevRuntime(
    private val coordinator: JevDecisionCoordinator,
    private val settingsProvider: () -> Settings,
    /** 逐用途置信阈值；policyVersion 参与缓存键，阈值变更须递增版本。 */
    val policy: JevPolicy = JevPolicy(),
    /** 校准记录落点；默认内存实现（测试），生产由 DI 注入文件实现。 */
    val calibration: JevCalibrationStore = JevCalibrationStore.IN_MEMORY,
    /** 不阻塞请求准备路径的判断（shadow 观测、压缩保留）所用的后台作用域。 */
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    /** 在后台执行一次判断；调用方立即走原路径。异常只影响这一次判断。 */
    fun launchInBackground(block: suspend () -> Unit) {
        backgroundScope.launch { runCatching { block() } }
    }

    fun hasApiKey(): Boolean = coordinator.hasApiKey(settingsProvider().jev.apiMode)

    fun currentSettings(): Settings = settingsProvider()

    fun maxQuestionsPerRequest(apiMode: JevApiMode = settingsProvider().jev.apiMode): Int =
        jevMaxQuestionsPerRequest(apiMode)

    fun maxStateBytes(apiMode: JevApiMode = settingsProvider().jev.apiMode): Int =
        jevMaxStateBytes(apiMode)

    fun configFor(purpose: JevPurpose): JevRuntimeConfig? {
        val setting = settingsProvider().jev
        val mode = setting.modeFor(purpose)
        if (mode == JevMode.OFF) return null
        return JevRuntimeConfig(
            mode = mode,
            allowedScopes = setting.dataScopes,
            // 每个方言的模型字段独立（model=typesafe 固定版本，vercelModel=网关 decision 模型 id，
            // perplexityModel / liquidModel / geminiModel=各自模型 id）互不串味；空值回落该方言的缺省 id。
            model = sanitizeJevHeaderValue(setting.modelFor(setting.apiMode)).takeIf { it.isNotEmpty() }
                ?: jevDefaultModelFor(setting.apiMode),
            policyVersion = policy.policyVersion,
            apiMode = setting.apiMode,
            endpoint = jevEndpointFor(setting.apiMode, setting.baseUrl),
        )
    }

    /**
     * 单次判断。返回 null 表示该用途当前 OFF（零开销快路径）；
     * 返回的结果若 [JevRuntimeOutcome.applicable] 为 false，调用方一律走原路径。
     */
    suspend fun decide(
        purpose: JevPurpose,
        runKey: String?,
        state: JsonElement,
        questions: Map<String, JevQuestion>,
        requiredScopes: Set<JevDataScope>,
        cacheAnchor: String? = null,
        assets: Map<String, JevImageAsset> = emptyMap(),
    ): JevRuntimeOutcome? {
        val config = configFor(purpose) ?: return null
        val decision = coordinator.decide(
            purpose, config, runKey, state, questions,
            requiredScopes = if (assets.isEmpty()) {
                requiredScopes
            } else {
                requiredScopes + JevDataScope.SCREEN_SCREENSHOTS
            },
            cacheAnchor = cacheAnchor,
            assets = assets,
        )
        val stale = configFor(purpose) != config
        return JevRuntimeOutcome(config.mode, decision, stale)
    }
}

/**
 * 后台判断按用途使用独立的 run 身份：不与同一轮前台 active 请求、也不与其他
 * 用途的后台判断争用 per-run 串行锁（排队时间会吃掉请求自己的 deadline）。
 */
internal fun backgroundRunKey(runKey: String?, purpose: JevPurpose): String? =
    runKey?.let { "$it#background:${purpose.name}" }

class JevRuntimeOutcome internal constructor(
    val mode: JevMode,
    val decision: JevDecision,
    /** 判断期间用途配置发生变化：Evaluated 也不得应用。 */
    val stale: Boolean,
) {
    /** 已评估、未过期且为 ACTIVE：结果可用于业务应用。 */
    val applicable: Boolean
        get() = decision is JevDecision.Evaluated && !stale && mode == JevMode.ACTIVE

    val evaluated: JevDecision.Evaluated?
        get() = decision as? JevDecision.Evaluated
}
