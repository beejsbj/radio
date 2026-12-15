package dev.burooj.cockpitradio.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.RecorderStatus
import dev.burooj.cockpitradio.ui.feed.Activity
import dev.burooj.cockpitradio.ui.feed.ActivityRow
import dev.burooj.cockpitradio.ui.feed.LocalFeedClock
import dev.burooj.cockpitradio.ui.feed.StepState
import dev.burooj.cockpitradio.ui.feed.WorkLog
import dev.burooj.cockpitradio.ui.feed.WorkLogRow
import dev.burooj.cockpitradio.ui.feed.WorkStep
import dev.burooj.cockpitradio.voice.MessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/**
 * T-292 criterion 3 (review item I): with "Remove animations" on, the work-log shimmer, the activity row and the voice
 * halo stop. Android's switch sets the animator duration scale to 0; Compose then runs its animations at that scale and
 * [BotFace] reads the setting itself. The test sets both to 0, lets the infinite animations run (a test rule would
 * cancel them), steps the clock through two shimmer sweeps and counts the distinct pictures: one when animations are
 * removed. The control (scale 1) draws more than one, so a pass cannot be the animation having been skipped by the test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class ReducedMotionTest {
    private var scale = 1f
    private val durationScale = object : MotionDurationScale { override val scaleFactor: Float get() = scale }

    @Suppress("DEPRECATION")
    @get:Rule val compose = createComposeRule(
        effectContext = durationScale + object : InfiniteAnimationPolicy {
            override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R = block()
        },
    )

    private val otto = Bot("otto", "Otto", null, "#1084FE", null, isDefault = true)
    private val noon = Instant.parse("2026-12-14T12:00:00Z")

    private fun animationsRemoved(removed: Boolean) {
        scale = if (removed) 0f else 1f
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
    }

    /** How many different pictures [tag] shows over [totalMs], sampled every [stepMs]. */
    private fun distinctPictures(tag: String, totalMs: Long = 3_200, stepMs: Long = 200): Int {
        val seen = HashSet<Int>()
        var elapsed = 0L
        while (elapsed <= totalMs) {
            val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            val pixels = IntArray(image.width * image.height).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
            seen += pixels.contentHashCode()
            compose.mainClock.advanceTimeBy(stepMs)
            compose.waitForIdle()
            elapsed += stepMs
        }
        return seen.size
    }

    private fun show(content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            // A fixed clock, so the "Working for 12s" label isn't what changes between pictures.
            CompositionLocalProvider(LocalFeedClock provides { noon }) { RadioTheme(darkTheme = false) { content() } }
        }
        // Past the row's entrance.
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private val running = WorkLog(listOf(WorkStep("s1", "is running ls…", StepState.Running, null)), startedAt = null, endedAt = null)
    private val activity = Activity(BotPresence.Working, "Reading the calendar")
    private val recording = VoiceMessages(available = true, ui = MessageUi(status = RecorderStatus(RecorderPhase.Recording)))

    @Test fun `with animations on, the work-log shimmer moves while animations are on`() {
        animationsRemoved(false)
        show { WorkLogRow(running) }
        assertTrue("the shimmer should change the picture", distinctPictures("work-log") > 1)
    }

    @Test fun `with animations on, the activity row moves while animations are on`() {
        animationsRemoved(false)
        show { ActivityRow(otto, activity, leaving = false) }
        assertTrue("the sweep and the face should change the picture", distinctPictures("activity") > 1)
    }

    @Test fun `with animations on, the voice halo breathes while animations are on`() {
        animationsRemoved(false)
        show { MicControl(recording) }
        assertTrue("the halo should change the picture", distinctPictures("mic") > 1)
    }

    // T-296 (Opus's review of #26): a frozen mark passed the tests above, so the mark itself is tested both ways.
    @Composable private fun loading() = Box(Modifier.testTag("loading")) { LoadingMark(Modifier.size(64.dp)) }

    @Test fun `with animations on, the loading mark moves while animations are on`() {
        animationsRemoved(false)
        show { loading() }
        assertTrue("the loading mark should change the picture", distinctPictures("loading") > 1)
    }

    @Test fun `the loading mark stands still when animations are removed`() {
        animationsRemoved(true)
        show { loading() }
        assertEquals(1, distinctPictures("loading"))
    }

    @Test fun `the work-log shimmer stops when animations are removed`() {
        animationsRemoved(true)
        show { WorkLogRow(running) }
        assertEquals(1, distinctPictures("work-log"))
    }

    @Test fun `the activity row stops when animations are removed`() {
        animationsRemoved(true)
        show { ActivityRow(otto, activity, leaving = false) }
        assertEquals(1, distinctPictures("activity"))
    }

    @Test fun `the voice halo stops when animations are removed`() {
        animationsRemoved(true)
        show { MicControl(recording) }
        assertEquals(1, distinctPictures("mic"))
    }
}
