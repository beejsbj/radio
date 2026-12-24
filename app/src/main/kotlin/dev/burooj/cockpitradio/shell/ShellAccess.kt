package dev.burooj.cockpitradio.shell

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.adb.AdbClientManager
import dev.burooj.cockpitradio.adb.AdbPairingService
import dev.burooj.cockpitradio.adb.isReady
import dev.burooj.cockpitradio.adb.unavailableMessage
import dev.burooj.cockpitradio.ssh.SshControl
import dev.burooj.cockpitradio.ssh.SshStatus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import javax.inject.Inject

data class AdbAccessStatus(
    /** Whether the user lets commands run elevated at all. */
    val allowed: Boolean,
    val developerOptions: Boolean,
    val wirelessDebugging: Boolean,
    val paired: Boolean,
    val pairing: Boolean,
    val ready: Boolean,
    val message: String,
    val lastError: String?,
)

data class ShellAccessStatus(
    val adb: AdbAccessStatus,
    val ssh: SshStatus,
    val nextStep: String?,
)

/** Changes to SSH; null leaves a setting as it is. */
data class SshChange(
    val enabled: Boolean? = null,
    val port: Int? = null,
    val addKey: String? = null,
    val removeKey: String? = null,
)

/** Turns on what the shell tools need. Failures are [McpToolException]s, as in every tool. */
interface ShellAccess {
    suspend fun status(): ShellAccessStatus

    suspend fun connectAdb(keepWithoutWifi: Boolean): ShellAccessStatus

    suspend fun startAdbPairing(): ShellAccessStatus

    suspend fun pairAdb(
        code: String,
        port: Int,
    ): ShellAccessStatus

    suspend fun changeSsh(change: SshChange): ShellAccessStatus
}

