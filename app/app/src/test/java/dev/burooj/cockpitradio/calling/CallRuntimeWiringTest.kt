package dev.burooj.cockpitradio.calling

import android.content.Context
import dev.burooj.cockpitradio.call.OwnVoice
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-345 (a), from Sonnet's review of #46: the lock and ducking wiring inside [CallRuntime] itself, which no test built
 * before. A whole runtime runs on [CallRuntimeHarness]: a fake gateway, a fake audio front, the lock as a switch.
 *
 * Each test pins one wiring point; breaking it turns that test red:
 *  - `startedLocked` passed to the engine as the call starts (both ways);
 *  - the ticker telling the engine the phone has locked (`LockChanges` into `CallEvent.PhoneLocked`);
 *  - `lockedNow` given to `CardAnswers`: without it a spoken yes could approve while the phone is locked;
 *  - `cutIfDucked` passed from the engine's `CallAction.Speak` to the front.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class CallRuntimeWiringTest {
    private val call = CallRuntimeHarness()

    @After fun tearDown() = call.close()

    private fun approvalAsked() = call.backend.approvalRequested("otto", "a1", "rm -r /tmp/x")
    private fun reading() = call.saidLine("Otto wants to")

    @Test fun savedStrictAdmissionHoldsSilentlyAndReleasesOnce() {
        val prefs = call.app.getSharedPreferences("strict-call", Context.MODE_PRIVATE)
        prefs.edit().putString("without_judge", "NameOnly").apply()
        call.locked.set(true)
        val runtime = call.start(
            settings = FeelStore(prefs).current.callSettings(),
            judge = callJudge(call.backend),
            ownVoice = OwnVoiceProfile("synthetic", 1, listOf(1f), 0, 30f),
        )
        call.says("read the list", OwnVoice.Burooj)
        call.waitFor("the gate closes without sending") {
            runtime.state.value.phase == CallPhase.GateClosed || call.backend.voiceTurns.isNotEmpty()
        }
        assertTrue(call.backend.voiceTurns.isEmpty())
        for (voice in listOf(OwnVoice.SomeoneElse, OwnVoice.Unjudged)) {
            call.says("Otto", voice)
            // The probe runs on the same serial queue after the segment and turn verdict.
            // Check dispatch too, so a slow backend cannot hide a premature release.
            val marker = "processed-$voice"
            runtime.speakForProbe(marker, marker)
            call.saidLine(marker)
            assertTrue("$voice released the hold", call.voice.turns.isEmpty())
            assertTrue(call.backend.voiceTurns.isEmpty())
            assertEquals(CallPhase.GateClosed, runtime.state.value.phase)
        }
        call.says("Otto", OwnVoice.Burooj)
        call.waitFor("Otto receives the held turn") { call.backend.voiceTurns.isNotEmpty() }
        approvalAsked()
        assertTrue(reading().text.endsWith("on the phone."))
        assertEquals(listOf("read the list"), call.voice.turns.toList())
        assertEquals(listOf("otto" to "read the list"), call.backend.voiceTurns.map { it.first to it.second })
        assertTrue(call.backend.answers.isEmpty())
    }

    @Test fun `a call started unlocked asks for a yes or no`() {
        call.start(startedLocked = false)
        approvalAsked()

        val read = reading().text
        assertTrue(read, read.endsWith("Yes or no?"))
    }

    @Test fun `a call started locked reads the card as being on the phone`() {
        // Still locked: the ticker has nothing to tell, so only the start says the call is locked.
        call.locked.set(true)
        call.start(startedLocked = true)
        approvalAsked()

        val read = reading().text
        assertTrue(read, read.endsWith("on the phone."))
        assertFalse(read, read.contains("Yes or no?"))
    }

    @Test fun `the ticker tells the engine the phone locked mid-call, so the next card invites only a no`() {
        call.start(startedLocked = false)
        call.locked.set(true)
        // The ticker runs every second: wait for two of its checks, so one has seen the lock.
        call.justAfterALockTick()
        call.justAfterALockTick()
        approvalAsked()

        // An approval read while locked needs the phone to approve, and invites only a no (T-345 item 3, #61).
        val read = reading().text
        assertTrue(read, read.endsWith("It needs the phone to approve. Say no to turn it down."))
        assertFalse(read, read.contains("Yes or no?"))
    }

    @Test fun `a yes said after the phone locked, before the engine heard of it, is never sent`() {
        call.start(startedLocked = false)
        approvalAsked()
        val read = reading()
        assertTrue(read.text, read.text.endsWith("Yes or no?"))

        // The screen goes dark as he answers, just after a tick: only the check at the answer can catch it.
        call.justAfterALockTick()
        call.locked.set(true)
        call.says("yes")

        call.saidLine("The phone is locked")
        assertEquals("nothing reached the bot's card", emptyList<Triple<String, String, String>>(), call.backend.answers.toList())
    }

    @Test fun `a card's reading is asked to stop if another app ducks it, and an ordinary reply is not`() {
        call.start(startedLocked = false)
        // His turn's reply first: an ordinary one, before any card is open.
        call.says("how's it going")
        call.waitFor("his turn reaches the bot") { call.backend.voiceTurns.toList().isNotEmpty() }
        val sent = call.backend.voiceTurns.toList().last().third
        call.backend.turnStarted("otto", "t2", sent)
        call.backend.botSays("otto", "m2", "All good.", turnId = "t2")
        call.backend.turnCompleted("otto", "t2")
        assertFalse("a reply plays on under a duck", call.saidLine("All good").cutIfDucked)

        approvalAsked()
        assertTrue("the card's reading is cut if ducked", reading().cutIfDucked)
    }
}
