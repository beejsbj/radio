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
     * for someone in the room; the gate (T-216) will use it.
     */
    data class Addressed(val botId: String?, val toABot: Boolean = true) : JudgeAnswer
    data class AskOrChange(val isAskOrChange: Boolean) : JudgeAnswer
    /** [Stop] cuts the reply; [PlaysOn] (a backchannel, another speaker, anything else) leaves it playing. */
    enum class Interruption : JudgeAnswer { Stop, PlaysOn }
    enum class YesOrNo : JudgeAnswer { Yes, No, Unclear }
    /**
     * [Short]: he asked for the short version. [Long]: he asked for the full explanation. [Usual]: he asked for neither,
     * so the reply has the usual short spoken style (T-297).
     */
    enum class ReplyLength : JudgeAnswer { Short, Usual, Long }
}

/**
 * The judge a call uses (T-215): [chain], the plugin's judge chain, when it answers; the phone's
 * own rules ([AddressingRules]) when it fails in any way: the plugin can't be reached, its chain is
 * off (the default), or every provider in it failed. [onFallback] hears why, as an exception's class
 * name only: what Burooj said is never logged.
 *
 * Only a failure falls back. An answer from the chain, however unsure, is the answer.
 */
class FallbackJudge(
    val chain: Judge?,
    private val onFallback: (reason: String) -> Unit = {},
) : Judge {
    override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
        val failure = try {
            chain?.let { return it.answer(question) } ?: "NoChain"
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            e::class.simpleName ?: "Exception"
        }
        return when (question) {
            is JudgeQuestion.Addressed -> {
                onFallback(failure)
                AddressingRules.addressed(question.transcript, question.currentBotId, question.bots)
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
