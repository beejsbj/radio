package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.voice.TalkOver.State
import dev.burooj.cockpitradio.voice.TalkOver.Verdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        assertTrue(feed(50, 0.4f).all { f -> f.all { it == 0f } })
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun `a voice fades the reply at once and keeps the first word`() {
        own.speaking("Hello there.")
        feed(20, -1f)
        val start = frame()
        gate.next(start, 1.6f)
        gate.next(frame(), 1.6f)
        val given = gate.next(frame(), 1.6f)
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

    @Test
    fun `an unknown voice over the reply only holds it down while it may still be him`() {
        cutIn()
        gate.unknownVoice(end = false)
        feed(90, 2f)
        assertEquals(listOf("fade"), done, "still finding out")
        gate.unknownVoice(end = true)
        assertEquals(listOf("fade", "restore"), done)
    }
}
