package dev.burooj.cockpitradio.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.attachments.SharedContent
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.call.WithoutJudge
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.push.SetupActions
import dev.burooj.cockpitradio.push.SetupState
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.update.AppBuild
import dev.burooj.cockpitradio.update.UpdateState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-292 criterion 1: screenshots of the Feel page, the setup screen, the update banner and the share picker, at 1× and
 * 1.3× font, light and dark. Synthetic bots and data only (T-274). Each page is drawn on a viewport tall enough to show
 * all of it, then trimmed to its content. Saved under build/screenshots/T-292/ and committed under
 * docs/proof/T-292/{before,after}/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Keep the whole page in view at 1.3× with the admission choices (T-350).
@Config(sdk = [34], qualifiers = "w400dp-h4400dp-xhdpi")
class FeelSurfacesScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val build = AppBuild(238, "0.1.238+4ea73ca", "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012", "a".repeat(64), 150_000_000, "A synthetic update for the screenshots")
    private val updates = UpdateActions("0.1.200+abc1234", {}, {}, {}, {}, onCancel = {}, onShowConfirmation = {})

    private val bots = listOf(
        Bot("otto", "Otto", "Default assistant", "#1CC3B0", null, isDefault = true),
        Bot("rose", "Rose", "Home and garden", "#FF5EB1", null, isDefault = false),
        Bot("klaw", "Klaw", "Code and servers", null, null, isDefault = false),
        Bot("cook", "Cook", "Meals and groceries", "orange", null, isDefault = false),
        Bot("coach", "Coach", "Training", "#1084FE", null, isDefault = false),
        Bot("ledger", "Ledger", "Money", "hsl(140 70% 40%)", null, isDefault = false),
        Bot("ivy", "Ivy-with-a-long-synthetic-name-to-test-wrapping", "Reading list", null, null, isDefault = false),
    )

    private val setupFresh = SetupState(
        notificationsAllowed = false, ntfyInstalled = true, distributor = null,
        hasEndpoint = false, registered = false, problem = "push endpoint must be on https://push.example.invalid", quiet = false,
    )

    private object NoSetupActions : SetupActions {
        override fun allowNotifications() {}
        override fun useNtfy() {}
        override fun openRadioBattery() {}
        override fun openRadioApp() {}
        override fun openNtfyApp() {}
        override fun openNeverSleeping() {}
        override fun setQuiet(quiet: Boolean) {}
        override fun sendTest() {}
        override fun done() {}
    }

    /** The Feel page as it shows its most: the pause slider, the blocked-wake reason, the assistant block, the voice and cues sections. */
    @Composable
    private fun feel() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("t292-shots", Context.MODE_PRIVATE)
        FeelScreen(
            settings = FeelSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800, wakeListening = WakeListening.WithHeadset),
            onChange = {},
            onBack = {},
            assistantHeld = false,
            wakeBlocked = "The Quick start notification is blocked in Android settings.",
            voice = { OwnVoiceSection() },
            cues = { CuesSwitch(RadioSettings(prefs)) },
        )
    }

    @Composable private fun setup() = SetupScreen(setupFresh, NoSetupActions)

    /** Two states, because they differ in what they carry: a button to press, and a progress bar with two buttons. */
    @Composable private fun banners() {
        androidx.compose.foundation.layout.Column {
            UpdateBanner(UpdateState.Available(build), updates)
            UpdateBanner(UpdateState.Installing(build, needsConfirmation = true, playProtectHint = true), updates)
            UpdateBanner(UpdateState.Failed(dev.burooj.cockpitradio.update.UpdateFailure.Unreachable(), build), updates)
        }
    }

    @Composable private fun sharePicker() = SharePickerScreen(
        SharedContent("A synthetic link to read later, with a few words about why: https://example.invalid/some/long/article/path", listOf("content://synthetic/1", "content://synthetic/2")),
        BotsState.Loaded(bots), onPick = {}, onCancel = {},
    )

    private fun shoot(name: String, fontScale: Float, dark: Boolean, page: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                RadioTheme(darkTheme = dark) { page() }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        val label = if (fontScale == 1f) "1x" else "1.3x"
        val file = File(File("build/screenshots/T-292").apply { mkdirs() }, "$name-$label-${if (dark) "dark" else "light"}.png")
        val trimmed = trimBelowContent(compose.onRoot().captureToImage().asAndroidBitmap())
        file.outputStream().use { trimmed.compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 5_000) { "$file looks empty (${file.length()} bytes)" }
    }

    /** The viewport is taller than the page: cut the empty background under its last row (plus a margin). */
    private fun trimBelowContent(bitmap: Bitmap): Bitmap {
        val background = bitmap.getPixel(2, bitmap.height - 2)
        var last = bitmap.height - 1
        scan@ while (last > 0) {
            for (x in 0 until bitmap.width step 2) if (bitmap.getPixel(x, last) != background) break@scan
            last--
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, minOf(bitmap.height, last + 48))
    }

    /** T-350 PR evidence. Real Feel page, synthetic strict settings, no phone or screenshot comparison. */
    @Test fun strictAdmission() = shoot("strict", 1f, false) {
        FeelScreen(
            settings = FeelSettings(withoutJudge = WithoutJudge.NameOnly),
            onChange = {},
            onBack = {},
        )
    }

    @Test fun `the Feel page at 1x, light`() = shoot("feel", 1f, false) { feel() }
    @Test fun `the Feel page at 1x, dark`() = shoot("feel", 1f, true) { feel() }
    @Test fun `the Feel page at 1_3x, light`() = shoot("feel", 1.3f, false) { feel() }
    @Test fun `the Feel page at 1_3x, dark`() = shoot("feel", 1.3f, true) { feel() }
    @Test fun `the setup screen at 1x, light`() = shoot("setup", 1f, false) { setup() }
    @Test fun `the setup screen at 1x, dark`() = shoot("setup", 1f, true) { setup() }
    @Test fun `the setup screen at 1_3x, light`() = shoot("setup", 1.3f, false) { setup() }
    @Test fun `the setup screen at 1_3x, dark`() = shoot("setup", 1.3f, true) { setup() }
    @Test fun `the update banner at 1x, light`() = shoot("update-banner", 1f, false) { banners() }
    @Test fun `the update banner at 1x, dark`() = shoot("update-banner", 1f, true) { banners() }
    @Test fun `the update banner at 1_3x, light`() = shoot("update-banner", 1.3f, false) { banners() }
    @Test fun `the update banner at 1_3x, dark`() = shoot("update-banner", 1.3f, true) { banners() }
    @Test fun `the share picker at 1x, light`() = shoot("share-picker", 1f, false) { sharePicker() }
    @Test fun `the share picker at 1x, dark`() = shoot("share-picker", 1f, true) { sharePicker() }
    @Test fun `the share picker at 1_3x, light`() = shoot("share-picker", 1.3f, false) { sharePicker() }
    @Test fun `the share picker at 1_3x, dark`() = shoot("share-picker", 1.3f, true) { sharePicker() }
}
