package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.store.SyncStatus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-288, criterion 10: a changed status line, a new activity row and the offline pill are announced by TalkBack
 * (polite live regions); until now nothing in the app announced itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class LiveRegionTest {
    @get:Rule val compose = createComposeRule()

    private val rose = Bot("rose", "Rose", "Home and garden", "#FF5EB1", null, isDefault = false)
    private val polite = SemanticsMatcher("is a polite live region") { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }

    private fun show(stream: SyncStatus) {
        compose.setContent {
            RadioTheme(darkTheme = false) {
                ConversationContent(rose, emptyList(), stream, onSend = {}, onAnswer = { _, _ -> }, onRetry = {}, onCall = {}, onBack = {})
            }
        }
        compose.waitForIdle()
    }

    @Test fun `the status line under the bot's name is a polite live region`() {
        show(SyncStatus(connected = true))
        compose.onAllNodes(polite and hasText("Home and garden"), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun `the activity row's line is a polite live region`() {
        show(SyncStatus(connected = true, working = true))
        compose.onAllNodes(polite and hasAnyAncestor(hasTestTag("activity")) and hasText("Rose is thinking…"), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun `the offline pill is a polite live region`() {
        show(SyncStatus(connected = false, problem = "No signal"))
        compose.onAllNodes(polite and hasText("Offline · showing what's on this phone"), useUnmergedTree = true).assertCountEquals(1)
    }
}
