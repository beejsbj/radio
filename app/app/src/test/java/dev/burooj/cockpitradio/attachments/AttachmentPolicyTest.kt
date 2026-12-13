package dev.burooj.cockpitradio.attachments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-223: what the phone offers to send mirrors what the backend takes (contract v0, "Attachments"). */
class AttachmentPolicyTest {
    @Test fun `photos and pdfs go by their declared type`() {
        assertEquals("image/png", AttachmentPolicy.typeOf("shot.png", "image/png"))
        assertEquals("image/webp", AttachmentPolicy.typeOf("a", "image/webp"))
        assertEquals("application/pdf", AttachmentPolicy.typeOf("bill", "application/pdf"))
    }

    @Test fun `a picker that says any-file is typed by the name`() {
        assertEquals("application/pdf", AttachmentPolicy.typeOf("bill.PDF", "application/octet-stream"))
        assertEquals("text/markdown", AttachmentPolicy.typeOf("notes.md", null))
        assertEquals("text/csv", AttachmentPolicy.typeOf("rows.csv", ""))
    }

    @Test fun `things radio doesn't send are refused`() {
        assertNull(AttachmentPolicy.typeOf("movie.mp4", "video/mp4"))
        assertNull(AttachmentPolicy.typeOf("app.apk", "application/vnd.android.package-archive"))
        assertNull(AttachmentPolicy.typeOf("mystery", "application/octet-stream"))
        assertNull(AttachmentPolicy.typeOf("song.mp3", null))
    }

    @Test fun `every still image is rewritten on the phone, and nothing else`() {
        for (type in listOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif")) {
            assertTrue(type, AttachmentPolicy.reencodes(type))
        }
        assertFalse(AttachmentPolicy.reencodes("application/pdf"))
        assertFalse(AttachmentPolicy.reencodes("text/plain"))
    }

    @Test fun `limits are the backend's`() {
        assertEquals(5, AttachmentPolicy.MAX_COUNT)
        assertEquals(20L * 1024 * 1024, AttachmentPolicy.MAX_BYTES)
        assertEquals(40L * 1024 * 1024, AttachmentPolicy.MAX_TOTAL_BYTES)
    }

    @Test fun `sizes read plainly`() {
        assertEquals("12 B", AttachmentPolicy.size(12))
        assertEquals("3 KB", AttachmentPolicy.size(3 * 1024L + 5))
        assertEquals("2.5 MB", AttachmentPolicy.size((2.5 * 1024 * 1024).toLong()))
    }
}
