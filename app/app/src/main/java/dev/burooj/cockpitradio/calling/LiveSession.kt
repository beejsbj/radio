package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.LiveRefusal
import dev.burooj.cockpitradio.call.LiveTurnRoute
import dev.burooj.cockpitradio.call.PendingLiveResult
import dev.burooj.cockpitradio.voice.ResultChime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Where the live voice's reply is played. Called from one thread at a time. */
interface LivePlayer {
    /** Call [beforeWrite] after any phone hold and before samples can sound, even if the write blocks. */
    fun write(pcm16: ByteArray, beforeWrite: () -> Unit = {}, current: () -> Boolean = { true })

    /** Return only once everything written has played. An incomplete drain must throw. */
    fun drain()

    /** Pause or resume any audio already buffered in the output device. */
    fun phoneHold(held: Boolean) {}

    /** Lower the current reply while another app speaks. */
    fun duck(quiet: Boolean) {}

    /** Stop at once and drop what hasn't played. May be called from any thread. */
    fun stop()

    fun close()
}

/**
 * One call's live voice (T-225): a WebSocket to the provider, opened with the short-lived credential the
 * backend minted (the phone never holds the provider's key). Burooj's turns go in as text, one reply at a
 * time; a turn said while the live voice is answering waits for that reply to end. The reply plays through
 * [player], and [listener] hears what the call engine needs: when the voice starts and stops speaking, what it
 * said, and a refusal (credit, quota, key, network), after which this session does nothing more.
 *
 * What [listener] hears comes from one thread, the player's, in one order for each reply: the voice starts (at its
 * first audio), what it said, the voice stops (once the audio has played). A refusal is reported before the end of
 * the reply it cuts, so the engine never takes a cut reply for a finished one (PR #36 round 3). The provider's frames may carry the words
 * before the audio; the call engine pairs each reply with its turn by this order (PR #36 round 2). A reply cut short
 * reports no words. A player that fails ends live mode, not the call.
 *
 * Hand-offs (T-226): the call's context goes in with [context], silently at once, or as a reply of its own in
 * turn. When the live voice calls a read tool, [listener] hears it ([Listener.onToolCall]); the reply waits until
 * every call of it has its output back ([toolResult]), then carries on. The live voice has no other tools.
 *
 * Logs counts and timings only: never a word said, nor the credential.
 */
