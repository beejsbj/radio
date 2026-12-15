package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.WakeCapture
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.call.WakeTarget
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.feel.FeelStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration

/**
 * T-293 part 3: the device recipes see Radio's own wake notification through this probe, never through the shade.
 *
 * What these tests can't model (#29 round 2): Android refusing an app's cancel of a running foreground service's
 * notification, and System UI removing it on a real finger swipe. The probe cancels nothing, so it needs neither;
 * the real swipe is `proof: human`. Here the wake service runs in the foreground, as on the phone, and the
 * delete intent travels as a real broadcast to QuickStartReceiver.
 *
 * What they do model (#29 round 3): Android delivers one broadcast at a time to a process, so each probe must answer
 * within its own onReceive, and the delete intent it sends is delivered only after that, as a broadcast of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DebugWakeNotificationReceiverTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private var controller: ServiceController<WakeService>? = null

    private object FakeSpotter : LoadedSpotter {
        override fun push(samples: FloatArray, count: Int) = emptyList<WakeTarget>()
        override fun reset() = Unit
        override fun close() = Unit
    }

    @Before
    fun allowed() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        WakeService.loadSpotter = { _, _ -> FakeSpotter }
        WakeService.openMic = { _, _, _ -> object : WakeCapture { override fun close() = Unit } }
        Calls.startAbandoned(); Calls.ended()
    }

    @After
    fun stopped() {
        controller?.let { runCatching { it.destroy() } }
        WakeService.loadSpotter = { dir, onFailure -> WakeSpotter.load(dir, onFailure) }
        WakeService.openMic = { spotter, onHit, onStopped -> MicCapture.open(spotter, onHit, onStopped) }
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.WithHeadset) }
    }

    private fun startWake(): WakeService {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Always) }
        val started = Robolectric.buildService(WakeService::class.java, Intent(context, WakeService::class.java)).create().startCommand(0, 1)
        controller = started
        val deadline = System.currentTimeMillis() + 5_000
        while (!started.get().spotterReady && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(started.get().spotterReady)
        return started.get()
    }

    /** One broadcast to the probe: answered before onReceive returns; what it queued is delivered only after. */
    private fun probe(nonce: String, what: String? = null): String {
        DebugWakeNotificationReceiver().onReceive(
            context,
            Intent().putExtra("nonce", nonce).apply { if (what != null) putExtra("do", what) },
        )
        val line = ShadowLog.getLogsForTag("RadioWakeProbe").singleOrNull { it.msg.endsWith(" nonce=$nonce") }?.msg
        assertNotNull("the probe answers within its own broadcast", line)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        return line!!
    }

    private val reposts get() = WakeService.reposts.get()

    @Test
    fun `it says whether the wake notification is shown and listening, and echoes the nonce`() {
        assertEquals("wake-notification shown=false listening=false running=false instance=none reposts=$reposts nonce=n1", probe("n1"))

        manager.notify(QuickStart.NOTIFICATION_ID, QuickStart.notification(context, WakeService.LISTENING))

        assertEquals("wake-notification shown=true listening=true running=false instance=none reposts=$reposts nonce=n2", probe("n2"))
    }

    @Test
    fun `it names the running wake service, the same for the same instance`() {
        val service = startWake()
        val id = Integer.toHexString(System.identityHashCode(service))

        assertEquals("wake-notification shown=true listening=true running=true instance=$id reposts=$reposts nonce=n3", probe("n3"))
    }

    // Recipe 2's automatic half, as the runner does it: read, dismiss, read again. The delete intent a swipe sends
    // reaches the running service, which posts its notification again: one more re-post, still listening.
    @Test
    fun `a dismiss while wake listens is answered, by the next read, with one more re-post`() {
        val service = startWake()
        val id = Integer.toHexString(System.identityHashCode(service))
        val before = reposts
        probe("r1")

        DebugWakeNotificationReceiver().onReceive(context, Intent().putExtra("nonce", "d1").putExtra("do", "dismiss"))
        assertEquals("nothing answers the delete intent while the probe's broadcast runs", before, reposts)
        assertEquals("wake-notification-dismiss sent=true nonce=d1", ShadowLog.getLogsForTag("RadioWakeProbe").last().msg)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

        assertEquals(
            "wake-notification shown=true listening=true running=true instance=$id reposts=${before + 1} nonce=r2",
            probe("r2"),
        )
    }

    // And it can fail: with no wake service running, nothing answers the delete intent, and the count stays.
    @Test
    fun `a dismiss with no wake service running leaves the re-post count where it was`() {
        manager.notify(QuickStart.NOTIFICATION_ID, QuickStart.notification(context, "Ready"))
        val before = reposts

        assertEquals("wake-notification-dismiss sent=true nonce=d2", probe("d2", "dismiss"))

        assertEquals(
            "wake-notification shown=true listening=false running=false instance=none reposts=$before nonce=r3",
            probe("r3"),
        )
    }
}
