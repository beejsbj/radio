package dev.burooj.cockpitradio.call

/**
 * The judge (glossary: Judge): the small, fast closed questions that run a conversation.
 *
 * The engine never calls it directly. It emits [CallAction.AskJudge]; the app's runtime puts the
 * question to a [Judge] and feeds the answer back as [CallEvent.JudgeAnswered]. That keeps the
 * engine synchronous and lets a timeline test script the judge. A call's judge is a
 * [FallbackJudge]: the plugin's judge chain when it answers, the phone's own rules otherwise (T-215).
 */
fun interface Judge {
    suspend fun answer(question: JudgeQuestion): JudgeAnswer
}

/** The spec's closed questions. */
sealed interface JudgeQuestion {
    /** Was this addressed to a bot, and which one? [bots] are the bots the call can move to. */
    data class Addressed(val transcript: String, val currentBotId: String, val bots: List<CallBot> = emptyList()) : JudgeQuestion

    /** Is it an ask or a change, or just talk? */
    data class AskOrChange(val transcript: String) : JudgeQuestion

    /** Was what Burooj said over a reply "stop"? [names] are the call's bots, which may come before it ("Otto, stop"). */
    data class Interruption(val transcript: String, val names: List<String> = emptyList()) : JudgeQuestion

    /** Was that a clear yes or no? */
    data class YesOrNo(val transcript: String) : JudgeQuestion

    /** How long should the reply be? Asked of the turn itself; it never changes another turn (T-311). */
    data class ReplyLength(val transcript: String) : JudgeQuestion
}

sealed interface JudgeAnswer {
    /**
     * [botId] is the bot Burooj spoke to by name, or null when he named none: the call stays with
     * the bot it is with. [toABot] says whether the line was meant for the call at all, rather than
     * for someone in the room; the gate (T-216) will use it. [fallback]: the phone's own rules answered, not the judge
     * chain, and why (T-312): a name they heard is a clear address, but their "for a bot" for a line with no name is
     * only a default, which gives no authority to act on it.
     */
    data class Addressed(val botId: String?, val toABot: Boolean = true, val fallback: Fallback? = null) : JudgeAnswer
    data class AskOrChange(val isAskOrChange: Boolean) : JudgeAnswer
    /** [Stop] cuts the reply; [PlaysOn] (a backchannel, another speaker, anything else) leaves it playing. */
    enum class Interruption : JudgeAnswer { Stop, PlaysOn }
    enum class YesOrNo : JudgeAnswer { Yes, No, Unclear }
    /**
     * [Short]: he asked for the short version. [Long]: he asked for the full explanation. [Usual]: he asked for neither,
     * so the reply has the usual spoken style (T-297).
     */
    enum class ReplyLength : JudgeAnswer { Short, Usual, Long }
}

/**
 * Why the phone's own rules gave an answer instead of the judge's chain (T-312): the call has [NoJudge] (the chain is
 * off); the chain is on and every provider in it failed this time, [ChainFailed] (the plugin's `judge_failed`, #48
 * round 2); or the judge [Failed] this time in a way that doesn't say whether its chain is on (unreachable, too slow).
 * Null on an answer: the chain gave it.
 */
enum class Fallback { NoJudge, ChainFailed, Failed }

/** The judge's chain is off: there is no judge to ask for the rest of the call (T-312). */
class JudgeOff(message: String = "The judge chain is off.") : RuntimeException(message)

/** The judge's chain is on, and every provider in it failed this time: the plugin's `judge_failed` (#48 round 2). */
class JudgeChainFailed(message: String = "The judge chain failed.") : RuntimeException(message)

/**
 * The judge a call uses (T-215): [chain], the plugin's judge chain, when it answers; the phone's
 * own rules ([AddressingRules]) when it fails in any way: the plugin can't be reached, its chain is
 * off (the default), or every provider in it failed. [onFallback] hears why, as an exception's class
 * name only: what Burooj said is never logged.
 *
 * Only a failure falls back. An answer from the chain, however unsure, is the answer. A fallback answer says which it
 * was (T-312): [Fallback.NoJudge] for no chain or [JudgeOff], [Fallback.ChainFailed] for [JudgeChainFailed], and
 * [Fallback.Failed] for any other failure.
 */
class FallbackJudge(
    val chain: Judge?,
    private val onFallback: (reason: String) -> Unit = {},
) : Judge {
    override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
        var fallback = Fallback.Failed
        val failure = try {
            chain?.let { return it.answer(question) } ?: "NoChain".also { fallback = Fallback.NoJudge }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is JudgeOff) fallback = Fallback.NoJudge
            if (e is JudgeChainFailed) fallback = Fallback.ChainFailed
            e::class.simpleName ?: "Exception"
        }
        return when (question) {
            is JudgeQuestion.Addressed -> {
                onFallback(failure)
                // Which fallback it was decides whether the gate may admit a line that calls no bot by name (T-312).
                AddressingRules.addressed(question.transcript, question.currentBotId, question.bots).copy(fallback = fallback)
            }
            is JudgeQuestion.Interruption -> {
                onFallback(failure)
                InterruptionRules.interruption(question.transcript, question.names)
            }
            is JudgeQuestion.ReplyLength -> {
                onFallback(failure)
                ReplyLengthRules.judge(question.transcript)
            }
            // Was that a clear yes or no (T-218)? The chain doesn't answer it yet, so the phone's rule usually does.
            is JudgeQuestion.YesOrNo -> {
                onFallback(failure)
                YesOrNoRules.judge(question.transcript)
            }
            // The phone has rules for addressing, interruptions, reply length and yes-or-no only; the other questions arrive with later tickets.
            else -> throw IllegalStateException("no judge for ${question::class.simpleName} ($failure)")
        }
    }
}
