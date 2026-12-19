package dev.burooj.cockpitradio.cues

import audio.soniqo.speech.SpeechSynthesisResult
import audio.soniqo.speech.TtsModel
import dev.burooj.cockpitradio.calling.LiveProtocol
import dev.burooj.cockpitradio.voice.VoiceEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CueLibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private val rate = LiveProtocol.SAMPLE_RATE

    @Test fun aRequiredReadingWaitsForOneCueInsteadOfTheBatch() = runBlocking {
        val cache = CueCache(temp.newFolder("cues"))
        val specs = CueCatalog.specs(emptyList()).take(7)
        var elapsed = 0
        var reading: Job? = null
        val starts = mutableListOf<Int>()
        val rendered = CueLibrary.renderMissing(cache, specs, "") { text, _ ->
            if (text == specs.first().text) {
                // Request the reading inside the first cue. No sleeps or real synthesis.
                reading = launch(start = CoroutineStart.UNDISPATCHED) {
                    CueLibrary.renderReadySpeech(VoiceEngine.Kokoro, "", "Pass that to Otto?", rate,
                        { temp.root.absolutePath }) { _, _, _ ->
                        starts.add(elapsed)
                        SpeechSynthesisResult(rate, byteArrayOf(1, 2))
                    }
                }
            }
            elapsed += 7_500
            Clip(rate, ShortArray(2_400) { 4_000 })
        }
        checkNotNull(reading).join()
        assertEquals(7, rendered.outcome.rendered.size)
        assertEquals(52_500, elapsed)
        assertEquals(listOf(7_500), starts)
    }

    @Test fun `Live questions and reports need only the prepared Supertonic models`() = runBlocking {
        File(temp.newFolder("voice_styles"), "M3.json").writeText("{}")
        val ramp = ByteBuffer.allocate(441 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(441) { ramp.putShort((it - 220).toShort()) }

        for ((text, requested, expected) in listOf(
            Triple("Pass this to Otto?", "af_heart", ""), // Kokoro preset, use Supertonic's default
            Triple("Otto reported all clear.", "M3", "M3"),
        )) {
            val pcm = CueLibrary.renderReadySpeech(
                VoiceEngine.Supertonic, requested, text, rate,
                readyModelDir = { if (it == VoiceEngine.Supertonic) temp.root.absolutePath else null },
            ) { config, words, voice ->
                assertEquals(temp.root.absolutePath, config.modelDir)
                assertEquals(TtsModel.SUPERTONIC, config.ttsModel)
                assertEquals(text, words)
                assertEquals(expected, voice)
                SpeechSynthesisResult(44_100, ramp.array())
            }

            assertNotNull("Supertonic alone must be enough for Live", pcm)
            val samples = Wav.fromPcm16(rate, pcm!!).samples
            assertEquals("10 ms at the Live playback rate", 240, samples.size)
            assertEquals(-220, samples.first().toInt())
            assertEquals(219, samples.last().toInt())
        }
    }

    @Test fun `Kokoro keeps its cue voice and the original Live rate samples`() = runBlocking {
        File(temp.newFolder("voices"), "af_heart.bin").writeBytes(ByteArray(1024))
        val original = byteArrayOf(1, 2, 3, 4)
        val pcm = CueLibrary.renderReadySpeech(
            VoiceEngine.Kokoro, "af_heart", "All clear.", rate, { temp.root.absolutePath },
        ) { config, _, voice ->
            assertEquals(TtsModel.KOKORO_SHORT_TURN, config.ttsModel)
            assertEquals("af_heart", voice)
            SpeechSynthesisResult(rate, original)
        }
        assertArrayEquals(original, pcm)
    }

    @Test fun `a missing model or silent speech cannot count as a spoken question`() = runBlocking {
        assertNull(CueLibrary.renderReadySpeech(VoiceEngine.Supertonic, "", "Pass it on?", rate, { null }) { _, _, _ ->
            error("no synthesis before preparation")
        })
        assertNull(CueLibrary.renderReadySpeech(VoiceEngine.Supertonic, "", "Pass it on?", rate, { temp.root.absolutePath }) { _, _, _ ->
            SpeechSynthesisResult(44_100, ByteArray(882))
        })
    }
}
