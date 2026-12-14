package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.call.LiveReplyGate
import dev.burooj.cockpitradio.call.OutputRoute
import dev.burooj.cockpitradio.store.LiveVoiceReply
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * T-224: what an open conversation plays by itself. Only a reply that arrived live, that nothing has spoken,
 * while no call runs and audio stays private (or the speaker is allowed).
 */
class LiveRepliesTest {
    private val opened = Instant.parse("2026-12-13T10:00:00Z").toEpochMilli()
    private fun at(seconds: Long) = Instant.ofEpochMilli(opened + seconds * 1_000).toString()
    private fun reply(id: String, seconds: Long) = LiveVoiceReply("otto", id, "words of $id", at(seconds))

    private val headset = OutputRoute(headset = true, speakerOn = false)
    private val room = OutputRoute(headset = false, speakerOn = false)

    private suspend fun run(
        vararg replies: LiveVoiceReply,
        opened: Long = this.opened,
        heard: Set<String> = emptySet(),
        route: OutputRoute = headset,
        call: Boolean = false,
        gate: LiveReplyGate = LiveReplyGate(opened),
    ): List<String> {
        val played = mutableListOf<String>()
        playLiveReplies(flowOf(*replies), gate, isHeard = { it.messageId in heard }, route = { route }, callRunning = { call }, play = { played += it.messageId })
        return played
    }

    @Test fun `a reply that arrives live on a headset plays`() = runTest {
        assertEquals(listOf("r1"), run(reply("r1", 4)))
    }

    @Test fun `replies the stream replays after catch-up, made before the screen came on, do not play`() = runTest {
        assertEquals(emptyList<String>(), run(reply("old1", -3_600), reply("old2", -30)))
    }

    @Test fun `a reply a push already spoke does not play again when Burooj comes back to the screen`() = runTest {
        assertEquals(emptyList<String>(), run(reply("r1", 4), heard = setOf("r1")))
    }

    @Test fun `coming back later, the reply the first visit played is older than the second and does not play again`() = runTest {
        assertEquals(listOf("r1"), run(reply("r1", 4)))
        val secondVisit = opened + 600_000
        assertEquals(emptyList<String>(), run(reply("r1", 4), opened = secondVisit))
    }

    @Test fun `with no headset and the speaker off a live reply is left to its play button`() = runTest {
        assertEquals(emptyList<String>(), run(reply("r1", 4), route = room))
    }

    @Test fun `with the speaker allowed a live reply plays`() = runTest {
        assertEquals(listOf("r1"), run(reply("r1", 4), route = OutputRoute(headset = false, speakerOn = true)))
    }

    @Test fun `while a call runs nothing plays by itself`() = runTest {
        assertEquals(emptyList<String>(), run(reply("r1", 4), call = true))
    }

    @Test fun `two live replies play in the order they arrived, each once`() = runTest {
        assertEquals(listOf("a", "b"), run(reply("a", 4), reply("a", 4), reply("b", 9)))
    }
}
