package dev.burooj.cockpitradio.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Where the voice-print model comes from. A fake stands in for it in tests. */
interface VoicePrintSource {
    /** Bytes still to download, and whether that would use mobile or other metered data. */
    fun missing(): Pair<Long, Boolean>

    suspend fun fetch(onPercent: (Int) -> Unit)

    /** Loads the model, which must be on the phone. */
    fun open(): VoicePrinter
}

/** Downloads the model once, from a fixed version of it whose hash is known. */
class PhoneVoicePrintSource(
    private val context: Context,
    private val network: ModelPlatform = DeviceModelPlatform(),
) : VoicePrintSource {
    private val file = File(context.noBackupFilesDir, "voice-print-model.onnx")

    override fun missing(): Pair<Long, Boolean> =
        if (file.isFile) 0L to false else BYTES to (network.network(context) != ModelNetwork.Unmetered)

    override suspend fun fetch(onPercent: (Int) -> Unit) {
        val part = File(file.path + ".part")
        val hash = MessageDigest.getInstance("SHA-256")
        val connection = URL(ADDRESS).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        try {
            connection.inputStream.use { from ->
                part.outputStream().use { to ->
                    val buffer = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = from.read(buffer)
                        if (count < 0) break
                        to.write(buffer, 0, count)
                        hash.update(buffer, 0, count)
                        done += count
                        onPercent((done * 100 / BYTES).toInt().coerceAtMost(100))
                    }
                }
            }
            check(hash.digest().joinToString("") { "%02x".format(it) } == SHA_256) { "not the expected model" }
            check(part.renameTo(file)) { "couldn't keep the model" }
        } finally {
            part.delete()
            connection.disconnect()
        }
    }

    override fun open(): VoicePrinter = VoicePrintModel(file)

    private companion object {
        const val ADDRESS =
            "https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/7829dca2f727a909e19d85983779c16db91a8f98/" +
                "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx"
        const val SHA_256 = "98daf9bcf1c8abf3db374fec4c27a5eda7c58705bb3f180d057b085a72a88bb5"
        const val BYTES = 29_596_979L
        const val TIMEOUT_MS = 30_000
    }
}

/**
 * Teaches Radio his voice: he reads [PASSAGE] aloud, and what is kept is a voice print. The recording is only ever in
 * memory. It goes through the same microphone settings and level as his words in a conversation, so the two compare.
 */
