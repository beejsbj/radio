package dev.burooj.cockpitradio.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer

/**
 * The turn model (spec: Audio front): Smart Turn v3.2, which says from how Burooj's speech sounds
 * (pace, pitch, trailing off) whether he has finished his turn, rather than from a silence timer.
 *
 * The model is pipecat-ai's Smart Turn v3.2 (BSD-2-Clause), in soniqo's audio-in ONNX export
 * (`soniqo/Smart-Turn-v3.2-ONNX`, int8, 11.1 MB) that soniqo's [audio.soniqo.speech.ModelManager]
 * downloads beside the other speech models. It reads the last 8 s of the turn as 16 kHz mono PCM,
 * zero-padded at the front, and returns the probability that the turn is complete.
 *
 * It runs on ONNX Runtime's Java API (`com.microsoft.onnxruntime:onnxruntime-android`), the same
 * ONNX Runtime 1.27.0 that soniqo's native speech library loads, so the app carries one copy of it.
 * soniqo's pipeline can run Smart Turn itself, but then it decides the end of the turn inside
 * native code; Radio's call engine makes that decision (T-213), so it needs the verdict.
 */
class TurnModel(modelFile: File) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    // The options are TurnModel's to free: close() does, and so does this, if the session can't be made (a bad model file).
    private val session = try {
        env.createSession(modelFile.absolutePath, options)
    } catch (t: Throwable) {
        options.close()
        throw t
    }
    private val window = FloatArray(WINDOW)

    /** The probability that the turn whose audio is [turn] (oldest first) is complete. */
    @Synchronized
    fun completeProbability(turn: FloatArray, count: Int = turn.size): Float {
        val n = minOf(count, WINDOW)
        window.fill(0f, 0, WINDOW - n)
        System.arraycopy(turn, count - n, window, WINDOW - n, n)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, WINDOW.toLong())).use { input ->
            session.run(mapOf(INPUT to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val out = result[0].value as Array<FloatArray>
                return out[0][0]
            }
        }
    }

    @Synchronized
    override fun close() {
        session.close()
        options.close()
    }

    companion object {
        const val FILE = "smart-turn-v3.2-int8.onnx"
        const val SAMPLE_RATE = 16_000
        const val WINDOW = 8 * SAMPLE_RATE
        const val THRESHOLD = 0.5f
        private const val INPUT = "audio"
    }
}
