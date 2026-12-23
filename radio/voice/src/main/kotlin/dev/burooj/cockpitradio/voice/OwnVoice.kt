package dev.burooj.cockpitradio.voice

/**
 * Knows when Radio's own voice is in the room, so [RadioVoiceIn] does not take it for the user's.
 *
 * shortcut: Radio cannot be interrupted by voice while it is talking, only by touch. Replace this
 * with echo cancellation or a headset check when issue #116 adds talking over Radio.
 */
class OwnVoice(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var playing = false
    private var quietAtMs: Long? = null

    /** Marks Radio as audible for as long as [play] runs, however it ends. */
    suspend fun <T> during(play: suspend () -> T): T {
        synchronized(this) { playing = true }
        try {
            return play()
        } finally {
            synchronized(this) {
                playing = false
                quietAtMs = clockMs() + ROOM_TAIL_MS
            }
        }
    }

    /** True while Radio is making sound, and briefly after, while the speaker and room settle. */
    @Synchronized
    fun audible(): Boolean = playing || quietAtMs?.let { clockMs() < it } == true

    companion object {
        const val ROOM_TAIL_MS = 400L
    }
}
