package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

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
        call.waitFor("the reading finished") {
            val state = call.runtime.state.value
            state.lines.any { it.text == read } && state.phase == CallPhase.Listening
        }

        call.locked.set(false)
        repeat(2) { call.justAfterALockTick() }
        call.says("yes")

        call.waitFor("Radio explains the refusal") { call.voice.said.size >= 2 }
        assertEquals(
            "I didn't approve it. The screen was off or locked when I asked. It's on the phone.",
            call.voice.said[1].text,
        )
        assertTrue(call.backend.answers.isEmpty() && call.backend.voiceTurns.isEmpty())
    }

    @Test fun `screen going dark during synthesis replaces the invitation before first playback even between polls`() {
        val runtime = call.start(startedLocked = false, waitForTick = { awaitCancellation() })
        call.voice.holdPlayback = true
        call.voice.beforeFirstFrame = { call.locked.set(true) }
        approvalAsked()
        val invitation = reading()
        assertTrue(invitation.text.endsWith("Yes or no?"))
        call.waitFor("first audible card") {
            val playing = call.voice.said.singleOrNull { it.utteranceId == call.voice.playingId }
            playing != null && runtime.state.value.lines.any { it.text == playing.text }
        }
        val audible = call.voice.said.single { it.utteranceId == call.voice.playingId }
        assertTrue(audible.text, audible.text.endsWith("It needs the phone to approve. Say no to turn it down."))
        assertEquals(listOf(audible.utteranceId), call.voice.startedIds.toList())
        call.voice.finish(audible.utteranceId)
        call.waitFor("reading finished") { runtime.state.value.phase != CallPhase.Speaking }
        call.locked.set(false)
        call.says("yes")
        call.waitFor("the approval stays on the phone") {
            call.voice.said.any { it.text.contains("didn't approve it") }
        }
        assertTrue(call.backend.answers.isEmpty())
    }

    @Test fun `a renewed wake reads the lock before releasing a waiting approval`() {
        // Hold the regular poll and deliver only the renewed ten-second wake.
        val wakes = LinkedBlockingQueue<CompletableDeferred<Unit>>()
        val unlockPoll = CompletableDeferred<Unit>()
        val runtime = call.start(startedLocked = false, waitForTick = { ms ->
            if (ms == 1_000L && !unlockPoll.isCompleted) {
                unlockPoll.await()
            } else if (ms == 10_000L) {
                val wake = CompletableDeferred<Unit>()
                wakes.add(wake)
                wake.await()
            } else awaitCancellation()
        })
        val bot = call.backend
        call.voice.holdPlayback = true
        bot.approvalRequested("otto", "first", "add oats")
        val first = reading()
        assertTrue(first.text, first.text.endsWith("Yes or no?"))
        call.waitFor("reading the first card") {
            call.voice.playingId == first.utteranceId && runtime.state.value.lines.any { it.text == first.text }
        }

        call.says("stop")
        call.waitFor("the caller stops the reading") { call.voice.playingId == null }
        checkNotNull(wakes.poll(5, TimeUnit.SECONDS)) { "no initial wake" }
        bot.approvalRequested("otto", "second", "add milk")
        call.says("Otto, what about Friday")
        call.waitFor("the follow-up reaches Otto") { bot.voiceTurns.size == 1 }
        val renewed = checkNotNull(wakes.poll(5, TimeUnit.SECONDS)) { "no renewed wake" }

        // No periodic poll between the last unlocked state and the renewed wake.
        assertFalse(call.voice.said.any { "add milk" in it.text })
        call.locked.set(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        renewed.complete(Unit)
        call.waitFor("the second card is read") { call.voice.said.any { "add milk" in it.text } }
        val second = call.voice.said.single { "add milk" in it.text }
        assertTrue(second.text, second.text.endsWith("It needs the phone to approve. Say no to turn it down."))
        call.waitFor("reading the second card") {
            call.voice.playingId == second.utteranceId && runtime.state.value.lines.any { it.text == second.text }
        }
        call.voice.finish(second.utteranceId)
        call.waitFor("the caller can answer") { runtime.state.value.phase != CallPhase.Speaking }
        val before = call.lockChecks.get()
        call.locked.set(false)
        unlockPoll.complete(Unit)
        call.waitFor("the lock has been checked again") { call.lockChecks.get() > before }
        call.says("yes")
        call.waitFor("the approval stays on the phone") {
            call.voice.said.any { it.text.contains("didn't approve it") }
        }
        assertTrue("no approval sent after unlock", bot.answers.isEmpty())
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
