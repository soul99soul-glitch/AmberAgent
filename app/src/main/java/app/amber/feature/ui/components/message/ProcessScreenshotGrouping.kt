package app.amber.feature.ui.components.message

import androidx.compose.runtime.Immutable
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.dialogueHostSource
import app.amber.core.model.MessageNode
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.RelayContract
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Immutable
data class ProcessScreenshotItem(
    val id: String,
    val url: String,
    val caption: String?,
    val runKey: String,
    val relayId: String? = null,
)

@Immutable
data class ProcessScreenshotGroup(
    val runKey: String,
    val items: List<ProcessScreenshotItem>,
)

@Immutable
data class MessageProcessScreenshotPolicy(
    val anchoredGroupsByPartIndex: Map<Int, ProcessScreenshotGroup> = emptyMap(),
    val absorbedPartIndices: Set<Int> = emptySet(),
    val partialToolReplacements: Map<Int, UIMessagePart.Tool> = emptyMap(),
) {
    val signature: Int by lazy(LazyThreadSafetyMode.NONE) {
        var result = 1
        anchoredGroupsByPartIndex.forEach { (idx, group) ->
            result = 31 * result + idx
            result = 31 * result + group.runKey.hashCode()
            result = 31 * result + group.items.size
            group.items.forEach { item ->
                result = 31 * result + item.url.hashCode()
                result = 31 * result + (item.caption?.hashCode() ?: 0)
            }
        }
        absorbedPartIndices.forEach { idx ->
            result = 31 * result + idx
        }
        partialToolReplacements.forEach { (idx, tool) ->
            result = 31 * result + idx
            result = 31 * result + tool.output.size
        }
        result
    }
}

@Immutable
internal data class ProcessScreenshotTimelineProjection(
    val hasAnyScreenshots: Boolean = false,
    val messagePolicies: Map<Int, MessageProcessScreenshotPolicy> = emptyMap(),
    val standaloneGroupsByMessageIndex: Map<Int, List<ProcessScreenshotGroup>> = emptyMap(),
    val omittedMessageIndices: Set<Int> = emptySet(),
    val absorbedToAnchorMessageIndex: Map<Int, Int> = emptyMap(),
) {
    companion object {
        val Empty = ProcessScreenshotTimelineProjection()
    }
}

private val PROCESS_SCREENSHOT_SOURCE_KINDS = setOf(
    "virtual_screen_capture",
    "physical_screen_capture",
    "webview_screenshot",
    "remote_virtual_screen_capture",
    "remote_screen_capture",
)

private val NON_SCREENSHOT_EXPLICIT_SOURCE_KINDS = setOf(
    "system_media",
    "workspace_file",
    "chat_upload",
)

private val REMOTE_SCREEN_TOOL_NAMES = setOf(
    "android_virtual_screen_run",
    "android_virtual_screen_screenshot",
    "screen.snapshot",
    "screen_screenshot",
)

private val SCREEN_PROCESS_DIR_REGEX = Regex("""(?:^|/)screen-process/([^/]+)/""")
private val VIRTUAL_OR_REMOTE_CAPTURE_FILE_REGEX = Regex(
    """(?:^|/|_)((?:virtual|remote|android-virtual)-screen(?:[-.][^/?#]*)?\.(?:jpe?g|png|webp))$""",
    RegexOption.IGNORE_CASE,
)

internal fun UIMessagePart.Image.isProcessScreenshotMetadata(): Boolean {
    val kind = metadata?.jsonString("source_kind")?.lowercase() ?: return false
    return kind in PROCESS_SCREENSHOT_SOURCE_KINDS
}

internal fun UIMessagePart.CrossDeviceCard.isRelayScreenCard(): Boolean =
    kind.equals(CrossDeviceUnifiedContract.CARD_KIND_SCREEN, ignoreCase = true) &&
        (cardId.startsWith("screen:relay:") || cardId.startsWith("file:in:"))

