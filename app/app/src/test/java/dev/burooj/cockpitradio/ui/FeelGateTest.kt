package dev.burooj.cockpitradio.ui

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.GateScope
import dev.burooj.cockpitradio.feel.FeelChoice
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.feel.feelSettingsForFeedback
import dev.burooj.cockpitradio.voice.VoiceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-299 criterion 3: the gate's switch on the Feel page. Tapping it is kept for the next call, whose settings carry it,
 * and a feedback record names it by its contract name, `gate`. Drawn by Compose under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeelGateTest {
    @get:Rule val compose = createComposeRule()

    private fun store(): FeelStore = FeelStore(
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("feel-gate-test", Context.MODE_PRIVATE),
    )

    @Test
    fun `tapping one turn on the page is carried by the next call and named in its feedback`() {
        val store = store()
        compose.setContent {
            val settings by store.settings.collectAsState()
            FeelScreen(settings = settings, onChange = store::update, onBack = {})
        }

        compose.onNodeWithText("Gate stays open").performScrollTo().assertExists()
        compose.onNodeWithText("For one turn").performScrollTo().performClick()
        compose.waitForIdle()

        val next = store().current.callSettings()
        assertEquals("kept, across a restart of the app", GateScope.PerTurn, next.gate)
        assertEquals("per_turn", feelSettingsForFeedback(next, VoiceEngine.Kokoro)["gate"])

        compose.onNodeWithText("For a conversation").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(GateScope.Conversation, store().current.callSettings().gate)
    }

    @Test
    fun `a call is open for a conversation until the switch is set, and a record says so`() {
        assertEquals(GateScope.Conversation, FeelSettings().gate)
        assertEquals(GateScope.Conversation, FeelSettings().callSettings().gate)
        assertEquals("conversation", feelSettingsForFeedback(FeelSettings().callSettings(), VoiceEngine.Kokoro)["gate"])
    }

    @Test
    fun `each choice shows its cost in one line, and the switch shows only hands-free`() {
        val switch = FeelPage.sections.flatMap { it.switches }.single { it.key == "gate" } as FeelChoice<*>
        assertEquals("one cost per choice", switch.options.map { it.first }.toSet(), switch.costs.keys)
        assertTrue("each cost is one sentence", switch.costs.values.all { it.count { c -> c == '.' } == 1 && it.endsWith(".") })
        assertTrue(switch.shown(FeelSettings(handsFree = true)))
        assertFalse("push-to-talk's press is its own address: there is no gate", switch.shown(FeelSettings(handsFree = false)))

        compose.setContent { FeelScreen(settings = FeelSettings(), onChange = {}, onBack = {}) }
        for (cost in switch.costs.values) compose.onNodeWithText(cost, substring = true).performScrollTo().assertExists()
    }

    @Test
    fun `its section is about lines that name no bot, so later switches for them can join it`() {
        val section = FeelPage.sections.single { s -> s.switches.any { it.key == "gate" } }
        assertEquals("Lines that name no bot", section.title)
    }
}
