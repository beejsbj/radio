package dev.burooj.cockpitradio.wake

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** What counts as "a headset or the car is connected" for wake listening (T-220; spec user story 7). */
object Headsets {
    /**
     * Device types that mean Burooj is wearing a headset or sitting in the car, and that have a microphone to
     * speak into: wired and USB headsets, Bluetooth hands-free (SCO) headsets and car kits, and LE Audio
     * headsets. Earbuds that only play music (A2DP), wired headphones with no microphone, hearing aids, the
     * phone's own speaker and earpiece, a display and a dock do not count, so a music speaker in the house
     * cannot turn the microphone on (PR #37 round 2). A watch or a speakerphone that takes calls does count:
     * Android reports it as Bluetooth hands-free (SCO), the same type as a headset.
     *
     * shortcut: by output type, not by what the device is; upgrade with BluetoothClass (needs BLUETOOTH_CONNECT)
     * if the headset recipe shows a watch or speakerphone waking Radio when it should not.
     */
    private val TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
    )

    /** Whether any of the [outputTypes] connected is a headset or car, or the phone is in car mode ([carMode]). */
    fun isHeadsetOrCar(outputTypes: Collection<Int>, carMode: Boolean): Boolean = carMode || outputTypes.any { it in TYPES }
}

/**
 * Watches the audio devices (and car mode) and says when [connected] may have changed. Only a
 * running process can hear it, which is why the wake service stays up (see [WakeService]).
 */
class HeadsetWatcher(private val context: Context, private val onChange: () -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val ui = context.getSystemService(UiModeManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onChange()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onChange()
    }
    private val carMode = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onChange()
    }

    fun start() {
        audio.registerAudioDeviceCallback(devices, handler)
        ContextCompat.registerReceiver(
            context, carMode,
            IntentFilter().apply { addAction(UiModeManager.ACTION_ENTER_CAR_MODE); addAction(UiModeManager.ACTION_EXIT_CAR_MODE) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun stop() {
        audio.unregisterAudioDeviceCallback(devices)
        runCatching { context.unregisterReceiver(carMode) }
    }

    /** Whether a headset or the car is connected right now. */
    fun connected(): Boolean = Headsets.isHeadsetOrCar(
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type },
        carMode = ui.currentModeType == Configuration.UI_MODE_TYPE_CAR,
    )
}
