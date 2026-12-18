package dev.burooj.cockpitradio.call

/**
 * Barge-in (T-217; spec stories 37 and 38): Burooj speaks over a reply in a hands-free call. Part of the [CallEngine],
 * kept in its own class: what one stretch spoken over a reply is waiting for.
 *
 * The reply ducks the moment the audio front says speech began ([started]). The stretch that began then is the
 * barge-in's ([owns]), not a turn's: once its transcript is in, another voice, nothing said, or the reply's own words
 * heard back restore the volume; anything else is put to the judge ([asked]), or with "stop at once" cuts the reply.
 * The judge's answer, or the phone's rules once it has taken [CallEngine.JUDGE_TIMEOUT_MS], says "stop" (cut, and
 * what he asked for after it is his turn) or not (restore).
 *
 * Tied to the reply that ducked ([utterance], PR #42 round 2): a "stop" cuts that reply only, never one that began
 * after it, and only the stretch that began with the duck is claimed, never a later line of his.
 *
 * One decision at a time. [HandsFreeTurns] holds any continuation until the verdict, separately from
 * what was said over a different reply.
 *
 * A duck has a watchdog (PR #42 round 3): if the stretch's words haven't come [DUCK_WATCHDOG_MS] after it began, the
 * volume comes back ([watchdog]) and the stretch stays claimed, so words that come later are still decided.
 */
internal class BargeIn {
    /** When the reply ducked, for the stretch that began then. */
    private var since: Long? = null
    private var questionId: String? = null
    private var askedAt = 0L
    private var stretch: CallEvent.SpeechSegment? = null

    /** The reply that ducked. */
    var utterance: String? = null
        private set

    /** Its words, for telling its own voice heard back from his, even once it has ended. */
    var replyText: String = ""
        private set

    /** Whether the reply is turned down now: from the duck until the watchdog gives its volume back. */
    var ducked = false
        private set

    /** A stretch spoken over [utterance], decided; [ducked]: the reply was still turned down. */
    class Decided(val stretch: CallEvent.SpeechSegment, val utterance: String?, val ducked: Boolean = true)

    /** Whether a stretch spoken over the reply is being decided: ducked, its transcript not in or not judged yet. */
    val active: Boolean get() = since != null

    /** The transcript may be a name said before a hold expires. Wait for its verdict. */
    val pendingAt: Long? get() = stretch?.at
    val pendingSpeechAt: Long? get() = stretch?.endedAt ?: since?.takeIf { ducked }

    /** Speech began over [utterance] at [at]: true if that ducks it. False while a stretch over the same reply is
     *  being decided, or one is with the judge; one left over from an earlier reply, never judged, gives way, and so
     *  does one whose volume the watchdog gave back. */
    fun started(at: Long, utterance: String, replyText: String): Boolean {
        if (since != null && (questionId != null || ducked && this.utterance == utterance)) return false
        clear()
        since = at
        this.utterance = utterance
        this.replyText = replyText
        ducked = true
        return true
    }

    /** The reply ducked at [since] whose stretch has no words in by [at], past [DUCK_WATCHDOG_MS]: its volume comes
     *  back. Returns the reply, once. */
    fun watchdog(at: Long): String? {
        val from = since ?: return null
        if (!ducked || questionId != null || at - from < DUCK_WATCHDOG_MS) return null
        ducked = false
        return utterance
    }

    /** Whether [event] is the stretch that ducked the reply: it began within [CallEngine.SEGMENT_HEAD_MS] of the duck
     *  (the front's pre-speech audio either side), and none is being judged already. A later line is never it. */
    fun owns(event: CallEvent.SpeechSegment): Boolean {
        val from = since ?: return false
        return questionId == null && event.startedAt in (from - CallEngine.SEGMENT_HEAD_MS)..(from + CallEngine.SEGMENT_HEAD_MS)
    }

    /** The judge was asked [questionId] at [at] about [stretch], his words only. */
    fun asked(questionId: String, at: Long, stretch: CallEvent.SpeechSegment) {
        this.questionId = questionId
        askedAt = at
        this.stretch = stretch
    }

    /** The judge answered [questionId]: the stretch it was about, if it is this one's. */
    fun answered(questionId: String): Decided? =
        stretch?.takeIf { questionId == this.questionId }?.let { Decided(it, utterance, ducked) }?.also { clear() }

    /** The judge has taken too long by [at]: the stretch, for the phone's rules to decide. */
    fun timedOut(at: Long): Decided? =
        stretch?.takeIf { questionId != null && at - askedAt >= CallEngine.JUDGE_TIMEOUT_MS }?.let { Decided(it, utterance, ducked) }?.also { clear() }

    fun clear() {
        since = null
        questionId = null
        stretch = null
        utterance = null
        replyText = ""
        ducked = false
    }

    companion object {
        /**
         * How long a duck waits for its stretch's words: 10 s. The front closes every stretch with a segment, so this
         * is for one that never comes (the recogniser failed, the pipeline restarted). A stop with a sentence after it
         * is a few seconds, and its words come about a second after he stops; 10 s leaves room for a long one, and a
         * reply left turned down for no reason is quiet for 10 s at most. A stretch that outlasts it is still decided.
         */
        const val DUCK_WATCHDOG_MS = 10_000L
    }
}
