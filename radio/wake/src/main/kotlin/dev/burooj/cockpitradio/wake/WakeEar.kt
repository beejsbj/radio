package dev.burooj.cockpitradio.wake

import android.util.Log
import audio.soniqo.speech.KeywordDetection
import audio.soniqo.speech.KeywordPhrase
import audio.soniqo.speech.KeywordSpotter
import dev.burooj.cockpitradio.voice.AudioCaptureSource
import dev.burooj.cockpitradio.voice.MicCapture
import dev.burooj.cockpitradio.voice.MicLease
import dev.burooj.cockpitradio.voice.MicOwner
import dev.burooj.cockpitradio.voice.MicrophoneOwnershipCoordinator
import dev.burooj.cockpitradio.voice.OwnVoice
import dev.burooj.cockpitradio.voice.SpeechLevel
import dev.burooj.cockpitradio.voice.WarmMic
import kotlin.concurrent.thread

/**
 * Listens for Radio's names on its own thread. Sound is looked at and dropped, except what follows a name: that goes to
 * the conversation, together with the open microphone.
 *
 * @param openSpotter loads the model with these phrases.
 */
class WakeEar(
    private val microphone: MicrophoneOwnershipCoordinator,
    private val ownVoice: OwnVoice,
    private val openSpotter: (List<KeywordPhrase>) -> KeywordSpotter,
    private val captureSource: AudioCaptureSource = MicCapture,
    private val nanos: () -> Long = System::nanoTime,
) {
    sealed interface End {
        /** [stop] was called, or a conversation has the microphone. */
        data object Stopped : End

        /** Another app has the microphone, or it gave out. */
        data class Failed(
            val why: String,
        ) : End
    }

    private class Run(
        val phrases: WakePhrases.Spelled,
        val onWoken: (WakeName) -> Unit,
        val onHearing: () -> Unit,
    ) {
        @Volatile
        var stopped = false

        /** Also takes back the offer of the microphone. */
        @Volatile
        var cancelled = false
    }

    private var run: Run? = null

    /**
     * Starts listening for [phrases], in place of any others. Both calls come from the listening thread.
     *
     * @param onWoken a name was heard. The microphone is on offer to whoever starts listening within [OFFER_MS].
     * @param onEnd listening is over. Comes once, last.
     * @param onHearing the microphone really works: a few seconds of sound have come from it. Comes at most once.
     */
    @Synchronized
    fun start(
        phrases: WakePhrases.Spelled,
        onWoken: (WakeName) -> Unit,
        onEnd: (End) -> Unit,
        onHearing: () -> Unit = {},
    ) {
        stop()
        val mine = Run(phrases, onWoken, onHearing)
        run = mine
        thread(name = "radio-wake", isDaemon = true) {
            val end =
                try {
                    listen(mine)
                } catch (e: Exception) {
                    End.Failed(e.javaClass.simpleName)
                }
            onEnd(end)
        }
    }

    /** Stops listening. If a name was just heard, the microphone stays on offer to the conversation that is starting. */
    @Synchronized
    fun stop() {
        run?.stopped = true
    }

    /** Stops listening, and lets go of the microphone even if a name was just heard: he turned it off. */
    @Synchronized
    fun cancel() {
        run?.cancelled = true
        stop()
    }

    private fun listen(mine: Run): End {
        val lease = waitForLease(mine) ?: return if (mine.stopped) End.Stopped else End.Failed("microphone in use")
        var handedOver = false
        try {
            openSpotter(mine.phrases.phrases).use { spotter ->
                val session = captureSource.open() ?: return End.Failed("microphone unavailable")
                try {
                    val heard = hear(mine, spotter, session::read) ?: return End.Stopped
                    val warm = WarmMic(lease, session, heard.framesRead)
                    heard.after.forEach(warm::add)
                    microphone.offerWarm(warm)
                    mine.onWoken(heard.name)
                    val until = nanos() + OFFER_MS * 1_000_000
                    while (!mine.cancelled && nanos() < until && warm.read(MicCapture.FRAME_SIZE)) Unit
                    handedOver = !microphone.withdrawWarm(warm)
                    return End.Stopped
                } finally {
                    if (!handedOver) session.close()
                }
            }
        } finally {
            // Once taken over, the lease is the conversation's.
            if (!handedOver) microphone.release(lease)
        }
    }

    /** The one before may still be letting go of the microphone. */
    private fun waitForLease(mine: Run): MicLease? {
        repeat(LEASE_TRIES) {
            if (mine.stopped) return null
            microphone.tryAcquire(MicOwner.WAKE)?.let { return it }
            Thread.sleep(LEASE_WAIT_MS)
        }
        return null
    }

    private class Heard(
        val name: WakeName,
        val after: List<ShortArray>,
        val framesRead: Long,
    )

    private fun hear(
        mine: Run,
        spotter: KeywordSpotter,
        read: (ShortArray) -> Int,
    ): Heard? {
        val level = SpeechLevel()
        val recent = ArrayDeque<ShortArray>()
        var framesRead = 0L
        var listeningToOthers = true
        var silentFrames = 0
        var soundFrames = 0
        while (!mine.stopped && !microphone.voiceSessionActive.value) {
            val frame = ShortArray(MicCapture.FRAME_SIZE)
            val count = read(frame)
            check(count >= 0) { "microphone stopped" }
            if (count == 0) continue
            framesRead += count
            // Android gives a refused microphone pure silence instead of an error.
            silentFrames = if (frame.all { it == 0.toShort() }) silentFrames + 1 else 0
            check(silentFrames < REFUSED_FRAMES) { "microphone silenced" }
            if (silentFrames == 0 && ++soundFrames == HEARING_FRAMES) mine.onHearing()

            if (ownVoice.audible()) {
                // Radio may say its own name.
                if (listeningToOthers) spotter.reset()
                listeningToOthers = false
                recent.clear()
                continue
            }
            listeningToOthers = true
            recent.addLast(frame.copyOf(count))
            if (recent.size > KEPT_FRAMES) recent.removeFirst()
            val sound = FloatArray(count) { frame[it] / 32768f }
            level.raise(sound)
            val hit = spotter.pushAudio(sound).firstOrNull() ?: continue
            val name = mine.phrases.nameOf(hit.phrase) ?: continue
            return Heard(name, soundAfter(hit, recent), framesRead)
        }
        return null
    }

    companion object {
        private const val TAG = "RadioWakeEar"

        /** How long the microphone stays open for a conversation that is starting. The speech models take seconds to load. */
        const val OFFER_MS = 12_000L
        private const val LEASE_TRIES = 40
        private const val LEASE_WAIT_MS = 50L

        /** Two seconds back. */
        private const val KEPT_FRAMES = 63
        private const val REFUSED_FRAMES = 300
        private const val HEARING_FRAMES = 100

        /** The model places a word's last piece at about its last sound; a little more is the end of that sound. */
        private const val PHRASE_TAIL_S = 0.1
        private const val TOKEN_FRAME_S = 0.04

        /** What was said after the wake phrase, up to now, from the last frames given to the spotter. */
        internal fun soundAfter(
            hit: KeywordDetection,
            recent: Collection<ShortArray>,
        ): List<ShortArray> {
            val sinceS = hit.audioEndSeconds - (hit.tokenFrames.lastOrNull() ?: return emptyList()) * TOKEN_FRAME_S - PHRASE_TAIL_S
            Log.i(TAG, "heard a name ${(sinceS * 1_000).toInt()} ms after its end")
            val samples = (sinceS * MicCapture.SAMPLE_RATE).toInt().coerceAtLeast(0)
            // Whole microphone frames, so speech detection and echo cancelling get the size they expect.
            return recent.toList().takeLast((samples + MicCapture.FRAME_SIZE - 1) / MicCapture.FRAME_SIZE)
        }
    }
}
