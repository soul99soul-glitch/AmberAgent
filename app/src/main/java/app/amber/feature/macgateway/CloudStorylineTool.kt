package app.amber.feature.macgateway

import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.CLOUD_STORYLINE_MANAGE
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal fun cloudStorylineTool(
    connection: MacGatewayConnection?,
    conversationId: Uuid,
    messages: List<UIMessage>,
    store: CloudStorylines,
    pairedClient: suspend (MacGatewayConnection) -> MacGatewayClient?,
): Tool? {
    if (connection == null || connection.role == GatewayEndpointRole.MAC || connection.deviceId.isBlank()) return null
    val anchor = messages.lastOrNull { it.role == MessageRole.USER }
    return Tool(
        name = CLOUD_STORYLINE_MANAGE,
        description = "用户关心公开事件后续或说「帮我盯着、有进展告诉我」时，可自主提炼公开关键词用 watch 交云端持续跟进。用 list 查看，不想追时用 stop 撤销或 mute 静音，只传公开摘要，绝不传原话、私密细节或凭据。",
        parameters = {
            InputSchema.Obj(buildJsonObject {
                putJsonObject("action") {
                    put("type", "string")
                    put("enum", JsonArray(listOf("list", "watch", "stop", "mute").map(::JsonPrimitive)))
                }
                putJsonObject("subject") {
                    put("type", "string"); put("maxLength", 80); put("description", "watch 必填，公开主题")
                }
                putJsonObject("angle") {
                    put("type", "string"); put("maxLength", 80); put("description", "watch 必填，关注角度")
                }
                putJsonObject("known_fact") {
                    put("type", "string"); put("maxLength", 150); put("description", "已知公开进展")
                }
                putJsonObject("mode") {
                    put("type", "string"); put("enum", JsonArray(STORYLINE_MODES.map(::JsonPrimitive)))
                    put("default", "explicit")
                }
                putJsonObject("next_milestone_ms") {
                    put("type", "integer"); put("minimum", 1); put("description", "下个节点的 Unix 毫秒时间戳")
                }
                putJsonObject("storyline_id") {
                    put("type", "string"); put("description", "stop / mute 必填，从 list 取得可管理的 ID")
                }
            }, required = listOf("action"), additionalProperties = false)
        },
        needsApproval = false,
        execute = { input ->
            val result = try {
                val client = checkNotNull(pairedClient(connection))
                val args = input.jsonObject
                fun field(key: String) = args[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.let {
                    require(it.isString)
                    it.content.trim()
                }
                val action = field("action")
                when (action) {
                    "list" -> {
                        val feed = checkNotNull(store.refresh(client))
                        buildJsonObject {
                            putJsonArray("storylines") {
                                for (line in feed.storylines) addJsonObject {
                                    put("storyline_id", line.id)
                                    put("title", line.title)
                                    put("mode", line.mode)
                                    put("can_manage", line.canManage)
                                }
                            }
                        }
                    }
                    "watch" -> {
                        val milestone = args["next_milestone_ms"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.let {
                            require(!it.isString)
                            requireNotNull(it.longOrNull)
                        }
                        val request = StorylineRequest.explicit(
                            field("subject").orEmpty(), field("angle").orEmpty(), field("known_fact").orEmpty(),
                            connection.deviceId, conversationId, requireNotNull(anchor), field("mode") ?: "explicit", milestone,
                        )
                        val line = client.createStoryline(request)
                        store.refresh(client)
                        buildJsonObject { put("ok", true); put("storyline_id", line.id) }
                    }
                    "stop", "mute" -> {
                        val id = requireNotNull(field("storyline_id")?.takeIf(String::isNotBlank))
                        val feed = checkNotNull(store.refresh(client))
                        val line = requireNotNull(feed.storylines.singleOrNull { it.id == id && it.canManage })
                        store.stop(client, line, delete = action == "stop")
                        store.refresh(client)
                        buildJsonObject { put("ok", true) }
                    }
                    else -> throw IllegalArgumentException()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalArgumentException) {
                buildJsonObject { put("error", "请核对参数和可管理的跟进 ID，只能使用简短公开关键词，不能包含原话、隐私或凭据。") }
            } catch (_: Exception) {
                buildJsonObject { put("error", "无法确认云端跟进状态，请检查配对连接后用 list 核对。") }
            }
            listOf(UIMessagePart.Text(result.toString()))
        },
    )
}
