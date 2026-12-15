package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.hasT310Fields
import dev.burooj.cockpitradio.backend.inT214Shape
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.Cue
import dev.burooj.cockpitradio.call.FeltOffMark
import dev.burooj.cockpitradio.call.MarkMoment
import dev.burooj.cockpitradio.call.Measure
import dev.burooj.cockpitradio.call.MissingCause
import dev.burooj.cockpitradio.call.PlaybackEnd
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TimingOutcome
import dev.burooj.cockpitradio.call.TurnTiming
import dev.burooj.cockpitradio.call.WaitFrom
import dev.burooj.cockpitradio.feel.feelSettingsForFeedback
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

/**
 * A call's Feel feedback, as records for the backend's intake (T-214): the spoken marker, sent the
 * moment it is said, and the call's turn timings, sent when it ends. [startedAtWallMs] is the wall
 * clock when call time was 0, so call times become ISO times. Pure: no Android, no network.
 */
class CallFeedback(
    private val callId: String,
    private val voiceEngine: VoiceEngine,
    private val startedAtWallMs: Long,
    private val newRecordId: () -> String = ::newFeedbackId,
) {
    private val turns = mutableListOf<Pair<TurnTiming, PlaybackPlace>>()

    /** The marker as a record, made where the call's audio was at the moment ([place], T-310). Lines are
     *  cut to what the intake takes, never sent whole if longer. To fit [MAX_LINES] and the intake's
     *  [MAX_RECORD_BYTES], the first line stays (the reply that was playing, however long ago it began)
     *  with the newest; the ones between go (T-261). */
    fun marker(mark: FeltOffMark, place: PlaybackPlace = PlaybackPlace.Unknown): FeedbackRecord.Marker =
        fitted(markerOf(mark, place)) { record, keep -> record.copy(transcript = firstAndNewest(record.transcript, keep)) }

    private fun markerOf(mark: FeltOffMark, place: PlaybackPlace): FeedbackRecord.Marker = FeedbackRecord.Marker(
        recordId = newRecordId(),
        callId = callId,
        botId = mark.botId,
        at = iso(mark.at),
        settings = feelSettingsForFeedback(mark.settings, voiceEngine),
        atMs = mark.at,
        transcript = firstAndNewest(mark.transcript, MAX_LINES).map { line ->
            val speaker = line.speaker
            FeedbackRecord.Marker.Line(
                atMs = line.at,
                speaker = when (speaker) {
                    Speaker.Burooj -> "burooj"
                    is Speaker.Bot -> "bot"
                    Speaker.Hermes -> "hermes"
                },
                botId = (speaker as? Speaker.Bot)?.botId,
                text = words(line.text),
            )
        },
        about = FeedbackRecord.Marker.About(
            turnId = mark.turnId,
            during = when (mark.during) {
                MarkMoment.Waiting -> "waiting"
                MarkMoment.Playing -> "playing"
                MarkMoment.Listening, null -> "listening"
            },
            mode = if (mark.mode == CallMode.Live) "live" else "direct",
            route = place.route,
            locked = place.locked,
        ),
    )

    /** A turn's timings, taken where the call's audio was then ([place], T-310). */
    fun timing(timing: TurnTiming, place: PlaybackPlace = PlaybackPlace.Unknown) {
        turns += timing to place
    }

    /** The call's timings, once it has ended at [endedAtMs] with [botId]; null if no turn was sent.
     *  The oldest turns go until the record fits the intake's [MAX_RECORD_BYTES]. */
    fun timings(botId: String, settings: CallSettings, endedAtMs: Long): FeedbackRecord.Timings? {
        if (turns.isEmpty()) return null
        return fitted(timingsOf(botId, settings, endedAtMs)) { record, keep -> record.copy(turns = record.turns.takeLast(keep)) }
    }

    private fun timingsOf(botId: String, settings: CallSettings, endedAtMs: Long): FeedbackRecord.Timings {
        return FeedbackRecord.Timings(
            recordId = newRecordId(),
            callId = callId,
            botId = botId,
            at = iso(endedAtMs),
            settings = feelSettingsForFeedback(settings, voiceEngine),
            turns = turns.takeLast(MAX_TURNS).map { (t, place) ->
                FeedbackRecord.Timings.Turn(
                    turnId = t.clientTurnId,
                    botId = t.botId,
                    speechEndedAtMs = t.speechEndedAt,
                    turnEndedAtMs = t.turnEndedAt,
                    sentAtMs = t.sentAt,
                    firstAudioAtMs = t.firstAudioAt,
                    endOfTurnMs = t.endOfTurnMs,
                    firstAudioMs = t.firstAudioMs,
                    outcome = when (t.outcome) {
                        TimingOutcome.Spoken -> "spoken"
                        TimingOutcome.Unspoken -> "unspoken"
                        TimingOutcome.NoAnswer -> "no_answer"
                        TimingOutcome.CallEnded -> "call_ended"
                    },
                    waits = waitsOf(t, place),
                )
            },
        )
    }

    private fun waitsOf(t: TurnTiming, place: PlaybackPlace) = FeedbackRecord.Timings.Waits(
        botStartedAtMs = t.botStartedAt,
        botDoneAtMs = t.botDoneAt,
        speakAtMs = t.speakAt,
        waitFrom = when (t.waitFrom) {
            WaitFrom.SpeechEnd -> "speech_end"
            WaitFrom.TurnEnd -> "turn_end"
            null -> null
        },
        // The intake takes at most [MAX_CUES]: the first ones, which hold the first cue and progress the wait is read beside.
        cues = t.cues.take(MAX_CUES).map { FeedbackRecord.Timings.Cue(cueName(it.cue), it.askedAt, it.soundedAt) },
        playbackEndedAtMs = t.playbackEndedAt,
        playbackEnd = when (t.playbackEnd) {
            PlaybackEnd.Finished -> "finished"
            PlaybackEnd.Stopped -> "stopped"
            PlaybackEnd.CallEnded -> "call_ended"
            null -> null
        },
        stalls = t.stalls?.count,
        stallMs = t.stalls?.ms,
        route = place.route,
        locked = place.locked,
        missing = t.missing.entries.associate { (measure, cause) -> measureName(measure) to causeName(cause) },
    )

    /**
     * What the after-call tap is about: this call, with [botId] at its end (call time [endedAtMs])
     * and [settings]. Null when there is nothing to ask about: the bot's stream never opened and no
     * turn was sent (a call that failed to connect).
     */
    fun ended(botId: String, botName: String, settings: CallSettings, endedAtMs: Long, streamOpened: Boolean): EndedCall? {
        if (!streamOpened && turns.isEmpty()) return null
        return EndedCall(callId, botId, botName, feelSettingsForFeedback(settings, voiceEngine), startedAtWallMs + endedAtMs)
    }

    /** The newest part of [record] that fits the intake: [keep] (record, n) keeps its last n items. */
    private fun <R : FeedbackRecord> fitted(record: R, keep: (R, Int) -> R): R {
        if (fits(record)) return record
        val total = when (record) {
            is FeedbackRecord.Marker -> record.transcript.size
            is FeedbackRecord.Timings -> record.turns.size
            else -> 0
        }
        // The most items that fit, found by halving: a record is encoded at most ~10 times.
        var low = 0
        var high = total
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (fits(keep(record, mid))) low = mid else high = mid - 1
        }
        return keep(record, low)
    }

    private fun iso(callMs: Long): String = Instant.ofEpochMilli(startedAtWallMs + callMs).toString()

    companion object {
        /** The intake's limits (docs/contract/v0.md): lines a marker may hold, characters a line may hold. */
        const val MAX_LINES = 60
        const val MAX_LINE_CHARS = 2_000
        const val MAX_TURNS = 500

        /** The cues one turn may carry, as the intake takes them (plugin `MAX_CUES`). */
        const val MAX_CUES = 32

        /** The intake's body cap, 64 KiB, less room to spare: a record over it would be refused
         *  with 413 and not tried again. */
        const val MAX_RECORD_BYTES = 64 * 1024 - 1_024

        /** At most [keep] of [lines]: the first, and the newest. */
        internal fun <T> firstAndNewest(lines: List<T>, keep: Int): List<T> = when {
            lines.size <= keep -> lines
            keep <= 0 -> emptyList()
            else -> listOf(lines.first()) + lines.takeLast(keep - 1)
        }

        internal fun fits(record: FeedbackRecord): Boolean =
            FeedbackCodec.encode(record).toByteArray(Charsets.UTF_8).size <= MAX_RECORD_BYTES

        /** The intake refuses a run of 200 characters with no space as not words (it could be audio).
         *  A reply can hold one (a long link): shorten it rather than lose the whole record. */
        private val LONG_RUN = Regex("""\S{120,}""")

        internal fun words(text: String): String =
            text.replace(LONG_RUN) { it.value.take(60) + "…" }.take(MAX_LINE_CHARS)

        /** The contract's names (docs/contract/v0.md, T-310). */
        internal fun cueName(cue: Cue): String = when (cue) {
            Cue.HeardYou -> "heard_you"
            Cue.Working -> "working"
            Cue.Done -> "done"
            Cue.Switching -> "switching"
            Cue.NeedsYesOrNo -> "needs_yes_or_no"
            Cue.SwitchedToDirect -> "switched_to_direct"
            Cue.NoSignal -> "no_signal"
            Cue.WhoFor -> "who_for"
        }

        internal fun measureName(measure: Measure): String = when (measure) {
            Measure.SpeechEnd -> "speech_end"
            Measure.BotStart -> "bot_start"
            Measure.BotDone -> "bot_done"
            Measure.Speak -> "speak"
            Measure.Answer -> "answer"
            Measure.PlaybackEnd -> "playback_end"
            Measure.Stalls -> "stalls"
        }

        internal fun causeName(cause: MissingCause): String = when (cause) {
            MissingCause.NotReported -> "not_reported"
            MissingCause.NoAnswer -> "no_answer"
            MissingCause.Unspoken -> "unspoken"
            MissingCause.CallEnded -> "call_ended"
        }
    }
}

