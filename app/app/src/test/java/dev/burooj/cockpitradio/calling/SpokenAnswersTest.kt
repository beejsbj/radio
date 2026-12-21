package dev.burooj.cockpitradio.calling

import android.app.KeyguardManager
import android.os.PowerManager
import dev.burooj.cockpitradio.backend.ContractCodec
import dev.burooj.cockpitradio.backend.ConversationEvent
import dev.burooj.cockpitradio.backend.Fixtures
import dev.burooj.cockpitradio.call.CallAction
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.CallEngine
import dev.burooj.cockpitradio.call.CallEvent
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.CallSettings
import dev.burooj.cockpitradio.call.RunEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-218 on the app's side: the plugin's recorded approval and question streams as the call engine sees them, the
 * only choices a spoken answer can send, and the lock state a call starts with.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class SpokenAnswersTest {
    private fun recorded(name: String): List<RunEvent> =
        Json.parseToJsonElement(Fixtures.read(name)).jsonArray.map { ContractCodec.decodeEvent(it.toString()) }.mapNotNull { it.toRunEvent() }

    @Test fun `a recorded approval reaches the call as its command, with its choices, and closes with Burooj's choice`() {
        val (_, requested, resolved) = recorded("stream-approval.json")
        assertEquals(
            RunEvent.ApprovalRequested("otto", "a_0000000000000001", "run rm -r /tmp/cockpit-t222, flagged as recursive delete",
                listOf("once", "session", "always", "deny"), turnId = "t_0000000000000001", clientTurnId = "c1"),
            requested,
        )
        // Hermes Agent's own prompt names Hermes; the call never reads it out.
        assertFalse((requested as RunEvent.ApprovalRequested).text.contains("Hermes"))
        assertEquals(RunEvent.CardClosed("otto", "a_0000000000000001", "once"), resolved)
    }

    @Test fun `a recorded question reaches the call with its choices, and closes with the answer`() {
        val (_, asked, answered) = recorded("stream-question.json")
        assertEquals(
            RunEvent.QuestionAsked("otto", "q_0000000000000001", "Which shift should I log today?",
                listOf("Afternoon 12-5", "Evening 5-9", "Full day"), multiSelect = false, turnId = "t_0000000000000001", clientTurnId = "c1"),
            asked,
        )
        assertEquals(RunEvent.CardClosed("otto", "q_0000000000000001", "Evening 5-9"), answered)
    }

    @Test fun `a card that expired or was withdrawn closes with no answer`() {
        assertEquals(RunEvent.CardClosed("otto", "a1", null),
            ConversationEvent.ApprovalResolved(1, "otto", "a1", choice = null, outcome = "expired").toRunEvent())
        assertEquals(RunEvent.CardClosed("otto", "q1", null),
            ConversationEvent.QuestionAnswered(2, "otto", "q1", answer = null, outcome = "withdrawn").toRunEvent())
    }

    @Test fun `a spoken answer approves once or denies, and a call started locked sends neither`() {
        assertEquals("once", CallRuntime.approvalChoice(approved = true, startedLocked = false))
        assertEquals("deny", CallRuntime.approvalChoice(approved = false, startedLocked = false))
        assertNull(CallRuntime.approvalChoice(approved = true, startedLocked = true))
        assertNull(CallRuntime.approvalChoice(approved = false, startedLocked = true))
    }

    @Test fun `a spoken answer is sent only while the phone is unlocked with its screen on, not only at the start`() {
        assertTrue(CallRuntime.mayAnswerByVoice(startedLocked = false, lockedNow = false))
        assertFalse(CallRuntime.mayAnswerByVoice(startedLocked = false, lockedNow = true)) // locked since the call began
        assertFalse(CallRuntime.mayAnswerByVoice(startedLocked = true, lockedNow = false))
        assertFalse(CallRuntime.mayAnswerByVoice(startedLocked = true, lockedNow = true))
        // T-345 item 3: a deny goes while locked, but never from a call started on a locked phone.
        assertTrue(CallRuntime.mayAnswerByVoice(startedLocked = false, lockedNow = true, denies = true))
        assertFalse(CallRuntime.mayAnswerByVoice(startedLocked = true, lockedNow = true, denies = true))
        assertFalse(CallRuntime.mayAnswerByVoice(startedLocked = true, lockedNow = false, denies = true))
    }

    /** What a call says when Otto asks for an approval, started as the runtime starts one, [startedLocked] or not. */
    private fun readingOfACallStarted(startedLocked: Boolean): List<String> {
        val otto = CallBot("otto", "Otto", voice = "af_heart")
        val engine = CallEngine("c1")
        val started = CallRuntime.callStarted(0, otto, CallMode.Direct, CallSettings(), ownVoice = false, startedLocked = startedLocked)
        return (engine.handle(started) + engine.handle(CallEvent.Run(5_000, RunEvent.ApprovalRequested("otto", "a_1", "add 'buy cat food' to tududi"))))
            .filterIsInstance<CallAction.Speak>().map { it.text }
    }

    // T-345 item 9: the runtime's start passes the lock state on. Without it the event's own default (locked) holds,
    // and no call ever asks a card by voice.
    @Test fun `a call the runtime starts on an unlocked phone asks the approval, and one started locked does not`() {
        assertEquals(listOf("Otto wants to add 'buy cat food' to tududi. Yes or no?"), readingOfACallStarted(startedLocked = false))
        assertEquals(listOf("Otto wants to add 'buy cat food' to tududi. Approve it on the phone."), readingOfACallStarted(startedLocked = true))
    }

    @Test fun `the phone counts as locked when the keyguard shows or the device needs its PIN`() {
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(false)
        keyguard.setIsDeviceLocked(false)
        assertFalse(CallService.phoneLocked(context))

        keyguard.setKeyguardLocked(true)
        assertTrue(CallService.phoneLocked(context))

        keyguard.setKeyguardLocked(false)
        keyguard.setIsDeviceLocked(true)
        assertTrue(CallService.phoneLocked(context))
    }

    @Test fun `a dark screen counts as locked, even before the keyguard is up`() {
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(false)
        keyguard.setIsDeviceLocked(false)
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        power.setIsInteractive(true)
        assertFalse(CallService.phoneLocked(context))

        power.setIsInteractive(false)
        assertTrue(CallService.phoneLocked(context))
    }
}
