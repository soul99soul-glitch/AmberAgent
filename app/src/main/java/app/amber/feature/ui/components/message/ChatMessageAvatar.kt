package app.amber.feature.ui.components.message

import app.amber.feature.ui.pages.personalagent.SpecialistBotAvatar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.dialogueSourceLabel
import app.amber.ai.ui.isEmptyUIMessage
import app.amber.agent.R
import app.amber.core.model.Avatar
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.components.ai.AgentSoulSheet
import app.amber.feature.ui.components.ui.UIAvatar
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.LocalAmberType
import org.koin.compose.koinInject

@Composable
fun ChatMessageUserAvatar(
    message: UIMessage,
    avatar: Avatar,
    nickname: String,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    if (message.role == MessageRole.USER && !message.parts.isEmptyUIMessage() && settings.displaySetting.showUserAvatar) {
        Row(
            modifier = modifier.padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = nickname.ifEmpty { stringResource(R.string.user_default_name) },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                color = LocalContentColor.current.copy(alpha = 0.85f),
            )
            UIAvatar(
                name = nickname,
                modifier = Modifier.size(36.dp),
                value = avatar,
                loading = false,
            )
        }
    }
}

internal fun formatIncomingUserSourceLabel(hostSource: String?): String? {
    val trimmed = hostSource?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    // Only cross-device incoming user messages (e.g. "来自 iPhone 18 Pro") display this badge;
    // ordinary local-sent cloud/mac user messages carry "cloud"/"mac" and must stay clean.
    if (!trimmed.startsWith("来自 ")) return null
    val device = trimmed.removePrefix("来自 ").trim()
    return if (device.isNotEmpty()) "来自 $device" else null
}

internal fun resolveAgentPersonaDisplayName(
    isDefault: Boolean,
    displayName: String,
    hostSource: String? = null,
    botName: String? = null,
    remoteDevice: String? = null,
): String {
    val base = botName?.trim()?.takeIf { it.isNotEmpty() } ?: if (isDefault) {
        "amber"
    } else {
        displayName.trim().ifBlank { "amber" }
    }
    if (!remoteDevice.isNullOrBlank()) return "$base · $remoteDevice"
    val trimmedSource = hostSource?.trim()?.takeIf { it.isNotEmpty() } ?: return base
    return when (trimmedSource.lowercase()) {
        "cloud" -> "$base·云端"
        "mac" -> "$base·Mac"
        else -> "$base·$trimmedSource"
    }
}

@Composable
fun ChatMessageAssistantAvatar(
    message: UIMessage,
    model: Model?,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    val showName = settings.displaySetting.showModelName
    val agentSoulStore: AgentSoulStore = koinInject()
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    var showSoulSheet by remember { mutableStateOf(false) }
    val hostSource = message.dialogueSourceLabel
    val bot = app.amber.feature.ui.pages.chat.LocalPersonalAgentStage.current?.activeSpecialistBot
    if (message.role == MessageRole.ASSISTANT && (message.syncOrigin != null || hostSource != null || (model != null && showName))) {
        val displayLabel = resolveAgentPersonaDisplayName(
            soulState.isDefault, soulState.displayName, hostSource, bot?.name, message.syncOrigin?.originDeviceName,
        )
        Row(
            modifier = if (bot == null) modifier.clickable { showSoulSheet = true } else modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (bot != null) SpecialistBotAvatar(bot.avatarPath, bot.avatarEmoji, 20.dp)
            Text(
                text = displayLabel,
                style = app.amber.feature.ui.pages.chat.resolveAgentPersonaHeaderTextStyle(LocalAmberType.current.meta),
                color = app.amber.feature.ui.pages.chat.LocalChatTheme.current.accent,
                maxLines = 1,
            )
        }
    }
    if (showSoulSheet) {
        AgentSoulSheet(onDismiss = { showSoulSheet = false })
    }
}
