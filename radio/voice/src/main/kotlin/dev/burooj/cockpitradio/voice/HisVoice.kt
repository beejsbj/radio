package dev.burooj.cockpitradio.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.log10
import kotlin.math.sqrt

/** Turns speech into a voice print: numbers that are close together for one person and far apart for two. */
interface VoicePrinter : AutoCloseable {
    /** A print of length 1. */
    fun print(speech: FloatArray): FloatArray

    override fun close() = Unit
}

/**
 * CAM++ from 3D-Speaker (Apache-2.0, 30 MB, trained on VoxCeleb).
 *
 * Chosen over the ReDimNet2-B6 that old Radio used: that one always works through six seconds of sound, and took over
 * ten times as long on a computer. Which of the two tells voices apart better was not measured.
 */
class VoicePrintModel(
    modelFile: File,
) : VoicePrinter {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(THREADS) }
    private val session =
        try {
            env.createSession(modelFile.absolutePath, options)
        } catch (t: Throwable) {
            options.close()
            throw t
        }
    private val spectrum = VoiceSpectrum()

    @Synchronized
    override fun print(speech: FloatArray): FloatArray {
        val features = spectrum.of(speech)
        check(features.isNotEmpty()) { "too short" }
        val shape = longArrayOf(1, features.size.toLong() / VoiceSpectrum.BANDS, VoiceSpectrum.BANDS.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).use { input ->
            session.run(mapOf("x" to input)).use { result ->
                @Suppress("UNCHECKED_CAST")
                return VoicePrints.unit((result[0].value as Array<FloatArray>)[0])
            }
        }
    }

    @Synchronized
    override fun close() {
        session.close()
        options.close()
    }

    private companion object {
        const val THREADS = 2
    }
}

/** Arithmetic on voice prints, and what they are made from. */
object VoicePrints {
    fun unit(v: FloatArray): FloatArray {
        val length = sqrt(v.sumOf { it * it.toDouble() }).toFloat()
        check(length.isFinite() && length > 1e-6f) { "no voice print" }
        return FloatArray(v.size) { v[it] / length }
    }

    /** 1 for the same voice, about 0 for two that have nothing in common. */
    fun closeness(
        a: FloatArray,
        b: FloatArray,
    ): Float = a.indices.sumOf { a[it] * b[it].toDouble() }.toFloat()

    /** [sound] without its pauses: only frames within 25 dB of its loud ones. */
    fun speechOnly(sound: FloatArray): FloatArray {
        val size = MicCapture.FRAME_SIZE
        val frames = sound.size / size
        if (frames == 0) return FloatArray(0)
        val levels =
            DoubleArray(frames) { f ->
                10 * log10((f * size until (f + 1) * size).sumOf { sound[it] * sound[it].toDouble() } / size + 1e-12)
            }
        val least = maxOf(FLOOR_DB, levels.sorted()[((frames - 1) * 0.9).toInt()] - RANGE_DB)
        val kept = (0 until frames).filter { levels[it] >= least }
        return FloatArray(kept.size * size) { sound[kept[it / size] * size + it % size] }
    }

    private const val FLOOR_DB = -55.0
    private const val RANGE_DB = 25.0
}

/**
 * Burooj's voice, once he has taught it to Radio: a voice print kept on the phone, never a recording.
 *
 * Without one, Radio listens to anybody.
 */
class HisVoice(
    private val file: File,
) {
    @Volatile
    var print: FloatArray? = read()
        private set

    private val _known = MutableStateFlow(print != null)
    val known: StateFlow<Boolean> = _known.asStateFlow()

    @Synchronized
    fun learn(print: FloatArray) {
        file.parentFile?.mkdirs()
        val fresh = File(file.path + ".new")
        fresh.writeText((listOf(MODEL) + print.map { it.toString() }).joinToString("\n"))
        check(fresh.renameTo(file)) { "couldn't save" }
        this.print = print
        _known.value = true
    }

    @Synchronized
    fun forget() {
        file.delete()
        print = null
        _known.value = false
    }

    private fun read(): FloatArray? =
        runCatching {
            if (!file.isFile) return null
            val lines = file.readLines()
            check(lines.first() == MODEL) { "from another model" }
            lines.drop(1).map { it.toFloat() }.toFloatArray().also { check(it.size == SIZE) { "damaged" } }
        }.onFailure { Log.w("RadioHisVoice", "voice print unusable: ${it.message}") }.getOrNull()

    companion object {
        /** Prints from different models can't be compared. */
        private const val MODEL = "CAM++ 98daf9bc"
        const val SIZE = 512
    }
}
