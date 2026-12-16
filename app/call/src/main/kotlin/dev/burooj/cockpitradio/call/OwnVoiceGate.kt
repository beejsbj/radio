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
 * [perTurn] (T-299, [GateScope.PerTurn]): the gate opens for one turn only. Each line it lets through closes
 * it again, so the next must call a bot by name, or follow a Talk press ([talkPressed]); the call's start
 * opens it for the first. A call keeps the scope it started with.
 *
 * The phone's own rules ([AddressingRules]) answer when the judge's chain is off or slow. They can
 * hear a name but not a turn to someone else (their answer is always "for a bot"), so with the chain
 * off the gate still closes after quiet and still needs a name to open, but it cannot hear Burooj
 * turn away mid-conversation.
 */
internal class OwnVoiceGate(var quietMs: Long, val perTurn: Boolean = false) {
    private var openFromConversation = !perTurn
    private var startPending = perTurn
    private var talkFrom: Long? = null

    /** What the call shows while waiting for speech. Each pending opening applies to one turn. */
    val open: Boolean get() = openFromConversation || startPending || talkFrom != null

    fun openFor(addressedByStartOrTalk: Boolean): Boolean = openFromConversation || addressedByStartOrTalk

    /** When the conversation last showed signs of life: Burooj's own words, a turn, a reply. */
    private var lastHeardAt = 0L

    /** The spans of the latest stretches that weren't Burooj's, for spotter hits that come after them. */
    private val others = ArrayDeque<LongRange>()

    /** Whether a stretch with this [voice] may count at all. */
    fun admitted(voice: OwnVoice): Boolean = voice == OwnVoice.Burooj

    /** The stretch from [startedAt] to [endedAt] wasn't Burooj's, and was dropped. */
    fun dropped(startedAt: Long, endedAt: Long) {
        // A span that came out backwards still covers its stretch (PR #45 round 3, Hydrogen 2).
        others.addLast(minOf(startedAt, endedAt)..maxOf(startedAt, endedAt))
        while (others.size > KEPT_SPANS) others.removeFirst()
    }

    /**
     * Whether a keyword-spotter hit at [at] may have been heard in a stretch that wasn't Burooj's, so
     * it's someone else's command or marker (PR #45 round 2, Sonnet F1). The spotter lags the speech, so
     * a hit up to [HIT_LAG_MS] after such a stretch ended may be its, even once its segment is in. A
     * stretch that began since ([latestStart]), long enough before the hit to hold the phrase, has it
     * instead. Otherwise, in doubt, it's someone else's: it fails closed.
     */
    fun othersHit(at: Long, latestStart: Long?): Boolean = others.any { span ->
        at >= span.first && at <= span.last + HIT_LAG_MS &&
            !(latestStart != null && latestStart > span.last && at - latestStart >= HandsFreeTurns.MIN_PHRASE_MS)
    }

    /** Talk addresses the line being said, or the next one. Earlier speech can still be waiting on a verdict. */
    fun talkPressed(at: Long, turnFrom: Long?) {
        if (!perTurn) return
        talkFrom = turnFrom ?: at
        heard(at)
    }

    /** Give the opening to one finished turn before it enters the judge queue. Talk applies by speech time. */
    fun takeStartOrTalkAddress(speechEndedAt: Long?): Boolean {
        val from = talkFrom
        val addressedByTalk = from != null && speechEndedAt != null && speechEndedAt > from
        if (addressedByTalk) talkFrom = null
        val addressedByStart = startPending
        startPending = false
        return addressedByStart || addressedByTalk
    }

    /** Burooj spoke, a turn is in flight, or a reply plays at [at]: the conversation is not quiet. */
    fun heard(at: Long) {
        if (at > lastHeardAt) lastHeardAt = at
    }

    /**
     * Whether Burooj's finished turn, which the judge (or the phone's rules) placed as [answer], goes
     * to a bot at [at]. Opens or closes the gate to match; per turn, a turn that goes closes it behind it.
     */
    fun admitsTurn(answer: JudgeAnswer.Addressed, at: Long, addressedByStartOrTalk: Boolean): Boolean {
        val goes = when {
            !answer.toABot -> false
            openFor(addressedByStartOrTalk) -> true
            else -> answer.botId != null
        }
        openFromConversation = goes && !perTurn
        if (goes) heard(at)
        return goes
    }

    /** Time has reached [at]; [busy] while a turn is held, sent or answered, or a reply plays.
     *  True when the gate closes now. */
    fun quiet(at: Long, busy: Boolean): Boolean {
        if (busy) heard(at)
        if (!open || at - lastHeardAt < quietMs) return false
        openFromConversation = false
        startPending = false
        talkFrom = null
        return true
    }

    companion object {
        /** How long after a stretch ends a spotter hit may still be from it: the marker's lag. */
        const val HIT_LAG_MS = FeltOff.SPOT_LAG_MS

        private const val KEPT_SPANS = 4
    }
}
