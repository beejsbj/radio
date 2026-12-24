package com.danielealbano.androidremotecontrolmcp.services.shell

import com.danielealbano.androidremotecontrolmcp.R
import com.danielealbano.androidremotecontrolmcp.data.model.ServerLogEntry
import com.danielealbano.androidremotecontrolmcp.data.model.ShellConfig
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.services.shell.approval.ElevationApprovalCoordinator
import com.danielealbano.androidremotecontrolmcp.services.shell.approval.ElevationApprovalNotifier
import com.danielealbano.androidremotecontrolmcp.services.shell.approval.ElevationVerdict
import com.danielealbano.androidremotecontrolmcp.testutil.RecordingServerLogRepository
import com.danielealbano.androidremotecontrolmcp.utils.UiText
import com.danielealbano.androidremotecontrolmcp.utils.pluralText
import com.danielealbano.androidremotecontrolmcp.utils.uiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

@DisplayName("ShellCommandAuthorizerImpl")
class ShellCommandAuthorizerTest {
    private val approvals = mockk<ElevationApprovalCoordinator>()
    private val notifier = mockk<ElevationApprovalNotifier>(relaxed = true) { every { canNotify() } returns true }
    private val log = RecordingServerLogRepository()
    private val authorizer = ShellCommandAuthorizerImpl(approvals, notifier, log)
    private val elevationOn = ShellConfig(elevationEnabled = true)

    private fun request(
        command: String,
        elevated: Boolean = true,
    ): ShellAuthorizationRequest = ShellAuthorizationRequest(command, if (elevated) "j" else "", elevated)

    private suspend fun refusal(
        request: ShellAuthorizationRequest,
        config: ShellConfig,
        budgetMs: Long = BUDGET_MS,
    ): String {
        val error = runCatching { authorizer.authorize(request, config, budgetMs) }.exceptionOrNull()
        assertTrue(error is McpToolException.PermissionDenied, error.toString())
        return error?.message.orEmpty()
    }

    private fun shellMessages(): List<String> {
        val entries = log.entries.filter { it.type == ServerLogEntry.Type.SHELL }
        return entries.map { it.message }
    }

    @Test
    fun `normal command allowed without elevation`() =
        runTest {
            assertNull(authorizer.authorize(request("ls", elevated = false), ShellConfig(), BUDGET_MS))
            assertTrue(log.entries.isEmpty())
        }

    @Test
    fun `blocklist refuses a normal command without logging`() =
        runTest {
            val message = refusal(request("reboot", elevated = false), ShellConfig(blocklist = listOf("*reboot*")))

            assertTrue(message.contains("'*reboot*'"), message)
            assertTrue(shellMessages().isEmpty())
        }

    @Test
    fun `blocklist beats auto-allow for elevated commands and is logged`() =
        runTest {
            val config = elevationOn.copy(autoAllowElevation = true, blocklist = listOf("*reboot*"))

            val message = refusal(request("id; reboot"), config)

            assertEquals("Refused: the command matches the shell blocklist pattern '*reboot*'.", message)
            assertEquals(
                listOf(refusedText(uiText(R.string.log_shell_refusal_blocklist, "*reboot*"), "id; reboot")),
                log.textsOfType(SHELL),
            )
            assertEquals(
                listOf(
                    "Elevated command refused (the command matches the shell blocklist pattern '*reboot*'.) | " +
                        "justification: j | command: id; reboot",
                ),
                shellMessages(),
            )
        }

    @Test
    fun `elevation disabled`() =
        runTest {
            val message = refusal(request("id"), ShellConfig(elevationEnabled = false))

            assertEquals("Refused: elevated commands are disabled in the app's Shell settings.", message)
            assertEquals(listOf(refusedText(uiText(R.string.log_shell_refusal_disabled))), log.textsOfType(SHELL))
        }

    @Test
    fun `elevated commands run without asking when elevation is enabled`() =
        runTest {
            val grant = authorizer.authorize(request("id"), ShellConfig(), BUDGET_MS)

            assertEquals(ElevationGrant.AUTO_ALLOWED, grant)
            coVerify(exactly = 0) { approvals.request(any(), any(), any()) }
        }

    @Test
    fun `auto-allow`() =
        runTest {
            val grant = authorizer.authorize(request("id"), elevationOn.copy(autoAllowElevation = true), BUDGET_MS)

            assertEquals(ElevationGrant.AUTO_ALLOWED, grant)
            coVerify(exactly = 0) { approvals.request(any(), any(), any()) }
        }

    @Test
    fun `notifications off does not block elevated commands without approval prompt`() =
        runTest {
            every { notifier.canNotify() } returns false

            val grant = authorizer.authorize(request("id"), elevationOn, BUDGET_MS)

            assertEquals(ElevationGrant.AUTO_ALLOWED, grant)
            coVerify(exactly = 0) { approvals.request(any(), any(), any()) }
        }

    /** The log text of an elevated command refused for [reason]. */
    private fun refusedText(
        reason: UiText,
        command: String = "id",
    ): UiText = uiText(R.string.log_shell_command_refused, reason, "j", command)

    private companion object {
        const val BUDGET_MS = 90_000L
        val SHELL = ServerLogEntry.Type.SHELL
    }
}