private fun UIMessagePart.CrossDeviceCard.isRelayScreenshotMirror(screenRelayIds: Set<String>): Boolean {
    val imageName = payload.jsonString("name") ?: title
    val relayId = when {
        cardId.startsWith("screen:relay:") -> cardId.removePrefix("screen:relay:")
        cardId.startsWith("file:in:") -> cardId.removePrefix("file:in:")
        cardId.startsWith("file:relay:") -> cardId.removePrefix("file:relay:")
        kind.equals(CrossDeviceUnifiedContract.CARD_KIND_FILE, ignoreCase = true) &&
            !cardId.startsWith("file:out:") && payload.jsonString("targetDeviceId") == null ->
            payload.jsonString("relayId") ?: cardId.removePrefix("file:")
        else -> return false
    }
    return relayId in screenRelayIds ||
        RelayContract.isToolScreenImage(RelayContract.KIND_IMAGE, payload.jsonString("mimeType").orEmpty(), imageName)
}

private fun UIMessagePart.Image.relayId(): String? =
    metadata?.jsonString("relay_id") ?: metadata?.jsonString("relayId")

internal fun isScreenCaptureFilenameOrPath(raw: String?): Boolean {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    if (SCREEN_PROCESS_DIR_REGEX.containsMatchIn(value)) return true
    return VIRTUAL_OR_REMOTE_CAPTURE_FILE_REGEX.containsMatchIn(value)
}

/**
 * Fast O(parts) check used by [app.amber.feature.ui.pages.chat.ChatTimelinePlanReuseCache]
 * to detect whether a streaming tail node could contribute to or anchor a process screenshot group.
 */
internal fun nodeMayContainProcessScreenshot(node: MessageNode?): Boolean {
    val message = node?.currentMessage ?: return false
    if (message.role != MessageRole.ASSISTANT) return false
    return message.parts.any { part ->
        when (part) {
            is UIMessagePart.Image -> part.url.isNotBlank() && (
                !message.virtualScreenRunId.isNullOrBlank() ||
                    part.relayId() != null ||
                    part.isProcessScreenshotMetadata() ||
                    isScreenCaptureFilenameOrPath(part.metadata?.jsonString("name")) ||
                    isScreenCaptureFilenameOrPath(part.url)
                )
            is UIMessagePart.CrossDeviceCard -> part.kind == CrossDeviceUnifiedContract.CARD_KIND_SCREEN ||
                part.kind == CrossDeviceUnifiedContract.CARD_KIND_FILE
            is UIMessagePart.Tool ->
                part.output.any { it is UIMessagePart.CrossDeviceCard && it.kind == CrossDeviceUnifiedContract.CARD_KIND_SCREEN } ||
                    (part.toolName in setOf("device_call", "relay_receive_item") && part.isExecuted) ||
                    ((part.toolName == "send_to_chat" || !message.virtualScreenRunId.isNullOrBlank()) &&
                        part.output.any { it is UIMessagePart.Image })
            else -> false
        }
    }
}

private data class GroupAccumulator(
    val runKey: String,
    val anchorMessageIndex: Int,
    val anchorPartIndex: Int,
    val items: MutableList<ProcessScreenshotItem> = mutableListOf(),
    val seenUrls: HashSet<String> = HashSet(),
    val seenRelayIds: HashSet<String> = HashSet(),
) {
    fun addIfNew(item: ProcessScreenshotItem) {
        val relay = item.relayId?.trim()?.takeIf { it.isNotEmpty() }
        if (relay != null && !seenRelayIds.add(relay)) return
        if (!seenUrls.add(item.url)) return
        items.add(item)
    }
}

private data class MessagePartAccumulation(
    val absorbedParts: MutableSet<Int> = LinkedHashSet(),
    val anchorRunKeysByPart: MutableMap<Int, MutableList<String>> = LinkedHashMap(),
    val partialTools: MutableMap<Int, UIMessagePart.Tool> = LinkedHashMap(),
    val touchedRunKeys: MutableSet<String> = LinkedHashSet(),
)

/**
 * Projects existing conversation [MessageNode]s into collapsible process-screenshot groups
 * keyed by runId (or single tool call when no runId exists), without requiring any new
 * storage schema.
 *
 * Invariants:
 * - All process screenshots sharing the same `runId` (local virtual screen or cross-device
 *   remote control) collapse into a single [ProcessScreenshotGroup] anchored at the first
 *   occurrence.
 * - Different `runId`s never merge, even when adjacent in the timeline.
 * - Text / conclusion bubbles and non-screenshot attachments are never collapsed.
 */
