package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** How a reply is cut when its first sentence renders on its own (T-231). */
class SentencesTest {
    @Test fun `a reply of several sentences splits after the first`() {
        assertEquals(
            listOf("Rain is due around four.", "Take the earlier slot for your run. Or skip it."),
            Sentences.firstAndRest("Rain is due around four. Take the earlier slot for your run. Or skip it."),
        )
    }

    @Test fun `one sentence stays whole`() {
        assertEquals(listOf("Done, it's moved to Thursday."), Sentences.firstAndRest("Done, it's moved to Thursday."))
    }

    @Test fun `a very short first sentence joins the next`() {
        assertEquals(
            listOf("Done. I moved the dentist to Thursday.", "Anything else?"),
            Sentences.firstAndRest("Done. I moved the dentist to Thursday. Anything else?"),
        )
    }

    @Test fun `questions, exclamations and closing quotes end a sentence`() {
        assertEquals(listOf("Want me to read it back?", "It's short."), Sentences.firstAndRest("Want me to read it back? It's short."))
        assertEquals(listOf("He said \"leave it there.\"", "So I did."), Sentences.firstAndRest("He said \"leave it there.\" So I did."))
    }

    @Test fun `the pieces are the whole text when the split is off`() {
        val text = "Rain is due around four. Take the earlier slot."
        assertEquals(listOf(text), SpeechTuning(firstSentenceAlone = false).pieces(text))
        assertEquals(2, SpeechTuning(firstSentenceAlone = true).pieces(text).size)
    }
}
