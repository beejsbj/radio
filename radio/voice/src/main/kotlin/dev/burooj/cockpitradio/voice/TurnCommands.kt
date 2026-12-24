package dev.burooj.cockpitradio.voice

/**
 * "Send now" and "hold on", said while talking to Radio.
 *
 * They only count said by themselves, with a pause on both sides. Then it's safe to take them out of his words: losing
 * words he meant is worse than missing a command.
 */
object TurnCommands {
    enum class Kind {
        /** Don't wait to see whether more is coming. */
        SEND_NOW,

        /** Keep the turn open while he thinks. */
        HOLD_ON,
    }

    /** @property text his words so far, without the command. */
    data class Found(
        val kind: Kind,
        val text: String,
    )

    private val SEND = setOf("send now", "send it now", "okay send now", "ok send now")
    private val HOLD = setOf("hold on", "hang on", "hold on a second", "hold on a minute", "hang on a second", "hang on a minute")

    /** Looks at the [stretch] between two pauses, coming after what he said [before] in the same turn. */
    fun find(
        before: String,
        stretch: String,
    ): Found? {
        // "Tell her to ... hold on" is a sentence with a pause in it.
        if (TurnEndDecider.looksUnfinished(before) && !before.trimEnd().endsWith(",")) return null
        return when (OverlapClassifier.plain(stretch)) {
            // With nothing to send, it must be something else.
            in SEND -> if (before.isBlank()) null else Found(Kind.SEND_NOW, before)
            in HOLD -> Found(Kind.HOLD_ON, before)
            else -> null
        }
    }
}
