package app.amber.feature.ui.pages.personalagent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Inbox
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.LayoutDashboard
import com.composables.icons.lucide.Link2
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.Sparkles
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

private val BotUnreadRed = Color(0xFFE5484D)
private val BotRunningGreen = Color(0xFF22A06B)

/**
 * Large bottom Workspace drawer sheet opened by the top-left `≡` button:
 * - Main persona card (single-line title, tap to return to main chat, quick entry to Persona settings)
 * - Specialist Bots group (optional focused assistants with running dot, unread badge, preview & + New Bot)
 * - Common Features & Settings (history archive now lives under Settings -> Data Settings)
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun PersonalAgentWorkspaceSheet(
    currentConversationId: Uuid,
    mainConversationId: Uuid,
    soulDisplayName: String,
    pairedGatewayName: String?,
    hasMessages: Boolean,
    proactiveBadgeCount: Int,
    specialistBots: List<SpecialistBot>,
    runningConversationIds: Set<Uuid>,
    onDismiss: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAgentSoul: () -> Unit,
    onSelectMainConversation: () -> Unit,
    onSelectSpecialistBot: (SpecialistBot) -> Unit,
    onCreateSpecialistBot: () -> Unit,
    onOpenPhoneAutomation: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenProactiveCenter: () -> Unit,
    onOpenPairedGateway: () -> Unit,
    onToggleShelf: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }

    fun closeThen(action: () -> Unit) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheetState.hide()
                onDismiss()
                action()
            } finally {
                closing = false
            }
        }
    }

    val isMainCurrent = currentConversationId == mainConversationId

    ModalBottomSheet(
        onDismissRequest = { if (!closing) onDismiss() },
        sheetState = sheetState,
        sheetGesturesEnabled = !closing,
        containerColor = tokens.bg,
        contentColor = tokens.ink,
        scrimColor = Color.Black.copy(alpha = if (tokens.isDark) 0.56f else 0.34f),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !closing,
            shouldDismissOnClickOutside = !closing,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .semantics { testTagsAsResourceId = true }
                .navigationBarsPadding(),
        ) {
            // Sheet Top Bar: Search | 工作台 | Settings
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { closeThen(onOpenSearch) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Search,
                        contentDescription = null,
                        tint = tokens.ink,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.personal_agent_drawer_search),
                        color = tokens.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.personal_agent_drawer_title),
                        color = tokens.ink,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { closeThen(onOpenSettings) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Settings,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.personal_agent_menu_settings),
                        color = tokens.accentLabel,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                // 1. Main Persona Primary Card (single-line title, no "+ 新话题")
                AgentPrimaryCard(
                    soulDisplayName = soulDisplayName,
                    pairedGatewayName = pairedGatewayName,
                    isCurrent = isMainCurrent,
                    isRunning = mainConversationId in runningConversationIds,
                    onSelectMain = {
                        closeThen {
                            if (!isMainCurrent) onSelectMainConversation()
                        }
                    },
                    onOpenAgentSoul = { closeThen(onOpenAgentSoul) },
                )

                // 2. Specialist Bots Group
                SpecialistBotsSection(
                    specialistBots = specialistBots,
                    currentConversationId = currentConversationId.toString(),
                    runningConversationIds = runningConversationIds,
                    onSelectBot = { bot -> closeThen { onSelectSpecialistBot(bot) } },
                    onCreateBot = { closeThen(onCreateSpecialistBot) },
                )

                // 3. Common Features & Settings (History archive moved to Settings -> Data Settings)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.personal_agent_drawer_section_features),
                        color = tokens.ink3,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )

                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = tokens.surface,
                        border = BorderStroke(0.5.dp, tokens.floatingOutline),
                        tonalElevation = 0.dp,
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DrawerFeatureRow(
                                icon = Lucide.Smartphone,
                                title = stringResource(R.string.personal_agent_drawer_phone_automation),
                                subtitle = stringResource(R.string.personal_agent_drawer_phone_automation_desc),
                                onClick = { closeThen(onOpenPhoneAutomation) },
                            )
                            DrawerHairline()
                            DrawerFeatureRow(
                                icon = Lucide.LayoutDashboard,
                                title = stringResource(R.string.personal_agent_tab_tasks),
                                subtitle = stringResource(R.string.setting_agent_runtime_tasks_scope_desc),
                                onClick = { closeThen(onOpenTasks) },
                            )
                            DrawerHairline()
                            DrawerFeatureRow(
                                icon = Lucide.Inbox,
                                title = stringResource(R.string.proactive_center_title),
                                subtitle = if (!pairedGatewayName.isNullOrBlank()) {
                                    stringResource(R.string.proactive_center_entry_desc)
                                } else {
                                    stringResource(R.string.proactive_center_entry_unpaired_desc)
                                },
                                badgeCount = proactiveBadgeCount,
                                modifier = Modifier.testTag("personal-agent-menu-proactive-center"),
                                onClick = { closeThen(onOpenProactiveCenter) },
                            )
                            DrawerHairline()
                            DrawerFeatureRow(
                                icon = Lucide.Link2,
                                title = stringResource(R.string.personal_agent_menu_paired_gateway),
                                subtitle = if (!pairedGatewayName.isNullOrBlank()) {
                                    stringResource(
                                        R.string.personal_agent_menu_paired_gateway_connected,
                                        pairedGatewayName,
                                    )
                                } else {
                                    stringResource(R.string.personal_agent_menu_paired_gateway_unpaired)
                                },
                                onClick = { closeThen(onOpenPairedGateway) },
                            )
                            if (hasMessages) {
                                DrawerHairline()
                                DrawerFeatureRow(
                                    icon = Lucide.Layers,
                                    title = stringResource(R.string.personal_agent_drawer_shelf),
                                    subtitle = stringResource(R.string.personal_agent_drawer_shelf_desc),
                                    onClick = { closeThen(onToggleShelf) },
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun AgentPrimaryCard(
    soulDisplayName: String,
    pairedGatewayName: String?,
    isCurrent: Boolean,
    isRunning: Boolean,
    onSelectMain: () -> Unit,
    onOpenAgentSoul: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = tokens.surface,
        border = BorderStroke(
            width = if (isCurrent) 1.dp else 0.5.dp,
            color = if (isCurrent) tokens.accent.copy(alpha = 0.45f) else tokens.floatingOutline,
        ),
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onSelectMain)
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier.clickable(onClick = onOpenAgentSoul),
                contentAlignment = Alignment.BottomEnd,
            ) {
                AmberPersonaMedallion(diameter = 46.dp, generating = isRunning)
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(if (isRunning) BotRunningGreen else tokens.accent)
                        .border(1.5.dp, tokens.surface, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.Sparkles,
                        contentDescription = null,
                        tint = tokens.accentInk,
                        modifier = Modifier.size(9.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.personal_agent_drawer_primary_title,
                        soulDisplayName.ifBlank { "Amber" },
                    ),
                    color = tokens.ink,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (!pairedGatewayName.isNullOrBlank()) {
                        stringResource(R.string.personal_agent_drawer_connected_subtitle, pairedGatewayName)
                    } else {
                        stringResource(R.string.personal_agent_drawer_default_subtitle)
                    },
                    color = tokens.ink3,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Surface(
                onClick = onOpenAgentSoul,
                shape = CircleShape,
                color = tokens.accent.copy(alpha = 0.12f),
                contentColor = tokens.accentLabel,
                tonalElevation = 0.dp,
            ) {
                Text(
                    text = stringResource(R.string.personal_agent_drawer_customize_persona),
                    color = tokens.accentLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun SpecialistBotsSection(
    specialistBots: List<SpecialistBot>,
    currentConversationId: String,
    runningConversationIds: Set<Uuid>,
    onSelectBot: (SpecialistBot) -> Unit,
    onCreateBot: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.specialist_bot_section_title),
                color = tokens.ink3,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onCreateBot)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .testTag("workspace-create-bot"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Lucide.Plus,
                    contentDescription = null,
                    tint = tokens.accent,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = stringResource(R.string.specialist_bot_new_action),
                    color = tokens.accentLabel,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (specialistBots.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = tokens.surface,
                border = BorderStroke(0.5.dp, tokens.floatingOutline),
                tonalElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCreateBot)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(tokens.accent.copy(alpha = 0.10f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Lucide.Plus,
                            contentDescription = null,
                            tint = tokens.accent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = stringResource(R.string.specialist_bot_empty_hint),
                        color = tokens.ink3,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = tokens.surface,
                border = BorderStroke(0.5.dp, tokens.floatingOutline),
                tonalElevation = 0.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    specialistBots.forEachIndexed { index, bot ->
                        val isCurrent = bot.conversationId == currentConversationId
                        val isRunning = runCatching { Uuid.parse(bot.conversationId) }
                            .getOrNull()
                            ?.let { it in runningConversationIds } == true
                        val subtitle = bot.lastMessagePreview.ifBlank { bot.tagline }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clickable { onSelectBot(bot) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            Box(contentAlignment = Alignment.BottomEnd) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(tokens.bg)
                                        .border(
                                            width = if (isCurrent) 1.5.dp else 0.75.dp,
                                            color = if (isCurrent) tokens.accent else tokens.line,
                                            shape = CircleShape,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(text = bot.avatarEmoji, fontSize = 18.sp)
                                }
                                if (isRunning) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(BotRunningGreen)
                                            .border(1.5.dp, tokens.surface, CircleShape),
                                    )
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = bot.name,
                                        color = tokens.ink,
                                        fontSize = 14.5.sp,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isCurrent) {
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(tokens.accent.copy(alpha = 0.12f))
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.personal_agent_drawer_current_badge),
                                                color = tokens.accentLabel,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
                                if (subtitle.isNotBlank()) {
                                    Text(
                                        text = subtitle,
                                        color = tokens.ink3,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }

                            when {
                                bot.unreadCount > 0 -> {
                                    Box(
                                        modifier = Modifier
                                            .heightIn(min = 18.dp)
                                            .widthIn(min = 18.dp)
                                            .clip(CircleShape)
                                            .background(BotUnreadRed)
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (bot.unreadCount > 99) "99+" else bot.unreadCount.toString(),
                                            color = Color.White,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                isRunning -> {
                                    Text(
                                        text = stringResource(R.string.specialist_bot_running_badge),
                                        color = BotRunningGreen,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                else -> {
                                    Icon(
                                        imageVector = Lucide.ChevronRight,
                                        contentDescription = null,
                                        tint = tokens.ink3,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                        if (index < specialistBots.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 62.dp),
                                thickness = 0.6.dp,
                                color = tokens.line,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerFeatureRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeCount: Int = 0,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.ink2,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = title,
            color = tokens.ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (badgeCount > 0) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tokens.accent)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                        color = tokens.accentInk,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            } else {
                Text(
                    text = subtitle,
                    color = tokens.ink3,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                )
            }
        }
        Icon(
            imageVector = Lucide.ChevronRight,
            contentDescription = null,
            tint = tokens.ink3,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun DrawerHairline() {
    val tokens = LocalAmberTokens.current
    HorizontalDivider(
        modifier = Modifier.padding(start = 46.dp),
        thickness = 0.6.dp,
        color = tokens.line,
    )
}
