package dev.burooj.cockpitradio.call

/**
 * The own-voice gate (glossary: Gate; T-216) of a hands-free call with an enrolled voice. Part of the
 * [CallEngine], kept in its own class so the engine only asks it questions at a few points.
 *
 * Two tests, one after the other:
 *  1. **Whose voice.** The audio front checks every stretch of speech against Burooj's enrolled
 *     voice and says so on the [CallEvent.SpeechSegment]. Only [OwnVoice.Burooj] is [admitted];
 *     a stretch from someone else, or one the check couldn't judge, is dropped where it arrives, so it
 *     never reaches a bot, the judge, the live voice, the transcript or a mark. It fails closed.
 *  2. **To whom.** Each of Burooj's own turns goes to the judge, which says whether it was meant for a
 *     bot ([admitsTurn]). The gate is open when the call starts, since calling a bot is addressing
 *     it, and while it is open any line for a bot goes, with or without a name: the judge only
 *     watches. A line the judge hears as meant for someone in the room is dropped and closes the gate.
 *     So does [quietMs] of quiet ([quiet]). While it is closed only a line that calls a bot by name
 *     goes, and that opens it again.
 *
 * The phone's own rules ([AddressingRules]) answer when the judge's chain is off or slow. They can
 * hear a name but not a turn to someone else (their answer is always "for a bot"), so with the chain
 * off the gate still closes after quiet and still needs a name to open, but it cannot hear Burooj
 * turn away mid-conversation.
 */
internal class OwnVoiceGate(var quietMs: Long) {
    /** Whether the conversation's gate is open. */
    var open = true
        private set

    /** When the conversation last showed signs of life: Burooj's own words, a turn, a reply. */
    private var lastHeardAt = 0L

    /** Whether a stretch with this [voice] may count at all. */
    fun admitted(voice: OwnVoice): Boolean = voice == OwnVoice.Burooj

    /** Burooj spoke, a turn is in flight, or a reply plays at [at]: the conversation is not quiet. */
    fun heard(at: Long) {
        if (at > lastHeardAt) lastHeardAt = at
    }

    /**
     * Whether Burooj's finished turn, which the judge (or the phone's rules) placed as [answer], goes
     * to a bot at [at]. Opens or closes the gate to match.
     */
    fun admitsTurn(answer: JudgeAnswer.Addressed, at: Long): Boolean {
        val goes = when {
            !answer.toABot -> false
            open -> true
            else -> answer.botId != null
        }
        open = goes
        if (goes) heard(at)
        return goes
    }

    /** Time has reached [at]; [busy] while a turn is held, sent or answered, or a reply plays.
     *  True when the gate closes now. */
    fun quiet(at: Long, busy: Boolean): Boolean {
        if (busy) heard(at)
        if (!open || at - lastHeardAt < quietMs) return false
        open = false
        return true
    }
}
