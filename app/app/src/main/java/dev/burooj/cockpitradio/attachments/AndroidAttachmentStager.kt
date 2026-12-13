package dev.burooj.cockpitradio.attachments

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * [AttachmentStager] on Android: reads a `content://` or `file://` URI through the content resolver, copies it
 * into [files], and rewrites images with [ImageScrubber]. Nothing here logs a file's name, type or contents.
 */
class AndroidAttachmentStager(private val resolver: ContentResolver, private val files: AttachmentFiles) : AttachmentStager {
    override suspend fun stage(source: String): StageResult = withContext(Dispatchers.IO) {
        val uri = Uri.parse(source)
        val (displayName, declaredSize) = describe(uri)
        val name = displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
        val type = AttachmentPolicy.typeOf(name, resolver.getType(uri))
            ?: return@withContext StageResult.Refused(AttachmentPolicy.ONLY_THESE)
        if (declaredSize != null && declaredSize > AttachmentPolicy.MAX_BYTES) {
            return@withContext StageResult.Refused(AttachmentPolicy.tooLarge())
        }
        val target = files.newFile()
        try {
            val copied = copy(uri, target) ?: return@withContext refuse(target, "Radio couldn't read that file.")
            if (copied > AttachmentPolicy.MAX_BYTES) return@withContext refuse(target, AttachmentPolicy.tooLarge())
            var finalName = name
            var finalType = type
            if (AttachmentPolicy.reencodes(type)) {
                // Every still image is rewritten as new pixels, upright and at most 2048 px, so none carries the
                // location or camera details in its metadata. One that can't be rewritten is refused, never
                // sent as it was.
                finalType = ImageScrubber.rewrite(target)
                    ?: return@withContext refuse(target, AttachmentPolicy.UNREADABLE_PHOTO)
                finalName = withExtension(name, if (finalType == AttachmentPolicy.PNG) listOf("png") else listOf("jpg", "jpeg"))
            }
            if (target.length() > AttachmentPolicy.MAX_BYTES) return@withContext refuse(target, AttachmentPolicy.tooLarge())
            StageResult.Staged(StagedAttachment(finalName, finalType, target.length(), target.path))
        } catch (e: CancellationException) {
            target.delete()
            throw e
        } catch (e: Exception) {
            refuse(target, "Radio couldn't read that file.")
        }
    }

    private fun refuse(target: File, reason: String): StageResult {
        target.delete()
        return StageResult.Refused(reason)
    }

    private fun describe(uri: Uri): Pair<String?, Long?> =
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null to null
                val name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val size = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }
                name to size
            } ?: (null to null)
        } catch (e: Exception) {
            null to null
        }

    /** Copies at most one byte past the limit, so an endless or mislabelled source can't fill the phone. */
    private fun copy(uri: Uri, into: File): Long? {
        val input = try {
            resolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        } ?: return null
        var total = 0L
        try {
            input.use { src ->
                FileOutputStream(into).use { out ->
                    val buffer = ByteArray(1 shl 16)
                    while (total <= AttachmentPolicy.MAX_BYTES) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        total += n
                    }
                }
            }
        } catch (e: IOException) {
            return null
        }
        return total
    }

    private fun withExtension(name: String, allowed: List<String>): String =
        if (name.substringAfterLast('.', "").lowercase() in allowed) name else name.substringBeforeLast('.', name) + "." + allowed.first()
}
