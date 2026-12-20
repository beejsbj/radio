package dev.burooj.cockpitradio.call

/**
 * Corrections under way (T-313). Burooj changed a request while its run was still going ([CorrectionRules]): the call
 * stops that run by its id. No v0 stop or completion proves that a tool did nothing.
 *
 * A signal ([SIGNALLED]) or missing stop answer ([UNKNOWN]) blocks new requests. Only a matching end
 * or an explicit local reset after the recovery warning lets that bot take another request.
 * Only a matching, confirmed completion can attribute cached words to the original run ([report]).
 * A result played to the end while waiting for a name gets only an acknowledgement.
 * No automatic replacement. Only a fresh, admitted instruction can request that work.
 *
 * The replaced run's cards leave voice at once ([SpokenApprovals.replaced]). Only the matching request's run is
 * stopped, by its id (T-301's route): never the bot's session, another of its requests or another bot. The engine owns
 * the call; this class holds only what is under way.
 */
internal class Corrections {
    /** Shared by a parked turn and its later spoken notice. A replay cannot settle a disagreement. */
    class End(val botId: String, val turnId: String, val outcome: String) {
        var disputed = false
            private set

        fun dispute() { disputed = true }
    }

    /** Record the target and whether new work was proposed, never a request to resend. */
    class Pending(val target: String, val bot: CallBot, val change: Boolean, val since: Long) {
        /** The target's run, once it has an id: the stop goes to it. */
        var turnId: String? = null
        // A local warning is not an answer. The first response can arrive after it.
        var timedOut = false
        var answered = false
        // The stop route can retire the run without identifying its cached words.
        var finishDeadline: Long? = null
        // The correction may outlive its original turn after a timeout or restart.
        var canQuote = true
        // The stop was sent, but the run ID no longer identifies the request.
        // Keep this through restart even when the stream forgets the dispute.
        var disputedTarget = false
            private set

        fun disputeTarget() {
            disputedTarget = true
            finishDeadline = null
        }
        var warned = false
        var released = false
    }

    private val pending = mutableListOf<Pending>()

    fun start(target: String, bot: CallBot, change: Boolean, at: Long): Pending =
        Pending(target, bot, change, at).also { pending += it }

    /** The correction of [target], if one is under way. */
    fun of(target: String): Pending? = pending.firstOrNull { it.target == target }

    fun byTurn(botId: String, turnId: String): Pending? = pending.firstOrNull { it.bot.id == botId && it.turnId == turnId }

    fun waiting(botId: String) = pending.firstOrNull { it.bot.id == botId && !it.released }
    fun awaitingStart(botId: String) = pending.filter { it.bot.id == botId && it.turnId == null }
    fun expiredFinishes(at: Long) = pending.filter { it.finishDeadline?.let { end -> at >= end } == true }
    fun missing(at: Long) = pending.filter { it.finishDeadline == null && !it.warned && at - it.since >= RECOVERY_MS }

    /** Corrections whose stop has had no answer for [waitMs]. */
    fun overdue(at: Long, waitMs: Long): List<Pending> = pending.filter { !it.answered && !it.timedOut && at - it.since >= waitMs }

    fun replayGap(botId: String) {
        for (job in pending) if (job.bot.id == botId) job.canQuote = false
    }

    fun done(correction: Pending) {
        pending.remove(correction)
    }

    companion object {
        const val RECOVERY_MS = 30_000L
        const val REUSE_MS = 12_000L
        const val RECOVERY = "I can't confirm that stop. The old job may still act."
        fun guide(command: CorrectionRules.FollowUp): String {
            val purpose = if (command == CorrectionRules.FollowUp.Use) "send the change" else "move on"
            return "Check first. To $purpose, say my name and, ${command.phrase}."
        }
        fun askAgain(bot: CallBot) = "I didn't send the change. Check first, then ask ${bot.name} again."

        const val SIGNALLED = "I asked that one to stop. It may still go through."

        // Identify the old result explicitly. Never resume its playback or read out a superseded long answer.
        fun report(outcome: String): String = when (outcome) {
            "cancelled", "interrupted" -> STOPPED
            "success" -> finished(null)
            "failure" -> FAILED
            else -> "I can't confirm what happened to the original job."
        }

        fun finished(result: String?): String =
            if (!result.isNullOrBlank() && result.length <= 160) "The original run finished. It reported, $result"
            else "The original run finished. I can't tell which changes took effect."

        const val FAILED = "That run failed. I can't tell what it already did."
        const val STOPPED = "Stopped that one. Anything already done stays done."
        const val FINISHED = "That one had already finished before I could stop it."
        const val UNKNOWN = "I couldn't stop that one, so it may still go through."
    }
}
