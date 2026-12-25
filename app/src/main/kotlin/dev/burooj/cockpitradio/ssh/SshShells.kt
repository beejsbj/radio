package dev.burooj.cockpitradio.ssh

import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.services.shell.CommandPatterns
import dev.burooj.cockpitradio.adb.AdbClientManager
import dev.burooj.cockpitradio.adb.AdbOutcomeUnknownException
import dev.burooj.cockpitradio.adb.AdbTerminal
import dev.burooj.cockpitradio.adb.ShellV2Stream
import java.io.IOException
import javax.inject.Inject

/** What an SSH login or command runs in. */
sealed interface SshShell {
    /** The adb shell user, as with `adb shell`. */
    class Adb(
        val stream: ShellV2Stream,
    ) : SshShell

    /** Radio's own Android user, which may do much less. [reason] says why, for the person at the other end. */
    class App(
        val reason: String,
        val program: String = "/system/bin/sh",
    ) : SshShell
}

/** The command was not started, and must not be started in another way. */
class SshCommandRefusedException(
    message: String,
) : IOException(message)

fun interface SshShells {
    /** Starts [command], or a login shell when it is null, in a terminal of the type [terminal] unless that is null. */
    suspend fun open(
        command: String?,
        terminal: String?,
    ): SshShell
}

/** Runs SSH commands under the same settings as the shell tools. */
class RadioSshShells
    @Inject
    constructor(
        private val adb: AdbClientManager,
        private val settings: SettingsRepository,
    ) : SshShells {
        override suspend fun open(
            command: String?,
            terminal: String?,
        ): SshShell {
            val config = settings.getServerConfig().shellConfig
            CommandPatterns.firstBlocklistMatch(config.blocklist, command.orEmpty())?.let {
                throw SshCommandRefusedException("Refused: the command matches the shell blocklist pattern '$it'.")
            }
            return when {
                !config.elevationEnabled -> SshShell.App("Elevated commands are off in Settings > Shell.")
                !config.autoAllowElevation -> SshShell.App("Radio is set to ask before each elevated command.")
                else -> openAdb(command, terminal)
            }
        }

        private suspend fun openAdb(
            command: String?,
            terminal: String?,
        ): SshShell =
            try {
                SshShell.Adb(adb.openShell(command.orEmpty(), terminal = terminal?.let(::AdbTerminal)))
            } catch (e: AdbOutcomeUnknownException) {
                // It may have run, so it must not run a second time as another user.
                throw SshCommandRefusedException(e.message.orEmpty())
            } catch (e: IOException) {
                SshShell.App(e.message ?: "ADB is not available.")
            }
    }
