package dev.burooj.cockpitradio.push

/**
 * The conversation on screen right now, if any. A reply for it needs no notification: Burooj is
 * looking at it. Set by the view model when a conversation opens and when it closes (leaving the
 * screen, or the app going to the background).
 */
object VisibleConversation {
    @Volatile var botId: String? = null
}
