package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.ai.provider.Model
import app.amber.feature.ui.components.ds.pressable
import app.amber.feature.ui.pages.setting.components.ProviderIconButton
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.Lucide

@Composable
internal fun rememberProviderGroups(models: List<Model>): List<ProviderModelGroup> {
    val labels = mapOf(
        "group" to stringResource(R.string.provider_model_routes),
        "auto" to stringResource(R.string.provider_model_auto),
        "" to stringResource(R.string.provider_model_other),
    )
    return remember(models, labels) { groupProviderModels(models, labels) }
}

@Composable
internal fun ProviderModelGroupHeader(
    group: ProviderModelGroup,
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    actions: @Composable () -> Unit,
) {
    val t = LocalAmberTokens.current
    val type = LocalAmberType.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).pressable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (expanded) Lucide.ChevronDown else Lucide.ChevronRight,
                contentDescription = null,
                tint = t.ink3,
                modifier = Modifier.size(16.dp),
            )
            Text(
                group.title,
                modifier = Modifier.padding(horizontal = 8.dp).weight(1f, fill = false),
                style = type.body.copy(fontWeight = FontWeight.SemiBold),
                color = t.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("$count/${group.models.size}", style = type.meta, color = t.ink3, maxLines = 1)
        }
        actions()
    }
}

@Composable
internal fun ModelVisibilityButton(hidden: Boolean, onClick: () -> Unit) {
    ProviderIconButton(
        imageVector = if (hidden) Lucide.EyeOff else Lucide.Eye,
        contentDescription = stringResource(if (hidden) R.string.provider_model_show else R.string.provider_model_hide),
        onClick = onClick,
        tint = LocalAmberTokens.current.ink3,
        size = 40.dp,
        iconSize = 18.dp,
    )
}
