package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.call.OwnVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-216: the own-voice check on one stretch of a call's audio. It fails closed. */
class OwnVoiceCheckTest {
    private val printer = TaggedPrinter()
    private val check = OwnVoiceCheck(printer, TaggedPrinter.profile)

    @Test fun `Burooj's voice passes`() {
        assertEquals(OwnVoice.Burooj, check.judge(TaggedPrinter.buroojs(3.0)).voice)
    }

    @Test fun `someone else's voice fails`() {
        val result = check.judge(TaggedPrinter.someoneElses(3.0))
        assertEquals(OwnVoice.SomeoneElse, result.voice)
        assertEquals(0f, result.score)
    }

    @Test fun `a short stretch is repeated to the model's minimum before it is printed`() {
        assertEquals(OwnVoice.Burooj, check.judge(TaggedPrinter.buroojs(0.8)).voice)
        assertEquals(listOf(printer.minimumSamples), printer.printed)
    }

    @Test fun `under half a second is too little to judge, and doesn't pass`() {
        assertEquals(OwnVoice.Unjudged, check.judge(TaggedPrinter.buroojs(0.4)).voice)
        assertTrue(printer.printed.isEmpty())
    }

    @Test fun `a long stretch is judged window by window, so another voice carrying on from his fails it`() {
        val mixed = TaggedPrinter.buroojs(6.0) + TaggedPrinter.someoneElses(6.0)
        assertEquals(OwnVoice.SomeoneElse, check.judge(mixed).voice)
        assertEquals("two 6 s windows", listOf(96_000, 96_000), printer.printed)
    }

    @Test fun `with no voice model it fails closed`() {
        assertEquals(OwnVoice.Unjudged, OwnVoiceCheck(null, TaggedPrinter.profile).judge(TaggedPrinter.buroojs(3.0)).voice)
    }

    @Test fun `a model that fails to print fails closed`() {
        assertEquals(OwnVoice.Unjudged, OwnVoiceCheck(TaggedPrinter(fails = true), TaggedPrinter.profile).judge(TaggedPrinter.buroojs(3.0)).voice)
    }

    @Test fun `a print from another model is never compared`() {
        val other = OwnVoiceCheck(TaggedPrinter(model = "some-other-model@1"), TaggedPrinter.profile)
        assertEquals(OwnVoice.Unjudged, other.judge(TaggedPrinter.buroojs(3.0)).voice)
    }
}
