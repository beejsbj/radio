// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   web/src/components/RequestReceipt.tsx (formatReceiptSummary: the one-line receipt a resolved card shrinks to)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.feed

import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import java.util.Locale

/**
 * The words on approval and question cards (T-269 wave 2). The cleaned command and the plain sentence on
 * what allowing does are OpenBot ideas, built here from the clean-room description alone (ADR 0003).
 */
object CardText {
    /**
     * The one wrapper dropped: exactly `bash -c '…'` or `sh -c '…'` (or `/bin/…`, `/usr/bin/…`), one
     * single-quoted string and nothing after it. Inside single quotes nothing is expanded, so what's left
     * is exactly what the shell runs. `-l` (a login shell changes `PATH`), other shells, double quotes, an
     * unquoted body (only its first word is the command), an env prefix or a chain after it all stay as
     * written. Burooj approves on this text (review of #64, round 2).
     */
    private val WRAPPER = Regex("""^(?:(?:/usr)?/bin/)?(?:ba)?sh\s+-c\s+'([^']+)'$""")

    /**
     * [command] as Burooj reads it: without an exact `bash -c '…'` wrapper, and with `~` for [home], the bot's
     * own home, when it's known (today it isn't), as a whole path outside quotes. Anything else stays as written.
     */
    fun cleanCommand(command: String, home: String? = null): String {
        val text = command.trim()
        val inner = WRAPPER.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: text
        return if (home.isNullOrEmpty() || home == "/") inner else tilde(inner, home.trimEnd('/'))
    }

    /**
     * [command] for display, with every character a reader can't see shown as its code, `⟨U+202E⟩`:
     * controls (`\r` too), format characters (bidi overrides, zero-width ones, tags) and line or paragraph
     * separators, so what Burooj reads can't differ from what runs (the Opus re-check of #3). New lines and
     * tabs stay, since a reader sees them.
     */
    fun visible(command: String): String {
        val out = StringBuilder(command.length)
        var i = 0
        while (i < command.length) {
            val point = command.codePointAt(i)
            val hidden = point != '\n'.code && point != '\t'.code && Character.getType(point).toByte() in HIDDEN
            if (hidden) out.append("⟨U+").append(String.format(Locale.ROOT, "%04X", point)).append('⟩') else out.appendCodePoint(point)
            i += Character.charCount(point)
        }
        return out.toString()
    }

    private val HIDDEN = setOf(Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR)

    /** [home] as `~` where the shell would expand `~` to it: a word's start, outside quotes, ending the path segment. */
    private fun tilde(text: String, home: String): String {
        val out = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val wordStart = i == 0 || text[i - 1].isWhitespace()
            val end = i + home.length
            if (quote == null && wordStart && text.startsWith(home, i) &&
                (end == text.length || text[end] == '/' || text[end].isWhitespace() || text[end] in ";&|)")
            ) {
                out.append('~')
                i = end
                continue
            }
            if (c == '\\' && quote != '\'' && i + 1 < text.length) { // an escaped character never opens or closes a quote
                out.append(c).append(text[i + 1])
                i += 2
                continue
            }
            when {
                quote == null && (c == '\'' || c == '"') -> quote = c
                quote == c -> quote = null
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * Hermes Agent's approval prompt without what the card already shows: its first line ("… needs your
     * OK"), which the card's title says when there is a [command], and the fenced block that only repeats it.
     */
    fun approvalBody(text: String, command: String?): String {
        var body = text.trim()
        val firstBreak = body.indexOf("\n\n")
        val first = if (firstBreak < 0) body else body.substring(0, firstBreak)
        if (!command.isNullOrBlank() && !first.contains('\n') && first.contains("your OK", ignoreCase = true)) body = if (firstBreak < 0) "" else body.substring(firstBreak + 2)
        if (!command.isNullOrBlank()) {
            val fence = Regex("""```[^\n]*\n(.*?)\n?```\n?""", RegexOption.DOT_MATCHES_ALL)
            fence.find(body)?.takeIf { it.groupValues[1].trim() == command.trim() }?.let { body = body.removeRange(it.range) }
        }
        return body.trim()
    }

    /** The one line a settled approval shrinks to, from the choice Burooj made. Null while it still needs him. */
    fun approvalReceipt(card: Card, labelOf: (String) -> String): String? = when (card.state) {
        CardState.Answered -> when (val answer = card.answer) {
            null -> "Answered elsewhere"
            "once" -> "Allowed once"
            "session" -> "Allowed for this session"
            "always" -> "Always allowed"
            "deny" -> "Denied"
            else -> labelOf(answer)
        }
        CardState.Closed -> if (card.answer != null) "Too late: it had already closed" else "Closed without an answer"
        else -> null
    }

    /** The one line a settled question shrinks to. Null while it still needs Burooj. */
    fun questionReceipt(card: Card): String? = when (card.state) {
        CardState.Answered -> {
            val answer = card.answers.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: card.answer
            if (answer.isNullOrBlank()) "Answered elsewhere" else "Answered “${clip(answer)}”"
        }
        CardState.Closed -> if (card.answer != null) "Too late: it had already closed" else "Closed without an answer"
        else -> null
    }

    /** Whether a receipt says something went Burooj's way (a tick) or not (a dash). */
    fun positive(card: Card): Boolean = card.state == CardState.Answered && card.answer != "deny"

    private const val MAX_ANSWER = 48

    private fun clip(text: String): String {
        val line = text.replace(Regex("\\s+"), " ").trim()
        return if (line.length > MAX_ANSWER) line.take(MAX_ANSWER - 1).trimEnd() + "…" else line
    }
}
