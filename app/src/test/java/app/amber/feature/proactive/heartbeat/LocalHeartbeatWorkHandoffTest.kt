package app.amber.feature.proactive.heartbeat

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalHeartbeatWorkHandoffTest {
    @Test
    fun `alarm and fallback share an execution that survives replacing the timer`() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setExecutor(Executor { /* Keep work pending while inspecting the queue. */ })
                    .build(),
            )
        }
        val workManager = WorkManager.getInstance(context)
        val operations = AndroidLocalHeartbeatWorkOperations(context)
        fun activeRequest(name: String) = workManager.getWorkInfosForUniqueWork(name).get()
            .single { !it.state.isFinished }.id

        operations.scheduleDelayedFallback(60_000L)
        val before = activeRequest(AndroidLocalHeartbeatWorkOperations.FALLBACK_WORK_NAME)
        operations.enqueueImmediateTick("scheduled")
        val execution = activeRequest(AndroidLocalHeartbeatWorkOperations.IMMEDIATE_WORK_NAME)
        operations.enqueueImmediateTick("scheduled")
        operations.scheduleDelayedFallback(120_000L)

        assertNotEquals(before, activeRequest(AndroidLocalHeartbeatWorkOperations.FALLBACK_WORK_NAME))
        assertEquals(execution, activeRequest(AndroidLocalHeartbeatWorkOperations.IMMEDIATE_WORK_NAME))
    }
}
