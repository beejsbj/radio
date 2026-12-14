// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   web/src/components/RequestReceipt.tsx (formatReceiptSummary: the one-line receipt a resolved card shrinks to)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.feed

import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState

/**
 * The words on approval and question cards (T-269 wave 2). The cleaned command and the plain sentence on
 * what allowing does are OpenBot ideas, built here from the clean-room description alone (ADR 0003).
 */
object CardText {
    /** A shell's `-c` wrapper around the real command: `bash -lc '…'`, `/bin/sh -c "…"`, `zsh -c …`. */
    private val WRAPPER = Regex("""^\s*(?:/usr)?(?:/bin/)?(?:ba|z|da)?sh\s+(?:-[a-zA-Z]*c[a-zA-Z]*)\s+(.+)$""", RegexOption.DOT_MATCHES_ALL)

    /** A home folder at the start of a path: `/home/admin`, `/Users/burooj`, `/root`. */
    private val HOME = Regex("""(^|[\s'"=:(])(?:/home/[A-Za-z0-9._-]+|/Users/[A-Za-z0-9._-]+|/root)(?=/|$|[\s'")])""")

    /**
     * [command] as Burooj reads it: without a shell's `-c` wrapper, and with `~` for a home folder.
     * Anything it can't read for certain stays as written.
     */
    fun cleanCommand(command: String, home: String? = null): String {
        var text = command.trim()
        WRAPPER.matchEntire(text)?.let { match ->
            val inner = match.groupValues[1].trim()
            val quote = inner.firstOrNull()
            text = when {
                (quote == '\'' || quote == '"') && inner.length >= 2 && inner.last() == quote &&
                    inner.substring(1, inner.length - 1).indexOf(quote) < 0 -> inner.substring(1, inner.length - 1)
                quote != '\'' && quote != '"' -> inner
                else -> text
            }
        }
        return HOME.replace(text) { "${it.groupValues[1]}~" }
    }

    /**
     * Hermes Agent's approval prompt without what the card already shows: its first line ("… needs your
     * OK"), which the card's title says, and the fenced block that only repeats [command].
     */
    fun approvalBody(text: String, command: String?): String {
        var body = text.trim()
        val firstBreak = body.indexOf("\n\n")
        val first = if (firstBreak < 0) body else body.substring(0, firstBreak)
        if (!first.contains('\n') && first.contains("your OK", ignoreCase = true)) body = if (firstBreak < 0) "" else body.substring(firstBreak + 2)
        if (command != null) {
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
