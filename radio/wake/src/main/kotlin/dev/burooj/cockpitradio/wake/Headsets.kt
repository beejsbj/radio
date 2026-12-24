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

/**
 * Whether he wears a headset or sits in the car, and when that may have changed.
 *
 * Only devices with a microphone count, so a music speaker at home can't turn listening on.
 * shortcut: a watch or speakerphone that takes calls looks like a headset too; tell them apart by BluetoothClass, which
 * needs the Bluetooth permission, if one ever wakes Radio when it shouldn't.
 */
internal class Headsets(
    private val context: Context,
    private val onChange: () -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val ui = context.getSystemService(UiModeManager::class.java)

    private val devices =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = onChange()

            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = onChange()
        }
    private val carMode =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) = onChange()
        }

    fun start() {
        audio.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        ContextCompat.registerReceiver(
            context,
            carMode,
            IntentFilter().apply {
                addAction(UiModeManager.ACTION_ENTER_CAR_MODE)
                addAction(UiModeManager.ACTION_EXIT_CAR_MODE)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun stop() {
        audio.unregisterAudioDeviceCallback(devices)
        runCatching { context.unregisterReceiver(carMode) }
    }

    fun connected(): Boolean =
        counts(
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type },
            carMode = ui.currentModeType == Configuration.UI_MODE_TYPE_CAR,
        )

    companion object {
        private val TYPES =
            setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
            )

        fun counts(
            outputTypes: Collection<Int>,
            carMode: Boolean,
        ): Boolean = carMode || outputTypes.any { it in TYPES }
    }
}
