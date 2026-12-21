package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.feel.FeelStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-220: the Feel page's wake switch (default: only with a headset or the car; or always on; or off) and
 * the button that offers Radio as the default assistant. Drawn by Compose under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class FeelWakeTest {
    @get:Rule val compose = createComposeRule()

    private fun store(): FeelStore = FeelStore(
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("feel-wake-test", Context.MODE_PRIVATE),
    )

    @Test
    fun `wake listening starts on the headset setting, and the choice is kept across a restart`() {
        assertEquals(WakeListening.WithHeadset, FeelSettings().wakeListening)
        assertEquals(WakeListening.WithHeadset, store().current.wakeListening)

        store().update { it.copy(wakeListening = WakeListening.Always) }

        assertEquals(WakeListening.Always, store().current.wakeListening)
    }

    @Test
    fun `the switch offers the headset default, always on and off, and a tap keeps it`() {
        val store = store()
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings = settings, onChange = store::update, onBack = {})
        }

        compose.onNodeWithText("Wake phrases").assertExists()
        compose.onNodeWithText("With a headset or the car").assertExists()
        compose.onNodeWithText("Off").assertExists()

        compose.onNodeWithText("Always on").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(WakeListening.Always, store.current.wakeListening)

        compose.onNodeWithText("Off").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(WakeListening.Off, store.current.wakeListening)
    }

    @Test
    fun `the page offers the default assistant with a button, and leaves the choice to Burooj`() {
        var chosen = 0
        compose.setContent {
            FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {}, assistantHeld = false, onChooseAssistant = { chosen++ })
        }

        compose.onNodeWithText("Default assistant").assertExists()
        assertEquals("nothing is asked for until the button is tapped", 0, chosen)
        compose.onNodeWithText("Make Radio the default assistant").performScrollTo().performClick()

        assertEquals(1, chosen)
    }

    @Test
    fun `once Radio is the assistant the button says how to change it`() {
        compose.setContent {
            FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {}, assistantHeld = true)
        }

        compose.onNodeWithText("Change in Android settings").performScrollTo().assertExists()
        assertTrue(compose.onNodeWithText("Make Radio the default assistant").let { runCatching { it.assertExists() }.isFailure })
    }

    // The default also listens while locked. The help distinguishes a locked start from a later lock
    // and warns what a denial can do even with the screen off (T-218, T-345).
    @Test
    fun `the wake help says that with a headset or the car Radio listens while the phone is locked, and who can start a call`() {
        compose.setContent {
            FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {})
        }

        compose.onNodeWithText("Radio checks wake phrases on this phone. It never saves or sends that audio.", substring = true)
            .performScrollTo().assertExists()
        compose.onNodeWithText("By default the mic stays off without a headset or car. With either connected, Radio listens even while locked. Anyone near the mic can start a call with “Hey Otto” or “Hey Radio”.", substring = true).assertExists()
        compose.onNodeWithText("On a call started locked, speech can reach the bot as a message but can’t answer an approval or question.", substring = true).assertExists()
        compose.onNodeWithText("If you start unlocked and the phone locks or goes dark, you can still deny an approval. Other answers need the phone. After the reading, “no”, “stop”, “cancel” or “don’t” can deny it by mistake.", substring = true).assertExists()
        compose.onNodeWithText("A lock or dark screen as Radio prepares or reads an approval means you need the phone to approve, even after unlocking.", substring = true).assertExists()
        compose.onNodeWithText("Always on uses the mic all day, shows Android’s mic indicator and costs battery. Changes apply now.", substring = true)
            .performScrollTo().assertExists()
    }

    @Test
    fun `when wake listening is held back the page says why, under the switch`() {
        compose.setContent {
            FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {}, wakeBlocked = "The Quick start notification is blocked in Android settings.")
        }

        compose.onNodeWithText("The Quick start notification is blocked in Android settings.", substring = true).performScrollTo().assertExists()
    }
}
