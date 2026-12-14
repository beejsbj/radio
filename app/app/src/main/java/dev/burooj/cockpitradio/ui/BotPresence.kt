package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.conversation.ChatMessage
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
    /** The phone isn't following the bot right now. */
    Offline("drowsy", "Offline"),
}

/**
 * The open conversation's presence, from the live stream's [status] and the stored [messages]. Only the
 * open conversation is followed, so only it has a live presence; the bot list shows the rest as they were
 * stored (see BotSummary).
 */
fun presenceOf(status: SyncStatus, messages: List<ChatMessage>): BotPresence = BotPresence.Idle // red stub
