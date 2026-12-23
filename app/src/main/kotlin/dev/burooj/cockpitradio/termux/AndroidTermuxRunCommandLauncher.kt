package dev.burooj.cockpitradio.termux

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.compat.getPackageInfoCompat
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Dispatches Termux `RUN_COMMAND` intents solely to start `sshd` when unreachable or to append
 * Radio's public key to `~/.ssh/authorized_keys` when authentication fails.
 */
@Singleton
class AndroidTermuxRunCommandLauncher
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : TermuxRunCommandLauncher {
        override fun status(): TermuxSetupStatus {
            val installed =
                try {
                    context.packageManager.getPackageInfoCompat(TermuxDiagnostics.TERMUX_PACKAGE, 0)
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            val granted =
                ContextCompat.checkSelfPermission(
                    context,
                    TermuxDiagnostics.RUN_COMMAND_PERMISSION,
                ) == PackageManager.PERMISSION_GRANTED
            return TermuxSetupStatus(
                termuxInstalled = installed,
                runCommandPermissionGranted = granted,
                appPackageName = context.packageName,
            )
        }

        override fun runCommand(script: String): TermuxRunCommandResult {
            val setup = status()
            if (!setup.termuxInstalled) {
                return TermuxRunCommandResult.Failed(TermuxDiagnostics.termuxNotInstalled())
            }
            if (!setup.runCommandPermissionGranted) {
                return TermuxRunCommandResult.Failed(
                    TermuxDiagnostics.runCommandPermissionMissing(
                        setup.appPackageName,
                        "Cannot invoke Termux RUN_COMMAND.",
                    ),
                )
            }
            val intent =
                Intent(ACTION_RUN_COMMAND).apply {
                    component = ComponentName(TermuxDiagnostics.TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
                    putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
                    putExtra(EXTRA_ARGUMENTS, arrayOf("-c", script))
                    putExtra(EXTRA_WORKDIR, DEFAULT_TERMUX_HOME)
                    putExtra(EXTRA_BACKGROUND, true)
                }
            return try {
                val started = context.startService(intent)
                if (started == null) {
                    TermuxRunCommandResult.Failed("Termux RunCommandService did not resolve or is disabled.")
                } else {
                    TermuxRunCommandResult.Dispatched
                }
            } catch (e: SecurityException) {
                TermuxRunCommandResult.Failed("SecurityException: ${e.message ?: "permission denied"}")
            } catch (e: IllegalStateException) {
                TermuxRunCommandResult.Failed(
                    "Android blocked starting Termux in the background (${e.message ?: "background restriction"}). " +
                        "Open Termux once or start sshd manually.",
                )
            }
        }

        private companion object {
            const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
            const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
            const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
            const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
            const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
            const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
            const val TERMUX_BASH = "$DEFAULT_TERMUX_PREFIX/bin/bash"
        }
    }
