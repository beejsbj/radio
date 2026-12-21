package dev.burooj.cockpitradio.call

import java.util.PriorityQueue
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Seam 1 of the spec's Testing Decisions: a scripted call, played through the real [CallEngine].
 *
 * A test scripts the world around the engine (what Burooj says and when, how each bot answers,
 * what the judge says, how long speech takes to play) and the moments Burooj acts. [run] plays
 * the timeline in time order: each event goes into the engine, and each action the engine emits
 * is acted on by the scripted world, which may schedule further events. No audio hardware, no
 * network, no clock.
 *
 * Tests check what Burooj or a bot could observe: [backend]'s received turns, [speaker]'s spoken
 * lines, the [transcript]. Later voice tickets extend the scripted world (keywords, the own-voice
 * check, live voice) rather than replace it.
 */
class CallTimeline(val engine: CallEngine) {
    /** Every action the engine emitted, with the time it emitted it. */
    val actions = mutableListOf<Timed<CallAction>>()

    /** Every event the engine was given. */
    val events = mutableListOf<CallEvent>()

    /** How long a cue sounds, from the cue player's first frame. */
    var cueMs = 900L

    /** Time a saved change spends on the worker queue before the POST. */
    var correctionDelayMs = 0L

    /** Cues asked for before this time are not played (the player skipped them: held, or not rendered). */
    var skipCuesBeforeMs = 0L

    /** Time in the player queue, before the first sample can sound. */
    var cuePlaybackDelayMs = 0L

    /** Time in the event queue, after the audio thread stamps its report. */
    var cueReportDelayMs = 0L

    /** What the recogniser hears of every cue that plays, if anything. */
    var leak: String? = null

    val burooj = ScriptedBurooj()
    val backend = ScriptedBackend()
    val speaker = ScriptedSpeaker()
    /** The live voice of a live-mode call (T-225). */
    val liveVoice = ScriptedLiveVoice()
    /** The call's judge. A [ScriptedJudge] by default; T-215's tests give it the real
     *  [FallbackJudge] over a scripted chain. Its answer arrives [judgeLatencyMs] after the question
     *  (by default the [ScriptedJudge]'s own latency, if there is one, else 400 ms). */
    var judge: Judge = ScriptedJudge()
    var judgeLatencyMs: Long? = null

    /** A latency for one question in particular (PR #34 round 2: verdicts that come back out of order); null
     *  leaves it to [judgeLatencyMs]. */
    var judgeLatencyFor: (JudgeQuestion) -> Long? = { null }

    /** The call's transcript as the screen shows it: lines appended, less any taken back (T-298). */
    val transcript: List<TranscriptLine>
        get() {
            val takenBack = actions.mapNotNull { (it.value as? CallAction.TakeBackTurn)?.line }
            return actions.mapNotNull { (it.value as? CallAction.AppendTranscript)?.line }.filter { it !in takenBack }
        }

    private var order = 0L
    private val queue = PriorityQueue<Pending>(compareBy<Pending>({ it.at }, { it.order }))

    private data class Pending(val at: Long, val order: Long, val make: (Long) -> CallEvent?)

    /** Schedule an event at [ms]; [make] receives the time. */
    fun at(ms: Long, make: (Long) -> CallEvent) {
        queue += Pending(ms, order++, make)
    }

    /** Schedule an event at [ms] that may turn out not to happen: [make] returns null then. */
    private fun maybeAt(ms: Long, make: (Long) -> CallEvent?) {
        queue += Pending(ms, order++, make)
    }

    /** The backend's run events, each as it comes: one the backend no longer sends by then (a stopped job's, T-313)
     *  never comes. */
    private fun runs(events: List<Pair<Long, RunEvent>>) {
        events.forEach { (time, run) -> maybeAt(time) { t -> backend.deliver(t, run)?.let { CallEvent.Run(t, it) } } }
    }

    init {
        backend.schedule = { events -> runs(events) }
        backend.report = { time, make -> at(time, make) }
    }

    /** A [CallEvent.Tick] every [everyMs] up to [untilMs], as the app's runtime sends them. */
    fun ticks(everyMs: Long = 1_000, untilMs: Long = 120_000) {
        var t = everyMs
        while (t <= untilMs) {
            at(t) { CallEvent.Tick(it) }
            t += everyMs
        }
    }

