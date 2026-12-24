package com.danielealbano.androidremotecontrolmcp.services.shell

import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.utils.textAsReceived
import dev.burooj.cockpitradio.adb.AdbShell
import dev.burooj.cockpitradio.adb.AdbStatusProvider
import dev.burooj.cockpitradio.adb.canRepair
import dev.burooj.cockpitradio.adb.isReady
import dev.burooj.cockpitradio.adb.unavailableMessage
import javax.inject.Inject

class ElevatedShellSelector
    @Inject
    constructor(
        private val adbStatus: AdbStatusProvider,
        private val adb: AdbShell,
        private val su: SuShell,
    ) {
        val backends: List<ShellBackend>
            get() = listOf(adb, su)

        fun select(): ShellBackend {
            val adbState = adbStatus.availability()
            if (adbState.isReady) return adb
            return when {
                su.locate() != null -> {
                    su
                }

                // Nothing else works, and ADB finds its port again when it runs a command.
                adbState.canRepair -> {
                    adb
                }

                else -> {
                    val message = "Elevated commands cannot run: ${adbState.unavailableMessage()} su was not found either."
                    throw ShellStartRefusedException(
                        McpToolException.PermissionDenied(message),
                        textAsReceived(message),
                    )
                }
            }
        }
    }
