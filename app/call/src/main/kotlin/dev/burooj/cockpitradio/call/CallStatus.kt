package dev.burooj.cockpitradio.call

/**
 * Where the call stands, as the engine sees it after the last event: what the call screen shows.
 * At most one of the flags is set, in this order of precedence.
 *
 * @property talking the gate is open: Burooj is speaking. In a hands-free call (T-213), whose gate
 *   stays open, the call is listening and none of the flags below applies.
 * @property recognising the gate shut and the audio front is still turning the turn into text.
 *   The talk control is ignored until it finishes, so a quick re-tap can't lose the turn.
 * @property speaking a reply is playing.
 * @property asking a turn was sent and its answer hasn't come.
 * @property unanswered the bot that last didn't answer ([CallAction.NoAnswer]), until Burooj talks
 *   again or a reply is spoken.
 * @property gateClosed a hands-free call with an enrolled voice whose gate has closed (T-216): the
 *   conversation went quiet, or Burooj turned to someone else. The microphone still listens, and
 *   only a line that calls a bot by name opens the gate again.
 */
data class CallStatus(
    val talking: Boolean = false,
    val recognising: Boolean = false,
    val speaking: Boolean = false,
    val asking: Boolean = false,
    val unanswered: CallBot? = null,
    val gateClosed: Boolean = false,
)
