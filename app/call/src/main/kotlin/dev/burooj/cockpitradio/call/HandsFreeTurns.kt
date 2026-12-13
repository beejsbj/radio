package dev.burooj.cockpitradio.call

/**
 * When a hands-free turn ends (T-213; spec user stories 16 and 17). Part of the [CallEngine], kept
 * in its own class so the push-to-talk rules stay as T-211 left them.
 *
 * The audio front reports each stretch of Burooj's speech as it starts ([speechStarted]) and when
 * it ends ([segment], whose `endedAt` is where the pause began), the turn model's verdict on each
 * pause ([verdict]) and the keyword spotter's hits ([keyword]). From those:
 *
 *  - **Turn model** (the default): the turn ends at a pause the turn model calls complete. While it
 *    calls the speech unfinished, the pause does not end the turn, up to
 *    [CallSettings.turnModelMaxPauseMs], after which it ends anyway.
 *  - **Pause slider** (the fallback): the turn ends once a pause reaches [CallSettings.pauseMs],
 *    whatever the turn model says.
 *  - **"Send now"** ends the turn at once: as soon as the transcript of what was being said is in,
 *    whatever the pause or the turn model.
 *  - **"Hold on"** keeps the turn open through any pause until Burooj speaks again, up to
 *    [CallSettings.holdOnMaxMs] of silence.
 *  - A command phrase counts when the keyword spotter hears it, or when Burooj says it on its own
 *    after a pause (a stretch whose whole transcript is the phrase). A transcript that merely ends
 *    in one waits up to [KEYWORD_WAIT_MS] for the spotter to confirm it; unconfirmed, the words
 *    are Burooj's and stay in the turn. Provisional (T-213 review): losing his words is worse than
 *    missing a command now and then.
 *  - A counted phrase is taken off the turn's text: it was said to Radio, not to the bot.
 *  - The spotter lags the speech, so a hit is first placed by when it came: [MIN_PHRASE_MS] or
 *    more into the stretch being said, it is that stretch's; otherwise it is the stretch before's,
 *    the only one whose trailing phrase it can confirm. A hit for a turn that has ended is dropped
 *    rather than carried into the next turn. Within a turn, a command from an earlier stretch no
 *    longer acts once Burooj has carried on (a confirmed phrase still comes off the text), and a
 *    trailing phrase stops waiting for the spotter once a later stretch with speech has ended.
 *  - Speech that starts while a reply is playing is not taken as a turn, and command phrases heard
 *    then are ignored (barge-in is T-217's).
 *
 * Time only moves when an event arrives, so the rules ask for a [CallEvent.Tick] at the moment a
 * pause would run out; a tick that arrives after the turn has moved on changes nothing.
 */
internal class HandsFreeTurns(var settings: CallSettings) {
    /** What a rule decided: a tick to ask for, and the finished turn's text if the turn ended. */
    data class Step(val tickAt: Long? = null, val turn: String? = null, val quiet: Boolean = false)

    private val heard = mutableListOf<String>()
    private var speaking = false
    private var stretchStartedAt = 0L
    private var ignoringStretch = false
    private var pausedAt: Long? = null
    private var completeAt: Long? = null
    private var sendNow = false
    private var holding = false

    /** A command the spotter heard in the stretch being said, before that stretch's transcript. */
    private var spotted: Keyword? = null

    /** A command phrase that a transcript ends with, waiting for the spotter: which, in which of
     *  [heard]'s entries, and since when. */
    private var unconfirmed: Keyword? = null
    private var unconfirmedIndex = -1
    private var unconfirmedSince = 0L
    private var unconfirmedStretchStartedAt = 0L

    private var tickAskedFor: Long? = null

    // What a stretch found when it started, so that one that turns out to be a cue's echo can be taken back.
    private var holdingBefore = false
    private var pausedAtBefore: Long? = null
    private var completeAtBefore: Long? = null

    /** Whether any stretch of this turn was Burooj's own, not made only while a cue sounded (see [segment]). */
    private var ownSpeech = false

