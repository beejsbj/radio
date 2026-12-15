package dev.burooj.cockpitradio.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.EndOfTurnMethod
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.call.TranscriptLine
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallUiState
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.settings.RadioSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-296: the call screen and the Feel page at 1×, 1.3× and 2× text, light and dark, where text used to clip: an error
 * message in a portrait call, a long bot name in a landscape call, a square window, and the Feel page on a 360 dp
 * phone. Synthetic bots and lines only (T-274). Saved under build/screenshots/T-296/, committed under docs/proof/T-296/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, "#1CC3B0", null, isDefault = true)
    private val long = Bot("otto", "Bartholomew the Allotment Planner", null, "#1CC3B0", null, isDefault = true)

    private val lines = listOf(
        TranscriptLine(1_000, Speaker.Burooj, "What's left on today's list?"),
        TranscriptLine(4_000, Speaker.Bot("otto"), "Three things: the garage at four, groceries, and the parcel at the front desk."),
        TranscriptLine(9_000, Speaker.Burooj, "Move groceries to tomorrow morning."),
    )

    private fun call(phase: CallPhase, bot: Bot = otto, handsFree: Boolean = true, problem: String? = null) = CallUiState(
        botId = "otto", botName = bot.name, mode = CallMode.Direct, phase = phase, gateOpen = true, handsFree = handsFree,
        lines = lines, botNames = mapOf("otto" to bot.name), problem = problem,
    )

    /** Draws [page] once and shoots it at each text size in each palette; [trim] cuts a tall viewport to its content. */
    private fun shoot(name: String, trim: Boolean = false, page: @Composable () -> Unit) {
        var font by mutableFloatStateOf(1f)
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, font)) { RadioTheme(darkTheme = dark) { page() } }
        }
        for (scale in listOf(1f, 1.3f, 2f)) for (night in listOf(false, true)) {
            font = scale
            dark = night
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            val label = when (scale) { 1f -> "1x"; 1.3f -> "1.3x"; else -> "2x" }
            val file = File(File("build/screenshots/T-296").apply { mkdirs() }, "$name-$label-${if (night) "dark" else "light"}.png")
            val image = compose.onRoot().captureToImage().asAndroidBitmap().let { if (trim) trimBelowContent(it) else it }
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            check(file.length() > 5_000) { "$file looks empty (${file.length()} bytes)" }
        }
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

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-port-xhdpi")
    @Test fun `a portrait call with an error message`() =
        shoot("call-error") { CallContent(call(CallPhase.Listening, handsFree = false, problem = PROBLEM), otto, {}, {}, {}) }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test fun `a landscape call with a long bot name`() =
        shoot("call-long-name-landscape") { CallContent(call(CallPhase.Speaking, bot = long), long, {}, {}, {}) }

    @Config(sdk = [34], qualifiers = "w360dp-h360dp-port-xhdpi")
    @Test fun `a square window, waiting for a long-named bot`() =
        shoot("call-square-long-name") { CallContent(call(CallPhase.Waiting, bot = long), long, {}, {}, {}) }

    @Config(sdk = [34], qualifiers = "w360dp-h3200dp-xhdpi")
    @Test fun `the Feel page on a 360 dp phone`() = shoot("feel-360", trim = true) {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("t296-shots", Context.MODE_PRIVATE)
        FeelScreen(
            settings = FeelSettings(handsFree = true, endOfTurn = EndOfTurnMethod.Pause, pauseMs = 1_800, wakeListening = WakeListening.WithHeadset),
            onChange = {},
            onBack = {},
            assistantHeld = false,
            cues = { CuesSwitch(RadioSettings(prefs)) },
        )
    }

    private companion object {
        /** The words Sonnet saw cut at 2× text in its review of #30. */
        const val PROBLEM = "Not sent: the connection dropped"
    }
}
