package dev.burooj.cockpitradio.store

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.HistoryMessage
import dev.burooj.cockpitradio.backend.HistoryPage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The bot list's line for each bot (T-269): the newest thing said, how much of the bot's side Burooj hasn't
 * read, and whether a card is waiting for him. All from the phone's copy, so the list opens offline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BotSummaryTest {
    @get:Rule val folder = TemporaryFolder()

    private val otto = Bot("otto", "Otto", null, null, null, isDefault = true)
    private val rose = Bot("rose", "Rose", null, null, null, isDefault = false)

    private fun TestScope.store() =
        ConversationStore(JdbcSqlDatabase(File(folder.root, "radio.db")), UnconfinedTestDispatcher(testScheduler), clock = { "2026-12-14T10:00:00.000Z" })

    private fun message(position: Long, id: String, fromBurooj: Boolean, text: String, at: String, kind: String = "text") =
        HistoryMessage(position, id, fromBurooj, text, complete = true, createdAt = at, kind = kind)

    @Test fun `each bot's newest line shows, and whether Burooj said it`() = runTest {
        val store = store()
        store.saveBots(listOf(otto, rose))
        store.apply(
            HistoryPage(
                "otto",
                listOf(
                    message(1, "m1", true, "what's on today?", "2026-12-14T09:00:00.000Z"),
                    message(2, "m2", false, "## Today\n\nTwo meetings and **a call**.", "2026-12-14T09:00:05.000Z"),
                ),
                null,
            ),
        )
        store.apply(HistoryPage("rose", listOf(message(1, "r1", true, "water the plants", "2026-12-14T08:00:00.000Z")), null))

        val summaries = store.summaries().first()

        assertEquals("Today", summaries.getValue("otto").lastLine)
        assertFalse(summaries.getValue("otto").lastFromBurooj)
        assertEquals("2026-12-14T09:00:05.000Z", summaries.getValue("otto").lastAt)
        assertEquals("water the plants", summaries.getValue("rose").lastLine)
        assertTrue(summaries.getValue("rose").lastFromBurooj)
    }

    @Test fun `what the bot says after Burooj last read the conversation is unread, until he opens it`() = runTest {
        val store = store()
        store.saveBots(listOf(otto))
        store.apply(HistoryPage("otto", listOf(message(1, "m1", false, "old news", "2026-12-14T08:00:00.000Z")), null))
        store.markRead("otto")
        assertEquals(0, store.summaries().first().getValue("otto").unread)

        store.apply(
            HistoryPage(
                "otto",
                listOf(
                    message(2, "m2", true, "and now?", "2026-12-14T09:00:00.000Z"),
                    message(3, "m3", false, "First thing.", "2026-12-14T09:00:01.000Z"),
                    message(4, "m4", false, "Second thing.", "2026-12-14T09:00:02.000Z"),
                ),
                null,
            ),
        )
        // Burooj's own message never counts; the bot's two replies do.
        assertEquals(2, store.summaries().first().getValue("otto").unread)

        store.markRead("otto")
        assertEquals(0, store.summaries().first().getValue("otto").unread)
    }

    @Test fun `a conversation the phone has never marked starts read, so a first start is not a wall of badges`() = runTest {
        val store = store()
        store.apply(HistoryPage("otto", listOf(message(1, "m1", false, "from before Radio knew the bot", "2026-12-14T08:00:00.000Z")), null))
        store.saveBots(listOf(otto))

        assertEquals(0, store.summaries().first().getValue("otto").unread)
    }

    @Test fun `an approval waiting for Burooj marks the bot as needing him, until it is answered`() = runTest {
        val store = store()
        store.saveBots(listOf(otto))
        store.apply(
            ConversationEvent.ApprovalRequested(
                seq = 1, botId = "otto", approvalId = "a1", turnId = "t1", text = "Run `ls`?", command = "ls",
                description = "list files", choices = listOf(CardChoice("once", "Allow once"), CardChoice("deny", "Deny")),
                at = "2026-12-14T09:00:00.000Z",
            ),
        )
        assertTrue(store.summaries().first().getValue("otto").needsYou)

        store.apply(ConversationEvent.ApprovalResolved(seq = 2, botId = "otto", approvalId = "a1", choice = "once", outcome = "answered", at = "2026-12-14T09:00:03.000Z"))
        assertFalse(store.summaries().first().getValue("otto").needsYou)
    }

    @Test fun `a conversation counts as synced only once a catch-up has answered, even an empty one`() = runTest {
        val store = store()
        assertFalse(store.conversation("rose").first().synced)

        store.apply(HistoryPage("rose", emptyList(), null), SyncState(atStart = true))

        assertTrue(store.conversation("rose").first().synced)
    }
}
