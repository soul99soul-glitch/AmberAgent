package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.core.settings.DisplaySetting
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.ui.adaptive.WIDE_DRAWER_WIDTH_DP
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.pages.setting.themeCardPreviewTokens
import app.amber.feature.ui.theme.AmberArquielThemePresets
import app.amber.feature.ui.theme.LocalDarkThemePalette
import app.amber.feature.ui.theme.ThemePackTransfer
import app.amber.feature.ui.theme.ThemePackageApplier
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.Bell
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Grid2x2
import com.composables.icons.lucide.ListChecks
import com.composables.icons.lucide.Users
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Layers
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
 * On-demand Workspace container opened by the top-left `≡` button:
 * - On compact phones ([useSideDrawer] == false): preserves the full-width [ModalBottomSheet].
 * - On wide/unfolded screens ([useSideDrawer] == true): slides in from the left as a 320dp
 *   rounded floating drawer with a quiet dismissible scrim, never permanently occupying the screen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun PersonalAgentWorkspaceSheet(
    currentConversationId: Uuid,
    mainConversationId: Uuid,
    soulDisplayName: String,
    pairedGatewayStatus: Int?,
    hasTaskAttention: Boolean,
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
    onOpenCouncil: () -> Unit,
    onOpenMiniApps: () -> Unit,
    onOpenWebMount: () -> Unit,
    onApplyTheme: (String) -> Unit,
    onToggleShelf: () -> Unit,
    onHandoffConversation: (() -> Unit)? = null,
    visible: Boolean = true,
    useSideDrawer: Boolean = false,
) {
    val tokens = LocalAmberTokens.current
    val isMainCurrent = currentConversationId == mainConversationId

    if (useSideDrawer) {
        BackHandler(enabled = visible) { onDismiss() }

        val drawerShape = RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp)
        Box(modifier = Modifier.fillMaxSize()) {
            AnimatedVisibility(
                visible = visible,
                enter = fadeIn(tween(durationMillis = 220, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(tokens.ink.copy(alpha = if (tokens.isDark) 0.36f else 0.08f))
                        .testTag("personal-agent-wide-drawer-scrim")
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss,
                        ),
                )
            }

            AnimatedVisibility(
                visible = visible,
                enter = slideInHorizontally(
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                    initialOffsetX = { -it },
                ) + fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)),
                exit = slideOutHorizontally(
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    targetOffsetX = { -it },
                ) + fadeOut(tween(durationMillis = 160, easing = FastOutSlowInEasing)),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                Surface(
                    modifier = Modifier
                        .width(WIDE_DRAWER_WIDTH_DP.dp)
                        .fillMaxHeight()
                        .then(
                            if (tokens.isDark) {
                                Modifier
                            } else {
                                Modifier.shadow(
                                    elevation = 16.dp,
                                    shape = drawerShape,
                                    ambientColor = Color.Black.copy(alpha = 0.08f),
                                    spotColor = Color.Black.copy(alpha = 0.08f),
                                )
                            },
                        )
                        .clip(drawerShape)
                        .border(0.75.dp, tokens.line, drawerShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .testTag("personal-agent-wide-drawer"),
                    shape = drawerShape,
                    color = tokens.bg,
                    contentColor = tokens.ink,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    PersonalAgentWorkspaceContent(
                        currentConversationId = currentConversationId,
                        mainConversationId = mainConversationId,
                        isMainCurrent = isMainCurrent,
                        soulDisplayName = soulDisplayName,
                        pairedGatewayStatus = pairedGatewayStatus,
                        hasTaskAttention = hasTaskAttention,
                        hasMessages = hasMessages,
                        proactiveBadgeCount = proactiveBadgeCount,
                        specialistBots = specialistBots,
                        runningConversationIds = runningConversationIds,
                        closeThen = { action ->
                            onDismiss()
                            action()
                        },
                        onOpenSearch = onOpenSearch,
                        onOpenSettings = onOpenSettings,
                        onOpenAgentSoul = onOpenAgentSoul,
                        onSelectMainConversation = onSelectMainConversation,
                        onSelectSpecialistBot = onSelectSpecialistBot,
                        onCreateSpecialistBot = onCreateSpecialistBot,
                        onOpenPhoneAutomation = onOpenPhoneAutomation,
                        onOpenTasks = onOpenTasks,
                        onOpenProactiveCenter = onOpenProactiveCenter,
                        onOpenPairedGateway = onOpenPairedGateway,
                        onOpenCouncil = onOpenCouncil,
                        onOpenMiniApps = onOpenMiniApps,
                        onOpenWebMount = onOpenWebMount,
                        onApplyTheme = onApplyTheme,
                        onToggleShelf = onToggleShelf,
                        onHandoffConversation = onHandoffConversation,
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(top = 8.dp)
                            .navigationBarsPadding(),
                    )
                }
            }
        }
        return
    }

    if (!visible) return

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
        PersonalAgentWorkspaceContent(
            currentConversationId = currentConversationId,
            mainConversationId = mainConversationId,
            isMainCurrent = isMainCurrent,
            soulDisplayName = soulDisplayName,
            pairedGatewayStatus = pairedGatewayStatus,
            hasTaskAttention = hasTaskAttention,
            hasMessages = hasMessages,
            proactiveBadgeCount = proactiveBadgeCount,
            specialistBots = specialistBots,
            runningConversationIds = runningConversationIds,
            closeThen = ::closeThen,
            onOpenSearch = onOpenSearch,
            onOpenSettings = onOpenSettings,
            onOpenAgentSoul = onOpenAgentSoul,
            onSelectMainConversation = onSelectMainConversation,
            onSelectSpecialistBot = onSelectSpecialistBot,
            onCreateSpecialistBot = onCreateSpecialistBot,
            onOpenPhoneAutomation = onOpenPhoneAutomation,
            onOpenTasks = onOpenTasks,
            onOpenProactiveCenter = onOpenProactiveCenter,
            onOpenPairedGateway = onOpenPairedGateway,
            onOpenCouncil = onOpenCouncil,
            onOpenMiniApps = onOpenMiniApps,
            onOpenWebMount = onOpenWebMount,
            onApplyTheme = onApplyTheme,
            onToggleShelf = onToggleShelf,
            onHandoffConversation = onHandoffConversation,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .navigationBarsPadding(),
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PersonalAgentWorkspaceContent(
    currentConversationId: Uuid,
    mainConversationId: Uuid,
    isMainCurrent: Boolean,
    soulDisplayName: String,
    pairedGatewayStatus: Int?,
    hasTaskAttention: Boolean,
    hasMessages: Boolean,
    proactiveBadgeCount: Int,
    specialistBots: List<SpecialistBot>,
    runningConversationIds: Set<Uuid>,
    closeThen: (() -> Unit) -> Unit,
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
    onOpenCouncil: () -> Unit,
    onOpenMiniApps: () -> Unit,
    onOpenWebMount: () -> Unit,
    onApplyTheme: (String) -> Unit,
    onToggleShelf: () -> Unit,
    onHandoffConversation: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    Column(
        modifier = modifier
            .semantics { testTagsAsResourceId = true },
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

                    WorkspaceFeatureCard {
                        DrawerFeatureRow(
                            icon = Lucide.Smartphone,
                            title = stringResource(R.string.personal_agent_drawer_phone_automation),
                            subtitle = stringResource(R.string.personal_agent_drawer_phone_automation_desc),
                            onClick = { closeThen(onOpenPhoneAutomation) },
                        )
                        DrawerHairline()
                        DrawerFeatureRow(
                            icon = Lucide.ListChecks,
                            title = stringResource(R.string.personal_agent_drawer_tasks),
                            subtitle = stringResource(R.string.personal_agent_drawer_tasks_desc),
                            showDot = hasTaskAttention,
                            onClick = { closeThen(onOpenTasks) },
                        )
                        DrawerHairline()
                        DrawerFeatureRow(
                            icon = Lucide.Bell,
                            title = stringResource(R.string.proactive_center_title),
                            subtitle = stringResource(
                                if (pairedGatewayStatus != null) R.string.personal_agent_drawer_proactive_desc
                                else R.string.personal_agent_drawer_unpaired,
                            ),
                            badgeCount = proactiveBadgeCount,
                            modifier = Modifier.testTag("personal-agent-menu-proactive-center"),
                            onClick = { closeThen(onOpenProactiveCenter) },
                        )
                        DrawerHairline()
                        DrawerFeatureRow(
                            icon = Lucide.Link2,
                            title = stringResource(R.string.personal_agent_drawer_connections),
                            subtitle = stringResource(pairedGatewayStatus ?: R.string.personal_agent_drawer_unpaired),
                            onClick = { closeThen(onOpenPairedGateway) },
                        )
                    }
                }

                var expanded by remember { mutableStateOf(false) }
                val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "workspaceChevron")
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.personal_agent_drawer_more),
                            modifier = Modifier.weight(1f),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = tokens.ink3,
                        )
                        Icon(
                            imageVector = Lucide.ChevronDown,
                            contentDescription = stringResource(
                                if (expanded) R.string.code_block_collapse else R.string.code_block_expand,
                            ),
                            tint = tokens.ink3,
                            modifier = Modifier.size(16.dp).rotate(rotation),
                        )
                    }
                    AnimatedVisibility(visible = expanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            WorkspaceThemeStrip(onApplyTheme)
                            WorkspaceFeatureCard {
                                DrawerFeatureRow(
                                    icon = Lucide.Users,
                                    title = stringResource(R.string.personal_agent_drawer_council),
                                    subtitle = stringResource(R.string.personal_agent_drawer_council_desc),
                                    onClick = { closeThen(onOpenCouncil) },
                                )
                                DrawerHairline()
                                DrawerFeatureRow(
                                    icon = Lucide.Grid2x2,
                                    title = stringResource(R.string.personal_agent_drawer_miniapps),
                                    subtitle = stringResource(R.string.personal_agent_drawer_miniapps_desc),
                                    onClick = { closeThen(onOpenMiniApps) },
                                )
                                DrawerHairline()
                                DrawerFeatureRow(
                                    icon = Lucide.Globe,
                                    title = stringResource(R.string.personal_agent_drawer_web),
                                    subtitle = stringResource(R.string.personal_agent_drawer_web_desc),
                                    onClick = { closeThen(onOpenWebMount) },
                                )
                                if (hasMessages) {
                                    DrawerHairline()
                                    DrawerFeatureRow(
                                        icon = Lucide.Layers,
                                        title = stringResource(R.string.personal_agent_drawer_shelf),
                                        subtitle = stringResource(R.string.personal_agent_drawer_shelf_desc),
                                        onClick = { closeThen(onToggleShelf) },
                                    )
                                    if (pairedGatewayStatus != null && onHandoffConversation != null) {
                                        DrawerHairline()
                                        DrawerFeatureRow(
                                            icon = Lucide.ArrowRightLeft,
                                            title = stringResource(R.string.personal_agent_drawer_handoff),
                                            subtitle = stringResource(R.string.personal_agent_drawer_handoff_desc),
                                            onClick = { closeThen(onHandoffConversation) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
            }
        }
}

@Composable
private fun AgentPrimaryCard(
    soulDisplayName: String,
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

            Text(
                text = stringResource(R.string.personal_agent_drawer_primary_title, soulDisplayName.ifBlank { "Amber" }),
                modifier = Modifier.weight(1f),
                color = tokens.ink,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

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
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .clickable { onSelectBot(bot) }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(contentAlignment = Alignment.BottomEnd) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(tokens.bg)
                                        .border(
                                            width = if (isCurrent) 1.5.dp else 0.75.dp,
                                            color = if (isCurrent) tokens.accent else tokens.line,
                                            shape = CircleShape,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SpecialistBotAvatar(bot.avatarPath, bot.avatarEmoji, 32.dp)
                                }
                                if (isRunning) {
                                    Box(
                                        modifier = Modifier
                                            .size(9.dp)
                                            .clip(CircleShape)
                                            .background(BotRunningGreen)
                                            .border(1.5.dp, tokens.surface, CircleShape),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.weight(1f),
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
                                modifier = Modifier.padding(start = 56.dp),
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
private fun WorkspaceThemeStrip(onApply: (String) -> Unit) {
    val tokens = LocalAmberTokens.current
    val display = LocalSettings.current.displaySetting
    val darkPalette = LocalDarkThemePalette.current
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AmberArquielThemePresets.all.forEach { preset ->
            val active = display.appliedThemePackageId == preset.id && display.themePack == preset
            val swatch = remember(preset, darkPalette) {
                val preview = ThemePackageApplier.applyTokens(ThemePackTransfer.asPackage(preset), DisplaySetting())
                themeCardPreviewTokens(preview, darkPalette).accent
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (active) tokens.accent.copy(alpha = 0.12f) else tokens.surface)
                    .border(0.8.dp, if (active) tokens.accent else tokens.floatingOutline, CircleShape)
                    .clickable { onApply(preset.id) }
                    .semantics { selected = active }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(9.dp).background(swatch, CircleShape))
                Text(
                    text = preset.displayName,
                    color = tokens.ink,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceFeatureCard(content: @Composable () -> Unit) {
    val tokens = LocalAmberTokens.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = tokens.surface,
        border = BorderStroke(0.5.dp, tokens.floatingOutline),
    ) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DrawerFeatureRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeCount: Int = 0,
    showDot: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tokens.ink2, modifier = Modifier.size(18.dp))
        // Keep the badge with its title. Large fonts can move the subtitle below it without clipping.
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.padding(end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(text = title, color = tokens.ink, fontSize = 15.sp)
                if (showDot) {
                    val label = stringResource(R.string.personal_agent_drawer_tasks_attention)
                    Box(Modifier.size(6.dp).background(tokens.accent, CircleShape).semantics { contentDescription = label })
                }
                if (badgeCount > 0) {
                    Box(
                        modifier = Modifier
                            .background(tokens.accent, CircleShape)
                            .widthIn(min = 18.dp)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                            color = tokens.accentInk,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            Text(text = subtitle, color = tokens.ink3, fontSize = 12.5.sp)
        }
        Icon(Lucide.ChevronRight, contentDescription = null, tint = tokens.ink3, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun DrawerHairline() {
    val tokens = LocalAmberTokens.current
    HorizontalDivider(
        modifier = Modifier.padding(start = 38.dp),
        thickness = 0.6.dp,
        color = tokens.line,
    )
}
