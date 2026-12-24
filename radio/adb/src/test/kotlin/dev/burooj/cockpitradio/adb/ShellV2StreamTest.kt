package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ShellV2StreamTest {
    private fun packet(
        id: Int,
        payload: ByteArray,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(5)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(id.toByte())
                .putInt(payload.size)
                .array()
        return header + payload
    }

    @Test
    fun `reads stdout, stderr and unsigned exit code`() {
        val out = ByteArrayOutputStream()
        out.write(packet(ShellV2Stream.ID_STDOUT, "hello\n".toByteArray()))
        out.write(packet(ShellV2Stream.ID_STDERR, "warn\n".toByteArray()))
        out.write(packet(ShellV2Stream.ID_EXIT, byteArrayOf(130.toByte())))

        val result = ShellV2Stream(ByteArrayInputStream(out.toByteArray())) {}.readAll()

        assertEquals("hello\n", result.output)
        assertEquals("warn\n", result.errorOutput)
        assertEquals(130, result.exitCode)
    }

    @Test
    fun `keeps a character that is split between packets`() {
        val euro = "€".toByteArray()
        val out = ByteArrayOutputStream()
        out.write(packet(ShellV2Stream.ID_STDOUT, euro.copyOfRange(0, 1)))
        out.write(packet(ShellV2Stream.ID_STDERR, "warn".toByteArray()))
        out.write(packet(ShellV2Stream.ID_STDOUT, euro.copyOfRange(1, euro.size)))
        out.write(packet(ShellV2Stream.ID_EXIT, byteArrayOf(0)))

        assertEquals("€", ShellV2Stream(ByteArrayInputStream(out.toByteArray())) {}.readAll().output)
    }

    @Test
    fun `reassembles fragmented header and payload and skips zero-byte reads`() {
        val out = ByteArrayOutputStream()
        out.write(packet(ShellV2Stream.ID_STDOUT, "ok\n".toByteArray()))
        out.write(packet(ShellV2Stream.ID_EXIT, byteArrayOf(0)))
        val bytes = out.toByteArray()

        var pos = 0
        var toggle = false
        val fragmented =
            object : InputStream() {
                override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (pos >= bytes.size) return -1
                    toggle = !toggle
                    if (toggle) return 0
                    b[off] = bytes[pos++]
                    return 1
                }
            }

        val result = ShellV2Stream(fragmented) {}.readAll()
        assertEquals("ok\n", result.output)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun `throws truncated EOFException when payload ends early`() {
        val truncated =
            ByteBuffer
                .allocate(5)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(ShellV2Stream.ID_STDOUT.toByte())
                .putInt(10)
                .array()
        val stream = ShellV2Stream(ByteArrayInputStream(truncated)) {}
        val ex = assertThrows(EOFException::class.java) { stream.read() }
        assertTrue(ex.message.orEmpty().contains("Truncated shell v2 packet"))
    }

    @Test
    fun `throws on unknown packet id`() {
        val bytes = packet(99, ByteArray(0))
        val stream = ShellV2Stream(ByteArrayInputStream(bytes)) {}
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `throws EOFException on empty stream`() {
        val stream = ShellV2Stream(ByteArrayInputStream(ByteArray(0))) {}
        assertThrows(EOFException::class.java) { stream.read() }
    }

    @Test
    fun `writes input, its end and the window size as packets`() {
        val out = ByteArrayOutputStream()
        val shell = ShellV2Stream(ByteArrayInputStream(ByteArray(0)), out) {}

        shell.writeStdin("ls and more".toByteArray(), 2)
        shell.resize(24, 80)
        shell.closeStdin()

        val expected =
            packet(ShellV2Stream.ID_STDIN, "ls".toByteArray()) +
                packet(ShellV2Stream.ID_WINDOW_SIZE, "24x80,0x0\u0000".toByteArray()) +
                packet(ShellV2Stream.ID_CLOSE_STDIN, ByteArray(0))
        assertEquals(expected.toList(), out.toByteArray().toList())
    }

    @Test
    fun `splits a large input into packets that every adbd accepts`() {
        val writes = mutableListOf<Int>()
        val out =
            object : java.io.OutputStream() {
                override fun write(b: Int) = error("one write for each packet")

                override fun write(b: ByteArray) {
                    writes += b.size
                }
            }

        ShellV2Stream(ByteArrayInputStream(ByteArray(0)), out) {}.writeStdin(ByteArray(40_000))

        assertEquals(listOf(16_389, 16_389, 7_237), writes)
    }
}
