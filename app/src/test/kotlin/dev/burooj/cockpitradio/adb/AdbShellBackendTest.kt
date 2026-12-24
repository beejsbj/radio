package dev.burooj.cockpitradio.adb

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class AdbShellBackendTest {
    private val manager = mockk<AdbClientManager>()

    @Test
    fun `a command that may have started is reported as ended with an unknown outcome`() =
        runBlocking {
            coEvery { manager.openShell(any(), any()) } throws AdbOutcomeUnknownException(IOException("gone"))

            val exit = AdbShellBackend(manager).spawn(1, "toggle-torch").exit.await()

            assertNull(exit.code)
            assertTrue(exit.reason.orEmpty().startsWith("The outcome is unknown"), exit.reason)
        }

    @Test
    fun `background children are still stopped after the command has ended`() =
        runBlocking {
            val exitPacket = byteArrayOf(ShellV2Stream.ID_EXIT.toByte(), 1, 0, 0, 0, 0)
            coEvery { manager.openShell(any(), any()) } returns ShellV2Stream(ByteArrayInputStream(exitPacket)) {}
            coEvery { manager.runShell(any(), any(), any()) } returns ""

            val spawned = AdbShellBackend(manager).spawn(1, "sleep 300 &")
            assertEquals(0, spawned.exit.await().code)
            spawned.kill(4321)

            coVerify(timeout = 2_000) { manager.runShell(match { it.startsWith("kill -9 -4321") }, any(), onlyIfConnected = true) }
        }
}
