package dev.burooj.cockpitradio.attachments

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** What Android's share menu handed Radio, reduced to what parsing needs (and so testable without an Intent). */
data class ShareInput(
    val action: String?,
    val mimeType: String?,
    val text: CharSequence?,
    val subject: CharSequence?,
    val streams: List<String>,
)

/** A shared item, ready to put in a bot's conversation: [text] for the composer, [uris] to stage as attachments. */
data class SharedContent(val text: String, val uris: List<String>)

/**
 * Android's share menu (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`) as a draft for a bot (T-223): the shared
 * text or link, with the page title above it when the sender gave one, and the shared files.
 */
object ShareIntents {
    /**
     * The draft [input] carries, or null when it isn't a share or shares nothing. Streams that point into Radio itself
     * are left out ([ownPackage] is Radio's id): another app could name a `file://` path or one of Radio's own
     * providers, and Radio would read it with its own permissions. A share never needs either.
     */
    fun parse(input: ShareInput, ownPackage: String? = null): SharedContent? {
        if (input.action != Intent.ACTION_SEND && input.action != Intent.ACTION_SEND_MULTIPLE) return null
        val body = input.text?.toString()?.trim().orEmpty()
        val title = input.subject?.toString()?.trim().orEmpty()
        // A browser sends the page's address as the text and its title as the subject; a title alone is
        // no content (a subject with nothing to say), and one the text already holds is not said twice.
        val text = when {
            body.isEmpty() -> ""
            title.isNotEmpty() && !body.contains(title) -> "$title\n$body"
            else -> body
        }
        val streams = input.streams.filter { isShareable(it, ownPackage) }
        if (text.isEmpty() && streams.isEmpty()) return null
        return SharedContent(text, streams)
    }

    /** Only a `content://` address of another app: not a file path, not one of Radio's own providers. */
    private fun isShareable(stream: String, ownPackage: String?): Boolean {
        val uri = Uri.parse(stream)
        if (uri.scheme?.lowercase() != "content") return false
        val authority = uri.authority?.substringAfterLast('@')?.lowercase().orEmpty()
        val own = ownPackage?.lowercase()
        return own == null || (authority != own && !authority.startsWith("$own."))
    }

    /** The draft [intent] carries, or null when it isn't a share (the launcher's, a notification's). */
    fun fromIntent(intent: Intent, ownPackage: String? = null): SharedContent? {
        val streams = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return null
        }
        return parse(
            ShareInput(
                action = intent.action,
                mimeType = intent.type,
                text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT),
                subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT),
                streams = streams.map { it.toString() },
            ),
            ownPackage,
        )
    }
}
