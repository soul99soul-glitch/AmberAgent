package app.amber.feature.ui.components.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.localFileFromUrl
import app.amber.core.utils.openUrl
import app.amber.feature.ui.pages.chat.LocalChatTheme
import coil3.compose.AsyncImage
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.VideoOff

@Composable
internal fun ChatVideoCard(part: UIMessagePart.Video) {
    ChatVideoCard(remember(part.url, part.metadata) { part.toChatVideo() })
}

@Composable
internal fun ChatVideoCard(video: ChatVideo, modifier: Modifier = Modifier) {
    val youtube = remember(video.url, video.title) { youtubeVideo(video.url, video.title) }
    if (youtube != null) {
        YouTubeCard(youtube, modifier)
        return
    }
    val theme = LocalChatTheme.current
    val context = LocalContext.current
    val title = video.title ?: stringResource(R.string.video)
    val localUnavailable = remember(video.url) {
        video.url.startsWith("file:", ignoreCase = true) &&
            localFileFromUrl(video.url)?.let { !it.exists() || !it.isFile } != false
    }
    if (localUnavailable) {
        androidx.compose.material3.Surface(
            modifier = modifier.widthIn(max = 320.dp),
            shape = RoundedCornerShape(12.dp),
            color = theme.surfaceEdge.copy(alpha = 0.6f),
            contentColor = theme.inkSoft,
        ) {
            androidx.compose.foundation.layout.Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Lucide.VideoOff,
                    contentDescription = null,
                    tint = theme.inkSoft,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.chat_media_video_unavailable),
                    color = theme.inkSoft,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }
    var playing by remember(video.url) { mutableStateOf(false) }
    var posterFailed by remember(video.url, video.posterUrl) { mutableStateOf(false) }
    Column(
        modifier = modifier.widthIn(max = 360.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(video.aspectRatio)
                .clip(RoundedCornerShape(12.dp))
                .background(theme.surfaceEdge)
                .clickable(onClickLabel = stringResource(R.string.chat_video_play)) { playing = true },
            contentAlignment = Alignment.Center,
        ) {
            if (video.posterUrl != null && !posterFailed) {
                AsyncImage(
                    model = video.posterUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    onError = { posterFailed = true },
                )
            } else {
                rememberVideoCover(video.url)?.let { cover ->
                    Image(cover, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Icon(
                Lucide.Play,
                contentDescription = title,
                tint = Color.White,
                modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = .55f), CircleShape).padding(12.dp),
            )
            if (video.durationLabel != null) {
                Text(
                    text = video.durationLabel,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                        .background(Color.Black.copy(alpha = .65f), RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }
        Text(
            text = title,
            color = theme.inkSoft,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (video.sourceUrl != null) {
            Text(
                text = stringResource(R.string.chat_media_view_source),
                color = theme.accent,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.clickable { context.openUrl(video.sourceUrl) },
            )
        }
    }
    if (playing) VideoPlaybackDialog(video.url) { playing = false }
}
