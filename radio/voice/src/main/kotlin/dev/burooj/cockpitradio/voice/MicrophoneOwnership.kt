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
            _voiceSessionActive.value = false
        }
}

/** Shared singleton coordinator used across Radio's voice and wake modules. */
object MicrophoneOwnership : MicrophoneOwnershipCoordinator()
