package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.StreamCursor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-230: the call's follow of a bot's stream keeps the cursor a reconnect sends. */
@OptIn(ExperimentalCoroutinesApi::class)
class BotStreamFollowerTest {
    private val bots = """{"contract":"v0","bots":[{"id":"otto","name":"Otto"}]}"""

    @Test fun `two drops in a row after a backend restart do not look like a second restart`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val seen = mutableListOf<ConversationEvent>()
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = { seen += it },
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        // An event in the first epoch, so the cursor has a seq to be stale with.
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        assertEquals(StreamCursor("e1", 101), follower.cursor)

        // The backend restarts; the stream reconnects and is told so, once.
        backend.restart("e2")
        advanceTimeBy(1_500); runCurrent()
        // And drops again before any event in the new epoch.
        backend.dropConnection()
        advanceTimeBy(2_500); runCurrent()
        backend.dropConnection()
        advanceTimeBy(5_000); runCurrent()

        val opened = seen.filterIsInstance<ConversationEvent.StreamOpened>()
        assertEquals(listOf(false, true, false, false), opened.map { it.restarted })
        job.cancel()
    }

    @Test fun `a restart moves the cursor to the new epoch at once`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {},
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        backend.restart("e2")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(StreamCursor("e2", 0), follower.cursor)
        job.cancel()
    }

    @Test fun `an ordinary drop resumes from the last seq of the same epoch`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {},
            onUnauthorized = {}, log = {})
        val job = launch { follower.run() }
        runCurrent()
        backend.botSays("otto", "m1", "hello")
        runCurrent()
        backend.dropConnection()
        advanceTimeBy(1_500); runCurrent()
        assertEquals(StreamCursor("e1", 101), backend.streamRequests.last())
        assertFalse(backend.streamRequests.isEmpty())
        job.cancel()
    }

    @Test fun `a follow that takes over starts from the cursor it was given, not from now`() = runTest {
        // T-354: a take-back's follow after the call ends resumes where the call's own stopped, so a turn.started that
        // came in between is not missed.
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follower = BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {},
            onUnauthorized = {}, log = {}, startAt = StreamCursor("e1", 101))
        assertEquals(StreamCursor("e1", 101), follower.cursor)
        val job = launch { follower.run() }
        runCurrent()
        assertEquals(StreamCursor("e1", 101), backend.streamRequests.first())
        job.cancel()
    }

    // T-354 round 1 (Opus and Sonnet on #54): a follow after the call's end is bounded. The stream stays open on its
    // heartbeat, so only closing the follow, or its own limit, ends it.

    private fun afterEnd(backend: FakeBackend, maxMs: Long = 65_000) = AfterEndFollow(
        BotStreamFollower(backend, "otto", isDone = { false }, onOpened = {}, onEvent = {}, onUnauthorized = {}, log = {}),
        maxMs,
    )

    @Test fun `a follow after the end stops when the watch closes it, though the stream stays open`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follow = afterEnd(backend)
        follow.start(this)
        runCurrent()
        assertTrue("it follows while the watch needs it", follow.active)
        follow.close()
        runCurrent()
        assertFalse("and ends with the watch, within the same moment", follow.active)
        coroutineContext.cancelChildren()
    }

    @Test fun `a follow after the end gives up at its limit even if the watch never closes it`() = runTest {
        val backend = FakeBackend(bots, recordedStream = null, stayOpen = true, epoch = "e1")
        val follow = afterEnd(backend, maxMs = 65_000)
        follow.start(this)
        advanceTimeBy(64_000); runCurrent()
        assertTrue("still following just before its limit", follow.active)
        advanceTimeBy(2_000); runCurrent()
        assertFalse("ended at its limit", follow.active)
        coroutineContext.cancelChildren()
    }
}
