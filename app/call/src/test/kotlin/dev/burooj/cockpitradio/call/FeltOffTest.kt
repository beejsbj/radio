package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-214 and T-261: where "Radio, that felt off" is the marker, and where it is Burooj's words.
 * The rule: his words are never eaten. A missed mark is the cost when in doubt.
 */
class FeltOffTest {
    /** Said, then what reaches the bot and whether it marks. Unmarked rows reach the bot whole. */
    private val table = listOf(
        // The marker: at a clause start, after lead-ins, with the app's own name.
        Triple("Radio, that felt off", "", true),
        Triple("Radio, that felt off.", "", true),
        Triple("RADIO, THAT FELT OFF", "", true),
        Triple("Okay, Radio, that felt off", "", true),
        Triple("Okay, Radio, that felt off.", "", true),
        Triple("Hey Radio that felt off. Add bread", "Add bread", true),
        Triple("Um, radio… that felt off", "", true),
        Triple("Um, radio, that felt off", "", true),
        Triple("So Radio, that felt off", "", true),
        Triple("well, okay, radio that felt off", "", true),
        Triple("so, yeah, radio, that felt off", "", true),
        Triple("Yeah radio that felt off", "", true),
        Triple("hmm. uh, radio, that felt off", "", true),
        Triple("Cockpit Radio, that felt off", "", true),
        Triple("Okay, Cockpit Radio, that felt off. Add bread", "Add bread", true),
        Triple("too long. Radio, that felt off.", "too long.", true),
        Triple("too long. Okay Radio, that felt off", "too long.", true),
        Triple("too long. Radio, that felt off, keep them shorter", "too long. keep them shorter", true),
        Triple("too long, radio, that felt off", "too long,", true),
        Triple("too long, radio, that felt off. keep it short", "too long, keep it short", true),
        Triple("wait! radio that felt off and more", "wait! and more", true),
        Triple("what's the weather, hey radio that felt off, and tomorrow", "what's the weather, and tomorrow", true),
        // Burooj's words, sent whole: any other word right before "radio" (or its lead-ins).
        Triple("I returned the old radio that felt off.", "I returned the old radio that felt off.", false),
        Triple("I love radio that felt off", "I love radio that felt off", false),
        Triple("I bought a cheap radio that felt off", "I bought a cheap radio that felt off", false),
        Triple("that answer was too long radio that felt off", "that answer was too long radio that felt off", false),
        Triple("that answer was too long okay radio that felt off", "that answer was too long okay radio that felt off", false),
        Triple("too long radio that felt off, keep it short", "too long radio that felt off, keep it short", false),
        Triple("too long radio that felt off yesterday", "too long radio that felt off yesterday", false),
        Triple("car radio that felt off yesterday", "car radio that felt off yesterday", false),
        Triple("I listened to talk radio that felt off", "I listened to talk radio that felt off", false),
        Triple("the FM radio, that felt off", "the FM radio, that felt off", false),
        Triple("satellite radio, that felt off", "satellite radio, that felt off", false),
        Triple("I love radio, that felt off", "I love radio, that felt off", false),
        Triple("I love Cockpit Radio, that felt off", "I love Cockpit Radio, that felt off", false),
        Triple("on the um radio that felt off", "on the um radio that felt off", false),
        Triple("on the radio, that felt off", "on the radio, that felt off", false),
        Triple("I heard it on the radio that felt off", "I heard it on the radio that felt off", false),
        Triple("my radio, that felt off", "my radio, that felt off", false),
        Triple("turn the radio up, that felt off", "turn the radio up, that felt off", false),
        Triple("the radio show, that felt off to me", "the radio show, that felt off to me", false),
        Triple("Radio Paradise, that felt off", "Radio Paradise, that felt off", false),
        Triple("turn on radio, that felt off", "turn on radio, that felt off", false),
        Triple("was it the radio? That felt off.", "was it the radio? That felt off.", false),
        Triple("the news played radio that felt off all day", "the news played radio that felt off all day", false),
        Triple("Radio, that felt off-putting", "Radio, that felt off-putting", false),
        Triple("Thanks Radio, that felt off", "Thanks Radio, that felt off", false),
        Triple("Okay Radio, that just felt off", "Okay Radio, that just felt off", false),
        Triple("the meeting today really felt off", "the meeting today really felt off", false),
    )

    @Test
    fun `each phrase marks, or reaches the bot whole`() {
        val wrong = table.filter { (said, sent, marks) -> FeltOff.strip(said) != (sent to marks) }
            .map { (said, sent, marks) -> "\"$said\": expected ${sent to marks}, was ${FeltOff.strip(said)}" }
        assertEquals(wrong.joinToString("\n"), emptyList<String>(), wrong)
    }

    @Test
    fun `the phrase as Burooj's words is known as such`() {
        assertTrue(FeltOff.saidMidSentence("I heard it on the radio, that felt off"))
        assertTrue(FeltOff.saidMidSentence("I returned the old radio that felt off."))
        assertFalse(FeltOff.saidMidSentence("Radio, that felt off"))
        assertFalse(FeltOff.saidMidSentence("the meeting felt off"))
    }

    @Test
    fun `a phrase split by a pause is found at each word boundary`() {
        assertEquals(1, FeltOff.splitAt("what's the weather. Radio,", "that felt off"))
        assertEquals(2, FeltOff.splitAt("Radio, that", "felt off. add bread"))
        assertEquals(3, FeltOff.splitAt("Radio that felt", "off"))
        assertEquals("not at a clause start", 0, FeltOff.splitAt("on the radio", "that felt off"))
        assertEquals("not after another word", 0, FeltOff.splitAt("I returned the old radio", "that felt off"))
        assertEquals("not the rest of the phrase", 0, FeltOff.splitAt("Radio,", "that felt offbeat"))
        assertEquals(0, FeltOff.splitAt("Radio,", "that felt off-putting"))
        assertEquals("what's the weather.", FeltOff.withoutHead("what's the weather. Radio,", 1))
        assertEquals("add bread", FeltOff.withoutTail("felt off. add bread", 2))
    }

    @Test
    fun `a lead-in before a split marker comes off too`() {
        assertEquals(1, FeltOff.splitAt("Okay, Radio,", "that felt off"))
        assertEquals("", FeltOff.withoutHead("Okay, Radio,", 1))
        assertEquals("what's up.", FeltOff.withoutHead("what's up. Hey radio", 1))
    }
}
