package dev.burooj.cockpitradio.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T-288, criterion 11 (optional): the bell always opened setup, even when setup was done, and its name
 * "Notifications" promised a list of notifications it didn't show. Setup is now one line in the ⋮ menu.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class BotListMenuTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `the top bar has no bell, and setup is one line in the more menu`() {
        var setups = 0
        compose.setContent {
            RadioTheme {
                BotListContent(
                    BotsState.Loaded(listOf(Bot("otto", "Otto", null, null, null, isDefault = true))), emptyMap(),
                    hasKey = true, onOpen = {}, onRetry = {}, onSetup = { setups++ },
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Notifications").assertCountEquals(0)
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Notifications and battery").performClick()
        assertEquals(1, setups)
    }
}