internal fun buildProcessScreenshotTimelineProjection(
    nodes: List<MessageNode>,
): ProcessScreenshotTimelineProjection {
    if (nodes.isEmpty()) return ProcessScreenshotTimelineProjection.Empty

    val groupsByRunKey = LinkedHashMap<String, GroupAccumulator>()
    val perMessage = HashMap<Int, MessagePartAccumulation>()

    var activeScreenRunId: String? = null
    val relayIdToRunKey = HashMap<String, String>()
    val screenCardRelayIds = HashSet<String>()
    val screenCardImageRefs = HashSet<String>()

    fun indexScreenCard(part: UIMessagePart) {
        if (part is UIMessagePart.CrossDeviceCard &&
            part.kind.equals(CrossDeviceUnifiedContract.CARD_KIND_SCREEN, ignoreCase = true) && !part.isRelayScreenCard()
        ) {
            val imageRef = part.payload.jsonString("imageRef") ?: return
            screenCardImageRefs.add(imageRef)
            part.payload.jsonString("relayId")?.let(screenCardRelayIds::add)
        }
    }

    nodes.forEachIndexed { msgIndex, node ->
        val message = node.currentMessage
        if (message.role == MessageRole.USER) {
            activeScreenRunId = null
            return@forEachIndexed
        }
        if (message.role != MessageRole.ASSISTANT) return@forEachIndexed

        val messageRunId = message.virtualScreenRunId?.trim()?.takeIf { it.isNotEmpty() }
        if (messageRunId != null) {
            activeScreenRunId = messageRunId
        }

        message.parts.forEachIndexed { partIndex, part ->
            indexScreenCard(part)
            when (part) {
                is UIMessagePart.Tool -> {
                    part.output.forEach(::indexScreenCard)
                    when (part.toolName) {
                        "screen_open_app", "screen_screenshot" -> {
                            val outObj = part.outputJsonObjectOrNull()
                            val runId = outObj?.jsonString("run_id") ?: outObj?.jsonString("runId")
                            if (!runId.isNullOrBlank()) activeScreenRunId = runId
                        }
                        "screen_stop" -> {
                            activeScreenRunId = null
                        }
                        "send_to_chat" -> {
                            if (part.isEligibleMediaTool()) {
                                collectSendToChatProcessScreenshots(
                                    msgIndex = msgIndex,
                                    partIndex = partIndex,
                                    message = message,
                                    tool = part,
                                    activeScreenRunId = activeScreenRunId,
                                    groupsByRunKey = groupsByRunKey,
                                    perMessage = perMessage,
                                )
                            }
                        }
                        "device_call" -> {
                            if (part.isExecuted && !part.isPending && part.approvalState !is ToolApprovalState.Denied) {
                                val resolvedRemoteRun = collectDeviceCallProcessScreenshots(
                                    msgIndex = msgIndex,
                                    partIndex = partIndex,
                                    message = message,
                                    tool = part,
                                    groupsByRunKey = groupsByRunKey,
                                    perMessage = perMessage,
                                    relayIdToRunKey = relayIdToRunKey,
                                )
                                if (!resolvedRemoteRun.isNullOrBlank()) {
                                    activeScreenRunId = resolvedRemoteRun
                                }
                            }
                        }
                    }
                }

                is UIMessagePart.Image -> {
                    if (part.url.isNotBlank() && isTopLevelProcessScreenshot(part, message)) {
                        val explicitRunId = part.metadata?.jsonString("run_id")
                            ?: part.metadata?.jsonString("runId")
                            ?: messageRunId
                        val runKey = if (!explicitRunId.isNullOrBlank()) {
                            "run:$explicitRunId"
                        } else {
                            "msg:${message.id}"
                        }
                        val caption = part.metadata?.jsonString("caption")
                            ?: part.metadata?.jsonString("title")
                        val relayId = part.relayId()
                        val acc = groupsByRunKey.getOrPut(runKey) {
                            val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
                            msgAcc.anchorRunKeysByPart.getOrPut(partIndex) { mutableListOf() }.add(runKey)
                            GroupAccumulator(runKey, msgIndex, partIndex)
                        }
                        acc.addIfNew(
                            ProcessScreenshotItem(
                                id = "${message.id}:$partIndex:img",
                                url = part.url,
                                caption = caption,
                                runKey = runKey,
                                relayId = relayId,
                            ),
                        )
                        val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
                        msgAcc.absorbedParts.add(partIndex)
                        msgAcc.touchedRunKeys.add(runKey)
                    }
                }

                else -> Unit
            }
        }
    }

    val screenRelayIds = HashSet(screenCardRelayIds)
    screenRelayIds.addAll(relayIdToRunKey.keys)
    groupsByRunKey.values.forEach { group -> group.items.mapNotNullTo(screenRelayIds) { it.relayId } }
    val seenRelayIds = HashSet(screenCardRelayIds)

    // An inbox card or receive tool can precede the device call that identifies its relay.
    nodes.forEachIndexed { msgIndex, node ->
        val message = node.currentMessage
        if (message.role != MessageRole.ASSISTANT) return@forEachIndexed
        message.parts.forEachIndexed { partIndex, part ->
            when {
                part is UIMessagePart.Tool && part.toolName == "relay_receive_item" && part.isEligibleMediaTool() -> {
                    collectRelayReceiveProcessScreenshots(
                        msgIndex, partIndex, message, part, screenRelayIds, relayIdToRunKey, groupsByRunKey, perMessage,
                    )
                }
                (part is UIMessagePart.CrossDeviceCard && part.isRelayScreenshotMirror(screenRelayIds)) ||
                    (part is UIMessagePart.Image &&
                        (part.relayId() in screenCardRelayIds || part.url in screenCardImageRefs)) -> {
                    perMessage.getOrPut(msgIndex, ::MessagePartAccumulation).absorbedParts.add(partIndex)
                }
            }
        }
    }
    if (perMessage.isEmpty()) return ProcessScreenshotTimelineProjection.Empty

    val builtGroups = buildMap {
        groupsByRunKey.forEach { (runKey, acc) ->
            val images = acc.items.filter { item ->
                if (item.url in screenCardImageRefs) return@filter false
                val relayId = item.relayId ?: return@filter true
                val deviceCallGroup = relayIdToRunKey[relayId]?.let(groupsByRunKey::get)
                val mirrorsDeviceCall = deviceCallGroup != null && deviceCallGroup.runKey != runKey &&
                    deviceCallGroup.items.any { it.relayId == relayId }
                !mirrorsDeviceCall && seenRelayIds.add(relayId)
            }
            if (images.isNotEmpty()) put(runKey, ProcessScreenshotGroup(runKey, images))
        }
    }

    val messagePolicies = HashMap<Int, MessageProcessScreenshotPolicy>()
    val standaloneGroupsByMessageIndex = HashMap<Int, List<ProcessScreenshotGroup>>()
    val omittedMessageIndices = HashSet<Int>()
    val absorbedToAnchorMessageIndex = HashMap<Int, Int>()

    perMessage.forEach { (msgIndex, msgAcc) ->
        val node = nodes[msgIndex]
        val message = node.currentMessage
        val anchoredAtMessage = msgAcc.anchorRunKeysByPart.values.flatten().mapNotNull { builtGroups[it] }
        val hasOtherVisibleContent = messageHasOtherVisibleContent(
            node = node,
            message = message,
            absorbedParts = msgAcc.absorbedParts,
            partialTools = msgAcc.partialTools,
        )

        if (!hasOtherVisibleContent) {
            if (anchoredAtMessage.isNotEmpty()) {
                standaloneGroupsByMessageIndex[msgIndex] = anchoredAtMessage
            } else {
                omittedMessageIndices.add(msgIndex)
                val anchorMsgIndex = msgAcc.touchedRunKeys.firstNotNullOfOrNull { key ->
                    groupsByRunKey[key]?.anchorMessageIndex?.takeIf { key in builtGroups }
                }
                if (anchorMsgIndex != null) {
                    absorbedToAnchorMessageIndex[msgIndex] = anchorMsgIndex
                }
            }
        } else {
            val anchoredByPart = LinkedHashMap<Int, ProcessScreenshotGroup>()
            msgAcc.anchorRunKeysByPart.forEach { (partIdx, keys) ->
                // Each part index belongs to one tool/image so at most one group anchors per part index.
                val primaryKey = keys.firstOrNull() ?: return@forEach
                builtGroups[primaryKey]?.let { anchoredByPart[partIdx] = it }
            }
            messagePolicies[msgIndex] = MessageProcessScreenshotPolicy(
                anchoredGroupsByPartIndex = anchoredByPart,
                absorbedPartIndices = msgAcc.absorbedParts.toSet(),
                partialToolReplacements = msgAcc.partialTools.toMap(),
            )
        }
    }

    return ProcessScreenshotTimelineProjection(
        hasAnyScreenshots = builtGroups.isNotEmpty(),
        messagePolicies = messagePolicies,
        standaloneGroupsByMessageIndex = standaloneGroupsByMessageIndex,
        omittedMessageIndices = omittedMessageIndices,
        absorbedToAnchorMessageIndex = absorbedToAnchorMessageIndex,
    )
}

