package dev.burooj.cockpitradio.calling

import android.os.ParcelUuid
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallException
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

internal class FakeTelecom : CallControlScope, TelecomRegistrar {
    override val coroutineContext = EmptyCoroutineContext
    override val availableEndpoints = MutableStateFlow(emptyList<CallEndpointCompat>())
    override val currentCallEndpoint = emptyFlow<CallEndpointCompat>()
    override val isMuted = MutableStateFlow(false)
    val routes = mutableListOf<CallEndpointCompat>()
    val admit = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()
    val callbacks = CompletableDeferred<TelecomCall>()
    @Volatile var activations = 0
    @Volatile var disconnects = 0
    var release: suspend () -> CallControlResult = { CallControlResult.Success() }
    var activate: suspend () -> CallControlResult = { CallControlResult.Success() }
    /** Whether Telecom has the call, as it changes. */
    var onRegistered: (Boolean) -> Unit = {}

    override suspend fun addCall(name: String, call: TelecomCall) {
        callbacks.complete(call)
        admit.await()
        onRegistered(true)
        call.added(this)
        finished.await()
    }

    override suspend fun setActive(): CallControlResult {
        activations++
        return activate()
    }

    override suspend fun disconnect(disconnectCause: DisconnectCause): CallControlResult {
        assertEquals(DisconnectCause.LOCAL, disconnectCause.code)
        disconnects++
        val result = release()
        if (result is CallControlResult.Success) onRegistered(false)
        finished.complete(Unit)
        return result
    }

    override suspend fun requestEndpointChange(endpoint: CallEndpointCompat): CallControlResult {
        routes += endpoint
        return CallControlResult.Success()
    }

