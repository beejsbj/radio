package dev.burooj.cockpitradio.attachments

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.File
import java.io.FileOutputStream

/**
 * Makes every still image Radio sends a fresh file with nothing but pixels in it (T-223). The picture is decoded
 * (upright, no larger than [MAX_EDGE] pixels on a side) and written out again, so no metadata survives
 * in any format: the EXIF of a JPEG, HEIC or WebP (where a photo's location is), a PNG's text and EXIF chunks,
 * a GIF's comments. An image with see-through pixels is written as PNG so it keeps them; any other as JPEG.
 * An animated GIF or WebP becomes its first frame, one still picture: Radio doesn't send animations.
 *
 * A picture that can't be decoded or written is not sent as it was: [rewrite] returns null and the caller refuses it.
 */
object ImageScrubber {
    const val MAX_EDGE = 2048
    const val JPEG_QUALITY = 85

    /** Rewrites [file] in place and returns the type it now holds (`image/jpeg` or `image/png`), or null, leaving [file] as it was. */
    fun rewrite(file: File): String? {
        val written = File(file.path + ".scrubbed")
        return try {
            // ImageDecoder reads HEIF too, and applies the photo's orientation, which the new file no longer carries.
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > MAX_EDGE) {
                    val scale = MAX_EDGE.toFloat() / longest
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                }
            }
            val seeThrough = hasTransparentPixels(bitmap)
            val ok = FileOutputStream(written).use { out ->
                if (seeThrough) bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                else bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            bitmap.recycle()
            if (ok && written.length() > 0 && file.delete() && written.renameTo(file)) {
                if (seeThrough) AttachmentPolicy.PNG else AttachmentPolicy.JPEG
            } else {
                written.delete()
                null
            }
        } catch (e: Exception) {
            written.delete()
            null
        }
    }

    private fun hasTransparentPixels(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { (it ushr 24) != 0xFF }) return true
        }
        return false
    }
}
