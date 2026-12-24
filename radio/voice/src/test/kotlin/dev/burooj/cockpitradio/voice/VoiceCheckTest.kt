package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.voice.VoiceCheck.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceCheckTest {
    /** Louder than this is him, quieter is somebody else. */
    private class ByLevel(
        val ready: CompletableDeferred<Unit> = CompletableDeferred(Unit),
    ) : VoicePrinter {
        var prints = 0

        override fun print(speech: FloatArray): FloatArray {
            prints++
            return if (speech.average() > 0.2) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
        }
    }

    private val printer = ByLevel()

    private fun TestScope.check() =
        VoiceCheck(floatArrayOf(1f, 0f), backgroundScope, { testScheduler.currentTime }) { printer.also { it.ready.await() } }

    private fun VoiceCheck.says(
        level: Float,
        frames: Int,
    ) = repeat(frames) { hear(FloatArray(512) { level }) }

    private fun VoiceCheck.stretch(
        level: Float,
        frames: Int,
    ) {
        began()
        says(level, frames)
        paused()
    }

    @Test
    fun `his voice passes and another's doesn't`() =
        runTest {
            val check = check()
            check.stretch(HIS, 30)
            assertEquals(Voice.HIS, check.whose())
            check.says(0f, 20)
            check.stretch(OTHER, 30)
            assertEquals(Voice.OTHER, check.whose())
        }

    @Test
    fun `he is known while still talking, and not looked at again`() =
        runTest {
            val check = check()
            check.began()
            check.says(HIS, 62)
            runCurrent()
            assertFalse(check.knownSoFar())
            check.says(HIS, 1)
            runCurrent()
            assertTrue(check.knownSoFar())
            check.says(HIS, 300)
            check.paused()
            assertEquals(Voice.HIS, check.whose())
            assertEquals(1, printer.prints)
        }

    @Test
    fun `a television that joins in doesn't cost him his words`() =
        runTest {
            val check = check()
            check.began()
            check.says(HIS, 70)
            check.says(OTHER, 200)
            check.paused()
            assertEquals(Voice.HIS, check.whose())
        }

    @Test
    fun `late words never borrow the voice of a later stretch`() =
        runTest {
            val check = check()
            check.stretch(OTHER, 40)
            check.says(0f, 20)
            check.stretch(HIS, 40)
            assertEquals(Voice.OTHER, check.whose(), "the television's words, while his are waiting")
            assertEquals(Voice.HIS, check.whose())
        }

    @Test
    fun `when recognition is behind, each voice still goes with its own words`() =
        runTest {
            for (voices in listOf(listOf(HIS, OTHER, HIS), listOf(OTHER, HIS, OTHER))) {
                val check = check()
                // Every start comes at once, but an end only when recognition gets to that stretch.
                for (level in voices) {
                    check.says(0f, 20)
                    check.began()
                    check.says(level, 40)
                }
                check.says(0f, 20)
                for (level in voices) {
                    check.paused()
                    assertEquals(if (level == HIS) Voice.HIS else Voice.OTHER, check.whose(), "$level of $voices")
                }
            }
        }

    @Test
    fun `a stretch that recognition forgot doesn't put the next ones out of step for long`() =
        runTest {
            val check = check()
            check.began()
            check.says(OTHER, 40)
            check.says(0f, 20)
            check.stretch(OTHER, 40)
            check.whose()
            advanceTimeBy(6_000)
            check.says(0f, 20)
            check.stretch(HIS, 40)
            assertEquals(Voice.HIS, check.whose())
        }

    @Test
    fun `words that never came don't put the next ones out of step for long`() =
        runTest {
            val check = check()
            check.stretch(OTHER, 40)
            advanceTimeBy(6_000)
            check.says(0f, 20)
            check.stretch(HIS, 40)
            assertEquals(Voice.HIS, check.whose())
        }

    @Test
    fun `too little to go by, or no answer in time, is unsure`() =
        runTest {
            val check = check()
            check.says(0f, 20)
            check.stretch(OTHER, 3)
            assertEquals(Voice.UNSURE, check.whose())

            val stuck = VoiceCheck(floatArrayOf(1f, 0f), backgroundScope, { testScheduler.currentTime }) { CompletableDeferred<VoicePrinter>().await() }
            stuck.stretch(OTHER, 40)
            val whose = async { stuck.whose() }
            advanceTimeBy(1_600)
            assertEquals(Voice.UNSURE, whose.await())
        }

    @Test
    fun `short words need less likeness than long ones`() {
        assertEquals(Voice.HIS, VoiceCheck.judged(0.22f, 12_000))
        assertEquals(Voice.OTHER, VoiceCheck.judged(0.22f, 32_000))
        assertEquals(Voice.OTHER, VoiceCheck.judged(0.05f, 4_000))
        assertEquals(Voice.HIS, VoiceCheck.judged(0.4f, 90_000))
    }

    @Test
    fun `his voice print survives a restart, and a damaged one is no print`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "his-voice")
        val print = FloatArray(HisVoice.SIZE) { it / 1_000f }
        HisVoice(file).learn(print)
        assertEquals(print.toList(), HisVoice(file).print?.toList())
        file.writeText(file.readText().take(200))
        assertFalse(HisVoice(file).known.value)
        HisVoice(file).forget()
        assertFalse(file.exists())
    }

    private companion object {
        const val HIS = 0.4f
        const val OTHER = 0.1f
    }
}
