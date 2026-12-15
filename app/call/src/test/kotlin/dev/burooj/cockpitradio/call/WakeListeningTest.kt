package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-220: when wake listening may capture the microphone, and which bot a wake phrase reaches.
 *
 * The privacy criterion is "with no headset and the default setting, the microphone is not captured
 * at all". It is tested here two ways: the policy says no for every combination of the other inputs,
 * and a [WakeListener] driven through a whole day of events never asks for a capture.
 */
class WakeListeningTest {
    private val everythingElse = listOf(true, false)

    @Test
    fun `with no headset and the default setting the policy never listens, whatever else is true`() {
        for (micAllowed in everythingElse) for (callRunning in everythingElse) {
            val inputs = ListeningInputs(
                setting = WakeListening.WithHeadset, headsetOrCar = false, micAllowed = micAllowed, callRunning = callRunning,
            )
            assertFalse("micAllowed=$micAllowed callRunning=$callRunning", ListeningPolicy.shouldListen(inputs))
        }
        assertEquals("the default setting is the headset one", WakeListening.WithHeadset, ListeningInputs().setting)
        assertFalse("a fresh phone state does not listen", ListeningPolicy.shouldListen(ListeningInputs()))
    }

    @Test
    fun `nothing listens while its notification cannot be shown, whatever the setting`() {
        for (setting in WakeListening.entries) for (headset in everythingElse) {
            val inputs = ListeningInputs(setting, headsetOrCar = headset, micAllowed = true, notificationShown = false)
            assertFalse("setting=$setting headset=$headset", ListeningPolicy.shouldListen(inputs))
        }
    }

    @Test
    fun `a listener closes its capture when the notification is blocked, and opens it again when it is back`() {
        var opened = 0
        var closed = 0
        val listener = WakeListener(openCapture = { opened++; WakeCapture { closed++ } }, onWake = { true })
        val ready = ListeningInputs(WakeListening.Always, micAllowed = true)

        listener.update(ready.copy(notificationShown = false))
        assertEquals("never opened while blocked", 0, opened)

        listener.update(ready)
        assertTrue(listener.listening)
        listener.update(ready.copy(notificationShown = false))
        assertFalse(listener.listening)
        assertEquals(1, closed)

        listener.update(ready)
        assertEquals(2, opened)
    }

    @Test
    fun `with a headset connected the default setting listens`() {
        assertTrue(ListeningPolicy.shouldListen(ListeningInputs(headsetOrCar = true, micAllowed = true)))
    }

    @Test
    fun `always on listens with no headset, off never does`() {
        assertTrue(ListeningPolicy.shouldListen(ListeningInputs(WakeListening.Always, headsetOrCar = false, micAllowed = true)))
        for (headset in everythingElse) {
            assertFalse(ListeningPolicy.shouldListen(ListeningInputs(WakeListening.Off, headsetOrCar = headset, micAllowed = true)))
        }
    }

    @Test
    fun `nothing listens without the microphone permission, or while a call has the microphone`() {
        for (setting in WakeListening.entries) {
            assertFalse(ListeningPolicy.shouldListen(ListeningInputs(setting, headsetOrCar = true, micAllowed = false)))
            assertFalse(ListeningPolicy.shouldListen(ListeningInputs(setting, headsetOrCar = true, micAllowed = true, callRunning = true)))
        }
    }

    /** A capture the test can count. */
    private class FakeMic {
        var opened = 0
        var open = 0
        /** The capture opened last, whose spotter a hit comes from. */
        var last: WakeCapture = WakeCapture { }
        fun capture(): WakeCapture {
            opened++
            open++
            var closed = false
            return WakeCapture { if (!closed) { closed = true; open-- } }.also { last = it }
        }
    }

    @Test
    fun `a listener never opens the microphone with no headset and the default setting, across a day of changes`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { true }
        val day = listOf(
            ListeningInputs(micAllowed = false),
            ListeningInputs(micAllowed = true),
            ListeningInputs(micAllowed = true, callRunning = true),
            ListeningInputs(micAllowed = true, callRunning = false),
            ListeningInputs(WakeListening.Off, headsetOrCar = false, micAllowed = true),
            ListeningInputs(WakeListening.WithHeadset, headsetOrCar = false, micAllowed = true),
        )
        for (inputs in day) listener.update(inputs)
        // Even a hit that somehow reaches the listener (a stale callback) opens nothing.
        listener.heard(mic.last, WakeTarget("otto", "Otto"))

