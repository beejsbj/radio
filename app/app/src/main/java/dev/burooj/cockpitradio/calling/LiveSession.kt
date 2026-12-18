package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.LiveCredential
import dev.burooj.cockpitradio.call.LiveRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Where the live voice's reply is played. Called from one thread at a time. */
interface LivePlayer {
    /** Play [pcm16] after what was written before; may block while the buffer is full. */
    fun write(pcm16: ByteArray, current: () -> Boolean = { true })

    /** Return once everything written has played (or the time it could take has passed). */
    fun drain()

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
        fun onSpeaking(started: Boolean)
        fun onSaid(text: String)
        fun onSaidAt(text: String, readyAt: Long, turnId: String?) = onSaid(text)
        fun onRefused(reason: LiveRefusal)
    }

    private val lock = Any()
    private var socket: WebSocket? = null
    private var open = false
    private var replying = false
    private var providerDone = false
    private var finished = false
    private data class Turn(val text: String, val id: String?)
    private val waiting = ArrayDeque<Turn>()
    private var replyingTo: String? = null
    // A cancelled response still owns its trailing frames until response.done.
    private var replyGeneration = 0

    // The player's own thread: audio is written in the order it came, and a drain waits behind it.
    private val audio = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Op>(Channel.UNLIMITED)
    private val generation = AtomicInteger()
    private var speaking = false // the player's thread only

    // The words of the reply under way, until its audio has played. The player's thread only.
    // The player already holds these words until drain. An explicit request may consult them
    // during playback, never the queue of future replies.
    internal data class Said(val text: String, val readyAt: Long, val generation: Int, val turnId: String?)
    @Volatile private var said: Said? = null
    internal fun currentWords(): Said? = said?.takeIf { it.generation == generation.get() }
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    // The session's one refusal, once it has stopped taking frames; and whether the engine has heard it (the player's
    // thread only). A refusal is reported once, and before the voice's stop, however the faults fall (T-343).
    private val refusal = AtomicReference<LiveRefusal?>()
    private var refusalReported = false

    private sealed interface Op {
        val generation: Int
        class Play(override val generation: Int, val pcm16: ByteArray) : Op
        class Said(override val generation: Int, val text: String, val turnId: String?, val readyAt: Long) : Op
        /** The reply is over: its audio plays out, then its words (unless it was cut short) and the voice's stop are reported. */
        class End(override val generation: Int, val words: Boolean = true) : Op
        class Stopped(override val generation: Int) : Op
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
                    } finally {
                        // The provider can finish long before the audible reply. Do not let
                        // a stop during drain cancel the next turn. A cancelled End also
                        // releases the queue, even when its generation was skipped by play.
                        if (op is Op.End) {
                            synchronized(lock) { replying = false; replyingTo = null }
                            next()
                        }
                    }
                }
            } finally {
                // The session closed: what was queued has been skipped, and the player is free to go.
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

    /** Give the live voice one of Burooj's turns. */
    fun say(text: String, turnId: String? = null) {
        synchronized(lock) {
            if (finished) return
            waiting.addLast(Turn(text, turnId))
        }
        next()
    }

    /** Stop the reply that is playing (none follows until the next turn). */
    fun stop(turnId: String? = null) {
        synchronized(lock) {
            if (turnId != null && replyingTo != turnId) return
            val gen = generation.incrementAndGet()
            if (replying && !providerDone) socket?.send(LiveProtocol.cancel())
            player.stop()
            queue.trySend(Op.Stopped(gen))
        }
    }

    /** End the session: the call ended, or moved to direct mode. */
    fun close() {
        val ws = synchronized(lock) {
            finished = true
            waiting.clear()
            socket.also { socket = null }
        }
        ws?.close(1000, null)
        generation.incrementAndGet()
        player.stop()
        queue.close()
    }

    private fun next() {
        val (ws, text) = synchronized(lock) {
            if (finished || !open || replying || waiting.isEmpty()) return
            replying = true
            providerDone = false
            replyGeneration = generation.get()
            socket to waiting.removeFirst().also { replyingTo = it.id }.text
        }
        ws ?: return
        log("live: turn sent chars=${text.length}")
        LiveProtocol.say(text).forEach { ws.send(it) }
    }

    /** [words] false: the reply was cut short, so what it said so far is not its answer, and its turn goes to the bot. */
    private fun refuse(reason: LiveRefusal, words: Boolean = true) {
        if (!stopTaking(reason)) return
        // The refusal is reported first, then the reply's end: what was already said plays out, its words if they came,
        // then the voice's stop. So the engine knows live mode is lost before the reply ends, and a turn whose reply
        // was cut before its words goes to the bot instead of counting as answered (PR #36 round 3).
        queue.trySend(Op.Refused(generation.get(), reason))
        queue.trySend(Op.End(generation.get(), words))
    }

    /** Take nothing more from the provider. False if that was already so. */
    private fun stopTaking(reason: LiveRefusal): Boolean {
        val ws = synchronized(lock) {
            if (finished) return false
            finished = true
            waiting.clear()
            refusal.set(reason)
            socket.also { socket = null }
        }
        log("live: refused reason=${reason.name.lowercase()}")
        ws?.cancel()
        return true
    }

    /** The player threw (no audio track, a write that failed): report the voice quiet, and live mode lost. */
    private fun playerFailed(e: Exception) {
        log("live: the player failed (${e::class.simpleName})")
        said = null
        // No more frames are taken, and what was queued is skipped. Then, in the session's one order: the refusal, then
        // the voice's stop (this is the player's thread). When the connection had already dropped, its refusal is
        // still queued behind the failed audio: it is reported here, before the stop, and not again (T-343).
        stopTaking(LiveRefusal.Network)
        generation.incrementAndGet()
        refusal.get()?.let { reportRefusal(it) }
        if (speaking) {
            speaking = false
            listener.onSpeaking(false)
        }
        runCatching { player.stop() }
    }

    /** Tell the engine live mode is lost, once. The player's thread only. */
    private fun reportRefusal(reason: LiveRefusal) {
        if (refusalReported) return
        refusalReported = true
        listener.onRefused(reason)
    }

    private fun play(op: Op) {
        // A refusal is always reported: the engine must hear it even after a stop or a failure.
        if (op is Op.Refused) return reportRefusal(op.reason)
        if (op.generation != generation.get()) return
        when (op) {
            is Op.Play -> {
                player.write(op.pcm16) { op.generation == generation.get() }
                // Stop can also race a blocking write. Flush any remainder before the
                // player thread is allowed to start the following reply.
                if (op.generation != generation.get()) {
                    player.stop()
                    return
                }
                if (!speaking) {
                    speaking = true
                    listener.onSpeaking(true)
                }
            }
            is Op.Said -> said = Said(op.text, op.readyAt, op.generation, op.turnId)
            is Op.End -> {
                if (speaking) player.drain()
                if (op.words) currentWords()?.let { listener.onSaidAt(it.text, it.readyAt, it.turnId) }
                said = null
                if (speaking) {
                    speaking = false
                    listener.onSpeaking(false)
                }
            }
            is Op.Stopped -> {
                // Cut short: its words, if any came, are not what was heard.
                said = null
                if (speaking) {
                    speaking = false
                    listener.onSpeaking(false)
                }
            }
            is Op.Refused -> Unit
        }
    }

    private inner class Events : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) { open = true }
            log("live: session open")
            next()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val gen = synchronized(lock) {
                if (finished) return
                replyGeneration
            }
            when (val event = LiveProtocol.read(text)) {
                is LiveServerEvent.Audio -> queue.trySend(Op.Play(gen, event.pcm16))
                // The reply's end (below) plays its audio out.
                LiveServerEvent.AudioDone -> Unit
                is LiveServerEvent.Said -> if (event.text.isNotBlank()) queue.trySend(Op.Said(gen, event.text, synchronized(lock) { replyingTo }, clock()))
                is LiveServerEvent.ReplyDone -> {
                    if (event.refused != null) {
                        // The refusal, then the reply's end (see [refuse]). A reply the provider cut short answered nothing.
                        event.cut?.let { log("live: reply cut by the provider reason=$it") }
                        refuse(event.refused, words = event.cut == null)
                    } else {
                        synchronized(lock) { providerDone = true }
                        queue.trySend(Op.End(gen))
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
        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).pingInterval(15, TimeUnit.SECONDS).build()
        }
    }
}
