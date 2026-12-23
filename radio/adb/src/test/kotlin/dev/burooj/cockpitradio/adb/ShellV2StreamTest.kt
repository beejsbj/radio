package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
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
}
