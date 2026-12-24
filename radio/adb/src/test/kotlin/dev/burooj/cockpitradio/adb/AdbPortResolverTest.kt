package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AdbPortResolverTest {
    @Test
    fun `prefers mDNS over fixed and last known ports`() {
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = 39111,
                fixedTcpPort = 5555,
                fixedPortMatchesBoot = true,
                lastConnectPort = 40000,
                defaultFixedPort = 5555,
                isReachable = { true },
            )
        assertEquals(39111 to AdbPortSource.MDNS, result)
    }

    @Test
    fun `falls back to fixed TCP port on matching boot when mDNS is absent`() {
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = null,
                fixedTcpPort = 5556,
                fixedPortMatchesBoot = true,
                lastConnectPort = 40000,
                defaultFixedPort = 5555,
                isReachable = { it == 5556 || it == 40000 },
            )
        assertEquals(5556 to AdbPortSource.TCP_FIXED, result)
    }

    @Test
    fun `skips stale fixed TCP port after reboot`() {
        val probed = mutableListOf<Int>()
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = null,
                fixedTcpPort = 5556,
                fixedPortMatchesBoot = false,
                lastConnectPort = 40000,
                defaultFixedPort = 5555,
                isReachable = { port ->
                    probed += port
                    port == 40000
                },
            )
        assertEquals(40000 to AdbPortSource.LAST_KNOWN, result)
        assertEquals(listOf(40000), probed)
    }

    @Test
    fun `falls back to default fixed port 5555 when others are unreachable`() {
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = 39111,
                fixedTcpPort = null,
                fixedPortMatchesBoot = false,
                lastConnectPort = 40000,
                defaultFixedPort = 5555,
                isReachable = { it == 5555 },
            )
        assertEquals(5555 to AdbPortSource.TCP_FIXED, result)
    }

    @Test
    fun `returns null when no port is reachable`() {
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = 39111,
                fixedTcpPort = 5555,
                fixedPortMatchesBoot = true,
                lastConnectPort = 5555,
                defaultFixedPort = 5555,
                isReachable = { false },
            )
        assertNull(result)
    }

    @Test
    fun `deduplicates repeated candidate ports`() {
        val probed = mutableListOf<Int>()
        AdbPortResolver.chooseReachable(
            mdnsPort = 5555,
            fixedTcpPort = 5555,
            fixedPortMatchesBoot = true,
            lastConnectPort = 5555,
            defaultFixedPort = 5555,
            isReachable = {
                probed += it
                false
            },
        )
        assertEquals(listOf(5555), probed)
    }

    @Test
    fun `skips excluded ports when testing wireless repair`() {
        val probed = mutableListOf<Int>()
        val result =
            AdbPortResolver.chooseReachable(
                mdnsPort = null,
                fixedTcpPort = 5555,
                fixedPortMatchesBoot = true,
                lastConnectPort = 5555,
                defaultFixedPort = 5555,
                excludePorts = setOf(5555),
                isReachable = {
                    probed += it
                    true
                },
            )
        assertNull(result)
        assertEquals(emptyList<Int>(), probed)
    }
}
