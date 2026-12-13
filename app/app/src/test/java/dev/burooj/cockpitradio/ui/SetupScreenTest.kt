package dev.burooj.cockpitradio.ui

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.burooj.cockpitradio.push.SetupActions
import dev.burooj.cockpitradio.push.SetupState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-221, criterion 4: the setup screen links to both battery settings, for Radio and for the ntfy
 * app, and to Samsung's "Never sleeping apps". Drawn by Compose under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class SetupScreenTest {
    @get:Rule val compose = createComposeRule()

    private class Recorder : SetupActions {
        val taps = mutableListOf<String>()
        override fun allowNotifications() { taps += "notifications" }
        override fun useNtfy() { taps += "ntfy" }
        override fun openRadioBattery() { taps += "radio-battery" }
        override fun openRadioApp() { taps += "radio-app" }
        override fun openNtfyApp() { taps += "ntfy-app" }
        override fun openNeverSleeping() { taps += "never-sleeping" }
        override fun setQuiet(quiet: Boolean) { taps += "quiet=$quiet" }
        override fun sendTest() { taps += "test" }
        override fun done() { taps += "done" }
    }

    private val fresh = SetupState(
        notificationsAllowed = false, ntfyInstalled = true, distributor = null,
        hasEndpoint = false, registered = false, problem = null, quiet = false,
    )

    private fun tap(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()

    @Test fun `it links to the battery setting for Radio and for ntfy, and to Samsung's Never sleeping apps`() {
        val actions = Recorder()
        compose.setContent { RadioTheme { SetupScreen(fresh, actions) } }

        tap("Radio: battery")
        tap("Radio: app settings")
        tap("ntfy: app settings")
        tap("Open Never sleeping apps")

        assertEquals(listOf("radio-battery", "radio-app", "ntfy-app", "never-sleeping"), actions.taps)
    }

    @Test fun `each step offers its button until it is done`() {
        val actions = Recorder()
        compose.setContent { RadioTheme { SetupScreen(fresh, actions) } }

        tap("Allow notifications")
        tap("Use ntfy")
        tap("Show a test notification")
        tap("Done")

        assertEquals(listOf("notifications", "ntfy", "test", "done"), actions.taps)
    }

    @Test fun `with notifications allowed and the address registered those steps say so`() {
        compose.setContent {
            RadioTheme {
                SetupScreen(fresh.copy(notificationsAllowed = true, distributor = "io.heckel.ntfy", hasEndpoint = true, registered = true), Recorder())
            }
        }

        compose.onNodeWithText("1. Allow notifications  ✓").assertExists()
        compose.onNodeWithText("2. Choose the ntfy app to deliver replies  ✓").assertExists()
        compose.onNodeWithText("Registered: the backend knows where to send replies.").assertExists()
    }

    @Test fun `without the ntfy app installed it says so, and has no ntfy settings to open`() {
        compose.setContent { RadioTheme { SetupScreen(fresh.copy(ntfyInstalled = false), Recorder()) } }

        compose.onNodeWithText("The ntfy app isn't installed. Install it from F-Droid or Google Play, then come back.").assertExists()
        compose.onNodeWithText("ntfy: app settings").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Radio: battery").performScrollTo().assertIsEnabled()
    }

    @Test fun `a registration the backend refused is shown`() {
        compose.setContent { RadioTheme { SetupScreen(fresh.copy(hasEndpoint = true, problem = "push endpoint must be on https://ntfy.burooj.dev"), Recorder()) } }

        compose.onNodeWithText("push endpoint must be on https://ntfy.burooj.dev").assertExists()
    }

    /**
     * Not a check: draws the screen as it looks on a tall phone and saves it beside the test results
     * (`build/test-results/screenshots/`), so the layout can be looked at without a phone. It is
     * Robolectric's drawing, not the phone's, and says nothing about how Samsung's screens look.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [34], qualifiers = "w411dp-h2000dp-xxhdpi")
    fun `the screen draws, for a look at the layout`() {
        compose.setContent { RadioTheme { SetupScreen(fresh, Recorder()) } }
        compose.onNodeWithText("Done").performScrollTo()

        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File("build/test-results/screenshots").apply { mkdirs() }
        File(dir, "setup-screen.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
    }
}
