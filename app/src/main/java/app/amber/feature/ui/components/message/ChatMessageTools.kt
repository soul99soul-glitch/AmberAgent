package app.amber.feature.ui.components.message

import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import app.amber.feature.runtime.requiresIndividualScreenApproval
import app.amber.feature.runtime.AccessibilityApprovalSummaryFormatter
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Music
import com.composables.icons.lucide.Share2
import app.amber.core.automation.localImageFile
import app.amber.core.automation.processCaptureFile
import app.amber.agent.R
import app.amber.feature.ui.components.media.ChatAudioPlaybackDialog
import app.amber.feature.ui.components.media.ChatVideoCard
import app.amber.feature.ui.components.richtext.ZoomableAsyncImage
import app.amber.feature.ui.components.ui.ChainOfThoughtScope
import app.amber.feature.ui.components.ui.FaviconRow
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.modifier.shimmer
import app.amber.feature.ui.theme.LocalAmberTokens
import java.io.File

@Composable
fun ChainOfThoughtScope.ChatMessageToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean = false,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenWorkspaceFile: ((String) -> Unit)? = null,
    themeTryOnCardTarget: ThemeTryOnCardTarget? = null,
    recoveredToolLookup: Boolean = false,
) {
    val isAskUser = tool.toolName == ToolNames.ASK_USER

    if (isAskUser) {
        AskUserToolStep(tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }
    var showResult by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }
    val isPending = tool.approvalState is ToolApprovalState.Pending
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    val dedicatedThemeApproval = isPending && onToolApproval != null &&
        tool.matchesThemeTryOnCardTarget(themeTryOnCardTarget)
    val arguments = remember(tool.input) { MessageRenderCache.toolInputJson(tool.input) }
    val memoryAction = arguments.getStringContent("action")
    val content = remember(tool.isExecuted, tool.output) {
        if (tool.isExecuted) {
            MessageRenderCache.toolOutputJson(tool.output)
        } else {
            null
        }
    }
    val images = remember(tool.toolName, tool.output) {
        val capture = processCaptureFile(tool.toolName, tool.output)
        tool.output.filterIsInstance<UIMessagePart.Image>().filterNot { capture != null && it.url.localImageFile() == capture }
    }
    val status = toolStatusFromMessagePart(tool = tool, loading = loading, content = content)
    val title = if (tool.toolName == "send_to_chat") sendToChatTitle(status)
        else toolDisplayTitle(tool.toolName, arguments, memoryAction)
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current

    val workspaceFilePath = remember(tool.toolName, status, content, arguments) {
        if (status != AgentToolStatus.SUCCEEDED) return@remember null
        if (tool.toolName !in setOf("file_write", "file_edit", "file_read")) return@remember null
        val candidate = content.getStringContent("path")
            ?: arguments.getStringContent("path")
        candidate?.takeIf { it.isNotBlank() && !it.startsWith("/") }
    }
    // generate_image renders its result as a dedicated full-width carousel
    // below the capsule, NOT as 64dp thumbnails inside the small extra-content
    // surface. send_to_chat renders directly as a first-class inline media/file
    // block in the timeline; view_image is internal model inspection and should
    // not clutter the timeline with tiny thumbnails.
    val isGenerateImage = tool.toolName == "generate_image"
    val isSendToChat = tool.toolName == "send_to_chat" || tool.toolName == "relay_receive_item"
    val isViewImage = tool.toolName == "view_image"
    val isDeviceCallProcessScreenshot = tool.toolName == "device_call" &&
        images.isNotEmpty() &&
        images.all { it.isProcessScreenshotMetadata() || isScreenCaptureFilenameOrPath(it.url) }
    val hasCrossDeviceCard = remember(tool.output) { tool.output.any { it is UIMessagePart.CrossDeviceCard } }
    val videos = remember(tool.output) { tool.output.filterIsInstance<UIMessagePart.Video>() }
    val audios = remember(tool.output) { tool.output.filterIsInstance<UIMessagePart.Audio>() }
    val documents = remember(tool.output) { tool.output.filterIsInstance<UIMessagePart.Document>() }
    val sendToChatReady = isSendToChat &&
        !hasCrossDeviceCard &&
        tool.isExecuted &&
        !isPending &&
        !isDenied &&
        status !in setOf(AgentToolStatus.FAILED, AgentToolStatus.TIMED_OUT, AgentToolStatus.INTERRUPTED) &&
        (images.isNotEmpty() || videos.isNotEmpty() || audios.isNotEmpty() || documents.isNotEmpty())
    val hasExtraContent = isDenied || (
        images.isNotEmpty() &&
            !isGenerateImage &&
            !isSendToChat &&
            !isViewImage &&
            !isDeviceCallProcessScreenshot &&
            !hasCrossDeviceCard
        )
    val toolKind = getToolKind(tool.toolName)
    val context = LocalContext.current
    val screenReceipt = remember(tool.toolName, tool.isExecuted, arguments, content, context) {
        if (tool.isExecuted && content != null) {
            ScreenToolReceiptParser.parse(
                toolName = tool.toolName,
                arguments = arguments,
                content = content,
                context = context,
            )
        } else {
            null
        }
    }

    if (sendToChatReady) {
        val caption = remember(content, arguments) {
            content.getStringContent("caption") ?: arguments.getStringContent("caption")
        }
        SendToChatInlineBlock(
            images = images,
            videos = videos,
            audios = audios,
            documents = documents,
            caption = caption,
            context = context,
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            // Settled history tool steps never change size; the spring only
            // pays off while input/output are still arriving.
            .then(
                if (loading) {
                    Modifier.animateContentSize(
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    )
                } else {
                    Modifier
                },
            ),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (isPending && !dedicatedThemeApproval) {
            val (sshCanApprove, sshExtraContent) = rememberSshApprovalRouteState(
                tool = tool,
                arguments = arguments,
            )
            val (a11yNotice, a11yExtraContent) = rememberAccessibilityApprovalState(
                tool = tool,
                arguments = arguments,
            )
            val approvalSummary = remember(tool.toolName, arguments) {
                formatApprovalCardSummary(tool.toolName, arguments)
            }
            val approvalNotice = jevApprovalNotice(tool)
                ?: if (approvalSummary == null) {
                    app.amber.feature.tools.describeCrossDeviceOutboundConfirmation(tool.toolName, arguments)
                } else {
                    null
                }
            ChatToolApprovalCard(
                title = title,
                toolName = tool.toolName,
                kindLabel = toolKindLabel(toolKind, tool.toolName),
                icon = getToolIcon(tool.toolName, memoryAction),
                statusLabel = toolStatusLabel(status),
                detailsLabel = stringResource(R.string.setting_cron_tasks_view_details),
                denyLabel = stringResource(R.string.chat_message_tool_deny),
                approveLabel = stringResource(R.string.chat_message_tool_approve),
                onDetails = { showResult = true },
                onDeny = { showDenyDialog = true },
                onApprove = { onToolApproval?.invoke(tool.toolCallId, true, "") },
                actionsEnabled = onToolApproval != null,
                approveEnabled = sshCanApprove,
                summary = approvalSummary,
                notice = approvalNotice,
                riskBanner = a11yNotice,
                highRisk = a11yNotice != null,
                extraContent = sshExtraContent ?: a11yExtraContent,
            )
        } else {
            val capsuleTitle = if (status == AgentToolStatus.RUNNING) {
                app.amber.core.service.describeToolActivityNaturally(tool.toolName, arguments)
            } else {
                title
            }
            AgentToolCallCapsule(
                title = capsuleTitle,
                toolName = tool.toolName,
                icon = getToolIcon(tool.toolName, memoryAction),
                kind = toolKind,
                status = status,
                loading = loading,
                onClick = { showResult = true },
                approvalActions = null,
            )
        }

        val scriptJudgmentNotice = if (!isPending && !isDenied && tool.isExecuted) {
            jevScriptJudgmentNotice(tool)
        } else {
            null
        }
        if (scriptJudgmentNotice != null) {
            Text(
                text = scriptJudgmentNotice,
                style = MaterialTheme.typography.labelSmall,
                color = workspace.muted,
            )
        }

        if (!recoveredToolLookup && shouldShowInlineScreenToolReceipt(tool.toolName, screenReceipt) && !isDenied && !isPending) {
            ScreenToolReceiptInlineSummary(
                receipt = screenReceipt!!,
                onClick = { showResult = true },
            )
        }

        // generate_image tool: pre-allocate the result area while the tool
        // is running so we can show an animated dot-grid placeholder card
        // (same shape as the requested aspect ratio), then crossfade to the
        // real carousel once images arrive. Skip entirely on FAILED / DENIED
        // — the capsule itself surfaces those states.
        if (isGenerateImage &&
            status !in setOf(AgentToolStatus.FAILED, AgentToolStatus.TIMED_OUT, AgentToolStatus.INTERRUPTED) &&
            !isDenied
        ) {
            val aspectRatioFloat = remember(arguments) {
                parseAspectRatioFloat(
                    arguments.jsonObject["aspect_ratio"]?.jsonPrimitive?.contentOrNull
                )
            }
            val requestedCount = remember(arguments) {
                arguments.jsonObject["count"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 4) ?: 1
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 32.dp, top = 4.dp),
            ) {
                AnimatedContent(
                    targetState = images.isNotEmpty(),
                    transitionSpec = {
                        fadeIn(animationSpec = tween(durationMillis = 420)) togetherWith
                            fadeOut(animationSpec = tween(durationMillis = 260))
                    },
                    label = "imageGenSwap",
                ) { hasImages ->
                    if (hasImages) {
                        GeneratedImageCarousel(images = images)
                    } else {
                        // Match the post-load carousel width so the
                        // crossfade doesn't visibly resize:
                        //   - count == 1 → carousel renders single full-width
                        //     card, so placeholder also full-width.
                        //   - count >  1 → carousel uses 0.85f per card in a
                        //     horizontal scroller, so placeholder matches.
                        val widthFraction = if (requestedCount > 1) 0.85f else 1f
                        GeneratedImagePlaceholder(
                            aspectRatio = aspectRatioFloat,
                            modifier = Modifier.fillMaxWidth(widthFraction),
                        )
                    }
                }
            }
        }

        if (workspaceFilePath != null && onOpenWorkspaceFile != null) {
            Surface(
                modifier = Modifier
                    .padding(start = 32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onOpenWorkspaceFile(workspaceFilePath) },
                shape = RoundedCornerShape(8.dp),
                color = workspace.row,
                contentColor = workspace.ink,
                border = BorderStroke(1.dp, workspace.hairline),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Lucide.FileText,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = workspace.muted,
                    )
                    Text(
                        text = workspaceFilePath,
                        style = MaterialTheme.typography.labelSmall,
                        color = workspace.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = stringResource(R.string.chat_message_tool_preview_workspace_file),
                        style = MaterialTheme.typography.labelSmall,
                        color = workspace.faint,
                    )
                }
            }
        }

        if (hasExtraContent) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface,
                contentColor = tokens.ink2,
                border = BorderStroke(1.dp, tokens.line),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (tool.toolName == ToolNames.MEMORY &&
                        memoryAction in listOf(MemoryActions.CREATE, MemoryActions.EDIT)
                    ) {
                        content.getStringContent("content")?.let { memoryContent ->
                            Text(
                                text = memoryContent,
                                style = MaterialTheme.typography.labelSmall,
                                color = workspace.muted,
                                modifier = Modifier.shimmer(isLoading = loading),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (tool.toolName == ToolNames.SEARCH_WEB) {
                        content.getStringContent("answer")?.let { answer ->
                            Text(
                                text = answer,
                                style = MaterialTheme.typography.labelSmall,
                                color = workspace.muted,
                                modifier = Modifier.shimmer(isLoading = loading),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val items = content?.jsonObject?.get("items")?.jsonArray ?: emptyList()
                        if (items.isNotEmpty()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                FaviconRow(
                                    urls = items.mapNotNull { it.getStringContent("url") },
                                    size = 18.dp,
                                )
                                Text(
                                    text = stringResource(R.string.chat_message_tool_search_results_count, items.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = workspace.faint,
                                )
                            }
                        }
                    }
                    if (tool.toolName == ToolNames.SCRAPE_WEB) {
                        val url = arguments.getStringContent("url") ?: ""
                        Text(
                            text = url,
                            style = MaterialTheme.typography.labelSmall,
                            color = workspace.faint,
                        )
                    }
                    if (images.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.wrapContentWidth(),
                        ) {
                            items(images) { image ->
                                ZoomableAsyncImage(
                                    model = image.url,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .height(64.dp)
                                        .wrapContentWidth(),
                                )
                            }
                        }
                    }
                    if (isDenied) {
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        Text(
                            text = if (reason.isNotBlank()) {
                                stringResource(R.string.chat_message_tool_denied_with_reason, reason)
                            } else {
                                stringResource(R.string.chat_message_tool_denied)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = workspace.red,
                        )
                    }
                }
            }
        }
    }

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(tool.toolCallId, false, reason)
            }
        )
    }

    if (showResult) {
        val previewArguments = if (isPending && tool.requiresIndividualScreenApproval()) {
            val summary = AccessibilityApprovalSummaryFormatter.format(
                tool = tool,
                arguments = arguments,
                resolveAppLabel = { pkg ->
                    runCatching {
                        val info = context.packageManager.getApplicationInfo(pkg, 0)
                        context.packageManager.getApplicationLabel(info).toString()
                    }.getOrNull()
                },
            )
            buildJsonObject {
                summary?.let {
                    put("目标应用", it.targetApp)
                    put("动作类型", it.actionType)
                    put("操作摘要", it.operationSummary)
                }
            }
        } else arguments
        ToolCallPreviewSheet(
            toolName = tool.toolName,
            arguments = previewArguments,
            content = content,
            output = tool.output,
            displayTitle = title,
            status = status,
            onDismissRequest = { showResult = false }
        )
    }
}

