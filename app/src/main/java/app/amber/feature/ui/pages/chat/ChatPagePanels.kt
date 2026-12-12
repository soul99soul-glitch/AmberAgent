package app.amber.feature.ui.pages.chat

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.amber.core.automation.ScreenProcessCaptures
import app.amber.core.automation.localImageFile
import app.amber.feature.ui.context.LocalToaster
import java.io.File
import java.io.IOException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import app.amber.core.settings.Settings
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.recap.RecapState
import app.amber.core.model.Conversation
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import app.amber.core.recap.freshnessForWindow
import app.amber.core.recap.isJumpableInWindow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Clock
import app.amber.agent.R
import app.amber.feature.ui.components.ui.WorkspaceIconButton
import app.amber.feature.ui.components.ui.WorkspaceTone
import app.amber.feature.ui.components.ui.workspaceColors
import kotlin.uuid.Uuid

/** Collects the live conversation only while the recap panel is shown. */
@Composable
internal fun ChatRecapPanelHost(
    conversationFlow: StateFlow<Conversation>,
    recapStateFlow: StateFlow<RecapState>,
    timelineLoadState: StateFlow<ConversationTimelineLoadState>,
    onRefresh: () -> Unit,
    visible: Boolean,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onJump: (TimelineJumpTarget) -> Unit,
    onUseNextStep: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val newSessionLabel = stringResource(R.string.chat_page_new_session)
    ChatTopPanel(
        visible = visible,
        onDismiss = onDismiss,
        transformOriginX = 0.5f,
        modifier = modifier,
    ) {
        val conversation by conversationFlow.collectAsStateWithLifecycle()
        val recapState by recapStateFlow.collectAsStateWithLifecycle()
        val freshness = recapState.recap?.freshnessForWindow(conversation)
        ChatRecapPanelContent(
            title = conversation.title.ifBlank { newSessionLabel },
            state = recapState,
            freshness = freshness,
            isJumpable = { node -> node.isJumpableInWindow(conversation, timelineLoadState.value.isFullyLoaded) },
            onRename = onRename,
            onRefresh = onRefresh,
            onJump = { node ->
                node.nodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?.let { onJump(TimelineJumpTarget(it, node.messageId)) }
            },
            onUseNextStep = onUseNextStep,
        )
    }
}

private data class ShelfContents(
    val items: List<ShelfItem>,
    val legacy: Map<File, String>,
    val runs: List<ScreenCaptureRun>,
)

@Composable
internal fun ChatShelfPanelHost(
    conversationFlow: StateFlow<Conversation>,
    settingsFlow: StateFlow<Settings>,
    loadFullConversation: suspend () -> Conversation,
    visible: Boolean,
    onDismiss: () -> Unit,
    onOpen: (ShelfItem) -> Unit,
    onOpenRun: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    ChatTopPanel(
        visible = visible,
        onDismiss = onDismiss,
        transformOriginX = 1f,
        modifier = modifier,
    ) {
        val refreshKeyFlow = remember(conversationFlow) {
            conversationFlow
                .map { conversation ->
                    conversation.messageNodes.size to conversation.messageNodes.lastOrNull()
                        ?.let { it.messages.getOrNull(it.selectIndex) }
                }
                .distinctUntilChanged { old, new -> old.first == new.first && old.second === new.second }
        }
        val refreshKey by refreshKeyFlow.collectAsStateWithLifecycle(initialValue = null)
        val settings by settingsFlow.collectAsStateWithLifecycle()
        val generativeUiSetting = settings.agentRuntime.generativeUi
        val captures = koinInject<ScreenProcessCaptures>()
        val revision by captures.revision.collectAsStateWithLifecycle()
        val contents by produceState<ShelfContents?>(null, refreshKey, generativeUiSetting, revision) {
            // Streaming replaces the newest message every flush; let bursts settle first.
            if (value != null) delay(400)
            value = runCatching {
                val full = loadFullConversation()
                withContext(Dispatchers.IO) {
                    val items = full.collectShelfItems(generativeUiSetting, captures.savedImages())
                    val regularFiles = items.mapNotNull { it.target.localImageFile() }.toSet()
                    val runs = full.screenCaptureRuns()
                    val legacy = buildMap {
                        for (run in runs) for (file in run.files) {
                            if (file !in regularFiles && captures.needsMigration(run.id, file)) put(file, run.id)
                        }
                    }
                    ShelfContents(items, legacy, runs.filter { captures.frames(it.id, null).isNotEmpty() })
                }
            }.getOrElse { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                value
            }
        }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val toaster = LocalToaster.current
        val legacy = contents?.legacy.orEmpty()
        ChatShelfPanelContent(items = contents?.items, onOpen = onOpen, onClose = onDismiss) {
            val runs = contents?.runs.orEmpty()
            var showRuns by remember(conversationFlow) { mutableStateOf(false) }
            if (runs.isNotEmpty()) {
                TextButton(onClick = {
                    if (runs.size == 1) onOpenRun(runs.single().id) else showRuns = !showRuns
                }) { Text(stringResource(R.string.screen_process_view_runs)) }
                if (showRuns && runs.size > 1) {
                    runs.forEach { run ->
                        TextButton(onClick = { onOpenRun(run.id) }) { Text(run.label) }
                    }
                }
            }
            if (legacy.isNotEmpty()) {
                TextButton(onClick = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { captures.migrate(legacy) }
                        } catch (_: IOException) {
                            toaster.show(context.getString(R.string.screen_process_migrate_failed))
                        }
                    }
                }) {
                    Text(stringResource(R.string.screen_process_migrate, legacy.size))
                }
            }
        }
    }
}

