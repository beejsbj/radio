package dev.burooj.cockpitradio.shell

import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import dev.burooj.cockpitradio.ssh.SshChange
import dev.burooj.cockpitradio.ssh.SshStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.mockk
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

@DisplayName("Shell access tools")
class ShellAccessToolsTest {
    private val adb =
        AdbAccessStatus(
            allowed = true,
            developerOptions = true,
            wirelessDebugging = true,
            paired = true,
            pairing = false,
            ready = true,
            message = "ready",
            lastError = null,
        )
    private val status = ShellAccessStatus(adb, SshStatus(), "do this")
    private val access = mockk<ShellAccess>()
    private val tools = ShellAccessTools(access)

    @Test
    fun `pairing without a code starts watching, with one it pairs`() =
        runTest {
            coEvery { access.startAdbPairing() } returns status
            coEvery { access.pairAdb("123456", 40123) } returns status

            tools.pair(null)
            tools.pair(
                buildJsonObject {
                    put("code", "123456")
                    put("port", 40123)
                },
            )

            coVerify(exactly = 1) { access.startAdbPairing() }
            coVerify(exactly = 1) { access.pairAdb("123456", 40123) }
        }

    @Test
    fun `half a pairing code is refused`() =
        runTest {
            assertThrows<McpToolException.InvalidParams> { tools.pair(buildJsonObject { put("code", "123456") }) }
            confirmVerified(access)
        }

    @Test
    fun `SSH changes only what is given`() =
        runTest {
            coEvery { access.changeSsh(any()) } returns status

            tools.ssh(null)
            tools.ssh(buildJsonObject { put("enabled", false) })
            tools.ssh(buildJsonObject { put("add_key", "ssh-ed25519 AAAA") })

            coVerify(exactly = 1) { access.changeSsh(SshChange()) }
            coVerify(exactly = 1) { access.changeSsh(SshChange(enabled = false)) }
            coVerify(exactly = 1) { access.changeSsh(SshChange(addKey = "ssh-ed25519 AAAA")) }
        }

    @Test
    fun `the status says what to do next`() =
        runTest {
            coEvery { access.status() } returns status

            val text = (tools.status().content.last() as TextContent).text

            assertTrue("\"next_step\":\"do this\"" in text, text)
        }

    @Test
    fun `the next step names the first thing that is missing`() {
        fun next(
            adb: AdbAccessStatus = this.adb,
            ssh: SshStatus = SshStatus(),
        ) = ShellNextStep.of(adb, ssh)

        assertNull(next())
        assertTrue("Settings > Shell" in next(adb.copy(allowed = false, ready = false)).orEmpty())
        assertTrue("shell_adb_pair" in next(adb.copy(paired = false, ready = false)).orEmpty())
        assertTrue("shell_adb_connect" in next(adb.copy(ready = false)).orEmpty())
        assertTrue("add_key" in next(ssh = SshStatus(enabled = true)).orEmpty())
    }

    @Test
    fun `an unknown status leaves nothing out`() {
        val json: JsonObject = ShellAccessJson.status(status)

        assertEquals(setOf("adb", "ssh", "next_step"), json.keys)
    }
}
