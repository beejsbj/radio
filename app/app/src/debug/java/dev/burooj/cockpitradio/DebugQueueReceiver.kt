package dev.burooj.cockpitradio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Debug builds only (T-228's phone proof): queue a message the way the send box does, and hand it
 * to the background worker, with no screen. It makes "type a message, then back out of Radio"
 * possible over `am broadcast` while the phone is locked.
 *
 *     adb shell am broadcast -n dev.burooj.cockpitradio/.DebugQueueReceiver \
 *       -a dev.burooj.cockpitradio.action.QUEUE --es bot otto --es text "hello"
 *
 * The receiver is exported only in the debug manifest and requires the DUMP permission, which the
 * shell and the system hold and no ordinary app does.
 */
class DebugQueueReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val bot = intent.getStringExtra("bot") ?: return
        val text = intent.getStringExtra("text")?.trim().orEmpty()
        if (text.isEmpty()) return
        val id = intent.getStringExtra("id") ?: ("c_" + UUID.randomUUID().toString().replace("-", "").take(16))
        val pending = goAsync()
        val graph = RadioGraph.get(context)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                graph.store.queueSend(bot, text, id)
                graph.scheduler.schedule()
                Log.i("CockpitRadioDebug", "Queued $id for $bot and asked the system to deliver it")
            } finally {
                pending.finish()
            }
        }
    }
}
