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
    private val shizukuStatus = mockk<ShizukuStatusProvider>()
    private val shizuku = mockk<ShizukuShellBackend>()
    private val su = mockk<SuShell>()
    private val selector = ElevatedShellSelector(adbStatus, adb, shizukuStatus, shizuku, su)

    private val notReady =
        listOf(
            ShizukuState.NotInstalled,
            ShizukuState.NotRunning,
            ShizukuState.Outdated,
            ShizukuState.NotGranted,
        )

    @Test
    fun `built-in ADB ready wins over Shizuku and su`() {
        every { adbStatus.availability() } returns AdbAvailability.Ready(37123, AdbPortSource.MDNS)
        every { shizukuStatus.state() } returns ShizukuState.Ready(2000)
        every { su.locate() } returns "/system/bin/su"

        assertSame(adb, selector.select())
    }

    @Test
    fun `Shizuku ready wins over su when built-in ADB is unavailable`() {
        every { adbStatus.availability() } returns AdbAvailability.NotPaired()
        every { shizukuStatus.state() } returns ShizukuState.Ready(2000)
        every { su.locate() } returns "/system/bin/su"

        assertSame(shizuku, selector.select())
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
            every { shizukuStatus.state() } returns ShizukuState.NotInstalled

            assertSame(adb, selector.select(), state.toString())
        }
    }

    @Test
    fun `falls back to su when ADB and Shizuku are not ready`() {
        every { adbStatus.availability() } returns AdbAvailability.WirelessDebuggingOff()
        every { su.locate() } returns "/system/bin/su"

        notReady.forEach { state ->
            every { shizukuStatus.state() } returns state

            assertSame(su, selector.select(), state.toString())
        }
    }

    @Test
    fun `fails with ADB missing-piece message and fallback reasons when none available`() {
        val adbUnavailable = AdbAvailability.NotPaired()
        every { adbStatus.availability() } returns adbUnavailable
        every { su.locate() } returns null

        notReady.forEach { state ->
            every { shizukuStatus.state() } returns state

            val refused = assertThrows<ShellStartRefusedException> { selector.select() }
            val error = assertInstanceOf(McpToolException.PermissionDenied::class.java, refused.error)

            assertTrue(error.message.orEmpty().contains(adbUnavailable.unavailableMessage()), error.message)
            assertTrue(error.message.orEmpty().contains(shizukuUnavailableReason(state)), error.message)
            assertTrue(error.message.orEmpty().contains("su was not found"), error.message)
            assertEquals(error.message, EnglishStrings.format(refused.logText))
        }
    }

    @Test
    fun `backends lists ADB, Shizuku and su`() {
        assertEquals(listOf(adb, shizuku, su), selector.backends)
    }
}