    /** Play the timeline until nothing is left or [untilMs] passes. */
    fun run(untilMs: Long = 120_000): CallTimeline {
        while (queue.isNotEmpty() && queue.peek().at <= untilMs) {
            val next = queue.poll()
            val event = next.make(next.at) ?: continue
            events += event
            for (action in engine.handle(event)) {
                actions += Timed(next.at, action)
                react(next.at, action)
            }
        }
        return this
    }

    private fun react(now: Long, action: CallAction) {
        when (action) {
            CallAction.OpenGate -> burooj.gateOpened(now).forEach { (time, make) -> at(time, make) }
            CallAction.CloseGate -> burooj.gateClosed(now).forEach { (time, make) -> at(time, make) }
            is CallAction.SendVoiceTurn -> {
                val permit = action.correction
                fun send(at: Long) = runs(backend.receive(at, action.bot.id, action.text, action.clientTurnId, TurnKind.Voice))
                if (permit == null) send(now) else maybeAt(now + correctionDelayMs) { at ->
                    if (permit.admit()) {
                        send(at)
                        null
                    } else CallEvent.Run(at, RunEvent.TurnCompleted(action.bot.id, null, action.clientTurnId, "failure"))
                }
            }
            is CallAction.StopBotTurn -> backend.stop(now, action.turnId)
            is CallAction.StartHandOff -> runs(backend.receive(now, action.bot.id, action.text, action.clientTurnId, TurnKind.HandOff))
            is CallAction.PassContextToLiveVoice -> liveVoice.context(now, action.text, action.spoken, action.pendingResult).forEach { (time, make) -> maybeAt(time, make) }
            is CallAction.Speak -> speaker.speak(now, action).forEach { (time, make) -> maybeAt(time, make) }
            is CallAction.SendToLiveVoice -> liveVoice.receive(now, action.text, action.note, action.route).forEach { (time, make) -> at(time, make) }
            is CallAction.StopPlayback -> {
                speaker.stop(now)?.let { make -> at(now, make) }
                liveVoice.stop(now)?.let { event -> at(now) { event } }
            }
            CallAction.DuckPlayback -> speaker.duck(now)
            CallAction.ResumePlayback -> speaker.resume(now)
            is CallAction.AskJudge -> {
                val answer = answerNow(judge, action.question)
                at(now + (judgeLatencyFor(action.question) ?: latencyOf(judge))) { CallEvent.JudgeAnswered(it, action.questionId, answer) }
            }
            is CallAction.ScheduleTick -> at(action.at) { CallEvent.Tick(it) }
            // T-218: the answer goes to the card's route; the stream then says the card closed (or it was refused).
            is CallAction.AnswerApproval, is CallAction.AnswerQuestion -> runs(backend.answerCard(now, action))
            // The cue player starts about 40 ms after the event and reports when it starts and stops.
            is CallAction.PlayCue -> if (now >= skipCuesBeforeMs) {
                val phrase = action.cue.phrase(action.bot?.name)
                val start = now + CUE_START_MS + cuePlaybackDelayMs
                val tone = action.cue == Cue.DeliveryUncertain
                at(start + cueReportDelayMs) { CallEvent.CueSounding(start, true, phrase, tone) }
                at(start + cueMs + cueReportDelayMs) { CallEvent.CueSounding(start + cueMs, false, phrase, tone) }
                // The echo canceller lets a bit of the cue through: the recogniser hears [leak] a moment into it.
                leak?.let { text ->
                    burooj.stretch(if (tone) "" else text, start + 120, start + 700).forEach { (time, make) -> at(time, make) }
                }
            }
            else -> Unit
        }
    }

    private fun latencyOf(judge: Judge): Long = judgeLatencyMs
        ?: (judge as? ScriptedJudge)?.latencyMs
        ?: ((judge as? FallbackJudge)?.chain as? ScriptedJudge)?.latencyMs
        ?: 400L

    /** The harness plays the timeline without coroutines: every judge it is given answers without
     *  suspending, so its answer is there as soon as it is asked. */
    private fun answerNow(judge: Judge, question: JudgeQuestion): JudgeAnswer {
        var result: Result<JudgeAnswer>? = null
        val block: suspend () -> JudgeAnswer = { judge.answer(question) }
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        return checkNotNull(result) { "the judge suspended; a timeline judge must answer at once" }.getOrThrow()
    }
}

