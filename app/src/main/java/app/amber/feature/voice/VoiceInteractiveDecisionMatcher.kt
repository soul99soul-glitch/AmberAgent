package app.amber.feature.voice

import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.PendingApprovalItem
import app.amber.feature.runtime.AgentLiveStatusNotifier
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.capabilityForTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

data class VoiceAskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String> = emptyList(),
    val selectionType: String = "text",
)

sealed class PendingVoiceInteraction {
    abstract val toolCallId: String

    data class ToolApproval(
        override val toolCallId: String,
        val toolName: String,
        val naturalTitle: String,
        val isHighRisk: Boolean,
    ) : PendingVoiceInteraction()

    data class AskUser(
        override val toolCallId: String,
        val questions: List<VoiceAskUserQuestion>,
    ) : PendingVoiceInteraction()
}

sealed class VoiceDecisionMatch {
    data class Approve(
        val toolCallId: String,
        val spokenConfirmation: String,
    ) : VoiceDecisionMatch()

    data class Deny(
        val toolCallId: String,
        val reason: String,
        val spokenConfirmation: String,
    ) : VoiceDecisionMatch()

    data class RequireExplicitConfirm(
        val toolCallId: String,
        val prompt: String,
    ) : VoiceDecisionMatch()

    data class AnswerAskUser(
        val toolCallId: String,
        val answerJson: String,
        val spokenConfirmation: String,
    ) : VoiceDecisionMatch()

    data object Unmatched : VoiceDecisionMatch()
}

/**
 * Pure-logic parser and matcher for hands-free voice approval of pending [UIMessagePart.Tool]
 * calls and `ask_user` prompts.
 *
 * Safety invariant:
 * - Ambiguous utterances or casual backchannels NEVER approve a tool call.
 * - Destructive / high-risk operations NEVER approve on a single turn; they require explicit
 *   second confirmation (while the on-screen approval card remains clickable at any time).
 */
object VoiceInteractiveDecisionMatcher {
    private val json = Json { ignoreUnknownKeys = true }
    private val punctuation = Regex("[\\s，。！？、；：,.!?;:\"'“”‘’（）()【】\\[\\]]+")
    private val choiceOrdinal = Regex("(?:第|option|choice)?([1-9][0-9]*|[一二两三四五六七八九])(?:个|项|号)?")
    private val choiceSeparator = Regex("\\s*(?:和|以及|、|，|,|\\band\\b)\\s*", RegexOption.IGNORE_CASE)

    private val highRiskToolNames = setOf(
        "external_file_delete",
        "external_file_write",
        "file_delete",
        "sms_send",
        "call_phone",
        "contacts_write",
        "ssh_exec",
        "terminal_exec",
        "shell_exec",
        "provider_config_apply",
        "provider_config_set_model_slot",
        "soul_import",
        "recipe_import",
        "mcp_import",
        "skill_promote",
        "miniapp_send",
    )

    private val highRiskNameTokens = listOf(
        "delete", "remove", "drop", "format", "wipe", "destroy",
        "pay", "transfer", "purchase", "order", "sms_send", "call_phone",
        "shell", "exec", "ssh", "sudo",
    )

    private val destructiveInputTokens = listOf(
        "rm -rf", "rm -r", "drop table", "delete from", "truncate ",
        "mkfs", "shutdown", "reboot", "format ", "转账", "付款", "支付", "清空", "删除",
    )

    private val denyExactWords = setOf(
        "拒绝", "不同意", "取消", "算了", "不要", "不行", "不执行", "别执行",
        "别弄了", "别发了", "停", "停止", "取消吧", "算了吧", "不要执行", "先别",
        "算了取消吧", "deny", "cancel", "no", "reject", "stop", "don't", "do not", "abort",
    ).mapTo(hashSetOf(), ::normalize)

