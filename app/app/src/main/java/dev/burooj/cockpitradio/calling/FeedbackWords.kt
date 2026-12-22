package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.FeltOff
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import kotlinx.coroutines.CancellationException

/**
 * Local to one call. Keeps only the two most recent moment times and the latest empty marker.
 * Only an explicit request reads the transcript that already drives the call screen. The target
 * is consumed even on a refusal. A later mark never inherits permission.
 */
internal class FeedbackWords(private val feel: CallFeedback, private val activeMode: () -> CallMode) {
    private var target: FeedbackRecord.Marker? = null
    private var latest: Long? = null
    private var previous: Long? = null
    private var cutoff = 0L
    var requested = false
        private set

    fun marked(marker: FeedbackRecord.Marker, saidAt: Long, verified: Boolean) {
        require(marker.transcript.isEmpty())
        requested = false
        previous = latest
        latest = marker.atMs
        target = marker.takeIf { verified }
        cutoff = minOf(marker.atMs, saidAt)
    }

    fun invalidate() { target = null }

    fun request(
        action: CallAction.IncludeFeedbackWords,
        now: Long,
        bot: String,
        lines: List<TranscriptLine>,
        liveReply: () -> TranscriptLine? = { null },
    ): FeedbackRecord.Marker? {
        if (requested) return null
        requested = true
        val mark = target ?: return null
        invalidate()
        // Waiting for silence cannot disambiguate a request or extend the mark's lifetime.
        if (!action.allowed || mark.botId != bot || action.requestedAt !in cutoff..now ||
            now - mark.atMs !in 0..FeltOff.WINDOW_MS ||
            previous?.let { action.requestedAt - it <= FeltOff.WINDOW_MS } == true) return null
        // Recognition can finish after a mode switch has already cleared the old target.
        val about = mark.about?.takeIf { it.mode == activeMode().name.lowercase() } ?: return null
        val turn = about.turnId ?: return null
        // After another admitted turn "what we just said" could mean something else.
        // Even a claimed turn with no shareable id means the conversation moved on.
        val lastCaller = lines.lastOrNull { it.speaker == Speaker.Burooj } ?: return null
        if (lastCaller.turnId != turn || lastCaller.at > mark.atMs) return null
        val window = (mark.atMs - FeltOff.WINDOW_MS)..cutoff
        // A waiting mark precedes this answer, even if it drains before the opt-in.
        val exchange = lines.filter {
            it.turnId == turn && (it.readyAt ?: it.at) in window &&
                !(it.speaker == Speaker.Radio && about.during == "waiting")
        }.map {
            if (it.readyAt == null) it else it.copy(at = it.readyAt ?: it.at)
        }
        if (exchange.count { it.speaker == Speaker.Burooj } != 1) return null
        if (exchange.any { it.speaker != Speaker.Burooj &&
                it.speaker != (if (about.mode == "live") Speaker.Radio else Speaker.Bot(bot)) }) return null
        val reply = if (turn == action.liveTurnId && about.mode == "live" && about.during == "playing") {
            liveReply()?.takeIf { it.at in window && it.speaker == Speaker.Radio && it.turnId == turn }
        } else null
        // If the marked reply couldn't be identified, don't substitute an older one or send half the exchange.
        val available = if (reply == null) exchange else exchange + reply
        if (available.first().speaker != Speaker.Burooj || available.size > 2 ||
            (about.during == "playing" && available.size != 2)) return null
        return feel.withWords(mark, available)
    }

    companion object {
        const val UNAVAILABLE = "Words weren’t attached."
        const val UNKNOWN = "Couldn’t confirm whether words were attached."
        const val ATTACHED = "Words attached to this mark."

        /** Never hand this to an outbox. A lost answer may mean the upload succeeded. */
        suspend fun attach(
            backend: Backend, words: FeedbackRecord.Marker, onMarkerReceived: suspend () -> Unit = {},
        ): String = try {
            backend.attachFeedbackWords(words, onMarkerReceived)
            ATTACHED
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendException) {
            if (e.retryable) UNKNOWN else UNAVAILABLE
        } catch (_: Exception) {
            UNKNOWN
        }
    }
}
