package dev.burooj.cockpitradio.ui

import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A face draws again when what it shows changes (the #2 review, probed on #1): with "remove animations" on,
 * nothing animates the face, so only a state the draw reads can bring it up to date.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class FaceRedrawTest {
    @get:Rule val compose = createComposeRule()

    private val otto = Bot("otto", "Otto", null, "#1084FE", null, isDefault = false)
    private val presence = mutableStateOf(BotPresence.Idle)
    private val bot = mutableStateOf(otto)

    private fun reduceMotion(on: Boolean) {
        val resolver = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, if (on) 0f else 1f)
    }

    @After fun motionBack() = reduceMotion(false)

    private fun show() {
        compose.setContent {
            RadioTheme(darkTheme = false) {
                BotFace(bot.value, size = 96, presence = presence.value, modifier = Modifier.testTag("face"))
            }
        }
        compose.waitForIdle()
    }

    private fun pixels(): IntArray {
        val bitmap = compose.onNodeWithTag("face").captureToImage().asAndroidBitmap()
        return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
    }

    private fun changed(before: IntArray, after: IntArray) = before.indices.count { before[it] != after[it] }

    @Test fun `with animations off, a change of presence draws the new still frame`() {
        reduceMotion(true)
        show()
        val idle = pixels()

        presence.value = BotPresence.Waiting
        compose.waitForIdle()
        // The face did hear it: its semantics say Waiting.
        assertEquals(
            BotPresence.Waiting,
            compose.onNodeWithTag("face", useUnmergedTree = true).fetchSemanticsNode().config[FacePresenceKey],
        )
        val waiting = pixels()
        assertTrue("the waiting face's pixels should differ from the idle face's (${idle.size} pixels)", changed(idle, waiting) > 0)
    }

    @Test fun `with animations off, a picked face draws at once`() {
        // The Opus review of #2, blocker 1: picking the octopus changed 0 of 9,216 pixels.
        reduceMotion(true)
        val faces = FaceChoices(null).apply { choose("otto", "ball") }
        compose.setContent {
            CompositionLocalProvider(LocalFaceChoices provides faces) {
                RadioTheme(darkTheme = false) { BotFace(otto, size = 96, modifier = Modifier.testTag("face")) }
            }
        }
        compose.waitForIdle()
        val ball = pixels()

        faces.choose("otto", "octopus")
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        assertTrue("the octopus should differ from the ball", changed(ball, pixels()) > 0)
    }

    @Test fun `with animations off, a new colour for the bot draws`() {
        reduceMotion(true)
        show()
        val blue = pixels()

        bot.value = otto.copy(color = "#FF263C")
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertTrue("the red face should differ from the blue one", changed(blue, pixels()) > 0)
    }
}

/**
 * The resting path (round 2: a calm face waits 24 ms between frames). Test rules cancel infinite animations, so this
 * class lets them run, and the clock is stepped by hand.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class CalmFaceRedrawTest {
    @Suppress("DEPRECATION")
    @get:Rule val compose = createComposeRule(
        effectContext = object : InfiniteAnimationPolicy {
            override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R = block()
        },
    )

    private val otto = Bot("otto", "Otto", null, "#1084FE", null, isDefault = false)
    private val presence = mutableStateOf(BotPresence.Idle)

    private fun pixels(): IntArray {
        val bitmap = compose.onNodeWithTag("face").captureToImage().asAndroidBitmap()
        return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test fun `a resting face that is asked to wait moves into the waiting pose`() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            RadioTheme(darkTheme = false) {
                BotFace(otto, size = 96, presence = presence.value, modifier = Modifier.testTag("face"))
            }
        }
        advance(2_000) // settled and calm: idle, only breathing
        val resting = pixels()

        presence.value = BotPresence.Waiting
        advance(600)
        val waiting = pixels()
        val moved = resting.indices.count { resting[it] != waiting[it] }
        // Breathing alone moves a few edge pixels; a new pose moves far more.
        assertTrue("the waiting pose should replace the resting one: $moved of ${resting.size} pixels changed", moved > resting.size / 50)
    }
}
