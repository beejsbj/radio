package dev.burooj.cockpitradio.adb

import io.github.muntashirakon.adb.AdbStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface ShellV2Packet {
    data class StdOut(
        val payload: ByteArray,
    ) : ShellV2Packet

    data class StdError(
        val payload: ByteArray,
    ) : ShellV2Packet

    data class Exit(
        val exitCode: Int,
    ) : ShellV2Packet
}

data class ShellV2Result(
    val output: String,
    val errorOutput: String,
    val exitCode: Int,
) {
    val allOutput: String
        get() = output + errorOutput
}

/**
 * Reads an ADB stream without libadb's `AdbInputStream`, which reports end of stream as soon as
 * adbd's close arrives, even while [AdbStream] still holds unread bytes. That cut the tail off
 * commands that had succeeded ("Truncated shell v2 packet"). [AdbStream.read] drains them first.
 */
internal class AdbStreamInput(
    private val stream: AdbStream,
) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        var count = 0
        while (count == 0) count = read(one, 0, 1)
        return if (count < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int =
        try {
            stream.read(b, off, len)
        } catch (e: IOException) {
            if (!stream.isClosed) throw e
            -1
        }
}

/**
 * Minimal reader for AOSP ADB shell v2 framing (`shell,v2,raw:<command>`).
 * Each packet is `[1 byte id][4 byte LE length][payload]`.
 */
class ShellV2Stream(
    private val input: InputStream,
    private val closeable: Closeable,
) : Closeable {
    fun read(): ShellV2Packet {
        val header = readExact(HEADER_SIZE) ?: throw EOFException("ADB shell stream ended unexpectedly")
        val id = header[0].toInt() and 0xFF
        val length = ByteBuffer.wrap(header, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (length < 0 || length > MAX_PACKET_BYTES) {
            throw IOException("Invalid shell v2 packet length: $length")
        }
        val payload =
            if (length == 0) {
                ByteArray(0)
            } else {
                readExact(length) ?: throw EOFException("Truncated shell v2 packet (id=$id, expected=$length)")
            }
        return when (id) {
            ID_STDOUT -> {
                ShellV2Packet.StdOut(payload)
            }

            ID_STDERR -> {
                ShellV2Packet.StdError(payload)
            }

            ID_EXIT -> {
                val code = payload.firstOrNull()?.toInt()?.and(0xFF) ?: throw IOException("Empty shell v2 exit packet")
                ShellV2Packet.Exit(code)
            }

            else -> {
                throw IOException("Unknown shell v2 packet id: $id")
            }
        }
    }

    fun readAll(): ShellV2Result {
        // Decoded once at the end: a packet can stop in the middle of a character.
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        while (true) {
            when (val packet = read()) {
                is ShellV2Packet.StdOut -> stdout.write(packet.payload)
                is ShellV2Packet.StdError -> stderr.write(packet.payload)
                is ShellV2Packet.Exit -> return ShellV2Result(stdout.text(), stderr.text(), packet.exitCode)
            }
        }
    }

    private fun ByteArrayOutputStream.text(): String = String(toByteArray(), Charsets.UTF_8)

    private fun readExact(count: Int): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read == -1) {
                return if (offset == 0) null else throw EOFException("Unexpected EOF after $offset/$count bytes")
            }
            offset += read
        }
        return buffer
    }

    override fun close() {
        runCatching { closeable.close() }
    }

    companion object {
        const val ID_STDOUT = 1
        const val ID_STDERR = 2
        const val ID_EXIT = 3
        private const val HEADER_SIZE = 5
        private const val MAX_PACKET_BYTES = 16 * 1024 * 1024
    }
}