    private val approveExactWords = setOf(
        "同意", "允许", "批准", "执行", "可以", "好的可以", "可以执行", "确认",
        "确认执行", "确定", "确定执行", "同意执行", "允许执行", "批准执行", "执行吧",
        "好执行吧", "就这么办", "没问题执行吧", "继续执行", "放行",
        "approve", "allow", "confirm", "yes", "yes do it", "go ahead", "proceed",
    ).mapTo(hashSetOf(), ::normalize)

    private val explicitHighRiskConfirmPhrases = setOf(
        "确认执行", "确定执行", "明确同意", "确认继续", "我确认执行", "确认无误",
        "确定要执行", "确认批准", "confirm execute", "yes confirm", "i confirm",
    ).mapTo(hashSetOf(), ::normalize)

    private val ambiguousWords = setOf(
        "嗯", "嗯嗯", "哦", "噢", "啊", "好", "好的", "行", "行吧",
        "看看", "等等", "等一下", "先等等", "再说", "再看看", "让我想想",
        "好像可以", "大概行", "应该吧", "maybe", "wait", "hmm", "uh",
    )

    fun extractPendingInteraction(tool: UIMessagePart.Tool): PendingVoiceInteraction? {
        if (!tool.isPending || tool.isExecuted) return null
        if (tool.toolName.equals("ask_user", ignoreCase = true)) {
            val questions = parseAskUserQuestions(tool.input)
            if (questions.isEmpty()) return null
            return PendingVoiceInteraction.AskUser(
                toolCallId = tool.toolCallId,
                questions = questions,
            )
        }
        val title = runCatching {
            describeToolActivityNaturally(tool.toolName, tool.input, isPendingApproval = false)
        }.getOrNull()?.trim().orEmpty().ifEmpty { tool.toolName }

        return PendingVoiceInteraction.ToolApproval(
            toolCallId = tool.toolCallId,
            toolName = tool.toolName,
            naturalTitle = title,
            isHighRisk = isHighRiskTool(tool.toolName, tool.input) ||
                AgentLiveStatusNotifier.requiresInAppApprovalOnly(tool),
        )
    }

    /**
     * Maps a cross-device [PendingApprovalItem] (`/v2/approvals/pending`) into a [PendingVoiceInteraction]
     * for spoken announcements and safe hands-free voice decisions.
     */
    fun extractPendingCrossDeviceInteraction(item: PendingApprovalItem): PendingVoiceInteraction {
        val sourceLabel = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
        if (item.isAskUser && !item.mustApproveLocally) {
            val questionText = item.question?.trim()?.takeIf { it.isNotEmpty() }
                ?: item.detail.trim().takeIf { it.isNotEmpty() }
                ?: "${sourceLabel}有提问需要你回答"
            val opts = item.options.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
            return PendingVoiceInteraction.AskUser(
                toolCallId = item.id,
                questions = listOf(
                    VoiceAskUserQuestion(
                        id = item.id,
                        question = questionText,
                        options = opts,
                        selectionType = if (opts.isEmpty()) "text" else "single",
                    ),
                ),
            )
        }
        val baseTitle = item.detail.trim().takeIf { it.isNotEmpty() }
            ?: runCatching {
                describeToolActivityNaturally(item.toolName, "", isPendingApproval = false)
            }.getOrNull()?.trim().orEmpty().ifEmpty { item.toolName.ifBlank { "跨端操作" } }
        return PendingVoiceInteraction.ToolApproval(
            toolCallId = item.id,
            toolName = item.toolName,
            naturalTitle = "${sourceLabel}上的${baseTitle.take(40)}",
            isHighRisk = item.highRisk || item.mustApproveLocally || isHighRiskTool(item.toolName, item.detail),
        )
    }

    fun formatCrossDeviceAnnouncement(
        item: PendingApprovalItem,
        interaction: PendingVoiceInteraction,
    ): String {
        if (item.mustApproveLocally && interaction is PendingVoiceInteraction.ToolApproval) {
            return "【跨端高风险待确认】${interaction.naturalTitle} 需要你在原设备亲自确认。请简短提醒用户前往原设备确认，或者直接说「取消」来拒绝。"
        }
        if (item.highRisk && interaction is PendingVoiceInteraction.ToolApproval) {
            return "【跨端高风险待确认】${interaction.naturalTitle} 需要在手机前台完成生物识别后批准。用户也可以说「取消」来拒绝。"
        }
        return formatAnnouncement(interaction)
    }

