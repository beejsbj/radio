package dev.burooj.cockpitradio.wake

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-220: what counts as "a headset or the car is connected" for wake listening. */
class HeadsetsTest {
    @Test
    fun `wired, USB and Bluetooth headsets and car kits count`() {
        for (type in listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )) {
            assertTrue("type $type", Headsets.isHeadsetOrCar(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type), carMode = false))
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
