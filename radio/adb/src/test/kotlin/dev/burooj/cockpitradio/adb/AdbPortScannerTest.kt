package dev.burooj.cockpitradio.adb

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket

class AdbPortScannerTest {
    @Test
    fun `parseEphemeralPortRange parses valid procfs values and falls back on bad input`() {
        assertEquals(32768..60999, AdbPortScanner.parseEphemeralPortRange("32768\t60999\n"))
        assertEquals(40000..50000, AdbPortScanner.parseEphemeralPortRange("40000 50000"))
        assertEquals(AdbPortScanner.DEFAULT_EPHEMERAL_RANGE, AdbPortScanner.parseEphemeralPortRange(null))
        assertEquals(AdbPortScanner.DEFAULT_EPHEMERAL_RANGE, AdbPortScanner.parseEphemeralPortRange("bad"))
        assertEquals(AdbPortScanner.DEFAULT_EPHEMERAL_RANGE, AdbPortScanner.parseEphemeralPortRange("50000 40000"))
        assertEquals(AdbPortScanner.DEFAULT_EPHEMERAL_RANGE, AdbPortScanner.parseEphemeralPortRange("0 65535"))
    }

    @Test
    fun `scanOpenPorts finds open ports excluding specified ones`() =
        runBlocking {
            val open = setOf(40001, 40005, 40010)
            val result =
                AdbPortScanner.scanOpenPorts(
                    range = 40000..40012,
                    excludePorts = setOf(40005),
                    budgetMs = 2_000L,
                    workers = 4,
                    isOpen = { port -> port in open },
                )
            assertEquals(listOf(40001, 40010), result)
        }

    @Test
    fun `the default probe finds a port that something is listening on`() =
        runBlocking {
            ServerSocket(0).use { server ->
                val port = server.localPort

                val found = AdbPortScanner.scanOpenPorts(range = port..port)

                assertEquals(listOf(port), found)
            }
        }

    @Test
    fun `self-repair fails immediately when Wi-Fi is disconnected`() =
        runBlocking {
            var scanned = false
            val result =
                AdbSelfRepair.repair(
                    isWifiConnected = { false },
                    isAdbWifiEnabled = { false },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = { error("should not be called") },
                    awaitMdnsPort = { error("should not be called") },
                    scanOpenPorts = { _, _, _ ->
                        scanned = true
                        emptyList()
                    },
                    tryTlsConnect = { error("should not be called") },
                )
            assertFalse(scanned)
            assertTrue(result is AdbRepairResult.Failed)
            val msg = (result as AdbRepairResult.Failed).availability.unavailableMessage()
            assertTrue(msg.contains("Wi-Fi", ignoreCase = true))
        }

    @Test
    fun `self-repair reports missing WRITE_SECURE_SETTINGS when wireless debugging is off`() =
        runBlocking {
            val result =
                AdbSelfRepair.repair(
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { false },
                    hasWriteSecureSettings = { false },
                    enableAdbWifi = { error("should not be called") },
                    awaitMdnsPort = { error("should not be called") },
                    scanOpenPorts = { _, _, _ -> error("should not be called") },
                    tryTlsConnect = { error("should not be called") },
                )
            assertTrue(result is AdbRepairResult.Failed)
            val msg = (result as AdbRepairResult.Failed).availability.unavailableMessage()
            assertTrue(msg.contains("WRITE_SECURE_SETTINGS"))
        }

    @Test
    fun `self-repair reports allow-on-network prompt when Android flips setting back off`() =
        runBlocking {
            var clock = 0L
            var enableCalls = 0
            val result =
                AdbSelfRepair.repair(
                    budgetMs = 5_000L,
                    nowMs = { clock },
                    sleepMs = { clock += it },
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { false },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = {
                        enableCalls++
                        false
                    },
                    awaitMdnsPort = { null },
                    scanOpenPorts = { _, _, _ -> emptyList() },
                    tryTlsConnect = { RepairTlsProbeResult.Failed("nope") },
                )
            assertEquals(1, enableCalls)
            assertTrue(result is AdbRepairResult.Failed)
            val msg = (result as AdbRepairResult.Failed).availability.unavailableMessage()
            assertTrue(msg.contains("Allow wireless debugging on this network"))
        }