    /**
     * Matches a voice utterance against a cross-device [PendingApprovalItem].
     * Strictly enforces `mustApproveLocally` (`requiresLocalApproval` or `L3`): voice can NEVER approve it,
     * only deny it or remind the user to confirm on the originating device.
     */
    fun matchCrossDevice(
        utterance: String,
        item: PendingApprovalItem,
        highRiskPromptedIds: Set<String> = emptySet(),
    ): VoiceDecisionMatch {
        val interaction = extractPendingCrossDeviceInteraction(item)
        val matched = match(utterance, interaction, highRiskPromptedIds)
        if (item.mustApproveLocally) {
            return when (matched) {
                is VoiceDecisionMatch.Deny -> matched
                is VoiceDecisionMatch.Approve,
                is VoiceDecisionMatch.RequireExplicitConfirm -> VoiceDecisionMatch.RequireExplicitConfirm(
                    toolCallId = item.id,
                    prompt = "「${(interaction as? PendingVoiceInteraction.ToolApproval)?.naturalTitle ?: item.toolName}」属于高风险操作，必须在原设备上亲自确认；如果要拒绝，可以直接说「取消」。",
                )
                else -> VoiceDecisionMatch.Unmatched
            }
        }
        if (item.highRisk && (matched is VoiceDecisionMatch.Approve || matched is VoiceDecisionMatch.RequireExplicitConfirm)) {
            return VoiceDecisionMatch.RequireExplicitConfirm(
                toolCallId = item.id,
                prompt = "请在手机屏幕上完成生物识别后批准。你也可以说「取消」来拒绝。",
            )
        }
        return matched
    }