/** Embedded recap body for the wide-screen companion stage (reuses [ChatRecapPanelContent]). */
@Composable
internal fun ChatStageRecapBody(
    conversationFlow: StateFlow<Conversation>,
    recapStateFlow: StateFlow<RecapState>,
    timelineLoadState: StateFlow<ConversationTimelineLoadState>,
    onRefresh: () -> Unit,
    onRename: () -> Unit,
    onJump: (TimelineJumpTarget) -> Unit,
    onUseNextStep: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val newSessionLabel = stringResource(R.string.chat_page_new_session)
    val conversation by conversationFlow.collectAsStateWithLifecycle()
    val recapState by recapStateFlow.collectAsStateWithLifecycle()
    val freshness = recapState.recap?.freshnessForWindow(conversation)
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        ChatRecapPanelContent(
            title = conversation.title.ifBlank { newSessionLabel },
            state = recapState,
            freshness = freshness,
            isJumpable = { node -> node.isJumpableInWindow(conversation, timelineLoadState.value.isFullyLoaded) },
            onRename = onRename,
            onRefresh = onRefresh,
            onJump = { node ->
                node.nodeId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?.let { onJump(TimelineJumpTarget(it, node.messageId)) }
            },
            onUseNextStep = onUseNextStep,
        )
    }
}

/** Embedded artifact shelf list body for the wide-screen companion stage (reuses [ChatShelfPanelContent]). */
@Composable
internal fun ChatStageShelfBody(
    conversationFlow: StateFlow<Conversation>,
    settingsFlow: StateFlow<Settings>,
    loadFullConversation: suspend () -> Conversation,
    onOpen: (ShelfItem) -> Unit,
    onOpenRun: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val refreshKeyFlow = remember(conversationFlow) {
        conversationFlow
            .map { conversation ->
                conversation.messageNodes.size to conversation.messageNodes.lastOrNull()
                    ?.let { it.messages.getOrNull(it.selectIndex) }
            }
            .distinctUntilChanged { old, new -> old.first == new.first && old.second === new.second }
    }
    val refreshKey by refreshKeyFlow.collectAsStateWithLifecycle(initialValue = null)
    val settings by settingsFlow.collectAsStateWithLifecycle()
    val generativeUiSetting = settings.agentRuntime.generativeUi
    val captures = koinInject<ScreenProcessCaptures>()
    val revision by captures.revision.collectAsStateWithLifecycle()
    val contents by produceState<ShelfContents?>(null, refreshKey, generativeUiSetting, revision) {
        if (value != null) delay(400)
        value = runCatching {
            val full = loadFullConversation()
            withContext(Dispatchers.IO) {
                val items = full.collectShelfItems(generativeUiSetting, captures.savedImages())
                val regularFiles = items.mapNotNull { it.target.localImageFile() }.toSet()
                val runs = full.screenCaptureRuns()
                val legacy = buildMap {
                    for (run in runs) for (file in run.files) {
                        if (file !in regularFiles && captures.needsMigration(run.id, file)) put(file, run.id)
                    }
                }
                ShelfContents(items, legacy, runs.filter { captures.frames(it.id, null).isNotEmpty() })
            }
        }.getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            value
        }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val legacy = contents?.legacy.orEmpty()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        ChatShelfPanelContent(items = contents?.items, onOpen = onOpen, onClose = null) {
            val runs = contents?.runs.orEmpty()
            var showRuns by remember(conversationFlow) { mutableStateOf(false) }
            if (runs.isNotEmpty()) {
                TextButton(onClick = {
                    if (runs.size == 1) onOpenRun(runs.single().id) else showRuns = !showRuns
                }) { Text(stringResource(R.string.screen_process_view_runs)) }
                if (showRuns && runs.size > 1) {
                    runs.forEach { run ->
                        TextButton(onClick = { onOpenRun(run.id) }) { Text(run.label) }
                    }
                }
            }
            if (legacy.isNotEmpty()) {
                TextButton(onClick = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { captures.migrate(legacy) }
                        } catch (_: IOException) {
                            toaster.show(context.getString(R.string.screen_process_migrate_failed))
                        }
                    }
                }) {
                    Text(stringResource(R.string.screen_process_migrate, legacy.size))
                }
            }
        }
    }
}

