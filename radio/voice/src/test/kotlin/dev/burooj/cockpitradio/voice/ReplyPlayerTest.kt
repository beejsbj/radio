package dev.burooj.cockpitradio.voice

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

class ReplyPlayerTest {
    /** A speaker that plays everything at once, or only when [open]ed. */
    private class FakeTrack(
        val rate: Int,
        @Volatile var open: Boolean,
    ) : PcmTrack {
        val sound = CopyOnWriteArrayList<Short>()

        @Volatile var loudness = -1f

        @Volatile var closed = false

        override val head: Long get() = if (open) sound.size.toLong() else 0

        override fun heard(): PlayedSound.Heard? = null

        override fun setVolume(volume: Float) {
            loudness = volume
        }

        override fun write(
            samples: ShortArray,
            offset: Int,
            count: Int,
        ): Int {
            sound += samples.slice(offset until offset + count)
            return count
        }

        override fun close() {
            closed = true
        }
    }

    private val tracks = CopyOnWriteArrayList<FakeTrack>()
    private var stats: ReplyPlayer.Stats? = null

    private fun player(open: Boolean = true) =
        ReplyPlayer(openTrack = { FakeTrack(it, open).also(tracks::add) }, onDone = { stats = it })

    private fun until(done: () -> Boolean) {
        val limit = System.nanoTime() + 3_000_000_000L
        while (!done()) {
            check(System.nanoTime() < limit) { "timed out" }
            Thread.sleep(2)
        }
    }

    private fun sound(
        from: Int,
        count: Int,
    ) = ShortArray(count) { (from + it).toShort() }

    @Test
    fun `sentences play in order on one track, and the reply ends once heard`() {
        val player = player()
        val order = CopyOnWriteArrayList<String>()
        player.play(sound(0, 1_000), 16_000)
        player.mark(500) { order += "first" }
        player.mark(player.end) { order += "second" }
        player.play(sound(1_000, 1_000), 16_000)
        runBlocking { withTimeout(3_000) { assertEquals(null, player.drain()) } }
        assertEquals(1, tracks.size)
        assertEquals((0 until 2_000).map { it.toShort() }, tracks[0].sound.toList())
        assertEquals(listOf("first", "second"), order.toList())
        assertTrue(tracks[0].closed)
        assertEquals(125L, stats?.playedMs)
    }

    @Test
    fun `fading changes the sound already playing`() {
        val player = player(open = false)
        player.play(sound(0, 1_000), 16_000)
        until { tracks.isNotEmpty() && tracks[0].sound.size == 1_000 }
        player.setVolume(0.2f)
        assertEquals(0.2f, tracks[0].loudness)
        player.stop()
    }

    @Test
    fun `stop is silence at once and nothing left over runs`() {
        val player = player(open = false)
        val late = CopyOnWriteArrayList<String>()
        player.play(sound(0, 1_000), 16_000)
        player.mark(1_000) { late += "too late" }
        until { tracks.isNotEmpty() }
        player.stop()
        assertTrue(tracks[0].closed)
        player.play(sound(5, 10), 16_000)
        until { tracks.size == 2 }
        tracks[1].open = true
        runBlocking { withTimeout(3_000) { player.drain() } }
        assertEquals(2, tracks.size)
        assertEquals(emptyList<String>(), late.toList())
    }

    @Test
    fun `sound at another rate waits for what is playing`() {
        val player = player(open = false)
        player.play(sound(0, 100), 16_000)
        player.play(sound(0, 100), 24_000)
        until { tracks.isNotEmpty() && tracks[0].sound.size == 100 }
        Thread.sleep(60)
        assertEquals(1, tracks.size)
        tracks[0].open = true
        until { tracks.size == 2 }
        assertTrue(tracks[0].closed)
        assertEquals(24_000, tracks[1].rate)
        player.stop()
    }

    @Test
    fun `a short sound in a gap of the reply doesn't lose what the rest of the reply sounds like`() {
        val own = OwnVoice()
        val startedAt = System.nanoTime()

        class Clocked : PcmTrack {
            @Volatile var written = 0L

            @Volatile var closed = false
            override val head: Long get() = written

            override fun heard() = PlayedSound.Heard(16, startedAt + 1_000_000)

            override fun setVolume(volume: Float) = Unit

            override fun write(
                samples: ShortArray,
                offset: Int,
                count: Int,
            ): Int = count.also { written += it }

            override fun close() {
                closed = true
            }
        }
        val replyTracks = CopyOnWriteArrayList<Clocked>()
        val reply = ReplyPlayer({ Clocked().also(replyTracks::add) }, own.sound)
        val out = FloatArray(512)

        fun playSecond() {
            reply.play(ShortArray(16_000) { 8_000 }, 16_000)
            until { reply.waitingMs() == 0L && replyTracks.last().written == 16_000L }
        }
        playSecond()
        until { own.sound.read(startedAt + 500_000_000L, out) }

        val sound = Clocked()
        Sounds(own) { sound }.play(Sound.WORKING)
        until { sound.closed }
        reply.play(ShortArray(16_000) { 8_000 }, 16_000)
        until { replyTracks.size == 2 && replyTracks[1].written == 16_000L }
        assertTrue(replyTracks[0].closed)
        until { own.sound.read(startedAt + 500_000_000L, out) }
        reply.stop()
    }
}
