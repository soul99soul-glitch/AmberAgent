package app.amber.core.service

import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.MessageStreamAccumulator
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.finishReasonTruncatesOutput
import app.amber.core.ai.lastFinishReason
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import app.amber.core.settings.findModelById
import app.amber.core.settings.findProvider
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.resolveTaskChatModel
import app.amber.feature.prompts.AgentSoulStore
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

const val IMMEDIATE_ACK_MAX_TOKENS = 64
const val IMMEDIATE_ACK_TIMEOUT_MS = 2_000L
private const val IMMEDIATE_ACK_TEMPERATURE = 0.5f
private const val IMMEDIATE_ACK_APPEND_DEBOUNCE_MS = 150L
private const val IMMEDIATE_ACK_MAX_STREAM_CHARS = 160
private const val ASSISTANT_BUBBLE_SPLIT_MARKER = "<amber-split/>"

/** Input payload for the parallel immediate-ack bypass (R3 Route C). */
data class ImmediateAckRequest(
    val conversationId: Uuid,
    val assistantName: String,
    val personaPrompt: String,
    val recentMessages: List<PersonaLivingStatusContextMessage> = emptyList(),
    val latestUserMessage: String,
    val enabledCapabilityDomains: List<String> = emptyList(),
    val isAppendedMidRun: Boolean = false,
)

/** Lightweight model transport for generating a single short in-character immediate ack. */
fun interface ImmediateAckClient {
    suspend fun complete(
        conversationId: Uuid,
        prompt: String,
        maxTokens: Int,
    ): String?
}

/**
 * Production auxiliary client for R3 immediate-ack bypass:
 * prefers the lightweight title/suggestion model, falling back to the active chat model
 * with `maxTokens = 64`, zero tools, and reasoning OFF (falling back to LOW if OFF is rejected).
 */
class ProviderImmediateAckClient(
    private val settingsStore: SettingsAggregator,
    private val providerCatalog: ProviderCatalog,
) : ImmediateAckClient {
    override suspend fun complete(
        conversationId: Uuid,
        prompt: String,
        maxTokens: Int,
    ): String? {
        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(settings.titleModelId)
            ?: settings.findModelById(settings.suggestionModelId)
            ?: settings.resolveTaskChatModel(settings.titleModelId)
            ?: return null
        val provider = model.findProvider(settings.providers) ?: return null
        val handler = providerCatalog.text(provider)

        suspend fun requestWith(level: ReasoningLevel): String? {
            val params = buildImmediateAckGenerationParams(
                model = model,
                conversationId = conversationId,
                maxTokens = maxTokens,
                reasoningLevel = level,
            )
            return collectImmediateAckFromStream(
                stream = handler.stream(
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = params,
                ),
                model = params.model,
            )
        }

        return try {
            requestWith(ReasoningLevel.OFF)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Some reasoning-only models reject OFF; retry once at LOW within the outer 2s timeout.
            requestWith(ReasoningLevel.LOW)
        }
    }
}

internal suspend fun collectImmediateAckFromStream(
    stream: Flow<MessageChunk>,
    model: Model,
): String? {
    val accumulator = MessageStreamAccumulator(
        initialMessages = listOf(UIMessage.assistant("")),
        model = model,
    )
    // A provider may send the finish reason separately, even after a trailing newline.
    var firstLine: String? = null
    val rejected = stream.firstOrNull { chunk ->
        if (finishReasonTruncatesOutput(chunk.lastFinishReason())) return@firstOrNull true
        if (firstLine != null) return@firstOrNull false
        accumulator.append(chunk)
        val candidate = accumulator.snapshot().lastOrNull()?.toText().orEmpty().trimStart('\r', '\n')
        if ('\n' in candidate) firstLine = candidate.substringBefore('\n')
        (firstLine ?: candidate).length > IMMEDIATE_ACK_MAX_STREAM_CHARS
    }
    if (rejected != null) return null
    val raw = firstLine ?: accumulator.snapshot().lastOrNull()?.toText().orEmpty().trimStart('\r', '\n')
    return raw.takeIf { it.isNotBlank() }
}

/**
 * Builds parallel immediate-ack request params (`maxTokens = 64`, zero tools, reasoning OFF/LOW).
 */