/**
 * Where a call's audio was when a turn was timed or a moment marked (T-310): [route], the output it
 * went to (`bluetooth`, `wired`, `speaker`, `earpiece`, `hearing_aid` or `other`), and whether the phone
 * was [locked]. Null when the phone couldn't say. It lets a locked call over Bluetooth be compared
 * with one on the speaker.
 */
data class PlaybackPlace(val route: String?, val locked: Boolean?) {
    companion object {
        val Unknown = PlaybackPlace(null, null)
    }
}

/**
 * A call that has ended at [endedAtWallMs], for the tap after it (T-214). [settings] are its Feel
 * settings by their contract names. The tap is asked for [ASK_FOR_MS] after the call; later it is
 * about a call Burooj no longer remembers clearly, and not asked.
 */
data class EndedCall(
    val callId: String,
    val botId: String,
    val botName: String,
    val settings: Map<String, Any?>,
    val endedAtWallMs: Long,
) {
    fun asksAt(nowWallMs: Long): Boolean = nowWallMs - endedAtWallMs < ASK_FOR_MS

    companion object {
        /** Provisional (PR #29 round 2). */
        const val ASK_FOR_MS = 15 * 60_000L
    }
}

/** The after-call tap as a record: [feltGood] or "felt off", about [call], tapped at [atWallMs]. */
fun tapRecord(call: EndedCall, feltGood: Boolean, atWallMs: Long, recordId: String = newFeedbackId()) =
    FeedbackRecord.Tap(recordId, call.callId, call.botId, Instant.ofEpochMilli(atWallMs).toString(), call.settings, feltGood)