        assertEquals("the microphone was never opened", 0, mic.opened)
        assertFalse(listener.listening)
    }

    @Test
    fun `the microphone opens when a headset connects and closes when it goes`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { true }
        listener.update(ListeningInputs(micAllowed = true))
        assertEquals(0, mic.opened)

        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        assertTrue(listener.listening)
        assertEquals(1, mic.open)

        // The same state reported again doesn't open a second capture.
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        assertEquals(1, mic.opened)

        listener.update(ListeningInputs(headsetOrCar = false, micAllowed = true))
        assertFalse(listener.listening)
        assertEquals("the capture is released", 0, mic.open)
    }

    @Test
    fun `always on listens with no headset, and switching it back to the default shuts the microphone`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { true }
        listener.update(ListeningInputs(WakeListening.Always, micAllowed = true))
        assertTrue(listener.listening)
        listener.update(ListeningInputs(WakeListening.WithHeadset, micAllowed = true))
        assertFalse(listener.listening)
        assertEquals(0, mic.open)
    }

    @Test
    fun `a wake phrase closes the microphone for the call and the listener stays shut until the call is over`() {
        val mic = FakeMic()
        val woken = mutableListOf<WakeTarget>()
        val listener = WakeListener(mic::capture) { woken += it; true }
        val headset = ListeningInputs(headsetOrCar = true, micAllowed = true)
        listener.update(headset)

        listener.heard(mic.last, WakeTarget("rose", "Rose"))
        assertEquals(listOf(WakeTarget("rose", "Rose")), woken)
        assertEquals("the call gets the microphone at once", 0, mic.open)

        // The headset reconnecting before the call is up must not take the microphone back.
        listener.update(headset)
        assertEquals(0, mic.open)

        listener.update(headset.copy(callRunning = true))
        assertEquals(0, mic.open)
        listener.update(headset)
        assertEquals("the call is over: listening again", 1, mic.open)
    }

    @Test
    fun `a hit that arrives after the microphone closed starts nothing`() {
        val mic = FakeMic()
        val woken = mutableListOf<WakeTarget>()
        val listener = WakeListener(mic::capture) { woken += it; true }
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        listener.update(ListeningInputs(headsetOrCar = false, micAllowed = true))

        listener.heard(mic.last, WakeTarget("otto", "Otto"))

        assertEquals(emptyList<WakeTarget>(), woken)
    }

    @Test
    fun `a call that could not start leaves the listener listening again`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { false }
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))

        listener.heard(mic.last, WakeTarget("otto", "Otto"))

        assertTrue(listener.listening)
        assertEquals(1, mic.open)
    }

    // PR #37 round 2: a capture that ended by itself (a read error, a failed spotter) is no longer listening.
    @Test
    fun `a capture that ended by itself leaves the listener not listening, and a later update may open a new one`() {
        val captures = mutableListOf<WakeCapture>()
        val listener = WakeListener({ object : WakeCapture { override fun close() = Unit }.also { captures += it } }) { true }
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        assertTrue(listener.listening)

        listener.captureStopped(captures.single())

        assertFalse("it says it is not listening", listener.listening)
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        assertEquals("and the retry opens another", 2, captures.size)
        assertTrue(listener.listening)
    }

    @Test
    fun `a stop reported by a capture that is no longer the open one is ignored`() {
        val captures = mutableListOf<WakeCapture>()
        val listener = WakeListener({ object : WakeCapture { override fun close() = Unit }.also { captures += it } }) { true }
        val headset = ListeningInputs(headsetOrCar = true, micAllowed = true)
        listener.update(headset)
        listener.update(headset.copy(headsetOrCar = false))
        listener.update(headset)

        listener.captureStopped(captures.first())

        assertTrue("the new capture is still open", listener.listening)
    }

    // T-293 (CodeRabbit e, PR #8): "the capture is open" is not "this hit came from it". A hit the old capture's thread
    // reports after a new capture opened must not start a call, or a call could start from audio heard before a change.
    @Test
    fun `a hit from a capture already replaced starts nothing, and the new capture stays open`() {
        val mic = FakeMic()
        val woken = mutableListOf<WakeTarget>()
        val listener = WakeListener(mic::capture) { woken += it; true }
        val headset = ListeningInputs(headsetOrCar = true, micAllowed = true)
        listener.update(headset)
        val old = mic.last
        listener.update(headset.copy(headsetOrCar = false))
        listener.update(headset)

        listener.heard(old, WakeTarget("otto", "Otto"))

        assertEquals(emptyList<WakeTarget>(), woken)
        assertTrue(listener.listening)
        assertEquals(1, mic.open)
    }

    // T-293 (CodeRabbit d, PR #8): the service backs off only for the capture that really stopped.
    @Test
    fun `a stop report says whether it was the open capture's`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { true }
        val headset = ListeningInputs(headsetOrCar = true, micAllowed = true)
        listener.update(headset)
        val old = mic.last
        listener.update(headset.copy(headsetOrCar = false))
        listener.update(headset)

        assertFalse("the old capture's report is stale", listener.captureStopped(old))
        assertTrue("the open capture's report is taken", listener.captureStopped(mic.last))
    }

    // Closing a capture waits for its thread, which may be waiting for the listener's lock to report a hit:
    // so the listener must not close it while holding the lock (it used to stall Main for a second).
    @Test
    fun `a capture is closed without the listener's lock held`() {
        lateinit var listener: WakeListener
        var lockFreeWhenClosed: Boolean? = null
        listener = WakeListener({
            WakeCapture {
                val probe = Thread { listener.listening }.apply { start() }
                probe.join(2_000)
                lockFreeWhenClosed = !probe.isAlive
            }
        }) { true }
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))

        listener.update(ListeningInputs(headsetOrCar = false, micAllowed = true))

        assertEquals(true, lockFreeWhenClosed)
    }

    @Test
    fun `a call a wake phrase asked for that never showed up as running does not leave the listener shut for good`() {
        val mic = FakeMic()
        val listener = WakeListener(mic::capture) { true }
        val headset = ListeningInputs(headsetOrCar = true, micAllowed = true)
        listener.update(headset)
        listener.heard(mic.last, WakeTarget("otto", "Otto"))
        listener.update(headset)
        assertEquals("waiting for the call", 0, mic.open)

        listener.abandonWake()

        assertTrue(listener.listening)
        assertEquals(1, mic.open)
    }

    // Each wake phrase reaches the right bot (spec user stories 1 to 3).
    private val table = listOf(
        WakePhrase("hey otto", "otto", "Otto"),
        WakePhrase("hey rose", "rose", "Rose"),
        WakePhrase("hey burooj inc", "burooj-inc", "Burooj Inc"),
    ) + WakeRouting.HERMES_PHRASES.map { WakePhrase(it, WakeRouting.HERMES_ID, "Hermes") }

    @Test
    fun `hey and a bot's name reach that bot`() {
        assertEquals(WakeTarget("otto", "Otto"), WakeRouting.target("hey otto", table))
        assertEquals(WakeTarget("rose", "Rose"), WakeRouting.target("Hey  Rose", table))
        assertEquals(WakeTarget("burooj-inc", "Burooj Inc"), WakeRouting.target("hey burooj inc", table))
    }

    @Test
    fun `radio, cockpit, CPR and Hermes all reach Hermes`() {
        for (phrase in listOf("hey radio", "hey cockpit", "hey cpr", "hey hermes")) {
            assertEquals(phrase, WakeTarget("hermes", "Hermes"), WakeRouting.target(phrase, table))
        }
    }

    @Test
    fun `a phrase the bundle does not list reaches no one`() {
        assertNull(WakeRouting.target("hey siri", table))
        assertNull(WakeRouting.target("otto", table))
    }

    /** The whole of it, as a call: a headset connects, "hey Rose" is heard, and Rose gets the first turn. */
    @Test
    fun `hey Rose with a headset on opens a call with Rose and Rose gets the turn`() {
        val rose = CallBot("rose", "Rose", voice = "af_nicole")
        val mic = FakeMic()
        var call: CallTimeline? = null
        val listener = WakeListener(mic::capture) { target ->
            call = CallTimeline(CallEngine("call-wake")).apply {
                burooj.handsFree = true
                backend.answers("rose", "Soup, mostly.")
                burooj.says("what's for dinner", fromMs = 2_000, toMs = 3_000)
                at(0) { CallEvent.CallStarted(it, CallBot(target.botId, target.botName, rose.voice), CallMode.Direct, CallSettings(handsFree = true)) }
            }
            true
        }
        listener.update(ListeningInputs(headsetOrCar = true, micAllowed = true))
        listener.heard(mic.last, WakeRouting.target("hey rose", table)!!)

        val timeline = call!!.run()

        assertEquals(listOf("rose" to "what's for dinner"), timeline.backend.received.map { it.botId to it.text })
        assertEquals(listOf("Soup, mostly."), timeline.speaker.spoken.map { it.text })
    }
}
