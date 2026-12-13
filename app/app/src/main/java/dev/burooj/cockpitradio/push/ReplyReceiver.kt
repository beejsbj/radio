package dev.burooj.cockpitradio.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Receives what Burooj typed in a notification's Reply box. Not exported: only the notification's own intent reaches it. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reply = InlineReply.from(intent) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val id = deliverInlineReply(context.applicationContext, reply)
                // The id (never the words) is what T-221's phone proof matches against the backend's history.
                Log.i(TAG, "Queued a reply to ${reply.botId} from its notification, client_message_id=$id")
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't queue a reply from a notification", e)
            } finally {
                pending?.finish()
            }
        }
    }

    private companion object {
        const val TAG = "CockpitRadioPush"
    }
}
