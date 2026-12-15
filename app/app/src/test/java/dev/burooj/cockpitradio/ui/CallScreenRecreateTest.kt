package dev.burooj.cockpitradio.ui

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * T-296 (Sonnet's review of #30): turning the phone mid-call, as Android does it. The activity is destroyed and made
 * again in the other orientation, its saved state handed across, and the call screen drawn in the new one keeps the
 * transcript where Burooj was reading. Synthetic lines only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
class CallScreenRecreateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val otto = Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true)

    private val call = CallUiState(
        "otto", "Otto", mode = CallMode.Direct, phase = CallPhase.Listening, gateOpen = true, handsFree = true,
        lines = (1..30).map { n -> TranscriptLine(n * 1_000L, if (n % 2 == 1) Speaker.Burooj else Speaker.Bot("otto"), "line %03d of the call".format(n)) },
        botNames = mapOf("otto" to "Otto"),
    )

    /** What the app's activity does in its onCreate: draw the call. */
    private fun draw(activity: ComponentActivity) = activity.setContent { RadioTheme { CallContent(call, otto, {}, {}, {}) } }

    @Test fun `turning the phone recreates the activity and keeps the transcript where Burooj is reading`() {
        compose.activityRule.scenario.onActivity(::draw)
        compose.waitForIdle()
        compose.onNodeWithTag("transcript").performScrollToIndex(2)
        compose.waitForIdle()
        compose.onNodeWithText("line 003 of the call").assertIsDisplayed()

        RuntimeEnvironment.setQualifiers("w360dp-h800dp-port")
        compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity { activity ->
            assertEquals("the activity was made again in portrait", Configuration.ORIENTATION_PORTRAIT, activity.resources.configuration.orientation)
            draw(activity)
        }
        compose.waitForIdle()

        compose.onNodeWithText("line 003 of the call").assertIsDisplayed()
        compose.onNodeWithText("line 030 of the call").assertIsNotDisplayed()
    }
}
