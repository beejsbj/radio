package dev.burooj.cockpitradio.push

import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dev.burooj.cockpitradio.MainActivity
import dev.burooj.cockpitradio.RadioGraph
import java.util.UUID

/** What the notification's Reply box was given: Burooj's [text] for [botId]. */
data class InlineReply(val botId: String, val text: String) {
    companion object {
        /** The reply in [intent] (the broadcast the Reply box sends), or null when it carries none. */
        fun from(intent: Intent): InlineReply? {
            val botId = intent.getStringExtra(MainActivity.EXTRA_BOT) ?: return null
            val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(ReplyNotifier.KEY_REPLY)?.toString()?.trim()
            return if (text.isNullOrEmpty()) null else InlineReply(botId, text)
        }
    }
}

/**
 * Puts a reply typed in a notification into the bot's conversation: it is queued like any message
 * Burooj sends, shown in the conversation at once, and handed to the background worker (T-228),
 * which delivers it with Radio closed. Then the notification shows what he said.
 */
suspend fun deliverInlineReply(context: Context, reply: InlineReply): String {
    val graph = RadioGraph.get(context)
    val clientMessageId = "c_" + UUID.randomUUID().toString().replace("-", "").take(16)
    graph.store.queueSend(reply.botId, reply.text, clientMessageId)
    graph.scheduler.schedule()
    val bot = graph.store.bots().firstOrNull { it.id == reply.botId }
    val faces = BotFaces(context)
    ReplyNotifier(context).showSentReply(
        reply.botId, bot?.name ?: reply.botId, faces.face(reply.botId, bot), reply.text,
    )
    return clientMessageId
}
