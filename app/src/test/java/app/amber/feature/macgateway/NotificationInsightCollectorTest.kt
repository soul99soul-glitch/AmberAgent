package app.amber.feature.macgateway

import android.app.Notification
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationInsightCollectorTest {
    private val at = 1_797_483_600_000L // 2026-12-17 13:00 Asia/Shanghai
    private fun item(
        key: String = "private-key",
        title: String = "项目评审改期",
        text: String = "今天 15 点改至 14 点，请确认",
        pkg: String = "com.example.calendar",
        time: Long = at,
    ) = NotificationInsightFilter.filter("custom.amber", pkg, key, time, title, text)

    @Test
    fun defaultPrivateAndPublicEventsPassButSecretAndPersistentNotificationsAreExcluded() {
        val filter = NotificationInsightFilter
        assertTrue(filter.eligible(0, Notification.VISIBILITY_PUBLIC, Notification.CATEGORY_EVENT))
        assertTrue(filter.eligible(0, Notification.VISIBILITY_PRIVATE, Notification.CATEGORY_EVENT))
        assertFalse(filter.eligible(0, Notification.VISIBILITY_SECRET, Notification.CATEGORY_EVENT))
        assertFalse(filter.eligible(0, Notification.VISIBILITY_SECRET, null))
        for (flag in listOf(Notification.FLAG_FOREGROUND_SERVICE, Notification.FLAG_GROUP_SUMMARY, Notification.FLAG_ONGOING_EVENT)) {
            assertFalse(filter.eligible(flag, Notification.VISIBILITY_PUBLIC, null))
        }
        for (category in listOf(Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SYSTEM, "payment", "auth")) {
            assertFalse(filter.eligible(0, Notification.VISIBILITY_PUBLIC, category))
        }
    }

    @Test
    fun calendarFixtureUsesExactlyTheFilteredFieldsForIdentity() {
        val result = item(text = "今天\t15 点改至 14 点，请确认")!!
        assertEquals("今天 15 点改至 14 点，请确认", result.text)
        assertEquals("2b37743b975df63243eb985a8ad97175c985569ed9f5cb6d298113451c92e931", result.id)
        assertFalse(result.toString().contains(result.title))
    }

    @Test
    fun exclusionAndJointSensitivityChecksPrecedeClipping() {
        for (pkg in listOf("custom.amber", "app.amber.agent", "app.amber.agent.graphite", "android",
            "com.bank.app", "com.google.android.apps.authenticator2", "com.eg.android.AlipayGphone",
            "com.password.manager", "com.bitwarden.app", "com.unionpay.tsmservice")
        ) assertNull(pkg, item(pkg = pkg))
        assertNull(item(title = "  ", text = "\u200b"))
        assertNull(item(title = "验证", text = "码已发送"))
        for (s in listOf("余额", "OTＰ", "登\u200b录确认", "4321", "１２３４５６７８", "口令", "身份证",
            "银行", "支付", "卡号", "令牌", "密钥", "转账", "内容已隐藏", "verification code", "1234567890123456")
        ) assertNull(s, item(text = "a".repeat(180) + " $s"))
    }

    @Test
    fun masksContactsAndQueryStringsBeforeUnicodeClipping() {
        val output = item(title = "😀".repeat(50), text = "13812345678 aa@example.com https://a.example/b?x=private#abc" + " " + "好".repeat(180))!!
        assertEquals("😀".repeat(48), output.title)
        assertTrue(output.text.startsWith("[电话] [邮箱] https://a.example/b "))
        assertFalse(output.text.contains("private"))
        assertEquals(160, output.text.codePointCount(0, output.text.length))
    }

    @Test
    fun newestUpdateWinsSameIdDoesNotExtendLifetimeAndDuplicatesMerge() {
        val queue = NotificationInsightCollector()
        val base = DeviceContextSnapshotUpload(at)
        queue.replace("one", item("one"), at, 0)
        queue.replace("one", item("one", time = at + 100), at + 100, 100)
        assertEquals(at, queue.batch(base).single().postedAtMs)
        queue.replace("one", item("one", text = "改在下午", time = at + 200), at + 200, 200)
        assertEquals("改在下午", queue.batch(base).single().text)
        queue.replace("two", item("two", text = "改在下午", time = at + 201), at + 201, 201)
        assertEquals(at + 201, queue.batch(base).single().postedAtMs)
        queue.replace("two", null, at + 300, 300)
        assertTrue(queue.batch(base).isEmpty())
        queue.replace("one", item("one"), at, 0)
        queue.replace("two", item("two", time = at + 601_000), at + 601_000, 601_000)
        assertEquals(2, queue.batch(base).size)
        queue.expire(at + 21_600_000, 21_600_000)
        assertEquals(at + 601_000, queue.batch(base).single().postedAtMs)
        queue.replace("future", item("future", time = at + 22_000_000), at + 21_600_000, 21_600_000)
        assertEquals(1, queue.batch(base).size)
    }

    @Test
    fun countAndWholeUtf8PacketLimitsKeepNewest() {
        val queue = NotificationInsightCollector()
        repeat(25) { i ->
            queue.replace("$i", item("$i", text = "$i" + "😀".repeat(160), time = at + i), at + i, i.toLong())
        }
        val request = DeviceContextSnapshotUpload(at)
        val batch = queue.batch(request)
        assertEquals((24 downTo 5).map { at + it }, batch.map { it.postedAtMs })
        val large = request.copy(activeSummary = "字".repeat(9000))
        val fitted = queue.batch(large)
        assertTrue(fitted.size in 1..19)
        assertEquals(batch.take(fitted.size), fitted)
        assertTrue(MacGatewayWireJson.encodeToString(
            DeviceContextSnapshotUpload.serializer(), large.copy(notificationBatch = fitted),
        ).toByteArray().size <= 32768)
    }

    private inner class Fixture(
        val preferences: InMemoryDeviceContextPreferenceStore = InMemoryDeviceContextPreferenceStore(),
        scope: CoroutineScope? = null,
        val elapsed: () -> Long,
    ) : InsightNotificationSource, DeviceContextTransport, DeviceContextPresenceCollector {
        var access = true
        var online = true
        var foreground = true
        var support = true
        var stale = false
        var failure: Exception? = null
        var revoked = 0
        var deletes = 0
        var receive: ((String, NotificationInsight?) -> Unit)? = null
        val uploads = mutableListOf<DeviceContextSnapshotUpload>()
        val reporter = DeviceContextSnapshotReporter(
            collector = this, prefStore = preferences, transportProvider = { if (online) this else null },
            isForegroundProvider = { foreground }, onUnauthorized = { revoked++ },
            nowMs = { at + elapsed() }, elapsedMs = elapsed, notificationSource = this, scope = scope,
        )
        override fun granted() = access
        override fun listen(posted: (String, NotificationInsight?) -> Unit): () -> Unit {
            check(receive == null)
            receive = posted
            return { receive = null }
        }
        override fun sample(isForeground: Boolean) =
            DeviceContextPresenceSample(if (isForeground) "active" else "background", 85, false, "wifi")
        override suspend fun putDeviceContextSnapshot(request: DeviceContextSnapshotUpload): DeviceContextSnapshotResponse {
            uploads += request
            failure?.let { throw it }
            return DeviceContextSnapshotResponse(
                notificationBatchSupported = support, capturedAtEpochMs = request.capturedAtEpochMs - if (stale) 1 else 0,
            )
        }
        override suspend fun deleteDeviceContextSnapshot() { deletes++ }
        override suspend fun getDeviceContextSnapshot() = DeviceContextSnapshotResponse(notificationBatchSupported = support)
        suspend fun start() {
            reporter.loadPreference("A")
            reporter.setNotificationEnabled(true)
        }
        fun post(key: String = "private-key", body: String = "今天 15 点改至 14 点，请确认") {
            receive?.invoke(key, item(key, text = body, time = at + elapsed()))
        }
    }

    @Test
    fun allFourGatesAndSessionReplacementPreventCrossPairDelivery() = runTest {
        val f = Fixture { testScheduler.currentTime }
        f.reporter.loadPreference()
        f.reporter.setNotificationEnabled(true)
        assertNull(f.receive)
        f.reporter.loadPreference("A")
        assertFalse(f.reporter.state.value.notificationEnabled)
        assertNull(f.receive)
        f.access = false
        f.reporter.setNotificationEnabled(true)
        assertNull(f.receive)
        f.access = true
        f.reporter.refreshNotificationAccess()
        f.reporter.setEnabled(false)
        f.reporter.setNotificationEnabled(true)
        assertNull(f.receive)
        f.reporter.setEnabled(true)
        f.reporter.setNotificationEnabled(true)
        f.post()
        val oldListener = f.receive!!
        f.reporter.resetConnectionSession("B")
        assertNull(f.receive)
        f.reporter.setNotificationEnabled(true)
        oldListener("old", item())
        advanceTimeBy(60_000)
        f.reporter.reportIfNeeded(force = true)
        assertTrue(f.uploads.all { it.notificationBatch == null })
        f.reporter.setEnabled(false)
        assertEquals(2, f.deletes)
        assertNull(f.receive)
    }

    @Test
    fun timedBatchCannotBeAcceleratedByPresenceUpdatesAndResendsOnReconnect() = runTest {
        val f = Fixture(scope = backgroundScope) { testScheduler.currentTime }
        f.start()
        assertNull(f.uploads.single().notificationBatch)
        f.post()
        advanceTimeBy(29_999)
        f.foreground = false
        f.reporter.reportIfNeeded(stateTransition = true)
        assertNull(f.uploads.last().notificationBatch)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(item()), f.uploads.last().notificationBatch)
        assertNull(f.reporter.state.value.lastSnapshot!!.notificationBatch)
        f.post("two", "补充材料")
        advanceTimeBy(59_999)
        f.foreground = true
        f.reporter.reportIfNeeded(stateTransition = true)
        assertNull(f.uploads.last().notificationBatch)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, f.uploads.last().notificationBatch!!.size)
        f.reporter.reportIfNeeded(force = true)
        assertNull(f.uploads.last().notificationBatch)
        advanceTimeBy(60_000)
        f.reporter.networkRecovered()
        assertEquals(2, f.uploads.last().notificationBatch!!.size)
        assertTrue(f.uploads.zipWithNext().all { (a, b) -> a.capturedAtEpochMs < b.capturedAtEpochMs })
    }

    @Test
    fun staleAckAndTransientFailuresKeepBatchWithoutLeakingText() = runTest {
        val f = Fixture { testScheduler.currentTime }
        f.start()
        f.post()
        advanceTimeBy(30_000)
        f.stale = true
        f.reporter.reportIfNeeded()
        f.stale = false
        advanceTimeBy(60_000)
        f.reporter.reportIfNeeded()
        assertEquals(listOf(item()), f.uploads.last().notificationBatch)
        f.post("two", "补充材料")
        advanceTimeBy(60_000)
        for ((error, wait) in listOf(
            IOException("补充材料") to 60_000L,
            MacGatewayException.Server("补充材料", 429, 135_000) to 135_000L,
            MacGatewayException.Server("补充材料", 503) to 240_000L,
        )) {
            f.failure = error
            f.reporter.reportIfNeeded(force = true)
            assertEquals(2, f.uploads.last().notificationBatch!!.size)
            assertFalse(f.reporter.state.value.toString().contains("补充材料"))
            f.failure = null
            advanceTimeBy(wait - 1)
            f.reporter.reportIfNeeded(force = true)
            assertNull(f.uploads.last().notificationBatch)
            advanceTimeBy(1)
        }
        f.reporter.reportIfNeeded()
        assertEquals(2, f.uploads.last().notificationBatch!!.size)
        f.reporter.reportIfNeeded(force = true)
        assertNull(f.uploads.last().notificationBatch)
    }

    @Test
    fun permissionRevocationAndOfflineClearSurviveRestartOnlyForSameOwner() = runTest {
        val f = Fixture { testScheduler.currentTime }
        f.start()
        f.post()
        f.online = false
        f.access = false
        f.reporter.refreshNotificationAccess()
        assertNull(f.receive)
        assertFalse(f.reporter.state.value.notificationEnabled)
        val other = Fixture(f.preferences) { testScheduler.currentTime }
        other.reporter.loadPreference("B")
        other.reporter.reportIfNeeded()
        assertNull(other.uploads.single().notificationBatch)
        val restored = Fixture(f.preferences) { testScheduler.currentTime }
        restored.reporter.loadPreference("A")
        restored.reporter.reportIfNeeded()
        assertNull(restored.uploads.single().notificationBatch)
        restored.reporter.reportIfNeeded()
        assertEquals(emptyList<NotificationInsight>(), restored.uploads.last().notificationBatch)
        assertEquals(NotificationSharing.OFF, f.preferences.notificationSharing("A"))
    }

    @Test
    fun offlineDeleteIsNeverForwardedToAnotherPairing() = runTest {
        val f = Fixture { testScheduler.currentTime }
        f.start()
        f.post()
        f.online = false
        f.reporter.setEnabled(false)
        assertNull(f.receive)
        f.reporter.resetConnectionSession("B")
        f.online = true
        f.reporter.reportIfNeeded(force = true)
        assertEquals(0, f.deletes)
        f.reporter.resetConnectionSession("A")
        f.reporter.reportIfNeeded(force = true)
        assertEquals(1, f.deletes)
        f.reporter.setEnabled(true)
        assertNull(f.receive)
        assertNull(f.uploads.last().notificationBatch)
    }

    @Test
    fun disablingCancelsScheduledRetryAndImmediatelyClearsInstead() = runTest {
        val f = Fixture(scope = backgroundScope) { testScheduler.currentTime }
        f.start()
        f.post()
        f.failure = MacGatewayException.MutationUnconfirmed()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, f.uploads.last().notificationBatch!!.size)
        f.failure = null
        f.reporter.setNotificationEnabled(false)
        assertNull(f.receive)
        assertEquals(emptyList<NotificationInsight>(), f.uploads.last().notificationBatch)
        val count = f.uploads.size
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals(count, f.uploads.size)
        assertEquals(0, f.deletes)
    }

    @Test
    fun threeScheduledRetriesThenOnlyOrdinaryCycleAnd401UsesAuthHandler() = runTest {
        val f = Fixture(scope = backgroundScope) { testScheduler.currentTime }
        f.start()
        f.post()
        f.failure = IOException("private")
        for ((index, delay) in listOf(30_000L, 60_000L, 120_000L, 240_000L).withIndex()) {
            advanceTimeBy(delay - 1)
            assertEquals(index + 1, f.uploads.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(index + 2, f.uploads.size)
        }
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(5, f.uploads.size)
        f.failure = MacGatewayException.Unauthorized()
        f.reporter.reportIfNeeded()
        assertEquals(1, f.revoked)
        assertEquals(6, f.uploads.size)
    }

    @Test
    fun missingCapabilityRollbackAndRejectionDoNotDisableOrdinarySnapshots() = runTest {
        val legacy = Fixture { testScheduler.currentTime }
        legacy.support = false
        legacy.start()
        assertNull(legacy.receive)
        assertTrue(legacy.reporter.reportIfNeeded(force = true))
        assertTrue(legacy.uploads.all { it.notificationBatch == null })
        for (error in listOf(null, MacGatewayException.Server("private", 400), MacGatewayException.Forbidden("private"))) {
            val f = Fixture { testScheduler.currentTime }
            f.start()
            f.post()
            advanceTimeBy(30_000)
            f.failure = error
            f.support = error != null
            f.reporter.reportIfNeeded()
            assertNull(f.receive)
            assertTrue(f.reporter.state.value.notificationUnsupported)
            assertFalse(f.reporter.state.value.unsupported)
            f.failure = null
            f.support = true
            advanceTimeBy(60_000)
            assertTrue(f.reporter.reportIfNeeded())
            assertNull(f.uploads.last().notificationBatch)
            assertEquals(0, f.revoked)
        }
    }
}
