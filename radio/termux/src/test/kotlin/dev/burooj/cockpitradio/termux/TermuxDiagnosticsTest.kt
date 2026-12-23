package dev.burooj.cockpitradio.termux

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TermuxDiagnosticsTest {
    @Test
    fun `reports missing Termux installation with install guidance`() {
        val msg =
            TermuxDiagnostics.sshdUnreachable(
                port = 8022,
                attemptedHosts = listOf("127.0.0.1"),
                setupStatus =
                    TermuxSetupStatus(
                        termuxInstalled = false,
                        runCommandPermissionGranted = false,
                        appPackageName = "dev.burooj.cockpitradio",
                    ),
            )
        assertTrue(msg.contains("com.termux"), msg)
        assertTrue(msg.contains("not installed", ignoreCase = true), msg)
        assertTrue(msg.contains("pkg install openssh"), msg)
    }

    @Test
    fun `reports missing RUN_COMMAND permission with settings and adb fix`() {
        val msg =
            TermuxDiagnostics.sshdUnreachable(
                port = 8022,
                attemptedHosts = listOf("127.0.0.1", "10.0.0.5"),
                setupStatus =
                    TermuxSetupStatus(
                        termuxInstalled = true,
                        runCommandPermissionGranted = false,
                        appPackageName = "dev.burooj.cockpitradio",
                    ),
            )
        assertTrue(msg.contains(TermuxDiagnostics.RUN_COMMAND_PERMISSION), msg)
        assertTrue(msg.contains("adb shell pm grant dev.burooj.cockpitradio"), msg)
        assertTrue(msg.contains("Settings"), msg)
    }

    @Test
    fun `reports unreachable sshd after RUN_COMMAND with allow-external-apps fix`() {
        val msg =
            TermuxDiagnostics.sshdUnreachable(
                port = 8022,
                attemptedHosts = listOf("127.0.0.1"),
                setupStatus =
                    TermuxSetupStatus(
                        termuxInstalled = true,
                        runCommandPermissionGranted = true,
                        appPackageName = "dev.burooj.cockpitradio",
                    ),
            )
        assertTrue(msg.contains("allow-external-apps = true"), msg)
        assertTrue(msg.contains("termux-reload-settings"), msg)
        assertTrue(msg.contains("pkg install openssh"), msg)
        assertTrue(msg.contains("sshd"), msg)
    }

    @Test
    fun `reports auth failure with public key and never mentions private key`() {
        val pub = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITestPublicKey radio-termux"
        val msg =
            TermuxDiagnostics.authRejected(
                publicKeyOpenSsh = pub,
                setupStatus =
                    TermuxSetupStatus(
                        termuxInstalled = true,
                        runCommandPermissionGranted = true,
                        appPackageName = "dev.burooj.cockpitradio",
                    ),
            )
        assertTrue(msg.contains(pub), msg)
        assertTrue(msg.contains("authorized_keys"), msg)
        assertTrue(msg.contains("allow-external-apps = true"), msg)
        assertFalse(msg.contains("PRIVATE KEY"), msg)
    }

    @Test
    fun `reports launch failure details clearly`() {
        val msg =
            TermuxDiagnostics.sshdUnreachable(
                port = 8022,
                attemptedHosts = listOf("127.0.0.1"),
                setupStatus =
                    TermuxSetupStatus(
                        termuxInstalled = true,
                        runCommandPermissionGranted = true,
                        appPackageName = "dev.burooj.cockpitradio",
                    ),
                launchError = "SecurityException: denied",
            )
        assertTrue(msg.contains("SecurityException: denied"), msg)
        assertTrue(msg.contains("allow-external-apps = true"), msg)
    }

    @Test
    fun `reports changed host key with both fingerprints`() {
        val msg =
            TermuxDiagnostics.hostKeyChanged(
                hostId = "termux-local:8022",
                pinnedFingerprint = "SHA256:oldfp",
                presentedFingerprint = "SHA256:newfp",
            )
        assertTrue(msg.contains("CHANGED"), msg)
        assertTrue(msg.contains("SHA256:oldfp"), msg)
        assertTrue(msg.contains("SHA256:newfp"), msg)
    }
}
