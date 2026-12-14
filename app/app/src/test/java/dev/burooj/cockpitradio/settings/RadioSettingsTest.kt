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
    fun `cues are off and in the engine's default voice until changed`() {
        // Empty preferences, not the process's shared store: another test may have changed it.
        val prefs = context.getSharedPreferences("radio_settings_fresh", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        val settings = RadioSettings.create(prefs)

        assertEquals(false, settings.cuesEnabled.value)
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
        settings.setCuesEnabled(false)
        settings.setCueVoice("")
    }

    @Test
    fun `a cue voice stored before this build is cleared once, and a later choice is kept`() {
        val prefs = context.getSharedPreferences("radio_settings_migration", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("cue_voice", "ff_siwis").commit()

        val first = RadioSettings.create(prefs)
        assertEquals("the debug proof's voice is gone", RadioSettings.DEFAULT_CUE_VOICE, first.cueVoice.value)

        first.setCueVoice("af_heart")
        val second = RadioSettings.create(prefs)
        assertEquals("a voice chosen after the reset stays", "af_heart", second.cueVoice.value)
    }

    // A phone that stored the switch as on before cues became opt-in (the cue-latency proof sets it on)
    // gets it off, once: cues are experimental, and nobody who didn't choose them should hear them.
    @Test
    fun `a stored cues on is reset to off once, and a switch-on after that is kept`() {
        val prefs = context.getSharedPreferences("radio_settings_cues_reset", Context.MODE_PRIVATE)
        prefs.edit().clear().putBoolean("cues_enabled", true).commit()

        val first = RadioSettings.create(prefs)
        assertEquals("the stored on is gone", false, first.cuesEnabled.value)

        first.setCuesEnabled(true)
        val second = RadioSettings.create(prefs)
        assertEquals("his own choice after the reset stays", true, second.cuesEnabled.value)
    }
}
