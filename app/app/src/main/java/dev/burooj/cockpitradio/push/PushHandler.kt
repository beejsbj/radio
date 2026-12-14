package dev.burooj.cockpitradio.push

import android.content.Context
import android.util.Log
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.call.MessageKinds
import dev.burooj.cockpitradio.call.OutputRoute
import dev.burooj.cockpitradio.call.ReplyDelivery
import dev.burooj.cockpitradio.call.ReplyForm
import dev.burooj.cockpitradio.call.ReplyPlan
import dev.burooj.cockpitradio.voice.AudioRoutes
import dev.burooj.cockpitradio.voice.ReplyPlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** What Radio does with a push, whoever delivered it: [RadioPushService] in production, a debug receiver in tests on the phone. */
object PushHandler {
    private const val TAG = "CockpitRadioPush"
    private const val STORE_TIMEOUT_MS = 3_000L

    /** Where audio would come out right now; tests replace it. */
    @Volatile var route: (Context) -> OutputRoute = { AudioRoutes.current(it) }

    /** Starts speaking a reply from the background; false when Android refuses. Tests replace it. */
    @Volatile var startPlayback: (Context, PushPayload, String?) -> Boolean = { context, payload, name ->
        ReplyPlaybackService.start(context, payload.botId, name, payload.messageId, payload.text)
    }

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
        // A voice reply is spoken when a headset is connected or Burooj allowed the speaker; otherwise the
        // notification speaks it when tapped (T-224). A typed message's reply is only ever shown.
        val form = ReplyDelivery.formOfReply(if (payload.voice) MessageKinds.VOICE_REPLY else null)
        // A call has the audio (and the screen shows the call, not the conversation): the reply is a notification
        // only, with nothing to play on tap either, and waits in the conversation with its play button.
        val onCall = ReplyPlaybackService.callRunning()
        val plan = if (onCall && form == ReplyForm.Voice) ReplyPlan.ShowOnly else ReplyDelivery.plan(form, route(context), conversationOpen = false)
        // Whether it is spoken or only announced, the phone deals with this reply: coming back to the screen, or a
        // restart, must never speak it by itself later. Remembered first, so no moment exists in which it is playing
        // and the open screen could start it again.
        if (form == ReplyForm.Voice) {
            runBlocking(Dispatchers.IO) { withTimeoutOrNull(STORE_TIMEOUT_MS) { graph.store.markHeard(payload.botId, payload.messageId) } }
        }
        // Android may refuse to start a service from here; the notification then plays it on tap instead.
        val playing = plan == ReplyPlan.AutoPlay && startPlayback(context, payload, bot?.name)
        val playOnTap = plan == ReplyPlan.Notify || (plan == ReplyPlan.AutoPlay && !playing)
        notifier.showReply(payload, bot, faces.face(payload.botId, bot), playOnTap = playOnTap)
        Log.i(TAG, "Showed a reply from ${payload.botId}")
        val needsFace = bot != null && bot.faceUrl != null && !faces.hasPicture(bot.id)
        if (needsFace || payload.truncated) {
            PushFollowUpWork.schedule(context, payload.botId, payload.messageId.takeIf { payload.truncated }, needsFace)
        }
        return true
    }
}
