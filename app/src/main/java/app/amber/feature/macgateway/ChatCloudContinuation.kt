package app.amber.feature.macgateway

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.toolOutputIsFailure
import app.amber.feature.runtime.ToolEffect
import app.amber.feature.runtime.ToolEffectStatus
import app.amber.feature.runtime.approvalDigest
import app.amber.feature.runtime.argsDigest
import app.amber.feature.runtime.sha256Hex
import app.amber.feature.tools.TOOL_DELEGATE_TO
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal const val CONTINUATION_PREFIX = "android-continuation."

internal fun MacGatewayConnection.continuationBinding(conversation: String) =
    sha256Hex(listOf(gatewayId, deviceId, fingerprint, conversation).joinToString("\u0000"))

internal fun MacGatewayConnection.standby(conversation: String, task: String): String {
    require(isPublicCloudText(task) && CloudDialogueContract.isValidText(task))
    return buildJsonObject {
        put("ok", true)
        put("status", "background_standby")
        put("binding", continuationBinding(conversation))
        put("task", task)
        put("message", "尚未派发，请在本机继续。仅在后台保活失效时尝试交棒。")
    }.toString()
}

internal data class ChatCloudContinuation(
    val requestId: String, val conversationId: String, val text: String, val needsAutomaticGrant: Boolean,
)

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonObject.enabled(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/** Only the public objective and a count may leave. Check the durable ledger against the run's
 * own tool outputs because checkpointing deliberately clears resultPayload from the ledger. */
internal fun planCloudContinuation(
    runId: String, conversation: String, anchor: UIMessage, messages: List<UIMessage>,
    effects: List<ToolEffect>, connection: MacGatewayConnection,
): ChatCloudContinuation? {
    if (runId.isBlank() || conversation.isBlank() || effects.isEmpty() || anchor.role != MessageRole.USER ||
        anchor.annotations.isNotEmpty() || anchor.syncOrigin != null || anchor.originGatewayId != null ||
        anchor.replyTo != null || anchor.parts.any { it !is UIMessagePart.Text || !it.metadata.isNullOrEmpty() }
    ) return null
    val original = anchor.toText().trim()
    if (!isPublicCloudText(original)) return null
    val index = messages.indexOfLast { it.role == MessageRole.USER }
    if (index < 0 || messages[index].id != anchor.id) return null
    val steps = messages.drop(index + 1)
    if (steps.any { it.virtualScreenRunId != null || it.syncOrigin != null }) return null
    val calls = steps.flatMap { it.getTools() }
    val ledger = effects.associateBy { it.toolCallId }
    if (calls.isEmpty() || ledger.size != effects.size || calls.size != ledger.size ||
        calls.map { it.toolCallId }.toSet() != ledger.keys
    ) return null
    var searches = 0
    var exact = false
    var approved: String? = null
    for (call in calls) {
        val effect = ledger.getValue(call.toolCallId)
        if (effect.runId != runId || effect.toolName != call.toolName || effect.status != ToolEffectStatus.FINISHED ||
            effect.argsDigest != argsDigest(call.input) ||
            effect.approvalDigest != approvalDigest(runId, call.toolCallId, effect.argsDigest) ||
            !call.isExecuted || call.isPending || call.approvalState is ToolApprovalState.Denied ||
            toolOutputIsFailure(call.output)
        ) return null
        when (call.toolName) {
            "tools_list", "tool_search", "scrape_web" -> continue
            "search_web", TOOL_DELEGATE_TO -> {
                val input = call.inputAsJson() as? JsonObject ?: return null
                val raw = (call.output.firstOrNull() as? UIMessagePart.Text)?.text ?: return null
                val receipt = runCatching { MacGatewayJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
                if (call.toolName == "search_web") {
                    val query = input.string("query")?.trim() ?: return null
                    if (receipt.string("status") !in setOf("ok", "partial") || receipt.string("query") != query) return null
                    searches++
                    exact = exact || query == original
                } else {
                    val task = input.string("task")?.trim() ?: return null
                    if (approved != null || !input.enabled("ifBackgroundExpires") || input.string("target") != "cloud" ||
                        !receipt.enabled("ok") || receipt.string("status") != "background_standby" ||
                        receipt.string("binding") != connection.continuationBinding(conversation) ||
                        receipt.string("task") != task || !isPublicCloudText(task)
                    ) return null
                    approved = task
                }
            }
            else -> return null
        }
    }
    val goal = approved ?: original.takeIf { exact } ?: return null
    val text = goal + if (searches == 0) "" else "\n本机已完成 ${searches} 次公开检索，请核实资料后继续。"
    if (!CloudDialogueContract.isValidText(text)) return null
    return ChatCloudContinuation(CONTINUATION_PREFIX + sha256Hex(runId), conversation, text, approved == null)
}

internal fun Throwable.isDefiniteContinuationRejection() =
    this is MacGatewayException.Unauthorized || this is MacGatewayException.Forbidden ||
        this is MacGatewayException.NotFound || this is MacGatewayException.CertificateMismatch ||
        this is MacGatewayException.Conflict ||
        this is MacGatewayException.Server && statusCode in 400..499 && statusCode != 408