    fun speechStarted(at: Long, replyPlaying: Boolean): Step {
        if (replyPlaying) {
            ignoringStretch = true
            return Step()
        }
        speaking = true
        stretchStartedAt = at
        holdingBefore = holding
        pausedAtBefore = pausedAt
        completeAtBefore = completeAt
        // Burooj carries on after "hold on": the usual rules apply from the next pause.
        holding = false
        return Step()
    }

    /**
     * A stretch's transcript is in. [echo]: it was only a cue's own words, taken out by the engine, so
     * it was not Burooj speaking: the hold, the pause and the turn model's verdict stand as they were
     * before it. [duringCue]: it began while a cue sounded, so a turn made only of such stretches is
     * not answered with "heard you" (a leak that came back with every cue would chain them).
     */
    fun segment(event: CallEvent.SpeechSegment, echo: Boolean = false, duringCue: Boolean = false): Step {
        if (ignoringStretch) {
            ignoringStretch = false
            return Step()
        }
        if (echo) {
            speaking = false
            holding = holdingBefore
            pausedAt = pausedAtBefore
            completeAt = completeAtBefore
            spotted = null
            return decide(event.at)
        }
        if (event.transcript.isNotBlank() && !duringCue) ownSpeech = true
        speaking = false
        pausedAt = event.endedAt
        val text = event.transcript.trim()
        val alone = phraseAlone(text)
        val trailing = trailingPhrase(text)
        val spottedHere = spotted
        spotted = null
        // A stretch with speech has ended since the last one's phrase began waiting for the
        // spotter: that phrase stays Burooj's words, and a hit from now on is for this stretch.
        if (text.isNotEmpty()) unconfirmed = null
        when {
            // Said on its own after a pause: a command, with or without the spotter.
            alone != null -> act(alone)
            // The spotter heard this stretch's phrase before its transcript came in.
            trailing != null && trailing == spottedHere -> {
                strip(text, trailing).takeIf { it.isNotEmpty() }?.let { heard += it }
                act(trailing)
            }
            trailing != null -> {
                heard += text
                unconfirmed = trailing
                unconfirmedIndex = heard.lastIndex
                unconfirmedSince = event.at
                unconfirmedStretchStartedAt = event.startedAt
            }
            text.isNotEmpty() -> heard += text
        }
        // The spotter heard a command the transcript missed.
        if (spottedHere != null && alone == null && trailing != spottedHere) act(spottedHere)
        return decide(event.at)
    }

    fun verdict(event: CallEvent.TurnModelVerdict): Step {
        if (settings.endOfTurn != EndOfTurnMethod.TurnModel) return Step()
        if (event.complete) completeAt = event.pausedAt
        return decide(event.at)
    }

    /**
     * [cueSince]: when the cue sounding (or just over) began, if one is. A command phrase heard then
     * is the cue's voice coming back unless it was said in speech that began before the cue (the
     * spotter lags the speech by up to about a second, so such a hit can arrive as a cue starts).
     */
    fun keyword(at: Long, keyword: Keyword, replyPlaying: Boolean, cueSince: Long? = null): Step {
        // A command phrase inside a reply that is playing is the bot's voice coming back.
        if (replyPlaying) return Step()
        if (cueSince != null) {
            val saidBefore = (speaking && stretchStartedAt < cueSince) || (unconfirmed == keyword && unconfirmedStretchStartedAt < cueSince)
            if (!saidBefore) return Step()
        }
        if (keyword != Keyword.SendNow && keyword != Keyword.HoldOn) return Step()
        // First, which stretch the hit belongs to, by when it came; only then what it matches.
        when {
            // Said in the stretch Burooj is saying: it counts once that stretch's transcript is in,
            // whether that comes before or after this hit.
            speaking && at - stretchStartedAt >= MIN_PHRASE_MS -> spotted = keyword
            // The phrase the last stretch's transcript ended with: confirmed.
            unconfirmed == keyword -> {
                val stripped = strip(heard[unconfirmedIndex], keyword)
                if (stripped.isEmpty()) heard.removeAt(unconfirmedIndex) else heard[unconfirmedIndex] = stripped
                unconfirmed = null
                act(keyword)
            }
            // Said in an earlier stretch of a turn that has since ended.
            heard.isEmpty() -> return Step()
            // Said in this turn, and missed by its transcript.
            else -> act(keyword)
        }
        return decide(at)
    }

