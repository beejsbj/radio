package dev.burooj.cockpitradio.contract.fakes

import dev.burooj.cockpitradio.contract.AudioFrame
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Playback
import dev.burooj.cockpitradio.contract.VoiceIn
import dev.burooj.cockpitradio.contract.VoiceInEvent
import dev.burooj.cockpitradio.contract.VoiceOut
import dev.burooj.cockpitradio.contract.VoiceOutEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transformWhile

private const val MS_PER_WORD = 300L

/** A microphone the test speaks into. Each method waits until something is listening. */
class FakeVoiceIn : VoiceIn {
    private val events = MutableSharedFlow<VoiceInEvent>()
    private var turns = 0

    override fun listen(
        words: Boolean,
        audio: Boolean,
    ): Flow<VoiceInEvent> =
        events
            .filter {
                when (it) {
                    is VoiceInEvent.Audio -> audio
                    is VoiceInEvent.SpeechStarted, is VoiceInEvent.Heard -> words
                    is VoiceInEvent.Failed -> true
                }
            }.transformWhile {
                emit(it)
                it !is VoiceInEvent.Failed
            }

    /** One whole turn: he starts, is heard word by word, and is done. Returns its turn ID. */
    suspend fun speak(text: String): String {
        val turnId = start()
        val words = text.split(" ")
        for (n in 1 until words.size) heard(turnId, words.take(n).joinToString(" "), final = false)
        heard(turnId, text, final = true)
        return turnId
    }

    /** He starts speaking. Follow it with [heard]. */
    suspend fun start(): String = "turn-${++turns}".also { emit(VoiceInEvent.SpeechStarted(it)) }

    suspend fun heard(
        turnId: String,
        text: String,
        final: Boolean,
    ) = emit(VoiceInEvent.Heard(turnId, text, final))

    suspend fun sound(frame: AudioFrame) = emit(VoiceInEvent.Audio(frame))

    suspend fun fail(failure: Failure) = emit(VoiceInEvent.Failed(failure))

    private suspend fun emit(event: VoiceInEvent) {
        events.subscriptionCount.first { it > 0 }
        events.emit(event)
    }
}

/**
 * A silent speaker. With [instant], each reply counts as heard as soon as it ends. Without, it plays until [finish] or
 * [stop], and [wordsHeard] says how far it got.
 */
class FakeVoiceOut(
    private val instant: Boolean = true,
) : VoiceOut {
    private class Reply {
        var text = ""
        var frames = 0
        var ended = false
    }

    private val sent = Channel<VoiceOutEvent>(Channel.UNLIMITED)
    private val queue = LinkedHashMap<String, Reply>()
    private val stopped = HashSet<String>()

    override val events: Flow<VoiceOutEvent> = sent.receiveAsFlow()

    /** Everything it was given to say, by reply, whether or not it was heard. */
    val said = LinkedHashMap<String, String>()
    var faded = false
        private set

    /** How many words of the playing reply have been heard. */
    var wordsHeard = 0

    @Synchronized
    override fun say(
        replyId: String,
        piece: String,
        voice: String?,
    ) {
        val reply = reply(replyId) ?: return
        reply.text += piece
        said[replyId] = reply.text
    }

    @Synchronized
    override fun play(
        replyId: String,
        frame: AudioFrame,
    ) {
        reply(replyId)?.let { it.frames++ }
    }

    @Synchronized
    override fun end(replyId: String) {
        queue[replyId]?.ended = true
        if (instant) finish()
    }

    /** Plays out every reply that has ended, up to the first that hasn't. */
    @Synchronized
    fun finish() {
        while (queue.values.firstOrNull()?.ended == true) {
            val id = queue.keys.first()
            queue.remove(id)
            stopped += id
            wordsHeard = 0
            sent.trySend(VoiceOutEvent.Finished(id))
            queue.keys.firstOrNull()?.let { sent.trySend(VoiceOutEvent.Started(it)) }
        }
    }

    override fun fade() {
        faded = true
    }

    override fun restore() {
        faded = false
    }

    @Synchronized
    override fun stop(): Playback? {
        faded = false
        val (id, reply) = queue.entries.firstOrNull() ?: return null
        val words = reply.text.split(" ").take(wordsHeard)
        val heard = Playback(id, words.joinToString(" ").takeIf { reply.frames == 0 }, wordsHeard * MS_PER_WORD)
        stopped += queue.keys
        queue.clear()
        wordsHeard = 0
        sent.trySend(VoiceOutEvent.Stopped(heard))
        return heard
    }

    private fun reply(id: String): Reply? {
        if (id in stopped) return null
        if (queue.isEmpty()) sent.trySend(VoiceOutEvent.Started(id))
        return queue.getOrPut(id) { Reply() }
    }
}
