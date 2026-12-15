package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-216: the audio of each stretch, kept in memory for the own-voice check. */
class StretchAudioTest {
    private fun frames(audio: StretchAudio, from: Int, count: Int) {
        val frame = FloatArray(count) { (from + it).toFloat() }
        audio.append(frame, count)
    }

    /** The pause between stretches: half a second, all of which the next stretch's lead-in takes. */
    private fun gap(audio: StretchAudio) = audio.append(FloatArray(StretchAudio.LEAD_SAMPLES), StretchAudio.LEAD_SAMPLES)

    /** A stretch's own samples, after its lead-in. */
    private fun own(taken: StretchAudio.Stretch) = taken.audio!!.copyOfRange(StretchAudio.LEAD_SAMPLES, taken.audio!!.size)

    @Test fun `a stretch holds half a second from before speech began, and ends at the pause`() {
        val audio = StretchAudio()
        frames(audio, 0, 20_000) // 1.25 s before the detector hears speech
        audio.begin(1_250, heard = true)
        frames(audio, 20_000, 16_000)
        audio.end(2_250, 4_800) // the detector's 300 ms of silence
        frames(audio, 36_000, 8_000) // after the pause: not this stretch

        val taken = audio.take().own!!
        assertEquals(1_250L, taken.startedAt)
        assertEquals(2_250L, taken.endedAt)
        assertEquals(8_000 + 16_000 - 4_800, taken.audio!!.size)
        assertEquals(12_000f, taken.audio!!.first())
        assertEquals(31_199f, taken.audio!!.last())
    }