private const val CUE_START_MS = 40L

/** How soon a fake tool runs after its turn arrives: well before any judge's answer. */
const val TOOL_MS = 100L

/** How long an answer to a card takes to come back closed on the stream. */
const val CARD_ANSWER_MS = 150L

/** How long the stop route takes to answer (T-313). */
const val STOP_ANSWER_MS = 100L

/** The tool event a job's effect is, inside the scripted backend. */
private const val EFFECT = "effect"

data class Timed<T>(val at: Long, val value: T)

/** What the turn model (Smart Turn) makes of the pause after a stretch of speech. */
enum class TurnModelSays { Complete, Incomplete }

/**
 * What the microphone would hear, and what the audio front makes of it. Speech is recognised only
 * while the gate is open.
 *
 * - Push-to-talk (T-211): on [CallAction.CloseGate] the audio front transcribes what was said while
 *   the gate was open and then signals the end of the turn, both [sttMs] later.
 * - Hands-free (T-213, when [handsFree]): each stretch of speech said while the gate is open is
 *   reported as it happens. Its start reaches the engine as [CallEvent.SpeechStarted] at once; its
 *   end is confirmed [pauseConfirmMs] after Burooj stops (the detector's own silence), and then
 *   the transcript follows [sttMs] later and the turn model's verdict [turnModelMs] later.
 *
 * The own-voice check (T-216): with [checksVoice] on, the front marks each stretch as Burooj's
 * ([says]) or someone else's ([someoneElseSays]), as a call with an enrolled voice does. Off, as for
 * an unenrolled call, every stretch arrives [OwnVoice.Unchecked], whoever said it.
 *
 * [leakMs] models a front that also hears speech from before the gate opened (a recogniser that
 * kept running, or a long pre-speech ring): it reports what was said up to that long before the
 * press, with the times it was really spoken. The engine's window rule must keep it out.
 * [losesEndOfTurn] models a front that fails before signalling the end of the turn.
 */
class ScriptedBurooj(
    var sttMs: Long = 250,
    var leakMs: Long = 0,
    var losesEndOfTurn: Boolean = false,
    var pauseConfirmMs: Long = 300,
    var turnModelMs: Long = 100,
) {
    private data class Utterance(
        val text: String,
        val fromMs: Long,
        val toMs: Long,
        val turnModel: TurnModelSays,
        val buroojs: Boolean = true,
    )

    private val utterances = mutableListOf<Utterance>()
    private var openedAt: Long? = null

    /** Hands-free: the gate stays open and stretches of speech are reported as they happen. */
    var handsFree = false

    /** The own-voice check runs (T-216): Burooj has enrolled his voice. */
    var checksVoice = false

    /** Burooj says [text] from [fromMs] to [toMs]; hands-free, the turn model then judges the
     *  pause after it as [turnModel]. */
    fun says(text: String, fromMs: Long, toMs: Long, turnModel: TurnModelSays = TurnModelSays.Complete) {
        utterances += Utterance(text, fromMs, toMs, turnModel)
    }

    /** Someone else near the phone (a person in the room, the TV) says [text] from [fromMs] to
     *  [toMs] (T-216). The microphone hears it like Burooj's own speech. */
    fun someoneElseSays(text: String, fromMs: Long, toMs: Long, turnModel: TurnModelSays = TurnModelSays.Complete) {
        utterances += Utterance(text, fromMs, toMs, turnModel, buroojs = false)
    }

    private fun voiceOf(u: Utterance): OwnVoice = when {
        !checksVoice -> OwnVoice.Unchecked
        u.buroojs -> OwnVoice.Burooj
        else -> OwnVoice.SomeoneElse
    }

    /** Hands-free: the utterances already reported, so a gate that opens again doesn't repeat them. */
    private val reported = mutableSetOf<Utterance>()

    internal fun gateOpened(now: Long): List<Pair<Long, (Long) -> CallEvent>> {
        openedAt = now
        if (!handsFree) return emptyList()
        return utterances.filter { it.fromMs >= now && reported.add(it) }.flatMap { stretch(it.text, it.fromMs, it.toMs, it.turnModel, voiceOf(it)) }
    }

    /** The events one hands-free stretch of speech makes: its start, its transcript, the turn model's verdict. */
    internal fun stretch(
        text: String,
        fromMs: Long,
        toMs: Long,
        turnModel: TurnModelSays = TurnModelSays.Complete,
        voice: OwnVoice = OwnVoice.Unchecked,
    ): List<Pair<Long, (Long) -> CallEvent>> {
        val confirmed = toMs + pauseConfirmMs
        return listOf(
            fromMs to { t: Long -> CallEvent.SpeechStarted(t) },
            confirmed + sttMs to { t: Long -> CallEvent.SpeechSegment(t, fromMs, toMs, text, voice) },
            confirmed + turnModelMs to { t: Long ->
                CallEvent.TurnModelVerdict(t, pausedAt = toMs, complete = turnModel == TurnModelSays.Complete)
            },
        )
    }

    internal fun gateClosed(now: Long): List<Pair<Long, (Long) -> CallEvent>> {
        val opened = openedAt ?: return emptyList()
        openedAt = null
        if (handsFree) return emptyList()
        val heard = utterances.filter { it.toMs > opened - leakMs && it.fromMs < now }
        val ready = now + sttMs
        val segments = heard.map { u ->
            val from = if (leakMs > 0) u.fromMs else maxOf(u.fromMs, opened)
            ready to { t: Long -> CallEvent.SpeechSegment(t, from, minOf(u.toMs, now), u.text, voiceOf(u)) }
        }
        return if (losesEndOfTurn) segments else segments + (ready to { t: Long -> CallEvent.EndOfTurn(t) })
    }
}

