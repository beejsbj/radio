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

/** Where the live voice's reply is played. Called from one thread at a time. */
interface LivePlayer {
    /** Play [pcm16] after what was written before; may block while the buffer is full. */
    fun write(pcm16: ByteArray)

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
        fun onSpeaking(started: Boolean)
        fun onSaid(text: String)
        fun onRefused(reason: LiveRefusal)

        /** The live voice calls read tool [name] with [arguments] (JSON text); answer with [toolResult]. */
        fun onToolCall(callId: String, name: String, arguments: String) {}
    }

    private val lock = Any()
    private var socket: WebSocket? = null
    private var open = false
    private var replying = false
    private var finished = false
    /** What waits to be said, each as the frames that send it. */
    private val waiting = ArrayDeque<Pending>()

    private class Pending(val chars: Int, val frames: List<String>)

    /** Silent context given before the session opened: sent as it opens. */
    private val early = mutableListOf<String>()

    /** The reply's tool calls, by call id, with their output once it is back (T-226). */
    private val toolCalls = linkedMapOf<String, String?>()

    /** The reply ended on its tool calls: it carries on once they all have output. */
    private var awaitingTools = false

    // The player's own thread: audio is written in the order it came, and a drain waits behind it.
    private val audio = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Op>(Channel.UNLIMITED)
    private val generation = AtomicInteger()
    private var speaking = false // the player's thread only

    private sealed interface Op {
        val generation: Int
        class Play(override val generation: Int, val pcm16: ByteArray) : Op
        class Drain(override val generation: Int) : Op
        class Stopped(override val generation: Int) : Op
    }

    init {
        audio.launch {
            for (op in queue) play(op)
            // The session closed: what was queued has been skipped, and the player is free to go.
            player.close()
        }
    }

    /** Open the session now, so the first reply doesn't wait for it. */
    fun open() {
        val request = Request.Builder().url(credential.url).header("Authorization", "Bearer ${credential.credential}").build()
        val ws = http.newWebSocket(request, Events())
        synchronized(lock) { socket = ws }
    }

    /** Give the live voice one of Burooj's turns. */
    fun say(text: String) {
        synchronized(lock) {
            if (finished) return
            waiting.addLast(Pending(text.length, LiveProtocol.say(text)))
        }
        next()
    }

    /** Context from the call (T-226). [spoken]: the live voice says it, in turn after what waits; otherwise it only
     *  knows it, at once. */
    fun context(text: String, spoken: Boolean) {
        val frame = LiveProtocol.context(text)
        val ws = synchronized(lock) {
            if (finished) return
            when {
                spoken -> {
                    waiting.addLast(Pending(text.length, listOf(frame, LiveProtocol.reply())))
                    null
                }
                !open -> {
                    early += frame
                    null
                }
                else -> socket
            }
        }
        if (ws != null) {
            log("live: context chars=${text.length}")
            ws.send(frame)
        }
        if (spoken) next()
    }

    /** The output of the live voice's tool call [callId], as JSON text. Once each call of the reply has one, they
     *  go back together and the reply carries on. */
    fun toolResult(callId: String, output: String) {
        synchronized(lock) {
            if (finished || callId !in toolCalls) return
            toolCalls[callId] = output
        }
        continueAfterTools()
    }

    private fun continueAfterTools() {
        val (ws, outputs) = synchronized(lock) {
            if (finished || !awaitingTools || toolCalls.values.any { it == null }) return
            val outputs = toolCalls.map { (id, output) -> id to output.orEmpty() }
            toolCalls.clear()
            awaitingTools = false
            socket to outputs
        }
        ws ?: return
        log("live: tool outputs sent count=${outputs.size}")
        outputs.forEach { (id, output) -> ws.send(LiveProtocol.toolOutput(id, output)) }
        ws.send(LiveProtocol.reply())
    }

    /** Stop the reply that is playing (none follows until the next turn). */
    fun stop() {
        val ws = synchronized(lock) { if (replying) socket else null }
        ws?.send(LiveProtocol.cancel())
        val gen = generation.incrementAndGet()
        player.stop()
        queue.trySend(Op.Stopped(gen))
    }

    /** End the session: the call ended, or moved to direct mode. */
    fun close() {
        val ws = synchronized(lock) {
            finished = true
            waiting.clear()
            toolCalls.clear()
            socket.also { socket = null }
        }
        ws?.close(1000, null)
        generation.incrementAndGet()
        player.stop()
        queue.close()
    }

    private fun next() {
        val (ws, pending) = synchronized(lock) {
            if (finished || !open || replying || waiting.isEmpty()) return
            replying = true
            socket to waiting.removeFirst()
        }
        ws ?: return
        log("live: turn sent chars=${pending.chars}")
        pending.frames.forEach { ws.send(it) }
    }

    private fun refuse(reason: LiveRefusal) {
        val ws = synchronized(lock) {
            if (finished) return
            finished = true
            waiting.clear()
            toolCalls.clear()
            socket.also { socket = null }
        }
        log("live: refused reason=${reason.name.lowercase()}")
        ws?.cancel()
        // What was already said still plays out; the engine switches modes when it ends.
        queue.trySend(Op.Drain(generation.get()))
        listener.onRefused(reason)
    }

    private fun play(op: Op) {
        if (op.generation != generation.get()) return
        when (op) {
            is Op.Play -> {
                if (!speaking) {
                    speaking = true
                    listener.onSpeaking(true)
                }
                player.write(op.pcm16)
            }
            is Op.Drain -> if (speaking) {
                player.drain()
                speaking = false
                listener.onSpeaking(false)
            }
            is Op.Stopped -> if (speaking) {
                speaking = false
                listener.onSpeaking(false)
            }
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
            when (val event = LiveProtocol.read(text)) {
                is LiveServerEvent.Audio -> queue.trySend(Op.Play(generation.get(), event.pcm16))
                LiveServerEvent.AudioDone -> queue.trySend(Op.Drain(generation.get()))
                is LiveServerEvent.Said -> if (event.text.isNotBlank()) listener.onSaid(event.text)
                is LiveServerEvent.ToolCall -> {
                    synchronized(lock) {
                        if (finished) return
                        toolCalls[event.callId] = null
                    }
                    log("live: tool call name=${event.name}")
                    listener.onToolCall(event.callId, event.name, event.arguments)
                }
                is LiveServerEvent.ReplyDone -> {
                    queue.trySend(Op.Drain(generation.get()))
                    if (event.refused != null) {
                        refuse(event.refused)
                    } else {
                        // A reply that called tools carries on once their output is back; otherwise the next turn goes.
                        val tools = synchronized(lock) {
                            if (toolCalls.isEmpty()) replying = false else awaitingTools = true
                            awaitingTools
                        }
                        if (tools) continueAfterTools() else next()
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