    override fun getCallId(): ParcelUuid = error("unused")
    override suspend fun answer(callType: Int): CallControlResult = error("outgoing only")
    override suspend fun setInactive(): CallControlResult = error("never echo a system hold")
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelecomCallTest : CallRegistration.Owner {
    private val fake = FakeTelecom()
    private val events = mutableListOf<String>()
    private var current = true
    override fun current() = current
    override fun repost() { events += "posted" }
    override fun hold(held: Boolean) { events += if (held) "held" else "resumed" }
    override fun end() { events += "ended" }
    override fun fallback() { events += "fallback" }

    private fun call(clock: TestCoroutineScheduler): TelecomCall {
        val dispatcher = StandardTestDispatcher(clock)
        return TelecomCall(this, fake, dispatcher, dispatcher).also { it.start("Test") }
    }

    private fun endpoint(type: Int) = CallEndpointCompat("test", type, ParcelUuid(UUID.randomUUID()))

    @Test fun systemHoldResumeAndRemoteEndAreEdgesAndNeverDriveMute() = runTest {
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        fake.isMuted.value = true
        call.inactive(false)
        call.inactive(true)
        call.inactive(true)
        call.inactive(false)
        call.inactive(false)
        call.disconnected()
        fake.finished.complete(Unit)
        call.close()
        call.inactive(true)
        runCurrent()
        assertEquals(listOf("posted", "held", "resumed", "ended"), events)
        assertTrue(fake.isMuted.value)
        assertEquals(1, fake.activations)
        assertEquals(0, fake.disconnects)
    }

    @Test fun onlyAvailableEndpointsWhileActive() = runTest {
        val call = call(testScheduler)
        val speaker = endpoint(CallEndpointCompat.TYPE_SPEAKER)
        val wired = endpoint(CallEndpointCompat.TYPE_WIRED_HEADSET)
        val bluetooth = endpoint(CallEndpointCompat.TYPE_BLUETOOTH)
        fake.availableEndpoints.value = listOf(speaker, wired, bluetooth)
        fake.admit.complete(Unit)
        call.awaitAudio()
        runCurrent()
        call.inactive(true)
        fake.availableEndpoints.value = listOf(speaker, wired)
        runCurrent()
        assertEquals(listOf(bluetooth), fake.routes)
        call.inactive(false)
        runCurrent()
        fake.availableEndpoints.value = listOf(speaker)
        runCurrent()
        call.close()
        call.close()
        fake.availableEndpoints.value = listOf(bluetooth)
        runCurrent()
        assertEquals(listOf(bluetooth, wired, speaker), fake.routes)
        assertEquals(1, fake.disconnects)
    }

    @Test fun delayedRegistrationAfterEndOnlyDisconnects() = runTest {
        val call = call(testScheduler)
        fake.callbacks.await()
        call.close()
        fake.admit.complete(Unit)
        runCurrent()
        assertTrue(events.isEmpty())
        assertEquals(0, fake.activations)
        assertEquals(1, fake.disconnects)
    }

    @Test fun remoteEndBeforeAdmissionIsNeverEchoedOrReactivated() = runTest {
        val call = call(testScheduler)
        fake.callbacks.await()
        call.disconnected()
        fake.admit.complete(Unit)
        fake.finished.complete(Unit)
        runCurrent()
        assertEquals(listOf("ended"), events)
        assertEquals(0, fake.activations)
        assertEquals(0, fake.disconnects)
    }

    @Test fun holdDuringActivationSurvivesItsLateSuccess() = runTest {
        val gate = CompletableDeferred<CallControlResult>()
        fake.activate = { gate.await() }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        fake.availableEndpoints.value = listOf(endpoint(CallEndpointCompat.TYPE_SPEAKER))
        runCurrent()
        assertEquals(1, fake.activations)
        call.inactive(true)
        gate.complete(CallControlResult.Success())
        call.awaitAudio()
        runCurrent()
        assertEquals(listOf("posted", "held"), events)
        assertTrue(fake.routes.isEmpty())
        call.inactive(false)
        runCurrent()
        assertEquals(1, fake.routes.size)
        call.close()
        runCurrent()
    }

    @Test fun replacementRetiresQueuedCommandsEvenBeforeCleanup() = runTest {
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        current = false
        call.inactive(true)
        call.disconnected()
        call.close()
        runCurrent()
        assertEquals(listOf("posted"), events)
        assertEquals(1, fake.disconnects)
    }

    @Test fun refusalBeforeAdmissionCompletesAudioWaitAndIgnoresLateControls() = runTest {
        val call = call(testScheduler)
        fake.admit.completeExceptionally(IllegalStateException("refused"))
        call.awaitAudio()
        call.inactive(true)
        call.disconnected()
        assertEquals(listOf("fallback"), events)
        assertEquals(0, fake.disconnects)
    }

    @Test fun activationTimeoutReleasesTelecomBeforeFallback() = runTest {
        fake.activate = { CompletableDeferred<CallControlResult>().await() }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        val audio = async { call.awaitAudio() }
        advanceTimeBy(2_999)
        assertFalse(audio.isCompleted)
        advanceTimeBy(2)
        assertEquals(1, fake.disconnects)
        assertEquals(listOf("posted", "fallback"), events)
        audio.await()
    }

    @Test fun failedReleaseAfterActivationRefusalEndsWithoutLocalAudio() = runTest {
        fake.activate = { CallControlResult.Error(CallException.ERROR_CALL_CANNOT_BE_SET_TO_ACTIVE) }
        fake.release = { CallControlResult.Error(CallException.ERROR_UNKNOWN) }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        runCurrent()
        assertEquals(listOf("posted", "ended"), events)
        assertTrue(call.closed)
        assertEquals(1, fake.disconnects)
    }

    @Test fun endWhileAwaitingReleaseCannotResurrectLocalAudio() = runTest {
        val released = CompletableDeferred<CallControlResult>()
        fake.activate = { CallControlResult.Error(CallException.ERROR_CALL_CANNOT_BE_SET_TO_ACTIVE) }
        fake.release = { released.await() }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        runCurrent()
        assertEquals(1, fake.disconnects)
        call.close()
        released.complete(CallControlResult.Success())
        runCurrent()
        assertEquals(listOf("posted"), events)
        assertEquals(1, fake.disconnects)
    }

    @Test fun aFailureAfterAdmissionEndsTheCallWithoutLocalAudio() = runTest {
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        fake.finished.completeExceptionally(IllegalStateException("private detail"))
        runCurrent()
        assertEquals(listOf("posted", "ended"), events)
        assertTrue(call.closed)
        assertEquals(listOf("telecom: admitted", "telecom: active",
            "telecom: failed after admission (IllegalStateException); ending the call"), logged())
    }

    @Test fun releaseFallsBackOnlyOnceTelecomHasLetGo() = runTest {
        val released = CompletableDeferred<CallControlResult>()
        fake.release = { released.await() }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        call.inactive(true)
        call.release()
        call.release()
        runCurrent()
        // Telecom can still report on a call it is letting go. Local audio decides from here.
        call.inactive(false)
        assertEquals(listOf("posted", "held"), events)
        released.complete(CallControlResult.Success())
        runCurrent()
        assertEquals(listOf("posted", "held", "fallback"), events)
        assertEquals(1, fake.disconnects)
    }

    @Test fun endDuringAReleaseCannotReturnToLocalAudio() = runTest {
        val released = CompletableDeferred<CallControlResult>()
        fake.release = { released.await() }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        call.inactive(true)
        call.release()
        call.close()
        released.complete(CallControlResult.Success())
        runCurrent()
        assertEquals(listOf("posted", "held"), events)
        assertEquals(1, fake.disconnects)
    }

    @Test fun aReleaseThatTelecomRefusesEndsTheCall() = runTest {
        fake.release = { CallControlResult.Error(CallException.ERROR_UNKNOWN) }
        val call = call(testScheduler)
        fake.admit.complete(Unit)
        call.awaitAudio()
        call.inactive(true)
        call.release()
        runCurrent()
        assertEquals(listOf("posted", "held", "ended"), events)
    }

    @Test fun aReleaseBeforeTheHandleArrivesWaitsForIt() = runTest {
        val call = call(testScheduler)
        fake.callbacks.await()
        call.inactive(true)
        call.release()
        fake.admit.complete(Unit)
        call.awaitAudio()
        assertEquals(listOf("held", "fallback"), events)
        assertEquals(0, fake.activations)
        assertEquals(1, fake.disconnects)
    }

    // A hardware run reads its path from the log, so each has its own line and none carries the bot's name.
    @Test fun aRefusalLogsItsCode() = path("telecom: refused (CallException code 5); using ordinary call audio") {
        fake.admit.completeExceptionally(CallException(CallException.ERROR_CALL_NOT_PERMITTED_AT_PRESENT_TIME))
    }
    @Test fun anAdmissionTimeoutLogsThatItEndsTheCall() = path("telecom: not admitted (timed out); ending the call") {
        fake.admit.completeExceptionally(CallException(CallException.ERROR_OPERATION_TIMED_OUT))
    }
    @Test fun aRefusedActivationLogsItsCode() = path("telecom: admitted", "telecom: activation failed (error code 4)",
        "telecom: released; using ordinary call audio") {
        fake.activate = { CallControlResult.Error(CallException.ERROR_CALL_CANNOT_BE_SET_TO_ACTIVE) }
        fake.admit.complete(Unit)
    }

    private fun path(vararg lines: String, happens: () -> Unit) = runTest {
        call(testScheduler)
        happens()
        runCurrent()
        assertEquals(lines.toList(), logged())
    }

    private fun logged() = ShadowLog.getLogsForTag("RadioTelecom").map { it.msg }

    /** The library's own parameter order, so a swapped callback in the real adapter shows. */
    @Test fun theAdapterWiresEachOfAndroidsRequestsToItsOwnEdge() = runTest {
        lateinit var active: suspend () -> Unit
        lateinit var inactive: suspend () -> Unit
        lateinit var disconnect: suspend (DisconnectCause) -> Unit
        lateinit var attributes: CallAttributesCompat
        val adapter = AndroidTelecom(RuntimeEnvironment.getApplication()) {
            { given, _, onDisconnect, onSetActive, onSetInactive, block ->
                attributes = given
                active = onSetActive
                inactive = onSetInactive
                disconnect = onDisconnect
                fake.block()
                fake.finished.await()
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val call = TelecomCall(this@TelecomCallTest, adapter, dispatcher, dispatcher).also { it.start("Test") }
        call.awaitAudio()
        assertEquals(CallAttributesCompat.DIRECTION_OUTGOING, attributes.direction)
        assertEquals(CallAttributesCompat.SUPPORTS_SET_INACTIVE, attributes.callCapabilities)
        inactive()
        assertEquals("held", events.last())
        active()
        assertEquals("resumed", events.last())
        disconnect(DisconnectCause(DisconnectCause.LOCAL))
        fake.finished.complete(Unit)
        runCurrent()
        assertEquals(listOf("posted", "held", "resumed", "ended"), events)
    }

    @Test fun aStalledMainQueueCannotApplyTimedOutResumeLater() = runTest {
        val stalled = TestCoroutineScheduler()
        val call = TelecomCall(this@TelecomCallTest, fake, StandardTestDispatcher(stalled))
        var expired = false
        launch {
            try { call.inactive(true) } catch (_: kotlinx.coroutines.TimeoutCancellationException) { expired = true }
        }
        advanceTimeBy(3_001)
        assertTrue(expired)
        stalled.runCurrent()
        assertTrue(events.isEmpty())
        call.close()
    }
}