private fun UIMessagePart.Tool.isEligibleMediaTool(): Boolean {
    if (!isExecuted || isPending || approvalState is ToolApprovalState.Denied) return false
    val status = toolStatusFromMessagePart(
        tool = this,
        loading = false,
        content = outputJsonElementOrNull(),
    )
    return status !in setOf(AgentToolStatus.FAILED, AgentToolStatus.TIMED_OUT, AgentToolStatus.INTERRUPTED)
}

private fun collectSendToChatProcessScreenshots(
    msgIndex: Int,
    partIndex: Int,
    message: UIMessage,
    tool: UIMessagePart.Tool,
    activeScreenRunId: String?,
    groupsByRunKey: LinkedHashMap<String, GroupAccumulator>,
    perMessage: HashMap<Int, MessagePartAccumulation>,
) {
    val inputObj = tool.inputJsonObjectOrNull()
    val outputObj = tool.outputJsonObjectOrNull()
    val inputPaths = extractInputPaths(inputObj)
    val toolCaption = outputObj?.jsonString("caption")
        ?: inputObj?.jsonString("caption")
        ?: outputObj?.jsonString("title")
        ?: inputObj?.jsonString("title")

    val images = tool.output.filterIsInstance<UIMessagePart.Image>().filter { it.url.isNotBlank() }
    if (images.isEmpty()) return

    val processImages = mutableListOf<UIMessagePart.Image>()
    val remainingImages = mutableListOf<UIMessagePart.Image>()
    images.forEachIndexed { idx, img ->
        val inputPath = inputPaths.getOrNull(idx) ?: inputPaths.singleOrNull()
        if (isSendToChatProcessScreenshot(img, inputPath, message)) {
            processImages.add(img)
        } else {
            remainingImages.add(img)
        }
    }
    if (processImages.isEmpty()) return

    val runDirFromInput = inputPaths.firstNotNullOfOrNull { path ->
        SCREEN_PROCESS_DIR_REGEX.find(path)?.groupValues?.getOrNull(1)
    }
    val explicitRunId = processImages.firstNotNullOfOrNull { img ->
        img.metadata?.jsonString("run_id") ?: img.metadata?.jsonString("runId")
    } ?: outputObj?.jsonString("run_id")
        ?: outputObj?.jsonString("runId")
        ?: inputObj?.jsonString("run_id")
        ?: inputObj?.jsonString("runId")
        ?: message.virtualScreenRunId?.trim()?.takeIf { it.isNotEmpty() }

    val runKey = when {
        !explicitRunId.isNullOrBlank() -> "run:$explicitRunId"
        !runDirFromInput.isNullOrBlank() -> {
            val activeDir = activeScreenRunId?.let {
                java.util.UUID.nameUUIDFromBytes(it.toByteArray()).toString()
            }
            if (activeScreenRunId != null && activeDir == runDirFromInput) {
                "run:$activeScreenRunId"
            } else {
                "run-dir:$runDirFromInput"
            }
        }
        !activeScreenRunId.isNullOrBlank() -> "run:$activeScreenRunId"
        else -> "tool:${tool.toolCallId.ifBlank { "${message.id}:$partIndex" }}"
    }

    val acc = groupsByRunKey.getOrPut(runKey) {
        val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
        msgAcc.anchorRunKeysByPart.getOrPut(partIndex) { mutableListOf() }.add(runKey)
        GroupAccumulator(runKey, msgIndex, partIndex)
    }
    processImages.forEachIndexed { idx, img ->
        val caption = img.metadata?.jsonString("caption")
            ?: img.metadata?.jsonString("title")
            ?: toolCaption
        val relayId = img.metadata?.jsonString("relay_id") ?: img.metadata?.jsonString("relayId")
        acc.addIfNew(
            ProcessScreenshotItem(
                id = "${message.id}:$partIndex:send:$idx",
                url = img.url,
                caption = caption,
                runKey = runKey,
                relayId = relayId,
            ),
        )
    }

    val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
    msgAcc.absorbedParts.add(partIndex)
    msgAcc.touchedRunKeys.add(runKey)

    val hasNonScreenshotMedia = remainingImages.isNotEmpty() || tool.output.any {
        it is UIMessagePart.Video || it is UIMessagePart.Audio || it is UIMessagePart.Document || it is UIMessagePart.CrossDeviceCard
    }
    if (hasNonScreenshotMedia) {
        val absorbedUrls = processImages.mapTo(HashSet()) { it.url }
        val filteredOutput = tool.output.filterNot { it is UIMessagePart.Image && it.url in absorbedUrls }
        msgAcc.partialTools[partIndex] = tool.copy(output = filteredOutput)
    }
}