enum class TurnKind { Voice, HandOff }

/** A turn a bot received, as the backend saw it. */
data class ReceivedTurn(val at: Long, val botId: String, val text: String, val kind: TurnKind)

/** How each bot answers, and what each bot received. */
class ScriptedBackend {
    private sealed interface Answer {
        /** The turn ends with [text]; with [messageFirst] its message arrives before TurnStarted. [tools]: the
         *  turn runs that many tools on the way (T-226). */
        data class Reply(val text: String, val afterMs: Long, val messageFirst: Boolean, val tools: List<String> = emptyList()) : Answer
        /** The turn ends with [outcome] and no message. */
        data class Fails(val outcome: String, val afterMs: Long) : Answer
        /** The backend never answers. */
        data object Silent : Answer
        /** The send itself fails, as the app's runtime reports it: the turn completes as a failure. */
        data object Refuses : Answer
        /** The turn runs a job (T-313): see [works]. */
        data class Job(
            val name: String, val asks: String?, val effectAfterMs: Long, val reply: String, val replyAfterMs: Long,
            val streamLagMs: Long, val finishesAnyway: Boolean, val startAfterMs: Long,
            val cardAfterMs: Long, val legacyCard: Boolean,
        ) : Answer
    }

    /** A job's run, as the backend sees it (T-313). */
    private class Running(val botId: String, val turnId: String, val job: Answer.Job, val resultSeq: Long?) {
        /** Stopped before it ended: nothing more of it happens, but its end. */
        var stopped = false
        /** When the run itself ended; the stream may say so later ([Answer.Job.streamLagMs]). */
        var endedAt: Long? = null
        var cardId: String? = null
    }

    private val running = mutableMapOf<String, Running>()
    private val botOf = mutableMapOf<String, String>()
    /** Turn ids whose completion the stream has carried. */
    private val completed = mutableSetOf<String>()

    /** Each job's synthetic effect, by name, as many times as it happened: counted here, whatever the call says. */
    val effects = mutableMapOf<String, Int>()

    /** The stop route signals nothing (a 503, or no network): the run carries on, and the call hears Unknown. */
    var stopUnavailable = false

    /** The stop route's answer never reaches the call. */
    var stopAnswerLost = false

    /** How the timeline schedules more of a run's events, and an event for the call itself. */
    internal var schedule: (List<Pair<Long, RunEvent>>) -> Unit = {}
    internal var report: (Long, (Long) -> CallEvent) -> Unit = { _, _ -> }

