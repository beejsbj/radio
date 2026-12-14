package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The face Burooj picks for a bot (T-269) stays on the phone, and "Reset to default" gives the bot its own back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FaceChoicesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cook = Bot("cook", "Cook", null, "orange", null, false)

    @Test fun `a bot starts on its default face`() {
        val faces = FaceChoices.open(context)
        assertEquals("toque", faces.shapeFor(cook))
        assertFalse(faces.isChosen(cook.id))
    }

    @Test fun `a picked face is kept across a restart`() {
        FaceChoices.open(context).choose(cook.id, "octopus")
        val later = FaceChoices.open(context)
        assertEquals("octopus", later.shapeFor(cook))
        assertTrue(later.isChosen(cook.id))
    }

    @Test fun `reset to default forgets the pick, also after a restart`() {
        FaceChoices.open(context).choose(cook.id, "octopus")
        FaceChoices.open(context).reset(cook.id)
        val later = FaceChoices.open(context)
        assertEquals("toque", later.shapeFor(cook))
        assertFalse(later.isChosen(cook.id))
    }

    @Test fun `a stored face this version doesn't know falls back to the default`() {
        context.getSharedPreferences("bot_faces", Context.MODE_PRIVATE).edit().putString(cook.id, "unicorn").commit()
        assertEquals("toque", FaceChoices.open(context).shapeFor(cook))
    }
}