fun newFeedbackId(): String = "fb_" + UUID.randomUUID().toString().replace("-", "").take(24)

/**
 * Sends feedback records in [scope], trying again after each of [retryAfterMs] while the backend
 * can't be reached. [log] hears the record's kind and how it went, never what it holds.
 */
class FeedbackSender(
    private val backend: Backend,
    private val scope: CoroutineScope,
    private val retryAfterMs: List<Long> = listOf(2_000, 10_000, 30_000),
    private val log: (String) -> Unit = {},
) {
    // shortcut: records live only in memory while they are retried (about 40 s), so a record made
    // while bjslab can't be reached for longer is lost. Upgrade to a WorkManager queue, like the
    // outbox, if feedback goes missing in practice.
    /** The plugin's 400 for fields its contract doesn't name (`feedback.py`, before and after T-310). */
    private fun namesUnknownFields(e: BackendException.Http) = e.message?.contains("fields the contract doesn't name") == true

    fun send(record: FeedbackRecord): Job = scope.launch {
        val kind = FeedbackCodec.kind(record)
        var sending = record
        for (attempt in 0..retryAfterMs.size) {
            try {
                backend.sendFeedback(sending)
                log("feedback: the $kind record reached the backend")
                return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An intake from before T-310 refuses the fields it doesn't name (400, saying so). Send the
                // record once more as T-214 shaped it, so a plugin deployed after the app loses only what
                // T-310 adds. Any other refusal (a value the intake won't take) is not hidden that way.
                if (e is BackendException.Http && e.status == 400 && sending.hasT310Fields && namesUnknownFields(e)) {
                    log("feedback: the backend refused the $kind record's T-310 fields; sending it without them")
                    sending = sending.inT214Shape()
                    try {
                        backend.sendFeedback(sending)
                        log("feedback: the $kind record reached the backend, without its T-310 fields")
                    } catch (e2: CancellationException) {
                        throw e2
                    } catch (e2: Exception) {
                        log("feedback: the $kind record was not kept (${e2::class.simpleName})")
                    }
                    return@launch
                }
                // Feedback must never take a call or the app down: anything else is given up at once.
                if ((e as? BackendException)?.retryable != true || attempt == retryAfterMs.size) {
                    log("feedback: the $kind record was not kept (${e::class.simpleName})")
                    return@launch
                }
            }
            delay(retryAfterMs[attempt])
        }
    }
}