    /**
     * [botId]'s next turn runs job [name] (T-313). It asks for approval of [asks] first, if given, after [cardAfterMs];
     * its effect happens [effectAfterMs] after the turn was sent (or [CARD_ANSWER_MS] after an approval), unless it was
     * stopped first. [replyAfterMs] after the effect the run ends with [reply], which the stream carries [streamLagMs]
     * later. A denied approval ends it with no effect. With [finishesAnyway], a stop answered "stopping" comes too late:
     * the run ends as it would have.
     */
    fun works(
        botId: String, name: String, reply: String = "Done.", effectAfterMs: Long = 6_000, replyAfterMs: Long = 1_000,
        asks: String? = null, streamLagMs: Long = 0, finishesAnyway: Boolean = false, startAfterMs: Long = 80,
        cardAfterMs: Long = 500, legacyCard: Boolean = false,
    ) {
        queue(botId) += Answer.Job(name, asks, effectAfterMs, reply, replyAfterMs, streamLagMs, finishesAnyway,
            startAfterMs, cardAfterMs, legacyCard)
    }

    private val answers = mutableMapOf<String, ArrayDeque<Answer>>()
    private var turns = 0

    val received = mutableListOf<ReceivedTurn>()

    /**
     * A recording fake tool (T-312): a turn whose words contain a key of [tools] runs that tool [TOOL_MS] after it
     * arrives, as an agent would act on it at once, before any judge could say the line wasn't for it. Each run is
     * recorded in [toolCalls], with its time, the tool and the words that ran it. Harmless: it only records. A run
     * stopped before its tool call never makes it; one already made stays made.
     */
    val tools = mutableMapOf<String, String>()
    val toolCalls: List<Triple<Long, String, String>> get() = toolPlans.map { it.call }
    private class ToolPlan(val turnId: String, val call: Triple<Long, String, String>) { val at get() = call.first }
    private val toolPlans = mutableListOf<ToolPlan>()

    /** Turns the call asked to stop, by client turn id, with when (T-298; by the backend's turn id since T-301). */
    val stopped = mutableListOf<Pair<Long, String>>()

    /** Each backend turn id's client turn id. */
    private val clientOf = mutableMapOf<String, String>()

    internal fun stop(now: Long, turnId: String) {
        stopped += now to (clientOf[turnId] ?: error("the call stopped $turnId, a turn the backend never ran"))
        val run = running[turnId]
        val outcome = when {
            stopUnavailable -> TurnStopOutcome.Unknown
            turnId in completed || run?.endedAt?.let { it <= now } == true -> TurnStopOutcome.AlreadyFinished
            run == null || run.job.finishesAnyway -> TurnStopOutcome.Stopping
            else -> {
                // Hermes Agent's interrupt: a wait on a card ends (the card closes unanswered), and the run ends.
                run.stopped = true
                run.endedAt = now + 150
                schedule(listOfNotNull(
                    run.cardId?.let { now + 120 to RunEvent.CardClosed(run.botId, it, null) },
                    now + 150 to RunEvent.TurnCompleted(run.botId, turnId, null, "interrupted"),
                ))
                TurnStopOutcome.Stopping
            }
        }
        // A refused stop leaves scheduled tools alone. Completed effects are never reversed.
        if (outcome == TurnStopOutcome.Stopping) toolPlans.removeAll { it.turnId == turnId && it.at > now }
        val botId = botOf.getValue(turnId)
        if (!stopAnswerLost) report(now + STOP_ANSWER_MS) { t -> CallEvent.TurnStopped(t, botId, turnId, outcome) }
    }

    /** [run] as the stream carries it at [now], or null if the backend sends nothing then: a stopped job's work and
     *  late words. A job's effect is the backend's own: it is counted here and never reaches the call. */
    internal fun deliver(now: Long, run: RunEvent): RunEvent? {
        val turnId = when (run) {
            is RunEvent.Tool -> run.turnId
            is RunEvent.BotMessage -> run.turnId
            is RunEvent.TurnCompleted -> run.turnId
            is RunEvent.TurnStarted -> run.turnId
            else -> null
        }
        val job = turnId?.let { running[it] } ?: running.values.firstOrNull { run is RunEvent.ApprovalRequested && it.cardId == run.requestId }
        if (job != null) {
            val late = run is RunEvent.ApprovalRequested || run is RunEvent.Tool ||
                run is RunEvent.BotMessage || (run as? RunEvent.TurnCompleted)?.outcome == "success"
            if (job.stopped && late) return null
            if (run is RunEvent.Tool && run.name == EFFECT) {
                effects.merge(job.job.name, 1, Int::plus)
                end(job, now + job.job.replyAfterMs, job.job.reply)
                return null
            }
        }
        if (run is RunEvent.TurnCompleted) run.turnId?.let { completed += it }
        return run
    }

