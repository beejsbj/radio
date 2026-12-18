package dev.burooj.cockpitradio.call

/**
 * Corrections under way (T-313). Burooj changed a request while its run was still going ([CorrectionRules]): the call
 * stops that run by its id. No v0 stop or completion proves that a tool did nothing.
 *
 * A signal ([SIGNALLED]) or missing stop answer ([UNKNOWN]) blocks new requests until the original ends.
 * On completion or an already-finished response, identify the original result ([report]) before the next
 * answer. A result played to the end while waiting for a name gets only an acknowledgement.
 * Discard the proposed change. A fresh request after the report can go through normal admission.
 *
 * The replaced run's cards leave voice at once ([SpokenApprovals.replaced]). Only the matching request's run is
 * stopped, by its id (T-301's route): never the bot's session, another of its requests or another bot. The engine owns
 * the call; this class holds only what is under way.
 */
internal class Corrections {
    /** Record the target and whether new work was proposed, never a request to resend. */
    class Pending(val target: String, val bot: CallBot, val change: Boolean, val since: Long) {
        /** The target's run, once it has an id: the stop goes to it. */
        var turnId: String? = null
        // A local warning is not an answer. The first response can arrive after it.
        var timedOut = false
        var answered = false
    }

    private val pending = mutableListOf<Pending>()

    fun start(target: String, bot: CallBot, change: Boolean, at: Long): Pending =
        Pending(target, bot, change, at).also { pending += it }

    /** The correction of [target], if one is under way. */
    fun of(target: String): Pending? = pending.firstOrNull { it.target == target }

    fun byTurn(botId: String, turnId: String): Pending? = pending.firstOrNull { it.bot.id == botId && it.turnId == turnId }

    fun waitingFor(botId: String): Boolean = pending.any { it.bot.id == botId }

    /** Corrections whose stop has had no answer for [waitMs]. */
    fun overdue(at: Long, waitMs: Long): List<Pending> = pending.filter { !it.answered && !it.timedOut && at - it.since >= waitMs }

    fun done(correction: Pending) {
        pending.remove(correction)
    }

    companion object {
        fun askAgain(bot: CallBot) = "I didn't send the change. Check first, then ask ${bot.name} again."

        const val SIGNALLED = "I asked that one to stop. It may still go through."

        // Identify the old result explicitly. Never resume its playback or read out a superseded long answer.
        fun report(outcome: String, result: String?): String = when (outcome) {
            "cancelled", "interrupted" -> STOPPED
            "success" -> finished(result)
            else -> FAILED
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
