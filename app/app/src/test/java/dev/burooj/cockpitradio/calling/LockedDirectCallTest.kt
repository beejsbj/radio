package dev.burooj.cockpitradio.calling

import dev.burooj.cockpitradio.backend.Backend
import dev.burooj.cockpitradio.backend.SendReceipt
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.voice.TaggedPrinter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** T-314. One enrolled, locked Direct call. The microphone, playback and bot are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockedDirectCallTest {
    @Test fun `only the checked change reaches Otto after an aside and an interrupted reply`() {
        CallRuntimeHarness().use { call ->
            val bot = call.backend
            val effects = CopyOnWriteArrayList<String>()
            val receipts = CopyOnWriteArrayList<SendReceipt>()
            val gateway = object : Backend by bot {
                // A tool can act on entry, before a receipt or any opportunity to stop it.
                override suspend fun sendVoiceTurn(botId: String, transcript: String, clientMessageId: String): SendReceipt {
                    if ("blue order" in transcript) effects += "cancel"
                    if ("evening" in transcript) effects += "lookup"
                    return bot.sendVoiceTurn(botId, transcript, clientMessageId).also { receipts += it }
                }

                // Run the real permit check here so admitted corrections use the same tool.
                override suspend fun sendCorrection(
                    botId: String, transcript: String, clientMessageId: String, admit: suspend () -> Boolean,
                ) = super<Backend>.sendCorrection(botId, transcript, clientMessageId, admit)
            }
            call.locked.set(true)
            val runtime = call.start(gateway = gateway, ownVoice = TaggedPrinter.profile)
            val voice = call.voice
            fun say(text: String) {
                assertTrue("hands-free input is still open", voice.isListening && runtime.state.value.gateOpen)
                call.says(text, OwnVoice.Burooj)
            }
            fun startRun(number: Int, id: String) {
                call.waitFor("Otto receives request $number") { receipts.size >= number }
                bot.turnStarted("otto", id, receipts[number - 1].clientMessageId)
            }

            val morning = "Otto, check the morning pickup"
            val aside = "please cancel the blue order"
            val unnamed = "actually check the evening instead"
            val route = "Otto, explain the route"
            val explanation = "Start by the station and walk down to the river. Cross the bridge and follow the path."
            val change = "Otto, actually check the evening pickup instead"
            val answer = "Pickup at six."
            say(morning)
            startRun(1, "pickup")
            say(aside)
            say(unnamed)
            say("Otto") // A bare name cannot claim two different thoughts.
            say(route)
            startRun(2, "route")
            assertEquals(listOf(morning, route), bot.delivered.map { it.text })
            assertTrue(effects.isEmpty() && bot.turnStops.isEmpty())

            voice.holdPlayback = true
            bot.botSays("otto", "route-answer", explanation, turnId = "route")
            bot.turnCompleted("otto", "route")
            val playing = call.saidLine(explanation)
            call.waitFor("the route is playing") {
                voice.playingId == playing.utteranceId && runtime.state.value.phase == CallPhase.Speaking
            }
            say(change)
            val warning = call.saidLine("I asked that one to stop")
            call.waitFor("the stop warning replaces the route") { voice.playingId == warning.utteranceId }
            assertEquals(1, voice.ducks.get())
            assertEquals(listOf("otto" to "pickup"), bot.turnStops)
            voice.finish(warning.utteranceId)
            bot.approvalRequested("otto", "obsolete", "confirm morning pickup", turnId = "pickup")
            bot.turnCompleted("otto", "pickup", outcome = "cancelled")
            val offer = call.saidLine("Stopped that one")
            assertTrue("use my correction" in offer.text)
            call.waitFor("the offer starts") {
                voice.playingId == offer.utteranceId && runtime.state.value.lines.any { it.text == offer.text }
            }
            voice.finish(offer.utteranceId)
            call.waitFor("the offer finishes") { runtime.state.value.phase == CallPhase.Listening }
            assertTrue(effects.isEmpty())
            assertEquals(listOf(morning, route), bot.delivered.map { it.text })

            voice.holdPlayback = false
            say("Otto, I checked, use my correction")
            startRun(3, "replacement")
            bot.approvalRequested("otto", "locked", "confirm pickup time", turnId = "replacement")
            val card = call.saidLine("Otto wants to")
            assertTrue("confirm pickup time" in card.text && "on the phone" in card.text)
            call.waitFor("the phone-only notice finishes") {
                runtime.state.value.lines.any { it.text == card.text } && voice.playingId == null &&
                    runtime.state.value.phase == CallPhase.Waiting
            }
            bot.dropConnection()
            bot.approvalExpired("otto", "locked")
            bot.botSays("otto", "pickup-answer", answer, turnId = "replacement")
            bot.turnCompleted("otto", "replacement")
            call.waitFor("the resumed stream delivers the answer") {
                voice.said.any { it.text == answer } && voice.playingId == null && runtime.state.value.phase == CallPhase.Listening
            }
            assertTrue(bot.streamRequests.size >= 2 && (bot.streamRequests.last()?.seq ?: 0L) > 0L)
            say("Otto, goodbye")
            call.waitFor("voice goodbye ends the call") { runtime.state.value.phase == CallPhase.Ended }

            val expected = listOf(morning, route, change)
            assertEquals(expected.map { "otto" to it }, bot.voiceTurns.map { it.first to it.second })
            assertEquals(3, receipts.map { it.clientMessageId }.distinct().size)
            assertEquals(expected, bot.delivered.map { it.text })
            assertEquals(listOf("lookup"), effects)
            assertEquals(listOf("otto" to "pickup"), bot.turnStops)
            assertTrue(bot.answers.isEmpty())
            val history = runBlocking { bot.history("otto", null, 100).messages }
            assertEquals(expected, history.filter { it.fromBurooj }.map { it.text })
            assertEquals(listOf(explanation, answer), history.filterNot { it.fromBurooj }.map { it.text })
            val lines = runtime.state.value.lines
            assertEquals(1, lines.count { it.speaker == Speaker.Burooj && it.text == change })
            assertEquals(1, voice.said.count { it.text == offer.text })
            assertEquals(1, voice.said.count { it.text == answer })
            for (privateWords in listOf(aside, unnamed, "confirm morning pickup")) {
                assertTrue(voice.said.none { privateWords in it.text })
                assertTrue(lines.none { privateWords in it.text })
            }
        }
    }
}
