package dev.burooj.cockpitradio.attachments

/**
 * What Radio offers to send (contract v0, "Attachments"): photos, PDFs and plain text files, up to
 * [MAX_COUNT] to a message and [MAX_BYTES] each. The backend has the last word, typing a file by its bytes;
 * this is the phone's own check, so a file that can never be delivered is refused at once, with a reason,
 * rather than queued and failed later (an over-large upload can't be retried into success).
 */
object AttachmentPolicy {
    const val MAX_COUNT = 5
    const val MAX_BYTES = 20L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 40L * 1024 * 1024

    const val JPEG = "image/jpeg"
    const val PNG = "image/png"
    const val PDF = "application/pdf"
    const val TEXT = "text/plain"

    private val IMAGES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
    /** Phone photos in other containers; Radio rewrites them as JPEG before sending, which the backend takes. */
    private val CONVERTED_IMAGES = setOf("image/heic", "image/heif")
    private val EXTENSION_TYPES = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "heic" to "image/heic", "heif" to "image/heif", "pdf" to PDF,
        "txt" to TEXT, "md" to "text/markdown", "markdown" to "text/markdown", "csv" to "text/csv", "tsv" to "text/tab-separated-values",
        "json" to "application/json", "xml" to "application/xml", "yaml" to "application/yaml", "yml" to "application/yaml",
        "toml" to "application/toml", "log" to TEXT,
    )

    /** What a file with this [name] and the [declared] type its source gave is, or null when Radio doesn't send it. */
    fun typeOf(name: String, declared: String?): String? {
        val d = declared?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val byName = EXTENSION_TYPES[name.substringAfterLast('.', "").lowercase()]
        return when {
            d in IMAGES || d in CONVERTED_IMAGES || d == PDF -> d
            d.startsWith("text/") -> byName?.takeIf { it.startsWith("text/") || it.startsWith("application/") } ?: TEXT
            // A file picker often says only "any file": the name decides then.
            d.isEmpty() || d == "application/octet-stream" || d == "application/json" || d == "application/xml" -> byName
            else -> null
        }
    }

    /** Whether [type] is rewritten on the phone (see [ImageScrubber]): every still image, so none is sent with its metadata. */
    fun reencodes(type: String): Boolean = type in IMAGES || type in CONVERTED_IMAGES

    const val UNREADABLE_PHOTO = "Radio couldn't read that picture, so it didn't attach it. Try another."

    const val ONLY_THESE = "Radio can send photos, PDFs and plain text files."

    fun tooLarge(): String = "That file is over 20 MB, which is the most Radio sends."

    fun tooMany(): String = "A message can carry up to $MAX_COUNT attachments."

    fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }
}