    @Test fun `a stretch is taken once`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        assertArrayEquals(FloatArray(1_000) { it.toFloat() }, audio.take().own!!.audio, 0f)
        assertNull(audio.take().own)
    }

    // PR #45 round 2 (Hydrogen 1, Sonnet F3).
    @Test fun `stretches wait in order for their transcripts, each with its own audio`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        gap(audio)
        audio.begin(200, heard = true)
        frames(audio, 5_000, 500)
        assertArrayEquals("the first transcript gets the first stretch", FloatArray(1_000) { it.toFloat() }, audio.take().own!!.audio, 0f)
        frames(audio, 5_500, 500)
        audio.end(300, 0)
        assertArrayEquals("the second gets the second, whole", FloatArray(1_000) { 5_000f + it }, own(audio.take().own!!), 0f)
    }

    // PR #45 round 2 (Sonnet F2).
    // T-283 item 2: its first part is kept, to say whether that part is Burooj's; the stretch is marked, so it never passes.
    @Test fun `a stretch longer than the audio kept for it keeps its first part and is marked too long`() {
        val audio = StretchAudio(maxSamples = 10_000)
        audio.begin(0, heard = true)
        frames(audio, 0, 25_000)
        audio.end(1_000, 4_800)
        val taken = audio.take().own!!
        assertTrue(taken.tooLong)
        assertEquals("only what fits, none of it trimmed as the pause", 10_000, taken.audio!!.size)
        assertEquals("the start of it", 9_999f, taken.audio!!.last())
        assertEquals(1_000L, taken.endedAt)
    }

    @Test fun `a stretch that began with the gate shut has no audio, but keeps its place`() {
        val audio = StretchAudio()
        audio.begin(0, heard = false)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        gap(audio)
        audio.begin(200, heard = true)
        frames(audio, 1_000, 1_000)
        audio.end(300, 0)
        assertNull(audio.take().own!!.audio)
        assertEquals(1_000, own(audio.take().own!!).size)
    }

    @Test fun `stretches from before the gate opened again keep their places without their audio`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        audio.begin(200, heard = true)
        frames(audio, 1_000, 500)
        audio.shut()
        frames(audio, 1_500, 500)
        audio.end(300, 0)
        gap(audio)
        audio.begin(400, heard = true)
        frames(audio, 2_000, 1_000)
        audio.end(500, 0)

        assertNull("finished before", audio.take().own!!.audio)
        assertNull("under way when it opened", audio.take().own!!.audio)
        assertArrayEquals("the stretch after", FloatArray(1_000) { 2_000f + it }, own(audio.take().own!!), 0f)
    }

    // PR #45 round 3 (Hydrogen 1).
    @Test fun `a stretch open when the gate shut doesn't stop the next one being captured`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.shut() // the gate shut and opened again; this stretch never ends
        gap(audio)
        audio.begin(400, heard = true)
        frames(audio, 2_000, 1_000)
        audio.end(500, 0)

        assertNull("the stretch from before", audio.take().own!!.audio)
        assertArrayEquals("the next one, whole", FloatArray(1_000) { 2_000f + it }, own(audio.take().own!!), 0f)
    }

    @Test fun `stretches waiting for transcripts that never come keep only a few seconds of audio`() {
        val audio = StretchAudio()
        repeat(12) { i ->
            gap(audio)
            audio.begin(i * 1_000L, heard = true)
            frames(audio, 0, 16_000)
            audio.end(i * 1_000L + 900, 0)
        }
        val kept = generateSequence { audio.take().own }.count { it.audio != null }
        assertTrue("$kept stretches' audio kept", kept <= StretchAudio.MAX_WAITING)
    }

    @Test fun `a transcript is given every stretch still waiting, not only its own`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        gap(audio)
        audio.begin(200, heard = true)
        frames(audio, 1_000, 1_000)
        audio.end(300, 0)

        val pairing = audio.take()
        assertEquals(100L, pairing.own!!.endedAt)
        assertEquals(listOf(300L), pairing.waiting.map { it.endedAt })
    }

    @Test fun `a stretch that has waited past the limit for its transcript is let go`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        gap(audio)
        audio.begin(10_500, heard = true)
        frames(audio, 1_000, 1_000)
        audio.end(10_600, 0)

        assertEquals("the stretch that never got its transcript is gone", 10_600L, audio.take(now = 10_700).own!!.endedAt)
    }

    // T-283 item 1 (Sonnet 2): a transcript that never comes puts every later one a stretch off, and during
    // continuous talk no waiting stretch ever gets old enough to be let go: the slip lasted until a lull.
    // Here Burooj talks on in 5 s stretches; transcripts follow each pause by half a second.
    @Test fun `continuous talk after a missing transcript is paired again within one stretch`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(2_000, 0) // its transcript never comes
        val starts = (0 until 4).map { 2_300L + it * 5_300L }
        val own = starts.map { start ->
            gap(audio)
            audio.begin(start, heard = true)
            frames(audio, 0, 1_000)
            audio.end(start + 5_000, 0)
            audio.take(now = start + 5_500)
        }

        assertEquals("every transcript from the first one on gets its own stretch, and none is left waiting",
            starts.map { it to emptyList<Long>() },
            own.map { it.own!!.startedAt to it.waiting.map { w -> w.startedAt } })
    }

    @Test fun `a transcript that comes in time is not let go`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(2_000, 0)

        assertEquals(0L, audio.take(now = 2_000 + StretchAudio.STALE_MS).own!!.startedAt)
    }

    // T-283 item 3 (whatever is decided): each time stretches are let go, a count is reported, so a slip can be counted
    // on the phone. Only a number: what the stretch said or sounded like never leaves this class.
    @Test fun `stretches let go for want of a transcript are counted when they go`() {
        val gone = mutableListOf<Int>()
        val audio = StretchAudio(onLetGo = { gone += it })
        for (end in listOf(100L, 200L, 10_600L)) {
            gap(audio)
            audio.begin(end - 50, heard = true)
            frames(audio, 0, 1_000)
            audio.end(end, 0)
        }
        assertEquals("nothing is let go yet", emptyList<Int>(), gone)

        audio.take(now = 10_700)

        assertEquals("the two that waited past the limit, in one report", listOf(2), gone)
    }

    @Test fun `a stretch pushed out for want of room is counted too`() {
        val gone = mutableListOf<Int>()
        val audio = StretchAudio(onLetGo = { gone += it })
        repeat(StretchAudio.MAX_PLACES + 1) { i ->
            audio.begin(i * 100L, heard = true)
            frames(audio, 0, 100)
            audio.end(i * 100L + 50, 0)
        }

        assertEquals(listOf(1), gone)
    }

    @Test fun `the call ending keeps nothing`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        audio.end(100, 0)
        audio.begin(200, heard = true)
        frames(audio, 1_000, 1_000)
        audio.clear()
        audio.end(300, 0)

        assertNull(audio.take().own)
    }

    @Test fun `a transcript while its stretch is still open takes that stretch, unjudged`() {
        val audio = StretchAudio()
        audio.begin(0, heard = true)
        frames(audio, 0, 1_000)
        assertNull(audio.take().own)
        audio.end(100, 0)
        audio.begin(200, heard = true)
        frames(audio, 1_000, 1_000)
        audio.end(300, 0)
        assertEquals("the next transcript gets the next stretch, not the old one's end", 300L, audio.take().own!!.endedAt)
    }
}
