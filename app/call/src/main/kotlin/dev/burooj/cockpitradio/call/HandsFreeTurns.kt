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
 *    are Burooj's and stay in the turn, though a hit that still comes while the turn is open acts,
 *    and takes the phrase off the text if it comes within [LATE_HIT_MS] of the transcript (later,
 *    it can't be told from another phrase, and the words stay). Provisional (T-213 review): losing
 *    his words is worse than missing a command now and then.
 *  - A counted phrase is taken off the turn's text: it was said to Radio, not to the bot. (Not one
 *    that comes more than [LATE_HIT_MS] after the transcript: a "send now" that late still acts, but its
 *    words stay.)
 *  - The spotter lags the speech, so a hit is first placed by when it came: [MIN_PHRASE_MS] or
 *    more into the stretch being said, it is that stretch's; otherwise it is the stretch before's,
 *    the only one whose trailing phrase it can confirm. A hit for a turn that has ended is dropped
 *    rather than carried into the next turn. Within a turn, a command from an earlier stretch no
 *    longer acts once Burooj has carried on (a confirmed phrase still comes off the text), and a
 *    trailing phrase stops waiting for the spotter once a later stretch with speech has ended.
 *  - Speech over a reply belongs to barge-in. The spotter is ignored then. After a cut, the words
 *    after the stop phrase and a verified continuation over that reply join the turn. In guarded
 *    Direct, a completed turn keeps its boundary even if the interruption verdict is late.
 *  - A stretch the own-voice gate turns away (T-216, [otherVoice]) leaves the turn as it was before
 *    the stretch began: no words, no new pause, and a "hold on" still holds.
 *
 * Time only moves when an event arrives, so the rules ask for a [CallEvent.Tick] at the moment a
 * pause would run out; a tick that arrives after the turn has moved on changes nothing.
 */