/** Jev 复核/分诊把权限收紧为人工审批时，审批卡上说明原因。 */
@Composable
private fun jevApprovalNotice(tool: UIMessagePart.Tool): String? {
    // A parked approval may still carry Jev metadata from before review was switched off.
    if (!app.amber.feature.ui.context.LocalSettings.current.agentRuntime.smartRiskReviewEnabled) return null
    val parts = listOfNotNull(jevAutoApprovalNotice(tool), jevApprovalTriageNotice(tool))
    return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

@Composable
private fun jevAutoApprovalNotice(tool: UIMessagePart.Tool): String? {
    val keys = (tool.metadata?.get(app.amber.core.jev.JevAutoApprovalGate.METADATA_KEY) as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val labels = keys.mapNotNull { key ->
        when (app.amber.core.jev.JevAutoApprovalGate.Risk.fromKey(key)) {
            app.amber.core.jev.JevAutoApprovalGate.Risk.DESTRUCTIVE -> stringResource(R.string.chat_tool_jev_risk_destructive)
            app.amber.core.jev.JevAutoApprovalGate.Risk.EXFILTRATION -> stringResource(R.string.chat_tool_jev_risk_exfiltration)
            app.amber.core.jev.JevAutoApprovalGate.Risk.OFF_TASK -> stringResource(R.string.chat_tool_jev_risk_off_task)
            null -> null
        }
    }
    return stringResource(R.string.chat_tool_jev_auto_approval_paused, labels.joinToString(stringResource(R.string.chat_tool_jev_risk_separator)))
}

@Composable
private fun jevApprovalTriageNotice(tool: UIMessagePart.Tool): String? {
    val triage = tool.metadata?.get(app.amber.core.jev.JevApprovalTriage.METADATA_KEY) as? kotlinx.serialization.json.JsonObject
        ?: return null
    val applied = (triage["applied"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    if (applied != "ask") return null
    val facts = (triage["facts"] as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        .orEmpty()
    val humanizedFacts = facts.mapNotNull { fact ->
        when (fact.lowercase()) {
            "high_risk" -> stringResource(R.string.chat_tool_jev_triage_fact_high_risk)
            "suggested:deny" -> stringResource(R.string.chat_tool_jev_triage_fact_suggested_deny)
            "suggested:ask" -> stringResource(R.string.chat_tool_jev_triage_fact_suggested_ask)
            else -> null
        }
    }.distinct()
    if (humanizedFacts.isEmpty()) return null
    val detail = humanizedFacts.joinToString(stringResource(R.string.chat_tool_jev_risk_separator))
    return stringResource(R.string.chat_tool_jev_approval_triage_paused, detail)
}

/** Neutral SCRIPT_JUDGMENT caption. Does not change tool status or retry. */
@Composable
private fun jevScriptJudgmentNotice(tool: UIMessagePart.Tool): String? {
    val notice = app.amber.core.jev.JevScriptJudgment.noticeFor(tool) ?: return null
    val res = when (notice.verdict) {
        "ok" -> R.string.chat_tool_jev_script_judgment_ok
        "failed" -> R.string.chat_tool_jev_script_judgment_failed
        "needs_attention" -> R.string.chat_tool_jev_script_judgment_needs_attention
        else -> return null
    }
    return stringResource(res)
}

private val MultiStepScreenReceiptTools = setOf("screen_run_goal", "screen_run_flow")

/**
 * Suppresses redundant inline "verified" receipt cards for ordinary single-step or read-only
 * screen preparation tools (`screen_status`, `screen_apps`, `screen_add_app`, `screen_read_ui`,
 * etc.) while preserving inline receipts for multi-step execution tools (`screen_run_goal`,
 * `screen_run_flow`) and any failed / held-for-user / attention-requiring outcome.
 */
internal fun shouldShowInlineScreenToolReceipt(
    toolName: String,
    receipt: ScreenToolReceiptModel?,
): Boolean {
    if (receipt == null) return false
    if (receipt.tier != ScreenReceiptTier.VERIFIED_COMPLETED) return true
    return toolName in MultiStepScreenReceiptTools
}

@Composable
private fun SendToChatInlineBlock(
    images: List<UIMessagePart.Image>,
    videos: List<UIMessagePart.Video>,
    audios: List<UIMessagePart.Audio>,
    documents: List<UIMessagePart.Document>,
    caption: String?,
    context: Context,
) {
    val tokens = LocalAmberTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (images.isNotEmpty()) {
            GeneratedImageCarousel(images = images)
        }
        videos.forEach { video ->
            ChatVideoCard(video)
        }
        audios.forEach { audio ->
            var showPlayer by remember(audio.url) { mutableStateOf(false) }
            val displayName = audio.fileName.ifBlank {
                audio.url.substringAfterLast('/').substringBefore('?').ifBlank { "音频文件" }
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { showPlayer = true },
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface,
                contentColor = tokens.ink,
                border = BorderStroke(0.75.dp, tokens.line),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(tokens.raised),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Lucide.Music,
                            contentDescription = null,
                            tint = tokens.ink,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = audio.mime.ifBlank { "audio" },
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.ink3,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = { shareLocalAttachment(context, audio.url, audio.mime.ifBlank { "audio/*" }) },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Lucide.Share2,
                            contentDescription = stringResource(R.string.share),
                            tint = tokens.ink2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            if (showPlayer) {
                ChatAudioPlaybackDialog(audio, displayName) { showPlayer = false }
            }
        }
        documents.forEach { doc ->
            val sizeLabel = remember(doc.metadata, doc.url) {
                val bytes = doc.metadata?.get("size_bytes")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?: runCatching {
                        if (doc.url.startsWith("file://")) File(doc.url.removePrefix("file://")).length() else null
                    }.getOrNull()
                formatAttachmentBytes(bytes)
            }
            val metaLine = listOfNotNull(
                doc.mime.substringAfter('/', "").uppercase().takeIf { it.isNotBlank() && it != "*" },
                sizeLabel,
            ).joinToString(" · ").ifBlank { doc.mime }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { openLocalAttachment(context, doc.url, doc.mime) },
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface,
                contentColor = tokens.ink,
                border = BorderStroke(0.75.dp, tokens.line),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(tokens.raised),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Lucide.FileText,
                            contentDescription = null,
                            tint = tokens.ink,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = doc.fileName.ifBlank { doc.url.substringAfterLast('/') },
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (metaLine.isNotBlank()) {
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(
                        onClick = { shareLocalAttachment(context, doc.url, doc.mime.ifBlank { "*/*" }) },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Lucide.Share2,
                            contentDescription = stringResource(R.string.share),
                            tint = tokens.ink2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        if (!caption.isNullOrBlank()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink2,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

private fun openLocalAttachment(context: Context, url: String, mime: String) {
    runCatching {
        val uri = url.toUri()
        val contentUri = if (uri.scheme == "file") {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", uri.toFile())
        } else {
            uri
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun shareLocalAttachment(context: Context, url: String, mime: String) {
    runCatching {
        val uri = url.toUri()
        val contentUri = if (uri.scheme == "file") {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", uri.toFile())
        } else {
            uri
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(intent, context.getString(R.string.share))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun formatAttachmentBytes(bytes: Long?): String? {
    if (bytes == null || bytes < 0L) return null
    return when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
