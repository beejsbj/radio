package dev.burooj.cockpitradio.attachments

/**
 * A file Burooj attached, copied into Radio's own storage so it no longer depends on the app it came
 * from (a share's permission to read it ends with the share). [path] is that copy; it is deleted once the
 * backend has the message, or when the attachment is removed before sending (T-223).
 */
data class StagedAttachment(val name: String, val type: String, val size: Long, val path: String) {
    val isImage: Boolean get() = type.startsWith("image/")
}
