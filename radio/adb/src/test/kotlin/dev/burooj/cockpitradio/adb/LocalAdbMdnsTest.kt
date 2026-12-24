package dev.burooj.cockpitradio.adb

import android.net.nsd.NsdManager
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAdbMdnsTest {
    private class FakeMulticastLock : MulticastLockHandle {
        var held = false
        var everHeld = false

        override fun acquire() {
            held = true
            everHeld = true
        }

        override fun release() {
            held = false
        }
    }

    private val lock = FakeMulticastLock()
    private var inUse = true
    private val mdns =
        LocalAdbMdns(
            nsdManager = mockk<NsdManager>(relaxed = true),
            serviceType = LocalAdbMdns.TLS_CONNECT,
            multicastLock = lock,
        )

    @Test
    fun `holds no multicast lock after a lookup that found nothing`() =
        runBlocking {
            assertNull(mdns.awaitPort(timeoutMs = 50L))

            assertTrue(lock.everHeld)
            assertFalse(lock.held)
        }

    @Test
    fun `does not answer with a cached port that nothing holds any more`() =
        runBlocking {
            val stale =
                LocalAdbMdns(
                    nsdManager = mockk<NsdManager>(relaxed = true),
                    serviceType = LocalAdbMdns.TLS_CONNECT,
                    multicastLock = lock,
                    localAddresses = { setOf("192.0.2.10") },
                    portInUse = { inUse },
                )
            stale.start()
            stale.onResolved("adb-test", setOf("192.0.2.10"), 40001)
            assertEquals(40001, stale.awaitPort(timeoutMs = 50L))

            inUse = false
            assertNull(stale.awaitPort(timeoutMs = 50L))
        }

    @Test
    fun `a lookup that ends leaves discovery to the one still waiting`() =
        runBlocking {
            val first = async(Dispatchers.IO) { mdns.awaitPort(timeoutMs = 300L) }
            delay(100)
            val second = async(Dispatchers.IO) { mdns.awaitPort(timeoutMs = 2_000L) }
            assertNull(first.await())
            delay(200)

            assertTrue(lock.held, "discovery stopped under the second lookup")
            second.cancelAndJoin()
            assertFalse(lock.held)
        }

    @Test
    fun `releases the multicast lock when discovery cannot start`() {
        val listener = mdns.newDiscoveryListener()

        lock.acquire()
        listener.onStartDiscoveryFailed(LocalAdbMdns.TLS_CONNECT, 0)

        assertFalse(lock.held)
    }

    @Test
    fun `a late callback from a stopped discovery leaves the new one its lock`() {
        val old = mdns.newDiscoveryListener()
        mdns.start()
        mdns.restart()

        old.onDiscoveryStopped(LocalAdbMdns.TLS_CONNECT)

        assertTrue(lock.held)
        mdns.stop()
        assertFalse(lock.held)
    }
}
