package dev.burooj.cockpitradio.adb

enum class AdbPortSource {
    MDNS,
    TCP_FIXED,
    LAST_KNOWN,
    PORT_SCAN,
}

/** Availability of Radio's built-in local ADB client (127.0.0.1). */
sealed interface AdbAvailability {
    data class Ready(
        val port: Int,
        val source: AdbPortSource,
    ) : AdbAvailability

    data class NotPaired(
        val reason: String = "Built-in ADB has not been paired with this phone yet.",
    ) : AdbAvailability

    data class WirelessDebuggingOff(
        val reason: String = "Wireless debugging is turned off.",
    ) : AdbAvailability

    data class ConnectPortUnknown(
        val reason: String = "No local ADB port was found on 127.0.0.1.",
    ) : AdbAvailability

    data class KeyError(
        val reason: String,
    ) : AdbAvailability

    data class ConnectionFailed(
        val reason: String,
    ) : AdbAvailability
}

val AdbAvailability.isReady: Boolean
    get() = this is AdbAvailability.Ready

/** Paired with a good key but no working port right now: running a command repairs it on demand. */
val AdbAvailability.canRepair: Boolean
    get() =
        this is AdbAvailability.WirelessDebuggingOff ||
            this is AdbAvailability.ConnectPortUnknown ||
            this is AdbAvailability.ConnectionFailed

/**
 * Actionable English message describing what is missing and how to fix it.
 * Used when elevated shell commands cannot run through built-in ADB.
 */
fun AdbAvailability.unavailableMessage(): String =
    when (this) {
        is AdbAvailability.Ready -> {
            "Built-in ADB is ready on 127.0.0.1:$port (${source.name.lowercase()})."
        }

        is AdbAvailability.NotPaired -> {
            "Built-in ADB is not paired. Open Radio > Settings > Shell > Built-in ADB, tap Pair, " +
                "then open Developer options > Wireless debugging > Pair device with pairing code."
        }

        is AdbAvailability.WirelessDebuggingOff -> {
            "$reason (No fixed TCP ADB port is listening on 127.0.0.1.) " +
                "Turn on Wireless debugging in Developer options, or enable fixed port 5555 while connected."
        }

        is AdbAvailability.ConnectPortUnknown -> {
            "Built-in ADB could not find a local adbd port on 127.0.0.1 ($reason). " +
                "Check that Wireless debugging is turned on in Developer options, then tap Refresh in Settings > Shell."
        }

        is AdbAvailability.KeyError -> {
            "Built-in ADB key error: $reason. Clear the key and pair again in Radio > Settings > Shell > Built-in ADB."
        }

        is AdbAvailability.ConnectionFailed -> {
            "Built-in ADB connection failed: $reason. Ensure Wireless debugging is on; " +
                "if the phone revoked pairing, clear the key and pair again in Settings > Shell."
        }
    }

data class AdbStatusSnapshot(
    val paired: Boolean,
    val availability: AdbAvailability,
    val connectPort: Int?,
    val fixedTcpPort: Int?,
    val writeSecureSettingsGranted: Boolean,
    val pairingActive: Boolean,
    val lastError: String?,
)
