package dev.burooj.cockpitradio.calling

import android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioManager.MODE_NORMAL

/**
 * The slice of AudioManager a call uses, held in memory and shaped like AudioService (T-273, PR #55
 * review): Radio's own mode request is kept apart from a phone call's, as AudioService keeps one request
 * per app. A phone call's mode wins while it lasts; Radio's `setMode(NORMAL)` removes only Radio's
 * request; when the phone call ends, the mode falls back to Radio's request. Every change of the
 * resulting mode is reported, as Android does.
 */
class FakeCallAudio : CallAudioDevices {
    val modeWatchers = mutableListOf<(Int) -> Unit>()
    val outputWatchers = mutableListOf<() -> Unit>()
    /** Every watcher ever registered, closed or not: a test delivers a late event through these. */
    val everModeWatchers = mutableListOf<(Int) -> Unit>()
    val everOutputWatchers = mutableListOf<() -> Unit>()
    var routed: CallOutput? = null
    var outputs = listOf(CallOutput(1, TYPE_BUILTIN_EARPIECE), CallOutput(2, TYPE_BUILTIN_SPEAKER))
    /** Radio's own request; MODE_NORMAL is no request at all. */
    var radioRequest = MODE_NORMAL
        private set
    /** The phone call's mode while one lasts. */
    private var phoneMode: Int? = null
    /** A setup failure: watching for output changes throws. */
    var failWatchingOutputs = false

    override var mode: Int
        get() = phoneMode ?: radioRequest
        set(value) {
            radioRequest = value
            report()
        }
    override val communicationDevices get() = outputs
    override fun route(to: CallOutput): Boolean = (to in outputs).also { if (it) routed = to }
    override fun clearRoute() { routed = null }
    override fun watchMode(listener: (Int) -> Unit): AutoCloseable {
        modeWatchers += listener
        everModeWatchers += listener
        return AutoCloseable { modeWatchers -= listener }
    }
    override fun watchOutputs(listener: () -> Unit): AutoCloseable {
        if (failWatchingOutputs) throw IllegalStateException("the audio service went away")
        outputWatchers += listener
        everOutputWatchers += listener
        return AutoCloseable { outputWatchers -= listener }
    }

    /** Telephony: a phone call rings, is answered, or ends (MODE_NORMAL). */
    fun phone(mode: Int) {
        phoneMode = mode.takeIf { it != MODE_NORMAL }
        report()
    }
    fun connect(output: CallOutput) { outputs = outputs + output; outputWatchers.toList().forEach { it() } }
    fun disconnect(output: CallOutput) {
        outputs = outputs - output
        if (routed == output) routed = null
        outputWatchers.toList().forEach { it() }
    }

    private fun report() = modeWatchers.toList().forEach { it(mode) }
}
