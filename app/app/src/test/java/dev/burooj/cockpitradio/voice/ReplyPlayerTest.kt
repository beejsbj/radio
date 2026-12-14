package dev.burooj.cockpitradio.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** T-224: the player speaks what it is handed, in order, in the bot's voice; and says so when it can't. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplyPlayerTest {
    private class FakeVoice(private val listener: SpeechListener, private val models: Boolean) : ReplyVoice {
        val spoken = mutableListOf<Triple<String, String, String>>()
        override suspend fun prepare(): Boolean {
            if (!models) listener.onNeedsDownload(150_000_000, mobile = true)
            return models
        }
        override fun speak(utteranceId: String, text: String, voice: String) {
            spoken += Triple(utteranceId, text, voice)
            listener.onFinished(utteranceId)
        }
        override fun stop() = Unit
        override fun release() = Unit
    }

    private class Rig(scope: kotlinx.coroutines.test.TestScope, models: Boolean) {
        lateinit var voice: FakeVoice
        var idle = 0
        val problems = mutableListOf<String>()
        val player = ReplyPlayer(
            scope.backgroundScope,
            newVoice = { FakeVoice(it, models).also { v -> voice = v } },
            voiceFor = { bot -> "voice-of-$bot" },
            onIdle = { idle++ },
            onProblem = { problems += it },
        )
    }

    @Test fun `replies are spoken one after another, in the bot's voice, and the player says when it is idle`() = runTest {
        val rig = Rig(this, models = true)
        rig.player.play("otto", "r1", "First.")
        rig.player.play("otto", "r2", "Second.")
        runCurrent()

        assertEquals(listOf(Triple("r1", "First.", "voice-of-otto"), Triple("r2", "Second.", "voice-of-otto")), rig.voice.spoken)
        assertTrue("idle was reported after the queue emptied", rig.idle >= 1)
        assertNull(rig.player.state.value.playing)
        assertTrue(rig.problems.isEmpty())
    }

    @Test fun `with the speech models missing nothing is spoken, the problem is reported in words, and the player goes idle`() = runTest {
        val rig = Rig(this, models = false)
        rig.player.play("otto", "r1", "First.")
        runCurrent()

        assertTrue(rig.voice.spoken.isEmpty())
        assertEquals(1, rig.problems.size)
        assertTrue(rig.problems.single().contains("150 MB"))
        assertNotNull(rig.player.state.value.notice)
        assertEquals("a service waiting on the player can stop", 1, rig.idle)
    }

    @Test fun `an empty reply is not spoken`() = runTest {
        val rig = Rig(this, models = true)
        rig.player.play("otto", "r1", "   ")
        runCurrent()
        assertEquals(0, rig.idle)
    }

    /** A voice that keeps speaking until it is stopped, like a long reply on a headset. */
    private class LongVoice(private val listener: SpeechListener) : ReplyVoice {
        val spoken = mutableListOf<String>()
        var stops = 0
        private var current: String? = null
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) { spoken += utteranceId; current = utteranceId }
        override fun stop() { stops++; current?.let { listener.onFinished(it) }; current = null }
        override fun release() = Unit
    }

    @Test fun `hushing stops the reply that is playing and drops the ones waiting, so nothing plays after`() = runTest {
        lateinit var voice: LongVoice
        var idle = 0
        val player = ReplyPlayer(backgroundScope, newVoice = { LongVoice(it).also { v -> voice = v } }, voiceFor = { "" }, onIdle = { idle++ })
        player.play("otto", "r1", "First, long.")
        player.play("otto", "r2", "Second.")
        player.play("otto", "r3", "Third.")
        runCurrent()
        assertEquals(listOf("r1"), voice.spoken)

        player.hush()
        runCurrent()
        assertEquals("the one playing was stopped", 1, voice.stops)
        assertEquals("nothing from the queue played", listOf("r1"), voice.spoken)
        assertNull(player.state.value.playing)
        assertTrue("a service waiting on the player can stop", idle >= 1)

        player.play("otto", "r4", "After the call.")
        runCurrent()
        assertEquals("a reply handed over later still plays", listOf("r1", "r4"), voice.spoken)
    }

    @Test fun `a call that starts while a reply is playing hushes it, and a call already running at the start does too`() = runTest {
        val calls = kotlinx.coroutines.flow.MutableStateFlow(false)
        var hushed = 0
        val job = launch { hushWhileCallRuns(calls) { hushed++ } }
        runCurrent()
        assertEquals(0, hushed)
        calls.value = true
        runCurrent()
        assertEquals(1, hushed)
        calls.value = false
        runCurrent()
        assertEquals("ending the call hushes nothing more", 1, hushed)
        job.cancel()

        val already = kotlinx.coroutines.flow.MutableStateFlow(true)
        val job2 = launch { hushWhileCallRuns(already) { hushed++ } }
        runCurrent()
        assertEquals(2, hushed)
        job2.cancel()
    }

    @Test fun `a reply hushed while its voice is looked up is not spoken`() = runTest {
        lateinit var voice: LongVoice
        val lookup = kotlinx.coroutines.CompletableDeferred<String>()
        val player = ReplyPlayer(backgroundScope, newVoice = { LongVoice(it).also { v -> voice = v } }, voiceFor = { lookup.await() })
        player.play("otto", "r1", "Reply.")
        runCurrent()
        player.hush() // a call starts while the bot's voice is being looked up over the network
        lookup.complete("")
        runCurrent()
        assertEquals("hushed before it spoke, so nothing is spoken", emptyList<String>(), voice.spoken)
    }

    /** Audio that, once started, goes on until it is stopped; stopping before it started does nothing, as on a phone. */
    private class RacyVoice(private val listener: SpeechListener) : ReplyVoice {
        var current: String? = null
        var onSpeak: () -> Unit = {}
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) { onSpeak(); current = utteranceId }
        override fun stop() { current?.let { listener.onFinished(it) }; current = null }
        override fun release() = Unit
    }

    @Test fun `a hush that lands after the epoch check but before the voice starts does not leave the reply speaking`() = runTest {
        lateinit var voice: RacyVoice
        lateinit var player: ReplyPlayer
        player = ReplyPlayer(backgroundScope, newVoice = { RacyVoice(it).also { v -> voice = v; v.onSpeak = { player.hush() } } }, voiceFor = { "" })
        player.play("otto", "r1", "A reply.")
        runCurrent()

        assertNull("the reply that was hushed as it started is not left speaking", voice.current)
        assertNull(player.state.value.playing)
    }

    /** A voice that, while it is being started, has another thread hush the player, and sees whether the hush could get in. */
    private class GapVoice(private val listener: SpeechListener, private val hushFromAnotherThread: () -> Unit) : ReplyVoice {
        var current: String? = null
        var hushGotInWhileStarting: Boolean? = null
        var thread: Thread? = null
        override suspend fun prepare() = true
        override fun speak(utteranceId: String, text: String, voice: String) {
            val t = Thread { hushFromAnotherThread() }
            thread = t
            t.start()
            t.join(200)
            hushGotInWhileStarting = !t.isAlive
            current = utteranceId
        }
        override fun stop() { current?.let { listener.onFinished(it) }; current = null }
        override fun release() = Unit
    }

    @Test fun `a hush from another thread waits while the voice is being started, then stops it, so it never lands in between`() = runTest {
        lateinit var voice: GapVoice
        lateinit var player: ReplyPlayer
        player = ReplyPlayer(backgroundScope, newVoice = { GapVoice(it) { player.hush() }.also { v -> voice = v } }, voiceFor = { "" })
        player.play("otto", "r1", "A reply.")
        runCurrent()
        voice.thread!!.join(2_000)
        runCurrent()

        assertEquals("the hush had to wait for the start to finish", false, voice.hushGotInWhileStarting)
        assertNull("and then it stopped the reply", voice.current)
        assertNull(player.state.value.playing)
    }
}
