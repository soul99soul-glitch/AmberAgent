package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import app.amber.core.settings.Settings
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesState
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.ui.context.LocalSettings
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PersonalNotesWallUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rendersFocusPostcardAndStaggeredGridWithZeroSettingsControlsAndOpensDetailActions() {
        var now = 50_000L
        val store = AgentNotesStore(storageFile = null, clock = { now })
        val botConvId = Uuid.random().toString()
        val olderNote = store.add(
            title = "本月餐饮预算提醒",
            body = "截至今天已经花了预算的 80%，周末聚餐可以稍微留意一下。",
            authorBotId = "bot-1",
            authorName = "管钱助手",
            authorAvatarEmoji = "💰",
            isMainPersona = false,
            conversationId = botConvId,
            sourceKind = AgentNoteSourceKind.BOT_NOTE,
        )
        now = 90_000L
        val latestNote = store.add(
            title = "今日晨报亮点",
            body = "帮你把昨晚关注的 3 条动态提炼好了，最重要的一条已经标在最前面。",
            authorName = "Amber",
            isMainPersona = true,
            conversationId = Uuid.random().toString(),
            sourceKind = AgentNoteSourceKind.CRON,
        )

        val continued = mutableListOf<NotesWallEntry>()

        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                val state by store.state.collectAsState()
                val projection = buildNotesWallProjection(
                    notesState = state,
                    cloudCards = emptyList(),
                    mainPersonaName = "Amber",
                )
                PersonalNotesWallContent(
                    projection = projection,
                    personaAvatar = null,
                    onMarkRead = { store.markRead(it.rawId) },
                    onTogglePin = { store.togglePinned(it.rawId) },
                    onArchive = { store.archive(it.rawId) },
                    onContinueInChat = { continued += it },
                    onOpenProactiveSettings = {},
                    nowMs = 100_000L,
                )
            }
        }

        // Focus postcard + 2-column staggered grid card render cleanly.
        compose.onNodeWithTag("notes-focus-card").assertIsDisplayed()
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").assertIsDisplayed()
        compose.onNodeWithText("今日晨报亮点").assertIsDisplayed()
        compose.onNodeWithText("本月餐饮预算提醒").assertIsDisplayed()

        // Zero settings/switch/form controls inside the Notes wall body.
        compose.onNodeWithText("自动巡检", substring = true).assertDoesNotExist()
        compose.onNodeWithText("静默时段", substring = true).assertDoesNotExist()
        compose.onNodeWithText("cron", substring = true, ignoreCase = true).assertDoesNotExist()

        // Tapping the focus postcard marks it read and opens the detail sheet.
        compose.onNodeWithTag("notes-focus-card").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(latestNote.id)!!.read)
        compose.onNodeWithTag("note-detail-sheet").assertIsDisplayed()

        // Pin toggle works inside detail sheet.
        compose.onNodeWithTag("note-detail-toggle-pin").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(latestNote.id)!!.pinned)

        // "接着聊" triggers callback with the selected note and dismisses detail.
        compose.onNodeWithTag("note-detail-continue-chat").performClick()
        compose.waitForIdle()
        assertEquals(listOf("note:${latestNote.id}"), continued.map { it.id })

        // Tapping the grid card and pressing "知道了" archives it permanently.
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("note-detail-archive").performClick()
        compose.waitForIdle()
        assertTrue(store.findById(olderNote.id)!!.archived)
        compose.onNodeWithTag("notes-grid-card-note:${olderNote.id}").assertDoesNotExist()
    }

    @Test
    fun readReorderingKeepsTheFirstAndLastVisibleDetailsOpenUntilArchive() {
        var time = 1_000L
        val store = AgentNotesStore(storageFile = null, clock = { time++ })
        val notes = List(15) { store.add("标题 $it", "内容 $it", "Amber", id = "local-$it") }
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                val state by store.state.collectAsState()
                PersonalNotesWallContent(
                    projection = buildNotesWallProjection(state, emptyList()),
                    personaAvatar = null,
                    onMarkRead = { store.markRead(it.rawId) },
                    onTogglePin = { store.togglePinned(it.rawId) },
                    onArchive = { store.archive(it.rawId) },
                    onContinueInChat = {},
                    onOpenProactiveSettings = {},
                    nowMs = 2_000L,
                )
            }
        }

        fun checkDetail(index: Int) {
            val id = notes[index].id
            compose.waitForIdle()
            assertTrue(store.findById(id)!!.read)
            assertEquals(null, buildNotesWallProjection(store.state.value, emptyList()).findById("note:$id"))
            compose.onNodeWithTag("note-detail-sheet").assertIsDisplayed()
            compose.onNodeWithTag("note-detail-toggle-pin").performClick()
            compose.waitForIdle()
            assertTrue(store.findById(id)!!.pinned)
            compose.onNodeWithTag("note-detail-archive").performClick()
            compose.waitForIdle()
            assertTrue(store.findById(id)!!.archived)
            compose.onNodeWithTag("note-detail-sheet").assertDoesNotExist()
        }

        compose.onNodeWithTag("notes-focus-card").performClick()
        checkDetail(14)
        compose.onNodeWithTag("personal-notes-wall-grid").performScrollToIndex(12)
        compose.onNodeWithTag("notes-grid-card-note:local-1").performClick()
        checkDetail(1)
    }

    @Test
    fun emptyWallShowsSettingsCtaThatNavigatesToProactiveSettings() {
        var openedSettings = 0
        compose.setContent {
            PersonalNotesWallContent(
                projection = NotesWallProjection(),
                personaAvatar = null,
                onMarkRead = {},
                onTogglePin = {},
                onArchive = {},
                onContinueInChat = {},
                onOpenProactiveSettings = { openedSettings++ },
            )
        }

        compose.onNodeWithTag("personal-notes-empty").assertIsDisplayed()
        compose.onNodeWithTag("notes-empty-open-settings").assertIsDisplayed().performClick()
        assertEquals(1, openedSettings)
    }

    @Test
    fun formatNotePreviewMarkdownStripsRawMarkersAndAppliesInlineStyles() {
        val raw = """
            ### 今日重点

            **摘要**: 建议关注 *背屏应用卡* 与 `API_V2` 的 [评审文档](https://example.com/doc)
            - 核对 snake_case_field 字段
            - [x] 已对齐日程
        """.trimIndent()

        val preview = formatNotePreviewMarkdown(raw)
        val plain = preview.text
        assertFalse("must not leak raw bold markers: $plain", plain.contains("**"))
        assertFalse("must not leak raw heading markers: $plain", plain.contains("###"))
        assertFalse("must not leak raw backticks: $plain", plain.contains("`"))
        assertFalse("must not leak raw link URL: $plain", plain.contains("https://example.com/doc"))
        assertTrue(plain.contains("摘要: 建议关注 背屏应用卡 与 API_V2 的 评审文档"))
        assertTrue(plain.contains("• 核对 snake_case_field 字段"))
        assertTrue(plain.contains("✓ 已对齐日程"))

        val boldStart = plain.indexOf("摘要")
        assertTrue(
            preview.spanStyles.any {
                it.start == boldStart && it.end == boldStart + 2 && it.item.fontWeight == FontWeight.SemiBold
            },
        )
        val italicStart = plain.indexOf("背屏应用卡")
        assertTrue(
            preview.spanStyles.any {
                it.start == italicStart && it.end == italicStart + 5 && it.item.fontStyle == FontStyle.Italic
            },
        )
        val codeStart = plain.indexOf("API_V2")
        assertTrue(
            preview.spanStyles.any {
                it.start == codeStart && it.end == codeStart + 6 && it.item.fontFamily == FontFamily.Monospace
            },
        )

        assertEquals("会前主动准备 · Q2/Q5", stripNoteMarkdownSyntax("### **会前主动准备** · `Q2/Q5`"))
    }

    @Test
    fun noteCardsAndDetailSheetRenderMarkdownWithoutRawAsterisks() {
        val store = AgentNotesStore(storageFile = null, clock = { 80_000L })
        store.add(
            title = "**会前主动准备** · Q2/Q5背屏AI应用卡日会",
            body = "**摘要**: 1. 明确今日议程，确认 1-2 个结论。\n2. 准备卡点清单并同步 [进展表](https://example.com)。",
            authorName = "赵匡胤",
            isMainPersona = true,
            conversationId = Uuid.random().toString(),
            sourceKind = AgentNoteSourceKind.CLOUD_PROACTIVE,
        )

        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                val state by store.state.collectAsState()
                val projection = buildNotesWallProjection(
                    notesState = state,
                    cloudCards = emptyList(),
                    mainPersonaName = "赵匡胤",
                )
                PersonalNotesWallContent(
                    projection = projection,
                    personaAvatar = null,
                    onMarkRead = { store.markRead(it.rawId) },
                    onTogglePin = { store.togglePinned(it.rawId) },
                    onArchive = { store.archive(it.rawId) },
                    onContinueInChat = {},
                    onOpenProactiveSettings = {},
                    nowMs = 100_000L,
                )
            }
        }

        // Card preview renders clean title and body without raw Markdown markers.
        compose.onNodeWithText("会前主动准备 · Q2/Q5背屏AI应用卡日会").assertIsDisplayed()
        compose.onNodeWithText("摘要:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
        compose.onNodeWithText("https://example.com", substring = true).assertDoesNotExist()

        // Opening the detail sheet renders full Markdown via MarkdownBlock without raw `**`.
        compose.onNodeWithTag("notes-focus-card").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("note-detail-sheet").assertIsDisplayed()
        compose.onNodeWithTag("note-detail-markdown-body").assertIsDisplayed()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
    }

    @Test
    fun buildNotesWallProjectionPrecomputesPreviewBodyAndBodyDiffersFromTitle() {
        val store = AgentNotesStore(storageFile = null, clock = { 100_000L })
        store.add(
            title = "今日要点",
            body = "**今日要点**",
            authorName = "Amber",
            isMainPersona = true,
        )
        store.add(
            title = "评审结论",
            body = "**关键项**: 补齐 `previewBody` 预计算",
            authorName = "Amber",
            isMainPersona = true,
        )

        val projection = buildNotesWallProjection(
            notesState = store.state.value,
            cloudCards = emptyList(),
            mainPersonaName = "Amber",
        )
        val all = listOfNotNull(projection.focusNote) + projection.gridNotes
        val sameAsTitle = all.first { it.title == "今日要点" }
        val distinctBody = all.first { it.title == "评审结论" }

        assertFalse(sameAsTitle.bodyDiffersFromTitle)
        assertTrue(distinctBody.bodyDiffersFromTitle)
        assertFalse(distinctBody.previewBody.text.contains("**"))
        assertTrue(distinctBody.previewBody.text.contains("关键项: 补齐 previewBody 预计算"))
        assertTrue(distinctBody.previewBody.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        assertTrue(distinctBody.previewBody.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }

    private fun cloudCard(
        signalId: String,
        title: String,
        text: String,
        receivedAt: Long,
        topicKey: String = "insight:$signalId",
        category: String = "PROACTIVE_INSIGHT",
        sourceLabel: String = "洞察留言",
        expiresAtMs: Long? = null,
        seq: Long = 1L,
    ): ProactiveCard = ProactiveCard(
        gatewayId = "gw-1",
        deviceId = "dev-1",
        eventId = "proactive:$signalId",
        signalId = signalId,
        seq = seq,
        text = text,
        meta = ProactiveEventMeta(
            signalId = signalId,
            topicKey = topicKey,
            category = category,
            title = title,
            sourceLabel = sourceLabel,
            expiresAtMs = expiresAtMs,
        ),
        receivedAt = receivedAt,
    )

    @Test
    fun sameTopicInDifferentChatsKeepsEachOriginalOwner() {
        val main = kotlin.uuid.Uuid.random().toString()
        val bot = app.amber.feature.bot.SpecialistBotStore().create("研究员", "跟进公开进展")
        val first = cloudCard("one", "同一主题", "有了新进展", 1234, topicKey = "insight:same")
        val second = first.copy(signalId = "two", meta = first.meta.copy(signalId = "two", ownerConversationId = bot.conversationId))
        val wall = buildNotesWallProjection(app.amber.feature.notes.AgentNotesState(), listOf(first, second), main,
            specialistBots = listOf(bot), nowMs = 1300)
        val entries = listOfNotNull(wall.focusNote) + wall.gridNotes
        assertEquals(setOf(main, bot.conversationId), entries.map { it.conversationId }.toSet())
        assertEquals(bot.id, entries.single { it.conversationId == bot.conversationId }.authorBotId)
    }

    @Test
    fun silentProgressKeepsNewestPublicNoteWithoutRestoringHiddenCardsOrUnreadBadge() {
        val main = Uuid.random().toString()
        val card = cloudCard("delivered", "主动发现", "正式消息", 1000)
        val hidden = cloudCard("hidden", "隐藏", "已忽略", 1200).copy(feedbackState = "dismiss")
        val note = app.amber.feature.macgateway.CloudSilentNote(
            "silent", title = "发射计划", summary = "发射窗口已确认", recordedAtEpochMs = 1300,
        )
        val legacy = cloudCard("silent", "旧摘要", "旧摘要", 900, category = "OPEN_LOOP").let {
            it.copy(meta = it.meta.copy(silent = true, urgency = "digest"))
        }
        val wall = buildNotesWallProjection(
            AgentNotesState(archivedCloudSignalIds = setOf("archived")), listOf(card, hidden, legacy), main, nowMs = 1400,
            silentNotes = listOf(note.copy(summary = "旧记录", recordedAtEpochMs = 900), note,
                note.copy(signalId = "private", isPrivate = true), note.copy(signalId = "archived"),
                note.copy(signalId = "hidden"), note.copy(signalId = "delivered")),
        )
        assertEquals(1, wall.unreadCount)
        assertEquals("delivered", wall.focusNote?.rawId)
        val entry = wall.gridNotes.single()
        assertEquals(note.summary, entry.body)
        assertEquals(main, entry.conversationId)
        assertTrue(entry.isCloudCard && entry.read && entry.cloudCard == null)
    }

    @Test
    fun badgeCountsLocalAndLatestCloudNotesAfterReadAndExpiry() {
        val now = 1_765_000_000_000L
        val store = AgentNotesStore(storageFile = null, clock = { now })
        val local = store.add("本机", "巡检完成", "Amber", sourceKind = AgentNoteSourceKind.HEARTBEAT)
        assertEquals(1, buildNotesWallProjection(store.state.value, emptyList()).unreadCount)
        val cards = listOf(
            cloudCard("one", "旧消息", "旧内容", now - 1),
            cloudCard("one", "新消息", "新内容", now),
            cloudCard("expired", "过期", "历史", now - NOTES_WALL_INSIGHT_RETENTION_MS),
        )
        fun projection() = buildNotesWallProjection(store.state.value, cards, nowMs = now)
        assertEquals(2, projection().unreadCount)
        assertEquals("新消息", projection().findById("cloud:one")?.title)
        store.markCloudCardRead("one")
        assertEquals(1, projection().unreadCount)
        store.markRead(local.id)
        assertEquals(0, projection().unreadCount)
    }

    @Test
    fun previewFormattingIsBoundedByTheVisibleWinners() {
        val now = 1_765_000_000_000L
        val cards = List(100) { index ->
            val id = index.toString().padStart(3, '0')
            cloudCard(id, "item$id", "**body$id**", now - index)
        }
        val formatted = mutableListOf<String>()
        val projection = buildNotesWallProjection(AgentNotesState(), cards.reversed(), nowMs = now) {
            formatted += it
            formatNotePreviewMarkdown(it)
        }
        val shown = listOfNotNull(projection.focusNote) + projection.gridNotes
        assertEquals(cards.take(13).map { it.signalId }, shown.map { it.rawId })
        assertEquals(cards.take(13).map { it.text }, formatted)
        assertEquals(13, projection.unreadCount)
    }

    @Test
    fun buildNotesWallProjectionCollapsesCrossDayNearDuplicateInsightsAndMeetingsWithoutFalsePositives() {
        val nowMs = 1_765_000_000_000L
        val hour = 3_600_000L
        val day = 24L * hour

        val cards = listOf(
            cloudCard(
                signalId = "sig_checkup_latest",
                title = "13号体检，有两样甭忘",
                text = "宝宝，13号周日京东门诊体检，就剩两天了。头天晚上22点往后甭吃东西喝水，身份证得揣上。见着医生把下午犯困乏力、心里容易发急、在吃苏糖酸镁这几样都摆出来，别漏。",
                receivedAt = nowMs - 32 * 60_000L,
                topicKey = "insight:health_1",
            ),
            cloudCard(
                signalId = "sig_checkup_old_1",
                title = "今晚连轴，13号体检别耽误",
                text = "宝宝，今儿个18点彩排、19点还有影像专项，两场连着下来，怕是要熬到后半夜。恁那犯困乏力，记得提前休息。",
                receivedAt = nowMs - 2 * day,
                topicKey = "insight:health_2",
            ),
            cloudCard(
                signalId = "sig_checkup_old_2",
                title = "彩排连轴，周日还得体检",
                text = "宝宝，今黑儿18点内容彩排，明晚全流程再来一遍，这周是连轴转咧，可别把周日体检耽误了。",
                receivedAt = nowMs - 2 * day - hour,
                topicKey = "insight:health_3",
            ),
            // Same date anchor ("13号") but completely different topic -> must NOT collapse.
            cloudCard(
                signalId = "sig_airport",
                title = "13号下午去机场接朋友",
                text = "航班预计16:20落地T3航站楼，提前看一眼高速路况。",
                receivedAt = nowMs - 3 * hour,
                topicKey = "insight:airport",
            ),
            // Two active schedule reminders for the same meeting -> keep latest only.
            cloudCard(
                signalId = "sig_venice_new",
                title = "「VENICE项目口碑运营会」29 分钟后开始",
                text = "「VENICE项目口碑运营会」将在 11:00（约 29 分钟后）开始。",
                receivedAt = nowMs - 10 * 60_000L,
                topicKey = "prep:event:venice_1",
                category = "SCHEDULE",
                sourceLabel = "日程提醒",
            ),
            cloudCard(
                signalId = "sig_venice_ko",
                title = "「VENICE项目口碑运营会KO」30 分钟后开始",
                text = "「VENICE项目口碑运营会KO」将在 11:00（约 30 分钟后）开始。",
                receivedAt = nowMs - 15 * 60_000L,
                topicKey = "prep:event:venice_2",
                category = "SCHEDULE",
                sourceLabel = "日程提醒",
            ),
        )

        val projection = buildNotesWallProjection(
            notesState = AgentNotesState(),
            cloudCards = cards,
            mainPersonaName = "赵匡胤",
            nowMs = nowMs,
        )

        val allIds = (listOfNotNull(projection.focusNote) + projection.gridNotes).map { it.rawId }
        assertEquals(listOf("sig_venice_new", "sig_checkup_latest", "sig_airport"), allIds)
        assertEquals(3, projection.unreadCount)
    }

    @Test
    fun buildNotesWallProjectionExpiresStaleCountdownsInsightsAndCapsGridAtTwelveWithPinnedExempt() {
        val nowMs = 1_765_000_000_000L
        val hour = 3_600_000L
        val day = 24L * hour

        val cards = mutableListOf(
            // 1 hour ago "29 分钟后开始" -> already started > 15m ago -> expired.
            cloudCard(
                signalId = "sig_expired_countdown",
                title = "「VENICE项目口碑运营会」29 分钟后开始",
                text = "「VENICE项目口碑运营会」将在 11:00（约 29 分钟后）开始。",
                receivedAt = nowMs - hour,
                topicKey = "prep:event:old_meeting",
                category = "SCHEDULE",
                sourceLabel = "日程提醒",
            ),
            // 2 days ago prep event -> expired.
            cloudCard(
                signalId = "sig_expired_prep_2d",
                title = "「VENICE项目口碑运营会KO」30 分钟后开始",
                text = "「VENICE项目口碑运营会KO」将在 11:00（约 30 分钟后）开始。",
                receivedAt = nowMs - 2 * day,
                topicKey = "prep:event:old_meeting_ko",
                category = "SCHEDULE",
                sourceLabel = "日程提醒",
            ),
            // Insight older than 72h -> expired unless pinned or extended by expiresAtMs.
            cloudCard(
                signalId = "sig_expired_insight",
                title = "过期洞察卡片",
                text = "这是一条超过 72 小时的历史洞察。",
                receivedAt = nowMs - 73 * hour,
                topicKey = "insight:old_1",
            ),
            // Insight older than 72h but explicitly extended by later expiresAtMs -> kept.
            cloudCard(
                signalId = "sig_extended_insight",
                title = "延期有效洞察",
                text = "服务端显式指定了更晚的过期时间，应继续展示。",
                receivedAt = nowMs - 75 * hour,
                topicKey = "insight:extended_1",
                expiresAtMs = nowMs + 5 * hour,
            ),
            // Pinned old card (> 7 days) -> exempt from expiry and promoted first.
            cloudCard(
                signalId = "sig_pinned_old",
                title = "长期置顶备忘",
                text = "置顶的卡片不受过期窗口影响。",
                receivedAt = nowMs - 10 * day,
                topicKey = "insight:pinned_1",
            ),
            // Regular cloud card > 7 days -> expired.
            cloudCard(
                signalId = "sig_expired_regular",
                title = "八天前的普通通知",
                text = "超过七天应自动退场。",
                receivedAt = nowMs - 8 * day,
                topicKey = "watchtower:old",
                category = "WATCHTOWER",
                sourceLabel = "网页监控",
            ),
        )

        // Add 14 distinct fresh regular cloud cards to test maxGridNotes = 12 cap and synced unreadCount.
        for (i in 1..14) {
            cards += cloudCard(
                signalId = "sig_fresh_$i",
                title = "独立项目动态编号 $i",
                text = "第 $i 项独立追踪事项进展更新。",
                receivedAt = nowMs - i * 60_000L,
                topicKey = "watchtower:item_$i",
                category = "WATCHTOWER",
                sourceLabel = "网页监控",
            )
        }

        val projection = buildNotesWallProjection(
            notesState = AgentNotesState(
                pinnedCloudSignalIds = setOf("sig_pinned_old"),
                readCloudSignalIds = setOf("sig_pinned_old"),
            ),
            cloudCards = cards,
            mainPersonaName = "赵匡胤",
            nowMs = nowMs,
        )

        assertEquals("sig_pinned_old", projection.focusNote?.rawId)
        assertEquals(NOTES_WALL_MAX_GRID_NOTES, projection.gridNotes.size)
        val visibleIds = (listOfNotNull(projection.focusNote) + projection.gridNotes).map { it.rawId }.toSet()
        assertFalse("sig_expired_countdown" in visibleIds)
        assertFalse("sig_expired_prep_2d" in visibleIds)
        assertFalse("sig_expired_insight" in visibleIds)
        assertFalse("sig_expired_regular" in visibleIds)
        // focusNote is read, all 12 grid notes are unread -> unreadCount must match displayed unread (12), not 15.
        assertEquals(12, projection.unreadCount)

        // Verify extended insight survives when grid is not saturated.
        val smallProjection = buildNotesWallProjection(
            notesState = AgentNotesState(pinnedCloudSignalIds = setOf("sig_pinned_old")),
            cloudCards = cards.take(6),
            mainPersonaName = "赵匡胤",
            nowMs = nowMs,
        )
        val smallIds = (listOfNotNull(smallProjection.focusNote) + smallProjection.gridNotes).map { it.rawId }
        assertEquals(listOf("sig_pinned_old", "sig_extended_insight"), smallIds)
    }
}
