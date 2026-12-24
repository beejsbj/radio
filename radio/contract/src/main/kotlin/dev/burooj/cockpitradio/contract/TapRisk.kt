package dev.burooj.cockpitradio.contract

import java.text.Normalizer

/**
 * What a tap would press, as he reads it on the screen. The lines are kept apart: read as one, a risky title with a
 * sentence under it looks like a paragraph.
 *
 * @property names what it is called: its own words, or the first ones inside it.
 * @property under the smaller lines below. In a list of chats that is the start of a message.
 * @property id its resource name, for an icon without words.
 */
data class TapRow(
    val names: List<String>,
    val under: List<String> = emptyList(),
    val id: String? = null,
    val isButton: Boolean = false,
) {
    /**
     * What stays the same while he answers a question about it. Sizes, times and percentages in the smaller lines tick,
     * but an amount of money has to be the one he saw.
     */
    fun steady(): TapRow = copy(under = under.map { if (MONEY.containsMatchIn(it)) it else it.replace(NUMBER, "#") })

    /** All of its [names], without those that are part of another. */
    val title: String
        get() = names.filterNot(::isPartOfAnother).joinToString(", ").ifEmpty { id?.replace('_', ' ') ?: "this" }

    /**
     * [title], for where others can hear it. Null when it may say more than what the row is called: in a list of chats
     * the message can be in the name, as in "Mia, the doctor called". What comes after a badge may be one as well.
     */
    val aloud: String?
        get() = title.takeUnless { names.any { saysMore(it) || isPartOfAnother(it) || (it != names.last() && BADGE.matches(it)) } }

    private fun isPartOfAnother(name: String) = names.any { it != name && name in it }

    private fun saysMore(name: String): Boolean {
        val label = name.replace(YES, "")
        return label.length > MOST_LETTERS || PARTS.containsMatchIn(label) || (!isButton && label.split(' ').size > MOST_WORDS)
    }

    internal companion object {
        /** Longer text is content, such as a headline or a chat line, not a button's label. */
        const val MOST_WORDS = 5
        private const val MOST_LETTERS = 60
        private val NUMBER = Regex("\\d+(?:[.,:]\\d+)*")
        private val MONEY = Regex("\\p{Sc}|\\b[A-Z]{3}\\b")

        /** What holds the parts together when a screen reader gets a whole row as one label. */
        private val PARTS = Regex("[,;•·|\\n]|[.:!?](?:\\s|$)|…\\s")

        /** A count or a mark in front of the title, such as "3", "99+" or "New". It isn't what the row is called. */
        internal val BADGE = Regex("[\\p{P}\\s]*(?:\\d{1,2}\\+?\\s*)?(?:new|beta|updated|unread)?[\\p{P}\\s]*", RegexOption.IGNORE_CASE)
        private val YES = Regex("^(?:yes|no|ok|okay), ", RegexOption.IGNORE_CASE)
    }
}

/**
 * Splits what is inside a row into what names it, for [TapRow.names], and the smaller lines. An icon's name or a badge
 * can come before the title, so the names go on up to the first [text] that is more than a badge.
 */
fun <T> List<T>.splitAtTitle(text: (T) -> String?): Pair<List<T>, List<T>> {
    val title = indexOfFirst { !TapRow.BADGE.matches(text(it).orEmpty().trim()) }
    return if (title < 0) this to emptyList() else take(title + 1) to drop(title + 1)
}

/**
 * The one place that decides whether a tap needs his yes. The phone tools ask it for every tap and put the question, so
 * no caller has to guess whether somebody else will.
 *
 * A list of risky words always misses the next one. So the words can only add a question, never take one away: an engine
 * that acts on what he said also has to say that the tap is harmless, and when it doesn't, he is asked.
 */
object TapRisk {
    private const val SEND = "send|resend|reply|post|publish|tweet|submit"
    private const val BUY = "buy|purchase|pay|order now|place (?:\\w+ )?order|check ?out|donate|subscribe|transfer"
    private const val WIPE = "deletes?|removes?|erases?|uninstalls?|wipes?|resets?|permanently"
    private const val DELETE = "$WIPE|factory (?:data )?reset|trash|empty (?:the )?(?:trash|bin)|move to (?:trash|bin)"
    private const val LEAD = "(?:(?:yes|ok|okay|confirm|and|tap|(?:tap|click|hold|swipe|slide) to)[, ]+)*"

    private val button = Regex("^$LEAD(?:$SEND|$BUY|$DELETE|confirm (?:payment|order))\\b.*")
    private val wiping = Regex("^$LEAD(?:$WIPE)\\b.*")
    private val anywhere = Regex("\\b(?:$SEND|$BUY|$DELETE)\\b")
    private val name = Regex("\\b(?:$SEND|$BUY|$DELETE|order)\\b")
    private val invisible = Regex("\\p{Cf}")
    private val leadingMarks = Regex("^[^\\p{L}]+")
    private val spaces = Regex("\\s+")

    /** What to ask him about. @property line the smaller line that made it ask, which may be private. */
    data class Doubt(
        val row: TapRow,
        val line: String? = null,
    ) {
        /** For the screen. */
        val label get() = if (line == null) row.title else "${row.title}: $line"
    }

    /**
     * Null when the tap can go ahead.
     *
     * @param harmless [CallerKnows.harmless]. Without an opinion, only what is known to send, buy or delete is asked about.
     */
    fun doubt(
        row: TapRow,
        harmless: Boolean?,
    ): Doubt? {
        row.names.firstOrNull { inLabel(it, row.isButton) }?.let { return Doubt(row.copy(names = listOf(it))) }
        // Only what wipes something. The line under a name in a list of chats often starts with "send me …"
        row.under.firstOrNull { wiping.matches(plain(it)) }?.let { return Doubt(row, it) }
        if (row.names.isEmpty() && row.id != null && inName(row.id)) return Doubt(row)
        return when (harmless) {
            null -> null
            true -> Doubt(row).takeIf { row.names.any { anywhere.containsMatchIn(normal(it)) } }
            false -> Doubt(row)
        }
    }

    /**
     * A button that sends, buys or deletes, by its label.
     *
     * From Freefall's `risky()` and Skysurf's `Risk.kt`, without the words for passwords, sign-in, cancelling, calls and
     * sharing. "Forward" is out too: it is a browser's and a player's button, and forwarding a message still ends in
     * Send. English only.
     */
    fun inLabel(
        text: String,
        isButton: Boolean = false,
    ): Boolean {
        val plain = plain(text)
        return (isButton || plain.split(' ').size <= TapRow.MOST_WORDS) && button.matches(plain)
    }

    /** For names made of words, such as `delete_file`, `btn_send` or `SEND_MESSAGE`. */
    fun inName(text: String): Boolean = name.containsMatchIn(normal(text))

    private fun plain(text: String) = normal(text).replace(leadingMarks, "")

    private fun normal(text: String) =
        Normalizer
            .normalize(text, Normalizer.Form.NFKC)
            .replace(invisible, "")
            .replace('_', ' ')
            .replace(spaces, " ")
            .trim()
            .lowercase()
}