    /** The talk control, in a hands-free call: send the turn now. Nothing was said aloud. */
    fun sendNowPressed(at: Long): Step {
        // Burooj's own "send now": no phrase is left waiting for the spotter.
        unconfirmed = null
        sendNow = true
        holding = false
        return decide(at)
    }

    fun tick(at: Long): Step = decide(at)

    /** The call stopped listening: what was heard so far is the turn. */
    fun flush(): Step = if (heard.isEmpty()) Step().also { reset() } else finish()

    fun reset() {
        heard.clear()
        speaking = false
        stretchStartedAt = 0L
        ignoringStretch = false
        pausedAt = null
        completeAt = null
        sendNow = false
        holding = false
        spotted = null
        unconfirmed = null
        unconfirmedIndex = -1
        tickAskedFor = null
        ownSpeech = false
    }

    private fun act(keyword: Keyword) {
        // Once Burooj is speaking again he has carried on: a command from an earlier stretch
        // no longer acts, "send now" and "hold on" alike.
        if (speaking) return
        when (keyword) {
            Keyword.SendNow -> {
                sendNow = true
                holding = false
            }
            Keyword.HoldOn -> holding = true
            else -> Unit
        }
    }

    private fun decide(now: Long): Step {
        // Wait for the transcript of what is being said.
        if (speaking) return Step()
        if (unconfirmed != null) {
            val until = unconfirmedSince + KEYWORD_WAIT_MS
            if (now < until) return ask(until)
            // Never confirmed: the words were Burooj's, not a command.
            unconfirmed = null
        }
        if (sendNow) return finish()
        val pause = pausedAt ?: return Step()
        if (heard.isEmpty()) return Step()
        val limit = when {
            holding -> settings.holdOnMaxMs
            settings.endOfTurn == EndOfTurnMethod.Pause -> settings.pauseMs
            completeAt == pause -> 0L
            else -> settings.turnModelMaxPauseMs
        }
        if (now - pause >= limit) return finish()
        return ask(pause + limit)
    }

    private fun ask(wake: Long): Step {
        if (tickAskedFor == wake) return Step()
        tickAskedFor = wake
        return Step(tickAt = wake)
    }

    private fun finish(): Step {
        val text = heard.joinToString(" ")
        val quiet = !ownSpeech
        reset()
        return Step(turn = text.ifEmpty { null }, quiet = quiet)
    }

    companion object {
        /** How long a transcript that ends in a command phrase waits for the spotter to confirm it.
         *  On the S23+ the spotter reported phrases about 650 ms after they were said. */
        const val KEYWORD_WAIT_MS = 1_000L

        /** The least time from the start of a stretch of speech to a spotter hit for a phrase said
         *  in it: the phrase takes time to say, and the spotter lags. An earlier hit was said before. */
        const val MIN_PHRASE_MS = 600L

        private val SEND_NOW_ALONE = Regex("""^[\s,.;:!?-]*send now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val HOLD_ON_ALONE = Regex("""^[\s,.;:!?-]*hold on[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val TRAILING_HOLD_ON = Regex("""[\s,.;:!?-]*\bhold on[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val TRAILING_SEND_NOW = Regex("""[\s,.;:!?-]*\bsend now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)

        private fun phraseAlone(text: String): Keyword? = when {
            SEND_NOW_ALONE.matches(text) -> Keyword.SendNow
            HOLD_ON_ALONE.matches(text) -> Keyword.HoldOn
            else -> null
        }

        private fun trailingPhrase(text: String): Keyword? = when {
            TRAILING_SEND_NOW.containsMatchIn(text) -> Keyword.SendNow
            TRAILING_HOLD_ON.containsMatchIn(text) -> Keyword.HoldOn
            else -> null
        }

        private fun strip(text: String, keyword: Keyword): String = when (keyword) {
            Keyword.SendNow -> text.replace(TRAILING_SEND_NOW, "")
            Keyword.HoldOn -> text.replace(TRAILING_HOLD_ON, "")
            else -> text
        }.trim()
    }
}
