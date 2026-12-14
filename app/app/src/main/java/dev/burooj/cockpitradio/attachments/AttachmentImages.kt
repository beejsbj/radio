package dev.burooj.cockpitradio.attachments

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.conversation.MessageAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/** The picture of an image attachment for the conversation screen, or null while it can't be had. */
fun interface AttachmentImages {
    suspend fun load(botId: String, attachment: MessageAttachment): ImageBitmap?

    companion object {
        val None = AttachmentImages { _, _ -> null }
    }
}

/**
 * Draws an attachment from the phone's own copy while the message is queued, and from the backend after that,
 * for as long as the backend keeps it. Only in memory: no picture of Burooj's is cached on disk (T-223), so
 * a conversation opened later fetches it again, and one the backend has expired shows as a name only.
 */
class BackendAttachmentImages(private val backend: Backend) : AttachmentImages {
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override suspend fun load(botId: String, attachment: MessageAttachment): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = attachment.key.ifEmpty { attachment.localPath ?: attachment.remoteId ?: return@withContext null }
        cache.get(key)?.let { return@withContext it.asImageBitmap() }
        val bytes = attachment.localPath?.let(::File)?.takeIf { it.isFile }?.readBytes()
            ?: attachment.remoteId?.let { id ->
                try {
                    backend.attachment(botId, id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            ?: return@withContext null
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > MAX_EDGE) {
                    val scale = MAX_EDGE.toFloat() / longest
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                }
            }
        } catch (e: Exception) {
            return@withContext null
        }
        cache.put(key, bitmap)
        bitmap.asImageBitmap()
    }

    private companion object {
        const val MAX_EDGE = 1024
        const val CACHE_BYTES = 32 * 1024 * 1024
    }
}
