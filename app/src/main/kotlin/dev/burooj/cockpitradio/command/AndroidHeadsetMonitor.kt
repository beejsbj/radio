package dev.burooj.cockpitradio.command

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Whether only he can hear Radio. Anything that isn't known to be worn on the head counts as a speaker. */
@Singleton
class AndroidHeadsetMonitor
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : HeadsetState {
        private val _connected = MutableStateFlow(false)

        @Volatile
        private var started = false

        private var audioManager: AudioManager? = null

        override val connected: StateFlow<Boolean>
            get() {
                ensureStarted()
                update() // He may have allowed Bluetooth since the last device came or went.
                return _connected.asStateFlow()
            }

        private val callback =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = update()

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = update()
            }

        /** Registers with AudioManager on first use so constructing Command's Hilt graph does zero phone work. */
        private fun ensureStarted() {
            if (started) return
            synchronized(this) {
                if (started) return
                started = true
                runCatching {
                    val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                    audioManager = manager
                    update()
                    Looper.getMainLooper()?.let { looper ->
                        manager.registerAudioDeviceCallback(callback, Handler(looper))
                    }
                }
            }
        }

        /** One at a time, so that an older look can't overwrite the news that he took the headset off. */
        private fun update() = synchronized(this) { _connected.value = checkConnected() }

        private fun checkConnected(): Boolean {
            val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            return onlyWorn(outputs.map { it.type to bluetoothClassOf(it) })
        }

        /** What kind of Bluetooth device this is. Null until he allows it in Command's settings, and when it won't say. */
        @SuppressLint("MissingPermission")
        private fun bluetoothClassOf(output: AudioDeviceInfo): Int? {
            if (output.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || !mayAskBluetooth(context)) return null
            return runCatching {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                adapter?.getRemoteDevice(output.address)?.bluetoothClass?.deviceClass
            }.getOrNull()
        }

        companion object {
            private val WORN =
                setOf(
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                )

            /** Part of the phone, or a Bluetooth call line, which never carries Radio's voice. */
            private val NOT_ANOTHER_OUTPUT =
                setOf(
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
                    AudioDeviceInfo.TYPE_TELEPHONY,
                    AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                )
            private val WORN_BLUETOOTH =
                setOf(BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES)

            fun mayAskBluetooth(context: Context): Boolean =
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

            /**
             * True when something worn on the head is connected and nothing else that could play aloud is, since Android
             * may choose the other one.
             *
             * @param outputs each output's [AudioDeviceInfo] type, and its [BluetoothClass] when known.
             */
            fun onlyWorn(outputs: List<Pair<Int, Int?>>): Boolean {
                val connected = outputs.filter { (type, _) -> type !in NOT_ANOTHER_OUTPUT }
                return connected.isNotEmpty() && connected.all { (type, kind) -> type in WORN || kind in WORN_BLUETOOTH }
            }
        }
    }
