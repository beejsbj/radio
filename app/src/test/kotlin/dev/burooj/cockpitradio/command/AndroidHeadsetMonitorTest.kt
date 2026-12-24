package dev.burooj.cockpitradio.command

import android.bluetooth.BluetoothClass.Device
import android.media.AudioDeviceInfo
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Messages are only read aloud when nobody else can hear them. */
class AndroidHeadsetMonitorTest {
    private val phone = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER to null
    private val wired = AudioDeviceInfo.TYPE_WIRED_HEADSET to null

    private fun bluetooth(kind: Int?) = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP to kind

    private fun private(vararg outputs: Pair<Int, Int?>) = AndroidHeadsetMonitor.onlyWorn(listOf(phone, *outputs))

    @Test
    fun `things worn on the head are private`() {
        assertTrue(private(wired))
        assertTrue(private(AudioDeviceInfo.TYPE_USB_HEADSET to null))
        assertTrue(private(AudioDeviceInfo.TYPE_HEARING_AID to null))
        assertTrue(private(AudioDeviceInfo.TYPE_BLE_HEADSET to null))
        assertTrue(private(bluetooth(Device.AUDIO_VIDEO_HEADPHONES)))
        assertTrue(private(bluetooth(Device.AUDIO_VIDEO_WEARABLE_HEADSET), AudioDeviceInfo.TYPE_BLUETOOTH_SCO to null))
    }

    @Test
    fun `speakers, cars and anything unknown are not`() {
        assertFalse(private())
        assertFalse(private(AudioDeviceInfo.TYPE_BLE_SPEAKER to null))
        assertFalse(private(AudioDeviceInfo.TYPE_HDMI to null))
        assertFalse(private(AudioDeviceInfo.TYPE_USB_DEVICE to null))
        assertFalse(private(AudioDeviceInfo.TYPE_BLUETOOTH_SCO to null))
        for (kind in listOf(null, Device.AUDIO_VIDEO_LOUDSPEAKER, Device.AUDIO_VIDEO_CAR_AUDIO, Device.AUDIO_VIDEO_HANDSFREE)) {
            assertFalse(private(bluetooth(kind)), "Bluetooth kind $kind")
        }
    }

    @Test
    fun `a speaker beside a headset may be the one that plays`() {
        assertFalse(private(wired, bluetooth(Device.AUDIO_VIDEO_LOUDSPEAKER)))
        assertFalse(private(wired, bluetooth(null)))
    }
}