    @Test
    fun `self-repair uses mDNS port without scanning when TLS succeeds`() =
        runBlocking {
            var scanned = false
            val result =
                AdbSelfRepair.repair(
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { true },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = { true },
                    awaitMdnsPort = { 41234 },
                    scanOpenPorts = { _, _, _ ->
                        scanned = true
                        emptyList()
                    },
                    tryTlsConnect = { port ->
                        if (port == 41234) RepairTlsProbeResult.Connected else RepairTlsProbeResult.Failed("wrong")
                    },
                )
            assertFalse(scanned)
            assertTrue(result is AdbRepairResult.Recovered)
            val recovered = result as AdbRepairResult.Recovered
            assertEquals(41234, recovered.port)
            assertEquals(AdbPortSource.MDNS, recovered.source)
        }

    @Test
    fun `self-repair ignores non-adbd open ports and recovers real TLS port`() =
        runBlocking {
            var wifiEnabled = false
            val probed = mutableListOf<Int>()
            val result =
                AdbSelfRepair.repair(
                    nowMs = { 0L },
                    sleepMs = { },
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { wifiEnabled },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = {
                        wifiEnabled = true
                        true
                    },
                    awaitMdnsPort = { null },
                    ephemeralRange = 39000..41000,
                    scanOpenPorts = { _, _, _ -> listOf(39111, 39222, 40333) },
                    tryTlsConnect = { port ->
                        probed += port
                        when (port) {
                            39111 -> RepairTlsProbeResult.Failed("not tls")
                            39222 -> RepairTlsProbeResult.AuthRejected("other service")
                            40333 -> RepairTlsProbeResult.Connected
                            else -> RepairTlsProbeResult.Failed("unexpected")
                        }
                    },
                )
            assertEquals(listOf(39111, 39222, 40333), probed)
            assertTrue(result is AdbRepairResult.Recovered)
            val recovered = result as AdbRepairResult.Recovered
            assertEquals(40333, recovered.port)
            assertEquals(AdbPortSource.PORT_SCAN, recovered.source)
        }

    @Test
    fun `self-repair reports TLS rejection when no scanned port succeeds`() =
        runBlocking {
            val result =
                AdbSelfRepair.repair(
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { true },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = { true },
                    awaitMdnsPort = { null },
                    ephemeralRange = 39000..41000,
                    scanOpenPorts = { _, _, _ -> listOf(39999) },
                    tryTlsConnect = { RepairTlsProbeResult.AuthRejected("rejected") },
                )
            assertTrue(result is AdbRepairResult.Failed)
            val msg = (result as AdbRepairResult.Failed).availability.unavailableMessage()
            assertTrue(msg.contains("rejected Radio's TLS key"))
        }

    @Test
    fun `self-repair respects overall time budget`() =
        runBlocking {
            var clock = 0L
            val result =
                AdbSelfRepair.repair(
                    budgetMs = 3_000L,
                    nowMs = { clock },
                    sleepMs = { clock += it },
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { true },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = { true },
                    awaitMdnsPort = {
                        clock += 2_000L
                        null
                    },
                    scanOpenPorts = { _, _, budgetMs ->
                        assertEquals(1_000L, budgetMs)
                        clock += 1_000L
                        listOf(40001)
                    },
                    tryTlsConnect = { error("should stop once budget is exhausted") },
                )
            assertTrue(result is AdbRepairResult.Failed)
            assertEquals(3_000L, (result as AdbRepairResult.Failed).elapsedMs)
        }

    @Test
    fun `self-repair cuts off a probe that outlasts the budget`() =
        runBlocking {
            val startedAt = System.currentTimeMillis()
            val result =
                AdbSelfRepair.repair(
                    budgetMs = 300L,
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { true },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = { true },
                    awaitMdnsPort = { null },
                    scanOpenPorts = { _, _, _ -> listOf(40001) },
                    tryTlsConnect = {
                        delay(10_000L)
                        RepairTlsProbeResult.Connected
                    },
                )
            assertTrue(result is AdbRepairResult.Failed)
            assertTrue(System.currentTimeMillis() - startedAt < 5_000L)
        }

    @Test
    fun `self-repair scans again when adbd is slow to listen after being switched on`() =
        runBlocking {
            var enabled = false
            var scans = 0
            val result =
                AdbSelfRepair.repair(
                    nowMs = { 0L },
                    sleepMs = { },
                    isWifiConnected = { true },
                    isAdbWifiEnabled = { enabled },
                    hasWriteSecureSettings = { true },
                    enableAdbWifi = {
                        enabled = true
                        true
                    },
                    awaitMdnsPort = { null },
                    scanOpenPorts = { _, _, _ -> if (++scans == 1) emptyList() else listOf(40333) },
                    tryTlsConnect = { RepairTlsProbeResult.Connected },
                )
            assertEquals(40333, (result as AdbRepairResult.Recovered).port)
        }
}
