package dev.burooj.cockpitradio.adb

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LocalAdbMdnsTest {
    private class FakeMulticastLock : MulticastLockHandle {
        var acquires = 0
        var releases = 0

        override fun acquire() {
            acquires++
        }

        override fun release() {
            releases++
        }
    }

    @Test
    fun `releases multicast lock on discovery failure callbacks and stop`() {
        val lock = FakeMulticastLock()
        val mdns =
            LocalAdbMdns(
                nsdManager = null,
                serviceType = LocalAdbMdns.TLS_CONNECT,
                multicastLock = lock,
            )
        val listener = mdns.newDiscoveryListener()

        listener.onStartDiscoveryFailed(LocalAdbMdns.TLS_CONNECT, 0)
        assertEquals(1, lock.releases)

        listener.onStopDiscoveryFailed(LocalAdbMdns.TLS_CONNECT, 0)
        assertEquals(2, lock.releases)

        listener.onDiscoveryStopped(LocalAdbMdns.TLS_CONNECT)
        assertEquals(3, lock.releases)

        mdns.stop()
        assertEquals(4, lock.releases)
    }

    @Test
    fun `awaitPort releases multicast lock when discovery times out`() =
        runBlocking {
            val lock = FakeMulticastLock()
            val mdns =
                LocalAdbMdns(
                    nsdManager = null,
                    serviceType = LocalAdbMdns.TLS_CONNECT,
                    multicastLock = lock,
                )
            val found = mdns.awaitPort(timeoutMs = 50L)
            assertNull(found)
            assertEquals(0, lock.acquires)
            assertEquals(2, lock.releases) // restart() calls stop(), finally calls stop()
        }
}
