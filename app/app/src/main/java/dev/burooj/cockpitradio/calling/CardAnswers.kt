package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Sends a card's spoken answer to the backend (T-218): an approval's once or deny, or a question's choice. Every
 * answer the call gives a card goes through [handle], so the checks here can't be skipped:
 *
 *  - never from a call started on a locked phone ([startedLocked]), nor while the phone is locked or its screen dark
 *    at the moment of the answer ([lockedNow]): whoever spoke may not be Burooj (T-309 story 28). Nothing is sent;
 *    the engine hears [RunEvent.AnswerNotTaken] with `locked`, says so, and the card stays on the phone. Except a no
 *    to an approval while locked: a deny is safe whoever says it, so it is sent (T-345 item 3, Burooj's call). A
 *    question's answer isn't, even a "No": what the bot does with it is the bot's;
 *  - nothing in a [dryRun] (debug proofs), where the card is the phone's too;
 *  - an answer the backend doesn't take is the phone's as well.
 *
 * It logs the bot's id, never the answer.
 *
 * Split out of [CallRuntime] so the lock check at answer time has a test (T-345 item 1).
 */
internal class CardAnswers(
    private val backend: Backend,
    private val startedLocked: Boolean,
    private val lockedNow: () -> Boolean,
    private val dryRun: Boolean,
    private val sends: CoroutineScope,
    private val now: () -> Long,
    private val post: (() -> CallEvent?) -> Unit,
    private val log: (String) -> Unit,
) {
    /** Answer the card [action] is about; false if [action] isn't a card's answer. */
    fun handle(action: CallAction): Boolean {
        when (action) {
            is CallAction.AnswerApproval -> {
                val choice = CallRuntime.approvalChoice(action.approved, startedLocked)
                if (choice == null) {
                    // The engine never asks this of such a call; if it ever did, nothing is approved (T-293 gap 7).
                    log("an approval from a call started on a locked phone: refused")
                    post { CallEvent.Run(now(), RunEvent.AnswerNotTaken(action.botId, action.requestId)) }
                } else {
                    answer(action.botId, action.requestId, denies = !action.approved) {
                        backend.answerApproval(action.botId, action.requestId, choice)
                    }
                }
            }
            is CallAction.AnswerQuestion ->
                answer(action.botId, action.requestId) { backend.answerQuestion(action.botId, action.requestId, action.text) }
            else -> return false
        }
        return true
    }

    private fun answer(botId: String, requestId: String, denies: Boolean = false, send: suspend () -> Unit) {
        if (!CallRuntime.mayAnswerByVoice(startedLocked, lockedNow(), denies)) {
            // Locked or dark at the moment of the answer, though the call began unlocked: whoever spoke may not be
            // Burooj (T-309 story 28). Nothing is sent; the call says the card needs the phone, and it stays open.
            log("the phone is locked: not answering $botId's card by voice")
            post { CallEvent.Run(now(), RunEvent.AnswerNotTaken(botId, requestId, locked = true)) }
            return
        }
        if (dryRun) {
            // Nothing went out, so the call must not wait for a close that won't come: the card stays the phone's.
            log("dry run: not answering $botId's card")
            post { CallEvent.Run(now(), RunEvent.AnswerNotTaken(botId, requestId)) }
            return
        }
        sends.launch {
            try {
                send()
                log("answered $botId's card by voice")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("$botId's card didn't take the answer (${e::class.simpleName})")
                post { CallEvent.Run(now(), RunEvent.AnswerNotTaken(botId, requestId)) }
            }
        }
    }
}

/**
 * Whether the phone's lock has changed since the engine was last told (T-345): the runtime asks every second, and
 * tells the engine ([CallEvent.PhoneLocked]) only of a change. Starts from the lock state the call began with.
 */
internal class LockChanges(private var told: Boolean, private val lockedNow: () -> Boolean) {
    /** The lock state to tell the engine now, or null if it hasn't changed. */
    fun next(): Boolean? {
        val locked = lockedNow()
        if (locked == told) return null
        told = locked
        return locked
    }
}
