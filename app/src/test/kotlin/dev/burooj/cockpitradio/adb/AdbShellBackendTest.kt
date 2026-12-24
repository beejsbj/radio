package dev.burooj.cockpitradio.adb

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class AdbShellBackendTest {
    private val manager = mockk<AdbClientManager>()

    @Test
    fun `a command that may have started is reported as ended with an unknown outcome`() =
        runBlocking {
            coEvery { manager.openShell(any()) } throws AdbOutcomeUnknownException(IOException("gone"))

            val exit = AdbShellBackend(manager).spawn(1, "toggle-torch").exit.await()

            assertNull(exit.code)
            assertTrue(exit.reason.orEmpty().startsWith("The outcome is unknown"), exit.reason)
        }
}
