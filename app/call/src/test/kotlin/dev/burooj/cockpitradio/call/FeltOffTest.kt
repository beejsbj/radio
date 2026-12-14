package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-214 round 2: where "Radio, that felt off" is the marker, and where it is Burooj's words. */
class FeltOffTest {
    @Test
    fun `the marker at the start of a stretch or a sentence comes off`() {
        assertEquals("" to true, FeltOff.strip("Radio, that felt off."))
        assertEquals("too long. keep them shorter" to true, FeltOff.strip("too long. Radio, that felt off, keep them shorter"))
        assertEquals("wait! and more" to true, FeltOff.strip("wait! radio that felt off and more"))
    }

    @Test
    fun `the phrase mid-sentence stays, and is known as such`() {
        val words = "I heard it on the radio, that felt off"
        assertEquals(words to false, FeltOff.strip(words))
        assertTrue(FeltOff.saidMidSentence(words))
        assertFalse(FeltOff.saidMidSentence("Radio, that felt off"))
        assertFalse(FeltOff.saidMidSentence("the meeting felt off"))
    }

    @Test
    fun `a phrase split by a pause is found at each word boundary`() {
        assertEquals(1, FeltOff.splitAt("what's the weather. Radio,", "that felt off"))
        assertEquals(2, FeltOff.splitAt("Radio, that", "felt off. add bread"))
        assertEquals(3, FeltOff.splitAt("Radio that felt", "off"))
        assertEquals("not at a sentence start", 0, FeltOff.splitAt("on the radio", "that felt off"))
        assertEquals("not the rest of the phrase", 0, FeltOff.splitAt("Radio,", "that felt offbeat"))
        assertEquals("what's the weather.", FeltOff.withoutHead("what's the weather. Radio,", 1))
        assertEquals("add bread", FeltOff.withoutTail("felt off. add bread", 2))
    }
}
