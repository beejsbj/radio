package dev.burooj.cockpitradio.wake

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220: what counts as "a headset or the car is connected" for wake listening. */
class HeadsetsTest {
    @Test
    fun `a wired, USB, Bluetooth hands-free or LE Audio headset counts, each having a microphone`() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        )) {
            assertTrue("type $type", Headsets.isHeadsetOrCar(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type), carMode = false))
        }
    }

    // PR #37 round 2: a Bluetooth speaker or earbuds that only play music (A2DP) are not a headset, and a speaker in
    // the house must not turn the microphone on. (A watch or speakerphone that takes calls reports Bluetooth hands-free
    // (SCO) and does count today; the shortcut is noted in Headsets.kt.)
    @Test
    fun `a speaker, or anything that only plays sound, does not count`() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_AUX_LINE,
        )) {
            assertFalse("type $type", Headsets.isHeadsetOrCar(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type), carMode = false))
        }
    }

    @Test
    fun `the phone's own speaker and earpiece, and a screen's audio, do not count`() {
        val own = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_DOCK)
        assertFalse(Headsets.isHeadsetOrCar(own, carMode = false))
        assertFalse(Headsets.isHeadsetOrCar(emptyList(), carMode = false))
    }

    @Test
    fun `car mode counts with nothing else connected`() {
        assertTrue(Headsets.isHeadsetOrCar(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), carMode = true))
    }
}
