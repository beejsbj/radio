package dev.burooj.cockpitradio.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The reply push the plugin publishes (docs/contract/v0.md, "Pushes"), as the app reads it. */
class PushPayloadTest {
    private fun parse(json: String) = PushPayload.parse(json.toByteArray())

    @Test fun `reads a reply`() {
        val payload = parse("""{"v":0,"kind":"reply","bot":"otto","message_id":"m_1","text":"Hello, Burooj.","at":"2026-12-13T10:00:00Z"}""")

        assertEquals(PushPayload("otto", "m_1", "Hello, Burooj.", "2026-12-13T10:00:00Z"), payload)
    }

    @Test fun `ignores kinds and fields it does not know, so the plugin can add some without breaking Radio`() {
        assertNull(parse("""{"v":0,"kind":"approval","bot":"otto","message_id":"m_1","text":"Run it?"}"""))
        assertEquals("hi", parse("""{"v":1,"kind":"reply","bot":"otto","message_id":"m_1","text":"hi","extra":[1,2]}""")?.text)
    }

    @Test fun `a push with no words, no bot or no id is not a reply`() {
        assertNull(parse("""{"kind":"reply","bot":"otto","message_id":"m_1","text":"   "}"""))
        assertNull(parse("""{"kind":"reply","message_id":"m_1","text":"hi"}"""))
        assertNull(parse("""{"kind":"reply","bot":"otto","text":"hi"}"""))
    }

    @Test fun `bytes that are not a JSON object are ignored, not a crash`() {
        assertNull(parse("not json"))
        assertNull(parse("[1,2,3]"))
        assertNull(parse(""))
    }

    @Test fun `a reply cut short for the push says so`() {
        val cut = parse("""{"v":0,"kind":"reply","bot":"otto","message_id":"m_1","text":"Start…","truncated":true}""")!!
        assertEquals(true, cut.truncated)
        assertEquals(false, parse("""{"v":0,"kind":"reply","bot":"otto","message_id":"m_1","text":"Whole."}""")!!.truncated)
    }
}
