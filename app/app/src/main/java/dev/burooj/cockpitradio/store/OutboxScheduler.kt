package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.botchat.BotChatSends

/**
 * Asks the system to deliver what is queued even if Radio is closed by then (T-228). The in-app
 * [OutboxRunner] only lives as long as the screen does; this is what carries a message the rest of
 * the way once Burooj has backed out.
 */
fun interface OutboxScheduler {
    fun schedule()

    companion object {
        /** For callers that have no system to ask (tests, previews). */
        val None = OutboxScheduler {}
    }
}

/**
 * Schedules a delivery only when something is waiting, in the Radio conversation or a Bot Chat (T-268), so
 * stopping the app with an empty queue costs nothing. The worker drains both.
 */
suspend fun OutboxScheduler.scheduleIfPending(store: ConversationStore, botChats: BotChatSends? = null) {
    if (store.botsWithPending().isNotEmpty() || botChats?.botsWithQueued().orEmpty().isNotEmpty()) schedule()
}
