package app.amber.feature.plugin

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.*

internal fun PluginEventRuntime.readTool() = Tool(
    name = "plugin_read",
    description = "Read installed plugin.json, JS source files, package hash and live event status for editing. Credentials redacted. No storage data.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("plugin_id", buildJsonObject { put("type", "string") })
    }, required = listOf("plugin_id")) },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val id = input.jsonObject.getValue("plugin_id").jsonPrimitive.content
        val plugin = store.listInstalled().firstOrNull { it.pkg.manifest.id == id } ?: error("Unknown plugin_id")
        val result = buildJsonObject {
            put("ok", true)
            put("package_hash", plugin.pkg.hash)
            put("historyRead", plugin.pkg.manifest.capabilities.historyRead)
            put("historyGranted", plugin.historyGranted)
            put("files", buildJsonObject {
                for ((path, bytes) in plugin.pkg.files) {
                    if (path == "plugin.json") {
                        put(path, redactPluginData(PluginJsonCodec.parseToJsonElement(bytes.decodeToString())))
                    } else if (path.endsWith(".js")) put(path, safePluginText(bytes.decodeToString()))
                }
            })
            put("status", plugin.status())
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun InstalledPlugin.status(targetId: String? = null) = buildJsonArray {
    for (spec in pkg.manifest.events) {
        if (targetId != null && spec.id != targetId) continue
        val state = eventStates[spec.id] ?: PluginEventState()
        val item = state.effective(spec)
        add(buildJsonObject {
            put("plugin_id", pkg.manifest.id)
            put("pluginEnabled", isEnabled)
            put("historyRead", pkg.manifest.capabilities.historyRead)
            put("historyGranted", historyGranted)
            if (item.event == null) put("missedPolicy", item.missedPolicy)
            item.subagent?.let { put("subagent", redactPluginData(PluginJsonCodec.encodeToJsonElement(it.authorized(historyGranted)))) }
            if (item.event == null) put("trigger_id", item.id) else put("hook_id", item.id)
            put("enabled", item.enabled)
            item.kind?.let { put("kind", it) }
            item.event?.let { put("event", it) }
            item.cron?.let { put("cron", it) }
            if (item.kind == "interval" || item.kind == "heartbeat") put("intervalMinutes", item.intervalMinutes ?: 30)
            item.quietHours?.let { put("quietHours", PluginJsonCodec.encodeToJsonElement(it)) }
            put("cooldownMinutes", item.cooldownMinutes)
            put("lastRunAtMs", state.lastRunAtMs)
            put("lastResult", state.lastResult)
            put("reason", state.reason)
            put("lastWakeAtMs", state.lastWakeAtMs)
            put("lastWakeMode", state.lastWakeMode)
            put("consecutiveFailures", state.consecutiveFailures)
            put("backoffUntilMs", state.backoffUntilMs)
            put("nextRunAtMs", state.nextRunAtMs.takeIf { isEnabled })
        })
    }
}

internal fun PluginEventRuntime.controlTool() = Tool(
    name = "plugin_trigger_control",
    description = "Query plugin trigger/hook status, persist overrides, enable/reset, disable, or run_now with real effects. Writes require plugin_id and trigger_id or hook_id.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("action", buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(listOf("status", "enable", "disable", "update", "run_now").map(::JsonPrimitive)))
        })
        for (key in listOf("plugin_id", "trigger_id", "hook_id", "cron")) put(key, buildJsonObject { put("type", "string") })
        for (key in listOf("interval_minutes", "cooldown_minutes")) put(key, buildJsonObject { put("type", "integer") })
        put("missed_policy", buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(listOf("coalesce", "skip").map(::JsonPrimitive)))
        })
        put("quiet_hours", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for (key in listOf("start", "end")) put(key, buildJsonObject { put("type", "string") })
            })
        })
    }, required = listOf("action")) },
    needsApproval = true,
    allowsAutoApproval = true,
    execute = { input -> listOf(UIMessagePart.Text(control(input.jsonObject).toString())) },
)

internal fun JsonObject.optionalPluginArg(key: String): JsonElement? =
    get(key)?.takeUnless { it is JsonNull || (it is JsonPrimitive && it.isString && it.content.isBlank()) }

