package dev.burooj.cockpitradio.adb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections

/**
 * Pure JVM-friendly port scanning and self-repair logic for local Wireless debugging (`127.0.0.1`).
 */
object AdbPortScanner {
    val DEFAULT_EPHEMERAL_RANGE: IntRange = 32768..60999
    private const val EPHEMERAL_RANGE_PATH = "/proc/sys/net/ipv4/ip_local_port_range"
    private const val DEFAULT_WORKERS = 4

    /** Its own threads, so a scan cannot starve the IO dispatcher the MCP server answers on. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scanDispatcher = Dispatchers.IO.limitedParallelism(DEFAULT_WORKERS)

    fun parseEphemeralPortRange(text: String?): IntRange {
        if (text.isNullOrBlank()) return DEFAULT_EPHEMERAL_RANGE
        val parts = text.trim().split(Regex("\\s+"))
        if (parts.size < 2) return DEFAULT_EPHEMERAL_RANGE
        val start = parts[0].toIntOrNull() ?: return DEFAULT_EPHEMERAL_RANGE
        val end = parts[1].toIntOrNull() ?: return DEFAULT_EPHEMERAL_RANGE
        if (start !in 1..65535 || end !in start..65535) return DEFAULT_EPHEMERAL_RANGE
        return start..end
    }

    fun readEphemeralPortRange(): IntRange =
        runCatching { parseEphemeralPortRange(File(EPHEMERAL_RANGE_PATH).readText()) }
            .getOrDefault(DEFAULT_EPHEMERAL_RANGE)

    /**
     * Returns the ports in [range] that something on this phone holds, stopping once [budgetMs] elapses.
     * These are only candidates: the caller still has to connect to each and check who answers.
     */
    suspend fun scanOpenPorts(
        range: IntRange = readEphemeralPortRange(),
        excludePorts: Set<Int> = emptySet(),
        budgetMs: Long = 5_000L,
        workers: Int = DEFAULT_WORKERS,
        nowMs: () -> Long = System::currentTimeMillis,
        isOpen: (port: Int) -> Boolean = ::isPortTaken,
    ): List<Int> {
        if (range.isEmpty() || budgetMs <= 0L) return emptyList()
        val deadline = nowMs() + budgetMs
        val total = range.last - range.first + 1
        val workerCount = workers.coerceIn(1, total)
        val openPorts = Collections.synchronizedList(mutableListOf<Int>())

        coroutineScope {
            val jobs =
                (0 until workerCount).map { workerIdx ->
                    async(scanDispatcher) {
                        var port = range.first + workerIdx
                        while (port <= range.last && nowMs() < deadline) {
                            if (port !in excludePorts && isOpen(port)) {
                                openPorts.add(port)
                            }
                            port += workerCount
                        }
                    }
                }
            jobs.awaitAll()
        }

        return openPorts.sorted()
    }

    /**
     * Tries to bind [port], without listening on it, rather than connecting to it. On Android every
     * `connect()` goes through netd, which with the screen off made a connect scan of the ephemeral
     * range take minutes on a Galaxy S10; binding covers the same range in about a second.
     */
    fun isPortTaken(port: Int): Boolean =
        try {
            Socket().use { it.bind(InetSocketAddress(port)) }
            false
        } catch (_: BindException) {
            true
        } catch (_: IOException) {
            false
        }
}

sealed interface RepairTlsProbeResult {
    data object Connected : RepairTlsProbeResult

    data class AuthRejected(
        val message: String,
    ) : RepairTlsProbeResult

    data class Failed(
        val message: String,
    ) : RepairTlsProbeResult
}

sealed interface AdbRepairResult {
    data class Recovered(
        val port: Int,
        val source: AdbPortSource,
        val elapsedMs: Long,
    ) : AdbRepairResult

    data class Failed(
        val availability: AdbAvailability,
        val elapsedMs: Long,
    ) : AdbRepairResult
}

/**
 * Coordinates bounded on-demand self-repair of the local Wireless debugging TLS port.
 *
 * Extracted from [AdbClientManager] so every failure reason, Wi-Fi/permission check,
 * mDNS fallback, and wrong-port TLS guard can be unit-tested on the JVM.
 */
object AdbSelfRepair {
    const val DEFAULT_BUDGET_MS = 10_000L
    const val ENABLE_POLL_BUDGET_MS = 2_000L
    const val ENABLE_POLL_STEP_MS = 150L
    const val MDNS_WAIT_MS = 2_000L
    const val MAX_SCAN_BUDGET_MS = 5_000L
    const val SCANS_AFTER_ENABLING = 3
    const val RESCAN_PAUSE_MS = 500L