    /** [job]'s run ends at [at] with [reply], carried [Answer.Job.streamLagMs] later. */
    private fun end(job: Running, at: Long, reply: String) {
        job.endedAt = at
        val on = at + job.job.streamLagMs
        schedule(listOf(
            on to RunEvent.BotMessage(job.botId, job.turnId, "m_${job.turnId}", reply, complete = true, seq = job.resultSeq),
            on + 20 to RunEvent.TurnCompleted(job.botId, job.turnId, null, "success", verifiedResultSeq = job.resultSeq),
        ))
    }

    /** Every answer the call sent to an approval or a question (T-218), in order. */
    val cardAnswers = mutableListOf<CallAction>()

    /** Hermes Agent refuses Radio's answers (a profile that narrows who may approve): the card stays open. */
    var refusesAnswers = false

    /** The app's runtime finds the phone locked (or its screen dark) as it answers, so it sends nothing (T-218). */
    var phoneLockedAtAnswer = false

    /** An answer reaches the card's route; [CARD_ANSWER_MS] later the stream says the card closed, unless refused. */
    internal fun answerCard(now: Long, action: CallAction): List<Pair<Long, RunEvent>> {
        cardAnswers += action
        val (botId, requestId, answer) = when (action) {
            is CallAction.AnswerApproval -> Triple(action.botId, action.requestId, if (action.approved) "once" else "deny")
            is CallAction.AnswerQuestion -> Triple(action.botId, action.requestId, action.text)
            else -> return emptyList()
        }
        // A job waiting on this card goes on: its effect once approved, its end if denied (T-313).
        running.values.firstOrNull { it.cardId == requestId && !it.stopped }?.takeIf { !phoneLockedAtAnswer && !refusesAnswers }?.let { job ->
            if (answer == "once") schedule(listOf(now + CARD_ANSWER_MS + 100 to RunEvent.Tool(job.botId, job.turnId, EFFECT, finished = true)))
            else end(job, now + CARD_ANSWER_MS + 300, "Okay, I won't.")
        }
        return listOf(now + CARD_ANSWER_MS to when {
            phoneLockedAtAnswer -> RunEvent.AnswerNotTaken(botId, requestId, locked = true)
            refusesAnswers -> RunEvent.AnswerNotTaken(botId, requestId)
            else -> RunEvent.CardClosed(botId, requestId, answer)
        })
    }

    /** [botId]'s next turn ends with [text], [afterMs] after the turn was sent. */
    fun answers(botId: String, text: String, afterMs: Long = 1_200, messageFirst: Boolean = false, tools: List<String> = emptyList()) {
        queue(botId) += Answer.Reply(text, afterMs, messageFirst, tools)
    }

    /** [botId]'s next turn ends with [outcome] (`failure` or `cancelled`) and says nothing. */
    fun fails(botId: String, outcome: String = "failure", afterMs: Long = 900) {
        queue(botId) += Answer.Fails(outcome, afterMs)
    }

    /** [botId]'s next turn is never answered: no event ever comes back. */
    fun ignores(botId: String) {
        queue(botId) += Answer.Silent
    }

    /** Sending [botId]'s next turn fails (the backend is unreachable). */
    fun refuses(botId: String) {
        queue(botId) += Answer.Refuses
    }

    private fun queue(botId: String) = answers.getOrPut(botId) { ArrayDeque() }

