package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class OverlapClassifierTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "mm-hm",
            "mhm",
            "mm hmm",
            "uh-huh",
            "uh huh",
            "hmm",
            "aha",
            "yeah",
            "yep",
            "yes",
            "okay",
            "ok",
            "right",
            "sure",
            "got it",
            "go on",
            "keep going",
            "yeah okay",
            "mm-hm right",
            "Okay!",
        ],
    )
    fun `recognises backchannels without stopping reply`(phrase: String) {
        assertEquals(OverlapClassifier.Kind.BACKCHANNEL, OverlapClassifier.classify(phrase), "phrase='$phrase'")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "   ",
            "stop",
            "Stop.",
            "wait",
            "hold on",
            "hang on",
            "quiet",
            "be quiet",
            "never mind",
            "pause",
            "no",
            "cancel",
        ],
    )
    fun `recognises stop cues`(phrase: String) {
        assertEquals(OverlapClassifier.Kind.STOP, OverlapClassifier.classify(phrase), "phrase='$phrase'")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Wait what time is it?",
            "Actually check the battery level",
            "No I meant tomorrow morning",
            "Weather tomorrow",
            "Tell me about the meeting",
            "Yeah but what about the second item?",
            "Open the camera app",
        ],
    )
    fun `recognises new turns and keeps them moving`(phrase: String) {
        assertEquals(OverlapClassifier.Kind.NEW_TURN, OverlapClassifier.classify(phrase), "phrase='$phrase'")
    }

    @Test
    fun `punctuation only classifies as stop rather than empty turn`() {
        assertEquals(OverlapClassifier.Kind.STOP, OverlapClassifier.classify("..."))
    }
}
