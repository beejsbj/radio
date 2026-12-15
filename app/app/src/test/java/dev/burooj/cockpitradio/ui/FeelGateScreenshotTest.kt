package dev.burooj.cockpitradio.ui

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import dev.burooj.cockpitradio.call.GateScope
import dev.burooj.cockpitradio.feel.FeelSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-299: screenshots of the Feel page with the gate's switch, each way, at 1× and 1.3× font, light and dark. Synthetic
 * settings only, no phone (T-274). Drawn on a viewport tall enough for the whole page, then trimmed to its content.
 * Saved under build/screenshots/T-299/ and committed under docs/proof/T-299/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h3200dp-xhdpi")
class FeelGateScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private fun shoot(gate: GateScope, fontScale: Float, dark: Boolean) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                RadioTheme(darkTheme = dark) { FeelScreen(settings = FeelSettings(gate = gate), onChange = {}, onBack = {}) }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        val name = if (gate == GateScope.PerTurn) "per-turn" else "conversation"
        val label = if (fontScale == 1f) "1x" else "1.3x"
        val file = File(File("build/screenshots/T-299").apply { mkdirs() }, "feel-$name-$label-${if (dark) "dark" else "light"}.png")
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

    @Test fun `open for a conversation at 1x, light`() = shoot(GateScope.Conversation, 1f, false)
    @Test fun `per turn at 1x, light`() = shoot(GateScope.PerTurn, 1f, false)
    @Test fun `per turn at 1x, dark`() = shoot(GateScope.PerTurn, 1f, true)
    @Test fun `per turn at 1_3x, light`() = shoot(GateScope.PerTurn, 1.3f, false)
}
