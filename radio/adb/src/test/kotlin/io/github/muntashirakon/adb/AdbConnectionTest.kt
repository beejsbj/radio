package io.github.muntashirakon.adb

import dev.burooj.cockpitradio.adb.FakeAdbd
import dev.burooj.cockpitradio.adb.testKeyStore
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.TimeUnit

/** In the library's package, to slow down its package-private sendPacket. */
@Timeout(10)
class AdbConnectionTest {
    /** A connection whose every reply arrives before the caller gets to wait for it. */
    private fun withSlowSender(
        adbd: FakeAdbd,
        block: (AdbConnection) -> Unit,
    ) {
        val identity = testKeyStore().loadOrCreateIdentity()
        AdbConnection.create("127.0.0.1", adbd.port, identity.privateKey, identity.certificate, API_31).use { real ->
            assertTrue(real.connect(5, TimeUnit.SECONDS, true))
            val slow = spyk(real)
            every { slow.sendPacket(any()) } answers {
                callOriginal()
                Thread.sleep(REPLY_WINS_MS)
            }
            block(slow)
        }
    }

    @Test
    fun `a reply that comes before the wait is not lost`() {
        FakeAdbd { accept() }.use { adbd ->
            withSlowSender(adbd) { assertFalse(it.open("shell,v2,raw:quick").isClosed) }
        }
    }

    @Test
    fun `a service that starts and ends before the wait did start`() {
        FakeAdbd {
            accept()
            closeStream()
        }.use { adbd ->
            withSlowSender(adbd) { assertTrue(it.open("shell,v2,raw:quick").isClosed) }
        }
    }

    @Test
    fun `a refusal is told apart from a broken connection`() {
        FakeAdbd { if (it == "refused") refuse() else hangUp() }.use { adbd ->
            withSlowSender(adbd) { connection ->
                assertThrows(AdbStreamRefusedException::class.java) { connection.open("shell,v2,raw:refused") }
                val broken = assertThrows(IOException::class.java) { connection.open("shell,v2,raw:broken") }
                assertFalse(broken is AdbStreamRefusedException, broken.toString())
            }
        }
    }

    private companion object {
        const val API_31 = 31
        const val REPLY_WINS_MS = 50L
    }
}
