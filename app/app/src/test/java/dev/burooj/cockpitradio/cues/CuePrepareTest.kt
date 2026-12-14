package dev.burooj.cockpitradio.cues

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** A call has the cues in memory even when another part of the app rendered them first. */
class CuePrepareTest {
    private val clip = Clip(24_000, ShortArray(10))

    @Test
    fun `cues rendered by someone else while we waited are still loaded`() = runBlocking {
        // The app's own pass was already rendering when the call asked: our load finds nothing,
        // our render finds nothing left to do, and the files are there by then.
        var rendered = false
        val published = mutableListOf<Set<String>>()

        prepareClips(
            load = { if (rendered) mapOf("done" to clip) else emptyMap() },
            render = { rendered = true; emptyList() },
            publish = { published += it.keys },
        )

        assertEquals(setOf("done"), published.last())
    }

    @Test
    fun `what is rendered already is playable at once, before rendering`() = runBlocking {
        val published = mutableListOf<Set<String>>()

        prepareClips(load = { mapOf("done" to clip) }, render = { listOf("working") }, publish = { published += it.keys })

        assertEquals(setOf("done"), published.first())
    }
}
