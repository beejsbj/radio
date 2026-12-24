package com.danielealbano.androidremotecontrolmcp.services.shell

import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.testutil.EnglishStrings
import dev.burooj.cockpitradio.adb.AdbAvailability
import dev.burooj.cockpitradio.adb.AdbPortSource
import dev.burooj.cockpitradio.adb.AdbShell
import dev.burooj.cockpitradio.adb.AdbStatusProvider
import dev.burooj.cockpitradio.adb.unavailableMessage
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@DisplayName("ElevatedShellSelector")
class ElevatedShellSelectorTest {
    private val adbStatus = mockk<AdbStatusProvider>()
    private val adb = mockk<AdbShell>()
    private val su = mockk<SuShell>()
    private val selector = ElevatedShellSelector(adbStatus, adb, su)

    @Test
    fun `built-in ADB ready wins over su`() {
        every { adbStatus.availability() } returns AdbAvailability.Ready(37123, AdbPortSource.MDNS)
        every { su.locate() } returns "/system/bin/su"

        assertSame(adb, selector.select())
    }

    @Test
    fun `picks a paired ADB with no working port, so that running the command can repair it`() {
        every { su.locate() } returns null
        val repairable =
            listOf(
                AdbAvailability.WirelessDebuggingOff(),
                AdbAvailability.ConnectPortUnknown(),
                AdbAvailability.ConnectionFailed("port moved"),
            )

        repairable.forEach { state ->
            every { adbStatus.availability() } returns state

            assertSame(adb, selector.select(), state.toString())
        }
    }

    @Test
    fun `falls back to su when ADB is not ready`() {
        every { adbStatus.availability() } returns AdbAvailability.WirelessDebuggingOff()
        every { su.locate() } returns "/system/bin/su"

        assertSame(su, selector.select())
    }

    @Test
    fun `fails with what ADB needs when neither is there`() {
        val adbUnavailable = AdbAvailability.NotPaired()
        every { adbStatus.availability() } returns adbUnavailable
        every { su.locate() } returns null

        val refused = assertThrows<ShellStartRefusedException> { selector.select() }
        val error = assertInstanceOf(McpToolException.PermissionDenied::class.java, refused.error)

        assertTrue(error.message.orEmpty().contains(adbUnavailable.unavailableMessage()), error.message)
        assertTrue(error.message.orEmpty().contains("su was not found"), error.message)
        assertEquals(error.message, EnglishStrings.format(refused.logText))
    }

    @Test
    fun `backends lists ADB and su`() {
        assertEquals(listOf(adb, su), selector.backends)
    }
}
