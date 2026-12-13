package dev.burooj.cockpitradio.attachments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.burooj.cockpitradio.attachments.AttachmentPolicy.JPEG
import dev.burooj.cockpitradio.attachments.AttachmentPolicy.PNG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-223: no still image leaves the phone with its metadata. Each picture here was made (by
 * `resources/images/make-fixtures.py`) with the text GPS-MARKER-51.5N in the metadata its format has: EXIF in a
 * JPEG, WebP or PNG, a PNG's text chunk, a GIF's comment.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
// Decoding and encoding pictures needs real graphics, which only native mode gives.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageScrubberTest {
    @get:Rule val tmp = TemporaryFolder()

    private val marker = "GPS-MARKER".toByteArray()

    private fun fixture(name: String): File {
        val bytes = javaClass.classLoader!!.getResourceAsStream("images/$name")!!.use { it.readBytes() }
        assertTrue("the fixture really carries the marker, or this test proves nothing", contains(bytes, marker))
        return tmp.newFile(name).apply { writeBytes(bytes) }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private fun assertClean(file: File) {
        val bytes = file.readBytes()
        assertFalse("location marker survived", contains(bytes, marker))
        for (tag in listOf("Exif", "eXIf", "EXIF", "tEXt", "iTXt", "zTXt", "XMP")) {
            assertFalse("$tag survived", contains(bytes, tag.toByteArray()))
        }
    }

    @Test fun `a jpeg loses its location and is turned upright`() {
        val file = fixture("photo-gps.jpg") // 64 x 48, stored sideways
        assertEquals(JPEG, ImageScrubber.rewrite(file))
        assertClean(file)
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        assertEquals(48 to 64, size.outWidth to size.outHeight)
    }

    @Test fun `an opaque png loses its text and exif chunks and goes as a jpeg`() {
        val file = fixture("photo-gps.png")
        assertEquals(JPEG, ImageScrubber.rewrite(file))
        assertClean(file)
    }

    @Test fun `a png with see-through pixels stays a png, still see-through, and loses its metadata`() {
        val file = fixture("sticker-gps.png")
        assertEquals(PNG, ImageScrubber.rewrite(file))
        assertClean(file)
        val bitmap = BitmapFactory.decodeFile(file.path)
        assertEquals(0, Color.alpha(bitmap.getPixel(2, 2)))
        assertEquals(255, Color.alpha(bitmap.getPixel(20, 20)))
    }

    @Test fun `a webp loses its exif`() {
        val file = fixture("photo-gps.webp")
        assertEquals(JPEG, ImageScrubber.rewrite(file))
        assertClean(file)
    }

    @Test fun `an animated gif becomes its first frame, one still picture, without its comment`() {
        val file = fixture("animated-gps.gif")
        val type = ImageScrubber.rewrite(file)
        assertTrue(type == JPEG || type == PNG)
        assertClean(file)
        val bytes = file.readBytes()
        assertFalse("still not a gif", bytes.take(3).toByteArray().contentEquals("GIF".toByteArray()))
        assertNotNull(BitmapFactory.decodeFile(file.path))
    }

    @Test fun `a big picture is cut to 2048 pixels on its long side`() {
        val bitmap = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(10, 20, 30)) }
        val file = tmp.newFile("big.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

        assertEquals(JPEG, ImageScrubber.rewrite(file))
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }
        assertEquals(2048, maxOf(size.outWidth, size.outHeight))
    }

    @Test fun `bytes that are not a picture are not rewritten, and the caller is told so`() {
        val file = tmp.newFile("not-a-photo.jpg").apply { writeText("this is a text file with GPS-MARKER inside") }
        assertNull(ImageScrubber.rewrite(file))
        assertEquals("the file is left as it was for the caller to delete", "this is a text file with GPS-MARKER inside", file.readText())
        assertFalse("no half-written copy is left beside it", File(file.path + ".scrubbed").exists())
    }
}