class VoiceEnrolment(
    private val hisVoice: HisVoice,
    private val source: VoicePrintSource,
    private val scope: CoroutineScope,
    private val microphone: MicrophoneOwnershipCoordinator = MicrophoneOwnership,
    private val captureSource: AudioCaptureSource = MicCapture,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    sealed interface Step {
        data object Idle : Step

        /** The model is large and the network metered. [begin] again with `allowMetered` to go ahead. */
        data class AskDownload(
            val megabytes: Long,
        ) : Step

        data class Downloading(
            val percent: Int,
        ) : Step

        /** Reading. [done] runs from 0 to 1 as enough speech comes in. */
        data class Reading(
            val done: Float,
        ) : Step

        data object Working : Step

        data class Failed(
            val message: String,
        ) : Step
    }

    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step: StateFlow<Step> = _step.asStateFlow()
    private var job: Job? = null

    /** Fetches the model if needed, then listens until it has heard enough of him. */
    fun begin(allowMetered: Boolean = false) {
        if (job?.isActive == true) return
        job =
            scope.launch(ioDispatcher) {
                try {
                    val (bytes, metered) = source.missing()
                    if (bytes > 0 && metered && !allowMetered) {
                        _step.value = Step.AskDownload((bytes + 999_999) / 1_000_000)
                        return@launch
                    }
                    if (bytes > 0) {
                        _step.value = Step.Downloading(0)
                        source.fetch { _step.value = Step.Downloading(it) }
                    }
                    _step.value = Step.Reading(0f)
                    val speech = VoicePrints.speechOnly(listen())
                    _step.value = Step.Working
                    learn(speech)
                    _step.value = Step.Idle
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NotLearned) {
                    _step.value = Step.Failed(e.message.orEmpty())
                } catch (e: Exception) {
                    Log.w(TAG, "enrolment failed: ${e.javaClass.simpleName}")
                    _step.value = Step.Failed("That didn't work. Check the connection and try again.")
                }
            }
    }

    fun cancel() {
        job?.cancel()
        _step.value = Step.Idle
    }

    private class NotLearned(
        why: String,
    ) : Exception(why)

    private suspend fun listen(): FloatArray {
        val reservation = microphone.beginVoiceSession()
        try {
            withTimeoutOrNull(WAKE_RELEASE_MS) { microphone.awaitWakeRelease() }
            val lease = microphone.tryAcquire(MicOwner.VOICE_CAPTURE) ?: throw NotLearned("Radio is already listening. Stop that first.")
            try {
                val session = captureSource.open() ?: throw NotLearned("The microphone is unavailable right now.")
                session.use { return read(it) }
            } finally {
                microphone.release(lease)
            }
        } finally {
            microphone.endVoiceSession(reservation)
        }
    }

    private suspend fun read(session: AudioCaptureSession): FloatArray {
        val all = FloatArray(LONGEST_S * MicCapture.SAMPLE_RATE)
        var count = 0
        val level = SpeechLevel()
        val frame = ShortArray(MicCapture.FRAME_SIZE)
        var frames = 0
        while (count + frame.size <= all.size) {
            currentCoroutineContext().ensureActive()
            val got = session.read(frame)
            if (got < 0) throw NotLearned("The microphone stopped. Try again.")
            val sound = FloatArray(got) { frame[it] / 32768f }
            level.raise(sound)
            sound.copyInto(all, count)
            count += got
            // About twice a second.
            if (++frames % 16 != 0) continue
            val speech = VoicePrints.speechOnly(all.copyOf(count)).size
            _step.value = Step.Reading((speech.toFloat() / ENOUGH_SPEECH).coerceAtMost(1f))
            if (speech >= ENOUGH_SPEECH) break
        }
        return all.copyOf(count).also { all.fill(0f) }
    }

    private fun learn(speech: FloatArray) {
        if (speech.size < LEAST_SPEECH) throw NotLearned("Radio didn't hear enough. Read the whole passage, a little closer to the phone.")
        val pieces = speech.size / PIECE
        val prints =
            source.open().use { model ->
                (0 until pieces).map { model.print(speech.copyOfRange(it * speech.size / pieces, (it + 1) * speech.size / pieces)) }
            }
        val mean = VoicePrints.unit(FloatArray(prints[0].size) { i -> prints.sumOf { it[i].toDouble() }.toFloat() })
        val worst = prints.minOf { VoicePrints.closeness(it, mean) }
        Log.i(TAG, "learned from %.1f s, pieces %d, least alike %.2f".format(speech.size / 16_000f, pieces, worst))
        // Somebody else in the recording would make a print of neither.
        if (worst < ALIKE) throw NotLearned("Not all of that sounded like one person. Try again somewhere quieter.")
        hisVoice.learn(mean)
    }

    companion object {
        private const val TAG = "RadioVoiceEnrolment"
        private const val WAKE_RELEASE_MS = 2_000L

        /** About twenty seconds aloud. */
        const val PASSAGE =
            "The radio on my desk talks to the bots I work with. When I call one by name it listens, and when I turn to " +
                "someone in the room it lets them be. This is my voice, reading slowly and clearly, so the radio knows it's me. " +
                "Tomorrow it may rain, so I'll take the early train and bring an umbrella."

        private const val LONGEST_S = 45
        private const val ENOUGH_SPEECH = 15 * MicCapture.SAMPLE_RATE
        private const val LEAST_SPEECH = 9 * MicCapture.SAMPLE_RATE
        private const val PIECE = 3 * MicCapture.SAMPLE_RATE
        private const val ALIKE = 0.5f
    }
}
