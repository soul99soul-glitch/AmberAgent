package app.amber.feature.ui.pages.personalagent

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.ui.theme.LocalAmberTokens
import coil3.compose.SubcomposeAsyncImage
import java.io.File

@Composable
internal fun SpecialistBotAvatar(
    avatarPath: String?,
    emoji: String?,
    size: Dp,
    fontSize: TextUnit = (size.value * 0.5f).sp,
    draft: ByteArray? = null,
) {
    val model = draft ?: avatarPath?.let(::File)
    val fallback: @Composable () -> Unit = {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Text(
                text = emoji?.takeIf { it.isNotBlank() } ?: SpecialistBotStore.DEFAULT_AVATAR_EMOJI,
                fontSize = fontSize,
                lineHeight = (fontSize.value * 1.15f).sp,
                maxLines = 1,
            )
        }
    }
    if (model == null) {
        fallback()
    } else {
        SubcomposeAsyncImage(
            model = model,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape).border(0.75.dp, LocalAmberTokens.current.line, CircleShape),
            loading = { fallback() },
            error = { fallback() },
        )
    }
}
