package dev.burooj.cockpitradio.termux

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TermuxOutputBufferTest {
    @Test
    fun `keeps head and tail when output exceeds capacity and reports dropped bytes`() {
        val buf = TermuxOutputBuffer(capacityBytes = 10)
        val data = "0123456789abcdefghij".toByteArray(Charsets.UTF_8)
        buf.append(data)

        val head = buf.read(fromOffset = 0, maxBytes = 100, growing = false)
        assertEquals("01234", head.text)
        assertEquals(0L, head.startOffset)
        assertEquals(5L, head.nextOffset)
        assertEquals(0L, head.droppedBytes)
        assertEquals(20L, head.totalBytes)

        val tail = buf.read(fromOffset = head.nextOffset, maxBytes = 100, growing = false)
        assertEquals("fghij", tail.text)
        assertEquals(15L, tail.startOffset)
        assertEquals(20L, tail.nextOffset)
        assertEquals(10L, tail.droppedBytes)
        assertEquals(20L, tail.totalBytes)
    }

    @Test
    fun `does not split multi-byte UTF-8 characters when growing or paging`() {
        val buf = TermuxOutputBuffer(capacityBytes = 64)
        // Each 'é' is 2 bytes; each '🚀' is 4 bytes.
        val text = "abé🚀cd"
        buf.append(text.toByteArray(Charsets.UTF_8))

        // Cut inside 'é' (offset 2..3)
        val p1 = buf.read(fromOffset = 0, maxBytes = 3, growing = true)
        assertEquals("ab", p1.text)
        assertEquals(2L, p1.nextOffset)

        // Cut inside '🚀' (4 bytes starting at offset 4)
        val p2 = buf.read(fromOffset = p1.nextOffset, maxBytes = 4, growing = true)
        assertEquals("é", p2.text)
        assertEquals(4L, p2.nextOffset)

        val p3 = buf.read(fromOffset = p2.nextOffset, maxBytes = 100, growing = false)
        assertEquals("🚀cd", p3.text)
        assertTrue(p3.nextOffset == buf.totalBytes())
    }

    @Test
    fun `trims incomplete UTF-8 at both head and tail boundaries on overflow`() {
        // Head cuts inside 'é' (4 + 2 + 4 + 4 = 14 bytes; head=5, tail=5 starts at final 'b' + '🚀').
        val buf = TermuxOutputBuffer(capacityBytes = 10)
        buf.append("aaaaébbbb🚀".toByteArray(Charsets.UTF_8))

        val head = buf.read(fromOffset = 0, maxBytes = 100, growing = false)
        assertEquals("aaaa", head.text)
        assertEquals(4L, head.nextOffset)
        assertFalse(head.text.contains('\uFFFD'))

        val tail = buf.read(fromOffset = head.nextOffset, maxBytes = 100, growing = false)
        assertFalse(tail.text.contains('\uFFFD'))
        assertEquals("b🚀", tail.text)
        assertEquals(5L, tail.droppedBytes)
        assertEquals(buf.totalBytes(), tail.nextOffset)

        // Tail starts on a continuation byte of 'é' (5 + 10 = 15 bytes; tail=5 skips 1 continuation byte).
        val contBuf = TermuxOutputBuffer(capacityBytes = 10)
        contBuf.append("aaaaaééééé".toByteArray(Charsets.UTF_8))
        val h2 = contBuf.read(fromOffset = 0, maxBytes = 100, growing = false)
        assertEquals("aaaaa", h2.text)
        val t2 = contBuf.read(fromOffset = h2.nextOffset, maxBytes = 100, growing = false)
        assertEquals("éé", t2.text)
        assertFalse(t2.text.contains('\uFFFD'))
        assertEquals(6L, t2.droppedBytes)
        assertEquals(contBuf.totalBytes(), t2.nextOffset)
    }
}
