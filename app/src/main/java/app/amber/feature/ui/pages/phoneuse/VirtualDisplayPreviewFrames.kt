package app.amber.feature.ui.pages.phoneuse

import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.amber.core.automation.display.VirtualDisplayFrameSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal suspend fun VirtualDisplayFrameSource.collectPreviewBitmaps(
    intervalMs: Long,
    onBitmap: (ImageBitmap?) -> Unit,
) {
    val observer = registerPreviewObserver()
    try {
        var lastSequence = -1L
        var lastRenderMs = 0L
        latestStats.collect { stats ->
            if (stats == null || stats.unobservable) {
                onBitmap(null)
                return@collect
            }
            if (stats.sequence == lastSequence) return@collect
            val remainingMs = intervalMs - (SystemClock.uptimeMillis() - lastRenderMs)
            if (lastRenderMs > 0 && remainingMs > 0) delay(remainingMs)

            // A StateFlow collector conflates while suspended. Re-read the latest frame after waiting.
            val latest = latestStats.value
            if (latest == null || latest.unobservable) {
                onBitmap(null)
            } else if (latest.sequence != lastSequence) {
                onBitmap(withContext(Dispatchers.Default) { copyLatestBitmap()?.asImageBitmap() })
                lastSequence = latest.sequence
                lastRenderMs = SystemClock.uptimeMillis()
            }
        }
    } finally {
        observer.close()
        onBitmap(null)
    }
}
