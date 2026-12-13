package dev.burooj.cockpitradio

import android.content.Context
import android.util.Log
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.work.WorkManagerOutboxScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The pieces of Radio that must exist once per process, because the screen and the background
 * worker both use them: the phone's database, the backend client, and above all the one [Outbox],
 * whose lease is what keeps the in-app runner and the worker from delivering at the same time.
 */
class RadioGraph(
    val store: ConversationStore,
    val backend: Backend,
    val outbox: Outbox,
    val scheduler: OutboxScheduler,
    /** Work that must finish even if the screen that started it goes away (T-238 F3); lives as long as the process. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    companion object {
        @Volatile private var instance: RadioGraph? = null

        fun get(context: Context): RadioGraph = instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

        /** Replaces the process's graph; for tests. */
        fun install(graph: RadioGraph?) {
            instance = graph
        }

        private fun build(context: Context): RadioGraph {
            val vault = DeviceKeyVault(context)
            val backend = HermesBackend(BuildConfig.BACKEND_URL, deviceKey = vault::key, log = { Log.w("CockpitRadio", it) })
            // get() may run on the main thread (an activity, a receiver). Opening radio.db is disk work, so the
            // store opens it on its own worker thread when it is first used, not here (T-229).
            val store = ConversationStore.opening({ AndroidSqlDatabase.open(context) })
            return RadioGraph(store, backend, Outbox(store, backend), WorkManagerOutboxScheduler(context))
        }
    }
}
