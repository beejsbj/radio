package dev.burooj.cockpitradio.update

import android.content.pm.PackageInstaller
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Waiting for Android to say how an install went. It must always end: a missing or ignored
 * confirmation used to leave Radio on "Confirm the update" until it was force-stopped.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InstallWaitTest {
    private val limits = InstallTimeouts(status = 3.minutes, confirmation = 10.minutes)

    @Test fun `success ends the wait`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        events.trySend(InstallEvent.Finished(PackageInstaller.STATUS_SUCCESS, null))
        assertNull(awaitInstall(events, limits) { })
    }

    @Test fun `a refusal ends the wait with its reason`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        events.trySend(InstallEvent.Finished(PackageInstaller.STATUS_FAILURE_BLOCKED, "blocked"))
        val failure = awaitInstall(events, limits) { }!!
        assertTrue(failure.message, "Install unknown apps" in failure.message)
    }

    @Test fun `no answer at all from Android ends in a failure with Try again, not a hang`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        var result: UpdateFailure? = null
        val job = launch { result = awaitInstall(events, limits) { } }
        advanceTimeBy(2.minutes)
        runCurrent()
        assertTrue("still within the limit", job.isActive)
        advanceTimeBy(2.minutes)
        runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(result!!.message, "Android didn't answer" in result!!.message)
    }

    @Test fun `a confirmation Burooj walks away from times out too, with a longer limit`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        var asked = 0
        var result: UpdateFailure? = null
        val job = launch { result = awaitInstall(events, limits) { asked++ } }
        events.trySend(InstallEvent.NeedsConfirmation)
        runCurrent()
        assertEquals("the screen is told to show the confirmation", 1, asked)
        advanceTimeBy(9.minutes)
        runCurrent()
        assertTrue("Burooj has time to decide", job.isActive)
        advanceTimeBy(2.minutes)
        runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(result!!.message, "confirm" in result!!.message)
    }

    @Test fun `confirming then finishing is a success`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        var result: UpdateFailure? = UpdateFailure.Unreachable()
        val job = launch { result = awaitInstall(events, limits) { } }
        events.trySend(InstallEvent.NeedsConfirmation)
        runCurrent()
        events.trySend(InstallEvent.Finished(PackageInstaller.STATUS_SUCCESS, null))
        runCurrent()
        assertTrue(job.isCompleted)
        assertNull(result)
    }

    @Test fun `a closed channel is a failure, not a hang`() = runTest {
        val events = Channel<InstallEvent>(Channel.UNLIMITED)
        events.close()
        assertTrue(awaitInstall(events, limits) { } != null)
    }

    @Suppress("unused") private val unused = 1.seconds
}
