package dev.burooj.cockpitradio.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.burooj.cockpitradio.update.AppBuild
import dev.burooj.cockpitradio.update.UpdateFailure
import dev.burooj.cockpitradio.update.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The update banner says what is happening in words and offers the one thing to do next. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateBannerTest {
    @get:Rule val compose = createComposeRule()

    private val build = AppBuild(238, "0.1.238+4ea73ca", "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012", "a".repeat(64), 150_000_000, "T-232: History keeps a message's kind")
    private val calls = mutableListOf<String>()
    private val actions = UpdateActions(
        "0.1.200+abc1234", { calls += "check" }, { calls += "install" }, { calls += "settings" }, { calls += "dismiss" },
        onCancel = { calls += "cancel" }, onShowConfirmation = { calls += "confirm" },
    )

    private fun show(state: UpdateState) = compose.setContent { RadioTheme { UpdateBanner(state, actions) } }

    @Test fun `an available build shows its short sha and installs on one tap`() {
        show(UpdateState.Available(build))
        compose.onNodeWithText("Update available (4ea73ca)").assertIsDisplayed()
        compose.onNodeWithText("Update now").performClick()
        assertEquals(listOf("install"), calls)
    }

    @Test fun `a failure says what happened and offers to try again`() {
        show(UpdateState.Failed(UpdateFailure.Unreachable(), build))
        compose.onNodeWithText("The update didn't happen").assertIsDisplayed()
        compose.onNodeWithText(UpdateFailure.Unreachable().message).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("install"), calls)
    }

    @Test fun `waiting for permission sends Burooj to Android's setting`() {
        show(UpdateState.NeedsPermission(build))
        compose.onNodeWithText("Allow Radio to install updates").assertIsDisplayed()
        compose.onNodeWithText("Open settings").performClick()
        assertEquals(listOf("settings"), calls)
    }

    @Test fun `nothing is drawn while the updater has nothing to say`() {
        show(UpdateState.Idle)
        compose.onNodeWithText("Update now").assertDoesNotExist()
    }

    @Test fun `while Android waits for confirmation, the banner can show it again or cancel`() {
        show(UpdateState.Installing(build, needsConfirmation = true))
        compose.onNodeWithText("Confirm the update").assertIsDisplayed()
        compose.onNodeWithText("Show the confirmation").performClick()
        compose.onNodeWithText("Cancel update").performClick()
        assertEquals(listOf("confirm", "cancel"), calls)
    }

    @Test fun `a failed install offers Try again and Dismiss`() {
        show(UpdateState.Failed(UpdateFailure.InstallRefused("Android didn't answer."), build))
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Dismiss").performClick()
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun `while a call runs the banner says the update waits for it, and can cancel`() {
        show(UpdateState.WaitingForCall(build))
        compose.onNodeWithText("Update ready (4ea73ca)").assertIsDisplayed()
        compose.onNodeWithText("Cancel update").performClick()
        assertEquals(listOf("cancel"), calls)
    }

    // T-247 item 3: the download can be a minute long on a slow link; Cancel must be reachable from the app.
    @Test fun `while the update downloads the banner can cancel it`() {
        show(UpdateState.Downloading(build, 40_000_000))
        compose.onNodeWithText("Downloading update (4ea73ca)").assertIsDisplayed()
        compose.onNodeWithText("Cancel update").performClick()
        assertEquals(listOf("cancel"), calls)
    }

    // T-272: Play Protect may put its own scan screen in place of Android's install prompt.
    @Test fun `the first install's banner says what to choose if Android asks to scan the app`() {
        val hint = "Android may ask to scan the app. Choose Install without scanning."
        assertEquals(true, hint in bannerContent(UpdateState.Installing(build, playProtectHint = true), actions)!!.body.orEmpty())
        assertEquals(true, hint in bannerContent(UpdateState.Installing(build, needsConfirmation = true, playProtectHint = true), actions)!!.body.orEmpty())
        assertEquals("not said again", false, "scan" in bannerContent(UpdateState.Installing(build), actions)!!.body.orEmpty())
        assertEquals("not said again", false, "scan" in bannerContent(UpdateState.Installing(build, needsConfirmation = true), actions)!!.body.orEmpty())
    }
}
