package dev.burooj.cockpitradio.voice

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** T-216: enrolling from the Feel page. */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class OwnVoiceEnrolmentTest {
    private val app = RuntimeEnvironment.getApplication() as Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() = scope.cancel()

    // PR #45 round 2 (Hydrogen 4).
    @Test fun `a second tap on Download doesn't start a second download`() {
        val downloads = AtomicInteger()
        val finish = CompletableDeferred<Unit>()
        val enrolment = OwnVoiceEnrolment(app, scope, OwnVoiceStore(File(app.noBackupFilesDir, "own_voice_test")),
            fetch = { downloads.incrementAndGet(); finish.await() })

        enrolment.allowDownload()
        enrolment.allowDownload()
        val deadline = System.currentTimeMillis() + 2_000
        while (downloads.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        Thread.sleep(200)

        assertEquals("one download", 1, downloads.get())
        finish.complete(Unit)
    }
}
