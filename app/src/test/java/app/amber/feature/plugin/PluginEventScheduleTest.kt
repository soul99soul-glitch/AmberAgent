package app.amber.feature.plugin

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PluginEventScheduleTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun reschedulingAndRemovalLeaveNoObsoleteTimers() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(app, Configuration.Builder().setExecutor(Executor { }).build())
        }
        val manager = WorkManager.getInstance(app)
        val store = PluginFileStore(temp.newFolder())
        val runtime = PluginEventRuntime(store, PluginObservabilityStore(), QuickJsPluginEngine(), PluginHttpFetcher(),
            deliver = { _, _ -> error("unexpected wake") })
        val files = mapOf(
            "plugin.json" to """{"id":"watch","name":"Watch","triggers":[{"id":"pulse","kind":"heartbeat","entry":"index.js"}]}""".toByteArray(),
            "index.js" to "return {};".toByteArray(),
        )
        suspend fun awaitQueue(due: Long?) {
            withTimeout(10_000) {
                manager.getWorkInfosByTagFlow("amber.plugin.due").first { jobs ->
                    val queued = jobs.filter { it.state == WorkInfo.State.ENQUEUED }
                    if (due == null) queued.isEmpty() else queued.singleOrNull()?.tags?.contains("amber.plugin.due.$due") == true
                }
            }
        }
        store.applyPlugin(files)
        val observer = launch(Dispatchers.IO) { runtime.observeSchedule(app) }
        try {
            awaitQueue(requireNotNull(runtime.nextDue()))
            for (minutes in listOf(10, 20)) {
                runtime.control(PluginJsonCodec.parseToJsonElement(
                    """{"action":"update","plugin_id":"watch","trigger_id":"pulse","interval_minutes":$minutes}"""
                ).jsonObject)
                awaitQueue(requireNotNull(runtime.nextDue()))
            }
            store.deletePlugin("watch")
            awaitQueue(null)
        } finally {
            observer.cancelAndJoin()
        }
    }
}
