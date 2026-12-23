package dev.burooj.cockpitradio.adb

data class ExtractedPairingInfo(
    val code: String,
    val port: Int? = null,
)

/**
 * Extracts a 6-digit Wireless debugging pairing code (and optional port from IP:port)
 * from the visible text nodes of an Android Settings pairing dialog.
 */
object PairingCodeExtractor {
    private val DIALOG_MARKERS =
        listOf(
            "pair with device",
            "wi-fi pairing code",
            "wi\u2011fi pairing code",
            "wifi pairing code",
            "pairing code",
        )
    private val PAIRING_DIALOG_ONLY_MARKERS =
        listOf(
            "pair with device",
            "wi-fi pairing code",
            "wi\u2011fi pairing code",
            "wifi pairing code",
        )
    private val CODE_REGEX = Regex("""(?<!\d)(\d{6})(?!\d)""")
    private val ENDPOINT_REGEX = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}:(\d{2,5})\b""")
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535

    fun extract(
        packageName: String?,
        texts: List<String>,
    ): ExtractedPairingInfo? {
        if (packageName != null && packageName != SETTINGS_PACKAGE) return null
        val cleaned = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        val lowerJoined = cleaned.joinToString("\n").lowercase()
        if (DIALOG_MARKERS.none { lowerJoined.contains(it) }) return null

        val code =
            cleaned.firstNotNullOfOrNull { line ->
                if (line.matches(Regex("""\d{6}"""))) line else null
            } ?: CODE_REGEX.find(lowerJoined)?.groupValues?.get(1)
                ?: return null

        val port =
            cleaned.firstNotNullOfOrNull { line ->
                ENDPOINT_REGEX
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
                    ?.takeIf { it in MIN_PORT..MAX_PORT }
            }

        return ExtractedPairingInfo(code = code, port = port)
    }

    /**
     * Extracts the Wireless debugging connect port from the main Wireless debugging screen
     * (never from the "Pair with device" dialog, which shows the separate pairing port).
     */
    fun extractConnectPort(
        packageName: String?,
        texts: List<String>,
    ): Int? {
        if (packageName != null && packageName != SETTINGS_PACKAGE) return null
        val cleaned = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        val lowerJoined = cleaned.joinToString("\n").lowercase()
        if (PAIRING_DIALOG_ONLY_MARKERS.any { lowerJoined.contains(it) }) return null
        if (!lowerJoined.contains("wireless debugging")) return null
        return cleaned.firstNotNullOfOrNull { line ->
            ENDPOINT_REGEX
                .find(line)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?.takeIf { it in MIN_PORT..MAX_PORT }
        }
    }

    const val SETTINGS_PACKAGE = "com.android.settings"
}
