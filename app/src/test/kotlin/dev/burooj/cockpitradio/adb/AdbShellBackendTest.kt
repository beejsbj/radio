package dev.burooj.cockpitradio.adb

import com.danielealbano.androidremotecontrolmcp.services.shell.ShellScriptBuilder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    @Test
    fun `a command ends at once although it left something running`() {
        val setsid = listOf("/usr/bin/setsid", "/system/bin/setsid").firstOrNull { File(it).canExecute() }
        assumeTrue(setsid != null, "needs setsid")
        val builder = ShellScriptBuilder("/bin/sh", setsid!!, "/usr/bin/id")
        val script = builder.build("sleep 60 & echo hi; exit 3", "/", emptyMap())

        val process = ProcessBuilder("/bin/sh", "-c", endWithCommand(script)).start()
        // Both the end of the output and the exit, as adbd waits for both.
        val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }

        assertTrue(output.get(10, TimeUnit.SECONDS).endsWith("\nhi\n"))
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(3, process.exitValue())
    }
}