class LiveSession(
    private val credential: LiveCredential,
    private val player: LivePlayer,
    private val listener: Listener,
    private val http: OkHttpClient = defaultClient,
    private val log: (String) -> Unit = {},
) {
    interface Listener {
        /** Null if another app owns the audio. The player thread releases this reply's request. */
        fun requestFocus(duck: (Boolean) -> Unit, interrupt: () -> Unit): AutoCloseable? = AutoCloseable {}

        /** A stop for this audible reply only, or null when the voice falls quiet. */
        fun onSpeaking(stop: (() -> Unit)?)

        /** The voice fell quiet because the phone or another app cut a hand-off report. It is still to be read. */
        fun onReportUnread()
        fun onInterruptedBeforeStart()
        fun onSaid(text: String)
        fun onSaidAt(text: String, readyAt: Long, turnId: String?) = onSaid(text)
        fun onResultPlayed(result: PendingLiveResult, readyAt: Long, turnId: String?) = onSaid(result.reading)
        suspend fun renderLocalSpeech(text: String): ByteArray? = null
        fun onQuestionPlayed(route: LiveTurnRoute) {}
        fun onRefused(reason: LiveRefusal)

        /** Answer [name] with [toolResult] using the local [callId], even if the provider reuses its ID. */
        fun onToolCall(callId: String, name: String, arguments: String) {}
    }

    private val lock = Any()
    private var socket: WebSocket? = null
    private var open = false
    // One response.create at a time on this ordered socket. Only response.done ends that response,
    // even after a local cancel. A tool continuation is another response for the same spoken turn.
    // After the provider finishes, Talk still addresses the audible reply until playback drains.
    private enum class Reply { Idle, Receiving, WaitingForTools, Continuing, Draining, Cancelling }
    private var reply = Reply.Idle
    // A server cancellation can finish before the player has left a blocked write.
    // The next response needs both the socket and this player to be free.
    private var stoppingPlayer = false
    private val playbackAllowed = MutableStateFlow(true)
    private val phoneHeld = MutableStateFlow(false)
    // The hand-off report being read, and the same report once lost focus has cut it. Its
    // Stopped puts it back at the head of the line, unless a finished drain got there first.
    private var report: Pending? = null
    private var unread: Pending? = null
    // Reports left when the socket was lost. Direct reads them.
    private var leftForDirect = emptyList<PendingLiveResult>()
    // One identity per queued answer, including all of its tool continuations.
    private var playback = 0L
    // From admission of the first write until drain or stop, even if the engine hasn't
    // processed the speaking callback. A requested reply with no audio still waits.
    private var playing: Long? = null
    // Per response.create. A tool preamble cannot answer the continuation.
    private var hasAudio = false
    private var hasWords = false
    private var progressNs: Long? = null

    /** After first audio the engine's initial reply timer has stopped. Bound gaps in the
     *  stream, including a read that never returns or a silent continuation on an open socket. */
    internal fun checkProgress(nowNs: Long = System.nanoTime()) {
        synchronized(lock) {
            val last = progressNs ?: return
            if (!finished && !phoneHeld.value && nowNs - last >= TimeUnit.MILLISECONDS.toNanos(CallEngine.LIVE_REPLY_TIMEOUT_MS)) {
                refuse(LiveRefusal.Network)
            }
        }
    }

    private var finished = false
    // The socket can be finished while a completed reply is still playing.
    private var closed = false
    private val waiting = ArrayDeque<Queued>()
    private sealed interface Queued
    private class Switch(val context: String) : Queued
    private var nextSwitch: String? = null
    private class Pending(
        val chars: Int, val frames: List<String>, val turnId: String? = null,
        val result: PendingLiveResult? = null, val route: LiveTurnRoute? = null,
    ) : Queued
    private var currentRoute: LiveTurnRoute? = null
    private var replyingTo: String? = null
    // A cancelled response still owns its trailing frames until response.done.
    private var replyGeneration = 0

    /** Silent context given before the session opened: sent as it opens. */
    private val early = mutableListOf<String>()

    // A lookup can outlive cancellation or a session. Only use the provider ID on the wire.
    private class Read(val providerId: String, var output: String? = null)
    private val toolCalls = linkedMapOf<String, Read>()

    // The player's own thread: audio is written in the order it came, and a drain waits behind it.
    private val audio = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Op>(Channel.UNLIMITED)
    private val generation = AtomicInteger()
    private var speaking = false // the player's thread only
    private var focus: AutoCloseable? = null // the player's thread only
    // The wait before the next focus request. It grows with each denial or cut, so two apps
    // cannot keep taking the audio from each other. The player's thread only.
    private var focusWaitMs = 0L

    // The words of the reply under way, until its audio has played. The player's thread only.
    // The player already holds these words until drain. An explicit request may consult them
    // during playback, never the queue of future replies.
    internal data class Said(val text: String, val readyAt: Long, val generation: Int, val turnId: String?)
    // One response can contain several audio parts, and the player's queue may receive a
    // part's transcript before its audio. The socket pairs their operations under lock. Only
    // the player releases a transcript, after that part's own first write returns. What still
    // waits lives on the part, so a cut or failed reply takes it along.
    private class Part {
        var audio = false
        var words = false
        var done = false
        // The player's thread only.
        var writtenAt: Long? = null
        var waiting: Op.Said? = null
    }
    private val parts = mutableMapOf<LiveAudioPart, Part>() // under lock
    private fun part(key: LiveAudioPart?): Part? {
        // A single anonymous pair is supported. Never join it across a named or damaged part.
        val anonymous = LiveAudioPart.Anonymous
        if (key != anonymous) parts[anonymous]?.done = true
        if (key == null || (key == anonymous && (hasAudio || hasWords) && key !in parts)) return null
        return parts.getOrPut(key, ::Part)
    }

    @Volatile private var said: Said? = null
    internal fun currentWords(): Said? = said?.takeIf { it.generation == generation.get() }
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    // The session's one refusal, once it has stopped taking frames; and whether the engine has heard it (the player's
    // thread only). A refusal is reported once, and before the voice's stop, however the faults fall (T-343).
    private val refusal = AtomicReference<LiveRefusal?>()
    private var refusalReported = false

    private sealed interface Op {
        val generation: Int
        class Play(
            override val generation: Int, val pcm16: ByteArray, val playback: Long, val result: PendingLiveResult? = null,
            val part: Part? = null, // set on a part's first frame only
        ) : Op
        class Said(
            override val generation: Int, val text: String, val turnId: String?, val readyAt: Long, val part: Part,
        ) : Op
        class Reading(
            override val generation: Int, val text: String, val question: LiveTurnRoute?,
            val playback: Long, val turnId: String?, val result: PendingLiveResult?,
        ) : Op
        /** The reply is over: its audio plays out, then its words (unless it was cut short) and the voice's stop are reported. */
        class End(override val generation: Int, val words: Boolean = true, val local: Reading? = null) : Op
        class Stopped(override val generation: Int, val interrupted: Boolean) : Op
        class Refused(override val generation: Int, val reason: LiveRefusal) : Op
    }

    init {
        audio.launch {
            try {
                for (op in queue) {
                    try {
                        play(op)
                    } catch (e: Exception) {
                        // A write blocks outside the player's lock, and a stop (a stop word, a barge-in) stops the track
                        // from another thread: an error the stopped write then gets is the cut reply's, not live mode's
                        // (T-343). The same gate [play] applies to ops: a failure at the current generation still ends it.
                        if (op !is Op.Refused && op.generation != generation.get()) {
                            log("live: a stopped reply's player failure was ignored (${e::class.simpleName})")
                        } else {
                            playerFailed(e)
                        }
                    }
                }
            } finally {
                // The session closed: what was queued has been skipped, and the player is free to go.
                releaseFocus()
                runCatching { player.close() }
            }
        }
    }

    /** Open the session now, so the first reply doesn't wait for it. */
    fun open() {
        val request = Request.Builder().url(credential.url).header("Authorization", "Bearer ${credential.credential}").build()
        val ws = http.newWebSocket(request, Events())
        synchronized(lock) { socket = ws }
    }

    /** Keep the switch behind earlier replies. A later switch can replace it until
     *  a turn actually goes to the provider. A local question sends nothing. */
    fun switchedTo(context: String) = synchronized(lock) {
        if (!finished) waiting.addLast(Switch(context))
    }

    /** Give the live voice one of Burooj's turns, with [note], the call's silent word on it, just before it (T-226):
     *  both go when the voice is free, so a note never lands on the reply before. */
    fun say(text: String, note: String? = null, turnId: String? = null, route: LiveTurnRoute? = null) {
        synchronized(lock) {
            if (finished) return
            val frames = if (route?.reading != null) emptyList()
                else listOfNotNull(note?.let { LiveProtocol.context(it) }) + LiveProtocol.say(text)
            waiting.addLast(Pending(text.length, frames, turnId, route = route))
        }
        next()
    }

    /** The phone reads a spoken outcome in turn. Only silent progress goes to the provider. */
    fun context(text: String, spoken: Boolean, turnId: String? = null, pendingResult: PendingLiveResult? = null) {
        val ws = synchronized(lock) {
            if (finished) return
            when {
                spoken -> {
                    // If the adapter lost the result, let Direct recover it. Never
                    // ask the provider to invent the missing reading.
                    if (pendingResult == null) return refuse(LiveRefusal.Network)
                    waiting.addLast(Pending(text.length, emptyList(), turnId, pendingResult))
                    null
                }
                !open -> {
                    early += LiveProtocol.context(text)
                    null
                }
                else -> socket
            }
        }
        if (ws != null) {
            log("live: context chars=${text.length}")
            ws.send(LiveProtocol.context(text))
        }
        if (spoken) next()
    }

    /** The output of the live voice's tool call [callId], as JSON text. Once each call of the reply has one, they
     *  go back together and the reply carries on. */
    fun toolResult(callId: String, output: String) {
        synchronized(lock) {
            val read = toolCalls[callId] ?: return
            if (finished || read.output != null) return
            read.output = output
        }
        continueAfterTools()
    }

    private fun continueAfterTools() {
        // Sent under the lock, as a stop's cancel is: a stop comes wholly before them (the reply doesn't carry on) or
        // after (it cancels the reply that does), never between, where its cancel would cancel nothing (Codex on #45).
        // A send only queues the frame.
        synchronized(lock) {
            if (finished || reply != Reply.WaitingForTools || toolCalls.values.any { it.output == null }) return
            val outputs = toolCalls.values.map { it.providerId to checkNotNull(it.output) }
            toolCalls.clear()
            val ws = socket ?: return
            reply = Reply.Continuing
            hasAudio = false
            hasWords = false
            progressNs = System.nanoTime()
            log("live: tool outputs sent count=${outputs.size}")
            outputs.forEach { (id, output) -> ws.send(LiveProtocol.toolOutput(id, output)) }
            ws.send(LiveProtocol.reply())
        }
    }

    /** Hold new replies through recognition. Only Talk cuts an admitted reply.
     *  Hands-free interruptions use the normal duck and stop decisions. */
    internal fun allowPlayback(allowed: Boolean, interrupt: Boolean) {
        synchronized(lock) {
            if (playbackAllowed.value == allowed) return
            playbackAllowed.value = allowed
            if (!allowed && interrupt) playing?.let { stop(expectedPlayback = it) }
        }
        if (allowed) next()
    }

    /** Cut the caller's current reply. A hand-off report pauses, and carries on if it kept the focus. */
    internal fun phoneHold(held: Boolean) {
        synchronized(lock) {
            if (closed || phoneHeld.value == held) return
            if (held) {
                phoneHeld.value = true
                // say() carries the caller's route. A hand-off report from context() has none.
                val route = currentRoute
                if (route != null) playing?.let { id ->
                    route.interruptPlayback()
                    stop(expectedPlayback = id)
                }
            }
            player.phoneHold(held)
            if (!held) {
                if (progressNs != null) progressNs = System.nanoTime()
                phoneHeld.value = false
            }
        }
        if (!held) next()
    }

    /** Stop the reply that is playing (none follows until the next turn). */
    fun stop(turnId: String? = null, expectedPlayback: Long? = null) {
        synchronized(lock) {
            if (turnId != null && replyingTo != turnId) return
            if (expectedPlayback != null && expectedPlayback != playing) return
            val interrupted = playing != null
            if (!interrupted) unread = report // Nobody has heard it yet, so there is nothing to stop.
            playing = null
            toolCalls.clear()
            parts.clear()
            progressNs = null
            when (reply) {
                Reply.Receiving, Reply.Continuing -> {
                    reply = Reply.Cancelling
                    socket?.send(LiveProtocol.cancel())
                }
                // response.done already arrived. No further end will come to free the session.
                Reply.WaitingForTools, Reply.Draining -> reply = Reply.Idle
                Reply.Cancelling, Reply.Idle -> Unit
            }
            // Invalidate queued playback before a racing response.done can start the next turn.
            val gen = generation.incrementAndGet()
            stoppingPlayer = true
            player.stop()
            queue.trySend(Op.Stopped(gen, interrupted))
        }
        next()
    }

    /** End the session: the call ended, or moved to direct mode. */
    fun close() {
        val ws = synchronized(lock) {
            closed = true
            finished = true
            waiting.clear()
            toolCalls.clear()
            parts.clear()
            socket.also { socket = null }
        }
        ws?.close(1000, null)
        generation.incrementAndGet()
        playbackAllowed.value = true // release suspended frames only after invalidating them
        phoneHeld.value = false
        player.stop()
        queue.close()
    }

    private fun nextPending(): Pending? {
        while (true) {
            when (val entry = waiting.removeFirstOrNull() ?: return null) {
                is Switch -> nextSwitch = entry.context
                // A message may have been deleted while a preceding reply was playing.
                is Pending -> if (entry.result?.beginReading() != false) return entry
            }
        }
    }

    private fun next() {
        synchronized(lock) {
            if (finished || !open || stoppingPlayer || !playbackAllowed.value || phoneHeld.value || reply != Reply.Idle || waiting.isEmpty()) return
            val ws = socket ?: return
            val pending = nextPending() ?: return
            replyGeneration = generation.get()
            replyingTo = pending.turnId
            currentRoute = pending.route
            report = pending.takeIf { it.result != null }
            playback++
            // The phone owns offers and work reports. Ignore unrelated provider
            // frames while reading and leave the next switch for a conversation.
            val local = pending.result?.reading ?: pending.route?.reading
            if (local != null) {
                pending.route?.beginRendering()
                reply = Reply.Draining
                val question = pending.route?.takeIf { it.question != null }
                queue.trySend(Op.Reading(generation.get(), local, question, playback, pending.turnId, pending.result))
                return
            }
            reply = Reply.Receiving
            hasAudio = false
            hasWords = false
            // Queue response.create before a racing stop can send its cancel.
            nextSwitch?.let { ws.send(LiveProtocol.context(it)) }
            nextSwitch = null
            pending.frames.forEach { ws.send(it) }
            log("live: turn sent chars=${pending.chars}")
        }
    }

    /** Only a completed response queues an end that can report words. An unfinished
     *  prefix or tool preamble must leave the original turn or result for Direct. */
    private fun refuse(reason: LiveRefusal) = synchronized(lock) {
        if (!stopTaking(reason)) return
        // A completed reply already draining has its own End ahead of these two events.
        // Otherwise report loss before quiet, so the engine keeps the unfinished turn.
        // Under the lock, or a cut between the two could leave an End that drains a flushed track.
        queue.trySend(Op.Refused(generation.get(), reason))
        queue.trySend(Op.End(generation.get(), words = false))
        Unit
    }

    /** Take nothing more from the provider. False if that was already so. */
    private fun stopTaking(reason: LiveRefusal): Boolean {
        val ws = synchronized(lock) {
            if (finished) return false
            finished = true
            leftForDirect = (listOfNotNull(report) + waiting.filterIsInstance<Pending>()).mapNotNull { it.result }
            waiting.clear()
            toolCalls.clear()
            parts.clear()
            refusal.set(reason)
            socket.also { socket = null }
        }
        log("live: refused reason=${reason.name.lowercase()}")
        ws?.cancel()
        return true
    }

    /** The player threw (no audio track, a write that failed): report the voice quiet, and live mode lost. */
    private suspend fun playerFailed(e: Exception) {
        log("live: the player failed (${e::class.simpleName})")
        said = null
        releaseFocus()
        // No more frames are taken, and what was queued is skipped. Then, in the session's one order: the refusal, then
        // the voice's stop (this is the player's thread). When the connection had already dropped, its refusal is
        // still queued behind the failed audio: it is reported here, before the stop, and not again (T-343).
        stopTaking(LiveRefusal.Network)
        generation.incrementAndGet()
        runCatching { player.stop() }
        refusal.get()?.let { reportRefusal(it) }
        if (speaking) {
            speaking = false
            listener.onSpeaking(null)
        }
    }

    /** Tell the engine live mode is lost, once. The player's thread only. Direct asks for focus
     *  once per reading, so keep an unread report back until another app or a phone call lets go. */
    private suspend fun reportRefusal(reason: LiveRefusal) {
        if (refusalReported) return
        refusalReported = true
        while (synchronized(lock) { leftForDirect.isNotEmpty() && !closed }) {
            leftForDirect.forEach { it.awaitingAudio = true }
            delay(focusWaitMs)
            phoneHeld.first { !it }
            val free = try { listener.requestFocus({}, {}) } catch (_: RuntimeException) { null }
            if (free != null) {
                runCatching { free.close() }
                break
            }
            waitLongerForFocus()
        }
        listener.onRefused(reason)
    }

    private fun waitLongerForFocus() { focusWaitMs = (focusWaitMs * 2).coerceIn(250, 4_000) }

    private fun startSpeaking(id: Long) {
        if (speaking) return
        speaking = true
        listener.onSpeaking { stop(expectedPlayback = id) }
    }

    // One grant across all frames and tool continuations. No Android request under the session lock.
    private fun requestFocus(id: Long): Boolean {
        var denied = false
        fun interrupt() {
            synchronized(lock) {
                if (playing != id || denied) return
                unread = report
                currentRoute?.interruptPlayback()
                stop(expectedPlayback = id)
            }
        }
        fun duck(quiet: Boolean) {
            synchronized(lock) {
                if (playing != id || denied) return
                // A question obscured by navigation cannot authorize a later yes.
                if (quiet && currentRoute?.question != null) interrupt() else player.duck(quiet)
            }
        }
        focus = try { listener.requestFocus(::duck, ::interrupt) } catch (_: RuntimeException) { null }
        if (focus == null) synchronized(lock) { denied = true }
        return focus != null
    }

    private fun releaseFocus() {
        val held = focus ?: return
        focus = null
        runCatching { held.close() }
        player.duck(false)
    }

    private fun heard(op: Op.Said) {
        val before = currentWords()?.takeIf { it.turnId == op.turnId }
        val words = before?.let { "${it.text} ${op.text}" } ?: op.text
        val ready = maxOf(op.readyAt, checkNotNull(op.part.writtenAt), before?.readyAt ?: 0L)
        said = Said(words, ready, op.generation, op.turnId)
    }

    private suspend fun play(op: Op) {
        // A refusal is always reported: the engine must hear it even after a stop or a failure.
        // After a cut report the Stopped behind it reports both, quiet first.
        if (op is Op.Refused) return if (synchronized(lock) { unread != null }) Unit else reportRefusal(op.reason)
        if (op.generation != generation.get()) return
        when (op) {
            is Op.Reading -> {
                val speech = checkNotNull(listener.renderLocalSpeech(op.text))
                check(speech.isNotEmpty() && speech.size % 2 == 0)
                val audio = if (op.result?.verifiedResult == true) {
                    ResultChime.prepend(speech, LiveProtocol.SAMPLE_RATE)
                } else speech
                // Reuse Talk interruption, phone hold and the same checked drain.
                val chunk = LiveProtocol.SAMPLE_RATE / 5 // 100 ms of PCM16
                for (i in audio.indices step chunk) {
                    if (op.generation != generation.get()) return
                    play(Op.Play(op.generation, audio.copyOfRange(i, minOf(i + chunk, audio.size)), op.playback, op.result))
                }
                play(Op.End(op.generation, local = op))
            }
            is Op.Play -> {
                // Either Talk holds this frame, or Talk can stop this exact write. Never
                // hold the session lock while the output device is blocking.
                fun current() = op.generation == generation.get() && op.result?.withdrawn != true
                var denials = 0
                while (true) {
                    if (!speaking) delay(focusWaitMs)
                    val ready = synchronized(lock) {
                        if (op.generation != generation.get()) return
                        if (phoneHeld.value || (!playbackAllowed.value && playing != op.playback)) false else {
                            playing = op.playback
                            true
                        }
                    }
                    if (!ready) {
                        phoneHeld.first { !it }
                        playbackAllowed.first { allowed -> allowed || synchronized(lock) { playing == op.playback } }
                        focusWaitMs = 0
                        continue
                    }
                    if (speaking || !current() || requestFocus(op.playback)) break
                    synchronized(lock) {
                        if (playing != op.playback) return
                        // A report asks until it can be read. A phone call gives focus back a moment
                        // after the hold ends, so a reply gets a few requests too, over almost 4 s.
                        if (op.result == null && ++denials == REPLY_FOCUS_REQUESTS) {
                            currentRoute?.interruptPlayback()
                            stop(expectedPlayback = op.playback)
                            return
                        }
                        // First write only. Leave the reading in its original slot, behind
                        // Talk or a phone hold. A focus denial never requests bot work.
                        playing = null
                    }
                    op.result?.awaitingAudio = true
                    waitLongerForFocus()
                }
                op.result?.awaitingAudio = false
                // A report can already be audible while the first write blocks. Give it
                // the feedback and stop target now. Only a successful drain earns its words.
                val first = op.result?.takeUnless { speaking }
                try {
                    if (current()) player.write(op.pcm16, beforeWrite = {
                        if (first != null) {
                            first.beginFirstWrite()
                            startSpeaking(op.playback)
                        }
                    }, current = ::current)
                } finally {
                    first?.endFirstWrite()
                }
                if (op.result?.withdrawn == true) {
                    stop(expectedPlayback = op.playback)
                    return
                }
                // Stop can also race a blocking write. Flush any remainder before the
                // player thread is allowed to start the following reply.
                if (op.generation != generation.get()) {
                    player.stop()
                    return
                }
                op.part?.let { part ->
                    part.writtenAt = clock()
                    part.waiting?.let(::heard)
                    part.waiting = null
                }
                if (op.result == null) startSpeaking(op.playback)
            }
            // A reply that called tools speaks in parts: its words are all of them.
            is Op.Said -> {
                if (op.part.writtenAt == null) op.part.waiting = op else heard(op)
            }
            is Op.End -> {
                if (speaking) player.drain()
                // The hold can start while the last frame is draining.
                if (phoneHeld.value) phoneHeld.first { !it }
                synchronized(lock) {
                    if (unread != null) {
                        // The drain returned, so all of it was heard before the cut. Outdate the
                        // cut's Stopped, or it would read the report again.
                        unread = null
                        stoppingPlayer = false
                        generation.incrementAndGet()
                    } else if (op.generation != generation.get()) return
                    playing = null
                    report = null
                }
                focusWaitMs = 0
                releaseFocus()
                val local = op.local
                if (local?.question != null) listener.onQuestionPlayed(local.question)
                else if (local?.result?.verifiedResult == true) listener.onResultPlayed(local.result, clock(), local.turnId)
                else if (local != null) listener.onSaidAt(local.text, clock(), local.turnId)
                else if (op.words) currentWords()?.let { listener.onSaidAt(it.text, it.readyAt, it.turnId) }
                said = null
                if (speaking) {
                    speaking = false
                    listener.onSpeaking(null)
                }
                synchronized(lock) {
                    if (op.generation == generation.get() && reply == Reply.Draining) reply = Reply.Idle
                }
                next()
            }
            is Op.Stopped -> {
                // Cut short: its words, if any came, are not what was heard.
                releaseFocus()
                said = null
                val cut = synchronized(lock) { unread.also { unread = null; report = null } }
                // A deleted report is over. The engine still has to let go of its turn.
                val again = cut?.result?.defer() == true
                if (again) {
                    synchronized(lock) { if (!finished) waiting.addFirst(checkNotNull(cut)) }
                    waitLongerForFocus()
                } else focusWaitMs = 0
                if (speaking) {
                    speaking = false
                    if (again) listener.onReportUnread() else listener.onSpeaking(null)
                } else if ((op.interrupted || cut != null) && !again) listener.onInterruptedBeforeStart()
                synchronized(lock) {
                    if (op.generation == generation.get()) stoppingPlayer = false
                }
                refusal.get()?.let { reportRefusal(it) }
                next()
            }
            is Op.Refused -> Unit
        }
    }

    /** Check and enqueue under the same lock as stop. Late frames must never take the new playback generation. */
    private inline fun receiveOutput(deliver: () -> Unit) {
        synchronized(lock) {
            if (!finished && (reply == Reply.Receiving || reply == Reply.Continuing)) deliver()
        }
    }

    private inner class Events : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val context = synchronized(lock) {
                open = true
                early.toList().also { early.clear() }
            }
            log("live: session open")
            context.forEach { webSocket.send(it) }
            next()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val gen = synchronized(lock) {
                if (finished) return
                replyGeneration
            }
            when (val event = LiveProtocol.read(text)) {
                LiveServerEvent.Damaged -> receiveOutput {
                    // Do not let a damaged reply consume a verified result.
                    refuse(LiveRefusal.Network)
                }
                is LiveServerEvent.Audio -> receiveOutput {
                    val first = part(event.part)?.takeUnless { it.audio || it.done }
                    first?.audio = true
                    queue.trySend(Op.Play(gen, event.pcm16, playback, part = first))
                    hasAudio = true
                    progressNs = System.nanoTime()
                }
                // This ends one part on the wire. Only response.done drains the player.
                is LiveServerEvent.AudioDone -> receiveOutput { part(event.part)?.done = true }
                is LiveServerEvent.Said -> receiveOutput {
                    val part = part(event.part)
                    hasWords = true
                    if (part == null || part.words || (part.done && event.part == LiveAudioPart.Anonymous)) return@receiveOutput
                    part.words = true
                    queue.trySend(Op.Said(gen, event.text, replyingTo, clock(), part))
                }
                is LiveServerEvent.ToolCall -> receiveOutput {
                    // Claim the actual turn before starting the lookup, even without audio.
                    // A timeout may already have transferred it while the socket was closing.
                    if (currentRoute?.beginRead() == false) return@receiveOutput
                    if (event.callId.isBlank() || toolCalls.values.any { it.providerId == event.callId }) {
                        refuse(LiveRefusal.Network)
                        return@receiveOutput
                    }
                    val invocation = UUID.randomUUID().toString()
                    toolCalls[invocation] = Read(event.callId)
                    // At once, not behind the preamble's audio in the player's queue: the tool runs while it plays
                    // (PR #45 round 3, N5).
                    listener.onToolCall(invocation, event.name, event.arguments)
                }
                is LiveServerEvent.ReplyDone -> {
                    if (event.refused != null) {
                        // The refusal, then the reply's end (see [refuse]). A reply the provider cut short answered nothing.
                        event.cut?.let { log("live: reply cut by the provider reason=$it") }
                        refuse(event.refused)
                    } else {
                        // A reply that called tools carries on once their output is back, as the same reply: its audio
                        // and words go on, and it ends (for the engine) only when the whole answer has. Otherwise it
                        // ends after the last audible frame, when the player releases the next turn.
                        val tools = synchronized(lock) {
                            if (finished || reply == Reply.Idle || reply == Reply.WaitingForTools || reply == Reply.Draining) return
                            // A preamble alone cannot stand in for an unpaired continuation.
                            val paired = parts.values.any { it.audio && it.words }
                            parts.clear()
                            if (reply == Reply.Cancelling) {
                                // Stop already ended playback. Even a completed response can cross a cancel.
                                reply = Reply.Idle
                            } else if (event.clientCancelled) {
                                // A provider cannot acknowledge a stop the app never requested.
                                refuse(LiveRefusal.Network)
                                return
                            } else if (hasAudio != hasWords || (!hasAudio && toolCalls.isEmpty())) {
                                // Each spoken response needs its own audio and words, in either
                                // order. Otherwise a later response could borrow a preamble's
                                // question or audio. Only a tool call can be wholly silent.
                                log("live: incomplete response audio=$hasAudio words=$hasWords")
                                refuse(LiveRefusal.Network)
                                return
                            } else if (toolCalls.isEmpty()) {
                                progressNs = null
                                reply = Reply.Draining
                                queue.trySend(Op.End(generation.get(), words = paired))
                            } else {
                                reply = Reply.WaitingForTools
                                progressNs = System.nanoTime()
                            }
                            reply == Reply.WaitingForTools
                        }
                        if (tools) {
                            log("live: the reply waits on its tools")
                            continueAfterTools()
                        } else {
                            next()
                        }
                    }
                }
                is LiveServerEvent.Failed -> refuse(event.reason)
                LiveServerEvent.Other -> Unit
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            refuse(if (code == 4001 || code == 1008) LiveRefusal.Key else LiveRefusal.Network)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val reason = when (response?.code) {
                401, 403 -> LiveRefusal.Key
                402 -> LiveRefusal.Credit
                429 -> LiveRefusal.Quota
                else -> LiveRefusal.Network
            }
            refuse(reason)
        }
    }

    companion object {
        private const val REPLY_FOCUS_REQUESTS = 5
        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).pingInterval(15, TimeUnit.SECONDS).build()
        }
    }
}
