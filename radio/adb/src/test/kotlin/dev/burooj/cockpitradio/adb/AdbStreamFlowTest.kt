package dev.burooj.cockpitradio.adb

import io.github.muntashirakon.adb.AdbConnection
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Data in both directions through the real library: SSH copies files of any size over it. */
@Timeout(30)
class AdbStreamFlowTest {
    private fun <T> withShell(
        adbd: FakeAdbd,
        block: (ShellV2Stream) -> T,
    ): T {
        val identity = testKeyStore().loadOrCreateIdentity()
        return AdbConnection.create("127.0.0.1", adbd.port, identity.privateKey, identity.certificate, 31).use {
            assertTrue(it.connect(5, TimeUnit.SECONDS, true))
            val stream = it.open("shell,v2,raw:copy")
            block(ShellV2Stream(AdbStreamInput(stream), stream.openOutputStream(), stream))
        }
    }

    @Test
    fun `a command that prints faster than it is read has to wait`() {
        val chunk = ByteArray(256 * 1024) { it.toByte() }
        val sent = AtomicInteger()
        val stalled = CountDownLatch(1)
        FakeAdbd {
            accept()
            repeat(CHUNKS) {
                write(shellPacket(ShellV2Stream.ID_STDOUT, chunk))
                sent.incrementAndGet()
                if (!asksForMore.tryAcquire(1, TimeUnit.SECONDS)) {
                    stalled.countDown()
                    asksForMore.acquire()
                }
            }
            write(shellPacket(ShellV2Stream.ID_EXIT, byteArrayOf(0)))
        }.use { adbd ->
            withShell(adbd) { shell ->
                assertTrue(stalled.await(10, TimeUnit.SECONDS), "nothing held the command back")
                assertTrue(sent.get() <= 6, "${sent.get()} chunks of 256 KB were taken in unread")

                repeat(CHUNKS) { assertArrayEquals(chunk, (shell.read() as ShellV2Packet.StdOut).payload) }
                assertEquals(0, (shell.read() as ShellV2Packet.Exit).exitCode)
            }
        }
    }

    @Test
    fun `input reaches the command whole and in order`() {
        val data = ByteArray(300_000) { (it % 251).toByte() }
        FakeAdbd {
            accept()
            var got = ByteArray(0)
            while (true) {
                val packet = received.take()
                if (packet[0].toInt() == ShellV2Stream.ID_CLOSE_STDIN) break
                got += packet.copyOfRange(5, packet.size)
            }
            finishWith(if (got.contentEquals(data)) 0 else 1)
        }.use { adbd ->
            withShell(adbd) { shell ->
                shell.writeStdin(data)
                shell.closeStdin()

                assertEquals(0, (shell.read() as ShellV2Packet.Exit).exitCode)
            }
        }
    }

    private fun FakeAdbd.FakeStream.finishWith(exit: Int) = write(shellPacket(ShellV2Stream.ID_EXIT, byteArrayOf(exit.toByte())))

    @Test
    fun `a terminal type cannot smuggle anything into the request`() {
        assertEquals("shell,v2,TERM=xterm-256color,pty", AdbTerminal("xterm-256color").service)
        assertEquals("shell,v2,TERM=xrawid,pty", AdbTerminal("x,raw:id").service)
        assertFalse(AdbTerminal("").service.contains("TERM=,"))
    }

    private companion object {
        const val CHUNKS = 12
    }
}
