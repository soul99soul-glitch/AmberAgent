package app.amber.feature.voice

import android.os.Looper
import app.amber.agent.data.files.CasTestFixtures
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.feature.tools.ToolExposureState
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaPlayer
import android.app.Application
import android.speech.tts.TextToSpeech
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SecretStoreBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceProfileStorageTest {
    private val profile = TtsEngineProfile("test", "Voice", TtsProviderKind.OPENAI_COMPATIBLE, "https://a.test/v1")
    private val values = mutableMapOf<String, String>()
    private var fail = false
    private var onPut: () -> Unit = {}
    private var onRemove: (String) -> Unit = {}
    private val main = Thread.currentThread()
    private var onMain = false
    private val backend = object : SecretStoreBackend {
        override fun get(key: String) = values[key]
        override fun keys() = values.keys
        override fun put(key: String, value: String) {
            onMain = onMain || Thread.currentThread() === main
            check(!fail)
            values[key] = value
            onPut()
        }
        override fun remove(key: String) {
            onMain = onMain || Thread.currentThread() === main
            check(!fail)
            onRemove(key)
            values.remove(key)
        }
    }
    private val cipher = object : SecretCipher {
        override fun encrypt(plaintext: String) = "enc:$plaintext"
        override fun decrypt(stored: String) = stored.removePrefix("enc:")
    }
    private fun store() = VoiceSettingsStore(RuntimeEnvironment.getApplication(), SecretStore(backend, cipher))

    @Test
    fun dashScopeAsrUsesRealtimeSlotAndNeverLeaksToAnotherOrigin() {
        val voice = store()
        val options = DashScopeVoiceOptions(workspaceId = "ws-1", model = DashScopeVoiceOptions.LIVE)
        val asr = QwenAudio4AsrProtocol.target(options.copy(model = DashScopeVoiceOptions.AUDIO))
        assertNull(voice.resolveDashScopeKey(emptyList(), asr))
        voice.saveRealtimeSecret("test-key", voice.dashScopeSlot(options.socketTarget()))
        assertEquals("test-key", voice.resolveDashScopeKey(emptyList(), asr))
        for (different in listOf(options.copy(workspaceId = "ws-2"), options.copy(region = "ap-southeast-1"),
            options.copy(baseUrl = "https://proxy.test"))) {
            assertNull(voice.resolveDashScopeKey(emptyList(), QwenAudio4AsrProtocol.target(different)))
        }
    }

    @Test
    fun dashScopeCredentialsFollowResolvedWorkspaceAndRegion() {
        val voice = store()
        val options = DashScopeVoiceOptions(model = DashScopeVoiceOptions.LIVE, workspaceId = "ws-b", region = "ap-southeast-1")
        voice.update { it.copy(dashScopeVoice = options) }
        fun provider(host: String, key: String) = app.amber.ai.provider.ProviderSetting.OpenAI(
            baseUrl = "https://$host/compatible-mode/v1", apiKey = key,
        )
        fun resolve(providers: List<app.amber.ai.provider.ProviderSetting>) =
            voice.resolveDashScopeKey(providers, voice.current.dashScopeVoice.socketTarget())
        val other = listOf(provider("dashscope.aliyuncs.com", "beijing"),
            provider("ws-a.ap-southeast-1.maas.aliyuncs.com", "other-workspace"))
        val shared = provider("dashscope-intl.aliyuncs.com", "singapore")
        val exact = provider("ws-b.ap-southeast-1.maas.aliyuncs.com", "exact")
        assertEquals("exact", resolve(other + shared + exact))
        assertNull(resolve(other))
        assertEquals("singapore", resolve(other + shared))
        val direct = options.copy(baseUrl = exact.baseUrl, workspaceId = "ignored", region = "cn-beijing")
        assertEquals("exact", voice.resolveDashScopeKey(other + exact, direct.socketTarget()))
        assertNull(voice.resolveDashScopeKey(other + exact, options.copy(baseUrl = "proxy.test").socketTarget()))
        val slot = voice.dashScopeSlot(options.socketTarget())
        voice.saveRealtimeSecret("dedicated", slot)
        assertEquals("dedicated", resolve(other + exact))
        voice.update { it.copy(dashScopeVoice = options.copy(workspaceId = "ws-a")) }
        assertNull(resolve(emptyList()))
        voice.update { it.copy(dashScopeVoice = options.copy(region = "cn-beijing")) }
        assertNull(resolve(emptyList()))
    }

    @Test
    fun privacyStopsReplacementWhilePreparingAndAfterPause() {
        val context = RuntimeEnvironment.getApplication()
        val scope = AppScope()
        val voice = store()
        val readout = VoiceReadout(context, scope, voice, CasTestFixtures.settingsAggregator(context, context.cacheDir),
            AmberTtsPlayer(context, CloudTtsClient(okhttp3.OkHttpClient())))
        val created = mutableListOf<ShadowMediaPlayer>()
        ShadowMediaPlayer.setCreateListener { _, shadow -> created.add(shadow) }
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(2_000, -1) }
        fun play(name: String) {
            readout.announce(name, listOf(UIMessagePart.Audio("file:///$name.wav", metadata = VoiceClip(name, 2).metadata())))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            for (pause in listOf(false, true)) {
                voice.update { it.copy(autoReadout = true, speakerPrivacy = false) }
                shadowOf(Looper.getMainLooper()).idle()
                play("first")
                if (pause) {
                    created.last().invokePreparedListener()
                    VoiceClipPlayback.current!!.toggle()
                }
                play("replacement")
                assertEquals("file:///replacement.wav", VoiceClipPlayback.current?.url)
                created.last().invokePreparedListener()
                voice.update { it.copy(speakerPrivacy = true) }
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(VoiceClipPlayback.current)
                assertEquals(ShadowMediaPlayer.State.END, created.last().state)
            }
        } finally {
            VoiceClipPlayback.current?.stop()
            scope.cancel()
            ShadowMediaPlayer.resetStaticState()
        }
    }

    @Test
    fun automaticClipStopsWhenDisabledAndExplicitReplayUsesTheExistingAudio() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val scope = AppScope()
        val voice = store()
        val settings = CasTestFixtures.settingsAggregator(context, context.cacheDir)
        val cloud = CloudTtsClient(okhttp3.OkHttpClient())
        val readout = VoiceReadout(context, scope, voice, settings, AmberTtsPlayer(context, cloud))
        val service = VoiceMessageService(context, ReflectionFixture.allocate<FilesManager>(), voice, settings, cloud, readout)
        val audio = UIMessagePart.Audio("file:///reply.wav", metadata = VoiceClip("回答", 2).metadata())
        val created = mutableListOf<ShadowMediaPlayer>()
        ShadowMediaPlayer.setCreateListener { _, shadow -> created.add(shadow) }
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(2_000, -1) }
        try {
            readout.announce("reply", listOf(audio, UIMessagePart.Text("不要重复朗读")))
            shadowOf(Looper.getMainLooper()).idle()
            created.single().invokePreparedListener()
            assertTrue(VoiceClipPlayback.current?.playing == true)
            voice.update { it.copy(autoReadout = false) }
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(VoiceClipPlayback.current)
            assertEquals(ShadowMediaPlayer.State.END, created.single().state)
            readout.announce("second", listOf(audio))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, created.size)
            val tool = service.playbackTool { listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(audio))) }
            assertTrue(ToolExposureState.isResidentTool(tool.name, null))
            val result = tool.execute(Json.parseToJsonElement("""{"action":"play","media_type":"voice"}"""))
            assertEquals("语音加载中。", (result.single() as UIMessagePart.Text).text)
            assertEquals(audio.url, VoiceClipPlayback.current?.url)
            assertEquals(2, created.size)
            voice.update { it.copy(autoReadout = true, speakerPrivacy = true) }
            voice.update { it.copy(autoReadout = false) }
            assertTrue(store().current.speakerPrivacy)
            assertFalse(store().current.autoReadout)
        } finally {
            VoiceClipPlayback.current?.stop()
            scope.cancel()
            ShadowMediaPlayer.resetStaticState()
        }
    }

    @Test
    fun speechMustFinishSuccessfullyForTheMatchingUtterance() = runBlocking {
        val unavailable = SystemSpeechResult("unavailable")
        unavailable.submitted(null)
        assertFalse(unavailable.done.await())
        val rejected = SystemSpeechResult("rejected")
        rejected.submitted(TextToSpeech.ERROR)
        assertFalse(rejected.done.await())
        val failed = SystemSpeechResult("failed")
        failed.submitted(TextToSpeech.SUCCESS)
        failed.onError("failed", TextToSpeech.ERROR_OUTPUT)
        failed.onDone("failed")
        assertFalse(failed.done.await())
        val accepted = SystemSpeechResult("accepted")
        accepted.submitted(TextToSpeech.SUCCESS)
        accepted.onDone("old")
        assertFalse(accepted.done.isCompleted)
        accepted.onDone("accepted")
        assertTrue(accepted.done.await())
    }

    @Test
    fun independentKeyRequiresSameServiceAndOrigin() = runBlocking {
        val store = store()
        val saved = store.upsertTtsProfile(profile, "old")!!
        val renamed = saved.copy(name = "New", baseUrl = "https://A.TEST:443/other", speed = 1.3)
        assertEquals("old", store.resolvedTtsApiKey(store.upsertTtsProfile(renamed, null)!!, emptyList()))
        for (changed in listOf(
            saved.copy(provider = TtsProviderKind.MINIMAX),
            saved.copy(baseUrl = "https://b.test"),
            saved.copy(baseUrl = "https://a.test:444"),
            saved.copy(baseUrl = "http://a.test"),
        )) {
            assertNull(store.upsertTtsProfile(changed, null))
            assertNull(store.upsertTtsProfile(changed.copy(apiKeyRef = null), null))
            assertNull(store.resolvedTtsApiKey(changed, emptyList()))
        }
        val switched = store.upsertTtsProfile(saved.copy(baseUrl = "https://b.test"), "new")!!
        assertFalse(saved.apiKeyRef == switched.apiKeyRef)
        assertEquals(1, values.size)
        assertEquals("new", store.resolvedTtsApiKey(switched, emptyList()))
        assertEquals("new", store.resolvedTtsApiKey(store.upsertTtsProfile(switched.copy(speed = 1.8), null)!!, emptyList()))
        assertNull(store.resolvedTtsApiKey(saved, emptyList()))
    }

    @Test
    fun leavingEditorDuringReplacementCompletesReferenceBeforeRetiringOldSlot() = runBlocking {
        val settings = store()
        val old = settings.upsertTtsProfile(profile, "original", activate = true)!!
        val entered = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        onPut = {
            entered.complete(Unit)
            check(resume.await(5, TimeUnit.SECONDS))
        }
        onRemove = { key ->
            assertEquals(old.apiKeyRef, key)
            assertEquals("https://b.test", store().activeTtsProfile().baseUrl)
        }
        val save = launch { settings.upsertTtsProfile(old.copy(baseUrl = "https://b.test"), "new") }
        entered.await()
        save.cancel()
        resume.countDown()
        save.join()
        val fresh = store()
        val active = fresh.activeTtsProfile()
        assertEquals("https://b.test", active.baseUrl)
        assertEquals(active, settings.activeTtsProfile())
        assertEquals("new", fresh.resolvedTtsApiKey(active, emptyList()))
        assertEquals(setOf(active.apiKeyRef), values.keys)
    }

    @Test
    fun oldSlotRetirementFailureRestoresConfigAndReclaimsStagedKey() = runBlocking {
        val settings = store()
        val old = settings.upsertTtsProfile(profile, "original", activate = true)!!
        onRemove = { key -> check(key != old.apiKeyRef) }
        assertNull(settings.upsertTtsProfile(old.copy(baseUrl = "https://b.test"), "new"))
        assertEquals(old, settings.activeTtsProfile())
        assertEquals(old, store().activeTtsProfile())
        assertEquals(setOf(old.apiKeyRef), values.keys)
        assertEquals("original", settings.resolvedTtsApiKey(old, emptyList()))
    }

    @Test
    fun failedSecretWritesLeaveProfileAndSelectionIntact() = runBlocking {
        val store = store()
        fail = true
        assertNull(store.upsertTtsProfile(profile, "first", activate = true))
        assertTrue(store.current.profiles.isEmpty())
        fail = false
        store.upsertTtsProfile(profile, "original", activate = true)
        val before = store.current
        fail = true
        assertNull(store.upsertTtsProfile(profile.copy(name = "changed"), "next"))
        assertFalse(store.deleteTtsProfile(profile.id))
        assertEquals(before, store.current)
        assertEquals("original", store.resolvedTtsApiKey(profile, emptyList()))
        fail = false
        assertTrue(store.deleteTtsProfile(profile.id))
        assertTrue(values.isEmpty())
        assertFalse(onMain)
    }
}
