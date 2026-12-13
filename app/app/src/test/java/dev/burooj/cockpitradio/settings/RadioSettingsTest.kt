package dev.burooj.cockpitradio.settings

import org.robolectric.RuntimeEnvironment
import android.content.Context
import dev.burooj.cockpitradio.cues.CueCatalog
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The cues switch and the cue voice survive the app being closed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RadioSettingsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `cues are on and in the engine's default voice until changed`() {
        context.getSharedPreferences("radio_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = RadioSettings.of(context)

        assertEquals(true, settings.cuesEnabled.value)
        assertEquals(RadioSettings.DEFAULT_CUE_VOICE, settings.cueVoice.value)
    }

    @Test
    fun `a change is kept in the preferences and shown at once`() {
        val settings = RadioSettings.of(context)

        settings.setCuesEnabled(false)
        settings.setCueVoice("af_bella")
        settings.rememberBots(listOf(CueCatalog.Named("rose", "Rose"), CueCatalog.Named("otto", "Otto")))

        assertEquals(false, settings.cuesEnabled.value)
        val prefs = context.getSharedPreferences("radio_settings", Context.MODE_PRIVATE)
        assertEquals(false, prefs.getBoolean("cues_enabled", true))
        assertEquals("af_bella", prefs.getString("cue_voice", null))
        assertEquals(listOf("otto", "rose"), settings.knownBots().map { it.id })
        assertEquals("Rose", settings.knownBots().last().name)
        settings.setCuesEnabled(true)
        settings.setCueVoice("")
    }
}
