package app.amber.feature.recipe

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.plugin.redactPluginData
import app.amber.feature.runtime.ContentDigest
import kotlinx.serialization.json.*

internal fun scriptTools(registry: RecipeRegistry, catalog: BlockCatalog, newCall: () -> BlockCatalog): List<Tool> {
    fun tool(id: String, help: String, fields: Map<String, String>, required: List<String>, mutating: Boolean = true,
             execute: suspend (JsonObject) -> JsonObject) = Tool(
        name = id, description = help,
        parameters = { InputSchema.Obj(properties = buildJsonObject {
            fields.forEach { (key, type) -> put(key, buildJsonObject { put("type", type) }) }
        }, required = required.ifEmpty { null }) },
        needsApproval = mutating, mandatoryApproval = mutating, allowsAutoApproval = !mutating,
        execute = { args -> listOf(UIMessagePart.Text(redactPluginData(execute(args.jsonObject)).toString())) },
    )
    val key = mapOf("name" to "string")
    val hash = mapOf("expected_hash" to "string")
    fun ScriptPackage.summary(digest: String) = buildJsonObject {
        put("name", name)
        put("tool", "script__$name")
        put("hash", digest)
        put("runtime", runtime)
        put("allow_remote", allow_remote)
    }
    return buildList {
        add(tool("block_call", "调用本轮已安装的具名 recipe__ 或 script__，只传名称与输入。", key + ("inputs" to "object"),
            listOf("name", "inputs")) { newCall().invoke("block_call", it).jsonObject })
        add(tool("scripts_list", "列出本地脚本包和当前版本哈希。", emptyMap(), emptyList(), mutating = false) {
            val items = registry.installed().filter { it.name.startsWith("script:") }
            buildJsonObject { put("scripts", JsonArray(items.map { parseScript(it.manifestJson).summary(it.digest) })) }
        })
        add(tool("script_read", "读取本地脚本包和哈希。", key, listOf("name"), mutating = false) {
            val record = registry.get("script:" + it.stringField("name")) ?: return@tool blockFailure("unavailable")
            buildJsonObject {
                put("hash", record.digest)
                put("script", Json.parseToJsonElement(record.manifestJson))
            }
        })
        add(tool("script_write", "安装 amber.script.v1，含 schema、name、runtime (js/shell)、source、可选 inputs、allow_remote 默认关闭。JS 函数体使用 inputs 和 amber.call(name,args)，Shell 使用 AMBER_INPUTS。更新须 expected_hash。",
            hash + ("script" to "object"), listOf("script")) { args ->
            val text = args.getValue("script").jsonObject.toString()
            val script = parseScript(text)
            val expected = if ("expected_hash" in args) requireNotNull(args.stringField("expected_hash")) else EMPTY_RECIPE_DIGEST
            val candidate = ContentDigest.sha256(text)
            val applied = registry.apply("script:" + script.name, text, ContentDigest.bind(expected, candidate))
            if (applied is RecipeRegistryApplyResult.Applied) script.summary(candidate) else blockFailure("stale")
        })
        add(tool("script_delete", "按名称与当前哈希删除本地脚本包。", key + hash, listOf("name", "expected_hash")) {
            val deleted = registry.delete("script:" + it.stringField("name"), requireNotNull(it.stringField("expected_hash")))
            if (deleted is RecipeRegistryDeleteResult.Deleted) buildJsonObject { put("ok", true) } else blockFailure("stale")
        })
        for (script in catalog.scripts) {
            val types = blockInputs(script.inputs)
            val id = "script__" + script.name
            add(tool(id, script.description ?: "运行本地 $id", types.associate { it.name to it.type },
                types.filter { it.required }.map { it.name }) { newCall().call(id, it) })
        }
    }
}