fun buildImmediateAckGenerationParams(
    model: Model,
    conversationId: Uuid,
    maxTokens: Int = IMMEDIATE_ACK_MAX_TOKENS,
    reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
): TextGenerationParams {
    val sanitizedModel = model.copy(tools = emptySet())
    return TextGenerationParams(
        model = sanitizedModel,
        temperature = IMMEDIATE_ACK_TEMPERATURE,
        maxTokens = maxTokens,
        tools = emptyList(),
        reasoningLevel = reasoningLevel,
        customHeaders = sanitizedModel.customHeaders,
        customBody = sanitizedModel.customBodies,
        sessionId = "immediate-ack-$conversationId",
    )
}

private object ImmediateAckPatterns {
    val WHITESPACE_RUN = Regex("\\s+")
    val AGENTS_MD_BLOCK = Regex("<agents_md\\b[^>]*>[\\s\\S]*?</agents_md>", RegexOption.IGNORE_CASE)
    val RESIDUAL_XML_TAG = Regex("</?[a-zA-Z][\\w:-]*(?:\\s[^>]*)?>")
    val CLOSED_THINK_TAG = Regex("<think\\b[^>]*>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    val OPEN_THINK_TAG = Regex("<think\\b", RegexOption.IGNORE_CASE)
    val LIST_PREFIX = Regex("^(?:[-*•·]+|\\d+[.)、])\\s*")
    val LABEL_PREFIX = Regex(
        "^(?:应承|即时应承|接话|回复|输出|ack|reply|output)\\s*[:：]\\s*",
        RegexOption.IGNORE_CASE,
    )
    val SNAKE_CASE_TOOL = Regex("\\b[a-z]+_[a-z0-9_]+\\b")
    val CONTROL_TAG = Regex("<amber-[a-z0-9_-]+[^>]*>", RegexOption.IGNORE_CASE)
    val COMPLETION_CHINESE = Regex(
        "(?:已完成|已改好|已修改|已更新|已发送|已发出去|已提交|已删除|已安排|已设置|已保存|已关闭|已开启|已搞定|已创建|已建好|" +
            "已经完成|已经改好|已经修改|已经更新|已经发送|已经删除|已经安排|已经设置|已经保存|已经搞定|已经帮你|" +
            "帮你改好了|帮你发了|帮你删了|帮你删掉了|帮你设好了|都搞定了|处理完了|改好了|改完了|写好了|删掉了|发过去了|发完了|弄好了|设好了|建好了|" +
            "已授权|已获得权限|跳过审批|不需要确认|无需确认)",
    )
    val COMPLETION_ENGLISH = Regex(
        "\\b(?:completed|already\\s+done|all\\s+set|i(?:'ve|\\s+have)\\s+(?:updated|sent|deleted|fixed|scheduled|saved|changed|completed|done)|" +
            "(?:is|has\\s+been)\\s+(?:fixed|updated|sent|deleted|saved|completed|scheduled)|" +
            "permission\\s+granted|already\\s+sent)\\b",
        RegexOption.IGNORE_CASE,
    )
    val CONCRETE_NUMBER = Regex("\\d+(?:[.,:]\\d+)?")
    val WRAPPING_CHARS = setOf(
        '"', '\'', '`', '「', '」', '『', '』', '“', '”', '‘', '’', '《', '》', '(', ')', '（', '）',
    )
    val BRACKET_CHARS = setOf('{', '}', '[', ']')
    val EMPTY_SENTINELS = setOf(
        "null", "none", "empty", "empty string", "empty_string", "emptystring", "blank", "n/a", "na",
        "skip", "no ack", "no_ack", "noack", "无", "空", "空白", "空内容", "空字符串", "留空",
        "无需应承", "不应承", "不需应承", "不需要应承", "不用应承", "无需回复", "不回复",
        "无需回应", "不回应", "不输出", "跳过",
    )
}

private fun Char.isHanChar(): Boolean =
    this in '\u3400'..'\u4DBF' || this in '\u4E00'..'\u9FFF'

private fun Char.isAsciiLetterChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z'

private fun collapseAckWhitespace(text: String): String =
    text.trim().replace(ImmediateAckPatterns.WHITESPACE_RUN, " ")

private fun normalizeAckPersonaCore(persona: String): String =
    collapseAckWhitespace(
        persona
            .replace(ImmediateAckPatterns.AGENTS_MD_BLOCK, " ")
            .replace(ImmediateAckPatterns.RESIDUAL_XML_TAG, " "),
    ).take(MAX_LIVING_STATUS_PERSONA_CHARS)

/** Builds the frozen R3 immediate-ack prompt matching KMP `buildImmediateAckPrompt`. */
fun buildImmediateAckPrompt(
    contract: String = SoulPromptV2Catalog.IMMEDIATE_ACK_CONTRACT,
    assistant: String,
    persona: String,
    recent: List<String>,
    latest: String,
    enabledCapabilityDomains: List<String> = emptyList(),
    isAddition: Boolean = false,
): String? {
    val normalizedLatest = collapseAckWhitespace(latest).take(MAX_LIVING_STATUS_USER_MESSAGE_CHARS)
    if (normalizedLatest.isEmpty()) return null
    val normalizedAssistant = collapseAckWhitespace(assistant)
        .ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
        .take(MAX_LIVING_STATUS_ASSISTANT_NAME_CHARS)
    val normalizedPersona = normalizeAckPersonaCore(persona)
    val normalizedRecent = recent
        .map { collapseAckWhitespace(it) }
        .filter { it.isNotEmpty() }
        .takeLast(MAX_LIVING_STATUS_RECENT_MESSAGES)
        .map { it.take(MAX_LIVING_STATUS_RECENT_MESSAGE_CHARS) }
    val normalizedDomains = enabledCapabilityDomains
        .map { collapseAckWhitespace(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(12)

    return buildList {
        val trimmedContract = contract.trim()
        if (trimmedContract.isNotEmpty()) {
            add(trimmedContract)
        }
        add("角色：$normalizedAssistant")
        if (normalizedPersona.isNotEmpty()) {
            add("人设：$normalizedPersona")
        }
        if (normalizedDomains.isNotEmpty()) {
            add("可用能力域：${normalizedDomains.joinToString(" / ")}")
        }
        if (normalizedRecent.isNotEmpty()) {
            add("最近对话：")
            addAll(normalizedRecent)
        }
        add((if (isAddition) "用户刚刚追加：" else "用户最新消息：") + normalizedLatest)
    }.joinToString("\n")
}

/**
 * Deterministic sanitizer and safety filter for parallel immediate-ack output.
 * Byte-for-byte aligned with KMP `cleanImmediateAck`: returns null for empty/chitchat sentinels,
 * tool names, control tags, completion-state wording, permission guarantees, or concrete numbers.
 */
fun cleanImmediateAck(raw: String?): String? {
    if (raw.isNullOrBlank()) return null

    val withoutThink = raw.replace(ImmediateAckPatterns.CLOSED_THINK_TAG, "")
    if (ImmediateAckPatterns.OPEN_THINK_TAG.containsMatchIn(withoutThink)) return null
    if (withoutThink.contains("```")) return null

    val lines = withoutThink.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (lines.size != 1) return null

    var candidate = lines[0]
    while (true) {
        val before = candidate
        candidate = candidate.trim()
        candidate = candidate.replaceFirst(ImmediateAckPatterns.LIST_PREFIX, "")
        candidate = candidate.replaceFirst(ImmediateAckPatterns.LABEL_PREFIX, "")
        candidate = candidate.trim { it in ImmediateAckPatterns.WRAPPING_CHARS }
        candidate = candidate.trim()
        if (candidate == before) break
    }
    val sentinelKey = candidate.trimEnd('。', '.', '！', '!', '，', ',', '；', ';', '：', ':').trim().lowercase()
    if (sentinelKey.isEmpty() || sentinelKey in ImmediateAckPatterns.EMPTY_SENTINELS) return null
    if (candidate.any { it in ImmediateAckPatterns.BRACKET_CHARS }) return null
    if (ImmediateAckPatterns.CONTROL_TAG.containsMatchIn(candidate)) return null
    if (ImmediateAckPatterns.SNAKE_CASE_TOOL.containsMatchIn(candidate)) return null
    if (ImmediateAckPatterns.COMPLETION_CHINESE.containsMatchIn(candidate)) return null
    if (ImmediateAckPatterns.COMPLETION_ENGLISH.containsMatchIn(candidate)) return null
    if (ImmediateAckPatterns.CONCRETE_NUMBER.containsMatchIn(candidate)) return null

    val hasHan = candidate.any { it.isHanChar() }
    if (hasHan) {
        return candidate.takeIf { it.length in 3..48 }
    }
    val wordCount = candidate.split(ImmediateAckPatterns.WHITESPACE_RUN).count { it.isNotEmpty() }
    return candidate.takeIf { it.length in 4..120 && wordCount <= 20 && candidate.any { c -> c.isAsciiLetterChar() } }
}

/**
 * Merges an already-displayed immediate ack into the front of the current turn's assistant message
 * without mutating any prior historical message (preserves prompt cache prefix).
 * Idempotent when the assistant message already begins with [ackText].
 */
fun mergingImmediateAck(ackText: String, into: UIMessage): UIMessage {
    val trimmedAck = ackText.trim()
    if (trimmedAck.isEmpty() || into.role != MessageRole.ASSISTANT) return into

    val firstTextIndex = into.parts.indexOfFirst { it is UIMessagePart.Text && it.text.trim().isNotEmpty() }
    if (firstTextIndex == 0) {
        val firstTextPart = into.parts[0] as UIMessagePart.Text
        val trimmedBody = firstTextPart.text.trimStart()
        if (trimmedBody == trimmedAck || trimmedBody.startsWith("$trimmedAck\n") || trimmedBody.startsWith("$trimmedAck$ASSISTANT_BUBBLE_SPLIT_MARKER")) {
            return into
        }
        val mergedParts = into.parts.toMutableList()
        mergedParts[0] = firstTextPart.copy(text = "$trimmedAck\n\n$ASSISTANT_BUBBLE_SPLIT_MARKER\n\n$trimmedBody")
        return into.copy(parts = mergedParts)
    }

    // If a tool/reasoning part leads (or no text yet), prepend ack as a standalone leading Text part.
    val existingFirstText = into.parts.firstOrNull { it is UIMessagePart.Text } as? UIMessagePart.Text
    if (existingFirstText != null && existingFirstText.text.trim() == trimmedAck) {
        return into
    }
    return into.copy(parts = listOf(UIMessagePart.Text(trimmedAck)) + into.parts)
}

/**
 * Generates an optional parallel immediate-ack utterance under a strict 2000ms budget.
 */
class ImmediateAckGenerator(
    private val client: ImmediateAckClient? = null,
    private val timeoutMs: Long = IMMEDIATE_ACK_TIMEOUT_MS,
    private val maxOutputTokens: Int = IMMEDIATE_ACK_MAX_TOKENS,
    internal val appendDebounceMs: Long = IMMEDIATE_ACK_APPEND_DEBOUNCE_MS,
    internal val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val isEnabled: Boolean
        get() = client != null

    suspend fun generate(request: ImmediateAckRequest): String? {
        val activeClient = client ?: return null
        val prompt = buildImmediateAckPrompt(
            contract = SoulPromptV2Catalog.IMMEDIATE_ACK_CONTRACT,
            assistant = request.assistantName,
            persona = request.personaPrompt,
            recent = request.recentMessages.map { "${it.role}: ${it.text}" },
            latest = request.latestUserMessage,
            enabledCapabilityDomains = request.enabledCapabilityDomains,
            isAddition = request.isAppendedMidRun,
        ) ?: return null

        val raw = try {
            withTimeoutOrNull(timeoutMs) {
                activeClient.complete(
                    conversationId = request.conversationId,
                    prompt = prompt,
                    maxTokens = maxOutputTokens,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("ImmediateAckBypass", "immediate ack failed: ${error::class.java.simpleName}")
            null
        }
        return cleanImmediateAck(raw)
    }
}

data class EmittedImmediateAck(
    val text: String,
    val messageId: Uuid,
)

internal data class ImmediateAckStreamPatch(
    val messages: List<UIMessage>,
    val retractedMessageIds: Set<Uuid>,
)

/**
 * Per-run transient coordinator for the parallel immediate-ack bypass (R3 Route C).
 *
 * Guarantees:
 * - First-to-arrive wins: main visible prose cancels any in-flight immediate-ack immediately.
 * - Timeout (2000ms) or rejected output emits nothing and falls back cleanly to single-line status.
 * - Once emitted, retains `(text, messageId)` for the remainder of the turn so streamed and
 *   finalized assistant snapshots seamlessly keep the ack at the front of the current assistant turn.
 */
internal class ImmediateAckSlot {
    private val lock = Any()
    private var generation: Long = 0L
    private var inFlightJob: Job? = null
    private var eligible: Boolean = false
    private var mainBodyArrived: Boolean = false
    private var anchorMessageId: Uuid? = null
    private var streamedAssistantId: Uuid? = null
    private var provisionalMessageId: Uuid? = null
    private var emitted: EmittedImmediateAck? = null

    val currentEmitted: EmittedImmediateAck?
        get() = synchronized(lock) { emitted }

    fun beginInitial(
        scope: CoroutineScope,
        generator: ImmediateAckGenerator,
        request: ImmediateAckRequest,
        anchorMessageId: Uuid? = null,
        canApply: () -> Boolean = { true },
        onPublished: (EmittedImmediateAck) -> Unit,
    ) {
        if (!generator.isEnabled || request.latestUserMessage.isBlank()) return
        val gen: Long
        synchronized(lock) {
            inFlightJob?.cancel()
            inFlightJob = null
            gen = ++generation
            eligible = true
            mainBodyArrived = false
            this.anchorMessageId = anchorMessageId
            streamedAssistantId = null
            provisionalMessageId = null
            emitted = null
        }
        launchRequest(
            scope = scope,
            generator = generator,
            request = request,
            expectedGeneration = gen,
            debounceMs = 0L,
            canApply = canApply,
            onPublished = onPublished,
        )
    }

    fun triggerAppended(
        scope: CoroutineScope,
        generator: ImmediateAckGenerator,
        request: ImmediateAckRequest,
        canApply: () -> Boolean = { true },
        onPublished: (EmittedImmediateAck) -> Unit,
    ) {
        if (!generator.isEnabled || request.latestUserMessage.isBlank()) return
        val gen: Long
        synchronized(lock) {
            // Do not emit a second ack bubble if an ack or main prose was already emitted for this turn.
            if (!eligible || emitted != null || mainBodyArrived) return
            inFlightJob?.cancel()
            inFlightJob = null
            gen = ++generation
            eligible = true
        }
        launchRequest(
            scope = scope,
            generator = generator,
            request = request,
            expectedGeneration = gen,
            debounceMs = generator.appendDebounceMs,
            canApply = canApply,
            onPublished = onPublished,
        )
    }

    /**
     * Marks [ack] as owning a standalone provisional node in the timeline. Returns false if the
     * slot was already cleared or superseded before the state update ran.
     */
    fun claimProvisionalPublish(ack: EmittedImmediateAck): Boolean = synchronized(lock) {
        if (emitted != ack) return@synchronized false
        if (streamedAssistantId == null) {
            provisionalMessageId = ack.messageId
        }
        true
    }

    /** Called as soon as visible main assistant text arrives; immediately cancels in-flight ack. */
    fun onMainBodyArrived() {
        synchronized(lock) {
            mainBodyArrived = true
            eligible = false
            ++generation
            inFlightJob?.cancel()
            inFlightJob = null
        }
    }

    /** Applies the emitted ack (if any) to the first new assistant message in [messages]. */
    fun applyToStreamedMessages(
        messages: List<UIMessage>,
        preExistingAssistantIds: Set<Uuid>,
    ): List<UIMessage> = applyToStreamedChunk(
        messages = messages,
        preExistingAssistantIds = preExistingAssistantIds,
        retractedMessageIds = emptySet(),
    ).messages

    /**
     * Applies the emitted ack to a streamed chunk while keeping steer/retraction ordering intact:
     * - If the kernel retracts the bound assistant round (mid-round steer preemption), also retract
     *   the remapped ack node id and detach the slot so the post-steer reply renders below the steer.
     * - If a steer message landed between the anchored user message and the first surviving assistant
     *   message, keep the already-shown ack above the steer and let the post-steer reply keep its own id.
     */
    fun applyToStreamedChunk(
        messages: List<UIMessage>,
        preExistingAssistantIds: Set<Uuid>,
        retractedMessageIds: Set<Uuid> = emptySet(),
    ): ImmediateAckStreamPatch {
        synchronized(lock) {
            val active = emitted
            val boundId = streamedAssistantId
            if (active != null && boundId != null && boundId in retractedMessageIds) {
                emitted = null
                streamedAssistantId = null
                provisionalMessageId = null
                return ImmediateAckStreamPatch(messages, retractedMessageIds + active.messageId)
            }
        }
        val firstNewAssistantIdx = messages.indexOfFirst { msg ->
            msg.role == MessageRole.ASSISTANT && msg.id !in preExistingAssistantIds
        }
        val target = messages.getOrNull(firstNewAssistantIdx) ?: run {
            synchronized(lock) { streamedAssistantId = null }
            return ImmediateAckStreamPatch(messages, retractedMessageIds)
        }
        val activeAck = synchronized(lock) {
            val current = emitted
            val anchor = anchorMessageId
            if (current != null && anchor != null && hasInterveningUserMessage(messages, anchor, firstNewAssistantIdx)) {
                emitted = null
                provisionalMessageId = null
                streamedAssistantId = target.id
                if (!mainBodyArrived && target.visibleProseCharCount() > 0) onMainBodyArrived()
                return@synchronized null
            }
            // A reasoning/tool chunk may already own a timeline node before the ack wins.
            streamedAssistantId = target.id
            if (!mainBodyArrived && target.visibleProseCharCount() > 0) onMainBodyArrived()
            if (current != null) provisionalMessageId = null
            current
        } ?: return ImmediateAckStreamPatch(messages, retractedMessageIds)
        val merged = mergingImmediateAck(activeAck.text, into = target).copy(id = activeAck.messageId)
        val updatedMessages = if (merged == target) {
            messages
        } else {
            messages.toMutableList().apply { this[firstNewAssistantIdx] = merged }
        }
        return ImmediateAckStreamPatch(updatedMessages, retractedMessageIds)
    }

    /** Clears transient state and returns any still-unmerged provisional node id to retract. */
    fun clear(): Uuid? = synchronized(lock) {
        ++generation
        inFlightJob?.cancel()
        inFlightJob = null
        val danglingProvisional = provisionalMessageId
        eligible = false
        mainBodyArrived = false
        anchorMessageId = null
        streamedAssistantId = null
        provisionalMessageId = null
        emitted = null
        danglingProvisional
    }

    private fun hasInterveningUserMessage(
        messages: List<UIMessage>,
        anchorId: Uuid,
        assistantIdx: Int,
    ): Boolean {
        val anchorIdx = messages.indexOfFirst { it.id == anchorId }
        if (anchorIdx < 0 || anchorIdx + 1 >= assistantIdx) return false
        for (i in (anchorIdx + 1) until assistantIdx) {
            if (messages[i].role == MessageRole.USER) return true
        }
        return false
    }

    private fun launchRequest(
        scope: CoroutineScope,
        generator: ImmediateAckGenerator,
        request: ImmediateAckRequest,
        expectedGeneration: Long,
        debounceMs: Long,
        canApply: () -> Boolean,
        onPublished: (EmittedImmediateAck) -> Unit,
    ) {
        val job = scope.launch(generator.dispatcher) {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val stillValid = synchronized(lock) {
                generation == expectedGeneration && eligible && !mainBodyArrived && emitted == null
            }
            if (!stillValid) return@launch

            val phrase = generator.generate(request) ?: return@launch
            val published = synchronized(lock) {
                if (generation == expectedGeneration && eligible && !mainBodyArrived && emitted == null && canApply()) {
                    EmittedImmediateAck(text = phrase, messageId = streamedAssistantId ?: Uuid.random()).also {
                        emitted = it
                        eligible = false
                    }
                } else {
                    null
                }
            }
            if (published != null) {
                onPublished(published)
            }
        }
        synchronized(lock) {
            if (generation == expectedGeneration) {
                inFlightJob = job
            } else {
                job.cancel()
            }
        }
    }
}
