package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.FeedbackCodec
import dev.burooj.cockpitradio.backend.FeedbackQueueCodec
import dev.burooj.cockpitradio.backend.FeedbackQueueCodec.Stored
import dev.burooj.cockpitradio.backend.FeedbackRecord
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FeltOffMark
import dev.burooj.cockpitradio.call.MarkMoment
import dev.burooj.cockpitradio.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * T-394: the feedback outbox, with synthetic records only (made-up ids, settings and words that stand for
 * nothing anyone said), a fake backend, and virtual time. Time is moved with `pass`: while a record is
 * pending the outbox waits for it, up to a day, so `advanceUntilIdle` would run that whole day.
 * "The process dies" is cancelling the scope the outbox sends in; a new process is a new outbox on the same directory.
 */
class FeedbackOutboxTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val base = 1_797_800_000_000L // 2026-12-20T20:53:20Z, wall clock at the start of every test
    private val minute = 60_000L
    private val hour = 60 * minute
    private val at = "2026-12-20T20:53:31.750Z"
    private val settings = mapOf<String, Any?>("hands_free" to true, "end_of_turn" to "pause", "pause_ms" to 900L, "voice_engine" to "supertonic", "barge_in" to "duck_then_judge")
    private val synthetic = "SYNTHETIC-WORDS-NOBODY-SAID"

    private fun marker(id: String = "fb_m1", about: Boolean = true, transcript: List<FeedbackRecord.Marker.Line> = emptyList()) =
        FeedbackRecord.Marker(
            id, "c_test", "otto", at, settings, 11_750L, transcript,
            if (about) FeedbackRecord.Marker.About("c_test-turn-1", "playing", "direct", "bluetooth", true) else null,
        )

    private fun tap(id: String = "fb_t1", good: Boolean = true) = FeedbackRecord.Tap(id, "c_test", "otto", at, settings, good)

    private fun timings(id: String = "fb_x1") = FeedbackRecord.Timings(
        id, "c_test", "otto", at, settings,
        listOf(FeedbackRecord.Timings.Turn("c_test-turn-1", "otto", 2_000, 2_550, 2_550, 4_070, 550, 2_070, "spoken")),
    )

    private fun status(id: String, kind: FeedbackKind, state: FeedbackState) = FeedbackStatus(id, kind, state)

    /** The backend the app talks to: [inner] keeps what it is sent, once per record id, like the plugin. */
    private class Link(val inner: FakeBackend) : Backend by inner {
        val attempts = mutableListOf<FeedbackRecord>()

        /** The next this many sends are kept by the intake, but their answers are lost on the way back. */
        var loseAnswers = 0

        /** Every send is refused with this. */
        var refuse: Exception? = null

        /** Looks at each send first, and may throw. */
        var onSend: ((FeedbackRecord) -> Unit)? = null

        override suspend fun sendFeedback(record: FeedbackRecord) {
            attempts += record
            onSend?.invoke(record)
            refuse?.let { throw it }
            inner.sendFeedback(record)
            if (loseAnswers > 0) {
                loseAnswers--
                throw BackendException.BadAnswer(IOException("the answer was cut off"))
            }
        }
    }

    private fun link() = Link(FakeBackend(Fixtures.read("bots.json"), null))

    private fun pairingDir() = File(folder.root, "feedback-outbox/pairing-1")

    private fun TestScope.process() = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())

    private fun TestScope.outbox(
        link: Backend,
        scope: CoroutineScope = backgroundScope,
        dir: File = pairingDir(),
        maxPending: Int = FeedbackOutbox.MAX_PENDING,
        maxStatuses: Int = FeedbackOutbox.MAX_STATUSES,
    ) = FeedbackOutbox(
        dir, link, scope,
        clock = { base + testScheduler.currentTime },
        io = EmptyCoroutineContext,
        maxPending = maxPending,
        maxStatuses = maxStatuses,
    )

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun filesIn(dir: File = pairingDir()) = dir.listFiles()?.map { it.name }?.sorted() ?: emptyList()

    private fun onDisk(dir: File = pairingDir()) = dir.listFiles()?.joinToString("\n") { it.readText() } ?: ""

    @Test
    fun `a mark made online is received and only a few bytes of status stay on disk`() = runTest {
        val link = link()
        val box = outbox(link)

        assertEquals(Enqueued.Saved, box.enqueue(marker()))
        assertEquals("on disk before enqueue returned", listOf("fb_m1.json"), filesIn())
        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Pending)), box.statuses.value)

        runCurrent()

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Received)), box.statuses.value)
        assertEquals(listOf("fb_m1"), link.inner.feedback.map { it.recordId })
        val left = onDisk()
        assertTrue(left, left.contains("\"received\""))
        for (gone in listOf("settings", "pause_ms", "c_test", "otto", "transcript", "\"text\"", "11750")) assertFalse("$gone at rest: $left", left.contains(gone))
    }

    @Test
    fun `timings leave nothing behind and never cover the status of a mark`() = runTest {
        val link = link()
        val box = outbox(link)
        box.enqueue(marker())
        runCurrent()
        val received = listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Received))
        assertEquals(received, box.statuses.value)

        assertEquals(Enqueued.Saved, box.enqueue(timings()))
        assertEquals("a pending timings record is no status", received, box.statuses.value)
        runCurrent()

        assertEquals(received, box.statuses.value)
        assertEquals(listOf("fb_m1", "fb_x1"), link.inner.feedback.map { it.recordId })
        assertEquals("the timings record's metadata is gone, the mark's status stays", listOf("fb_m1.json"), filesIn())
    }

    @Test
    fun `a mark made offline survives a disconnection of several minutes and is received once`() = runTest {
        val link = link()
        link.inner.reachable = false
        val box = outbox(link)

        box.enqueue(marker())
        runCurrent()
        assertEquals(1, link.attempts.size)
        pass(5 * minute)

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Pending)), box.statuses.value)
        assertEquals("tried again at 2 s, 12 s, 42 s, 102 s and 222 s, each wait longer", 6, link.attempts.size)
        assertTrue(link.inner.feedback.isEmpty())

        link.inner.reachable = true
        pass(5 * minute)

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Received)), box.statuses.value)
        assertEquals(1, link.inner.feedback.size)
    }

    @Test
    fun `retryNow sends at once after a long outage, without waiting for the next delay`() = runTest {
        val link = link()
        link.inner.reachable = false
        val box = outbox(link)
        box.enqueue(marker())
        runCurrent()
        pass(10 * minute)
        val before = link.attempts.size
        link.inner.reachable = true

        box.retryNow()
        runCurrent()

        assertEquals(FeedbackState.Received, box.statuses.value.single().state)
        assertEquals(before + 1, link.attempts.size)
    }

    @Test
    fun `a record made while offline is sent after the process restarts, once and in order`() = runTest {
        val link = link()
        link.inner.reachable = false
        val first = process()
        val before = outbox(link, first)
        // Queued in this order, which is not the alphabetical one.
        before.enqueue(timings("fb_z_timings"))
        before.enqueue(marker("fb_m_marker"))
        before.enqueue(tap("fb_a_tap"))
        runCurrent()
        pass(2 * minute)
        first.cancel() // the process dies, the network still down
        link.attempts.clear()
        link.inner.reachable = true

        val after = outbox(link, process())
        assertEquals(
            "back at construction, before anything is sent; timings is no status",
            listOf(
                status("fb_m_marker", FeedbackKind.Marker, FeedbackState.Pending),
                status("fb_a_tap", FeedbackKind.Tap, FeedbackState.Pending),
            ),
            after.statuses.value,
        )
        runCurrent()

        assertEquals(listOf("fb_z_timings", "fb_m_marker", "fb_a_tap"), link.inner.feedback.map { it.recordId })
        assertEquals(listOf("fb_z_timings", "fb_m_marker", "fb_a_tap"), link.attempts.map { it.recordId })
        assertEquals(listOf(FeedbackState.Received, FeedbackState.Received), after.statuses.value.map { it.state })
        assertEquals(listOf("fb_a_tap.json", "fb_m_marker.json"), filesIn())
    }

    @Test
    fun `a received status survives a restart and nothing is sent again`() = runTest {
        val link = link()
        val first = process()
        val before = outbox(link, first)
        before.enqueue(tap(good = false))
        runCurrent()
        first.cancel()
        link.attempts.clear()

        val after = outbox(link, process())
        runCurrent()

        assertEquals(listOf(status("fb_t1", FeedbackKind.Tap, FeedbackState.Received)), after.statuses.value)
        assertTrue(link.attempts.isEmpty())
    }

    @Test
    fun `a lost answer is sent again with the same id and the intake keeps one record`() = runTest {
        val link = link()
        link.loseAnswers = 1
        val box = outbox(link)

        box.enqueue(marker())
        runCurrent()
        assertEquals("sent, kept by the intake, answer lost: not claimed as received", FeedbackState.Pending, box.statuses.value.single().state)
        assertEquals(1, link.inner.feedback.size)

        pass(3_000)

        assertEquals(FeedbackState.Received, box.statuses.value.single().state)
        assertEquals(listOf("fb_m1", "fb_m1"), link.attempts.map { it.recordId })
        assertEquals(1, link.inner.feedback.size)
    }

    @Test
    fun `a lost answer followed by the process dying still ends in one record`() = runTest {
        val link = link()
        link.loseAnswers = 1
        val first = process()
        val before = outbox(link, first)
        before.enqueue(marker())
        runCurrent()
        first.cancel()

        val after = outbox(link, process())
        assertEquals(FeedbackState.Pending, after.statuses.value.single().state)
        runCurrent()

        assertEquals(FeedbackState.Received, after.statuses.value.single().state)
        assertEquals(1, link.inner.feedback.size)
    }

    @Test
    fun `a record not received within a day is let go, its metadata deleted and its status Failed`() = runTest {
        val link = link()
        link.inner.reachable = false
        val box = outbox(link)
        box.enqueue(marker())
        box.enqueue(timings())
        runCurrent()
        pass(24 * hour - minute)

        assertEquals(FeedbackState.Pending, box.statuses.value.single().state)
        assertEquals(listOf("fb_m1.json", "fb_x1.json"), filesIn())

        pass(2 * minute)

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Failed)), box.statuses.value)
        assertEquals("the timings record is gone, the mark is a status", listOf("fb_m1.json"), filesIn())
        val left = onDisk()
        assertTrue(left, left.contains("\"failed\""))
        for (gone in listOf("settings", "pause_ms", "c_test", "transcript")) assertFalse("$gone at rest: $left", left.contains(gone))

        // The status itself lasts a day, and goes the next time the outbox does anything.
        pass(24 * hour)
        box.retryNow()
        assertTrue(box.statuses.value.isEmpty())
        assertTrue(filesIn().isEmpty())
    }

    @Test
    fun resumeAtExpiryWaitsForTheActiveReceiptWithoutAnotherAttempt() = runTest {
        for (loseReceipt in listOf(false, true)) {
            val link = link()
            var now = base
            val dir = folder.newFolder()
            val box = FeedbackOutbox(dir, link, backgroundScope, clock = { now }, io = EmptyCoroutineContext)
            link.loseAnswers = if (loseReceipt) 1 else 0
            link.onSend = {
                now += FeedbackOutbox.MAX_AGE_MS
                box.retryNow()
                assertEquals(FeedbackState.Pending, box.statuses.value.single().state)
            }
            box.enqueue(marker())
            runCurrent()
            val expected = if (loseReceipt) FeedbackState.Failed else FeedbackState.Received
            assertEquals(expected, box.statuses.value.single().state)
            assertFalse(onDisk(dir).contains("settings"))
            box.retryNow()
            runCurrent()
            assertEquals(1, link.attempts.size)
        }
    }

    @Test
    fun `a record a day old when the process starts is never sent`() = runTest {
        val link = link()
        link.inner.reachable = false
        val first = process()
        val before = outbox(link, first)
        before.enqueue(marker())
        before.enqueue(timings())
        runCurrent()
        first.cancel()
        advanceTimeBy(25 * hour) // nothing is running
        link.inner.reachable = true
        link.attempts.clear()

        val after = outbox(link, process())
        runCurrent()

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Failed)), after.statuses.value)
        assertTrue("never sent after a day", link.attempts.isEmpty())
        assertEquals(listOf("fb_m1.json"), filesIn())
    }

    @Test
    fun `a refusal that can't change is Failed at once, with its metadata gone`() = runTest {
        val link = link()
        link.refuse = BackendException.Http(413, "too large")
        val box = outbox(link)

        box.enqueue(tap())
        runCurrent()
        pass(10 * minute)

        assertEquals(listOf(status("fb_t1", FeedbackKind.Tap, FeedbackState.Failed)), box.statuses.value)
        assertEquals("not tried again", 1, link.attempts.size)
        assertFalse(onDisk().contains("settings"))
    }

    @Test
    fun `a server error is tried again, each wait longer, and stays pending`() = runTest {
        val link = link()
        link.refuse = BackendException.Http(503, "busy")
        val box = outbox(link)

        box.enqueue(tap())
        runCurrent()
        pass(minute)

        assertEquals(FeedbackState.Pending, box.statuses.value.single().state)
        assertEquals("at 0 s, 2 s, 12 s and 42 s", 4, link.attempts.size)
    }

    @Test
    fun `an intake from before T-310 gets the T-214 shape, at once, and the outbox remembers across a restart`() = runTest {
        val link = link()
        link.onSend = { record ->
            if (record is FeedbackRecord.Marker && record.about != null) {
                link.inner.reachable = false // and then the network goes, so the T-214 send has to wait
                throw BackendException.Http(400, "the record names fields the contract doesn't name: during")
            }
        }
        val first = process()
        val before = outbox(link, first)
        before.enqueue(marker())
        runCurrent()

        assertEquals("the T-310 shape, refused, then the T-214 shape at once", listOf(true, false), link.attempts.map { (it as FeedbackRecord.Marker).about != null })
        assertEquals(FeedbackState.Pending, before.statuses.value.single().state)
        assertTrue(onDisk().contains("\"legacy\":true"))
        first.cancel()
        link.onSend = null
        link.inner.reachable = true
        link.attempts.clear()

        val after = outbox(link, process())
        runCurrent()

        assertEquals("not asked with the T-310 shape again", listOf(false), link.attempts.map { (it as FeedbackRecord.Marker).about != null })
        assertEquals(FeedbackState.Received, after.statuses.value.single().state)
        assertNull((link.inner.feedback.single() as FeedbackRecord.Marker).about)
    }

    @Test
    fun failedLegacyAndStatusWritesStillRemoveTheOriginalMarker() = runTest {
        val link = link()
        val box = outbox(link)
        box.enqueue(marker())
        val file = File(pairingDir(), "fb_m1.json")
        assertTrue(file.isFile)
        // Block every atomic write, including cleanup's retry, but let the old file be deleted.
        val tmp = File(pairingDir(), "fb_m1.tmp")
        assertTrue(tmp.mkdir())
        File(tmp, "block").writeText("")
        link.onSend = {
            if ((it as FeedbackRecord.Marker).about != null)
                throw BackendException.Http(400, "fields the contract doesn't name")
        }
        runCurrent()
        assertEquals(2, link.attempts.size)
        assertNull((link.inner.feedback.single() as FeedbackRecord.Marker).about)
        assertEquals(FeedbackState.Received, box.statuses.value.single().state)
        assertFalse("the original metadata must not be retried on restart", file.exists())
    }

    @Test
    fun `any other 400 is not hidden by the T-214 fallback`() = runTest {
        val link = link()
        link.refuse = BackendException.Http(400, "settings.pause_ms must be a number")
        val box = outbox(link)
        box.enqueue(marker())
        runCurrent()

        assertEquals(FeedbackState.Failed, box.statuses.value.single().state)
        assertEquals(1, link.attempts.size)
    }

    @Test
    fun `a failure nobody named is tried a few times and then given up`() = runTest {
        val link = link()
        link.refuse = IllegalStateException("the answer did not match the record")
        val box = outbox(link)

        box.enqueue(marker())
        runCurrent()
        pass(10 * minute)

        assertEquals(FeedbackOutbox.MAX_UNEXPLAINED, link.attempts.size)
        assertEquals(FeedbackState.Failed, box.statuses.value.single().state)
    }

    @Test
    fun `a marker with any words is refused, and nothing reaches the disk or the backend`() = runTest {
        val link = link()
        val box = outbox(link)
        val line = FeedbackRecord.Marker.Line(1_000, "burooj", null, synthetic)

        assertEquals(Enqueued.Refused, box.enqueue(marker(transcript = listOf(line))))
        assertEquals(Enqueued.Refused, box.enqueue(marker(transcript = listOf(line.copy(text = "")))))
        runCurrent()

        assertTrue(box.statuses.value.isEmpty())
        assertTrue(filesIn().isEmpty())
        assertTrue(link.attempts.isEmpty())
    }

    @Test
    fun `fields that are free text are refused`() = runTest {
        val box = outbox(link())
        val about = FeedbackRecord.Marker.About("c_test-turn-1", "playing", "direct", "bluetooth", true)

        assertEquals(Enqueued.Refused, box.enqueue(marker().copy(botId = synthetic.lowercase().replace("-", " "))))
        assertEquals(Enqueued.Refused, box.enqueue(marker().copy(settings = settings + ("end_of_turn" to "$synthetic said hello"))))
        assertEquals(Enqueued.Refused, box.enqueue(marker().copy(about = about.copy(route = "in $synthetic"))))
        assertEquals(Enqueued.Refused, box.enqueue(tap().copy(at = "a while ago")))
        assertEquals(Enqueued.Refused, box.enqueue(tap(id = "../escape")))
        assertEquals(Enqueued.Refused, box.enqueue(timings().copy(turns = timings().turns.map { it.copy(outcome = synthetic) })))

        assertTrue(filesIn().isEmpty())
        assertTrue(box.statuses.value.isEmpty())
    }

    @Test
    fun `a record over the intake's size is refused`() = runTest {
        val box = outbox(link())
        val turn = timings().turns.single()
        assertEquals(Enqueued.Refused, box.enqueue(timings().copy(turns = List(FeedbackQueueCodec.MAX_TURNS) { turn.copy(turnId = "c_test-turn-$it") })))
        assertEquals("a record the intake would take", Enqueued.Saved, box.enqueue(timings("fb_x2").copy(turns = List(20) { turn.copy(turnId = "c_test-turn-$it") })))
    }

    @Test
    fun `damaged entries are deleted and the rest are kept, with no words left at rest`() = runTest {
        val link = link()
        link.inner.reachable = false
        val first = process()
        val before = outbox(link, first)
        before.enqueue(marker())
        runCurrent()
        first.cancel()
        val dir = pairingDir()
        File(dir, "fb_junk.json").writeText("not json {")
        File(dir, "fb_empty.json").writeText("")
        File(dir, "fb_half.tmp").writeText("{\"v\":1")
        File(dir, "fb_huge.json").writeText("x".repeat(FeedbackQueueCodec.MAX_ENTRY_BYTES + 1))
        File(dir, "notes.txt").writeText("not ours")
        // A good entry under another record's name.
        File(dir, "fb_misnamed.json").writeText(FeedbackQueueCodec.encode(Stored.Pending(marker("fb_other"), base, false)))
        // An entry with a transcript in it, as no version of the outbox writes.
        val wire = dev.burooj.cockpitradio.backend.FeedbackCodec.encode(marker("fb_words", transcript = listOf(FeedbackRecord.Marker.Line(1_000, "burooj", null, synthetic))))
        File(dir, "fb_words.json").writeText("""{"v":1,"state":"pending","queued_at":$base,"legacy":false,"record":$wire}""")
        link.inner.reachable = true

        val after = outbox(link, process())

        assertEquals(listOf(status("fb_m1", FeedbackKind.Marker, FeedbackState.Pending)), after.statuses.value)
        assertEquals(listOf("fb_m1.json", "notes.txt"), filesIn())
        assertFalse("words left at rest", onDisk().contains(synthetic))
        runCurrent()
        assertEquals(FeedbackState.Received, after.statuses.value.single().state)
        assertEquals(listOf("fb_m1"), link.inner.feedback.map { it.recordId })
    }

    @Test
    fun `a disk that refuses leaves the record in memory, sent, and written once the disk takes it`() = runTest {
        val link = link()
        link.inner.reachable = false
        val blocked = folder.newFile("blocked") // a file where the directory should be
        val box = outbox(link, dir = blocked)

        assertEquals(Enqueued.KeptInMemory, box.enqueue(marker()))
        runCurrent()
        assertEquals(1, link.attempts.size)
        assertEquals(FeedbackState.Pending, box.statuses.value.single().state)

        assertTrue(blocked.delete())
        box.retryNow()
        assertEquals("written now that the disk allows", listOf("fb_m1.json"), filesIn(blocked))

        link.inner.reachable = true
        box.retryNow()
        runCurrent()
        assertEquals(FeedbackState.Received, box.statuses.value.single().state)
        assertEquals(1, link.inner.feedback.size)
    }

    @Test
    fun `a disk that never works still sends and reports truthfully`() = runTest {
        val link = link()
        val box = outbox(link, dir = folder.newFile("blocked"))

        assertEquals(Enqueued.KeptInMemory, box.enqueue(tap()))
        runCurrent()

        assertEquals(listOf(status("fb_t1", FeedbackKind.Tap, FeedbackState.Received)), box.statuses.value)
        assertEquals(1, link.inner.feedback.size)
    }

    @Test
    fun `an outage stops every record at once, and the oldest goes first when it ends`() = runTest {
        val link = link()
        link.inner.reachable = false
        val box = outbox(link)
        box.enqueue(marker("fb_c"))
        box.enqueue(tap("fb_b"))
        box.enqueue(timings("fb_a"))
        runCurrent()
        assertEquals("one try for the whole queue, not one each", 1, link.attempts.size)

        link.inner.reachable = true
        box.retryNow()
        runCurrent()

        assertEquals(listOf("fb_c", "fb_b", "fb_a"), link.inner.feedback.map { it.recordId })
    }

    @Test
    fun `a record the backend keeps failing on does not hold up the ones behind it`() = runTest {
        val link = link()
        link.onSend = { if (it.recordId == "fb_a") throw BackendException.Http(503, "busy") }
        val box = outbox(link)

        box.enqueue(marker("fb_a"))
        box.enqueue(marker("fb_b"))
        runCurrent()

        assertEquals(
            listOf(
                status("fb_a", FeedbackKind.Marker, FeedbackState.Pending),
                status("fb_b", FeedbackKind.Marker, FeedbackState.Received),
            ),
            box.statuses.value,
        )
        assertEquals(listOf("fb_b"), link.inner.feedback.map { it.recordId })
    }

    @Test
    fun `the same record id twice is one record, also after it was received`() = runTest {
        val link = link()
        val box = outbox(link)

        assertEquals(Enqueued.Saved, box.enqueue(marker()))
        assertEquals(Enqueued.AlreadyHere, box.enqueue(marker()))
        runCurrent()
        assertEquals(Enqueued.AlreadyHere, box.enqueue(marker()))
        runCurrent()

        assertEquals(1, link.attempts.size)
        assertEquals(1, box.statuses.value.size)
    }

    @Test
    fun `at the limit a timings record gives way to a mark, and a mark is refused room only when nothing can`() = runTest {
        val link = link()
        link.inner.reachable = false
        val box = outbox(link, maxPending = 3)
        assertEquals(Enqueued.Saved, box.enqueue(timings("fb_x")))
        assertEquals(Enqueued.Saved, box.enqueue(marker("fb_m1")))
        assertEquals(Enqueued.Saved, box.enqueue(marker("fb_m2")))

        assertEquals(Enqueued.Saved, box.enqueue(marker("fb_m3")))
        assertEquals(listOf("fb_m1.json", "fb_m2.json", "fb_m3.json"), filesIn())

        assertEquals(Enqueued.Full, box.enqueue(marker("fb_m4")))
        assertEquals(listOf("fb_m1.json", "fb_m2.json", "fb_m3.json", "fb_m4.json"), filesIn())
        assertEquals(status("fb_m4", FeedbackKind.Marker, FeedbackState.Failed), box.statuses.value.last())
        assertTrue(box.statuses.value.take(3).all { it.state == FeedbackState.Pending })
    }

    @Test
    fun `only the newest statuses are kept`() = runTest {
        val link = link()
        val box = outbox(link, maxStatuses = 2)
        box.enqueue(marker("fb_m1"))
        box.enqueue(marker("fb_m2"))
        box.enqueue(tap("fb_t3"))
        runCurrent()

        assertEquals(listOf("fb_m2", "fb_t3"), box.statuses.value.map { it.recordId })
        assertEquals(listOf("fb_m2.json", "fb_t3.json"), filesIn())
        assertEquals(3, link.inner.feedback.size)
    }

    @Test fun aTemporarilyUnavailableKeyDoesNotLoseTheMark() = runTest {
        val link = link()
        link.refuse = BackendException.NoKey()
        val box = outbox(link)
        box.enqueue(marker())
        pass(70_000)
        assertEquals(FeedbackState.Pending, box.statuses.value.single().state)
        link.refuse = null
        box.retryNow()
        runCurrent()
        assertEquals(FeedbackState.Received, box.statuses.value.single().state)
    }

    @Test fun complaintAndPositiveTapKeepTheirIdsAcrossAnOutageLostAnswersAndRestart() = runTest {
        val logs = mutableListOf<String>()
        val network = link()
        fun open(scope: CoroutineScope) = FeedbackOutbox(pairingDir(), network, scope,
            clock = { base + testScheduler.currentTime }, io = EmptyCoroutineContext, log = { logs += it })
        val first = process()
        val before = open(first)
        network.inner.reachable = false
        val modes = listOf(CallMode.Direct, CallMode.Live)
        for (mode in modes) {
            val id = "c_${mode.name}"
            val feel = CallFeedback(id, VoiceEngine.Kokoro, base) { "fb_mark_${mode.name}" }
            val mark = feel.marker(FeltOffMark(7_550, "otto", CallSettings(handsFree = true),
                "$id-turn-1", MarkMoment.Playing, mode, interruption = true, saidAt = 6_000, verified = true))
            assertTrue(mark.transcript.isEmpty())
            assertEquals(Enqueued.Saved, before.enqueue(mark))
            assertEquals(Enqueued.AlreadyHere, before.enqueue(mark))
            val tap = FeedbackRecord.Tap("fb_tap_${mode.name}", id, "otto", at, mark.settings, true)
            assertEquals(Enqueued.Saved, before.enqueue(tap))
        }
        pass(2 * minute)
        assertTrue(before.statuses.value.all { it.state == FeedbackState.Pending })
        val disk = onDisk()
        assertTrue(disk.contains("7550") && disk.contains("hands_free"))
        assertFalse(disk.contains("transcript") || disk.contains("cutting") || disk.contains("audio"))
        network.inner.reachable = true
        network.loseAnswers = 4
        before.retryNow()
        runCurrent()
        assertEquals(4, network.inner.feedback.size)
        assertEquals(List(4) { FeedbackState.Pending }, before.statuses.value.map { it.state })
        first.cancel()

        val second = process()
        val after = open(second)
        runCurrent()
        assertEquals(List(4) { FeedbackState.Received }, after.statuses.value.map { it.state })
        assertEquals(4, network.inner.feedback.map { it.recordId }.distinct().size)
        assertEquals(4, network.inner.feedback.size)
        val payloads = network.attempts.filterIsInstance<FeedbackRecord.Marker>().map { FeedbackCodec.encode(it) }
        assertTrue(payloads.size >= 4)
        assertTrue(payloads.all { it.contains("\"transcript\":[]") && !it.contains("\"text\"") })
        assertFalse((logs + payloads).any { "cutting" in it || "audio" in it || synthetic in it })
        second.cancel()
    }

    @Test fun aConfirmedPreflightSettlesThePendingMarkEvenWhenTheWordsReceiptIsLost() = runTest {
        val link = link().apply { loseAnswers = 1 }
        val backend = object : Backend by link {
            override suspend fun attachFeedbackWords(marker: FeedbackRecord.Marker, onMarkerReceived: suspend () -> Unit) {
                assertEquals("fb_recover", marker.recordId)
                onMarkerReceived()
                throw BackendException.BadAnswer(IOException("lost words receipt"))
            }
        }
        fun open(scope: CoroutineScope) = FeedbackDelivery(scope, { folder.root }, { "pair" }, { backend },
            StandardTestDispatcher(testScheduler))
        val first = process()
        val delivery = open(first)
        val record = marker("fb_recover")
        delivery.send(record, "pair")
        runCurrent()
        assertEquals(FeedbackState.Pending, delivery.statuses.value.single().state)
        val words = record.copy(transcript = listOf(FeedbackRecord.Marker.Line(5_000, "burooj", null, synthetic)))
        var connected = true
        assertEquals(FeedbackWords.UNAVAILABLE, delivery.attach(words, "pair") { connected.also { connected = false } })
        assertEquals(FeedbackWords.UNKNOWN, delivery.attach(words, "pair") { true })
        runCurrent()
        assertEquals(FeedbackState.Received, delivery.statuses.value.single().state)
        assertFalse(synthetic in onDisk(File(folder.root, "pair")))
        first.cancel()
        val reopened = open(backgroundScope)
        reopened.resume()
        runCurrent()
        assertEquals(FeedbackState.Received, reopened.statuses.value.single().state)
        assertEquals(1, link.attempts.size)
    }

    @Test fun pairingChangeBeforeEnqueueCannotMoveTheCallOrItsRating() = runTest {
        val link = link()
        var pair = "first"
        val delivery = FeedbackDelivery(backgroundScope, { folder.root }, { pair }, { link },
            StandardTestDispatcher(testScheduler))
        val original = pair
        val mark = marker("fb_old_mark")
        delivery.send(mark, original)
        pair = "second"
        delivery.send(tap("fb_old_rating"), original)
        delivery.send(timings(), original)
        runCurrent()
        assertTrue(link.attempts.isEmpty())
        assertTrue(File(folder.root, "second").listFiles().orEmpty().isEmpty())
        assertEquals(FeedbackWords.UNAVAILABLE, delivery.attach(mark, original) { true })
        delivery.send(marker("fb_new_mark"), pair)
        runCurrent()
        assertEquals(listOf("fb_new_mark"), link.attempts.map { it.recordId })
    }

    @Test fun aLateWordsResultCannotReplaceTheNextCallsResultOrFollowARepairing() = runTest {
        val link = link()
        var pair = "first"
        val delivery = FeedbackDelivery(backgroundScope, { folder.root }, { pair }, { link },
            StandardTestDispatcher(testScheduler))
        delivery.send(marker("fb_first"), pair)
        delivery.wordsStatus("fb_first", "checking")
        runCurrent()
        assertEquals("checking", delivery.words.value?.message)
        delivery.send(marker("fb_next").copy(callId = "c_next"), pair)
        delivery.wordsStatus("fb_next", FeedbackWords.UNKNOWN)
        delivery.wordsStatus("fb_first", FeedbackWords.ATTACHED)
        runCurrent()
        assertEquals(FeedbackDelivery.Words("fb_next", FeedbackWords.UNKNOWN), delivery.words.value)

        pair = "second"
        delivery.resume()
        delivery.wordsStatus("fb_next", FeedbackWords.ATTACHED)
        runCurrent()
        assertNull(delivery.words.value)
        delivery.send(marker("fb_repaired"), pair)
        delivery.wordsStatus("fb_repaired", FeedbackWords.ATTACHED)
        delivery.wordsStatus("fb_next", FeedbackWords.UNAVAILABLE)
        runCurrent()
        assertEquals(FeedbackDelivery.Words("fb_repaired", FeedbackWords.ATTACHED), delivery.words.value)
    }

    @Test fun localFailuresStayInOrderAcrossReceiptsAndExpireOnResume() = runTest {
        val link = link()
        link.inner.reachable = false
        var now = base
        val delivery = FeedbackDelivery(backgroundScope, { folder.root }, { "pair" }, { link },
            StandardTestDispatcher(testScheduler), clock = { now })
        delivery.send(marker("fb_first"), "pair")
        delivery.send(tap("fb_bad_tap").copy(callId = "invalid/id"), "pair")
        delivery.send(marker("fb_bad_mark").copy(callId = "invalid/id"), "pair")
        delivery.send(tap("fb_last"), "pair")
        runCurrent()
        fun expected(state: FeedbackState) = listOf(
            status("fb_first", FeedbackKind.Marker, state),
            status("fb_bad_tap", FeedbackKind.Tap, FeedbackState.Failed),
            status("fb_bad_mark", FeedbackKind.Marker, FeedbackState.Failed),
            status("fb_last", FeedbackKind.Tap, state),
        )
        assertEquals(expected(FeedbackState.Pending), delivery.statuses.value)
        link.inner.reachable = true
        delivery.resume()
        runCurrent()
        assertEquals(expected(FeedbackState.Received), delivery.statuses.value)
        assertEquals(listOf("fb_first", "fb_last"), link.inner.feedback.map { it.recordId })
        now += FeedbackOutbox.STATUS_KEEP_MS
        delivery.resume()
        runCurrent()
        assertTrue(delivery.statuses.value.isEmpty())
    }

    @Test fun tooManyLocalFailuresCannotHideAnEarlierPendingMark() = runTest {
        val link = link()
        link.inner.reachable = false
        val delivery = FeedbackDelivery(backgroundScope, { folder.root }, { "pair" }, { link },
            StandardTestDispatcher(testScheduler))
        delivery.send(marker("fb_waiting"), "pair")
        repeat(FeedbackOutbox.MAX_STATUSES + 1) {
            delivery.send(tap("fb_rejected_$it").copy(callId = "invalid/id"), "pair")
        }
        runCurrent()
        val statuses = delivery.statuses.value
        assertEquals(status("fb_waiting", FeedbackKind.Marker, FeedbackState.Pending), statuses.first())
        assertEquals((1..FeedbackOutbox.MAX_STATUSES).map { "fb_rejected_$it" }, statuses.drop(1).map { it.recordId })
    }

    @Test fun deliveryResumesOnOpenButNeverUnderAnotherPairing() = runTest {
        val link = link()
        link.inner.reachable = false
        var pair: String? = "pair-1"
        fun open(scope: CoroutineScope) = FeedbackDelivery(scope, { folder.root }, { pair }, { link },
            StandardTestDispatcher(testScheduler))
        val scope = process()
        val delivery = open(scope)
        delivery.send(marker("fb_pair_1"), pair)
        delivery.send(tap("fb_pair_2"), pair)
        runCurrent()
        assertEquals(listOf(FeedbackState.Pending, FeedbackState.Pending), delivery.statuses.value.map { it.state })
        scope.cancel()
        val restart = process()
        val reopened = open(restart)
        link.inner.reachable = true
        reopened.resume()
        runCurrent()
        assertEquals(listOf("fb_pair_1", "fb_pair_2"), link.inner.feedback.map { it.recordId })
        assertEquals(listOf(FeedbackState.Received, FeedbackState.Received), reopened.statuses.value.map { it.state })
        link.inner.reachable = false
        reopened.send(marker("fb_pair_3"), pair)
        runCurrent()
        pair = "pair-2"
        link.inner.reachable = true
        reopened.resume()
        runCurrent()
        assertTrue(reopened.statuses.value.isEmpty())
        assertFalse(File(folder.root, "pair-1").exists())
        assertEquals(2, link.inner.feedback.size)
        pair = null
        reopened.send(tap("fb_unpaired"), pair)
        runCurrent()
        assertEquals(FeedbackState.Failed, reopened.statuses.value.single().state)
        restart.cancel()
    }
}