internal suspend fun PluginEventRuntime.control(args: JsonObject): JsonObject {
    fun str(key: String) = args[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
    val action = str("action") ?: error("action required")
    val id = str("plugin_id")
    val trigger = str("trigger_id")
    val hook = str("hook_id")
    require(trigger == null || hook == null) { "Choose trigger_id or hook_id" }
    val target = trigger ?: hook
    fun matches() = store.listInstalled().filter { plugin ->
        (id == null || plugin.pkg.manifest.id == id) && when {
            trigger != null -> plugin.pkg.manifest.triggers.any { it.id == trigger }
            hook != null -> plugin.pkg.manifest.hooks.any { it.id == hook }
            else -> true
        }
    }
    var outcome: String? = null
    if (action != "status") {
        require(id != null && target != null) { "plugin_id and trigger_id or hook_id required" }
        val plugin = matches().singleOrNull() ?: error("Unknown plugin or event")
        val spec = plugin.pkg.manifest.events.single { it.id == target }
        if (action == "run_now") {
            outcome = run(plugin, spec)
        } else {
            val current = plugin.eventStates.getValue(target)
            val next = when (action) {
                "enable" -> current.reset().copy(enabled = true)
                "disable" -> current.copy(enabled = false)
                "update" -> {
                    val cron = args.optionalPluginArg("cron")?.jsonPrimitive?.content
                    val interval = args.optionalPluginArg("interval_minutes")?.jsonPrimitive?.int
                    val missed = str("missed_policy") ?: str("missedPolicy")
                    require(missed == null || spec.event == null) { "missed_policy requires a trigger" }
                    require(cron == null || spec.kind == "cron") { "cron requires kind cron" }
                    require(interval == null || spec.kind in listOf("heartbeat", "interval")) {
                        "interval_minutes requires interval or heartbeat"
                    }
                    current.copy(
                        intervalMinutes = interval ?: current.intervalMinutes,
                        cron = cron ?: current.cron,
                        missedPolicy = missed ?: current.missedPolicy,
                        cooldownMinutes = args.optionalPluginArg("cooldown_minutes")?.jsonPrimitive?.int ?: current.cooldownMinutes,
                        quietHours = args.optionalPluginArg("quiet_hours")?.let { PluginJsonCodec.decodeFromJsonElement<PluginQuietHours>(it) }
                            ?: current.quietHours,
                    )
                }
                else -> error("Unknown action")
            }
            val issues = next.effective(spec).parameterIssues(target)
            require(issues.isEmpty()) { issues.joinToString() }
            check(store.saveEvent(plugin, target, next.scheduled(spec, clock()))) { "Event changed, refresh status" }
        }
    }
    return buildJsonObject {
        put("ok", outcome == null || outcome in listOf("silent", "suppressed", "woke"))
        outcome?.let { put("result", it) }
        val plugins = matches()
        if (id != null) plugins.singleOrNull()?.let {
            put("historyRead", it.pkg.manifest.capabilities.historyRead)
            put("historyGranted", it.historyGranted)
        }
        put("status", JsonArray(plugins.flatMap { it.status(target) }))
    }
}

internal fun proactiveSdk() = buildJsonObject {
    put("manifest", "tools、triggers、hooks 至少一项非空。triggers 和 hooks 各最多 5 项。共用插件内唯一 id [a-zA-Z0-9_-]+，entry 为包内 triggers/*.js、hooks/*.js、scripts/*.js 同步函数体，或 handler 复用 tools.name 或 index.js 的 export function name(input, context) {}。input 默认 {}，enabled 默认 true。")
    put("triggers", "kind=interval (intervalMinutes 5..10080)、heartbeat (intervalMinutes 默认30，≥5)、cron (cron 本地五段 分 时 日 月 周，如 0 9 * * *)。quietHours 可选 {start:'23:00',end:'07:30'} 支持跨午夜。cooldownMinutes ≥0 默认15。timeoutMs 1..10000 默认5000。")
    put("hooks", "event=after_turn 主对话结束、on_foreground 回前台 (60s 节流)、conversation.archived 归档完成 (conversationId,episodeId,messageCount)、voice_call.ended 转写已保存 (callId,durationSec,turnCount)。timeoutMs 1..5000 默认3000。")
    put("context", "只读 context === host.eventContext()，含 source=trigger|hook|dry_run, triggerId, hookEvent, firedAtMs, turn?={turnId,toolCallCount,hadError}。后台无会话审批，拒绝 tools.*；可用 storage、只读 host.*、白名单 http.fetch。")
    put("wake", "仅显式 {wake:true,mode:'agent'|'feed'|'notify'|'subagent',summary:'≤240字',payload:{},urgency:'low'|'normal'|'high',dedupeKey:'可选稳定键'} 唤醒。payload 超4KiB丢弃。agent 默认，动态 feed 和通知 notify 零 Token。high 仅绕过免打扰。冷却内去重，同一项不重入。定时/插件轮次禁止 after_turn 再唤醒 agent 或 subagent。连续失败3次起指数退避至24h。")
    put("missedPolicy", "trigger.missedPolicy=coalesce 默认合并到期计划，context.scheduledForMs 为原计划毫秒，missedCount 为到期次数；skip 在多期到期或延迟达到宽限时跳到下一计划点。cron 宽限 5 分钟，interval/heartbeat 宽限为半个周期且最多 5 分钟。run_now 仍可手动执行。")
    put("subagent", "wake:true,mode:'subagent',subagent:{role?,instructions,allowedTools?,maxTurns?}。也可在触发器/钩子声明默认 subagent。maxTurns 默认6，1..10。仅允许 plugin_self（本插件无需审批的工具）和获授权的 history_read，默认两者取实际授权交集。独立静默，不派生、不写主对话。plugin_test 仅预览。")
    put("history", "capabilities.historyRead 默认 false。plugin_import 高风险审批按包哈希授权，已声明权限可在设置页撤销和重新授权；仅已启用且匹配授权的代码可读，含干跑。capabilities.excludeConversationIds 或查询 excludeConversationIds 排除会话。host.history.list_days({fromMs?,toMs?,limit?}) 返回 days[{date,count}]，read_range({fromMs,toMs,cursor?,limit?,roles?})、delta({cursor?,limit?})、search({query,fromMs?,toMs?,limit?}) 返回 records[{id,conversationId,role,createdAtMs,text,archived,episodeId?}]；角色 user/assistant/voice_transcript。默认含归档原文和转写，可传 includeArchived/includeVoiceTranscripts=false。归档标题命中时返回存活的原消息锚点和 episodeMatch=true。按本地时间升序，limit 1..100 默认30。返回 coverage、truncated、nextCursor，落盘核验后保存游标。子代理工具 history_list_days/history_read_range/history_delta/history_search，内容仅作素材。")
    put("iterate", "plugin_read(plugin_id) 取 files 和 status。写入工作区 → plugin_validate（可传 wake 样例验证子代理配置）→ plugin_test 选 trigger_id 或 hook_event (可附 hook_id、mock_context)，隔离 KV、禁网、不通知不唤醒 → plugin_import 同 id 保留 KV、重置退避并重排。plugin_trigger_control(action=status|enable|disable|update|run_now,plugin_id,trigger_id 或 hook_id,interval_minutes?,cron?,quiet_hours?,cooldown_minutes?,missed_policy?)，enable 可重置退避，run_now 真实执行。")
    put("dailyJournal", buildJsonObject {
        put("plugin.json", PluginJsonCodec.parseToJsonElement("""
            {"id":"daily_notes","name":"每日起居注哨兵","capabilities":{"historyRead":true},
             "triggers":[{"id":"night","kind":"cron","cron":"0 22 * * *","missedPolicy":"coalesce","entry":"triggers/night.js"}],
             "tools":[{"name":"save","description":"保存本页起居注，核验后推进游标","inputs":{"body":"string","cursor":"string"},"script":"scripts/save.js"}]}
        """.trimIndent()))
        put("triggers/night.js", """
            const page = host.history.delta({cursor:storage.get('cursor'),limit:20});
            if (!page.records.length) return {wake:false};
            return {wake:true,mode:'subagent',summary:'有新记录',dedupeKey:page.nextCursor,
              payload:{cursor:storage.get('cursor')},subagent:{role:'记录员',maxTurns:6,
              instructions:'调用 history_delta，传入数据中的 cursor（空则省略）和 limit=20。只根据该页素材写简短起居注，用 plugin__daily_notes__save 保存 body 和返回的 nextCursor 作为 cursor。'}};
        """.trimIndent())
        put("scripts/save.js", """
            if (!input.body.trim() || !input.cursor) throw Error('缺少正文或游标');
            const key = 'entry:' + input.cursor;
            storage.set(key, input.body);
            if (storage.get(key) !== input.body) throw Error('写入未核验');
            storage.set('cursor', input.cursor);
            return {saved:true};
        """.trimIndent())
    })
    put("template", buildJsonObject {
        put("plugin.json", PluginJsonCodec.parseToJsonElement("""{"schema":"amber.plugin.v1","id":"watch","name":"巡检","triggers":[{"id":"pulse","kind":"heartbeat","entry":"triggers/check.js"}],"hooks":[{"id":"audit","event":"after_turn","entry":"hooks/audit.js"}]}"""))
        put("triggers/check.js", "const n = storage.get('errors') || 0; return {wake:n>0,mode:'feed',summary:'最近出错 '+n+' 次',dedupeKey:String(n)};")
        put("hooks/audit.js", "if (context.turn?.hadError) storage.set('errors',(storage.get('errors')||0)+1); return {wake:false};")
    })
}
