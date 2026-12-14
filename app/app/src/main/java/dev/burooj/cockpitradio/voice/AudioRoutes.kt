package dev.burooj.cockpitradio.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import dev.burooj.cockpitradio.call.OutputRoute

/** Where audio would come out right now (T-224): a headset, or the phone, plus Burooj's choice about the speaker. */
object AudioRoutes {
    private val HEADSET_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
    )

    /** Whether a headset, headphones, a hearing aid or a car (Bluetooth) is connected. */
    fun headsetConnected(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADSET_TYPES }
    }

    fun current(context: Context, settings: MessageSettings = MessageSettings(context)): OutputRoute =
        OutputRoute(headset = headsetConnected(context), speakerOn = settings.speakerReplies)
}