private fun collectDeviceCallProcessScreenshots(
    msgIndex: Int,
    partIndex: Int,
    message: UIMessage,
    tool: UIMessagePart.Tool,
    groupsByRunKey: LinkedHashMap<String, GroupAccumulator>,
    perMessage: HashMap<Int, MessagePartAccumulation>,
    relayIdToRunKey: MutableMap<String, String>,
): String? {
    val inputObj = tool.inputJsonObjectOrNull()
    val outputObj = tool.outputJsonObjectOrNull()
    val remoteTool = inputObj?.jsonString("tool")?.lowercase().orEmpty()
    val argumentsObj = inputObj?.get("arguments") as? JsonObject
    val resultObj = outputObj?.get("result") as? JsonObject
    val screenshotObj = resultObj?.get("screenshot") as? JsonObject

    val images = tool.output.filterIsInstance<UIMessagePart.Image>().filter { it.url.isNotBlank() }
    val screenshotImages = images.filter { img ->
        img.isProcessScreenshotMetadata() ||
            remoteTool in REMOTE_SCREEN_TOOL_NAMES ||
            isScreenCaptureFilenameOrPath(img.metadata?.jsonString("name")) ||
            isScreenCaptureFilenameOrPath(img.url)
    }

    val remoteRunId = screenshotImages.firstNotNullOfOrNull { img ->
        img.metadata?.jsonString("run_id") ?: img.metadata?.jsonString("runId")
    } ?: screenshotObj?.jsonString("runId")
        ?: screenshotObj?.jsonString("run_id")
        ?: resultObj?.jsonString("runId")
        ?: resultObj?.jsonString("run_id")
        ?: argumentsObj?.jsonString("runId")
        ?: argumentsObj?.jsonString("run_id")
    val orchestrationId = inputObj?.jsonString("orchestrationId")
    val relayIdFromResult = screenshotObj?.jsonString("relayId") ?: resultObj?.jsonString("relayId")

    val resolvedRunKey = when {
        !remoteRunId.isNullOrBlank() -> "run:$remoteRunId"
        !orchestrationId.isNullOrBlank() -> "orch:$orchestrationId"
        !message.virtualScreenRunId.isNullOrBlank() -> "run:${message.virtualScreenRunId}"
        else -> "tool:${tool.toolCallId.ifBlank { "${message.id}:$partIndex" }}"
    }
    if (!relayIdFromResult.isNullOrBlank() && (remoteTool in REMOTE_SCREEN_TOOL_NAMES || screenshotImages.isNotEmpty())) {
        relayIdToRunKey.putIfAbsent(relayIdFromResult, resolvedRunKey)
    }

    if (screenshotImages.isEmpty()) return remoteRunId

    val fallbackCaption = inputObj?.jsonString("stepTitle")
        ?: screenshotObj?.jsonString("summary")
        ?: resultObj?.jsonString("summary")
    val acc = groupsByRunKey.getOrPut(resolvedRunKey) {
        val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
        msgAcc.anchorRunKeysByPart.getOrPut(partIndex) { mutableListOf() }.add(resolvedRunKey)
        GroupAccumulator(resolvedRunKey, msgIndex, partIndex)
    }
    screenshotImages.forEachIndexed { idx, img ->
        val relayId = img.relayId() ?: relayIdFromResult
        if (!relayId.isNullOrBlank()) {
            relayIdToRunKey.putIfAbsent(relayId, resolvedRunKey)
        }
        val caption = img.metadata?.jsonString("caption")
            ?: img.metadata?.jsonString("title")
            ?: fallbackCaption
        acc.addIfNew(
            ProcessScreenshotItem(
                id = "${message.id}:$partIndex:device:$idx",
                url = img.url,
                caption = caption,
                runKey = resolvedRunKey,
                relayId = relayId,
            ),
        )
    }
    val msgAcc = perMessage.getOrPut(msgIndex) { MessagePartAccumulation() }
    msgAcc.absorbedParts.add(partIndex)
    msgAcc.touchedRunKeys.add(resolvedRunKey)
    if (screenshotImages.size < images.size || tool.output.any { it is UIMessagePart.CrossDeviceCard }) {
        msgAcc.partialTools[partIndex] = tool.copy(output = tool.output - screenshotImages.toSet())
    }
    return remoteRunId
}