internal class HandsFreeTurns(
    var settings: CallSettings,
    private val separateCompletedTurn: () -> Boolean = { false },
    private val continuation: (StopPrefix, String, Boolean) -> StopPrefix? = { _, _, _ -> null },
    private val unfinishedNegation: (String) -> Boolean = { false },
) {
    /** What a rule decided: a tick to ask for, and the finished turn's text if the turn ended,
     *  with when the last of its speech ended ([speechEndedAt], for the turn's timings, T-214).
     *  [quiet]: the turn was made only of what a cue's echo can be, so it is sent without cues (T-219). */
    data class Step(
        val tickAt: Long? = null,
        val turn: String? = null,
        val speechEndedAt: Long? = null,
        val quiet: Boolean = false,
        /** The judge also hears the bot name when it was part of a stripped stop phrase (T-299). */
        val addressingText: String? = null,
        val correctionMarker: String? = null,
        val joinedNegation: Boolean = false,
        val repeatRequest: Boolean = false,
        val pressedParts: List<Words> = emptyList(),
    )

    /** Parts of an interruption used for addressing and job selection, never local commands. */
    data class StopPrefix(val botName: String?, val correctionMarker: String?, val protectedStop: Boolean = false)
    data class Words(
        val text: String, val prefix: StopPrefix?, val start: Long, val end: Long,
        val uncertainSend: Boolean = false,
    ) {
        fun address(): String = prefix?.botName?.let { "$it, $text" } ?: text
    }

    // A bare “no wait” has no words to send. Only the very next verified stretch can complete it.
    private var split: Pair<Long, StopPrefix>? = null
    private var splitBrokenAt = Long.MIN_VALUE
    private val unfinishedPauses = mutableSetOf<Long>()

    fun breakCorrection(at: Long) {
        split = null
        splitBrokenAt = maxOf(splitBrokenAt, at)
    }

    private fun rejected(at: Long) {
        // A later failed check must not undo an earlier continuation already waiting for the judge.
        if (later.isEmpty() || at <= later.first().segment.startedAt) breakCorrection(at)
    }

    private fun continuationLimit() = if (settings.endOfTurn == EndOfTurnMethod.Pause) settings.pauseMs
        else minOf(settings.pauseMs, settings.turnModelMaxPauseMs)

    // From speech onset through its pause or interruption verdict. A bare cut with
    // no other words can still have one continuation within the same pause.
    fun mayCorrect(at: Long): Boolean = inProgress || split?.let { (end, _) ->
        at - end in 0L until continuationLimit()
    } == true

    private fun continued(event: CallEvent.SpeechSegment): StopPrefix? {
        val (end, prefix) = split ?: return null
        split = null
        val slider = settings.endOfTurn == EndOfTurnMethod.Pause
        if (event.ownVoice != OwnVoice.Burooj || event.startedAt - end !in 0L until continuationLimit()) return null
        return continuation(prefix, event.transcript, slider || (end in unfinishedPauses && end !in completePauses))
    }

    private val heard = mutableListOf<Words>()

    /** When the last stretch that added words to [heard] ended (T-214's timings). */
    private var heardEndedAt: Long? = null
    private var speaking = false
    private var stretchStartedAt = 0L
    // A missing transcript must not discard the next line. Keep the duck's identity, too: speech
    // over reply B is never part of a correction to A (T-355). Only enrolled calls supply a reply id.
    private class OverReply(val at: Long, val reply: String?, var continued: Boolean = false)
    private val overlaps = ArrayDeque<OverReply>()

    // From asking about a duck until the verdict (at most JUDGE_TIMEOUT_MS). Only segments already
    // admitted by the own-voice check can wait here. A later pause must not send them ahead of "don't".
    private data class Later(val segment: CallEvent.SpeechSegment, val overReply: Boolean, val duringCue: Boolean, val command: Hit?)
    private val later = mutableListOf<Later>()
    private var deciding: String? = null
    private var pausedAt: Long? = null
    /** Pauses the turn model called complete. A set, so a verdict on a cue's echo can't overwrite his. */
    private val completePauses = mutableSetOf<Long>()
    private var sendNow = false
    private var sendPressedAt: Long? = null
    private var holding = false

    /** [holding] as it was when the stretch being said began, for a stretch that proves to be
     *  someone else's (T-216). */
    private var holdingBefore = false

    /** A command the spotter heard in the stretch being said, before that stretch's transcript. */
    private data class Hit(val keyword: Keyword, val tail: LongRange? = null) {
        fun supports(phrase: Keyword?, start: Long, end: Long): Boolean {
            if (tail == null) return true
            if (keyword != phrase) return false
            // A send needs a completed phrase after the cut. A hold can keep the
            // request back before the cut too. The detector and speech endpoint
            // are timed independently, so a hit can precede the end of a stretch
            // already long enough to contain the phrase. A new stretch cannot
            // borrow an earlier hit to strip a label spoken later.
            return if (keyword == Keyword.HoldOn) end <= tail.last || tail.last - start >= MIN_PHRASE_MS
            else end in tail
        }
    }
    private var spotted: Hit? = null

    /** A command phrase that a transcript ends with, waiting for the spotter: which, in which of
     *  [heard]'s entries, and since when. */
    private var unconfirmed: Keyword? = null
    private var unconfirmedIndex = -1
    private var unconfirmedSince = 0L
    private var unconfirmedStretchStartedAt = 0L

    /** A trailing phrase whose wait ran out unconfirmed, and where it is in [heard]: a hit that comes
     *  late, while the turn is still open and no later stretch has had speech, is still its hit. */
    private var lapsed: Keyword? = null
    private var lapsedIndex = -1
    private var lapsedSince = 0L

    private var tickAskedFor: Long? = null

    /** Whether any stretch of this turn was Burooj's own, not made only while a cue sounded (see [segment]). */
    private var ownSpeech = false

    fun speechStarted(at: Long, replyPlaying: Boolean, reply: String? = null): Step {
        if (replyPlaying) {
            overlaps.addLast(OverReply(at, reply))
            return Step()
        }
        // Burooj carries on after "hold on": the usual rules apply from the next pause. Kept from
        // before a stretch still awaiting its verdict, so two other voices in a row restore it (PR #45 round 3).
        if (!speaking) holdingBefore = holding
        speaking = true
        stretchStartedAt = at
        // Nothing else changes until the transcript is in and known to be his (see [segment]): the
        // stretch may be a cue's echo, which changes no state at all.
        return Step()
    }

    /**
     * A stretch's transcript is in. [echo]: it was only a cue's own words, taken out by the engine, so
     * it was not Burooj speaking, and it changes nothing: not the hold, not the pause, not the turn
     * model's verdicts (a verdict on its pause can't match his). [duringCue]: it began while a cue sounded, so a turn made only of such stretches is
     * not answered with "heard you" (a leak that came back with every cue would chain them).
     */
    fun segment(event: CallEvent.SpeechSegment, echo: Boolean = false, duringCue: Boolean = false): Step {
        val overlap = overlap(event.startedAt)
        if (echo || (overlap != null && !overlap.continued && overlap.reply != deciding)) rejected(event.startedAt)
        if (overlap != null) {
            if (overlap.continued && !echo && event.ownVoice == OwnVoice.Burooj) {
                return admit(event.at, event.startedAt, event.endedAt, event.transcript, continued(event))
            }
            if (overlap.continued) return ignored(event.at, event.endedAt)
            if (deciding != null && overlap.reply == deciding && !echo && event.ownVoice == OwnVoice.Burooj) {
                later += Later(event, overReply = true, duringCue, command = null)
            }
            return Step()
        }
        if (echo) {
            speaking = false
            spotted = null
            return decide(event.at)
        }
        if (deciding != null) {
            later += Later(event, overReply = false, duringCue, spotted)
            speaking = false
            spotted = null
            return Step()
        }
        absorb(event, duringCue, continued(event))
        return decide(event.at)
    }

    private fun overlap(startedAt: Long): OverReply? {
        val head = CallEngine.SEGMENT_HEAD_MS
        while (overlaps.isNotEmpty() && overlaps.first().at < startedAt - head) overlaps.removeFirst()
        return if (overlaps.isNotEmpty() && overlaps.first().at <= startedAt + head) overlaps.removeFirst() else null
    }

    fun awaitingInterruption(reply: String?) {
        deciding = reply
    }

    /** On Stop, join speech that continued over this same reply. On PlaysOn, keep only the words
     *  said after it ended. A still-speaking continuation must pass its own voice check as usual. */
    fun interruptionDecided(at: Long, stop: CallEvent.SpeechSegment? = null, rest: String = "", prefix: StopPrefix? = null): List<Step> {
        val reply = deciding
        deciding = null
        if (stop != null && reply != null) {
            // Each pending transcript keeps its own check. Only the latest start holds
            // the turn open while the earlier words arrive.
            val pending = overlaps.filter { it.reply == reply && it.at > stop.endedAt }
            pending.forEach { it.continued = true }
            if (!speaking && pending.isNotEmpty()) speechStarted(pending.last().at, replyPlaying = false)
        }
        split = if (stop != null && stop.ownVoice == OwnVoice.Burooj && rest.isBlank() && prefix?.correctionMarker != null &&
            heard.isEmpty() && stop.endedAt > splitBrokenAt) stop.endedAt to prefix else null
        val following = later.filter { !it.overReply || stop != null }
        later.clear()
        if (following.isEmpty()) {
            return listOf(if (stop != null && rest.isNotBlank()) admit(at, stop.startedAt, stop.endedAt, rest, prefix) else decide(at))
        }
        val newer = stretchSince
        val command = spotted
        spotted = null
        if (stop != null && rest.isNotBlank()) absorb(stop.copy(transcript = rest), duringCue = false, prefix = prefix)
        val steps = mutableListOf<Step>()
        for (part in following) {
            finishBefore(part.segment.startedAt)?.let { steps += it }
            spotted = part.command
            absorb(part.segment, part.duringCue, continued(part.segment))
        }
        finishBefore(newer)?.let { steps += it }
        if (newer != null) {
            speechStarted(newer, replyPlaying = false)
            spotted = command
        }
        return steps + decide(at)
    }

    /**
     * What Burooj asked for after a stop phrase that cut a reply ([text], said from [startedAt] to [endedAt]; T-217):
     * his turn, as if said with no reply playing. Admitted apart from whatever stretch is under way now (T-355): a
     * newer stretch keeps its own start, its speaking state, its command heard so far, and whether it is ignored for
     * having begun over a reply. If he is still speaking, the turn waits for that stretch's end.
     */
    fun admit(at: Long, startedAt: Long, endedAt: Long, text: String, prefix: StopPrefix? = null): Step {
        val newer = stretchStartedAt.takeIf { speaking && it > endedAt }
        val spottedNewer = spotted.takeIf { newer != null }
        // The newer stretch's command is its own: it doesn't act on the stop's words too (PR #56 round 1, Opus 4).
        if (newer != null) spotted = null
        if (!speaking) holdingBefore = holding
        absorb(CallEvent.SpeechSegment(at, startedAt, endedAt, text), duringCue = false, prefix = prefix)
        // A command in the stop's words acts on the words before the newer stretch only: "send now" sends them now, and
        // the newer stretch keeps its own pause and command rules (PR #56 round 2, CodeRabbit).
        val sent = if (newer != null) finishBefore(newer) else null
        if (newer != null) {
            speaking = true
            stretchStartedAt = newer
            spotted = spottedNewer
        }
        return sent ?: decide(at)
    }

    /** Replay the boundary at the next speech start, including when its transcript is still pending.
     *  Otherwise an interruption verdict can join an aside to a request before admission sees either.
     *  Keep any later pause verdicts already received while the reply was ducked. */
    private fun finishBefore(nextStart: Long?): Step? {
        val pause = pausedAt ?: return null
        // A tap covers the speech already in progress when the caller pressed. A spoken
        // command in the older stretch still belongs only to that stretch.
        val tappedBefore = sendPressedAt?.let { nextStart == null || it < nextStart } == true
        if (!sendNow && !tappedBefore && (nextStart == null || heard.isEmpty() || nextStart - pause < pauseLimit(pause) ||
                !separateCompletedTurn())) return null
        val future = completePauses.filter { it > pause }
        val step = finish()
        completePauses += future
        return step
    }

    /** [event]'s words join the turn being said, and its pause is the turn's latest. Never touches the ignore of a
     *  stretch begun over a reply: that is [segment]'s, for that stretch's own words. */
    private fun absorb(event: CallEvent.SpeechSegment, duringCue: Boolean, prefix: StopPrefix? = null) {
        // A bare stop can leave nothing for a queued tap to send. The first
        // words after that tap still get their own pause and recipient.
        if (heard.isEmpty() && sendPressedAt?.let { it < event.startedAt } == true) sendPressedAt = null
        if (event.transcript.isNotBlank() && !duringCue) ownSpeech = true
        speaking = false
        // Burooj carries on after "hold on": the usual rules apply from the next pause.
        holding = false
        pausedAt = event.endedAt
        val text = event.transcript.trim()
        val alone = phraseAlone(text)
        val trailing = trailingPhrase(text)
        // A hit during or just after playback cannot distinguish a command from the caller's
        // literal words. Keep the entire stop tail and its boundary through a delayed verdict.
        // Closing quotes can appear in dictation. Ignore them for this boundary only, never for acting on a command.
        val uncertainSend = prefix?.protectedStop == true && alone == null &&
            TRAILING_SEND_NOW.containsMatchIn(text.trimEnd { it.isWhitespace() || it in ",.;:!?\"'”’»›」』＂＇" })
        val spottedHere = spotted?.takeIf { it.supports(trailing, event.startedAt, event.endedAt) }
            ?.keyword?.takeUnless { uncertainSend && it == Keyword.SendNow }
        spotted = null
        // A stretch with speech has ended since the last one's phrase began waiting for the
        // spotter: that phrase stays Burooj's words, and a hit from now on is for this stretch.
        if (text.isNotEmpty()) {
            unconfirmed = null
            lapsed = null
        }
        when {
            // Said on its own after a pause: a command, with or without the spotter.
            alone != null -> act(alone)
            // The spotter heard this stretch's phrase before its transcript came in.
            trailing != null && trailing == spottedHere -> {
                strip(text, trailing).takeIf { it.isNotEmpty() }?.let {
                    heard += Words(it, prefix, event.startedAt, event.endedAt)
                    heardEndedAt = event.endedAt
                }
                act(trailing)
            }
            trailing != null -> {
                heard += Words(text, prefix, event.startedAt, event.endedAt, uncertainSend = uncertainSend)
                heardEndedAt = event.endedAt
                unconfirmed = trailing
                unconfirmedIndex = heard.lastIndex
                unconfirmedSince = event.at
                unconfirmedStretchStartedAt = event.startedAt
            }
            text.isNotEmpty() -> {
                heard += Words(text, prefix, event.startedAt, event.endedAt, uncertainSend = uncertainSend)
                heardEndedAt = event.endedAt
            }
        }
        // The spotter heard a command the transcript missed.
        if (spottedHere != null && alone == null && trailing != spottedHere) act(spottedHere)
    }

    /**
     * The stretch that just ended was someone else's, or couldn't be judged (T-216): it adds nothing,
     * its pause is not Burooj's, and a command the spotter heard in it is dropped.
     */
    fun otherVoice(at: Long, endedAt: Long, startedAt: Long = endedAt): Step {
        rejected(startedAt)
        if (overlap(startedAt)?.continued == false) return Step()
        return ignored(at, endedAt)
    }

    private fun ignored(at: Long, endedAt: Long): Step {
        if (!speaking) return decide(at)
        // A newer stretch began after this one ended, and is still under way: what is being said
        // now, and any command heard in it, waits for its own verdict (PR #45 round 3, Sonnet 1,
        // Hydrogen 3; the approach from Sonnet's probe).
        if (stretchStartedAt > endedAt) return decide(at)
        speaking = false
        spotted = null
        holding = holdingBefore
        return decide(at)
    }

    fun verdict(event: CallEvent.TurnModelVerdict): Step {
        if (settings.endOfTurn != EndOfTurnMethod.TurnModel) return Step()
        if (event.complete) completePauses += event.pausedAt else unfinishedPauses += event.pausedAt
        return decide(event.at)
    }

    /**
     * [cueSince]: when the cue sounding (or just over) began, if one is. A command phrase heard then
     * is the cue's voice coming back unless it was said in speech that began before the cue (the
     * spotter lags the speech by up to about a second, so such a hit can arrive as a cue starts).
     */
    fun keyword(at: Long, keyword: Keyword, replyPlaying: Boolean, cueSince: Long? = null, replyEndedAt: Long? = null): Step {
        // A command phrase inside a reply that is playing is the bot's voice coming back.
        if (replyPlaying) return Step()
        if (cueSince != null) {
            val saidBefore = (speaking && stretchStartedAt < cueSince) || (unconfirmed == keyword && unconfirmedStretchStartedAt < cueSince)
            if (!saidBefore) return Step()
        }
        if (keyword != Keyword.SendNow && keyword != Keyword.HoldOn) return Step()
        // Use the same speech times whichever observation arrives first.
        if (replyEndedAt != null) {
            val hit = Hit(keyword, replyEndedAt..at)
            val matchesLast = heardEndedAt?.let { hit.supports(unconfirmed, unconfirmedStretchStartedAt, it) } == true &&
                at - unconfirmedSince < KEYWORD_WAIT_MS
            // The same minimum phrase length as below decides ownership. If speech
            // just resumed, confirm the previous words without acting on them.
            if (speaking && (!matchesLast || at - stretchStartedAt >= MIN_PHRASE_MS)) {
                if (spotted == null || spotted?.tail != null) spotted = hit
                return Step()
            }
            if (!matchesLast) return Step()
        }
        // A phrase that has waited out its time is expired first, as a tick at this very moment would:
        // the hit and the tick can arrive in either order, and the turn must come out the same.
        if (unconfirmed != null && at - unconfirmedSince >= KEYWORD_WAIT_MS) decide(at).takeIf { it.turn != null || it.repeatRequest }?.let { return it }
        // First, which stretch the hit belongs to, by when it came; only then what it matches.
        when {
            // Said in the stretch Burooj is saying: it counts once that stretch's transcript is in,
            // whether that comes before or after this hit.
            speaking && at - stretchStartedAt >= MIN_PHRASE_MS -> spotted = Hit(keyword)
            // A late hit cannot clip a quoted instruction or erase the boundary before a possible aside.
            keyword == Keyword.SendNow && heard.lastOrNull()?.uncertainSend == true -> return Step()
            // The phrase the last stretch's transcript ended with: confirmed.
            // (Up to the same limit as [decide]'s, so a hit at the very end of the wait is not confirmed
            // or missed according to whether it or the tick is handled first.)
            unconfirmed == keyword && at - unconfirmedSince < KEYWORD_WAIT_MS -> {
                stripAt(unconfirmedIndex, keyword)
                unconfirmed = null
                act(keyword)
            }
            // Said in an earlier stretch of a turn that has since ended.
            heard.isEmpty() -> return Step()
            // Said in this turn: missed by its transcript, or heard after the wait for it was over, in
            // which case the phrase the transcript did have comes off the text like a confirmed one's (T-259).
            else -> {
                // Only a hit soon after the transcript is that phrase's: a later one can't be told from another's.
                if (lapsed == keyword && at - lapsedSince < LATE_HIT_MS) stripAt(lapsedIndex, keyword)
                lapsed = null
                act(keyword)
            }
        }
        return decide(at)
    }

    /** Take the confirmed phrase off the end of [heard]'s entry [i]; an entry left empty goes. */
    private fun stripAt(i: Int, phrase: Keyword) {
        if (i !in heard.indices) return
        val words = heard[i]
        val stripped = strip(words.text, phrase)
        if (stripped.isEmpty()) heard.removeAt(i) else heard[i] = words.copy(text = stripped)
    }

    /** The talk control, in a hands-free call: send the turn now. Nothing was said aloud. */
    fun sendNowPressed(at: Long, pressedAt: Long = at): Step {
        // Android can deliver a press on either side of an interruption
        // decision. Never let it finish a turn that began after the tap.
        if (heard.firstOrNull()?.let { it.start > pressedAt } == true) return Step()
        val newer = stretchSince?.takeIf { it > pressedAt && deciding == null }
        if (newer != null && heard.isEmpty()) return Step()
        breakCorrection(pressedAt)
        // Burooj's own "send now": no phrase is left waiting for the spotter.
        unconfirmed = null
        sendPressedAt = pressedAt
        holding = false
        if (newer != null) {
            // The verdict already restored this pending stretch. Replay the
            // same boundary as a press received while the verdict was pending.
            val command = spotted
            val earlier = finishBefore(newer)
            if (earlier != null) {
                speechStarted(newer, replyPlaying = false)
                spotted = command
                return earlier
            }
        }
        return decide(at)
    }

    fun tick(at: Long): Step = decide(at)

    /** Burooj is saying something, or has said part of a turn that is still waiting to be sent (T-220: the idle end waits for it). */
    val inProgress: Boolean get() = speaking || wordsPending || deciding != null

    /** When the stretch he is saying now began, or null between stretches. */
    val stretchSince: Long? get() = stretchStartedAt.takeIf { speaking }

    /** Words of the turn heard and not yet sent (T-293: with the own-voice gate, these passed its voice check). */
    val wordsPending: Boolean get() = heard.isNotEmpty() || unconfirmed != null

    /** The words of the turn so far, not yet sent (T-214: a mark keeps them). */
    fun pending(): String = heard.joinToString(" ") { it.text }

    /** Rewrite the last stretch of the turn not yet sent (T-214: the start of a marker split by a
     *  pause comes off it). A stretch left empty is dropped. */
    fun editLast(edit: (String) -> String) {
        val i = heard.lastIndex
        if (i < 0) return
        val words = heard[i]
        val edited = edit(words.text)
        if (edited == words.text) return
        if (edited.isNotBlank()) {
            heard[i] = words.copy(text = edited)
            return
        }
        heard.removeAt(i)
        if (unconfirmedIndex == i) {
            unconfirmed = null
            unconfirmedIndex = -1
        }
        if (lapsedIndex == i) lapsed = null
        if (heard.isEmpty()) heardEndedAt = null
    }

    /** The call stopped listening: what was heard so far is the turn. */
    fun flush(): Step = if (heard.isEmpty()) Step().also { reset() } else finish()

    fun reset() {
        overlaps.clear()
        deciding = null
        later.clear()
        clearTurn()
    }

    private fun clearTurn() {
        split = null
        unfinishedPauses.clear()
        heard.clear()
        heardEndedAt = null
        speaking = false
        stretchStartedAt = 0L
        pausedAt = null
        completePauses.clear()
        sendNow = false
        sendPressedAt = null
        holding = false
        holdingBefore = false
        spotted = null
        unconfirmed = null
        unconfirmedIndex = -1
        lapsed = null
        lapsedIndex = -1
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
        if (speaking || deciding != null) return Step()
        if (unconfirmed != null) {
            val until = unconfirmedSince + KEYWORD_WAIT_MS
            if (now < until) return ask(until)
            // Never confirmed: the words were Burooj's, not a command (unless a hit still comes).
            lapsed = unconfirmed
            lapsedIndex = unconfirmedIndex
            lapsedSince = unconfirmedSince
            unconfirmed = null
        }
        if (sendNow || sendPressedAt != null) return finish()
        val pause = pausedAt ?: return Step()
        if (heard.isEmpty()) return Step()
        val limit = pauseLimit(pause)
        if (now - pause >= limit) return finish()
        return ask(pause + limit)
    }

    private fun pauseLimit(pause: Long): Long = when {
        holding -> settings.holdOnMaxMs
        settings.endOfTurn == EndOfTurnMethod.Pause -> settings.pauseMs
        // Use the same short window while replaying a delayed interruption and when
        // its verdict beats the next stretch. "Don't" alone can invert what follows.
        pause in completePauses && separateCompletedTurn() && unfinishedNegation(pending()) ->
            minOf(settings.pauseMs, settings.turnModelMaxPauseMs)
        pause in completePauses -> 0L
        else -> settings.turnModelMaxPauseMs
    }

    private fun ask(wake: Long): Step {
        if (tickAskedFor == wake) return Step()
        tickAskedFor = wake
        return Step(tickAt = wake)
    }

    private fun finish(): Step {
        // A completed pause already split the turns. If later words actually joined this one,
        // neither stretch can lend the other its address. Retain no claimable text.
        // If recognition also beat the button event, a merged draft may
        // already contain later speech. A stale press cannot authorize it.
        val crossedTap = sendPressedAt?.let { press -> heard.any { it.start > press } } == true
        if (crossedTap || heard.dropLast(1).any { it.uncertainSend }) {
            val end = heardEndedAt
            clearTurn()
            return Step(speechEndedAt = end, repeatRequest = true)
        }
        val text = pending()
        val marker = heard.firstOrNull()?.prefix?.correctionMarker
        val joinedNegation = heard.size > 1 && heard.first().end in completePauses &&
            separateCompletedTurn() && unfinishedNegation(heard.first().text)
        val addressingText = if (heard.any { it.prefix?.botName != null }) {
            heard.joinToString(" ") { it.address() }
        } else null
        val pressed = if (sendPressedAt != null && heard.size > 1 && heard.any { it.prefix != null })
            heard.toList() else emptyList()
        val quiet = !ownSpeech
        val endedAt = heardEndedAt
        // A stretch begun over a reply and still under way stays ignored: its ignore is its own, not the turn's
        // (T-355: a stop's words sent as a turn mustn't make the next reply's backchannel a turn).
        clearTurn()
        return Step(turn = text.ifEmpty { null }, speechEndedAt = endedAt, quiet = quiet,
            addressingText = addressingText, correctionMarker = marker, joinedNegation = joinedNegation, pressedParts = pressed)
    }

    companion object {
        /** How long a transcript that ends in a command phrase waits for the spotter to confirm it.
         *  On the S23+ the spotter reported phrases about 650 ms after they were said. */
        const val KEYWORD_WAIT_MS = 1_000L

        /** A "send now" heard after its wait came off the text only if it comes this soon after the transcript. */
        const val LATE_HIT_MS = 2_000L

        /** The least time from the start of a stretch of speech to a spotter hit for a phrase said
         *  in it: the phrase takes time to say, and the spotter lags. An earlier hit was said before. */
        const val MIN_PHRASE_MS = 600L

        private val SEND_NOW_ALONE = Regex("""^[\s,.;:!?-]*send now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val HOLD_ON_ALONE = Regex("""^[\s,.;:!?-]*hold on[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val TRAILING_HOLD_ON = Regex("""[\s,.;:!?-]*\bhold on[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)
        private val TRAILING_SEND_NOW = Regex("""[\s,.;:!?-]*\bsend now[\s,.;:!?]*$""", RegexOption.IGNORE_CASE)

        fun phraseAlone(text: String): Keyword? = when {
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
