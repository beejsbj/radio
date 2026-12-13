package dev.burooj.cockpitradio.attachments

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** T-223: what the stager does with a picture it can't rewrite, and with one it can. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidAttachmentStagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun stager(): Pair<AndroidAttachmentStager, File> {
        val dir = tmp.newFolder("outgoing")
        val resolver = ApplicationProvider.getApplicationContext<android.app.Application>().contentResolver
        return AndroidAttachmentStager(resolver, AttachmentFiles(dir)) to dir
    }

    private fun source(name: String, bytes: ByteArray): String = Uri.fromFile(File(tmp.root, name).apply { writeBytes(bytes) }).toString()

    @Test fun `a picture that can't be rewritten is refused, never sent as it was, and leaves nothing behind`() {
        val (stager, dir) = stager()
        // The name and the type say JPEG; the bytes (and their metadata) are whatever the sender wrote.
        val result = runBlocking { stager.stage(source("IMG_1.jpg", "not really a picture GPS-MARKER".toByteArray())) }

        assertEquals(StageResult.Refused(AttachmentPolicy.UNREADABLE_PHOTO), result)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun `a real picture is staged rewritten, with the name matching what it now is`() {
        val (stager, _) = stager()
        val bytes = javaClass.classLoader!!.getResourceAsStream("images/photo-gps.png")!!.use { it.readBytes() }

        val staged = (runBlocking { stager.stage(source("holiday.png", bytes)) } as StageResult.Staged).attachment

        assertEquals("image/jpeg", staged.type)
        assertEquals("holiday.jpg", staged.name)
        assertFalse(File(staged.path).readBytes().toString(Charsets.ISO_8859_1).contains("GPS-MARKER"))
    }

    @Test fun `a pdf is not touched`() {
        val (stager, _) = stager()
        val pdf = "%PDF-1.4\nauthor SOMEONE\n".toByteArray()
        val staged = (runBlocking { stager.stage(source("a.pdf", pdf)) } as StageResult.Staged).attachment
        assertEquals("application/pdf", staged.type)
        assertTrue(File(staged.path).readBytes().contentEquals(pdf))
    }
}