private fun collectRelayReceiveProcessScreenshots(
    msgIndex: Int,
    partIndex: Int,
    message: UIMessage,
    tool: UIMessagePart.Tool,
    screenRelayIds: Set<String>,
    relayIdToRunKey: Map<String, String>,
    groupsByRunKey: LinkedHashMap<String, GroupAccumulator>,
    perMessage: HashMap<Int, MessagePartAccumulation>,
) {
    val images = tool.output.filterIsInstance<UIMessagePart.Image>().filter { it.url.isNotBlank() }
    val outputObj = tool.outputJsonObjectOrNull()
    val inputObj = tool.inputJsonObjectOrNull()
    val toolRelayId = outputObj?.jsonString("id") ?: inputObj?.jsonString("id")
    val processImages = images.filter { img ->
        val relayId = img.relayId() ?: toolRelayId
        relayId in screenRelayIds ||
            img.isProcessScreenshotMetadata() ||
            img.metadata?.jsonString("name") == RelayContract.TOOL_SCREEN_FILENAME
    }
    val filteredOutput = tool.output.filterNot { part ->
        (part is UIMessagePart.Image && part in processImages) ||
            (part is UIMessagePart.CrossDeviceCard && part.isRelayScreenshotMirror(screenRelayIds))
    }
    if (filteredOutput.size == tool.output.size) return

    val msgAcc = perMessage.getOrPut(msgIndex, ::MessagePartAccumulation)
    msgAcc.absorbedParts.add(partIndex)
    if (filteredOutput.any {
        it is UIMessagePart.Image || it is UIMessagePart.Video || it is UIMessagePart.Audio ||
            it is UIMessagePart.Document || it is UIMessagePart.CrossDeviceCard
    }) {
        msgAcc.partialTools[partIndex] = tool.copy(output = filteredOutput)
    }
    if (processImages.isEmpty()) return

    val firstRelayId = processImages.firstNotNullOfOrNull { it.relayId() } ?: toolRelayId
    val explicitRunId = processImages.firstNotNullOfOrNull { img ->
        img.metadata?.jsonString("run_id") ?: img.metadata?.jsonString("runId")
    } ?: message.virtualScreenRunId?.trim()?.takeIf { it.isNotEmpty() }

    val runKey = firstRelayId?.let { relayIdToRunKey[it] }
        ?: explicitRunId?.let { "run:$it" }
        ?: "tool:${tool.toolCallId.ifBlank { "${message.id}:$partIndex" }}"

    val acc = groupsByRunKey.getOrPut(runKey) {
        msgAcc.anchorRunKeysByPart.getOrPut(partIndex) { mutableListOf() }.add(runKey)
        GroupAccumulator(runKey, msgIndex, partIndex)
    }
    val deviceName = outputObj?.jsonString("source_device_name")
    processImages.forEachIndexed { idx, img ->
        val relayId = img.relayId() ?: toolRelayId
        val caption = img.metadata?.jsonString("caption")
            ?: img.metadata?.jsonString("title")
            ?: deviceName?.let { "$it · 远程过程截图" }
        acc.addIfNew(
            ProcessScreenshotItem(
                id = "${message.id}:$partIndex:relay:$idx",
                url = img.url,
                caption = caption,
                runKey = runKey,
                relayId = relayId,
            ),
        )
    }

    msgAcc.touchedRunKeys.add(runKey)
}

