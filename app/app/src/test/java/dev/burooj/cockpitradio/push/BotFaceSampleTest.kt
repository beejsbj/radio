package dev.burooj.cockpitradio.push

import org.junit.Assert.assertEquals
import org.junit.Test

/** PR #55 review (Opus 4): a large avatar is decoded at a fraction of its size, never below the face's. */
class BotFaceSampleTest {
    @Test fun `a 2048-pixel avatar for a 128-pixel face is read at a sixteenth, exactly the face`() {
        assertEquals(16, BotFaces.sampleSize(2048, 2048, 128))
    }

    @Test fun `the shorter side decides, and never goes below the face`() {
        assertEquals(4, BotFaces.sampleSize(4000, 600, 128))
        assertEquals(1, BotFaces.sampleSize(200, 200, 128))
    }

    @Test fun `a picture whose size is unknown is read whole`() {
        assertEquals(1, BotFaces.sampleSize(-1, -1, 128))
    }
}
