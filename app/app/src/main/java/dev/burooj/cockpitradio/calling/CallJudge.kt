package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.JudgeChainFailed
import dev.burooj.cockpitradio.call.JudgeOff
import dev.burooj.cockpitradio.call.JudgeQuestion

/**
 * The plugin's judge chain, asked over the backend (T-215). It answers the addressing question
 * only; any other question, and any failure, is the [FallbackJudge]'s to hand to the phone's rules.
 */
class PluginJudge(private val backend: Backend) : Judge {
    /** The backend said its judge chain is off. That holds for the rest of the call, so it isn't
     *  asked again: one round trip, not one per line. Thrown as [JudgeOff], so the call knows it has
     *  no judge (T-312). A backend that is unreachable, or whose providers all failed this time
     *  ([BackendException.JudgeFailed]), is asked again, since that may pass. A `judge_failed` is thrown as
     *  [JudgeChainFailed]: it proves the chain is on, so the call holds the line (#48 round 2). */
    @Volatile private var off: JudgeOff? = null

    override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
        off?.let { throw it }
        return when (question) {
            is JudgeQuestion.Addressed -> try {
                backend.judgeAddressed(question.transcript, question.currentBotId)
                    .let { JudgeAnswer.Addressed(it.botId, it.toABot) }
            } catch (e: BackendException.NoJudge) {
                throw JudgeOff().also { off = it }
            } catch (e: BackendException.JudgeFailed) {
                throw JudgeChainFailed()
            }
            else -> throw UnsupportedOperationException("the plugin judges addressing only")
        }
    }
}

/** The judge a call uses: the plugin's chain, and the phone's rules when that fails. [log] hears
 *  why it fell back, by error class only: what Burooj said is never logged. */
fun callJudge(backend: Backend, log: (String) -> Unit = {}): Judge =
    FallbackJudge(PluginJudge(backend)) { reason -> log("judge: the phone's rules decide ($reason)") }
