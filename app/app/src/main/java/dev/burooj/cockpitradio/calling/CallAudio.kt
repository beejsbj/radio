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
    private var started = false
    /** Whether Radio has asked for communication mode in this call, and so must withdraw it. */
    private var claimed = false
    private var held = false

    fun start() {
        if (started) return
        started = true
        try {
            held = audio.mode in PHONE_MODES
            if (held) onHold(true) else claim()
            watching += audio.watchMode(::modeChanged)
            watching += audio.watchOutputs { if (started && !held) routeBest() }
        } catch (e: RuntimeException) {
            stop()
            throw e
        }
    }

    fun stop() {
        if (!started) return
        started = false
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

    private fun modeChanged(mode: Int) {
        if (!started) return
        when {
            mode in PHONE_MODES -> if (!held) {
                held = true
                onHold(true)
            }
            held && (mode == AudioManager.MODE_NORMAL || mode == AudioManager.MODE_IN_COMMUNICATION) -> {
                held = false
                claim()
                onHold(false)
            }
        }
    }

    private fun routeBest() {
        val best = pick(audio.communicationDevices) ?: return
        if (!audio.route(best)) Log.w(TAG, "Android refused the call's route (type ${best.type})")
    }

    companion object {
        private const val TAG = "RadioCallAudio"

        /** Modes that mean a phone call has the audio. */
        private val PHONE_MODES = setOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_CALL_SCREENING,
            AudioManager.MODE_CALL_REDIRECT,
        )

        /** Where a call goes, best first; the loudspeaker when no headset is connected. */
        private val PREFERENCE = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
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