    internal fun receive(now: Long, botId: String, text: String, clientTurnId: String, kind: TurnKind): List<Pair<Long, RunEvent>> {
        val answer = queue(botId).removeFirstOrNull() ?: Answer.Silent
        if (answer == Answer.Refuses) return listOf(now to RunEvent.TurnCompleted(botId, null, clientTurnId, "failure"))
        received += ReceivedTurn(now, botId, text, kind)
        val turnId = "t_${++turns}"
        clientOf[turnId] = clientTurnId
        tools.filterKeys { text.contains(it, ignoreCase = true) }.values
            .forEach { toolPlans += ToolPlan(turnId, Triple(now + TOOL_MS, it, text)) }
        botOf[turnId] = botId
        val messageId = "m_$turns"
        val started = now + ((answer as? Answer.Job)?.startAfterMs ?: 80L) to RunEvent.TurnStarted(botId, turnId, clientTurnId)
        val receipt = if (kind == TurnKind.HandOff) listOf(now to RunEvent.HandOffAccepted(botId, clientTurnId)) else emptyList()
        return receipt + when (answer) {
            is Answer.Reply -> {
                val half = RunEvent.BotMessage(botId, turnId, messageId, answer.text.take(answer.text.length / 2), complete = false)
                // A scripted reply models a destination-backed result. Bare hooks are tested separately.
                val whole = RunEvent.BotMessage(botId, turnId, messageId, answer.text, complete = true, seq = turns.toLong())
                val ordered = if (answer.messageFirst) {
                    // The stream delivered the message ahead of TurnStarted.
                    listOf(now + 40 to half, now + 60 to whole, now + answer.afterMs to started.second)
                } else {
                    listOf(started, now + answer.afterMs / 2 to half, now + answer.afterMs to whole)
                }
                // Each tool starts and finishes inside the turn, before its message.
                val tools = answer.tools.flatMapIndexed { i, name ->
                    val t = now + 100 + i * 200L
                    listOf(t to RunEvent.Tool(botId, turnId, name, finished = false), t + 100 to RunEvent.Tool(botId, turnId, name, finished = true))
                }
                (ordered + tools).sortedBy { it.first } + (now + answer.afterMs + 20 to RunEvent.TurnCompleted(botId, turnId, null, "success", verifiedResultSeq = whole.seq))
            }
            is Answer.Fails -> listOf(started, now + answer.afterMs to RunEvent.TurnCompleted(botId, turnId, null, answer.outcome))
            is Answer.Job -> {
                val job = Running(botId, turnId, answer, turns.toLong().takeIf { kind == TurnKind.HandOff }).also { running[turnId] = it }
                listOf(started) + if (answer.asks != null) {
                    job.cardId = "a_$turnId"
                    listOf(now + answer.cardAfterMs to RunEvent.ApprovalRequested(botId, "a_$turnId", answer.asks,
                        turnId = turnId, clientTurnId = clientTurnId.takeUnless { answer.legacyCard }))
                } else {
                    listOf(now + answer.effectAfterMs to RunEvent.Tool(botId, turnId, EFFECT, finished = true))
                }
            }
            Answer.Silent, Answer.Refuses -> emptyList()
        }
    }
}

/** A line Burooj heard, and when it started playing. */
data class SpokenLine(val at: Long, val text: String, val voice: String)

/**
 * Playback: speech starts [firstAudioMs] after it is asked for and lasts [msPerChar] a character. Like the app's
 * audio front, each utterance gets exactly one end report: Finished when it played out, or Stopped when it was
 * stopped, replaced by the next one, or failed ([fails]).
 *
 * A stall (T-310): with [stallAfterMs] set, each reply runs dry that long into its playback and is
 * silent for [stallMs], so it ends that much later. The speaker reports the stalls it counted when
 * the reply stops, as the voice front does: those heard so far, the one under way included, if it is
 * stopped. With [countsStalls] off it reports none, as a speaker that doesn't count.
 */
class ScriptedSpeaker(var firstAudioMs: Long = 300, var msPerChar: Long = 60) {
    val spoken = mutableListOf<SpokenLine>()
    var stallAfterMs: Long? = null
    var stallMs: Long = 0
    var countsStalls = true
    /** A reply's end reaches the engine this long after it happened, stamped when it happened: the app's runtime
     *  stamps playback before its serial queue, so an end can wait behind a bot's event that came after it (T-351). */
    var endReportLagMs = 0L
    private var playing: String? = null
    private var playingFrom = 0L
    private var playingUntil = 0L

    /** How an utterance fails to play (T-218, #35 round 3). */
    enum class Failure {
        /** Nothing plays and the end is reported as Finished, with no Started: the audio front before #35 round 3
         *  did this when another app had the audio, or synthesis failed. */
        FinishedUnheard,
        /** It starts, then the output goes (a Bluetooth drop, a phone call) a second in: reported as Stopped. */
        CutOff,
    }

