package dev.burooj.cockpitradio.call

/**
 * Barge-in (T-217; spec stories 37 and 38): Burooj speaks over a reply in a hands-free call. Part of the [CallEngine],
 * kept in its own class: what one stretch spoken over a reply is waiting for.
 *
 * The reply ducks the moment the audio front says speech began ([started]). The stretch is then the barge-in's
 * ([owns]), not a turn's: once its transcript is in, another voice, nothing said, or the reply's own words heard
 * back restore the volume; anything else is put to the judge ([asked]). Its answer, or the phone's rules once the
 * judge has taken [CallEngine.JUDGE_TIMEOUT_MS], says "stop" (cut, and what followed the stop word is his turn),
 * "mm-hm" or another speaker (restore).
 *
 * One stretch at a time: speech that begins while one is being decided is ignored, as speech over a reply was before.
 */
internal class BargeIn {
    /** When the reply ducked, for the stretch that began then. */
    private var since: Long? = null
    private var questionId: String? = null
    private var askedAt = 0L
    private var stretch: CallEvent.SpeechSegment? = null

    /** Whether a stretch spoken over the reply is being decided: ducked, its transcript not in or not judged yet. */
    val active: Boolean get() = since != null

    /** Speech began over a reply at [at]: true if that ducks it, false if a stretch is already being decided. */
    fun started(at: Long): Boolean {
        if (since != null) return false
        since = at
        return true
    }

    /** Whether [event] is the stretch that ducked the reply: it began then or after (less the front's pre-speech
     *  audio), and none is being judged already. */
    fun owns(event: CallEvent.SpeechSegment): Boolean {
        val from = since ?: return false
        return questionId == null && event.startedAt >= from - CallEngine.SEGMENT_HEAD_MS
    }

    /** The judge was asked [questionId] at [at] about [stretch], his words only. */
    fun asked(questionId: String, at: Long, stretch: CallEvent.SpeechSegment) {
        this.questionId = questionId
        askedAt = at
        this.stretch = stretch
    }

    /** The judge answered [questionId]: the stretch it was about, if it is this one's. */
    fun answered(questionId: String): CallEvent.SpeechSegment? =
        stretch.takeIf { questionId == this.questionId }?.also { clear() }

    /** The judge has taken too long by [at]: the stretch, for the phone's rules to decide. */
    fun timedOut(at: Long): CallEvent.SpeechSegment? =
        stretch.takeIf { questionId != null && at - askedAt >= CallEngine.JUDGE_TIMEOUT_MS }?.also { clear() }

    fun clear() {
        since = null
        questionId = null
        stretch = null
    }
}
