package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

class CueEchoTest {
    private val heardYou = "Heard you."

    @Test fun `exactly the cue's words`() = assertEquals("", CueEcho.strip("heard you", heardYou))

    @Test fun `with the recogniser's punctuation and case`() = assertEquals("", CueEcho.strip("Heard you.", heardYou))

    @Test fun `a near miss of the cue's words`() = assertEquals("", CueEcho.strip("hurt you", heardYou))

    @Test fun `the cue's words then his`() = assertEquals("remind me to call the depot", CueEcho.strip("heard you remind me to call the depot", heardYou))

    @Test fun `his words then the cue's`() = assertEquals("remind me to call the depot,", CueEcho.strip("remind me to call the depot, heard you", heardYou))

    @Test fun `his words alone`() = assertEquals("what time is it", CueEcho.strip("what time is it", heardYou))

    @Test fun `the cue's words in the middle of his stay`() = assertEquals("I said heard you to Rose", CueEcho.strip("I said heard you to Rose", heardYou))

    @Test fun `a network cue can be a condition on either end of the request`() {
        val phrase = Cue.NoSignal.phrase()
        assertEquals("", CueEcho.strip("No signal.", phrase))
        for (text in listOf("No signal? Restart the router.", "Restart only if there is no signal.")) {
            assertEquals(text, CueEcho.strip(text, phrase))
        }
    }

    @Test fun `a longer cue`() = assertEquals("", CueEcho.strip("switching to direct mode", "Switching to direct mode."))

    // A one-word cue ("Done.") is taken out only when it is the whole stretch: a word at the start or
    // end of his speech is more likely his.
    @Test fun `a single word cue is only matched whole`() {
        assertEquals("", CueEcho.strip("Done.", "Done."))
        assertEquals("done with the list", CueEcho.strip("done with the list", "Done."))
        assertEquals("add it, done", CueEcho.strip("add it, done", "Done."))
    }

    @Test fun `nothing heard`() = assertEquals("", CueEcho.strip("", heardYou))

    // At the edges of a stretch only the cue's own words are taken, not words that merely sound like them.
    @Test fun `words that sound like the cue at the edge of his speech stay`() {
        assertEquals("are you also checking the depot", CueEcho.strip("are you also checking the depot", heardYou))
        assertEquals("here you go the address is ten", CueEcho.strip("here you go the address is ten", heardYou))
        assertEquals("the depot, hear you", CueEcho.strip("the depot, hear you", heardYou))
    }

    @Test fun `a one-word cue takes only itself`() {
        assertEquals("don't", CueEcho.strip("don't", "Done."))
        assertEquals("none", CueEcho.strip("none", "Done."))
        assertEquals("", CueEcho.strip("done", "Done."))
    }

    // Hydrogen H1 on efd7d1f: a stretch is dropped whole only when it is the cue's phrase, the same
    // number of words with each a near match. Real short sentences that start during a cue stay.
    @Test fun `short sentences of his that share words with the cue stay`() {
        assertEquals("how are you", CueEcho.strip("how are you", heardYou))
        assertEquals("are you", CueEcho.strip("are you", heardYou))
        assertEquals("done 1", CueEcho.strip("done 1", "Done."))
    }

    @Test fun `the cue's words at the edge go and his word stays`() {
        assertEquals("wait", CueEcho.strip("heard you wait", heardYou))
        assertEquals("I", CueEcho.strip("I heard you", heardYou))
    }

    @Test fun `a mishearing with the same number of words and the same start is still the cue`() {
        assertEquals("", CueEcho.strip("hurt you", heardYou))
        assertEquals("", CueEcho.strip("heard you.", heardYou))
    }
}
