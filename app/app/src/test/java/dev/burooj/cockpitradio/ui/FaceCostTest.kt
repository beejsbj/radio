package dev.burooj.cockpitradio.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.face.FaceCharacter
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.management.ManagementFactory

/**
 * What a face costs and how it is reached (T-269, the Opus review of #2): a frame allocates nothing, stepped or
 * drawn (round 2's promise, which the shapes broke); the top bar's face is a real 48 dp button that opens the
 * picker; and the picker's section titles are headings.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class FaceCostTest {
    @get:Rule val compose = createComposeRule()

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private fun allocated(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)

    /**
     * Bytes allocated per call of [frame], over [count] calls after a warm-up (few enough that no JIT removes them).
     * The best of three rounds: a one-off (a class loaded, a method compiled) lands in one round, a cost per frame
     * in all three.
     */
    private fun bytesPerFrame(count: Int = 300, frame: () -> Unit): Long {
        repeat(30) { frame() }
        return (1..3).minOf {
            val before = allocated()
            repeat(count) { frame() }
            (allocated() - before) / count
        }
    }

    // Shapes with lines cut in (the hat, the owl, the coins, the rose), a glowing ringed spirit, a flame, and a morph.
    private val shapes = listOf("toque", "owl", "coin", "rose", "mote", "flame", "wisp")

    @Test fun `stepping a face allocates nothing on a frame`() {
        val worst = shapes.map { name ->
            val face = FaceCharacter(name, "idle")
            name to bytesPerFrame { face.step(0.016f) }
        } + ("morph" to FaceCharacter("toque", "idle").let { face ->
            var flip = false
            bytesPerFrame { if (face.calm) { flip = !flip; face.setShape(if (flip) "owl" else "toque") }; face.step(0.016f) }
        })
        assertTrue("bytes per frame: $worst", worst.all { it.second < 16 })
    }

    @Test fun `drawing a face allocates nothing on a frame`() {
        val bitmap = ImageBitmap(192, 192)
        val canvas = Canvas(bitmap)
        val scope = CanvasDrawScope()
        val fill = Color(0xFF1084FE)
        // Made once: a Density is an object, and making one per frame here cost 24 bytes with no face drawn at all.
        val density = Density(2f)
        val worst = shapes.map { name ->
            val face = FaceCharacter(name, "idle")
            val paths = FacePaths()
            name to bytesPerFrame {
                face.step(0.016f)
                scope.draw(density, LayoutDirection.Ltr, canvas, Size(192f, 192f)) { drawFace(face.frame, paths, fill) }
            }
        }
        assertTrue("bytes per frame: $worst", worst.all { it.second < 16 })
    }

    private val cook = Bot("cook", "Cook", null, "orange", null, false)

    @Test fun `the top bar's face is a 48 dp button that opens the picker`() {
        compose.setContent {
            RadioTheme(darkTheme = false) {
                ConversationTopBar(cook, BotPresence.Idle, SyncStatus(connected = true), VoiceMessages.None, onBack = {}, onCall = {})
            }
        }
        val face = compose.onNodeWithTag("top-bar-face-button")
        face.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        face.assert(SemanticsMatcher("a tap says it changes the face") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Change face" })
        face.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Face for Cook").assertIsDisplayed()
    }

    @Test fun `the picker's section titles are headings`() {
        compose.setContent {
            RadioTheme(darkTheme = false) {
                FacePicker(cook, selected = "toque", chosen = false, onPick = {}, onReset = {})
            }
        }
        for (title in listOf("Characters", "Spirits", "Shapes")) {
            compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        }
    }
}
