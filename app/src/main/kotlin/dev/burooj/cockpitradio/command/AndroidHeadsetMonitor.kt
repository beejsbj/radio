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
        @ApplicationContext private val context: Context,
    ) : HeadsetState {
        private val _connected = MutableStateFlow(false)

        @Volatile
        private var started = false

        private var audioManager: AudioManager? = null

        override val connected: StateFlow<Boolean>
            get() {
                ensureStarted()
                return _connected.asStateFlow()
            }

        private val callback =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    _connected.value = checkConnected()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    _connected.value = checkConnected()
                }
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
                    _connected.value = checkConnected()
                    Looper.getMainLooper()?.let { looper ->
                        manager.registerAudioDeviceCallback(callback, Handler(looper))
                    }
                }
            }
        }

        private fun checkConnected(): Boolean {
            val manager = audioManager ?: return false
            val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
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
                        type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
    }
