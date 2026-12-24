package dev.burooj.cockpitradio.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random

class EchoCancellerTest {
    private val rate = MicCapture.SAMPLE_RATE

    /** Syllables of shaped noise with gaps, so its level and spectrum move the way speech does. */
    private fun voice(
        seed: Int,
        seconds: Int,
        level: Float,
    ): FloatArray {
        val random = Random(seed)
        var low = 0f
        return FloatArray(seconds * rate) { i ->
            val syllable = (i / (rate / 5) * 7919 + seed * 31) % 5
            low = low * (0.3f + 0.12f * syllable) + random.nextFloat() - 0.5f
            val swell = sin(PI * (i % (rate / 5)) / (rate / 5)).toFloat()
            if (syllable == 4) 0f else low * swell * level
        }
    }

    /** The speaker's sound as the microphone gets it: 100 ms later, with a few reflections. */
    private fun room(played: FloatArray) =
        FloatArray(played.size) { i ->
            var sum = 0f
            for ((delay, gain) in listOf(1600 to 0.5f, 1640 to -0.2f, 1900 to 0.12f, 2300 to 0.05f)) {
                if (i >= delay) sum += played[i - delay] * gain
            }
            sum
        }

    private class Result(
        val removedDb: Double,
        val scores: List<Float>,
    )

    private fun run(
        canceller: EchoCanceller,
        mic: FloatArray,
        played: FloatArray,
        talking: Boolean = true,
    ): Result {
        canceller.restart()
        var before = 0.0
        var after = 0.0
        val scores = mutableListOf<Float>()
        for (at in 0..mic.size - EchoCanceller.BLOCK step EchoCanceller.BLOCK) {
            val block = mic.copyOfRange(at, at + EchoCanceller.BLOCK)
            block.forEach { before += it * it }
            canceller.clean(block, played.copyOfRange(at, at + EchoCanceller.BLOCK), talking)
            block.forEach { after += it * it }
            scores += canceller.talkOver
        }
        return Result(10 * log10(before / after), scores)
    }

    /** Times a reply would fade. */
    private fun fades(scores: List<Float>): Int {
        val gate = TalkOver(OwnVoice().apply { speaking("Hello.") })
        scores.forEach { gate.next(FloatArray(EchoCanceller.BLOCK), it) }
        return gate.fades
    }

    @Test
    fun `Radio's own voice is taken out and never counts as somebody talking`() {
        val played = voice(1, 12, 0.5f)
        val noise = Random(9)
        val mic = room(played).also { for (i in it.indices) it[i] += (noise.nextFloat() - 0.5f) * 0.0005f }
        val canceller = EchoCanceller()
        val first = run(canceller, mic, played)
        assertEquals(0, fades(first.scores), "the very first reply, with nothing learned yet")
        val second = run(canceller, mic, played)
        assertTrue(second.removedDb > 18, "removed ${second.removedDb} dB")
        assertEquals(0, fades(second.scores))
        assertTrue(canceller.trusted)
    }

    @Test
    fun `a voice 25 dB quieter than Radio's is heard over it`() {
        val played = voice(1, 12, 0.5f)
        val noise = Random(9)
        val echo = room(played).also { for (i in it.indices) it[i] += (noise.nextFloat() - 0.5f) * 0.0005f }
        val canceller = EchoCanceller()
        run(canceller, echo, played)
        val person = voice(2, 2, 0.5f * 0.5f * 0.056f)
        val from = 6 * rate
        val mic = echo.copyOf().also { for (i in person.indices) it[from + i] += person[i] }
        val scores = run(canceller, mic, played).scores
        val during = scores.subList(from / 512, (from + person.size) / 512)
        assertTrue(fades(during) > 0)
    }

    @Test
    fun `what it learned carries over to the next run`() {
        val played = voice(1, 12, 0.5f)
        val mic = room(played)
        val first = EchoCanceller()
        run(first, mic, played)
        val start = 2 * rate
        val fresh = run(EchoCanceller(), mic.copyOf(start), played.copyOf(start))
        val again = run(EchoCanceller().apply { load(first.save()) }, mic.copyOf(start), played.copyOf(start))
        assertTrue(again.removedDb > fresh.removedDb + 10, "fresh ${fresh.removedDb}, again ${again.removedDb}")
        EchoCanceller().load(ByteArray(7)) // a damaged file is ignored
    }

