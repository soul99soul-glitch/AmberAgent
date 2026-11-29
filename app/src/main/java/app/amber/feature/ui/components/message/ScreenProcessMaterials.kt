package app.amber.feature.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.core.automation.ProcessFrame
import app.amber.core.automation.ScreenProcessCaptures
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.feature.ui.context.LocalToaster
import coil3.compose.AsyncImage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
internal fun ScreenProcessMaterials(runId: String?, source: File?, emptyContent: @Composable () -> Unit = {}) {
    val captures = koinInject<ScreenProcessCaptures>()
    val revision by captures.revision.collectAsStateWithLifecycle()
    val result by produceState<List<ProcessFrame>?>(null, runId, source, revision) {
        value = withContext(Dispatchers.IO) { captures.frames(runId, source) }
    }
    val frames = result ?: return
    if (frames.isEmpty()) {
        emptyContent()
        return
    }
    var expanded by remember(runId, source) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(R.string.screen_process_materials, frames.size))
    }
    if (!expanded) return
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var preview by remember { mutableStateOf<File?>(null) }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(frames, key = { _, frame -> frame.source.path }) { index, frame ->
            Column {
                AsyncImage(
                    model = frame.image,
                    contentDescription = stringResource(R.string.screen_process_frame, index + 1),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(108.dp).clip(RoundedCornerShape(10.dp)).clickable { preview = frame.image },
                )
                TextButton(enabled = !frame.saved, onClick = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { captures.save(frame.source) }
                        } catch (_: IOException) {
                            toaster.show(context.getString(R.string.screen_process_save_failed))
                        }
                    }
                }) {
                    Text(stringResource(if (frame.saved) R.string.screen_process_saved else R.string.screen_process_save))
                }
            }
        }
    }
    preview?.let { file ->
        ImagePreviewDialog(images = listOf(file.toPath().toUri().toString())) { preview = null }
    }
}
