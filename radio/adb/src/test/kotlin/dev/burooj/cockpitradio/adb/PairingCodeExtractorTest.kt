package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PairingCodeExtractorTest {
    @Test
    fun `extracts 6-digit code and port from Wireless debugging pairing dialog`() {
        val texts =
            listOf(
                "Pair with device",
                "Wi-Fi pairing code",
                "482910",
                "IP address & Port",
                "192.0.2.10:37421",
                "Cancel",
            )
        val info = PairingCodeExtractor.extract(PairingCodeExtractor.SETTINGS_PACKAGE, texts)
        assertEquals(ExtractedPairingInfo(code = "482910", port = 37421), info)
    }

    @Test
    fun `extracts code when port is missing`() {
        val texts = listOf("Wi-Fi pairing code", "901234")
        assertEquals(
            ExtractedPairingInfo(code = "901234", port = null),
            PairingCodeExtractor.extract(PairingCodeExtractor.SETTINGS_PACKAGE, texts),
        )
    }

    @Test
    fun `ignores non-Settings apps`() {
        val texts = listOf("Pair with device", "Wi-Fi pairing code", "482910")
        assertNull(PairingCodeExtractor.extract("com.example.other", texts))
    }

    @Test
    fun `ignores dialogs without pairing marker`() {
        val texts = listOf("Alarm", "123456", "Snooze")
        assertNull(PairingCodeExtractor.extract(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }

    @Test
    fun `ignores 5-digit and 7-digit numbers`() {
        val texts = listOf("Pair with device", "Wi-Fi pairing code", "12345", "1234567")
        assertNull(PairingCodeExtractor.extract(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }

    @Test
    fun `extracts connect port from Wireless debugging main screen`() {
        val texts = listOf("Wireless debugging", "On", "IP address & Port", "192.0.2.10:44059")
        assertEquals(44059, PairingCodeExtractor.extractConnectPort(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }

    @Test
    fun `extracts connect port from Samsung Wireless debugging screen with pairing row visible`() {
        val texts =
            listOf(
                "Wireless debugging",
                "Use wireless debugging, On",
                "Device name, Test Phone, IP address and port, 192.0.2.10:44059, Paired devices",
                "Pair device with pairing code, Pair new devices using six-digit code",
            )
        assertEquals(44059, PairingCodeExtractor.extractConnectPort(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }

    @Test
    fun `does not take six digits in the device name for a code`() {
        val texts =
            listOf(
                "Wireless debugging",
                "Device name, Phone 123456, IP address and port, 192.0.2.10:44059, Paired devices",
                "Pair device with pairing code, Pair new devices using six-digit code",
            )
        assertNull(PairingCodeExtractor.extract(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }

    @Test
    fun `does not treat pairing dialog port as connect port`() {
        val texts = listOf("Pair with device", "Wi‑Fi pairing code", "482910", "192.0.2.10:41559")
        assertNull(PairingCodeExtractor.extractConnectPort(PairingCodeExtractor.SETTINGS_PACKAGE, texts))
    }
}
