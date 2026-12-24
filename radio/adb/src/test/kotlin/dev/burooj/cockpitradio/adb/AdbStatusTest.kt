package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AdbStatusTest {
    @Test
    fun `only Ready reports isReady true`() {
        assertTrue(AdbAvailability.Ready(37123, AdbPortSource.MDNS).isReady)
        assertFalse(AdbAvailability.NotPaired().isReady)
        assertFalse(AdbAvailability.WirelessDebuggingOff().isReady)
        assertFalse(AdbAvailability.ConnectPortUnknown().isReady)
        assertFalse(AdbAvailability.KeyError("bad key").isReady)
        assertFalse(AdbAvailability.ConnectionFailed("refused").isReady)
    }

    @Test
    fun `unavailable messages explain what is missing and how to fix it`() {
        val notPaired = AdbAvailability.NotPaired().unavailableMessage()
        assertTrue(notPaired.contains("not paired", ignoreCase = true))
        assertTrue(notPaired.contains("Pair", ignoreCase = true))
        assertTrue(notPaired.contains("Wireless debugging", ignoreCase = true))

        val wifiOff = AdbAvailability.WirelessDebuggingOff().unavailableMessage()
        assertTrue(wifiOff.contains("off", ignoreCase = true))
        assertTrue(wifiOff.contains("Wireless debugging", ignoreCase = true))
        assertTrue(wifiOff.contains("5555"))

        val portUnknown = AdbAvailability.ConnectPortUnknown("timeout").unavailableMessage()
        assertTrue(portUnknown.contains("timeout"))
        assertTrue(portUnknown.contains("Refresh", ignoreCase = true))

        val keyError = AdbAvailability.KeyError("decrypt failed").unavailableMessage()
        assertTrue(keyError.contains("decrypt failed"))
        assertTrue(keyError.contains("Clear the key", ignoreCase = true))

        val connFailed = AdbAvailability.ConnectionFailed("reset by peer").unavailableMessage()
        assertTrue(connFailed.contains("reset by peer"))
        assertTrue(connFailed.contains("pair again", ignoreCase = true))
    }

    @Test
    fun `Ready message includes port and source`() {
        val msg = AdbAvailability.Ready(5555, AdbPortSource.TCP_FIXED).unavailableMessage()
        assertEquals("Built-in ADB is ready on 127.0.0.1:5555 (tcp_fixed).", msg)
    }
}
