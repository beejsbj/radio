package dev.burooj.cockpitradio.push

import android.content.Context
import android.util.Log
import dev.burooj.cockpitradio.RadioGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** What Radio does with a push, whoever delivered it: [RadioPushService] in production, a debug receiver in tests on the phone. */
object PushHandler {
    private const val TAG = "CockpitRadioPush"
    private const val STORE_TIMEOUT_MS = 3_000L

    /**
     * Shows the reply [content] describes. False when it isn't a reply, its conversation is already
     * on screen, or it did not decrypt (a push in the clear, or for another key, is never believed).
     */
    fun handle(context: Context, content: ByteArray, decrypted: Boolean = true): Boolean {
        if (!decrypted) {
            Log.w(TAG, "Ignored a push that did not decrypt")
            return false
        }
        // shortcut: no de-dupe by message_id on arrival; ntfy delivers once, and a redelivery would add the message twice to the notification. Upgrade if seen.
        val payload = PushPayload.parse(content) ?: run {
            Log.i(TAG, "Ignored a push that is not a reply")
            return false
        }
        if (VisibleConversation.botId == payload.botId) {
            Log.i(TAG, "A reply from ${payload.botId} while its conversation is open: no notification")
            return false
        }
        // Drawing the notification is quick (the phone's copy of the bot list, a cached face), so
        // it happens before this returns. A missing picture, or the rest of a reply too long for
        // a push, needs the network, so a background job (which outlives this call) follows.
        val graph = RadioGraph.get(context)
        val bot = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(STORE_TIMEOUT_MS) { graph.store.bots().firstOrNull { it.id == payload.botId } }
        }
        val faces = BotFaces(context)
        val notifier = ReplyNotifier(context)
        notifier.showReply(payload, bot, faces.face(payload.botId, bot))
        Log.i(TAG, "Showed a reply from ${payload.botId}")
        val needsFace = bot != null && bot.faceUrl != null && !faces.hasPicture(bot.id)
        if (needsFace || payload.truncated) {
            PushFollowUpWork.schedule(context, payload.botId, payload.messageId.takeIf { payload.truncated }, needsFace)
        }
        return true
    }
}
