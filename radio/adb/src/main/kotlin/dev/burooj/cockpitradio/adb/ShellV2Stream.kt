package dev.burooj.cockpitradio.adb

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
 * Minimal reader for AOSP ADB shell v2 framing (`shell,v2,raw:<command>`).
 * Each packet is `[1 byte id][4 byte LE length][payload]`.
 *
 * Uses an internal 64 KiB read buffer instead of [java.io.BufferedInputStream] so that:
 * 1. Header and payload are pulled from libadb's `AdbStream` in a single large read call
 *    rather than splitting the 5-byte header and payload across separate calls.
 * 2. Zero-byte reads from the underlying stream are skipped cleanly rather than being
 *    misinterpreted as EOF by `BufferedInputStream`.
 */
class ShellV2Stream(
    private val input: InputStream,
    private val closeable: Closeable,
) : Closeable {
    private val readBuffer = ByteArray(READ_BUFFER_BYTES)
    private var bufPos = 0
    private var bufLimit = 0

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
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        while (true) {
            when (val packet = read()) {
                is ShellV2Packet.StdOut -> stdout.append(String(packet.payload, Charsets.UTF_8))
                is ShellV2Packet.StdError -> stderr.append(String(packet.payload, Charsets.UTF_8))
                is ShellV2Packet.Exit -> return ShellV2Result(stdout.toString(), stderr.toString(), packet.exitCode)
            }
        }
    }

    private fun readExact(count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            if (bufPos >= bufLimit) {
                bufPos = 0
                bufLimit = 0
                val n = input.read(readBuffer, 0, readBuffer.size)
                if (n == -1) {
                    return if (offset == 0) null else throw EOFException("Unexpected EOF after $offset/$count bytes")
                }
                if (n == 0) {
                    continue
                }
                bufLimit = n
            }
            val take = minOf(count - offset, bufLimit - bufPos)
            System.arraycopy(readBuffer, bufPos, out, offset, take)
            bufPos += take
            offset += take
        }
        return out
    }

    override fun close() {
        runCatching { closeable.close() }
    }

    companion object {
        const val ID_STDOUT = 1
        const val ID_STDERR = 2
        const val ID_EXIT = 3
        private const val HEADER_SIZE = 5
        private const val READ_BUFFER_BYTES = 64 * 1024
        private const val MAX_PACKET_BYTES = 16 * 1024 * 1024
    }
}
