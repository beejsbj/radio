package dev.burooj.cockpitradio

import android.content.Context
import android.util.Log
import dev.burooj.cockpitradio.attachments.AndroidAttachmentStager
import dev.burooj.cockpitradio.attachments.AttachmentFiles
import dev.burooj.cockpitradio.attachments.AttachmentImages
import dev.burooj.cockpitradio.attachments.AttachmentStager
import dev.burooj.cockpitradio.attachments.BackendAttachmentImages
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.botchat.BotChatOutbox
import dev.burooj.cockpitradio.botchat.BotChatSends
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.calling.FeedbackDelivery
import dev.burooj.cockpitradio.store.AndroidSqlDatabase
import dev.burooj.cockpitradio.store.ConversationStore
import dev.burooj.cockpitradio.store.Outbox
import dev.burooj.cockpitradio.store.OutboxScheduler
import dev.burooj.cockpitradio.store.SqlDatabase
import dev.burooj.cockpitradio.work.WorkManagerOutboxScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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
    /** Copies chosen and shared files into Radio's storage (T-223). */
    val stager: AttachmentStager = AttachmentStager.None,
    val images: AttachmentImages = AttachmentImages.None,
    /** Work that must finish even if the screen that started it goes away (T-238 F3); lives as long as the process. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Burooj's Bot Chat sends and their outbox (T-268); null where a graph has no Bot Chat (tests). */
    val botChatSends: BotChatSends? = null,
    val botChatOutbox: BotChatOutbox? = null,
    val feedback: FeedbackDelivery? = null,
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

        /**
         * Builds the graph on the calling thread. [openDatabase] and [scope] are seams for tests (T-279): the start-up
         * sweep below runs on [scope], and a test that holds it back (or only watches which thread [openDatabase] is
         * called on) is not at the mercy of how soon a background thread gets to it.
         */
        internal fun build(
            context: Context,
            openDatabase: (Context) -> SqlDatabase = { AndroidSqlDatabase.open(it) },
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ): RadioGraph {
            val vault = DeviceKeyVault(context)
            val backend = HermesBackend(BuildConfig.BACKEND_URL, deviceKey = vault::key, log = { Log.w("CockpitRadio", it) })
            // get() may run on the main thread (an activity, a receiver). Opening radio.db is disk work, so the
            // store opens it on its own worker thread when it is first used, not here (T-229).
            val store = ConversationStore.opening({ openDatabase(context) })
            val files = AttachmentFiles(java.io.File(context.filesDir, "outgoing"))
            val botChatSends = BotChatSends.opening({ AndroidSqlDatabase.open(context, "botchat.db") })
            val graph = RadioGraph(
                store, backend, Outbox(store, backend), WorkManagerOutboxScheduler(context),
                stager = AndroidAttachmentStager(context.contentResolver, files),
                images = BackendAttachmentImages(backend),
                scope = scope,
                botChatSends = botChatSends,
                botChatOutbox = BotChatOutbox(botChatSends, backend),
                feedback = FeedbackDelivery(context, scope),
            )
            // A file the phone holds that no queued message needs (a draft the process died on) is not kept. This is a
            // read like any other, so it is the store's own worker that opens the database for it, not this thread.
            graph.scope.launch { files.sweep(store.heldAttachmentPaths()) }
            graph.feedback?.resume()
            return graph
        }
    }
}