private fun isSendToChatProcessScreenshot(
    image: UIMessagePart.Image,
    inputPath: String?,
    message: UIMessage,
): Boolean {
    val sourceKind = image.metadata?.jsonString("source_kind")?.lowercase()
    if (sourceKind != null) {
        if (sourceKind in PROCESS_SCREENSHOT_SOURCE_KINDS) return true
        if (sourceKind in NON_SCREENSHOT_EXPLICIT_SOURCE_KINDS) return false
    }
    if (!message.virtualScreenRunId.isNullOrBlank()) return true
    if (isScreenCaptureFilenameOrPath(inputPath)) return true
    if (isScreenCaptureFilenameOrPath(image.metadata?.jsonString("name"))) return true
    if (isScreenCaptureFilenameOrPath(image.url)) return true
    return false
}

private fun isTopLevelProcessScreenshot(
    image: UIMessagePart.Image,
    message: UIMessage,
): Boolean {
    val sourceKind = image.metadata?.jsonString("source_kind")?.lowercase()
    if (sourceKind != null) {
        if (sourceKind in PROCESS_SCREENSHOT_SOURCE_KINDS) return true
        if (sourceKind in NON_SCREENSHOT_EXPLICIT_SOURCE_KINDS) return false
    }
    if (!message.virtualScreenRunId.isNullOrBlank()) return true
    val isCloudAttachment = image.metadata?.jsonString("source") == "cloud_dialogue_attachment" ||
        !message.dialogueHostSource.isNullOrBlank()
    if (isCloudAttachment) {
        return isScreenCaptureFilenameOrPath(image.metadata?.jsonString("name")) ||
            isScreenCaptureFilenameOrPath(image.url)
    }
    return false
}

