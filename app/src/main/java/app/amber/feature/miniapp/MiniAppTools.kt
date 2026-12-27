package app.amber.feature.miniapp

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

class MiniAppTools(
    private val repository: MiniAppRepository,
    private val caller: MiniAppCaller,
) {
    val owner = caller.botId ?: "main"

    suspend fun forChild(id: String): List<Tool> {
        val level = try {
            repository.levelFor(id, caller) ?: return emptyList()
        } catch (_: MiniAppBridgeException) {
            return emptyList()
        }
        return tools(id).filterNot { level != "edit" && it.name == "miniapp_update" }
    }

    fun tools(target: String? = null): List<Tool> = buildList {
        fun addTool(name: String, help: String, required: List<String>, vararg optional: String) {
            val high = name == "miniapp_bind" || name == "miniapp_update"
            val fields = required + optional
            add(Tool(
                name = name,
                description = help + (target?.let { " Only appId=$it." } ?: ""),
                parameters = {
                    InputSchema.Obj(buildJsonObject {
                        fields.forEach { field ->
                            put(field, buildJsonObject {
                                when (field) {
                                    "value" -> put("description", "JSON value including null")
                                    "output" -> put("type", "object")
                                    "expectedBaseVersion", "offset" -> put("type", "integer")
                                    else -> put("type", "string")
                                }
                            })
                        }
                    }, required, additionalProperties = false)
                },
                needsApproval = high || name == "miniapp_data_write",
                mandatoryApproval = high,
                execute = { input ->
                    val result = try {
                        val args = input.jsonObject
                        if (!fields.containsAll(args.keys)) failMini("invalid_request")
                        val supplied = args.miniString("appId")
                        if (target != null && supplied != target && (supplied != null || name != "miniapp_list")) {
                            failMini("denied")
                        }
                        val bound = if (target == null) args else JsonObject(args + ("appId" to JsonPrimitive(target)))
                        if (name == "miniapp_update") update(bound) else repository.request(caller, name, bound)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        buildJsonObject {
                            put("ok", false)
                            put("error", when (e) {
                                is MiniAppBridgeException -> e.code
                                is SecurityException -> "denied"
                                is IllegalArgumentException -> "invalid_request"
                                else -> "storage_error"
                            })
                            (e as? MiniAppBridgeException)?.candidates?.let { put("candidates", it) }
                        }
                    }
                    listOf(UIMessagePart.Text(app.amber.feature.plugin.redactPluginData(result).toString()))
                },
            ))
        }
        addTool("miniapp_list",
            "按标题 query 或 appId 查小应用。先找原应用，同名多项请用户选。用 tool_search 找 miniapp_read 查原键、miniapp_data_write 记账改账、miniapp_update 改界面。仅用户明确新建且无目标才创建。试算和回执只用文字，未确认写入就说未入账，冲突禁止另建。" +
                (if (target == null && caller.canBind) " miniapp_bind 可授权已有 Bot。" else ""),
            emptyList(), "query", "appId")
        addTool("miniapp_read",
            "view=keys lists store/key/type. data requires store=sharedStore|storage and either key or prefix. Follow nextCursor to end. source reads current output. Join chunks/HTML by offset,nextOffset only with same etag/version. Preserve existing store and schema.",
            listOf("appId", "view"), "store", "key", "prefix", "cursor", "offset")
        addTool("miniapp_data_write",
            "Write one original sharedStore or storage key. append stable record key + value (reuse on retry), patch shallow object or delete with ifMatch=etag, upsert full value with etag or absent. Read back on uncertainty. Never seed sample data.",
            listOf("appId", "store", "op", "key"), "value", "ifMatch")
        addTool("miniapp_update",
            "Change UI/logic only. Read all source first, pass complete output {title,description,icon,category,permissions,html}. Keep original data keys and load on open/resume/refresh.",
            listOf("appId", "expectedBaseVersion", "output"))
        if (caller.canBind && target == null) addTool("miniapp_bind",
            "Only at the user's request, grant an existing botId data, edit (includes code), or none (revoke).",
            listOf("appId", "botId", "access"))
    }

    private suspend fun update(args: JsonObject): JsonObject {
        val id = args.required("appId")
        val version = args["expectedBaseVersion"]?.jsonPrimitive?.intOrNull ?: failMini("invalid_request")
        val output = args["output"]?.jsonObject ?: failMini("invalid_request")
        if (output.keys.any { it == "id" || it == "appId" }) failMini("invalid_request")
        val app = repository.saveRevision(id, MiniAppOutputParser().parse(output.toString()), version, caller)
        return buildJsonObject {
            put("ok", true)
            put("appId", id)
            put("version", app.version)
            put("htmlHash", app.htmlHash ?: repository.sha256(app.htmlContent))
            put("changed", app.version != version)
        }
    }
}
