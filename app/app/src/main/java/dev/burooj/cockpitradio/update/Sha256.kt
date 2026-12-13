package dev.burooj.cockpitradio.update

import java.io.File
import java.security.MessageDigest

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** The SHA-256 of [file], lower-case hex. */
internal fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().hex()
}

/** Copies [input] to [out] and returns the SHA-256 of exactly the bytes written, lower-case hex. */
internal fun copyWithSha256(input: java.io.InputStream, out: java.io.OutputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1 shl 16)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
        out.write(buffer, 0, n)
    }
    return digest.digest().hex()
}
