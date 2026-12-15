package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.face.holdStep
import dev.burooj.cockpitradio.ui.face.wakeAt
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.semantics.SemanticsPropertyKey
import kotlinx.coroutines.delay

/**
 * What a bot is doing, as its face shows it (T-269). [faceState] is the character state the face acts out
 * (Threebot's names); [label] is the plain words, for the status line, and [spoken] is the same for screen
 * readers (longer where the written form must fit a top bar). [urgent] ones
 * show at once, without waiting out the face's hold.
 */
enum class BotPresence(val faceState: String, val label: String, val urgent: Boolean = false, spoken: String? = null) {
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
    Failed("alerting", "Last turn failed", urgent = true, spoken = "The last turn didn't finish"),
    /** The phone can't follow the bot right now (no signal, or the backend is away). */
    Offline("drowsy", "Offline"),
    /** In a call (T-289): Burooj is talking and the bot is listening. */
    Listening("listening", "Listening…"),
    /** In a call (T-289): the bot's answer is being spoken. A pose, not a fold, so the large face keeps its character. */
    Speaking("happy", "Speaking…"),
    ;

    /** [label] as a screen reader says it: the same words, except where the written form is cut short to fit. */
    val spoken: String = spoken ?: label
}

/**
 * How long the stream must stay down before anything shows Offline: the face, the status line and the pill (T-286).
 * A shorter blip never shows; coming back clears it at once. Chosen, not measured (the orchestrator's call, reversible:
 * 0 restores showing it at once).
 */
const val OFFLINE_ENTRY_MS = 1_500L

/**
 * The clock a presence's hold runs on: monotonic, so a wall-clock correction can't lengthen or end a hold. A test
 * provides its own.
 */
val LocalPresenceClock = staticCompositionLocalOf<() -> Long> { { SystemClock.elapsedRealtime() } }

/** The presence a face is showing, for tests (screen readers get its words as the state description). */
val FacePresenceKey = SemanticsPropertyKey<BotPresence>("FacePresence")

/** The character state the face is drawing (a pose, or one of the folds that hide the character), for tests. */
val FaceDrawnKey = SemanticsPropertyKey<String>("FaceDrawn")

/**
 * Whether the conversation shows Offline: the stream has been down (not connected, with a problem) for
 * [OFFLINE_ENTRY_MS], or was already down when the screen opened (T-286). Coming back clears it in the same frame.
 * Read once per screen, so the face, the status line and the pill go offline together.
 */
@Composable
fun rememberOfflineShown(stream: SyncStatus): Boolean {
    val down = !stream.connected && stream.problem != null
    var waited by remember { mutableStateOf(down) }
    LaunchedEffect(down) {
        // Already down when the screen opened: shown at once, as the face's first presence is.
        if (!down) waited = false
        else if (!waited) {
            delay(OFFLINE_ENTRY_MS)
            waited = true
        }
    }
    return down && waited
}

/**
 * [presence] as it should show: each change held a beat ([holdStep]), a failure settling after a few seconds.
 * Computed once per screen, so the face, the status line and the empty state all read the same value.
 */
@Composable
fun rememberHeldPresence(presence: BotPresence): BotPresence {
    val clock = LocalPresenceClock.current
    var hold by remember { mutableStateOf(holdStep(null, presence, clock())) }
    LaunchedEffect(presence) {
        // Step until nothing is left to do for this presence: a lock to wait out, or an alert to settle.
        while (true) {
            val next = holdStep(hold, presence, clock())
            hold = next
            val wake = next.wakeAt(presence) ?: break
            delay((wake - clock()).coerceAtLeast(1))
        }
    }
    return hold.shown
}

/**
 * The open conversation's presence, from the live stream's [status] and the stored [messages]. Only the
 * open conversation is followed, so only it has a live presence; the bot list shows the rest as they were
 * stored (see BotSummary).
 */
fun presenceOf(
    status: SyncStatus,
    messages: List<ChatMessage>,
    /** Whether to show Offline: a screen passes [rememberOfflineShown], so a blip doesn't count (T-286). */
    offline: Boolean = !status.connected && status.problem != null,
): BotPresence {
    if (messages.any { it.card?.state == CardState.Open && (it.kind == MessageKind.Approval || it.kind == MessageKind.Question) }) {
        return BotPresence.Waiting
    }
    // Not yet connected with nothing wrong is the stream opening, a moment's catching up; only a problem is offline.
    if (offline) return BotPresence.Offline
    val last = messages.lastOrNull { it.author != Author.Burooj }
    if (last != null && last.streaming) {
        return if (last.kind == MessageKind.Tool) BotPresence.Working else BotPresence.Replying
    }
    if (status.working) return BotPresence.Thinking
    // Failed is the bot's turn ending badly (a failed or cancelled turn, a reply cut off by a restart) or Hermes
    // refusing an answer. Radio's own notes, such as Burooj discarding a message, are not.
    val newest = messages.lastOrNull()
    if (newest != null && newest.author == Author.Notice && (newest.id.startsWith("turn:") || newest.id.startsWith("restart:"))) return BotPresence.Failed
    if (newest?.card?.state == CardState.Refused) return BotPresence.Failed
    return BotPresence.Idle
}
