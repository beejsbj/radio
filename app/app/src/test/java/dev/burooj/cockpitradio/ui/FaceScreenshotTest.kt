package dev.burooj.cockpitradio.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.ui.face.FACE_LIBRARY
import dev.burooj.cockpitradio.ui.face.FaceKind
import dev.burooj.cockpitradio.ui.face.FaceShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The face library and its picker (T-269), drawn: every shape idle, replying and offline at the list's size,
 * and idle at the large size, light and dark; and the picker. Saved under build/screenshots/T-269/faces/ and
 * committed under docs/proof/T-269/faces/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w640dp-h2100dp-xhdpi")
class FaceScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val darkState = mutableStateOf(false)
    private val colors = listOf("#1CC3B0", "#FF5EB1", "#9159FE", "orange", "#1084FE", "hsl(140 70% 40%)", "#FF263C", "#00BCA6")

    private fun shootBoth(name: String, check: () -> Unit = {}, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { RadioTheme(darkTheme = darkState.value) { content() } }
        for (dark in listOf(false, true)) {
            darkState.value = dark
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            check()
            save("$name-${if (dark) "dark" else "light"}")
        }
    }

    private fun save(name: String) {
        val dir = File("build/screenshots/T-269/faces").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        check(file.length() > 10_000) { "$file looks empty (${file.length()} bytes)" }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Grid(shapes: List<FaceShape>) {
        FlowRow(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            shapes.forEachIndexed { i, shape ->
                val bot = Bot(shape.name, shape.label, null, colors[i % colors.size], null, false)
                Column(Modifier.width(284.dp)) {
                    Text(shape.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        BotFace(bot, size = 48, presence = BotPresence.Idle, shape = shape.name)
                        BotFace(bot, size = 48, presence = BotPresence.Replying, shape = shape.name)
                        BotFace(bot, size = 48, presence = BotPresence.Offline, shape = shape.name)
                        BotFace(bot, size = 96, presence = BotPresence.Idle, shape = shape.name)
                    }
                }
            }
        }
    }

    @Test fun `the characters and spirits, idle, replying and offline, small and large`() {
        shootBoth("characters") { Grid(FACE_LIBRARY.filter { it.kind != FaceKind.Basic }) }
    }

    @Test fun `the faces redrawn after the review, at the list's size and large`() {
        // The Opus review of #2: the rose, the owl, the coins, the claw (now a crab) and the flame, and the glowing
        // spirits, whose light was too faint on a light page.
        val names = listOf("rose", "owl", "coin", "claw", "flame", "wisp", "mote", "glint", "swirl")
        shootBoth("redrawn") {
            FlowRow(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                names.forEachIndexed { i, name ->
                    val shape = FACE_LIBRARY.first { it.name == name }
                    val bot = Bot(shape.name, shape.label, null, colors[i % colors.size], null, false)
                    Column(Modifier.width(284.dp)) {
                        Text(shape.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            BotFace(bot, size = 48, presence = BotPresence.Idle, shape = name)
                            BotFace(bot, size = 144, presence = BotPresence.Idle, shape = name)
                        }
                    }
                }
            }
        }
    }

    @Test fun `the basic shapes, idle, replying and offline, small and large`() {
        shootBoth("basics") { Grid(FACE_LIBRARY.filter { it.kind == FaceKind.Basic }) }
    }

    private val cook = Bot("cook", "Cook", null, "orange", null, false)

    @Test fun `the picker shows every face in the bot's colour, and offers reset once one is picked`() {
        var picked: String? = null
        val chosen = mutableStateOf(false)
        shootBoth("picker", check = {
            compose.onNodeWithText("Face for Cook").assertIsDisplayed()
            compose.onNodeWithTag("face-octopus").assertIsDisplayed()
        }) {
            Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                FacePicker(cook, selected = "toque", chosen = chosen.value, onPick = { picked = it }, onReset = {})
            }
        }
        compose.onNodeWithTag("face-octopus").performClick()
        assertEquals("octopus", picked)
        compose.onNodeWithText("Reset to default").assertDoesNotExist()
        chosen.value = true
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Reset to default").assertIsDisplayed()
    }

    @Test fun `a long press on a bot in the list opens the picker, and a pick is kept`() {
        val faces = FaceChoices.open(context)
        compose.setContent {
            CompositionLocalProvider(LocalFaceChoices provides faces) {
                RadioTheme {
                    BotListContent(BotsState.Loaded(listOf(cook)), emptyMap(), hasKey = true, onOpen = {}, onRetry = {}, showSetupHint = false)
                }
            }
        }
        compose.onNodeWithContentDescription("Cook", substring = true).performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Face for Cook").assertIsDisplayed()
        compose.onNodeWithTag("face-rose").performClick()
        compose.waitForIdle()
        assertEquals("rose", FaceChoices.open(context).shapeFor(cook))
        assertFalse(compose.onAllNodesWithTextCount("Face for Cook") > 0)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String) =
        onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().size
}
