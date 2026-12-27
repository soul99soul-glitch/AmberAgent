package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel.*
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.ui.components.media.ChatMediaPlayback
import app.amber.core.ai.toGenerationSettings
import app.amber.core.settings.Settings
import app.amber.core.settings.TaskModels
import app.amber.core.settings.TaskSlot
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.voiceModel
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VoiceModelAndReadoutTest {
    private val chat = Model(modelId = "gpt-5", abilities = listOf(ModelAbility.REASONING))
    private val fast = chat.copy(id = kotlin.uuid.Uuid.random(), modelId = "fast",
        supportedReasoningLevels = listOf(AUTO, HIGH, XHIGH, LOW))
    private val base = ProviderSetting.OpenAI(models = listOf(chat))
    private val provider = ProviderSetting.OpenAI(models = listOf(fast))
    private val settings = Settings(providers = listOf(base, provider), chatModelId = chat.id,
        compressModelId = fast.id, ocrModelId = fast.id, reasoningLevel = HIGH)

    @Test fun voicePreemptsOnlyAutomaticSpeechAndPausedClips() {
        val playback = ChatMediaPlayback
        var stops = 0
        val auto = { stops += 1 }
        val manual = { stops += 1 }
        val clip = { stops += 1 }
        try {
            assertTrue(playback.claim(auto))
            assertFalse(playback.allowsReadout(auto, false))
            assertTrue(playback.allowsReadout(auto, true))
            assertTrue(playback.claim(manual))
            playback.release(auto)
            assertEquals(1, stops)
            assertFalse(playback.allowsReadout(auto, true))
            assertTrue(playback.claim(clip))
            assertEquals(2, stops)
            assertTrue(playback.busy)
            playback.pause(clip)
            assertFalse(playback.busy)
            assertTrue(playback.claim(clip))
            assertTrue(playback.busy)
            playback.pause(clip)
            assertTrue(playback.claim(auto))
            assertEquals(3, stops)
        } finally {
            listOf(auto, manual, clip).forEach(playback::release)
        }
    }

    @Test fun voiceSelectionFallsBackWithoutChangingTextChat() {
        assertEquals(chat, settings.voiceModel())
        val explicit = settings.copy(taskModels = TaskModels(fast.id, XHIGH))
        assertEquals(fast, explicit.voiceModel())
        assertEquals(chat, explicit.getCurrentChatModel())
        assertEquals(chat, explicit.copy(providers = listOf(base)).voiceModel())
        assertEquals(chat, explicit.copy(providers = listOf(base, provider.copy(enabled = false))).voiceModel())
        assertEquals(HIGH, explicit.toGenerationSettings(chat).defaults.reasoningLevel)
        assertEquals(XHIGH, explicit.toGenerationSettings(fast, voiceConversation = true).defaults.reasoningLevel)
    }

    @Test fun taskDefaultsAndUnsupportedPreferencesUseOnlyAvailableLevels() {
        val run = settings.toGenerationSettings(chat)
        assertEquals(fast, run.context.compressionModel)
        assertEquals(LOW, run.context.reasoningLevel)
        assertEquals(LOW, run.transformers.ocr.reasoningLevel)
        assertEquals(HIGH, TaskSlot.VOICE.resolve(settings, fast))
        val changed = settings.copy(taskModels = TaskModels(voice = MAX, compression = MAX, vision = null))
        assertEquals(HIGH, TaskSlot.VOICE.resolve(changed, fast))
        assertEquals(LOW, TaskSlot.COMPRESSION.resolve(changed, fast))
        assertEquals(HIGH, TaskSlot.VISION.resolve(changed, fast))
        assertEquals(OFF, TaskSlot.VISION.resolve(changed, Model()))
        assertTrue(TaskSlot.VOICE.options(Model()).isEmpty())
        assertEquals(listOf(AUTO, HIGH, XHIGH, LOW), TaskSlot.VOICE.options(fast))
        assertEquals(OFF, TaskSlot.COMPRESSION.resolve(settings, chat.copy(modelId = "deepseek")))
        assertTrue(HIGH in TaskSlot.VISION.options(chat.copy(modelId = "gemini-3-flash-preview")))
    }

    @Test fun voiceFallbackRefusesDisabledChatProviderAndOverride() {
        val disabled = base.copy(enabled = false)
        for (source in listOf(disabled, base.copy(models = listOf(chat.copy(providerOverwrite = disabled))))) {
            assertNull(settings.copy(providers = listOf(source)).voiceModel())
        }
    }

    @Test fun disabledProvidersAndOverridesCannotRunAuxiliaryTasks() {
        val disabled = provider.copy(enabled = false)
        for (source in listOf(disabled, provider.copy(models = listOf(fast.copy(providerOverwrite = disabled))))) {
            val run = settings.copy(providers = listOf(base, source)).toGenerationSettings(chat)
            assertEquals(chat, run.context.compressionModel)
            assertNull(run.transformers.ocr.model)
            assertNull(run.transformers.ocr.provider)
        }
    }

    @Test fun geminiFamiliesUseLevelOptionsWithoutPreviewSuffix() {
        for (id in listOf("gemini-3.1-pro", "gemini-3.1-pro-preview")) {
            assertEquals(listOf(AUTO, LOW, MEDIUM, HIGH), TaskSlot.VISION.options(chat.copy(modelId = id)))
        }
        assertEquals(listOf(OFF, AUTO, LOW, MEDIUM, HIGH), TaskSlot.VOICE.options(chat.copy(modelId = "gemini-4-neon")))
    }

    @Test fun requestSnapshotsKeepAuxiliaryChoicesIndependent() {
        val chosen = TaskModels(fast.id, LOW, XHIGH, HIGH)
        val run = settings.copy(taskModels = chosen).toGenerationSettings(fast, voiceConversation = true)
        assertEquals(LOW, run.defaults.reasoningLevel)
        assertEquals(XHIGH, run.context.reasoningLevel)
        assertEquals(HIGH, run.transformers.ocr.reasoningLevel)
        assertEquals(chosen, Json.decodeFromString<TaskModels>(Json.encodeToString(chosen)))
    }

    @Test fun callOnlyScoIsNotAPrivateMediaRoute() {
        val sco = android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        assertEquals(VoiceAudioRoute.BLUETOOTH, routeForDevice(sco))
        assertFalse(privateMediaOutput(sco))
        assertFalse(privateMediaOutput(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertTrue(privateMediaOutput(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(privateMediaOutput(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(Readout.NOTICE, AndroidVoiceSettings(speakerPrivacy = true).readout(privateMediaOutput(sco), false, true))
    }

    @Test fun screenHeadphonesAndPrivacyGateSpeechIndependently() {
        val normal = Json.decodeFromString<AndroidVoiceSettings>("{}")
        assertEquals(Readout.SILENT, normal.readout(false, true, false))
        assertEquals(Readout.TEXT, normal.readout(false, false, false))
        assertEquals(Readout.VOICE, normal.readout(false, true, true))
        val privacy = normal.copy(speakerPrivacy = true)
        assertEquals(Readout.NOTICE, privacy.readout(false, false, false))
        assertEquals(Readout.NOTICE, privacy.readout(false, true, true))
        assertEquals(Readout.SILENT, privacy.readout(false, true, false))
        assertEquals(Readout.VOICE, privacy.readout(true, true, true))
        assertEquals(Readout.TEXT, privacy.readout(true, true, false))
        val off = privacy.copy(autoReadout = false)
        assertEquals(Readout.SILENT, off.readout(true, false, true))
        assertEquals(Readout.SILENT, off.readout(false, false, false))
        assertTrue(off.copy(autoReadout = true).speakerPrivacy)
    }

    @Test fun longSpeechAndReplayUseOnlyDeliveredContent() {
        val long = "甲".repeat(6_000)
        assertEquals(long, automaticSpeech(long))
        val excerpt = automaticSpeech(long + "乙")
        assertTrue(excerpt.length <= 6_000 && excerpt.endsWith("详细内容已发到聊天里。"))
        val clip = UIMessagePart.Audio("file:///a.wav", metadata = VoiceClip("你好", 2).metadata())
        val user = UIMessage(role = MessageRole.USER, parts = listOf(clip))
        val first = user.copy(role = MessageRole.ASSISTANT)
        val latest = clip.copy(url = "file:///b.wav")
        assertNull(latestVoice(listOf(user)))
        assertEquals(latest, latestVoice(listOf(first, first.copy(parts = listOf(latest)), user)))
    }
}
