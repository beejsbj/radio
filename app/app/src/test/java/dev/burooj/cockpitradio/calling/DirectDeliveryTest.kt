package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** T-457. A Direct send's HTTP result can disagree with what reaches the bot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DirectDeliveryTest {
    private val call = CallRuntimeHarness()
    private val state get() = call.runtime.state.value

    @After fun tearDown() = call.close()

    private fun ask() {
        call.start(settings = CallSettings(handsFree = true, cues = false))
        call.says("what is the forecast")
        call.waitFor("the transport problem reaches the screen") { state.problem != null }
    }

    @Test fun `a matching reply that beats the HTTP error stays answered`() {
        val release = CompletableDeferred<Unit>()
        val slow = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
                release.await()
                throw BackendException.Http(503, "draining")
            }
        }
        call.start(settings = CallSettings(handsFree = true, cues = false), gateway = slow)
        try {
            call.says("what is the forecast")
            call.waitFor("the POST reaches the bot") { call.backend.voiceTurns.isNotEmpty() }
            call.backend.turnStarted("otto", "job", call.backend.voiceTurns.single().third)
            call.backend.botSays("otto", "reply", "Sunny.", turnId = "job")
            call.backend.turnCompleted("otto", "job")
            call.saidLine("Sunny.")
        } finally {
            release.complete(Unit)
        }
        call.justAfterALockTick()
        assertNull(state.problem)
        assertEquals(listOf("Sunny."), call.voice.said.map { it.text })
    }

    @Test fun `an admitted correction with a lost receipt stays unconfirmed and is never repeated`() {
        call.start(settings = CallSettings(handsFree = true, cues = false), ownVoice = TaggedPrinter.profile)
        call.says("Otto, email Sam the report", OwnVoice.Burooj)
        call.waitFor("the original request") { call.backend.voiceTurns.isNotEmpty() }
        call.backend.turnStarted("otto", "email", call.backend.voiceTurns.single().third)
        call.justAfterALockTick()
        call.says("Otto, actually, email Alex the report instead", OwnVoice.Burooj)
        call.waitFor("the stop targets the original job") { call.backend.turnStops.isNotEmpty() }
        call.backend.turnCompleted("otto", "email")
        call.waitFor("the correction is offered") { call.voice.said.any { "use my correction" in it.text } }
        call.waitFor("the offer finishes") { state.phase == CallPhase.Listening }
        call.backend.dropNextResponse = true
        call.says("Otto, I checked, use my correction", OwnVoice.Burooj)
        call.waitFor("the correction receipt is lost") { state.problem != null }
        call.justAfterALockTick()
        assertTrue(state.problem, "confirm the change" in state.problem.orEmpty())
        assertEquals(CallPhase.Waiting, state.phase)
        assertEquals(2, call.backend.delivered.size)
        assertEquals("only the original returned a receipt", 1, call.backend.voiceTurns.size)
        assertTrue("Alex" in call.backend.delivered.last().text)
        assertTrue(call.voice.said.none { it.verifiedResult })
    }

    @Test fun `a late matching reply survives a lost receipt and clears the uncertainty`() {
        call.backend.dropNextResponse = true
        ask()
        val sent = call.backend.delivered.single()
        val warning = state.problem.orEmpty()
        call.backend.turnStarted("otto", "other", "unrelated")
        call.backend.botSays("otto", "other-message", "Unrelated.", turnId = "other")
        call.backend.turnCompleted("otto", "other")
        call.backend.turnStarted("otto", "job", sent.clientMessageId)
        call.backend.botSays("otto", "reply", "Sunny.", turnId = "job")
        call.backend.turnCompleted("otto", "job")

        call.waitFor("an answer or a premature end") { call.voice.said.isNotEmpty() || state.phase == CallPhase.NoAnswer }
        assertEquals(listOf("Sunny."), call.voice.said.map { it.text })
        assertFalse(call.voice.said.single().verifiedResult)
        assertTrue(warning, "check" in warning.lowercase())
        assertNull(state.problem)
        assertEquals(1, call.backend.delivered.size)
    }

    @Test fun `a drain does not retire the turn early or start a replacement on timeout`() {
        call.backend.failNextSend = BackendException.Http(503, "send it again")
        ask()
        call.justAfterALockTick()
        assertEquals(CallPhase.Waiting, state.phase)
        assertFalse(state.problem, "send it again" in state.problem.orEmpty())

        ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS + 1))
        call.waitFor("the existing turn deadline expires") { state.phase == CallPhase.NoAnswer }
        assertTrue(state.problem, "check" in state.problem.orEmpty().lowercase())
        assertTrue(call.backend.delivered.isEmpty())
        assertTrue(call.voice.said.isEmpty())
    }

    @Test fun `a mismatched receipt cannot confirm this Direct turn`() {
        val wrong = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
                return SendReceipt("rose", clientMessageId, clientMessageId)
            }
        }
        call.start(settings = CallSettings(handsFree = true, cues = false), gateway = wrong)
        call.says("what is the forecast")
        call.waitFor("one attempted send") { call.backend.voiceTurns.isNotEmpty() }
        call.justAfterALockTick()
        assertTrue(state.problem, "check" in state.problem.orEmpty().lowercase())
        assertEquals(CallPhase.Waiting, state.phase)
        assertEquals(1, call.backend.voiceTurns.size)
    }

    @Test fun `a definite refusal ends the wait without a retry`() {
        call.backend.failNextSend = BackendException.Http(413, "request too large")
        ask()
        call.waitFor("the rejected turn ends") { state.phase == CallPhase.NoAnswer }
        assertTrue(state.problem, "Not sent" in state.problem.orEmpty())
        assertTrue(call.backend.delivered.isEmpty())
    }
}