    private val failures = mutableListOf<Pair<(String) -> Boolean, Failure>>()

    /** The next utterance whose text matches [saying] fails [how]. */
    fun fails(how: Failure, saying: (String) -> Boolean) {
        failures += saying to how
    }

    internal fun speak(now: Long, action: CallAction.Speak): List<Pair<Long, (Long) -> CallEvent?>> {
        val id = action.utteranceId
        // The one playing is replaced: its end report is a stop, now, with the stalls heard so far.
        val replaced = playing?.takeIf { now < playingUntil }
        val replacedStalls = replaced?.let { if (now >= playingFrom) stallsAt(now) else null }
        val stopReplaced = replaced?.let { old -> listOf(now to { t: Long -> CallEvent.Playback(t, old, PlaybackState.Stopped, replacedStalls) }) }.orEmpty()
        val failure = failures.firstOrNull { (saying, _) -> saying(action.text) }?.also { failures.remove(it) }?.second
        val start = now + firstAudioMs
        if (failure == Failure.FinishedUnheard) {
            playing = null
            return stopReplaced + listOf(start to { t: Long -> CallEvent.Playback(t, id, PlaybackState.Finished) })
        }
        spoken += SpokenLine(start, action.text, action.voice)
        playing = id
        playingFrom = start
        val stall = if (stallAfterMs != null) stallMs else 0L
        playingUntil = start + action.text.length * msPerChar + stall
        if (failure == Failure.CutOff) {
            playingUntil = minOf(playingUntil, start + 1_000)
            val cut = playingUntil
            val cutStalls = stallsAt(cut)
            return stopReplaced + listOf(
                start to { t: Long -> if (playing == id) CallEvent.Playback(t, id, PlaybackState.Started) else null },
                cut to { t: Long -> if (playing == id) { playing = null; CallEvent.Playback(t, id, PlaybackState.Stopped, cutStalls) } else null },
            )
        }
        val stallsAtEnd = stallsAt(playingUntil)
        return stopReplaced + listOf(
            start to { t: Long -> if (playing == id) CallEvent.Playback(t, id, PlaybackState.Started) else null },
            playingUntil + endReportLagMs to { t: Long ->
                if (playing == id) { playing = null; CallEvent.Playback(t - endReportLagMs, id, PlaybackState.Finished, stallsAtEnd) } else null
            },
        )
    }

    /** Volume changes while a reply played (T-217): when, and whether it was ducked. */
    val volume = mutableListOf<Pair<Long, Boolean>>()

    /** Whether the reply playing now is ducked. */
    val ducked: Boolean get() = volume.lastOrNull()?.second == true
    /** The stalls heard by [now] in the reply playing since [playingFrom]. */
    private fun stallsAt(now: Long): Stalls? {
        if (!countsStalls) return null
        val after = stallAfterMs ?: return Stalls(0, 0)
        val heard = (now - (playingFrom + after)).coerceIn(0, stallMs)
        return if (now >= playingFrom + after && stallMs > 0) Stalls(1, heard) else Stalls(0, 0)
    }

    /** When playback was last stopped, cut short. */
    val stoppedAt = mutableListOf<Long>()

    internal fun duck(now: Long) {
        volume += now to true
    }

    internal fun resume(now: Long) {
        volume += now to false
    }

    internal fun stop(now: Long): ((Long) -> CallEvent)? {
        val id = playing?.takeIf { now < playingUntil } ?: return null
        playing = null
        stoppedAt += now
        val stalls = if (now >= playingFrom) stallsAt(now) else null
        return { t -> CallEvent.Playback(t, id, PlaybackState.Stopped, stalls) }
    }
}

/** The judge's scripted answers, by question type. Unscripted questions fail the test. */
class ScriptedJudge(var latencyMs: Long = 400) : Judge {
    private val answers = mutableMapOf<Class<out JudgeQuestion>, JudgeAnswer>()
    val asked = mutableListOf<JudgeQuestion>()

    fun <Q : JudgeQuestion> answers(question: Class<Q>, answer: JudgeAnswer) {
        answers[question] = answer
    }

    override suspend fun answer(question: JudgeQuestion): JudgeAnswer {
        asked += question
        return answers[question.javaClass] ?: error("The judge was asked $question, which the test did not script")
    }
}
