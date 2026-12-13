package dev.burooj.cockpitradio.attachments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-223: the phone keeps a file to send only as long as something needs it. */
class AttachmentFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val hour = 60 * 60 * 1000L

    @Test fun `a new file is random, in the folder, and says nothing about the file`() {
        val files = AttachmentFiles(tmp.newFolder("outgoing"))
        val a = files.newFile()
        val b = files.newFile()
        assertTrue(a.parentFile!!.name == "outgoing")
        assertTrue(a.name != b.name)
        assertTrue(Regex("[0-9a-f-]{36}").matches(a.name))
    }

    @Test fun `sweep deletes old files nothing holds, and keeps held and fresh ones`() {
        var now = 10 * hour
        val dir = tmp.newFolder("outgoing")
        val files = AttachmentFiles(dir) { now }
        fun file(name: String, modified: Long) = java.io.File(dir, name).apply { writeText("x"); setLastModified(modified) }
        val held = file("held", 1)
        val old = file("old", 1)
        val fresh = file("fresh", now - 1000)

        val deleted = files.sweep(keep = setOf(held.path))

        assertEquals(1, deleted)
        assertTrue(held.exists())
        assertFalse(old.exists())
        assertTrue("a file just written may be mid-copy or in an open draft", fresh.exists())
    }

    @Test fun `sweep on a folder that does not exist yet deletes nothing`() {
        assertEquals(0, AttachmentFiles(java.io.File(tmp.root, "nowhere")).sweep(emptySet()))
    }
}
