package app.amber.feature.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.generative.CronUiContract
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.feature.cron.CRON_CARD_KEY
import app.amber.feature.ui.components.richtext.MarkdownNew
import app.amber.feature.ui.components.ui.SubAgentAvatar
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.LocalAmberTokens
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.Uuid

internal val UIMessage.isLocalCronReport: Boolean
    get() = syncOrigin == null && originRef?.let { it.isLocalLedger() && it.eventId.startsWith("local-proactive:cron:") } == true

internal val UIMessagePart.Text.isCronReport: Boolean get() = metadata?.containsKey(CRON_CARD_KEY) == true

@Composable
internal fun CronReportCard(part: UIMessagePart.Text, local: Boolean) {
    val card = part.metadata?.get(CRON_CARD_KEY) as? JsonObject
    fun field(name: String) = (card?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val title = field("title").orEmpty()
    val helper = field("helper").orEmpty()
    val enabled = LocalSettings.current.agentRuntime.generativeUi.enabled
    val snapshot = remember(part.metadata, enabled) {
        if (enabled) GenUiAndroidRuntime.textSurfaceJson(part)?.let(CronUiContract::decode) else null
    }
    val tokens = LocalAmberTokens.current
    Surface(
        shape = RoundedCornerShape(16.dp), color = tokens.surface2,
        border = BorderStroke(1.dp, tokens.line), modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (helper.isNotEmpty()) SubAgentAvatar(
                        id = "dq:$helper|cron:${field("taskId")}", name = helper, avatarSize = 26.dp, showBadgeBackground = true,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, color = tokens.ink)
                        if (helper.isNotEmpty()) Text(helper, style = MaterialTheme.typography.labelSmall, color = tokens.ink3)
                    }
                    Surface(shape = RoundedCornerShape(12.dp), color = tokens.accent.copy(alpha = 0.1f)) {
                        Text(stringResource(R.string.chat_activity_kind_completed), Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall, color = tokens.accent)
                    }
                }
            }
            if (snapshot != null) {
                GenUiNativeSurface(snapshot, readOnly = true)
            } else {
                val body = part.text.removePrefix("【$title】").removePrefix("**$title**").trimStart()
                MarkdownNew(content = body, paragraphSpacing = 8.dp)
            }
            val source = field("conversationId")
            if (local && source != null && runCatching { Uuid.parse(source) }.isSuccess) {
                val nav = LocalNavController.current
                TextButton(onClick = { nav.navigate(Screen.Chat(source)) }) {
                    Text(stringResource(R.string.cron_view_execution))
                }
            }
        }
    }
}
