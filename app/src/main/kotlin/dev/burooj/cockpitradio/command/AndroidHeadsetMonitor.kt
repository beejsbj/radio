package dev.burooj.cockpitradio.command

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Tracks whether a wired, USB, or Bluetooth headset/headphones output is currently connected. */
@Singleton
class AndroidHeadsetMonitor
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : HeadsetState {
        private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private val _connected = MutableStateFlow(checkConnected())
        override val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val callback =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    _connected.value = checkConnected()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    _connected.value = checkConnected()
                }
            }

        init {
            audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        }

        private fun checkConnected(): Boolean {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            return devices.any { isHeadsetType(it.type) }
        }

        private fun isHeadsetType(type: Int): Boolean =
            when (type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
                -> true

                else ->
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
    }
