package dev.burooj.cockpitradio.tools

import java.text.Normalizer

/**
 * The words that send, buy or delete.
 *
 * From Freefall's `risky()` and Skysurf's `Risk.kt`, without the words for passwords, sign-in, cancelling, calls and
 * sharing. "Forward" is out too: it is a browser's and a player's button, and forwarding a message still ends in Send.
 * English only.
 */
internal object RiskyWords {
    private const val SEND = "send|resend|reply|post|publish|tweet|submit"
    private const val BUY = "buy|purchase|pay|order now|place (?:\\w+ )?order|check ?out|donate|subscribe|transfer"
    private const val DELETE = "delete|remove|erase|uninstall|trash|empty (?:the )?(?:trash|bin)|move to (?:trash|bin)|permanently"
    private const val LEAD = "(?:(?:yes|ok|okay|confirm|and|tap|(?:tap|click|hold|swipe|slide) to)[, ]+)*"

    private val label = Regex("^$LEAD(?:$SEND|$BUY|$DELETE|confirm (?:payment|order))\\b.*")
    private val name = Regex("\\b(?:$SEND|$BUY|$DELETE|order)\\b")
    private val invisible = Regex("\\p{Cf}")
    private val leadingMarks = Regex("^[^\\p{L}]+")
    private val spaces = Regex("\\s+")

    /** Long text is content, such as a headline or a chat line, not a button's label. */
    private const val MOST_WORDS = 5

    fun inLabel(
        text: String,
        isButton: Boolean = false,
    ): Boolean {
        val plain = normal(text).replace(leadingMarks, "")
        return (isButton || plain.split(' ').size <= MOST_WORDS) && label.matches(plain)
    }

    /** For names made of words, such as `delete_file`, `btn_send` or `SEND_MESSAGE`. */
    fun inName(text: String): Boolean = name.containsMatchIn(normal(text))

    private fun normal(text: String) =
        Normalizer
            .normalize(text, Normalizer.Form.NFKC)
            .replace(invisible, "")
            .replace('_', ' ')
            .replace(spaces, " ")
            .trim()
            .lowercase()
}
