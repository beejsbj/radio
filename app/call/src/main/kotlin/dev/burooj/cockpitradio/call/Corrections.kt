package dev.burooj.cockpitradio.call

/**
 * Corrections under way (T-313). Burooj changed a request while its run was still going ([CorrectionRules]): the call
 * stops that run by its id, and sends the line in its place only once it knows what the stop did.
 *
 *  - Signalled ([TurnStopOutcome.Stopping]): a request to stop, not proof of cancellation ([SIGNALLED]). The call
 *    holds the replacement until the job ends. If it succeeds anyway, report the outcome in context ([afterSignal]).
 *  - It had already finished ([TurnStopOutcome.AlreadyFinished], or its reply is in): the call says so ([FINISHED]),
 *    drops the stale reply, and sends the replacement.
 *  - Not known (a refusal, no network, or no answer within [CallEngine.STOP_WAIT_MS]): the call says it may still go
 *    through ([UNKNOWN]) and sends nothing else until that run ends. Its run is no longer stopped by the call: its
 *    reply is what happened, and is spoken; then the replacement goes. Nothing goes while the outcome is uncertain.
 *  - A completion settles it too: success, cancellation or failure. None proves that an effect was reversed.
 *
 * The replaced run's cards leave voice at once ([SpokenApprovals.replaced]). Only the matching request's run is
 * stopped, by its id (T-301's route): never the bot's session, another of its requests or another bot. The engine owns
 * the call; this class holds only what is under way.
 */
internal class Corrections {
    /** [replacement] (null: a cancel) changes [target], [bot]'s request, said at [since]. */
    class Pending(val target: String, val bot: CallBot, val replacement: JudgeQueue.Line?, val since: Long) {
        /** The target's run, once it has an id: the stop goes to it. */
        var turnId: String? = null
        var outcome: TurnStopOutcome? = null
    }

    private val pending = mutableListOf<Pending>()

    /** Replacements sent, by client turn id, with their bot: while one runs, a late answer to its bot's old card is
     *  kept from it ([SpokenApprovals.lateAnswer]). */
    private val replacements = mutableMapOf<String, String>()

    fun start(target: String, bot: CallBot, replacement: JudgeQueue.Line?, at: Long): Pending =
        Pending(target, bot, replacement, at).also { pending += it }

    /** The correction of [target], if one is under way. */
    fun of(target: String): Pending? = pending.firstOrNull { it.target == target }

    fun byTurn(botId: String, turnId: String): Pending? = pending.firstOrNull { it.bot.id == botId && it.turnId == turnId }

    fun waitingFor(botId: String): Boolean = pending.any { it.bot.id == botId }

    /** Corrections whose stop has had no answer for [waitMs]. */
    fun overdue(at: Long, waitMs: Long): List<Pending> = pending.filter { it.outcome == null && at - it.since >= waitMs }

    fun done(correction: Pending) {
        pending.remove(correction)
    }

    fun replacing(clientTurnId: String, botId: String) {
        replacements[clientTurnId] = botId
    }

    /** [clientTurnId]'s run ended: its bot, if it was a replacement. */
    fun replacementEnded(clientTurnId: String): String? = replacements.remove(clientTurnId)

    companion object {
        const val SIGNALLED = "I asked that one to stop. It may still go through."

        // Identify the old result explicitly. Never resume its playback or read out a superseded long answer.
        fun afterSignal(result: String?): String =
            if (!result.isNullOrBlank() && result.length <= 160) "The original run finished. It reported, $result"
            else "The original run finished. I can't tell which changes took effect."

        const val FAILED = "That run failed. I can't tell what it already did."
        const val STOPPED = "Stopped that one. Anything already done stays done."
        const val FINISHED = "That one had already finished before I could stop it."
        const val UNKNOWN = "I couldn't stop that one, so it may still go through."
    }
}
