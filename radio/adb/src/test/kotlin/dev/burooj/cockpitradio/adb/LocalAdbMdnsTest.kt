package dev.burooj.cockpitradio.adb

import android.net.nsd.NsdManager
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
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