    /** Extracts a clean plain-text answer from [VoiceDecisionMatch.AnswerAskUser.answerJson] for `/v2/approvals/{id}/resolve`. */
    fun extractPlainAnswerText(answerJson: String): String {
        val trimmed = answerJson.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val root = json.parseToJsonElement(trimmed).jsonObject
            val answers = root["answers"]?.jsonObject ?: return@runCatching trimmed
            answers.values.firstOrNull()?.let { el ->
                when (el) {
                    is JsonPrimitive -> el.contentOrNull
                    else -> el.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString("、")
                }
            } ?: trimmed
        }.getOrDefault(trimmed)
    }

    fun isHighRiskTool(toolName: String, input: String = ""): Boolean {
        val normalizedName = toolName.trim().lowercase(Locale.ROOT)
        if (normalizedName in highRiskToolNames || normalizedName.startsWith("script__") ||
            normalizedName == "block_call" || normalizedName.startsWith("recipe__")) return true
        if (normalizedName == "device_call" && runCatching {
                json.parseToJsonElement(input).jsonObject["tool"]?.jsonPrimitive?.contentOrNull?.trim() == "block_run"
            }.getOrDefault(false)) return true
        if (capabilityForTool(toolName)?.riskFloor == ToolRisk.High) return true
        if (highRiskNameTokens.any { normalizedName.contains(it) }) return true
        val loweredInput = input.lowercase(Locale.ROOT)
        if (destructiveInputTokens.any { loweredInput.contains(it) }) return true
        return false
    }

    fun formatAnnouncement(interaction: PendingVoiceInteraction): String = when (interaction) {
        is PendingVoiceInteraction.ToolApproval -> {
            if (interaction.isHighRisk) {
                "【待确认高风险操作】准备执行「${interaction.naturalTitle}」。请简短说明风险，用户可先说「同意」再做二次确认，也可以在屏幕上操作或说「取消」。"
            } else {
                "【待确认操作】准备执行「${interaction.naturalTitle}」。请简短口头询问用户是否同意执行，告知用户可直接说「同意」或「取消」，也能随时在屏幕上点。"
            }
        }
        is PendingVoiceInteraction.AskUser -> when (val first = interaction.questions.singleOrNull()) {
            null -> "主脑有几项问题，请在屏幕上填写后一起提交。"
            else -> {
                val optionText = if (first.options.isNotEmpty()) {
                    val preview = first.options.take(4).mapIndexed { index, option ->
                        "第${index + 1}个：${option.take(24)}"
                    }.joinToString("；")
                    "可选项有：$preview。"
                } else {
                    ""
                }
                "【待用户回答】主脑提问：「${first.question.take(80)}」。${optionText}请用一句自然口语向用户发问，用户可以直接口头回答或说选第几个。"
            }
        }
    }

    fun match(
        utterance: String,
        pending: PendingVoiceInteraction,
        highRiskPromptedIds: Set<String> = emptySet(),
    ): VoiceDecisionMatch {
        val raw = utterance.trim()
        if (raw.isEmpty()) return VoiceDecisionMatch.Unmatched
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return VoiceDecisionMatch.Unmatched

        return when (pending) {
            is PendingVoiceInteraction.ToolApproval -> {
                if (raw.any { it == '?' || it == '？' }) VoiceDecisionMatch.Unmatched
                else matchToolApproval(normalized, pending, highRiskPromptedIds)
            }
            is PendingVoiceInteraction.AskUser -> matchAskUser(raw, normalized, pending)
        }
    }

    private val approvalFillerPrefixes = listOf(
        "没问题", "嗯嗯", "好的", "行吧", "那就", "嗯", "好", "行", "那", "我",
    )

    private val approvalFillerSuffixes = listOf(
        "吧", "啊", "呀", "哦", "咯", "了", "的",
    )

    private fun stripApprovalFillers(normalized: String): String {
        var core = normalized
        var changed = true
        while (changed && core.isNotEmpty()) {
            changed = false
            val matchedPrefix = approvalFillerPrefixes.firstOrNull { prefix ->
                core.startsWith(prefix) && core.length > prefix.length
            }
            if (matchedPrefix != null) {
                core = core.removePrefix(matchedPrefix)
                changed = true
            }
        }
        changed = true
        while (changed && core.isNotEmpty()) {
            changed = false
            val matchedSuffix = approvalFillerSuffixes.firstOrNull { suffix ->
                core.endsWith(suffix) && core.length > suffix.length
            }
            if (matchedSuffix != null) {
                core = core.removeSuffix(matchedSuffix)
                changed = true
            }
        }
        return core
    }

    private fun matchToolApproval(
        normalized: String,
        pending: PendingVoiceInteraction.ToolApproval,
        highRiskPromptedIds: Set<String>,
    ): VoiceDecisionMatch {
        val stripped = stripApprovalFillers(normalized)
        if (normalized in denyExactWords || (stripped.isNotEmpty() && stripped !in ambiguousWords && stripped in denyExactWords)) {
            return VoiceDecisionMatch.Deny(
                toolCallId = pending.toolCallId,
                reason = "用户通过语音取消了该操作",
                spokenConfirmation = "好的，已取消「${pending.naturalTitle}」。",
            )
        }

        val highRiskCore = normalized.removeSuffix("吧").removeSuffix("了")
        val isExplicitHighRiskConfirm = normalized in explicitHighRiskConfirmPhrases ||
            highRiskCore in explicitHighRiskConfirmPhrases
        val isStandardApprove = normalized in approveExactWords ||
            (stripped.isNotEmpty() && stripped !in ambiguousWords && stripped in approveExactWords)
        if (!isStandardApprove && !isExplicitHighRiskConfirm) {
            return VoiceDecisionMatch.Unmatched
        }

        if (pending.isHighRisk) {
            if (pending.toolCallId in highRiskPromptedIds && isExplicitHighRiskConfirm) {
                return VoiceDecisionMatch.Approve(
                    toolCallId = pending.toolCallId,
                    spokenConfirmation = "已收到明确确认，继续执行「${pending.naturalTitle}」。",
                )
            }
            return VoiceDecisionMatch.RequireExplicitConfirm(
                toolCallId = pending.toolCallId,
                prompt = "「${pending.naturalTitle}」属于高风险操作，请再明确说一次「确认执行」，或者直接在屏幕上点击同意。",
            )
        }

        return VoiceDecisionMatch.Approve(
            toolCallId = pending.toolCallId,
            spokenConfirmation = "好的，已帮你批准「${pending.naturalTitle}」。",
        )
    }

    private fun matchAskUser(
        raw: String,
        normalized: String,
        pending: PendingVoiceInteraction.AskUser,
    ): VoiceDecisionMatch {
        if (normalized in ambiguousWords || VoiceBargeInPolicy.isLightweightBackchannel(raw)) {
            return VoiceDecisionMatch.Unmatched
        }
        val question = pending.questions.singleOrNull() ?: return VoiceDecisionMatch.Unmatched
        val multi = question.selectionType == "multi"
        if ((multi || question.selectionType == "single") && raw.any { it == '?' || it == '？' }) {
            return VoiceDecisionMatch.Unmatched
        }
        val selected = when {
            multi && normalized in setOf("全选", "都要", "全部") -> question.options
            multi -> choiceSeparator.split(raw).map { choice ->
                matchOption(normalize(choice), question.options) ?: return VoiceDecisionMatch.Unmatched
            }.distinct()
            else -> listOfNotNull(matchOption(normalized, question.options))
        }
        if (selected.isEmpty() && (question.selectionType != "text" || normalized in denyExactWords)) {
            return VoiceDecisionMatch.Unmatched
        }
        val payload = buildJsonObject {
            put("answers", buildJsonObject {
                if (multi) put(question.id, buildJsonArray { selected.forEach { add(JsonPrimitive(it)) } })
                else put(question.id, JsonPrimitive(selected.singleOrNull() ?: raw))
            })
        }
        return VoiceDecisionMatch.AnswerAskUser(
            toolCallId = pending.toolCallId,
            answerJson = payload.toString(),
            spokenConfirmation = if (selected.isEmpty()) "好的，已把你的回答提交给主脑。"
                else "好的，已选择${selected.joinToString("和") { "「$it」" }}。",
        )
    }

    private fun matchOption(normalized: String, options: List<String>): String? {
        val label = normalized.removePrefix("我").removePrefix("要").removePrefix("选")
        options.singleOrNull { normalize(it) == normalized }?.let { return it }
        options.singleOrNull { normalize(it) == label }?.let { return it }
        if (label in setOf("最后一个", "最后一项", "last")) return options.lastOrNull()
        val ordinal = when (label) {
            "first", "one" -> 1
            "second", "two" -> 2
            "third", "three" -> 3
            "fourth", "four" -> 4
            else -> {
                val token = choiceOrdinal.matchEntire(label)?.groupValues?.get(1) ?: return null
                token.toIntOrNull() ?: ("一二三四五六七八九".indexOf(token.replace('两', '二')) + 1)
            }
        }
        return options.getOrNull(ordinal - 1)
    }

    internal fun parseAskUserQuestions(input: String): List<VoiceAskUserQuestion> = runCatching {
        val root = json.parseToJsonElement(input).jsonObject
        val arr = root["questions"]?.jsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val q = obj["question"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty() || q.isEmpty()) return@mapNotNull null
            val options = obj["options"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?: emptyList()
            val selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "text"
            VoiceAskUserQuestion(
                id = id,
                question = q,
                options = options,
                selectionType = selectionType,
            )
        }.takeIf { it.size == arr.size && it.map(VoiceAskUserQuestion::id).distinct().size == it.size }.orEmpty()
    }.getOrDefault(emptyList())

    private fun normalize(raw: String): String = raw
        .trim()
        .replace(punctuation, "")
        .lowercase(Locale.ROOT)
}
