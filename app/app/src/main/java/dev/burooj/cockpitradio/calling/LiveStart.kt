package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.backend.LiveUnavailable
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.feel.ModeChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How a call starts (T-225; PR #36 round 2): the one place that decides whether to ask the backend for a live
 * credential, and what a call does without one. [CallRuntime] does what it says.
 *
 * - Direct mode, the default, and a dry run never ask: no credential, no session, nothing that could be paid for.
 * - Auto and Live ask, for at most [timeoutMs]. Given one, the call starts live. Without one, Auto starts direct
 *   quietly; Live starts live and is told at once that the live voice refused, so it moves to direct mode with
 *   its cue.
 * - End during the wait is kept: the wait stops at once and the request is given up.
 */
class LiveStart(
    private val credential: suspend () -> LiveCredential,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    sealed interface Outcome {
        /** Direct mode; [refused] says why Auto has no live voice, for the log. */
        data class Direct(val refused: LiveRefusal? = null) : Outcome
        data class Live(val credential: LiveCredential) : Outcome
        /** Live chosen, and refused: the call starts live and moves to direct mode at once, with the cue. */
        data class LiveRefused(val reason: LiveRefusal) : Outcome
        /** Burooj ended the call before it began. */
        data object Ended : Outcome
    }

    /** How a call with [choice] starts; [ended] completes when Burooj ends it. */
    suspend fun start(choice: ModeChoice, dryRun: Boolean, ended: Deferred<Unit>): Outcome {
        if (!asks(choice, dryRun)) return Outcome.Direct()
        val first: Any = coroutineScope {
            val ask = async { ask() }
            val end = async { ended.await(); Outcome.Ended }
            // Whichever comes first; the other is given up (a credential request is closed, not left to run).
            select<Any> {
                ask.onAwait { it }
                end.onAwait { it }
            }.also {
                ask.cancel()
                end.cancel()
            }
        }
        return when (first) {
            is LiveCredential -> Outcome.Live(first)
            Outcome.Ended -> Outcome.Ended
            else -> {
                val reason = first as? LiveRefusal ?: LiveRefusal.Network
                if (choice == ModeChoice.Live) Outcome.LiveRefused(reason) else Outcome.Direct(reason)
            }
        }
    }

    /** The credential, or why there is none: a refusal, an error, or the time limit (as no network). */
    private suspend fun ask(): Any = try {
        withTimeoutOrNull(timeoutMs) { credential() } ?: LiveRefusal.Network
    } catch (e: CancellationException) {
        throw e
    } catch (e: LiveUnavailable) {
        CallRuntime.liveRefusal(e.reason)
    } catch (e: Exception) {
        LiveRefusal.Network
    }

    companion object {
        /** How long a call waits for a live credential before it starts without one. Provisional (T-225). */
        const val TIMEOUT_MS = 4_000L

        /** Whether a call with [choice] asks for a live credential at all: never in Direct, never in a dry run. */
        fun asks(choice: ModeChoice, dryRun: Boolean): Boolean = choice != ModeChoice.Direct && !dryRun
    }
}
