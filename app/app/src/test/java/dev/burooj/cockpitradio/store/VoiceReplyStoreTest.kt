package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** T-224: which voice replies the store announces as live, and what it remembers as heard. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceReplyStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun storeOn(file: java.io.File, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) =
        ConversationStore(JdbcSqlDatabase(file), UnconfinedTestDispatcher(scheduler), clock = { "2026-12-13T10:00:00.000Z" })

    private fun voiceReply(seq: Long, id: String, complete: Boolean = true, at: String = "2026-12-13T10:00:05.000Z", kind: String = ContractCodec.VOICE_REPLY) =
        ConversationEvent.BotText(seq, "otto", id, "t1", "Two meetings.", complete, at, kind)

    @Test fun `a voice reply the stream finishes is announced as live, with its time, once`() = runTest {
        val store = storeOn(tmp.newFile("a.db"), testScheduler)
        val live = mutableListOf<LiveVoiceReply>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.liveVoiceReplies.toList(live) }

        store.apply(voiceReply(1, "r1", complete = false))
        store.apply(voiceReply(2, "r1"))
        store.apply(voiceReply(2, "r1")) // the same event again (a replay): the store skips it

        assertEquals(listOf(LiveVoiceReply("otto", "r1", "Two meetings.", "2026-12-13T10:00:05.000Z")), live)
        job.cancel()
    }

    @Test fun `a typed message's reply is never announced`() = runTest {
        val store = storeOn(tmp.newFile("a.db"), testScheduler)
        val live = mutableListOf<LiveVoiceReply>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.liveVoiceReplies.toList(live) }
        store.apply(voiceReply(1, "r1", kind = ContractCodec.TEXT))
        assertTrue(live.isEmpty())
    }

    @Test fun `replies that catch-up, history and scrolling back bring in are never announced as live`() = runTest {
        val store = storeOn(tmp.newFile("a.db"), testScheduler)
        val live = mutableListOf<LiveVoiceReply>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.liveVoiceReplies.toList(live) }
        val page = HistoryPage(
            "otto",
            listOf(HistoryMessage(1, "old1", false, "From last night.", true, "2026-12-12T21:00:00.000Z", ContractCodec.VOICE_REPLY)),
            nextBefore = null,
        )

        store.apply(page) // the page catch-up fetches
        store.apply(
            HistoryPage("otto", listOf(HistoryMessage(0, "old0", false, "Older still.", true, "2026-12-11T21:00:00.000Z", ContractCodec.VOICE_REPLY)), null),
            SyncState(),
        ) // the page scrolling back fetches

        assertTrue("no announcement for either", live.isEmpty())
        assertEquals(listOf("old0", "old1"), store.conversation("otto").first().messages.map { it.id })
    }

    @Test fun `a reply is heard once it is marked, and that survives a restart`() = runTest {
        val file = tmp.newFile("b.db")
        val store = storeOn(file, testScheduler)
        assertFalse(store.isHeard("otto", "r1"))
        store.markHeard("otto", "r1")
        store.markHeard("otto", "r1") // marking again is harmless
        assertTrue(store.isHeard("otto", "r1"))
        assertFalse("another reply is not", store.isHeard("otto", "r2"))
        assertFalse("another bot's reply with the same id is not", store.isHeard("rose", "r1"))

        assertTrue("after the app restarts", storeOn(file, testScheduler).isHeard("otto", "r1"))
    }

    @Test fun `opening a database from before voice replies creates the heard table and loses nothing`() = runTest {
        val file = tmp.newFile("old.db")
        val first = storeOn(file, testScheduler)
        first.apply(
            HistoryPage("otto", listOf(HistoryMessage(0, "keep1", false, "Kept.", true, "2026-12-11T21:00:00.000Z", dev.burooj.cockpitradio.backend.ContractCodec.TEXT)), null),
            SyncState(),
        )
        first.markHeard("otto", "x")
        // Take the table away, as a database written before this change has none.
        JdbcSqlDatabase(file).execute("DROP TABLE heard_reply")

        val reopened = storeOn(file, testScheduler)
        assertEquals("nothing was lost", listOf("keep1"), reopened.conversation("otto").first().messages.map { it.id })
        assertFalse(reopened.isHeard("otto", "x"))
        reopened.markHeard("otto", "y")
        assertTrue("and the new table works, across a restart", storeOn(file, testScheduler).isHeard("otto", "y"))
    }

    @Test fun `the heard list is kept to the newest replies of each bot, so it cannot grow without end`() = runTest {
        val store = storeOn(tmp.newFile("prune.db"), testScheduler)
        for (i in 1..ConversationStore.HEARD_PER_BOT + 20) store.markHeard("otto", "r$i")
        store.markHeard("rose", "only")

        assertFalse("the oldest are forgotten", store.isHeard("otto", "r1"))
        assertFalse(store.isHeard("otto", "r20"))
        assertTrue("the newest are kept", store.isHeard("otto", "r21"))
        assertTrue(store.isHeard("otto", "r${ConversationStore.HEARD_PER_BOT + 20}"))
        assertTrue("another bot's list is its own", store.isHeard("rose", "only"))
    }
}
