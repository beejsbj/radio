package dev.burooj.cockpitradio.calling

import android.content.Intent
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.voice.VoiceEngine
import org.robolectric.RuntimeEnvironment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The call's foreground service never outlives the call (Sonnet's review, finding 6). */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
// T-270: in name order, so the `zz ...` test at the end always runs after the fatal-error one and checks it left nothing behind.
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class CallServiceTest {
    // Calls is process-wide: a test that leaves a start or a call behind (an Error from a lookup skips every
    // clear, as the process would die in production) must not decide another test's first assertion.
    private fun resetCalls() { Calls.startAbandoned(); Calls.ended() }
    @Before fun resetCallsBefore() = resetCalls()
    @After fun resetCallsAfter() = resetCalls()

    private fun deliver(action: String): CallService =
        Robolectric.buildService(CallService::class.java, Intent().setAction(action)).create().startCommand(0, 1).get()

    @Test fun `a stray Talk with no call running leaves no foreground service behind`() {
        assertNull(Calls.current.value)

        val service = deliver(CallService.ACTION_TALK)

        assertTrue("stopped itself", shadowOf(service).isStoppedBySelf)
        assertTrue("its notification is gone", shadowOf(service).isForegroundStopped)
    }

    @Test fun `an End call with no call running leaves no foreground service behind`() {
        val service = deliver(CallService.ACTION_END)

        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun `the call button hands the bot's voice to the service so the call needn't wait for the bot list`() {
        val intent = CallService.startIntent(context, "otto", "Otto", "am_michael")

        assertEquals(CallService.ACTION_START, intent.action)
        assertEquals("am_michael", intent.getStringExtra(CallService.EXTRA_VOICE))
    }

    @Test fun `a bot with no voice is handed over as the engine default, not looked up again`() {
        val intent = CallService.startIntent(context, "a-new-bot", "A new bot", "")

        assertTrue(intent.hasExtra(CallService.EXTRA_VOICE))
        assertEquals("", intent.getStringExtra(CallService.EXTRA_VOICE))
    }

    @Test fun `a start with no voice (adb, proofs) leaves the voice to be looked up`() {
        assertFalse(CallService.startIntent(context, "otto", "Otto", null).hasExtra(CallService.EXTRA_VOICE))
    }

    private fun bot(vararg voice: Pair<String, String>) =
        Bot("otto", "Otto", null, null, null, isDefault = true, voice = mapOf(*voice))

    @Test fun `the call button hands over the voice the bot has for the engine a call speaks with`() {
        val bot = bot("kokoro" to "am_michael", "supertonic" to "M1")

        val kokoro = CallService.startIntentFor(context, bot, VoiceEngine.Kokoro)
        val supertonic = CallService.startIntentFor(context, bot, VoiceEngine.Supertonic)

        assertEquals("am_michael", kokoro.getStringExtra(CallService.EXTRA_VOICE))
        assertEquals("kokoro", kokoro.getStringExtra(CallService.EXTRA_ENGINE))
        assertEquals("M1", supertonic.getStringExtra(CallService.EXTRA_VOICE))
        assertEquals("supertonic", supertonic.getStringExtra(CallService.EXTRA_ENGINE))
        assertEquals("otto", kokoro.getStringExtra(CallService.EXTRA_BOT))
        assertEquals("Otto", kokoro.getStringExtra(CallService.EXTRA_NAME))
    }

    @Test fun `the call button hands over the engine default for a bot with no voice for that engine, rather than a lookup`() {
        val intent = CallService.startIntentFor(context, bot("supertonic" to "M1"), VoiceEngine.Kokoro)

        assertTrue("an absent extra would send the service to look it up", intent.hasExtra(CallService.EXTRA_VOICE))
        assertEquals("", intent.getStringExtra(CallService.EXTRA_VOICE))
    }

    // T-244: an adb start with no voice looks the voice up first, and for that moment there is no
    // call yet. A Talk (or any stray intent) that arrived then found no call and stopped the service,
    // cancelling the start it was meant to join.
    @Test fun `a Talk that comes while an adb start is looking up the voice leaves the start running`() {
        val lookup = CompletableDeferred<String>()
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        try {
            val controller = Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1)
            val service = controller.get()
            assertFalse("the start is waiting for the voice", shadowOf(service).isStoppedBySelf)

            controller.withIntent(Intent().setAction(CallService.ACTION_TALK)).startCommand(0, 2)

            assertFalse("Talk didn't end the start", shadowOf(service).isStoppedBySelf)
            assertFalse(shadowOf(service).isForegroundStopped)
            assertEquals(
                "the notification still says who the call is with (as a call notification's title, the bot's name: T-273)",
                "Otto",
                shadowOf(service).lastForegroundNotification.extras.getString(android.app.Notification.EXTRA_TITLE),
            )

            controller.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 3)

            assertTrue("End still stops it", shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
        } finally {
            CallService.voiceLookup = ::lookupVoice
        }
    }

    // T-247 item 2: the updater holds an install while a call runs, and for the moment an adb start looks
    // up its voice no call exists yet, so the hold couldn't see it.
    @Test fun `a call that is still looking up its voice already counts as a call for the update hold`() {
        val lookup = CompletableDeferred<String>()
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        try {
            assertFalse("no call before the start", kotlinx.coroutines.runBlocking { Calls.active.first() })
            val controller = Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1)

            assertNull("no call yet: the voice is still being looked up", Calls.current.value)
            assertTrue("the hold sees the start", kotlinx.coroutines.runBlocking { Calls.active.first() })

            controller.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)
            assertFalse("a start that was ended is no call", kotlinx.coroutines.runBlocking { Calls.active.first() })
        } finally {
            CallService.voiceLookup = ::lookupVoice
        }
    }

    // PR #32 round 2: a lookup that throws must not leave the foreground service running with no call
    // (and must not crash the app: nothing above the start job catches it).
    @Test fun `a start whose voice lookup throws stops the service instead of leaving it running`() {
        CallService.voiceLookup = { _, _, _ -> throw IllegalStateException("the lookup broke") }
        try {
            val service = Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1).get()

            val deadline = System.currentTimeMillis() + 5_000
            while (!shadowOf(service).isStoppedBySelf && System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            assertTrue("the service stopped itself", shadowOf(service).isStoppedBySelf)
            assertTrue("its notification is gone", shadowOf(service).isForegroundStopped)
        } finally {
            CallService.voiceLookup = ::lookupVoice
        }
    }

    // PR #37 round 2: a start counts as "a call" for the updater from the moment it is accepted, so every
    // way a start can fail has to give that up, or the install is held for good.
    @Test fun `a start whose voice lookup throws leaves no call active`() {
        val lookup = CompletableDeferred<String>()
        CallService.voiceLookup = { _, _, _ -> lookup.await() }
        try {
            val service = Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1).get()
            assertTrue("a start waiting for its voice counts as a call", Calls.isActive)

            lookup.completeExceptionally(IllegalStateException("the lookup broke"))
            val deadline = System.currentTimeMillis() + 5_000
            while (!shadowOf(service).isStoppedBySelf && System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            assertTrue("the service stopped itself", shadowOf(service).isStoppedBySelf)
            assertFalse("and nothing is holding the updater", Calls.isActive)
        } finally {
            CallService.voiceLookup = ::lookupVoice
            Calls.startAbandoned()
        }
    }

    @Test fun `a start ended before its voice arrives leaves no call active`() {
        CallService.voiceLookup = { _, _, _ -> CompletableDeferred<String>().await() }
        try {
            val controller = Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1)
            assertTrue(Calls.isActive)

            controller.withIntent(Intent().setAction(CallService.ACTION_END)).startCommand(0, 2)

            assertFalse(Calls.isActive)
        } finally {
            CallService.voiceLookup = ::lookupVoice
            Calls.startAbandoned()
        }
    }

    // PR #32 round 3 (Hydrogen, Haiku): the start job stops the service for an Exception, but an Error
    // (running out of memory, a missing library, a failed assertion) is not its to hide: it goes on to
    // the uncaught-exception handler, as it did before.
    @Test fun `an Error from a start's voice lookup is not swallowed`() {
        class Fatal : Error("not for the start job to hide")
        // The collector only keeps what it hears once some test in the JVM has used a TestScope (in a full run
        // one always has): do that here, so this test is the same alone as in the suite.
        kotlinx.coroutines.test.runTest { }
        val reached = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val main = Thread.currentThread()
        val previous = main.uncaughtExceptionHandler
        main.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> reached.set(e) }
        CallService.voiceLookup = { _, _, _ -> throw Fatal() }
        try {
            Robolectric.buildService(
                CallService::class.java,
                CallService.startIntent(context, "otto", "Otto", null),
            ).create().startCommand(0, 1)

            val deadline = System.currentTimeMillis() + 5_000
            while (reached.get() == null && System.currentTimeMillis() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            assertTrue("the Error reached the uncaught handler: ${reached.get()}", reached.get() is Fatal)
        } finally {
            CallService.voiceLookup = ::lookupVoice
            main.uncaughtExceptionHandler = previous
        }
        // The same Error was also reported to kotlinx-coroutines-test's collector, which keeps it for the next
        // `runTest` in the JVM and fails that test with UncaughtExceptionsBeforeTest (T-270). Take it out here,
        // where it is expected: a TestScope run reports it once, and it is gone. It must be exactly that one Error
        // (the same instance the handler saw): anything else in there is some other test's leak, and draining it
        // here would hide it.
        val collected = runCatching { kotlinx.coroutines.test.runTest { } }.exceptionOrNull()
        assertEquals(
            "the collector held exactly the Error this test threw, for the next test: $collected",
            listOf(reached.get()),
            collected?.suppressed?.toList(),
        )
    }

    // T-270: the Error the fatal test throws on purpose is reported to kotlinx-coroutines-test's collector as well as
    // to the thread's handler, and a later `runTest` in the JVM (any test using a TestScope, or a Compose rule) used to
    // fail with UncaughtExceptionsBeforeTest for it. This is the check that nothing is left behind if someone takes the
    // drain out. Its name starts with "zz" on purpose: @FixMethodOrder(NAME_ASCENDING) then runs it last in this class,
    // after the fatal test. Rename it to something that sorts before "an Error..." and the check silently stops
    // running after the fatal test.
    @Test fun `zz the next test after the fatal one starts clean`() {
        kotlinx.coroutines.test.runTest { }
    }
}
