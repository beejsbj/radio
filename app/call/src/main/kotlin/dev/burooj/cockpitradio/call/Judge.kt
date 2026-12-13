package dev.burooj.cockpitradio.call

/**
 * The judge (glossary: Judge): the small, fast closed questions that run a conversation.
 *
 * The engine never calls it directly. It emits [CallAction.AskJudge]; the app's runtime puts the
 * question to a [Judge] and feeds the answer back as [CallEvent.JudgeAnswered]. That keeps the
 * engine synchronous and lets a timeline test script the judge. The plugin-backed judge chain and
 * its on-phone fallback rules arrive with T-215; push-to-talk asks nothing.
 */
fun interface Judge {
    suspend fun answer(question: JudgeQuestion): JudgeAnswer
}

/** The spec's closed questions. */
sealed interface JudgeQuestion {
    /** Was this addressed to a bot, and which one? */
    data class Addressed(val transcript: String, val currentBotId: String) : JudgeQuestion

    /** Is it an ask or a change, or just talk? */
    data class AskOrChange(val transcript: String) : JudgeQuestion

    /** Was the interruption "stop", "mm-hm", or another speaker? */
    data class Interruption(val transcript: String) : JudgeQuestion

    /** Was that a clear yes or no? */
    data class YesOrNo(val transcript: String) : JudgeQuestion

    /** How long should the reply be? */
    data class ReplyLength(val transcript: String) : JudgeQuestion
}

sealed interface JudgeAnswer {
    data class Addressed(val botId: String?) : JudgeAnswer
    data class AskOrChange(val isAskOrChange: Boolean) : JudgeAnswer
    enum class Interruption : JudgeAnswer { Stop, Backchannel, OtherSpeaker }
    enum class YesOrNo : JudgeAnswer { Yes, No, Unclear }
    enum class ReplyLength : JudgeAnswer { Short, Long }
}
