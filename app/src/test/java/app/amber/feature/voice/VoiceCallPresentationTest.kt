package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import org.junit.Assert.*
import org.junit.Test

class VoiceCallPresentationTest {
    @Test fun compactTranscriptNeverUsesAssistantOrProgress() {
        val state = VoiceCallUiState(phase = VoiceCallPhase.SPEAKING, activeStatusLine = "正在整理回复",
            fallbackNotice = "网络恢复", liveAgentCaption = "我来查一下")
        assertNull(state.compactTranscript)
        assertNull(state.copy(liveUserTranscript = "   ").compactTranscript)
        val hearing = state.copy(liveUserTranscript = " 你听得到吗 ")
        assertEquals("你听得到吗", hearing.compactTranscript)
        assertNull(hearing.copy(showLiveTranscript = false).compactTranscript)
        assertNull(hearing.copy(phase = VoiceCallPhase.FAILED).compactTranscript)
    }

    @Test fun narrowTalkBarReservesClockAndCombinesActions() {
        val wide = TalkBarLayout(380f, 1f, 1)
        assertTrue(wide.separateKeyboard && wide.textHangup)
        val narrow = TalkBarLayout(288f, 2f, 2)
        assertFalse(narrow.separateKeyboard || narrow.textHangup)
        assertTrue(narrow.mergeAction)
        assertEquals("00:45", VoiceCallSummaryFormatter.formatDuration(45))
    }

    @Test fun pausedPushToTalkDoesNotClaimToBeListening() {
        val listening = VoiceCallUiState(phase = VoiceCallPhase.LISTENING, isCompanionModeActive = true)
        assertEquals("正在陪聊", listening.callStatus)
        val ptt = listening.copy(interruptMode = VoiceCallInterruptMode.PUSH_TO_TALK)
        assertEquals("点按说话", ptt.callStatus)
        assertEquals("说完发送", ptt.copy(isPushToTalkActive = true).callStatus)
        assertFalse(ptt.copy(isPushToTalkActive = true).canChangeInterruptMode)
        assertFalse(ptt.copy(isRealtimeFullDuplex = true).usesPushToTalk)
        assertEquals("已静音", ptt.copy(isMuted = true).callStatus)
        assertEquals(setOf(VoiceCallPhase.SPEAKING, VoiceCallPhase.THINKING, VoiceCallPhase.ACTING),
            VoiceCallPhase.entries.filter { it.canBeInterrupted }.toSet())
    }

    @Test fun glowUsesOnlyTheRelevantMeter() {
        val state = VoiceCallUiState(phase = VoiceCallPhase.LISTENING)
        val levels = VoiceAudioLevels(0.25f, 0.81f)
        assertEquals(0f, state.audioEnergy(null), 0f)
        assertEquals(0.5f, state.audioEnergy(levels), 0.001f)
        assertEquals(0.9f, state.copy(phase = VoiceCallPhase.SPEAKING).audioEnergy(levels), 0.001f)
        assertEquals(0f, state.copy(isMuted = true).audioEnergy(levels), 0f)
        assertEquals(0f, state.copy(interruptMode = VoiceCallInterruptMode.PUSH_TO_TALK).audioEnergy(levels), 0f)
    }

    @Test fun lyricsFollowSentencesAndKeepLongParagraphsCentered() {
        val captions = listOf(VoiceCaption(MessageRole.USER, "听见吗？"), VoiceCaption(MessageRole.ASSISTANT, "听见了。你说。"))
        assertEquals(listOf("听见吗？", "听见了。", "你说。"), voiceSentences(captions))
        assertEquals(LyricsFocus.ABOVE, lyricsFocus(0, 39, 100))
        assertEquals(LyricsFocus.CENTER, lyricsFocus(-100, 200, 100))
        assertEquals(LyricsFocus.CENTER, lyricsFocus(60, 80, 100))
        assertEquals(LyricsFocus.BELOW, lyricsFocus(61, 100, 100))
    }

    @Test fun cascadedPlaybackTracksShortAndRepeatedSentencesWithinThisReply() {
        val text = "好。好。" + "天色渐暗，".repeat(50) + "准备出发。到了。"
        val state = VoiceCallUiState(
            phase = VoiceCallPhase.SPEAKING,
            transcriptHistory = listOf(VoiceCaption(MessageRole.USER, "好。"), VoiceCaption(MessageRole.ASSISTANT, text)),
            liveAgentCaption = text,
        )
        val sentences = voiceSentences(SpeechTextNormalizer.normalizeForSpeech(text))
        assertEquals(4, sentences.size)
        assertEquals(1, state.lyricLines().focus)
        sentences.forEachIndexed { index, line ->
            val current = state.copy(playingSentence = VoiceSentence(index, line)).lyricLines()
            assertEquals(1 + index, current.focus)
            assertEquals(line, current.lines[current.focus])
            assertEquals(5, current.lines.size)
        }
        val second = state.copy(playingSentence = VoiceSentence(1, "好。"))
        assertEquals(4, second.copy(phase = VoiceCallPhase.LISTENING).lyricLines().focus)
        assertEquals(4, second.copy(phase = VoiceCallPhase.INTERRUPTED, liveAgentCaption = "").lyricLines().focus)
        val paragraphs = listOf("第一段。还有一句。", "第二段。")
        assertEquals(VoiceLyricLines(paragraphs, 1), second.copy(readingChunks = paragraphs, readingIndex = 1).lyricLines())
    }

    @Test fun realtimeTracksPlayedFramesWithoutRewindingAndDrainsAfterTurnComplete() {
        val progress = RealtimeSentenceProgress(1000)
        val text = "一。二。三。"
        assertEquals(VoiceSentence(0, "一。"), progress.update(text, VoicePlaybackFrames(1000, 1300)))
        assertEquals(1, progress.current(VoicePlaybackFrames(1100, 1300))?.index)
        assertEquals(1, progress.update(text, VoicePlaybackFrames(1100, 1600), complete = true)?.index)
        assertEquals(2, progress.current(VoicePlaybackFrames(1400, 1650))?.index)
        assertNull(progress.current(VoicePlaybackFrames(1600, 1800)))
        assertNull(progress.current(VoicePlaybackFrames(0, 0)))
        assertEquals(2, RealtimeSentenceProgress(0).update(text, VoicePlaybackFrames(300, 300))?.index)
        assertEquals(2, RealtimeSentenceProgress(0).update(text, null)?.index)
    }
}
