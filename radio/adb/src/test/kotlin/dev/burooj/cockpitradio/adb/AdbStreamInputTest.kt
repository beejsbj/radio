package dev.burooj.cockpitradio.adb

import io.github.muntashirakon.adb.AdbConnection
import io.github.muntashirakon.adb.AdbStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** adbd's close can arrive while a finished command's output is still buffered in libadb. */
@Timeout(20)
class AdbStreamInputTest {
    private val output = "x".repeat(200_000)

    private fun <T> withClosedStreamHalfRead(
        read: (AdbStream, ShellV2Stream) -> T,
        input: (AdbStream) -> java.io.InputStream,
    ): T {
        val headerRead = CountDownLatch(1)
        FakeAdbd {
            accept()
            write(shellPackets(output, 0))
            headerRead.await(5, TimeUnit.SECONDS)
            closeStream()
        }.use { adbd ->
            val identity = testKeyStore().loadOrCreateIdentity()
            AdbConnection
                .create("127.0.0.1", adbd.port, identity.privateKey, identity.certificate, API_31)
                .use { connection ->
                    assertTrue(connection.connect(5, TimeUnit.SECONDS, true))
                    val stream = connection.open("shell,v2,raw:big")
                    val source = input(stream)
                    // Take one byte, so the packet now sits in libadb's buffer, then let the close land.
                    val first = source.read()
                    headerRead.countDown()
                    while (!stream.isClosed) Thread.sleep(5)
                    val rest =
                        object : java.io.InputStream() {
                            private var pending = true

                            override fun read(): Int = error("unused")

                            override fun read(
                                b: ByteArray,
                                off: Int,
                                len: Int,
                            ): Int {
                                if (!pending) return source.read(b, off, len)
                                pending = false
                                b[off] = first.toByte()
                                return 1
                            }
                        }
                    return read(stream, ShellV2Stream(rest) {})
                }
        }
    }

    @Test
    fun `keeps the output that arrived before the close`() {
        val result = withClosedStreamHalfRead({ _, shell -> shell.readAll() }, ::AdbStreamInput)

        assertEquals(output, result.output)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun `the library's own input stream drops it, which is why it is not used`() {
        val failure =
            withClosedStreamHalfRead({ _, shell -> runCatching { shell.readAll() } }, { it.openInputStream() })

        assertTrue(failure.isFailure, failure.toString())
    }

    private companion object {
        const val API_31 = 31
    }
}
