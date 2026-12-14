package dev.burooj.cockpitradio.calling

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import dev.burooj.cockpitradio.push.BotFaces
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * T-273's rendering proof: the call notification drawn by Android's own call-style templates, as
 * Robolectric's framework has them (API 34, AOSP's look, not One UI's). The PNGs land in
 * build/screenshots/T-273/ and are committed under docs/proof/T-273/.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class CallNotificationScreenshotTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun render(name: String, n: Notification, big: Boolean) {
        val builder = Notification.Builder.recoverBuilder(context, n)
        val views = if (big) builder.createBigContentView() else builder.createContentView()
        val parent = FrameLayout(context)
        val view = views.apply(context, parent)
        val width = (400 * context.resources.displayMetrics.density).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        assertTrue("it drew something", view.measuredHeight > 0)
        val bitmap = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        view.draw(canvas)
        val dir = File("build/screenshots/T-273").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `the ongoing call, and on hold`() {
        val face = BotFaces(context).face("otto", null, size = 128)
        val started = System.currentTimeMillis() - 83_000
        render("ongoing-collapsed", CallNotification.build(context, "Otto", face, startedAt = started), big = false)
        render("ongoing-expanded", CallNotification.build(context, "Otto", face, startedAt = started), big = true)
        render("on-hold-expanded", CallNotification.build(context, "Otto", face, held = true, startedAt = started), big = true)
    }
}
