package app.amber.feature.voice

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import app.amber.agent.RouteActivity
import app.amber.agent.VOICE_CALL_INVITATION_CHANNEL_ID
import app.amber.agent.createNotificationChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceCallForegroundServiceTest {
    @Test
    fun invitationUsesHighPriorityChannelAndCanOnlyBeAcceptedForItsOwnConversationOnce() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(NotificationManager::class.java)!!
        app.createNotificationChannel()
        val conversation = Uuid.random()
        assertTrue(VoiceCallInvitation.post(app, conversation))
        val notice = shadowOf(manager).getNotification(4109)
        assertEquals(VOICE_CALL_INVITATION_CHANNEL_ID, notice.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(notice.channelId).importance)
        val invite = shadowOf(notice.contentIntent).savedIntent
        assertEquals(RouteActivity::class.java.name, invite.component?.className)
        assertNull(VoiceCallInvitation.consume(app, Intent(invite).putExtra("conversationId", Uuid.random().toString())))
        assertEquals(conversation, VoiceCallInvitation.consume(app, invite))
        assertNull(VoiceCallInvitation.consume(app, invite))
    }

    @Test
    fun pendingStartUsesRedialStateAndReleasesLocksOnHangup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val first = VoiceCallKeepAliveNotificationState("a", "Amber", VoiceCallPhase.CONNECTING, false, "极速", 10L)
        val next = first.copy(conversationId = "b", callStartedAtMillis = 20L)
        val service = Robolectric.buildService(VoiceCallForegroundService::class.java).create()
        try {
            assertTrue(VoiceCallForegroundService.startOrUpdate(app, first))
            val pending = shadowOf(app).nextStartedService
            VoiceCallForegroundService.stop()
            assertTrue(VoiceCallForegroundService.startOrUpdate(app, next))
            assertEquals(Service.START_NOT_STICKY, service.get().onStartCommand(pending, 0, 1))
            val notice = shadowOf(service.get()).lastForegroundNotification
            assertEquals("b", shadowOf(notice.contentIntent).savedIntent.getStringExtra("conversationId"))
            assertEquals("20", shadowOf(notice.actions.last().actionIntent).savedIntent.data?.lastPathSegment)
            val wakeLock = ShadowPowerManager.getLatestWakeLock()
            assertTrue(wakeLock.isHeld)
            VoiceCallForegroundService.stop()
            assertFalse(wakeLock.isHeld)
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
        } finally {
            VoiceCallForegroundService.stop()
            service.destroy()
        }
    }
}
