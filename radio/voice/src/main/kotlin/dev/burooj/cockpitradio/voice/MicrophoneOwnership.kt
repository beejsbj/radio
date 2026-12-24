package dev.burooj.cockpitradio.voice

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID

/** Process-wide claimants for Android's microphone. */
enum class MicOwner {
    WAKE,
    VOICE_CAPTURE,
    BARGE_IN,
    DIAGNOSTICS,
}

/** Opaque proof of microphone ownership returned by [MicrophoneOwnership.tryAcquire]. */
class MicLease internal constructor(
    val owner: MicOwner,
    internal val token: String,
)

/**
 * An open microphone and what it has heard since the wake phrase, passed from wake listening to the conversation.
 *
 * Wake listening calls [read] in a loop until it returns false; then the microphone is no longer its own.
 */
class WarmMic(
    val lease: MicLease,
    private val session: AudioCaptureSession,
    private var framesRead: Long,
) {
    private val early = ArrayDeque<ShortArray>()

    /** Set before waiting for the lock, so a reader lets go after the frame it is reading. */
    @Volatile
    private var taken = false

    /** Sound from before now that belongs to what he is saying. */
    @Synchronized
    fun add(samples: ShortArray) {
        early.addLast(samples)
    }

    /** Reads one frame of [size] into store. False once somebody took the microphone, or it failed. */
    @Synchronized
    fun read(size: Int): Boolean {
        if (taken) return false
        val frame = ShortArray(size)
        val count = session.read(frame)
        if (count < 0) return false
        framesRead += count
        if (count > 0) early.addLast(frame.copyOf(count))
        return true
    }

    /** Reads give what was stored first, then the microphone itself, without a gap. Waits for at most one frame. */
    internal fun take(): AudioCaptureSession {
        taken = true
        val start = synchronized(this) { framesRead - early.sumOf { it.size } }
        return object : AudioCaptureSession {
            override fun read(buffer: ShortArray): Int {
                val frame = early.removeFirstOrNull() ?: return session.read(buffer)
                frame.copyInto(buffer)
                return frame.size
            }

            override fun capturedAtNanos(frame: Long): Long? = session.capturedAtNanos(start + frame)

            override fun close() = session.close()
        }
    }
}

/**
 * Single process-wide owner for every microphone (`AudioRecord`) path so wake listening,
 * foreground voice capture, barge-in monitoring, and diagnostics never compete.
 *
 * Ported from hermes-relay's `wake/MicrophoneOwnershipCoordinator.kt`.
 * Voice sessions reserve the microphone against wake acquisition even between utterances,
 * while the lease itself tracks whichever reader currently holds `AudioRecord`.
 */
open class MicrophoneOwnershipCoordinator {
    private val lock = Any()
    private var activeLease: MicLease? = null
    private val _owner = MutableStateFlow<MicOwner?>(null)
    val owner: StateFlow<MicOwner?> = _owner.asStateFlow()

    private val voiceSessions = mutableSetOf<Any>()
    private val _voiceSessionActive = MutableStateFlow(false)
    val voiceSessionActive: StateFlow<Boolean> = _voiceSessionActive.asStateFlow()

    /** Marks a voice session as active so [MicOwner.WAKE] cannot acquire the mic between turns. */
    fun beginVoiceSession(): Any =
        synchronized(lock) {
            Any().also {
                voiceSessions.add(it)
                _voiceSessionActive.value = true
            }
        }

    /** Ends a voice session, optionally holding the reservation until [microphoneRelease] finishes. */
    fun endVoiceSession(
        session: Any,
        microphoneRelease: Job? = null,
    ) {
        if (microphoneRelease != null && !microphoneRelease.isCompleted) {
            microphoneRelease.invokeOnCompletion { endVoiceSession(session) }
            return
        }
        synchronized(lock) {
            voiceSessions.remove(session)
            _voiceSessionActive.value = voiceSessions.isNotEmpty()
        }
    }

    /** Suspends until any wake reader finishes closing `AudioRecord` / native teardown and releases its lease. */
    suspend fun awaitWakeRelease() {
        owner.first { it != MicOwner.WAKE }
    }

    /** Attempts to claim exclusive microphone ownership; returns null if already held or reserved. */
    fun tryAcquire(owner: MicOwner): MicLease? =
        synchronized(lock) {
            if (activeLease != null) return null
            if (owner == MicOwner.WAKE && voiceSessions.isNotEmpty()) return null
            MicLease(owner, UUID.randomUUID().toString()).also {
                activeLease = it
                _owner.value = owner
            }
        }

    private var warm: WarmMic? = null

    /**
     * Wake listening heard its name, and offers its open microphone, so nothing said straight after is lost while the
     * conversation starts. It stays the owner until [takeWarm] or [withdrawWarm].
     */
    fun offerWarm(mic: WarmMic): Unit = synchronized(lock) { warm = mic }

    /** Nobody wanted it. False when it has just been taken. */
    fun withdrawWarm(mic: WarmMic): Boolean =
        synchronized(lock) {
            if (warm !== mic) return false
            warm = null
            true
        }

    /** Takes over the offered microphone, with a new lease, or null when there is none. */
    fun takeWarm(owner: MicOwner): Pair<MicLease, AudioCaptureSession>? =
        synchronized(lock) {
            val mic = warm ?: return null
            warm = null
            if (activeLease?.token != mic.lease.token) return null
            val lease = MicLease(owner, UUID.randomUUID().toString())
            activeLease = lease
            _owner.value = owner
            lease to mic.take()
        }

    /** Releases [lease] only if it is still the active lease. */
    fun release(lease: MicLease): Boolean =
        synchronized(lock) {
            if (activeLease?.token != lease.token) return false
            activeLease = null
            _owner.value = null
            true
        }

    internal fun resetForTest() =
        synchronized(lock) {
            activeLease = null
            _owner.value = null
            voiceSessions.clear()
            warm = null
            _voiceSessionActive.value = false
        }
}

/** Shared singleton coordinator used across Radio's voice and wake modules. */
object MicrophoneOwnership : MicrophoneOwnershipCoordinator()
