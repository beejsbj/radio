package dev.burooj.cockpitradio.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer

/**
 * Smart Turn v3.2 end-of-turn model (pipecat-ai, BSD-2-Clause, `soniqo/Smart-Turn-v3.2-ONNX`,
 * int8, 11.1 MB). Reads the last 8 s of the turn as 16 kHz mono PCM (zero-padded at the front) and
 * returns the probability that the speaker has finished the turn.
 *
 * Uses the app's single ONNX Runtime copy (1.29.0) via its Java API, shared with `:privacy` and
 * `libspeech_android.so`. Always run sequentially after STT finishes the stretch — running two
 * ONNX Runtime sessions concurrently slowed both several-fold on Samsung hardware.
 */
class TurnModel(
    modelFile: File,
) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    private val session =
        try {
            env.createSession(modelFile.absolutePath, options)
        } catch (t: Throwable) {
            options.close()
            throw t
        }
    private val window = FloatArray(WINDOW)

    @Synchronized
    fun completeProbability(
        turn: FloatArray,
        count: Int = turn.size,
    ): Float {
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
        private const val INPUT = "audio"
    }
}

/** Ring buffer holding the last [capacity] samples of the current turn in memory only. */
internal class TurnAudio(
    private val capacity: Int = TurnModel.WINDOW,
) {
    private val ring = FloatArray(capacity)
    private var total = 0L

    @Synchronized
    fun append(
        samples: FloatArray,
        count: Int = samples.size,
    ) {
        for (i in 0 until count) {
            ring[(total % capacity).toInt()] = samples[i]
            total++
        }
    }

    @Synchronized
    fun reset() {
        total = 0L
        ring.fill(0f)
    }

    @Synchronized
    fun snapshot(): FloatArray {
        val n = minOf(total, capacity.toLong()).toInt()
        val out = FloatArray(n)
        val start = total - n
        for (i in 0 until n) out[i] = ring[((start + i) % capacity).toInt()]
        return out
    }
}