private fun messageHasOtherVisibleContent(
    node: MessageNode,
    message: UIMessage,
    absorbedParts: Set<Int>,
    partialTools: Map<Int, UIMessagePart.Tool>,
): Boolean {
    if (node.messages.size > 1) return true
    if (message.replyTo != null || message.reactions.isNotEmpty()) return true
    if (partialTools.isNotEmpty()) return true
    return message.parts.withIndex().any { (idx, part) ->
        if (idx in absorbedParts) {
            // If an absorbed device_call also carried a CrossDeviceCard, keep the message so the card renders.
            return@any part is UIMessagePart.Tool && part.toolName == "device_call" &&
                part.output.any { it is UIMessagePart.CrossDeviceCard }
        }
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.MiniApp -> part.appId.isNotBlank()
            is UIMessagePart.CrossDeviceCard -> part.cardId.isNotBlank() || part.title.isNotBlank()
            is UIMessagePart.Reasoning -> false
            is UIMessagePart.Tool -> {
                // Keep message if there's an interactive/media/subagent/council tool or non-suppressed tool.
                if (part.isPending ||
                    part.toolName == ToolNames.ASK_USER ||
                    part.toolName == "generate_image" ||
                    part.toolName.startsWith("subagent_") ||
                    part.toolName.startsWith("model_council_")
                ) {
                    true
                } else if (part.output.any { it is UIMessagePart.CrossDeviceCard || it is UIMessagePart.Video }) {
                    true
                } else if (part.toolName == "send_to_chat" || part.toolName == "relay_receive_item") {
                    part.isExecuted && part.output.any {
                        it is UIMessagePart.Image || it is UIMessagePart.Video ||
                            it is UIMessagePart.Audio || it is UIMessagePart.Document
                    }
                } else {
                    false
                }
            }
        }
    }
}

private fun extractInputPaths(inputObj: JsonObject?): List<String> {
    if (inputObj == null) return emptyList()
    val paths = mutableListOf<String>()
    inputObj.jsonString("path")?.let(paths::add)
    (inputObj["paths"] as? JsonArray)?.forEach { elem ->
        (elem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(paths::add)
    }
    return paths
}

private fun UIMessagePart.Tool.inputJsonObjectOrNull(): JsonObject? =
    runCatching { MessageRenderCache.toolInputJson(input) as? JsonObject }.getOrNull()

private fun UIMessagePart.Tool.outputJsonElementOrNull(): JsonElement? =
    if (!isExecuted) null else runCatching { MessageRenderCache.toolOutputJson(output) }.getOrNull()

private fun UIMessagePart.Tool.outputJsonObjectOrNull(): JsonObject? =
    outputJsonElementOrNull() as? JsonObject

private fun JsonObject.jsonString(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
