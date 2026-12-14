package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.JudgeQuestion

/**
 * The plugin's judge chain, asked over the backend (T-215). It answers the addressing question
 * only; any other question, and any failure, is the [FallbackJudge]'s to hand to the phone's rules.
 */
class PluginJudge(private val backend: Backend) : Judge {
    /** The backend said it has no judge (its chain is off, or every provider failed). That holds
     *  for the rest of the call, so it isn't asked again: one round trip, not one per line. An
     *  unreachable backend is asked again, since that may pass. */
    @Volatile private var noJudge: BackendException.NoJudge? = null

    override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
        noJudge?.let { throw it }
        return when (question) {
            is JudgeQuestion.Addressed -> try {
                backend.judgeAddressed(question.transcript, question.currentBotId)
                    .let { JudgeAnswer.Addressed(it.botId, it.toABot) }
            } catch (e: BackendException.NoJudge) {
                noJudge = e
                throw e
            }
            else -> throw UnsupportedOperationException("the plugin judges addressing only")
        }
    }
}

/** The judge a call uses: the plugin's chain, and the phone's rules when that fails. [log] hears
 *  why it fell back, by error class only: what Burooj said is never logged. */
fun callJudge(backend: Backend, log: (String) -> Unit = {}): Judge =
    FallbackJudge(PluginJudge(backend)) { reason -> log("judge: the phone's rules decide ($reason)") }