@Composable
internal fun UserMessageEditConfirmBar(
    generating: Boolean,
    cancelEnabled: Boolean,
    onSaveOnly: () -> Unit,
    onSaveAndRegenerate: () -> Unit,
    onCancelEdit: () -> Unit,
) {
    val workspace = workspaceColors()
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(if (generating) R.string.chat_page_edit_generating else R.string.edit),
            style = if (generating) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            color = workspace.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f, fill = true)
                .align(Alignment.CenterVertically),
        )
        TextButton(
            onClick = onCancelEdit,
            enabled = cancelEnabled,
            modifier = Modifier.align(Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.chat_page_cancel), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(
            onClick = onSaveOnly,
            enabled = !generating,
            modifier = Modifier.align(Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.chat_page_save_only), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Button(
            onClick = onSaveAndRegenerate,
            enabled = !generating,
            modifier = Modifier.align(Alignment.CenterVertically),
        ) {
            Text(stringResource(R.string.chat_page_save_and_regenerate), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * P1-02 OutcomeUnknown prompt card — reuses the approval-card visual
 * language (warning pill + icon buttons). A non-idempotent tool effect whose
 * outcome was lost after an interruption needs an explicit user decision:
 * "确认重试" re-executes the tool; "放弃" writes a structured rejection and
 * continues the run.
 */
@Composable
internal fun OutcomeUnknownCard(
    prompt: app.amber.feature.runtime.OutcomeUnknownPrompt,
    onRetry: () -> Unit,
    onAbandon: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val workspace = workspaceColors()
    Surface(
        modifier = modifier.clip(RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = workspace.row,
        contentColor = workspace.ink,
        border = androidx.compose.foundation.BorderStroke(1.dp, workspace.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Lucide.Clock,
                contentDescription = null,
                tint = workspace.amber,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chat_page_tool_result_unknown),
                    style = MaterialTheme.typography.labelMedium,
                    color = workspace.ink,
                )
                Text(
                    text = stringResource(
                        R.string.chat_page_tool_result_unknown_detail,
                        prompt.toolName,
                        prompt.effectId.take(8),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = workspace.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            WorkspaceIconButton(
                onClick = onAbandon,
                modifier = Modifier.size(48.dp),
                size = 28.dp,
                iconSize = 14.dp,
                tone = WorkspaceTone.Danger,
                icon = Lucide.X,
                contentDescription = stringResource(R.string.chat_page_abandon),
            )
            WorkspaceIconButton(
                onClick = onRetry,
                modifier = Modifier.size(48.dp),
                size = 28.dp,
                iconSize = 14.dp,
                tone = WorkspaceTone.Success,
                icon = Lucide.RefreshCw,
                contentDescription = stringResource(R.string.chat_page_confirm_retry),
            )
        }
    }
}
