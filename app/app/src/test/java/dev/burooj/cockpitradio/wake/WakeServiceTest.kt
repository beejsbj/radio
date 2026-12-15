package dev.burooj.cockpitradio.wake

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.call.WakeCapture
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.call.WakeTarget
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.feel.FeelStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * PR #8 rounds 3 and 4 (Haiku, Opus): wake listening never holds the microphone without its notification, so the
 * service watches for the notification being blocked or swiped away while it runs, not only at its next event.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class WakeServiceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app get() = context as Application
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private var controller: ServiceController<WakeService>? = null

    /** A capture the test can see: whether it was closed, and how to report a hit or it failing. */
    private inner class FakeCapture(val onHit: (WakeCapture, WakeTarget) -> Unit, val onStopped: (WakeCapture) -> Unit) : WakeCapture {
        var closed = false
        override fun close() { closed = true }
    }

    private val captures = mutableListOf<FakeCapture>()

    /** What the next opens answer: a capture, or null (Android refused the microphone). */
    private val refusals = ArrayDeque<Boolean>()

    /** Every time the service tried to open the microphone. */
    private var attempts = 0

    /** Runs the moment the microphone is refused, so a test can put another refresh in the looper right behind it. */
    private var afterRefusal: (() -> Unit)? = null

    private object FakeSpotter : LoadedSpotter {
        override fun push(samples: FloatArray, count: Int) = emptyList<WakeTarget>()
        override fun reset() = Unit
        override fun close() = Unit
    }

    @Before
    fun running() {
        // A bundle and a microphone stand in for the native ones, so the service really listens here.
        WakeService.loadSpotter = { _, _ -> FakeSpotter }
        WakeService.openMic = { _, onHit, onStopped ->
            attempts++
            if (refusals.removeFirstOrNull() == true) { afterRefusal?.invoke(); null } else FakeCapture(onHit, onStopped).also { captures += it }
        }
        Calls.startAbandoned(); Calls.ended()
        ShadowLog.clear()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Always) }
    }

    @After
    fun stopped() {
        controller?.let { runCatching { it.destroy() } }
        controller = null
        WakeService.loadSpotter = { dir, onFailure -> WakeSpotter.load(dir, onFailure) }
        WakeService.openMic = { spotter, onHit, onStopped -> MicCapture.open(spotter, onHit, onStopped) }
        // The Feel setting is the process's; leaving Always on would reach the next class (PR #8, round 5).
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.WithHeadset) }
        shadowOf(manager).setNotificationsEnabled(true)
    }

    private fun start(): ServiceController<WakeService> =
        Robolectric.buildService(WakeService::class.java, Intent(context, WakeService::class.java)).create().startCommand(0, 1)
            .also { controller = it }
            // The service's first refreshes (the settings and calls flows, and the bundle's load, which finishes off the
            // main thread) arrive on the main looper: let them all in before a test blocks anything, or one of them, not
            // the broadcast under test, would stop the service (PR #8 round 4, Opus (a)).
            .also { awaitLoaded(it.get()) }

    private fun awaitLoaded(service: WakeService) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!service.spotterReady && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the bundle's load came back", service.spotterReady)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun wake(setting: WakeListening) {
        FeelStore.get(context).update { it.copy(wakeListening = setting) }
        idle()
    }

    private fun swipe() {
        manager.cancel(QuickStart.NOTIFICATION_ID)
        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))
    }

    private val shownText: String?
        get() = shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private val openCaptures get() = captures.count { !it.closed }

    private fun block(channel: Boolean) {
        if (channel) {
            manager.deleteNotificationChannel("quick_start")
            manager.createNotificationChannel(NotificationChannel("quick_start", "Quick start", NotificationManager.IMPORTANCE_NONE))
        } else {
            shadowOf(manager).setNotificationsEnabled(false)
        }
    }

    private fun send(action: String) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a running service stays up while the notification is allowed`() {
        val service = start().get()

        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    // Item 1 (round 4): Android says the channel was blocked; the service need not wait for its next event.
    @Test
    fun `the Quick start channel blocked while the service runs stops it at once`() {
        val service = start().get()
        block(channel = true)

        assertEquals("listening before the block", 1, openCaptures)

        send(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)

        assertEquals("the microphone is released", 0, openCaptures)
        assertTrue("the service stopped", shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `the app's notifications blocked while the service runs stops it at once`() {
        val service = start().get()
        block(channel = false)

        send(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)

        assertEquals("the microphone is released", 0, openCaptures)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    // Item 2 (round 4): refresh itself looks at the block, with no broadcast to help.
    @Test
    fun `a block found by the next refresh stops the service`() {
        val controller = start()
        block(channel = true)

        controller.startCommand(0, 2)

        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
    }

    // Item 3 (round 4): from Android 14 the ongoing notification can be swiped away, and listening would go on unseen.
    @Test
    fun `the notification swiped away while the service runs comes straight back`() {
        start()
        manager.cancel(QuickStart.NOTIFICATION_ID)
        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))

        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNotNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    // Round 5 (Opus, Haiku): with nothing listening the notification is only the lock-screen button, and a swipe stands.
    @Test
    fun `the notification swiped away with no wake service running stays away`() {
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Off) }

        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    @Test
    fun `the notification swiped away after wake listening was switched off stays away, and never says it is listening`() {
        val service = start().get()
        FeelStore.get(context).update { it.copy(wakeListening = WakeListening.Off) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the service stopped itself", shadowOf(service).isStoppedBySelf)
        manager.cancel(QuickStart.NOTIFICATION_ID)

        // The swipe comes between stopSelf() and onDestroy().
        QuickStartReceiver().onReceive(context, Intent(QuickStartReceiver.ACTION_DISMISSED))

        assertNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))
    }

    // PR #8 round 4 (Opus (b)): not only that a delete intent exists, but that it is the one that brings the notification back.
    @Test
    fun `the notification's delete intent is the swipe broadcast, and delivering it brings the notification back`() {
        start()
        val sent = shadowOf(checkNotNull(shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID).deleteIntent)).savedIntent
        assertEquals(QuickStartReceiver::class.java.name, sent.component?.className)
        assertEquals(QuickStartReceiver.ACTION_DISMISSED, sent.action)
        manager.cancel(QuickStart.NOTIFICATION_ID)

        QuickStartReceiver().onReceive(context, sent)

        assertEquals("Listening for wake phrases", shownText)
    }

    // T-293 (h, a provisional decision): after the service stops for a reason other than the switch (here the microphone
    // permission taken away), nothing listens and a swipe stands. The lock-screen button comes back when Radio next opens.
    @Test
    fun `after a stop for another reason a swipe stands, and opening Radio brings the button back`() {
        val controller = start()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        controller.startCommand(0, 2)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)

        swipe()
        assertNull("the swipe stands", shadowOf(manager).getNotification(QuickStart.NOTIFICATION_ID))

        WakeStarter.sync(context, inFront = true)

        assertEquals("Ready", shownText)
    }

    // T-293 item 1 (Haiku, PR #8 round 5): the same instance started again before onDestroy() listens again, and its
    // notification must come back after a swipe as it did the first time.
    @Test
    fun `switched Off then Always again before the service is gone, a swipe brings the notification back`() {
        val controller = start()
        wake(WakeListening.Off)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        wake(WakeListening.Always)
        // What the Feel page's change does: WakeStarter.sync starts the service, the same instance, not destroyed yet.
        controller.startCommand(0, 2)
        idle()
        assertEquals("listening again", 1, openCaptures)

        swipe()

        assertEquals("Listening for wake phrases", shownText)
    }

    // T-293 (Opus (g), PR #8 round 5): between stop() and onDestroy() nothing may reopen the microphone.
    @Test
    fun `a change that comes after the service stopped itself opens no microphone`() {
        start()
        wake(WakeListening.Off)
        assertEquals(0, openCaptures)

        wake(WakeListening.Always)

        assertEquals("nothing opened without a start", 1, captures.size)
        assertEquals(0, openCaptures)
    }

    // T-293 (CodeRabbit c, PR #8): Android refusing the microphone is retried, and the notification doesn't say "Ready".
    @Test
    fun `a microphone Android refuses is tried again, and the notification says it is paused`() {
        refusals += true
        start()
        assertEquals(0, captures.size)
        assertEquals("Paused: microphone unavailable", shownText)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertEquals("tried again", 1, openCaptures)
        assertEquals("Listening for wake phrases", shownText)
    }

    // T-340: the service answers a refusal by posting its back-off to the looper. Any refresh already queued ahead of it (a
    // settings or call emission, the Feel page starting the service again) used to run first, see nothing paused, and open the
    // microphone again at once: the 2 s wait skipped, and the back-off that followed then shut that capture. Under load the
    // flows arrive in that order now and then, which showed up as the test above failing about 1 run in 40.
    @Test
    fun `a refresh queued right behind a refusal does not open the microphone again before the wait`() {
        refusals += true
        afterRefusal = { Handler(Looper.getMainLooper()).post { controller?.startCommand(0, 2) } }
        start()
        assertEquals("the refusal was the only attempt so far", 1, attempts)
        assertEquals(0, captures.size)
        assertEquals("Paused: microphone unavailable", shownText)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertEquals("tried again after the wait", 2, attempts)
        assertEquals(1, openCaptures)
        assertEquals("Listening for wake phrases", shownText)
    }

    // T-293 (CodeRabbit d, PR #8): a failure reported late by a capture already replaced must not close the new one.
    @Test
    fun `a late failure from an old capture leaves the new one open`() {
        start()
        val first = captures.single()
        first.onStopped(first)
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        val second = captures.last()
        assertFalse("a new capture opened after the retry", second === first || second.closed)

        first.onStopped(first)
        idle()

        assertFalse("the new capture is still open", second.closed)
        assertEquals("Listening for wake phrases", shownText)
    }

    // T-293 part 3 (#25 reviews): a healthy run starts the back-off over, so a refusal after it is tried again in 2 s,
    // not at the 2-minute step that earlier refusals had reached.
    @Test
    fun `after a healthy run a new refusal is tried again in two seconds`() {
        refusals += listOf(true, true, true, false, true)
        start()
        for (wait in listOf(3L, 11L, 31L)) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(wait))
        assertEquals("listening after three refusals", 1, openCaptures)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
        wake(WakeListening.WithHeadset)
        wake(WakeListening.Always)
        assertEquals("Paused: microphone unavailable", shownText)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertEquals("Listening for wake phrases", shownText)
    }

    // T-293 part 3 (#25 reviews): with nothing to listen for (no headset), there is nothing to retry: not "Paused".
    @Test
    fun `paused, then the policy stops wanting the microphone, it says Ready at once`() {
        refusals += true
        start()
        assertEquals("Paused: microphone unavailable", shownText)

        wake(WakeListening.WithHeadset)

        assertEquals("Ready", shownText)
    }

    // T-293 part 3 (#25 reviews): stop() leaves nothing paused or counted, so a start before onDestroy() listens at once.
    @Test
    fun `a start after stop begins again with no pause and no failures counted`() {
        refusals += listOf(true, true)
        val controller = start()
        assertEquals("Paused: microphone unavailable", shownText)
        wake(WakeListening.Off)
        wake(WakeListening.Always)

        controller.startCommand(0, 2)
        idle()

        assertEquals("tried at once, not held by the old pause", 2, attempts)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals("and again 2 s later, the first step", 1, openCaptures)
    }

    // #29 round 2 (Opus, Sonnet): the run most often ends in a wake phrase, not a stop. After a healthy one ends in
    // "Hey Otto", a refusal when the call is over is tried again in 2 s, not at the 2-minute step.
    @Test
    fun `after a healthy run that ends in a wake phrase, a refusal after the call is tried again in two seconds`() {
        refusals += listOf(true, true, true, false, true)
        start()
        for (wait in listOf(3L, 11L, 31L)) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(wait))
        val healthy = captures.single { !it.closed }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))

        healthy.onHit(healthy, WakeTarget("otto", "Otto"))
        Calls.startAccepted()
        idle()
        assertEquals("the phrase took the microphone for the call", 0, openCaptures)
        Calls.startAbandoned()
        idle()
        assertEquals("Paused: microphone unavailable", shownText)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertEquals("Listening for wake phrases", shownText)
    }

    // #29 round 2 (Sonnet): a start Android refuses while the service is already in the foreground leaves the plain
    // notification behind, as stop() does, and nothing listening.
    @Test
    fun `a start Android refuses after the service is in the foreground keeps the notification and listens no more`() {
        val controller = start()
        assertEquals(1, openCaptures)
        shadowOf(controller.get()).setThrowInStartForeground(IllegalStateException("refused for the test"))

        controller.startCommand(0, 2)
        idle()
        assertEquals("the microphone is released before onDestroy()", 0, openCaptures)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
        this.controller = null

        assertEquals("the plain notification stays", "Ready", shownText)
    }
}
