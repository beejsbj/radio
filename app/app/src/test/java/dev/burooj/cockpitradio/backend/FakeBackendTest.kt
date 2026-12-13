package dev.burooj.cockpitradio.backend

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The fake has to behave like the plugin where other tests lean on it, or those tests prove nothing. */
class FakeBackendTest {
    @Test fun `dropping the connection really ends an open stream, and the next one replays what was published`() = runTest {
        val backend = FakeBackend.fromFixtures(stayOpen = true, withRecordedStream = false)
        val seen = mutableListOf<Long>()
        var ended = false
        backgroundScope.launch {
            backend.events("otto", StreamCursor(null, 0)).collect { seen += it.seq }
            ended = true
        }
        runCurrent()
        backend.botSays("otto", "m1", "Hi")
        runCurrent()
        assertFalse(ended)

        backend.dropConnection()
        runCurrent()

        assertTrue("the stream ended", ended)
        assertEquals(1, backend.streamRequests.size)

        // A new connection replays what the backend holds.
        val again = mutableListOf<ConversationEvent>()
        backgroundScope.launch { backend.events("otto", StreamCursor(null, 0)).collect { again += it } }
        runCurrent()
        assertTrue(again.any { it is ConversationEvent.BotText && it.messageId == "m1" })
    }
}
