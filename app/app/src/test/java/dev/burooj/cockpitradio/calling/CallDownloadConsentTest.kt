package dev.burooj.cockpitradio.calling

import android.content.Context
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.voice.ModelNetwork
import dev.burooj.cockpitradio.voice.ModelPlatform
import dev.burooj.cockpitradio.voice.SpeechModelStore
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.voice.VoiceFront
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallDownloadConsentTest {
    private val call = CallRuntimeHarness()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = MutableStateFlow(ModelNetwork.Unmetered)
    private val attempts = AtomicInteger()
    private val started = Channel<Int>(Channel.UNLIMITED)
    private val stopped = Channel<Int>(Channel.UNLIMITED)
    private val finished = CompletableDeferred<Unit>()
    private val platform = object : ModelPlatform {
        override fun bytesToFetch(context: Context, engine: VoiceEngine) = 20_000_000L
        override fun network(context: Context) = network.value
        override fun networkChanges(context: Context) = network
        override suspend fun ensure(context: Context, engine: VoiceEngine, onPercent: (Int) -> Unit): String {
            val attempt = attempts.incrementAndGet()
            started.trySend(attempt)
            try {
                finished.await()
                return "/synthetic/models"
            } finally {
                stopped.trySend(attempt)
            }
        }
    }
    private val engine = VoiceEngine.Supertonic
    private val models = SpeechModelStore(scope, platform)
    private val ended = CompletableDeferred<Unit>()
    private val ticks = Channel<Unit>()
    private val runtime = CallRuntime(
        call.app, call.backend, call.bot, onEnded = { ended.complete(Unit) },
        settings = CallSettings(handsFree = false), voiceEngine = engine, dryRun = true,
        judge = FallbackJudge(chain = null), waitForTick = { ticks.receive() },
        voiceFront = { listener ->
            VoiceFront(
                call.app, scope, { 0L }, listener, engine = engine, models = models,
                buildPipeline = { error("synthetic end of preparation") },
            )
        },
    )

    @After fun close() = runBlocking {
        runtime.end()
        withTimeout(5_000) { ended.await() }
        scope.coroutineContext.job.cancelAndJoin()
        call.close()
    }

    @Test fun `a call waiting to start the download starts when the active network becomes unmetered`() = runBlocking {
        network.value = ModelNetwork.Mobile
        runtime.start()
        awaitPrompt(paused = false)
        assertEquals(0, attempts.get())

        network.value = ModelNetwork.Unmetered
        awaitDownload(1)
        finished.complete(Unit)
        withTimeout(3_000) { runtime.state.first { it.phase == CallPhase.VoiceFailed } }
        assertEquals(1, attempts.get())
        assertTrue(call.backend.voiceTurns.isEmpty())
    }

    @Test fun `an automatic resume can pause again and wait for the next unmetered network`() = runBlocking {
        runtime.start()
        awaitDownload(1)
        network.value = ModelNetwork.Mobile
        val firstPrompt = awaitPrompt(paused = true)
        assertEquals(1, withTimeout(3_000) { stopped.receive() })

        network.value = ModelNetwork.Unmetered
        awaitDownload(2)
        network.value = ModelNetwork.Mobile
        awaitPrompt(paused = true)
        assertEquals(2, withTimeout(3_000) { stopped.receive() })
        runtime.allowDownload(firstPrompt)
        assertNull("an old tap cannot approve the new prompt", withTimeoutOrNull(200) { started.receive() })

        network.value = ModelNetwork.Unmetered
        awaitDownload(3)
        assertEquals(3, attempts.get())
    }

    @Test fun `other metered networks still wait and an explicit approval starts the download once`() = runBlocking {
        network.value = ModelNetwork.Mobile
        runtime.start()
        val prompt = awaitPrompt(paused = false)
        network.value = ModelNetwork.OtherMetered
        assertNull("metered Wi-Fi cannot start the download", withTimeoutOrNull(200) { started.receive() })
        assertEquals(prompt, runtime.state.value.phase)

        runtime.allowDownload(prompt)
        runtime.allowDownload(prompt)
        awaitDownload(1)
        network.value = ModelNetwork.Mobile
        finished.complete(Unit)
        withTimeout(3_000) { runtime.state.first { it.phase == CallPhase.VoiceFailed } }
        assertEquals(1, attempts.get())
    }

    @Test fun `ending at the prompt stops waiting and a later network return starts nothing`() = runBlocking {
        runtime.start()
        awaitDownload(1)
        network.value = ModelNetwork.Mobile
        awaitPrompt(paused = true)

        runtime.end()
        withTimeout(3_000) { ended.await() }
        network.value = ModelNetwork.Unmetered
        withTimeout(3_000) { network.subscriptionCount.first { it == 0 } }
        assertEquals(CallPhase.Ended, runtime.state.value.phase)
        assertEquals(1, attempts.get())
        assertTrue(call.backend.voiceTurns.isEmpty())
    }

    @Test fun `the call idle timer cancels its consent wait`() = runBlocking {
        network.value = ModelNetwork.Mobile
        runtime.start()
        awaitPrompt(paused = false)
        withTimeout(3_000) { network.subscriptionCount.first { it > 0 } }

        ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
        withTimeout(3_000) {
            ticks.send(Unit)
            ended.await()
        }
        network.value = ModelNetwork.Unmetered
        withTimeout(3_000) { network.subscriptionCount.first { it == 0 } }
        assertEquals(CallPhase.Ended, runtime.state.value.phase)
        assertEquals(0, attempts.get())
    }

    private suspend fun awaitDownload(attempt: Int) {
        assertEquals("download attempt", attempt, withTimeout(3_000) { started.receive() })
    }

    private suspend fun awaitPrompt(paused: Boolean): CallPhase.NeedsDownloadConsent = withTimeout(3_000) {
        runtime.state.first { (it.phase as? CallPhase.NeedsDownloadConsent)?.paused == paused }
            .phase as CallPhase.NeedsDownloadConsent
    }
}