class RadioShellAccess
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val adb: AdbClientManager,
        private val ssh: SshControl,
        private val settings: SettingsRepository,
    ) : ShellAccess {
        override suspend fun status(): ShellAccessStatus {
            adb.refreshStatus()
            return describe(null)
        }

        override suspend fun connectAdb(keepWithoutWifi: Boolean): ShellAccessStatus {
            requireElevationAllowed()
            val found = adb.refreshStatus(forceRestartDiscovery = true)
            if (!found.availability.isReady) {
                throw McpToolException.ActionFailed(found.availability.unavailableMessage())
            }
            if (keepWithoutWifi && found.fixedTcpPort == null) {
                adb.switchToFixedTcpPort().getOrElse {
                    throw McpToolException.ActionFailed("ADB is connected, but port 5555 did not open: ${it.message}")
                }
            }
            return describe(null)
        }

        override suspend fun startAdbPairing(): ShellAccessStatus {
            requireElevationAllowed()
            if (adb.refreshStatus().availability.isReady) return describe("ADB is already paired and connected.")
            if (!developerOptions()) {
                open(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                return describe(
                    "Developer options are off. 'About phone' is now open: find 'Build number' (it may be under " +
                        "'Software information'), tap it seven times, then call this tool again.",
                )
            }
            val watching = runCatching { AdbPairingService.start(context) }.isSuccess
            open(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .putExtra(HIGHLIGHT_EXTRA, WIRELESS_DEBUGGING_ENTRY),
            )
            val steps =
                "Developer options is now open. Scroll down to 'Wireless debugging', open it, turn it on, and tap " +
                    "'Pair device with pairing code'. "
            return describe(
                steps +
                    if (watching) {
                        "Radio reads the code off the screen; then check the status."
                    } else {
                        "Then call this tool again with the 'code' and 'port' shown there."
                    },
            )
        }

        override suspend fun pairAdb(
            code: String,
            port: Int,
        ): ShellAccessStatus {
            requireElevationAllowed()
            adb.pair(code, port).getOrElse {
                throw McpToolException.ActionFailed(
                    "Pairing failed: ${it.message}. The code changes each time its window opens, and the window " +
                        "must stay open.",
                )
            }
            AdbPairingService.stop(context)
            return describe(null)
        }

        override suspend fun changeSsh(change: SshChange): ShellAccessStatus {
            try {
                change.port?.let { ssh.setPort(it) }
                change.addKey?.let { ssh.addKey(it) }
                change.removeKey?.let {
                    require(ssh.removeKey(it)) { "No key has the fingerprint '$it'." }
                }
                change.enabled?.let { ssh.setEnabled(it) }
            } catch (e: IllegalArgumentException) {
                throw McpToolException.InvalidParams(e.message ?: "SSH was not changed.")
            }
            return describe(null)
        }

        private suspend fun requireElevationAllowed() {
            if (!settings.getServerConfig().shellConfig.elevationEnabled) {
                throw McpToolException.PermissionDenied(ELEVATION_OFF)
            }
        }

        private fun open(intent: Intent) {
            runCatching { context.startActivity(intent.addFlags(FRESH_SCREEN)) }
                .onFailure { throw McpToolException.ActionFailed("Android did not open its settings: ${it.message}") }
        }

        private fun developerOptions(): Boolean =
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

        private suspend fun describe(nextStep: String?): ShellAccessStatus {
            val snapshot = adb.snapshot()
            val ready = snapshot.availability.isReady
            val access =
                AdbAccessStatus(
                    allowed = settings.getServerConfig().shellConfig.elevationEnabled,
                    developerOptions = developerOptions(),
                    wirelessDebugging = adb.isAdbWifiEnabled() == true,
                    paired = snapshot.paired,
                    pairing = snapshot.pairingActive,
                    ready = ready,
                    message = snapshot.availability.unavailableMessage(),
                    lastError = snapshot.lastError.takeUnless { ready },
                )
            val sshStatus = ssh.refresh()
            return ShellAccessStatus(access, sshStatus, nextStep ?: ShellNextStep.of(access, sshStatus))
        }

        private companion object {
            const val ELEVATION_OFF = "Refused: elevated commands are disabled in the app's Shell settings."

            /** Without the clear, Android shows settings again wherever they were last left, maybe past the entry. */
            const val FRESH_SCREEN = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK

            /** Makes Android's settings scroll to an entry and mark it. A phone that does not know it ignores it. */
            const val HIGHLIGHT_EXTRA = ":settings:fragment_args_key"
            const val WIRELESS_DEBUGGING_ENTRY = "toggle_adb_wireless"
        }
    }

/** The one thing to do next, or null when all that is turned on works. */
internal object ShellNextStep {
    fun of(
        adb: AdbAccessStatus,
        ssh: SshStatus,
    ): String? =
        when {
            !adb.allowed -> {
                "Elevated commands are off. Only the user can allow them, in Radio > Settings > Shell."
            }

            adb.pairing -> {
                "Radio is waiting for the pairing code: tap 'Pair device with pairing code' in Wireless debugging."
            }

            !adb.paired -> {
                "Pair ADB once with ${ShellAccessToolNames.ADB_PAIR}, so elevated commands work."
            }

            !adb.ready -> {
                "Connect ADB with ${ShellAccessToolNames.ADB_CONNECT}."
            }

            ssh.enabled && ssh.keys.isEmpty() -> {
                "SSH is on but has no key: give one with 'add_key' in ${ShellAccessToolNames.SSH}."
            }

            ssh.listeningOn?.startsWith(LOCAL) == true -> {
                "SSH answers on the phone itself only, as Radio's server does. To reach it from another device, " +
                    "change the binding address in Radio's settings."
            }

            else -> {
                null
            }
        }

    private const val LOCAL = "127.0.0.1:"
}

internal object ShellAccessJson {
    fun status(status: ShellAccessStatus): JsonObject =
        buildJsonObject {
            putJsonObject("adb") {
                put("allowed", status.adb.allowed)
                put("developer_options", status.adb.developerOptions)
                put("wireless_debugging", status.adb.wirelessDebugging)
                put("paired", status.adb.paired)
                put("pairing", status.adb.pairing)
                put("ready", status.adb.ready)
                put("message", status.adb.message)
                put("last_error", status.adb.lastError)
            }
            putJsonObject("ssh") {
                put("enabled", status.ssh.enabled)
                put("listening_on", status.ssh.listeningOn)
                put("port", status.ssh.port)
                put("host_key", status.ssh.hostKeyFingerprint)
                put("files", status.ssh.reachesFiles)
                putJsonArray("keys") {
                    status.ssh.keys.forEach { key ->
                        addJsonObject {
                            put("fingerprint", key.fingerprint)
                            put("type", key.type)
                            put("name", key.name)
                        }
                    }
                }
                put("error", status.ssh.error)
            }
            put("next_step", status.nextStep)
        }
}