    @Suppress("LongParameterList", "ReturnCount")
    suspend fun repair(
        budgetMs: Long = DEFAULT_BUDGET_MS,
        excludingPorts: Set<Int> = emptySet(),
        rejectedBefore: Int = 0,
        nowMs: () -> Long = System::currentTimeMillis,
        sleepMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
        isWifiConnected: () -> Boolean,
        isAdbWifiEnabled: () -> Boolean?,
        hasWriteSecureSettings: () -> Boolean,
        enableAdbWifi: () -> Boolean,
        awaitMdnsPort: suspend (timeoutMs: Long) -> Int?,
        ephemeralRange: IntRange = AdbPortScanner.DEFAULT_EPHEMERAL_RANGE,
        scanOpenPorts: suspend (range: IntRange, exclude: Set<Int>, budgetMs: Long) -> List<Int>,
        tryTlsConnect: suspend (port: Int) -> RepairTlsProbeResult,
    ): AdbRepairResult {
        val startedAt = nowMs()
        val deadline = startedAt + budgetMs
        val tried = excludingPorts.toMutableSet()

        fun remaining(): Long = (deadline - nowMs()).coerceAtLeast(0L)

        fun elapsed(): Long = (nowMs() - startedAt).coerceAtLeast(0L)

        if (!isWifiConnected()) {
            return AdbRepairResult.Failed(
                AdbAvailability.WirelessDebuggingOff(
                    "No Wi-Fi connection, so Wireless debugging cannot run.",
                ),
                elapsed(),
            )
        }

        var scans = 1
        if (isAdbWifiEnabled() == false) {
            // adbd takes a moment to listen after the setting flips, so one empty scan is not the answer.
            scans = SCANS_AFTER_ENABLING
            if (!hasWriteSecureSettings()) {
                return AdbRepairResult.Failed(
                    AdbAvailability.WirelessDebuggingOff(
                        "Wireless debugging is off and WRITE_SECURE_SETTINGS permission is missing, " +
                            "so Radio cannot re-enable it automatically.",
                    ),
                    elapsed(),
                )
            }
            enableAdbWifi()
            val enableDeadline = minOf(deadline, nowMs() + ENABLE_POLL_BUDGET_MS)
            var enabled = isAdbWifiEnabled() == true
            while (!enabled && nowMs() < enableDeadline) {
                val wait = minOf(ENABLE_POLL_STEP_MS, (enableDeadline - nowMs()).coerceAtLeast(0L))
                if (wait > 0L) sleepMs(wait)
                enabled = isAdbWifiEnabled() == true
            }
            if (!enabled) {
                return AdbRepairResult.Failed(
                    AdbAvailability.WirelessDebuggingOff(
                        "Wireless debugging stayed off after Radio set adb_wifi_enabled=1. " +
                            "Unlock the phone and approve the \"Allow wireless debugging on this network\" prompt.",
                    ),
                    elapsed(),
                )
            }
        }

        var authRejectedCount = rejectedBefore

        suspend fun probe(port: Int): RepairTlsProbeResult =
            withTimeoutOrNull(remaining()) { tryTlsConnect(port) }
                ?: RepairTlsProbeResult.Failed("ran out of time on port $port")

        // Step 1: Try mDNS briefly (always stops discovery & releases MulticastLock inside awaitMdnsPort).
        val mdnsBudget = minOf(MDNS_WAIT_MS, remaining())
        if (mdnsBudget > 0L) {
            val mdnsPort = awaitMdnsPort(mdnsBudget)
            if (mdnsPort != null && mdnsPort in 1..65535 && tried.add(mdnsPort)) {
                when (probe(mdnsPort)) {
                    RepairTlsProbeResult.Connected -> {
                        return AdbRepairResult.Recovered(mdnsPort, AdbPortSource.MDNS, elapsed())
                    }

                    is RepairTlsProbeResult.AuthRejected -> {
                        authRejectedCount++
                    }

                    is RepairTlsProbeResult.Failed -> {
                        Unit
                    }
                }
            }
        }

        // Step 2: mDNS stayed silent (or its port failed) — scan ephemeral loopback range.
        var openCount = 0
        for (scan in 1..scans) {
            if (scan > 1) sleepMs(minOf(RESCAN_PAUSE_MS, remaining()))
            val scanBudget = minOf(MAX_SCAN_BUDGET_MS, remaining())
            if (scanBudget <= 0L) break
            val openPorts = scanOpenPorts(ephemeralRange, tried.toSet(), scanBudget)
            openCount += openPorts.size
            for (port in openPorts) {
                if (remaining() <= 0L) break
                if (!tried.add(port)) continue
                when (probe(port)) {
                    RepairTlsProbeResult.Connected -> {
                        return AdbRepairResult.Recovered(port, AdbPortSource.PORT_SCAN, elapsed())
                    }

                    is RepairTlsProbeResult.AuthRejected -> {
                        authRejectedCount++
                    }

                    is RepairTlsProbeResult.Failed -> {
                        Unit
                    }
                }
            }
        }

        // Step 3: Re-check environment so the message pinpoints the real blocker.
        val availability =
            when {
                !isWifiConnected() -> {
                    AdbAvailability.WirelessDebuggingOff(
                        "Wi-Fi disconnected while Radio was repairing Wireless debugging.",
                    )
                }

                isAdbWifiEnabled() == false -> {
                    AdbAvailability.WirelessDebuggingOff(
                        "Android turned Wireless debugging back off. Unlock the phone and approve the " +
                            "\"Allow wireless debugging on this network\" prompt.",
                    )
                }

                authRejectedCount > 0 -> {
                    AdbAvailability.ConnectionFailed(
                        "Found $authRejectedCount local port(s) that rejected Radio's TLS key during repair " +
                            "(mDNS silent; scanned ${ephemeralRange.first}-${ephemeralRange.last}).",
                    )
                }

                else -> {
                    AdbAvailability.ConnectPortUnknown(
                        "mDNS silent; scanned ${ephemeralRange.first}-${ephemeralRange.last} " +
                            "($openCount open port(s), none completed ADB TLS with Radio's key). " +
                            "Approve the \"Allow wireless debugging on this network\" prompt if shown.",
                    )
                }
            }
        return AdbRepairResult.Failed(availability, elapsed())
    }
}
