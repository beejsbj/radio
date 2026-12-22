package dev.burooj.cockpitradio.calling

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/** An output a call can be routed to: an [AudioDeviceInfo]'s id and type. */
data class CallOutput(val id: Int, val type: Int)

/** The slice of [AudioManager] a call uses, so a test can stand in for it. */
interface CallAudioDevices {
    /** [AudioManager.getMode]; setting it is [AudioManager.setMode]. */
    var mode: Int
    /** [AudioManager.getAvailableCommunicationDevices]. */
    val communicationDevices: List<CallOutput>
    /** [AudioManager.setCommunicationDevice]: false if Android refused it. */
    fun route(to: CallOutput): Boolean
    /** [AudioManager.clearCommunicationDevice]. */
    fun clearRoute()
    /** Every mode change, whoever makes it, until closed. */
    fun watchMode(listener: (Int) -> Unit): AutoCloseable
    /** Outputs connected or gone, until closed. */
    fun watchOutputs(listener: () -> Unit): AutoCloseable
}

/**
 * A call's audio, as a phone or VoIP call has it (T-273). For as long as the call is open:
 * - Android is in communication mode, so it treats the phone as in a call: the voice-communication
 *   microphone's echo cancelling and noise suppression apply, and the volume keys set the call's volume.
 * - The call is routed to a headset when one is connected (Bluetooth first, then wired or USB, then a
 *   hearing aid) and to the loudspeaker otherwise, since Radio's calls are hands-free. A headset
 *   connected or gone mid-call moves it.
 * - A phone call (ringing, or answered) holds it: Radio leaves the audio alone and says so through
 *   [onHold]. When the phone call ends, or is turned down, it takes communication mode and its route
 *   back, and says that too.
 * When the call ends, the route is cleared and Radio withdraws its mode request. AudioService keeps one
 * request per app, so this never takes a phone call's mode away, and it must happen even while a phone
 * call has the mode, or Radio's request would stay behind. A setup that fails half-way does the same.
 * A mode or device change Android reports after the call stopped (they arrive as posts) does nothing.
 *
 * Replies follow the route only if they play as voice communication: [PLAYBACK].
 * Main thread only.
 */
class CallAudio(private val audio: CallAudioDevices, private val onHold: (Boolean) -> Unit) {
    private var watching: List<AutoCloseable> = emptyList()
    private var session: Any? = null
    private val main by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }
    private var retry: Runnable? = null
    /** Whether Radio has asked for communication mode in this call, and so must withdraw it. */
    private var claimed = false
    private var held = false

    fun start() {
        if (session != null) return
        val owner = Any()
        session = owner
        try {
            held = audio.mode in PHONE_MODES
            if (held) onHold(true) else claim()
            // Android can deliver posts from an earlier call even after stop and a fresh start.
            watching += audio.watchMode { mode -> if (session === owner) modeChanged(mode) }
            watching += audio.watchOutputs { if (session === owner && !held) refreshRoute { routeBest() } }
        } catch (e: RuntimeException) {
            stop()
            throw e
        }
    }

    fun stop() {
        if (session == null) return
        session = null
        cancelRetry()
        watching.forEach { it.close() }
        watching = emptyList()
        audio.clearRoute()
        if (claimed) audio.mode = AudioManager.MODE_NORMAL
        claimed = false
        held = false
    }

    private fun claim() {
        claimed = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        routeBest()
    }

    // Only a route refresh may fail quietly. Never swallow the call's own hold or resume callback.
    private inline fun refreshRoute(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            if (e !is SecurityException && e !is IllegalStateException && e !is IllegalArgumentException) throw e
            Log.w(TAG, "Couldn't refresh the call's audio")
        }
    }

    private fun modeChanged(mode: Int) {
        when {
            mode in PHONE_MODES -> if (!held) {
                held = true
                cancelRetry()
                onHold(true)
            }
            held && (mode == AudioManager.MODE_NORMAL || mode == AudioManager.MODE_IN_COMMUNICATION) -> {
                held = false
                try {
                    refreshRoute { claim() }
                } finally {
                    // The phone call ended even if Android couldn't restore the route.
                    onHold(false)
                }
            }
        }
    }

    private fun cancelRetry() {
        retry?.let { main.removeCallbacks(it) }
        retry = null
    }

    private fun routeBest() {
        cancelRetry()
        val best = pick(audio.communicationDevices) ?: return
        if (audio.route(best)) return
        Log.w(TAG, "Android refused the call's route (type ${best.type})")
        if (best.type !in HEADSETS) return
        // A headset can be listed before Android is ready to route to it. Try once,
        // without changing the mode or falling through to a different output.
        val owner = session ?: return
        val attempt = object : Runnable {
            override fun run() {
                if (session !== owner || retry !== this) return
                retry = null
                refreshRoute {
                    if (held || pick(audio.communicationDevices) != best || audio.mode in PHONE_MODES) return@refreshRoute
                    if (!audio.route(best)) Log.w(TAG, "Android still refused the headset route")
                }
            }
        }
        if (main.postDelayed(attempt, RETRY_MS)) retry = attempt
    }

    companion object {
        private const val TAG = "RadioCallAudio"
        private const val RETRY_MS = 250L

        /** Modes that mean a phone call has the audio. */
        internal val PHONE_MODES = setOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_CALL_SCREENING,
            AudioManager.MODE_CALL_REDIRECT,
        )

        /** Only the external headset routes can get a second attempt. */
        private val HEADSETS = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        /** Preserve the call's original preference order, including speaker fallback. */
        private val PREFERENCE = HEADSETS + listOf(
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )

        /** The output a call should use, of [available]; the first Android offers if none is known. */
        fun pick(available: List<CallOutput>): CallOutput? =
            available.minByOrNull { PREFERENCE.indexOf(it.type).let { i -> if (i < 0) PREFERENCE.size else i } }

        /** How a call's replies play: as voice communication, so they follow the call's route. */
        val PLAYBACK: AudioAttributes by lazy {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
    }
}

/** [CallAudioDevices] on the phone's own [AudioManager]. */
class PlatformCallAudio(context: Context) : CallAudioDevices {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    override var mode: Int
        get() = manager.mode
        set(value) { manager.mode = value }

    override val communicationDevices: List<CallOutput>
        get() = manager.availableCommunicationDevices.map { CallOutput(it.id, it.type) }

    override fun route(to: CallOutput): Boolean =
        manager.availableCommunicationDevices.firstOrNull { it.id == to.id }?.let { manager.setCommunicationDevice(it) } ?: false

    override fun clearRoute() = manager.clearCommunicationDevice()

    override fun watchMode(listener: (Int) -> Unit): AutoCloseable {
        val watcher = AudioManager.OnModeChangedListener { listener(it) }
        manager.addOnModeChangedListener({ main.post(it) }, watcher)
        return AutoCloseable { manager.removeOnModeChangedListener(watcher) }
    }

    override fun watchOutputs(listener: () -> Unit): AutoCloseable {
        val watcher = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = listener()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = listener()
        }
        manager.registerAudioDeviceCallback(watcher, main)
        return AutoCloseable { manager.unregisterAudioDeviceCallback(watcher) }
    }
}
