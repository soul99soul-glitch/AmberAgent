package app.amber.feature.ui.components.richtext

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.core.utils.openUrl
import app.amber.feature.ui.components.message.LocalSearchImageUrls
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.feature.ui.pages.chat.LocalChatTheme

@Composable
internal fun MarkdownImageGallery(gallery: MarkdownGallery, modifier: Modifier = Modifier) {
    val searchImages = LocalSearchImageUrls.current
    val images = remember(gallery, searchImages) { gallery.images.filterNot { searchImages?.contains(it.url) == true } }
    if (images.isEmpty()) return
    // LazyRow measures visible tiles. Reserve the same caption line across the row as it scrolls.
    val showCaptions = images.any { it.label.isNotBlank() || it.sourceUrl != null }
    var selected by remember(images) { mutableIntStateOf(-1) }
    val context = LocalContext.current
    val theme = LocalChatTheme.current
    LazyRow(
        modifier = modifier.widthIn(max = 640.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(images) { index, image ->
            Column(Modifier.width(220.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ZoomableAsyncImage(
                    model = image.url,
                    contentDescription = image.label.ifBlank { stringResource(R.string.chat_shelf_kind_image) },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(RoundedCornerShape(12.dp)),
                    onClick = { selected = index },
                )
                if (showCaptions) {
                    Text(
                        text = if (image.label.isBlank() && image.sourceUrl != null) {
                            stringResource(R.string.chat_media_view_source)
                        } else image.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (image.sourceUrl == null) theme.inkSoft else theme.accent,
                        minLines = 1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (image.sourceUrl == null) Modifier else Modifier.clickable { context.openUrl(image.sourceUrl) },
                    )
                }
            }
        }
    }
    if (selected in images.indices) {
        ImagePreviewDialog(images = images.map { it.url }, initialPage = selected) { selected = -1 }
    }
}
