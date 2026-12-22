package dev.burooj.cockpitradio.calling

import android.os.Looper
import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.FakeBackend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.backend.StreamCursor
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.FallbackJudge
import dev.burooj.cockpitradio.call.Judge
import dev.burooj.cockpitradio.call.JudgeAnswer
import dev.burooj.cockpitradio.call.JudgeQuestion
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** T-457. A Direct send's HTTP result can disagree with what reaches the bot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DirectDeliveryTest {
    private val call = CallRuntimeHarness(backend = FakeBackend(
        """{"contract":"v0","bots":[{"id":"otto","name":"Otto"},{"id":"rose","name":"Rose"}]}""",
        null, stayOpen = true,
    ))
    private val state get() = call.runtime.state.value

    @After fun tearDown() = call.close()

    // A first subscription sees only events published after registration. Rose finishes immediately
    // and loses the receipt. A POST that beats registration loses the whole reply, including its start.
    private inner class FastRose(val answer: Boolean = true, val legacy: Boolean = false) : Backend by call.backend {
        val opening = CompletableDeferred<Unit>()
        val register = CompletableDeferred<Unit>()
        val posts = LinkedBlockingQueue<String>()
        private val replies = Channel<ConversationEvent>(Channel.UNLIMITED)
        @Volatile private var registered = false

        override fun events(botId: String, after: StreamCursor?): Flow<ConversationEvent> {
            if (botId != "rose") return call.backend.events(botId, after)
            return flow {
                if (legacy) emit(ConversationEvent.StreamOpened(0, botId, "first", false, resumable = false))
                opening.complete(Unit)
                register.await()
                registered = true
                if (legacy) emit(ConversationEvent.Working(1, botId, false))
                else emit(ConversationEvent.StreamOpened(1, botId, "first", false))
                for (event in replies) emit(event)
            }
        }

        override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
            posts.add(botId)
            val canHear = registered
            val receipt = call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
            if (botId != "rose") return receipt
            if (canHear && answer) {
                replies.send(ConversationEvent.TurnStarted(2, botId, "run", clientMessageId))
                replies.send(ConversationEvent.BotText(3, botId, "reply", "run", "Sunny.", true))
                replies.send(ConversationEvent.TurnCompleted(4, botId, "run", "success"))
            }
            throw BackendException.Http(503, "lost receipt")
        }
    }

    private fun switchToRose(
        rose: FastRose, judge: Judge = FallbackJudge(null), request: String = "Rose, what is the forecast",
    ) {
        call.start(gateway = rose, judge = judge, ownVoice = TaggedPrinter.profile)
        call.waitFor("both bots in the roster") { "rose" in state.botNames }
        call.says(request, OwnVoice.Burooj)
        call.waitFor("Rose's first stream is opening") {
            rose.opening.isCompleted && state.botId == "rose" && state.phase == CallPhase.Waiting
        }
    }

    @Test fun `the first switch hears a fast reply even when the receipt is lost`() {
        val rose = FastRose()
        switchToRose(rose)
        assertNull("POST before the stream opened", rose.posts.poll(300, TimeUnit.MILLISECONDS))
        rose.register.complete(Unit)
        call.saidLine("Sunny.")
        assertEquals(listOf("rose"), rose.posts.toList())
        assertEquals(listOf("Sunny."), call.voice.said.map { it.text })
        assertNull(state.problem)
    }

    @Test fun `a stream without an opening cursor waits for its first event inside the original start window`() {
        val rose = FastRose(answer = false, legacy = true)
        switchToRose(rose)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        assertNull("a stream opening alone supplied no cursor", rose.posts.poll(300, TimeUnit.MILLISECONDS))
        rose.register.complete(Unit)
        call.waitFor("the receipt was lost") { state.problem != null }
        assertEquals(CallPhase.Waiting, state.phase)
        ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS - 4_000 + 1))
        call.waitFor("the original deadline still applies") { state.phase == CallPhase.NoAnswer }
        assertEquals(listOf("rose"), rose.posts.toList())
    }

    @Test fun `a late subscription cannot start work after the five second admission window`() {
        val rose = FastRose()
        switchToRose(rose)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
        rose.register.complete(Unit)
        assertNull("late POST", rose.posts.poll(500, TimeUnit.MILLISECONDS))
        call.waitFor("the unsent turn ends") { state.phase == CallPhase.NoAnswer }
        assertTrue(state.problem, "Not sent" in state.problem.orEmpty())
        assertTrue(call.backend.delivered.isEmpty())
    }

    @Test fun `End cancels a Direct turn still waiting for its first stream`() {
        val rose = FastRose()
        switchToRose(rose)
        call.runtime.end()
        call.waitFor("End before Rose's stream opens") { state.phase == CallPhase.Ended }
        rose.register.complete(Unit)
        assertNull("a queued request reached Rose", rose.posts.poll(500, TimeUnit.MILLISECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Call ended. 1 request was not sent.", ShadowToast.getTextOfLatestToast())
    }

    @Test fun `a cancellation before registration cannot release the original request`() =
        withdraw("Rose, cancel that")

    @Test fun `a correction before registration cannot send or save either request`() =
        withdraw("Rose, actually, email Alex the report instead", "Rose, email Sam the report")

    private fun withdraw(change: String, original: String = "Rose, what is the forecast") {
        val rose = FastRose(answer = false)
        switchToRose(rose, request = original)
        call.says(change, OwnVoice.Burooj)
        call.waitFor("the change was recognized") { state.lines.any { it.text == change } }
        assertTrue("still waiting for the stream", rose.posts.isEmpty())
        rose.register.complete(Unit)
        assertNull("the canceled request was posted", rose.posts.poll(500, TimeUnit.MILLISECONDS))
        call.saidLine("I didn't send the original request.")
        call.waitFor("the report finishes") { state.phase == CallPhase.Listening }
        assertEquals(1, call.voice.said.size)
        assertFalse("use my correction" in call.voice.said.single().text)
        call.says("Rose, I checked, use my correction", OwnVoice.Burooj)
        call.justAfterALockTick()
        assertTrue(rose.posts.isEmpty())
        assertTrue(call.backend.turnStops.isEmpty())
        assertTrue(call.backend.answers.isEmpty())
    }

    @Test fun `End still settles a named Direct turn with an established stream`() {
        val rose = FastRose(answer = false)
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        switchToRose(rose, Judge { question ->
            if (question is JudgeQuestion.Addressed && question.transcript.startsWith("Otto")) {
                asked.complete(Unit)
                release.await()
            }
            FallbackJudge(null).answer(question)
        })
        rose.register.complete(Unit)
        call.waitFor("Rose's request remains active") { state.problem != null && state.phase == CallPhase.Waiting }
        call.says("Otto, what time is it", OwnVoice.Burooj)
        call.waitFor("the address is pending") { asked.isCompleted }
        call.runtime.end()
        call.waitFor("the call ended and Otto got the named turn") {
            state.phase == CallPhase.Ended && rose.posts.contains("otto")
        }
        release.complete(Unit)
        assertEquals(listOf("rose", "otto"), rose.posts.toList())
    }

    @Test fun `End routes both queued Direct lines to the first target with established streams`() {
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val judge = Judge { question ->
            if (question is JudgeQuestion.Addressed) {
                if (question.transcript == "Rose, what is for dinner") {
                    asked.complete(Unit)
                    withContext(NonCancellable) {
                        release.await()
                        returned.complete(Unit)
                    }
                }
                JudgeAnswer.Addressed(when {
                    question.transcript.startsWith("Rose,") -> "rose"
                    question.transcript.startsWith("Otto,") -> "otto"
                    else -> null
                })
            } else FallbackJudge(null).answer(question)
        }
        val posts = LinkedBlockingQueue<Pair<String, String>>()
        val gateway = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                posts.add(botId to transcript)
                return call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
            }
        }
        call.start(settings = CallSettings(handsFree = true, cues = false), judge = judge, gateway = gateway)
        call.waitFor("both bots in the roster") { "rose" in state.botNames }
        // Follow Rose, then return to Otto. Complete both setup runs so neither is busy.
        fun setup(text: String, bot: String, run: String) {
            call.says(text)
            call.waitFor("setup POST to $bot") { call.backend.voiceTurns.any { it.first == bot && it.second == text } }
            val id = call.backend.voiceTurns.single { it.first == bot && it.second == text }.third
            call.backend.turnStarted(bot, run, id)
            call.backend.turnCompleted(bot, run)
            call.waitFor("switched to $bot") { state.botId == bot }
            call.justAfterALockTick()
        }
        setup("Rose, hello", "rose", "setup-rose")
        setup("Otto, hello", "otto", "setup-otto")
        posts.clear()
        try {
            call.says("Rose, what is for dinner")
            call.waitFor("the first address decision is outstanding") { asked.isCompleted }
            call.says("What time is it served")
            // Give the serial queue a barrier before End; the first decision remains suspended.
            call.justAfterALockTick()
            assertTrue("the queued lines must wait for End", posts.isEmpty())
            call.runtime.end()
            call.waitFor("End settles both queued lines") { state.phase == CallPhase.Ended && posts.size >= 2 }
            val sent = listOf(posts.poll(), posts.poll()).toSet()
            release.complete(Unit)
            call.waitFor("the late judge returns") { returned.isCompleted }
            assertNull("a late judge repeated a POST", posts.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(setOf("rose" to "Rose, what is for dinner", "rose" to "What time is it served"), sent)
        } finally {
            release.complete(Unit)
        }
    }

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
        assertTrue(state.directNotices.isEmpty())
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
        val sent = call.backend.delivered.last()
        assertTrue("Alex" in sent.text)
        val confirmation = state.lines.single { it.directRequestId == sent.clientMessageId }
        assertTrue("use my correction" in confirmation.text)
        assertEquals(DirectNotice.ReceiptMissing.label, state.noticeFor(confirmation))
        assertEquals(1, state.lines.count { state.noticeFor(it) != null })
        assertTrue(call.voice.said.none { it.verifiedResult })
    }

    @Test fun `a late matching reply survives a lost receipt and clears the uncertainty`() {
        call.backend.dropNextResponse = true
        ask()
        val sent = call.backend.delivered.single()
        val warning = state.problem.orEmpty()
        assertEquals(warning, state.noticeFor(state.lines.single()))
        assertNull("no feedback permission", state.lines.single().turnId)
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
        assertTrue(state.directNotices.isEmpty())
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

    @Test fun `a newer pending request keeps its own problem when an older receipt is lost`() {
        val release = CompletableDeferred<Unit>()
        val slow = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                val receipt = call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
                if (transcript != "what is the forecast") return receipt
                release.await()
                throw BackendException.Http(503, "lost response")
            }
        }
        call.start(settings = CallSettings(handsFree = true, cues = false), gateway = slow)
        try {
            call.says("what is the forecast")
            call.waitFor("first POST") { call.backend.voiceTurns.size == 1 }
            call.says("what time is it")
            call.waitFor("second POST") { call.backend.voiceTurns.size == 2 }
            call.voice.heard.onProblem("Microphone unavailable")
        } finally {
            release.complete(Unit)
        }
        call.waitFor("the earlier receipt is lost") { state.directNotices.isNotEmpty() }
        assertEquals(CallPhase.Waiting, state.phase)
        assertEquals("Microphone unavailable", state.problem)
        assertEquals(DirectNotice.ReceiptMissing.label, state.noticeFor(state.lines.first()))
        assertNull(state.noticeFor(state.lines.last()))
        // Both overlapping requests need independent run IDs to release either reply.
        call.backend.turnStarted("otto", "clock", call.backend.voiceTurns.last().third)
        call.backend.turnStarted("otto", "forecast", call.backend.voiceTurns.first().third)
        call.backend.botSays("otto", "reply", "Sunny.", turnId = "forecast")
        call.backend.turnCompleted("otto", "forecast")
        call.saidLine("Sunny.")
        assertTrue(state.directNotices.isEmpty())
        assertEquals("Microphone unavailable", state.problem)
        assertEquals(2, call.backend.voiceTurns.size)
    }

    @Test fun `a started run going quiet warns even with a receipt and cues off`() {
        call.start(settings = CallSettings(handsFree = true, cues = false))
        call.says("what is the forecast")
        call.waitFor("the POST") { call.backend.voiceTurns.isNotEmpty() }
        call.backend.turnStarted("otto", "job", call.backend.voiceTurns.single().third)
        call.justAfterALockTick()
        ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_START_TIMEOUT_MS + 1))
        call.justAfterALockTick()
        assertEquals(CallPhase.Waiting, state.phase)
        assertTrue(state.directNotices.isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofMillis(CallEngine.TURN_QUIET_TIMEOUT_MS - CallEngine.TURN_START_TIMEOUT_MS))
        call.waitFor("the run went quiet") { state.phase == CallPhase.NoAnswer }
        assertEquals("It may have run. Check before repeating.", state.noticeFor(state.lines.single()))
        assertEquals(1, call.backend.voiceTurns.size)
        assertTrue(call.voice.said.isEmpty())
    }

    @Test fun `a failed run with a receipt can still have acted`() {
        call.start(settings = CallSettings(handsFree = true, cues = false))
        call.says("what is the forecast")
        call.waitFor("the POST") { call.backend.voiceTurns.isNotEmpty() }
        call.backend.turnStarted("otto", "job", call.backend.voiceTurns.single().third)
        call.backend.turnCompleted("otto", "job", "failure")
        call.waitFor("the run failed") { state.phase == CallPhase.NoAnswer }
        assertEquals(DirectNotice.Unconfirmed.label, state.noticeFor(state.lines.single()))
        assertNull(state.problem)
        assertEquals(1, call.backend.delivered.size)
    }

    // Hold the player so it records the exact cue request without rendering any sound.
    private fun assertWarningRequestedOnce() {
        val cues = ShadowLog.getLogsForTag("RadioCue").map { it.msg }
        assertEquals(1, cues.count { "cue_skipped label=delivery-uncertain-tones " in it })
        assertTrue(cues.none { "label=no-signal " in it })
    }

    @Test fun `a failed run after a lost receipt keeps the warning`() {
        RadioSettings.of(call.app).setCuesEnabled(true)
        call.backend.dropNextResponse = true
        ask()
        call.voice.cues.hold()
        val sent = call.backend.delivered.single()
        call.backend.turnStarted("otto", "job", sent.clientMessageId)
        call.backend.turnCompleted("otto", "job", "failure")
        call.waitFor("the run failed") { state.phase == CallPhase.NoAnswer }
        assertEquals(DirectNotice.ReceiptMissing.label, state.noticeFor(state.lines.single()))
        assertEquals(DirectNotice.ReceiptMissing.label, state.problem)
        assertEquals(1, call.backend.delivered.size)
        assertWarningRequestedOnce()
    }

    @Test fun `a silent completion before the lost receipt still warrants a warning`() {
        RadioSettings.of(call.app).setCuesEnabled(true)
        val release = CompletableDeferred<Unit>()
        val slow = object : Backend by call.backend {
            override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                call.backend.sendVoiceTurn(botId, transcript, clientMessageId)
                release.await()
                throw BackendException.Http(503, "lost response")
            }
        }
        call.start(gateway = slow)
        call.voice.cues.hold()
        try {
            call.says("what is the forecast")
            call.waitFor("the POST") { call.backend.voiceTurns.isNotEmpty() }
            call.backend.turnStarted("otto", "job", call.backend.voiceTurns.single().third)
            call.backend.turnCompleted("otto", "job")
            call.waitFor("no reply text") { state.phase == CallPhase.NoAnswer }
            assertEquals(DirectNotice.Unconfirmed.label, state.noticeFor(state.lines.single()))
        } finally {
            release.complete(Unit)
        }
        call.waitFor("the lost receipt reaches the screen") { state.problem != null }
        assertEquals(DirectNotice.ReceiptMissing.label, state.noticeFor(state.lines.single()))
        assertEquals(DirectNotice.ReceiptMissing.label, state.problem)
        assertEquals(1, call.backend.delivered.size)
        assertWarningRequestedOnce()
    }

    @Test fun `a definite refusal ends the wait without a retry`() {
        call.backend.failNextSend = BackendException.Http(413, "request too large")
        ask()
        call.waitFor("the rejected turn ends") { state.phase == CallPhase.NoAnswer }
        assertTrue(state.problem, "Not sent" in state.problem.orEmpty())
        assertEquals("Not sent", state.noticeFor(state.lines.single()))
        assertTrue(call.backend.delivered.isEmpty())
    }
}
