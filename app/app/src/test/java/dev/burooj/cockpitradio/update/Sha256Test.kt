package dev.burooj.cockpitradio.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class Sha256Test {
    @Test fun `copying hashes exactly the bytes that were written`() {
        val bytes = ByteArray(200_001) { (it * 13).toByte() }
        val out = ByteArrayOutputStream()

        val digest = copyWithSha256(ByteArrayInputStream(bytes), out)

        assertArrayEquals(bytes, out.toByteArray())
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).hex(), digest)
    }

    @Test fun `an empty file has the empty digest`() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", copyWithSha256(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()))
    }
}
