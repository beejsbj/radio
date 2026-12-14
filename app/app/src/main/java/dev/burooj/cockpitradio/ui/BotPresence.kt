package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus

/**
 * What a bot is doing, as its face shows it (T-269). [faceState] is the character state the face acts out
 * (Threebot's names); [label] is the plain words, for the status line and screen readers. [urgent] ones
 * show at once, without waiting out the face's hold.
 */
enum class BotPresence(val faceState: String, val label: String, val urgent: Boolean = false) {
    Idle("idle", "Ready"),
    /** A turn is running and nothing is showing yet: the bot is deciding what to do. */
    Thinking("thinking", "Thinking…"),
    /** A tool is running. */
    Working("working", "Working…"),
    /** The bot is writing its reply. */
    Replying("writing", "Replying…"),
    /** An approval or question is waiting for Burooj. */
    Waiting("notifying", "Waiting for you", urgent = true),
    /** The last turn failed, was cancelled or was cut off. */
    Failed("alerting", "The last turn didn't finish", urgent = true),
    /** The phone can't follow the bot right now (no signal, or the backend is away). */
    Offline("drowsy", "Offline"),
}

/** Red-first stub (Opus review of #53). */
val LocalPresenceClock = androidx.compose.runtime.staticCompositionLocalOf<() -> Long> { { System.currentTimeMillis() } }

/** Red-first stub (Opus review of #53). */
val FacePresenceKey = androidx.compose.ui.semantics.SemanticsPropertyKey<BotPresence>("FacePresence")

/**
 * The open conversation's presence, from the live stream's [status] and the stored [messages]. Only the
 * open conversation is followed, so only it has a live presence; the bot list shows the rest as they were
 * stored (see BotSummary).
 */
fun presenceOf(status: SyncStatus, messages: List<ChatMessage>): BotPresence {
    if (messages.any { it.card?.state == CardState.Open && (it.kind == MessageKind.Approval || it.kind == MessageKind.Question) }) {
        return BotPresence.Waiting
    }
    // Not yet connected with nothing wrong is the stream opening, a moment's catching up; only a problem is offline.
    if (!status.connected && status.problem != null) return BotPresence.Offline
    val last = messages.lastOrNull { it.author != Author.Burooj }
    if (last != null && last.streaming) {
        return if (last.kind == MessageKind.Tool) BotPresence.Working else BotPresence.Replying
    }
    if (status.working) return BotPresence.Thinking
    if (messages.lastOrNull()?.author == Author.Notice) return BotPresence.Failed
    return BotPresence.Idle
}
