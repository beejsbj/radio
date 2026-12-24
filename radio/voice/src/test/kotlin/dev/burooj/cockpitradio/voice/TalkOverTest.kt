package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.voice.TalkOver.State
import dev.burooj.cockpitradio.voice.TalkOver.Verdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class TalkOverTest {
    private var now = 0L
    private val done = mutableListOf<String>()
    private val own =
        OwnVoice { now }.apply {
            controls =
                object : OwnVoice.Controls {
                    override fun fade() {
                        done += "fade"
                    }

                    override fun restore() {
                        done += "restore"
                    }

                    override fun stop() {
                        done += "stop"
                        quiet()
                    }
                }
        }
    private val gate = TalkOver(own)
    private var frames = 0

    private fun frame(): FloatArray = FloatArray(512) { ++frames / 1e6f + 0.001f }

    private fun feed(
        count: Int,
        score: Float,
    ): List<FloatArray> = (1..count).flatMap { gate.next(frame(), score).also { now += 32 } }

    private fun cutIn() {
        own.speaking("The ferry runs every twenty minutes until nine, and after that once an hour.")
        feed(20, -1f)
        feed(4, 2f)
        gate.turnStarted()
    }

    @Test
    fun `quiet Radio changes nothing`() {
        val sound = frame()
        assertSame(sound, gate.next(sound, 3f).single())
        assertEquals(State.OPEN, gate.state)
    }

    @Test
    fun `Radio's own voice reaches recognition as silence`() {
        own.speaking("Hello.")
        val heard = feed(50, 0.4f)
        assertTrue(heard.all { f -> f.all { abs(it) < 0.001f } })
        // But a room is never perfectly silent, and after perfect silence recognition makes out no words at all.
        assertTrue(heard.all { f -> f.distinct().size > f.size / 2 })
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun `what a loud vowel of Radio's own leaves behind doesn't fade the reply`() {
        own.speaking("Hello there.")
        feed(20, -1f)
        feed(4, 1.7f)
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun `a voice fades the reply at once and keeps the first word`() {
        own.speaking("Hello there.")
        feed(20, -1f)
        val start = frame()
        gate.next(start, 2f)
        gate.next(frame(), 2f)
        val given = gate.next(frame(), 2f)
        assertEquals(listOf("fade"), done)
        assertTrue(given.any { it === start })
        assertTrue(given.indexOfFirst { it === start } > 0, "a little from before it too")
    }

    @Test
    fun `mm-hm brings the reply back and says nothing to the engine`() {
        cutIn()
        assertEquals(Verdict.WAIT, gate.heard("mm", false))
        assertEquals(Verdict.DROP, gate.heard("Mm-hm.", true))
        assertEquals(listOf("fade", "restore"), done)
        assertEquals(State.DEAF, gate.state)
    }

    @Test
    fun `stop stops at the first word and sends nothing`() {
        cutIn()
        assertEquals(Verdict.WAIT, gate.heard("stop", false))
        assertEquals(listOf("fade", "stop"), done)
        assertEquals(Verdict.DROP, gate.heard("Stop.", true))
    }

    @Test
    fun `stop with more words is a new turn, first word and all`() {
        cutIn()
        gate.heard("stop", false)
        assertEquals(Verdict.PASS, gate.heard("stop and tell me about Friday", true))
        assertEquals(listOf("fade", "stop"), done)
    }

    @Test
    fun `a new question stops the reply once it is clearly words`() {
        cutIn()
        assertEquals(Verdict.WAIT, gate.heard("what", false))
        assertEquals(Verdict.PASS, gate.heard("what about Friday", false))
        assertEquals(listOf("fade", "stop"), done)
    }

    @Test
    fun `Radio's own words never become a turn`() {
        cutIn()
        assertEquals(Verdict.WAIT, gate.heard("every twenty minutes", false))
        assertEquals(Verdict.DROP, gate.heard("runs every twenty minutes until nine", true))
        assertEquals(listOf("fade", "restore"), done)
    }

    @Test
    fun `a knock only dips the reply`() {
        own.speaking("Hello there.")
        feed(20, -1f)
        feed(3, 2f)
        assertEquals(State.DECIDING, gate.state)
        feed(12, -1f)
        assertEquals(listOf("fade", "restore"), done)
        assertEquals(State.DEAF, gate.state)
    }

    @Test
    fun `noise that never turns into words brings the reply back within three seconds`() {
        cutIn()
        feed(90, 2f)
        assertEquals(listOf("fade", "restore"), done)
        feed(200, 2f) // the same noise, still going
        assertEquals(State.DEAF, gate.state)
        feed(40, -1f)
        feed(3, 2f) // a pause, then somebody speaks
        assertEquals(State.DECIDING, gate.state)
    }

    @Test
    fun `yes is an answer once Radio has finished`() {
        cutIn()
        own.quiet()
        assertEquals(Verdict.PASS, gate.heard("yes", true))
    }

    @Test
    fun `a sentence begun before the reply is heard to its end`() {
        gate.next(frame(), 2f)
        gate.turnStarted()
        own.speaking("Hello there.")
        val sound = frame()
        assertSame(sound, gate.next(sound, 2f).single())
        assertEquals(listOf("fade"), done)
        assertEquals(Verdict.PASS, gate.heard("and also the one after that", true))
        assertEquals(listOf("fade", "stop"), done)
    }

    @Test
    fun `a reply that runs dry while deciding is loud again for its next sentence`() {
        cutIn()
        own.quiet()
        now += OwnVoice.ROOM_TAIL_MS
        gate.next(frame(), 0f)
        assertEquals(listOf("fade", "restore"), done)
        assertEquals(State.OPEN, gate.state)
    }

    @Test
    fun `stop talking stops, even when the reply has those words`() {
        own.speaking("Say stop talking whenever you want me to be quiet.")
        feed(20, -1f)
        feed(4, 2f)
        gate.turnStarted()
        gate.heard("stop talking", false)
        assertEquals(listOf("fade", "stop"), done)
    }

    /** Somebody close by says it for a second, over a reply that has the same words in it. */
    private fun saidOver(
        reply: String,
        said: String,
        frames: Int = 30,
        trusted: Boolean = true,
        replyEnds: Boolean = false,
    ): Verdict {
        own.speaking(reply)
        repeat(20) { gate.next(frame(), -1f, trusted) }
        repeat(frames) { gate.next(frame(), 2f, trusted) }
        gate.turnStarted()
        if (replyEnds) own.quiet()
        return gate.heard(said, true)
    }

    @Test
    fun `a clear voice may use the reply's own words`() {
        for ((reply, said) in listOf(
            "Should I send it now, or wait until Friday?" to "Send it now.",
            "Should I send it now, or wait until Friday?" to "Wait until Friday.",
        )) {
            assertEquals(Verdict.PASS, saidOver(reply, said), said)
            gate.reset()
        }
        assertEquals(Verdict.PASS, saidOver("Do you want tea or coffee?", "Coffee.", replyEnds = true))
    }

    @Test
    fun `the reply's own words with hardly a voice behind them are Radio's`() {
        assertEquals(Verdict.DROP, saidOver("Should I send it now, or wait until Friday?", "Send it now.", frames = 4))
    }

    @Test
    fun `where Radio's voice isn't being taken out, its own words are never a turn`() {
        assertEquals(Verdict.DROP, saidOver("Should I send it now, or wait until Friday?", "Send it now.", trusted = false))
    }

    @Test
    fun `an answer that goes on after the reply counts as a clear voice`() {
        own.speaking("Do you want tea or coffee?")
        feed(20, -1f)
        feed(4, 2f)
        gate.turnStarted()
        own.quiet()
        now += OwnVoice.ROOM_TAIL_MS
        feed(6, 2f)
        assertEquals(Verdict.PASS, gate.heard("Coffee.", true))
    }

    @Test
    fun `a quiet please stop still stops`() {
        cutIn()
        assertEquals(Verdict.DROP, gate.heard("Please stop.", true))
        assertEquals(listOf("fade", "stop"), done)
    }

    @Test
    fun `stop is still only a stop when its last word is settled long after Radio went quiet`() {
        for ((said, verdict) in listOf("Stop." to Verdict.DROP, "Stop and tell me about Friday." to Verdict.PASS)) {
            cutIn()
            gate.heard("stop", false)
            now += OwnVoice.ROOM_TAIL_MS
            feed(20, -1f)
            assertEquals(State.OPEN, gate.state)
            gate.turnEnded()
            assertEquals(verdict, gate.heard(said, true), said)
        }
    }

    @Test
    fun `a voice isn't trusted when Radio changes speaker, or when he began before Radio was known`() {
        own.speaking("Should I send it now, or wait until Friday?")
        feed(20, -1f)
        repeat(20) { gate.next(frame(), 2f, true) }
        gate.turnStarted()
        gate.newSpeaker()
        repeat(20) { gate.next(frame(), 2f, false) }
        assertEquals(Verdict.DROP, gate.heard("Send it now.", true))

        gate.reset()
        own.quiet()
        now += OwnVoice.ROOM_TAIL_MS
        gate.next(frame(), 2f, false)
        gate.turnStarted()
        own.speaking("Should I send it now, or wait until Friday?")
        repeat(20) { gate.next(frame(), 2f, false) }
        assertEquals(Verdict.DROP, gate.heard("Send it now.", true))
    }

    @Test
    fun `the reply after an interruption has the gate shut again, even if it follows at once`() {
        cutIn()
        gate.heard("what about the train", false)
        assertEquals(State.CUT_IN, gate.state)
        gate.heard("what about the train", true)
        gate.turnEnded()
        own.speaking("The train runs every hour.")
        val heard = feed(10, 0f)
        assertEquals(State.DEAF, gate.state)
        assertTrue(heard.all { f -> f.all { abs(it) < 0.001f } })
        // More of the same reply changes nothing.
        cutIn()
        own.speaking("The train runs every hour. It leaves from platform nine.")
        feed(2, 2f)
        assertEquals(State.DECIDING, gate.state)
    }
}
