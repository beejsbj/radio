package dev.burooj.cockpitradio.voice

/**
 * What Radio itself is saying, shared between its voice and its ears: [RadioVoiceIn] uses it to tell Radio's own voice
 * from someone talking over it, and to turn Radio down or stop it when someone does.
 */
class OwnVoice(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** The reply being spoken. All three do nothing when there is none. */
    interface Controls {
        fun fade()

        fun restore()

        fun stop()
    }

    @Volatile
    var controls: Controls? = null

    /** The sound itself, as it leaves the speaker. */
    val sound = PlayedSound()

    private var talking = false
    private var quietAtMs: Long? = null
    private var words = ""

    /** Counts the times Radio began to talk. */
    @get:Synchronized
    var replies = 0
        private set

    /** Radio is talking, or about to. [text] is the whole reply so far. */
    @Synchronized
    fun speaking(text: String) {
        if (!talking) replies++
        talking = true
        words = text
    }

    /** Radio has gone quiet. */
    @Synchronized
    fun quiet() {
        if (!talking) return
        talking = false
        quietAtMs = clockMs()
    }

    @Synchronized
    fun talking(): Boolean = talking

    /** True while Radio is talking, and briefly after, while the speaker and room settle. */
    @Synchronized
    fun audible(): Boolean = talking || msSinceQuiet() < ROOM_TAIL_MS

    /** Since Radio last stopped talking, or [Long.MAX_VALUE] if it hasn't yet. */
    @Synchronized
    fun msSinceQuiet(): Long = quietAtMs?.let { clockMs() - it } ?: Long.MAX_VALUE

    /** The words of the last reply, for recognising them when they come back through the microphone. */
    @Synchronized
    fun words(): String = words

    companion object {
        const val ROOM_TAIL_MS = 400L
    }
}