    @Test
    fun `an echo that comes too late to be taken out isn't trusted`() {
        val played = voice(1, 12, 0.5f)
        val late = rate * 3 / 10
        val mic = FloatArray(played.size) { i -> if (i >= late) played[i - late] * 0.5f else 0f }
        val canceller = EchoCanceller()
        run(canceller, mic, played)
        assertFalse(canceller.trusted)
    }

    @Test
    fun `with a headset there is no echo, and a voice is trusted`() {
        val noise = Random(9)
        val played = voice(1, 2, 0.5f)
        val canceller = EchoCanceller()
        run(canceller, FloatArray(played.size) { (noise.nextFloat() - 0.5f) * 0.0005f }, played)
        assertTrue(canceller.trusted)
    }

    @Test
    fun `it has something to save only once it has heard Radio speak`() {
        val canceller = EchoCanceller()
        run(canceller, FloatArray(rate), FloatArray(rate))
        assertFalse(canceller.learned)
        val played = voice(1, 3, 0.5f)
        run(canceller, room(played), played)
        assertTrue(canceller.learned)
    }

    /** What the gate makes of Radio's own words, when the echo comes [lateMs] late in a room it doesn't know. */
    private fun ownWords(
        canceller: EchoCanceller,
        lateMs: Int,
    ): Set<TalkOver.Verdict> {
        val own = OwnVoice().apply { speaking("Should I send it now, or wait until Friday?") }
        val gate = TalkOver(own)
        val played = voice(3, 8, 0.5f)
        val late = lateMs * rate / 1_000
        val mic = FloatArray(played.size) { i -> if (i >= late) played[i - late] * 0.5f else 0f }
        val verdicts = mutableSetOf<TalkOver.Verdict>()
        for (at in 0..mic.size - EchoCanceller.BLOCK step EchoCanceller.BLOCK) {
            val block = mic.copyOfRange(at, at + EchoCanceller.BLOCK)
            canceller.clean(block, played.copyOfRange(at, at + EchoCanceller.BLOCK), talking = true)
            gate.next(block, canceller.talkOver, canceller.trusted)
            if (gate.state == TalkOver.State.DECIDING) verdicts += gate.heard("or wait until Friday", false)
        }
        return verdicts
    }

    @Test
    fun `what it learned about one speaker doesn't make it trust another`() {
        val played = voice(1, 12, 0.5f)
        for (lateMs in listOf(250, 300, 500)) {
            for (change in listOf(EchoCanceller::restart, EchoCanceller::newSpeaker)) {
                val canceller = EchoCanceller()
                run(canceller, room(played), played)
                assertTrue(canceller.trusted)
                change(canceller)
                assertEquals(setOf(TalkOver.Verdict.WAIT), ownWords(canceller, lateMs), "$lateMs ms, ${change.name}")
            }
        }
    }

    @Test
    fun `short sounds earn no trust, so a late echo of Radio's words still isn't taken for him`() {
        for (lateMs in listOf(100, 200, 250, 300, 400, 500)) {
            val played = FloatArray(6 * rate)
            for ((at, sound) in listOf(0 to Sound.LISTENING, 2 to Sound.WORKING, 4 to Sound.STILL_WORKING)) {
                val notes = Sounds.notes(sound)
                for (i in 0 until notes.size * 2 / 3) played[at * rate + i] = notes[i * 3 / 2] / 32768f
            }
            val late = lateMs * rate / 1_000
            val mic = FloatArray(played.size) { i -> if (i >= late) played[i - late] * 0.5f else 0f }
            val canceller = EchoCanceller()
            run(canceller, mic, played, talking = false)
            assertFalse(canceller.trusted, "$lateMs ms")
            assertFalse(canceller.learned, "$lateMs ms")
            assertFalse(TalkOver.Verdict.PASS in ownWords(canceller, lateMs), "$lateMs ms")
        }
    }
}
