package dev.burooj.cockpitradio.termux

/**
 * Centralizes actionable error messages when Termux SSH prerequisites are missing or fail.
 * Never includes private key material.
 */
object TermuxDiagnostics {
    const val TERMUX_PACKAGE = "com.termux"
    const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"

    fun termuxNotInstalled(): String =
        "Termux ($TERMUX_PACKAGE) is not installed on this phone. " +
            "Install Termux from F-Droid or GitHub Releases, open it once, and run: pkg install openssh"

    fun runCommandPermissionMissing(
        appPackageName: String,
        reason: String,
    ): String =
        "$reason Missing permission $RUN_COMMAND_PERMISSION. " +
            "Fix: open Android Settings -> Apps -> Radio -> Permissions -> Additional permissions -> " +
            "enable \"Run commands in Termux environment\", " +
            "or run: adb shell pm grant $appPackageName $RUN_COMMAND_PERMISSION"

    fun runCommandFailed(
        reason: String,
        details: String,
    ): String =
        "$reason Could not dispatch Termux RUN_COMMAND intent: $details. " +
            "Open Termux once and make sure allow-external-apps = true is set in ~/.termux/termux.properties, " +
            "then run: termux-reload-settings"

    fun sshdUnreachable(
        port: Int,
        attemptedHosts: List<String>,
        setupStatus: TermuxSetupStatus,
        launchError: String? = null,
    ): String {
        val hosts = if (attemptedHosts.isEmpty()) "none" else attemptedHosts.joinToString(", ")
        return buildString {
            append("Could not reach Termux sshd on port $port (tried: $hosts).")
            when {
                !setupStatus.termuxInstalled -> {
                    append(' ')
                    append(termuxNotInstalled())
                }

                !setupStatus.runCommandPermissionGranted -> {
                    append(' ')
                    append(
                        runCommandPermissionMissing(
                            setupStatus.appPackageName,
                            "Radio tried to start sshd automatically via Termux RUN_COMMAND, but cannot.",
                        ),
                    )
                }

                launchError != null -> {
                    append(' ')
                    append(runCommandFailed("Radio could not start sshd automatically.", launchError))
                }

                else -> {
                    append(" Radio sent Termux RUN_COMMAND to start sshd, but it still did not accept connections. ")
                    append("Check that: (1) allow-external-apps = true is uncommented in ~/.termux/termux.properties ")
                    append("(run: echo \"allow-external-apps = true\" >> ~/.termux/termux.properties && ")
                    append("termux-reload-settings); (2) OpenSSH is installed (pkg install openssh); ")
                    append("(3) sshd can be started manually by running `sshd` inside Termux.")
                }
            }
        }
    }

    fun authRejected(
        publicKeyOpenSsh: String,
        setupStatus: TermuxSetupStatus,
        launchError: String? = null,
    ): String =
        buildString {
            append("Termux sshd rejected Radio's SSH public key.")
            when {
                !setupStatus.termuxInstalled -> {
                    append(' ')
                    append(termuxNotInstalled())
                }

                !setupStatus.runCommandPermissionGranted -> {
                    append(' ')
                    append(
                        runCommandPermissionMissing(
                            setupStatus.appPackageName,
                            "Radio tried to add its public key to ~/.ssh/authorized_keys automatically, but cannot.",
                        ),
                    )
                    append(" Or add this public key manually to ~/.ssh/authorized_keys in Termux: ")
                    append(publicKeyOpenSsh.trim())
                }

                launchError != null -> {
                    append(' ')
                    append(runCommandFailed("Radio could not add its public key automatically.", launchError))
                    append(" Or add this public key manually to ~/.ssh/authorized_keys in Termux: ")
                    append(publicKeyOpenSsh.trim())
                }

                else -> {
                    append(" Radio sent Termux RUN_COMMAND to add its public key to ~/.ssh/authorized_keys, ")
                    append("but authentication still failed. Check that allow-external-apps = true is set in ")
                    append("~/.termux/termux.properties (then run termux-reload-settings), ")
                    append("that PubkeyAuthentication is enabled in sshd, and that ~/.ssh (700) and ")
                    append("~/.ssh/authorized_keys (600) contain this public key: ")
                    append(publicKeyOpenSsh.trim())
                }
            }
        }

    fun hostKeyChanged(
        hostId: String,
        pinnedFingerprint: String,
        presentedFingerprint: String,
    ): String =
        "Refusing to connect to Termux ($hostId): SSH host key CHANGED. " +
            "Pinned fingerprint: $pinnedFingerprint; presented fingerprint: $presentedFingerprint. " +
            "This can happen if Termux was reinstalled/regenerated its host keys or if another server is listening " +
            "on port ${DEFAULT_TERMUX_PORT}. Verify Termux's host key before resetting the pinned key in Radio."
}
