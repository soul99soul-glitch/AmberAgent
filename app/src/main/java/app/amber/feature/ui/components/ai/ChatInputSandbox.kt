package app.amber.feature.ui.components.ai

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.feature.runtime.SandboxActivityUiState

// Chat composer activity hosts; state remains in the existing runtime / WebView stores.

internal val SandboxPeekBarBottomSpacing = 10.dp
internal val DockedVirtualDisplayThumbnailWidth = 63.dp
internal const val DOCKED_VIRTUAL_DISPLAY_ASPECT_RATIO = 9f / 16f

@Composable
internal fun SandboxPeekBar(
    activity: SandboxActivityUiState,
    onOpen: () -> Unit,
    onCancel: (() -> Unit)?,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    modifier: Modifier = Modifier,
    virtualDisplayWindowMode: VirtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
    onOpenVirtualDisplayLive: ((runId: String) -> Unit)? = null,
) {
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val dockedRunIds by VirtualDisplayRunRegistry.dockedRunIds.collectAsStateWithLifecycle()
    val activeRun = activity.virtualScreenRunId?.let(activeRuns::get) ?: activeRuns.values.lastOrNull()
    val tapAction = resolveVirtualDisplayPreviewTapAction(
        activeRun = activeRun,
        windowMode = virtualDisplayWindowMode,
        dockedRunIds = dockedRunIds,
    )
    val handleOpenVirtualDisplay: () -> Unit = {
        when (tapAction) {
            VirtualDisplayPreviewTapAction.OPEN_LIVE -> {
                activeRun?.runId?.let { runId ->
                    onOpenVirtualDisplayLive?.invoke(runId)
                }
            }
            VirtualDisplayPreviewTapAction.UNDOCK_TO_FLOATING -> {
                activeRun?.runId?.let(VirtualDisplayRunRegistry::undockToFloating)
            }
            VirtualDisplayPreviewTapAction.NONE -> Unit
        }
    }

    // Parent ChatInput already applies horizontal = 16.dp to match the composer pill's left edge
    // and the send button's right edge. Keep horizontal padding at 0.dp for exact edge alignment,
    // and leave 10.dp (+ 2.dp parent spacedBy = 12.dp) breathing room above the composer.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 0.dp, end = 0.dp, top = 4.dp, bottom = SandboxPeekBarBottomSpacing),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val previewAspectRatio = activeRun?.displayAspectRatio(DOCKED_VIRTUAL_DISPLAY_ASPECT_RATIO)
                ?: DOCKED_VIRTUAL_DISPLAY_ASPECT_RATIO
            AgentOperationPreviewPeek(
                activity = activity,
                onOpen = handleOpenVirtualDisplay,
                virtualDisplayWindowMode = virtualDisplayWindowMode,
                onOpenVirtualDisplayLive = onOpenVirtualDisplayLive,
                modifier = Modifier
                    .width(DockedVirtualDisplayThumbnailWidth)
                    .aspectRatio(previewAspectRatio),
            )
            SandboxStepPeek(
                activity = activity,
                onOpen = handleOpenVirtualDisplay,
                onCancel = onCancel,
                onPrevious = onPrevious,
                onNext = onNext,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun SandboxActivitySheet(
    activity: SandboxActivityUiState,
    onDismiss: () -> Unit,
    onCancel: (() -> Unit)?,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        BackHandler { onDismiss() }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.86f)
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val previewUrl = activity.operationPreviewUrl()
            SandboxSheetHeader(
                activity = activity,
                isWebPreview = previewUrl != null,
                onCancel = onCancel,
                onPrevious = onPrevious,
                onNext = onNext,
            )

            if (previewUrl != null) {
                SandboxWebActivityContent(
                    activity = activity,
                    url = previewUrl,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            } else {
                SandboxToolActivityContent(
                    activity = activity,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }
        }
    }
}
