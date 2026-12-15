package dev.burooj.cockpitradio.calling

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Where a call's audio is now, for Feel (T-310): the communication device the call is routed to
 * ([CallAudio] picks it) and whether the keyguard is showing. Either is null when Android won't say.
 */
fun playbackPlace(context: Context): PlaybackPlace {
    val route = runCatching { context.getSystemService(AudioManager::class.java)?.communicationDevice?.type }.getOrNull()
    val locked = runCatching { context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked }.getOrNull()
    return PlaybackPlace(routeName(route), locked)
}

/** The contract's name for an output of [type] ([AudioDeviceInfo]'s), or null for none. */
fun routeName(type: Int?): String? = when (type) {
    null -> null
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "bluetooth"
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> "wired"
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
    AudioDeviceInfo.TYPE_HEARING_AID -> "hearing_aid"
    else -> "other"
}
