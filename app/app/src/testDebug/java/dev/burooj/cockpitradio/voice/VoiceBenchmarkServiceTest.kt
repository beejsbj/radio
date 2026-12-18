package dev.burooj.cockpitradio.voice

import android.content.Intent
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceBenchmarkServiceTest {
    @Test
    fun `an ended marker write failure still removes the foreground notification and stops the service`() {
        val controller = Robolectric.buildService(VoiceBenchmarkService::class.java).create()
        val service = controller.get()
        val bench = File(service.filesDir, "bench")
        // A directory at the marker's path forces an IOException even if the test runner is privileged.
        assertTrue(File(bench, "ended").mkdirs())
        try {
            service.onStartCommand(
                Intent(VoiceBenchmarkService.ACTION_RUN).putExtra(VoiceBenchmarkService.EXTRA_ENGINES, ""),
                0,
                1,
            )
            val shadow = shadowOf(service)
            runBlocking { withTimeout(5_000) { while (!shadow.isStoppedBySelf) delay(10) } }
            assertTrue("the benchmark finished its synthetic run", File(bench, "done").isFile)
            assertTrue("the foreground notification was removed", shadow.notificationShouldRemoved)
        } finally {
            controller.destroy()
        }
    }
}
