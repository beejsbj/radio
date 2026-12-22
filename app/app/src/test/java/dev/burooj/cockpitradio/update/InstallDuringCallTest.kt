package dev.burooj.cockpitradio.update

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.media.AudioManager.MODE_NORMAL
import android.os.Looper
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.calling.FakeCallAudio
import dev.burooj.cockpitradio.calling.StartCallActivity
import dev.burooj.cockpitradio.calling.TileStartActivity
import dev.burooj.cockpitradio.settings.RadioSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.TimeUnit

/** A real service start against a synthetic update. No APK goes to Android and no call gets past lookup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class InstallDuringCallTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()
    private fun requestCall() = Robolectric.buildService(CallService::class.java,
        CallService.startIntent(context, "otto", "Otto", null)).create().startCommand(0, 1)

    // The service does its installer and voice lookups on real IO threads outside the updater's test clock.
    private fun awaitService(message: String, ready: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            Thread.sleep(10)
        }
        assertTrue(message, ready())
    }

    @Test fun `a muted tile waits for the service to explain a reserved update before leaving`() {
        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        notifications.setNotificationsEnabled(false)
        assertTrue(Calls.reserveInstall())
        try {
            val tile = Robolectric.buildActivity(TileStartActivity::class.java).setup()
            try {
                val start = requireNotNull(shadowOf(context).nextStartedService)
                assertFalse("the tile left before Android could display the refusal", tile.get().isFinishing)
                val blocked = Robolectric.buildService(CallService::class.java, start).create().startCommand(0, 1)
                try {
                    assertEquals("Radio is updating. Try calling again when it finishes.", ShadowToast.getTextOfLatestToast())
                    assertFalse(Calls.isActive)
                    assertTrue(shadowOf(blocked.get()).isStoppedBySelf)
                    awaitService("tile should leave after the explanation") { tile.get().isFinishing }
                    shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
                    assertEquals("Radio is updating. Try calling again when it finishes.", ShadowToast.getTextOfLatestToast())
                } finally {
                    blocked.destroy()
                }
            } finally {
                tile.pause().stop().destroy()
            }
        } finally {
            Calls.releaseInstall()
            RadioSettings.forgetForTest()
        }
    }

    @Test fun `the assistant with notifications off leaves before voice lookup returns`() {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_ASSISTANT)
        val intent = Intent(Intent.ACTION_ASSIST).setClass(context, StartCallActivity::class.java)
        val lookup = CallService.voiceLookup
        val reached = CompletableDeferred<Unit>()
        CallService.voiceLookup = { _, _, _ -> reached.complete(Unit); awaitCancellation() }
        val entry = Robolectric.buildActivity(StartCallActivity::class.java, intent).setup()
        try {
            assertFalse(entry.get().isFinishing)
            val start = requireNotNull(shadowOf(context).nextStartedService)
            val accepted = Robolectric.buildService(CallService::class.java, start).create().startCommand(0, 1)
            try {
                awaitService("release the entry without waiting for the voice") {
                    reached.isCompleted && entry.get().isFinishing
                }
                assertTrue(Calls.isActive)
            } finally {
                accepted.destroy()
            }
        } finally {
            entry.pause().stop().destroy()
            CallService.voiceLookup = lookup
            RadioSettings.forgetForTest()
        }
    }

    @Test fun `a muted tile cannot stay on top if Android never delivers the request`() {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val tile = Robolectric.buildActivity(TileStartActivity::class.java).setup()
        try {
            assertFalse(tile.get().isFinishing)
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            assertTrue(tile.get().isFinishing)
            assertEquals("Call start not confirmed. Check Radio before trying again.", ShadowToast.getTextOfLatestToast())
            assertFalse(Calls.isActive)
        } finally {
            tile.pause().stop().destroy()
        }
    }

    @Test fun `a sealed Radio session still prevents a call after the process lost its hold`() {
        val installer = context.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
        })
        // Robolectric has no pending-install switch. Model the API 34 session Android still owns.
        ReflectionHelpers.setField(requireNotNull(installer.getSessionInfo(id)), "sealed", true)
        checkRecovery("Radio is updating. Try calling again when it finishes.") { installer.abandonSession(id) }
    }

    @Implements(PackageInstaller::class)
    class InstallerLookup {
        companion object { @Volatile var unavailable = false }

        @Implementation fun getMySessions(): List<PackageInstaller.SessionInfo> {
            if (unavailable) throw SecurityException("Synthetic lookup failure")
            return emptyList()
        }
    }

    @Config(shadows = [InstallerLookup::class])
    @Test fun `a failed session lookup explains why the call stopped and the next call can start`() {
        InstallerLookup.unavailable = true
        checkRecovery("Radio couldn't check whether it's updating. Try calling again.") { InstallerLookup.unavailable = false }
    }

    private fun checkRecovery(message: String, recover: () -> Unit) {
        val lookup = CallService.voiceLookup
        val devices = CallService.callAudioDevices
        val audio = FakeCallAudio()
        val reachedLookup = CompletableDeferred<Unit>()
        CallService.voiceLookup = { _, _, _ -> reachedLookup.complete(Unit); awaitCancellation() }
        CallService.callAudioDevices = { audio }
        try {
            val blocked = requestCall()
            try {
                awaitService("the install check should stop the service") { shadowOf(blocked.get()).isStoppedBySelf }
                assertFalse(Calls.isActive)
                assertFalse(reachedLookup.isCompleted)
                assertTrue(shadowOf(blocked.get()).isForegroundStopped)
                assertEquals(MODE_NORMAL, audio.radioRequest)
                assertNull(audio.routed)
                assertEquals(0, audio.modeWatchers.size + audio.outputWatchers.size)
                assertEquals(message, ShadowToast.getTextOfLatestToast())
            } finally {
                blocked.destroy()
                recover()
            }
            val next = requestCall()
            try {
                awaitService("a fresh call should reach voice lookup after recovery") { reachedLookup.isCompleted }
                assertTrue(Calls.isActive)
            } finally {
                next.destroy()
            }
        } finally {
            CallService.voiceLookup = lookup
            CallService.callAudioDevices = devices
            RadioSettings.forgetForTest()
        }
    }

    @Test fun `a call requested after the final install check is refused until Android declines`() =
        checkHold(cancel = false)

    @Test fun `cancelling at confirmation frees the call entry point`() = checkHold(cancel = true)

    private fun checkHold(cancel: Boolean) = runTest {
        val bytes = "test".toByteArray()
        val build = AppBuild(2, "two", "abc1234", "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08", 4, "Synthetic")
        val source = object : UpdateSource {
            override suspend fun latestBuild() = build
            override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) = into.writeBytes(bytes)
        }
        val finish = CompletableDeferred<Unit>()
        val installer = object : ApkInstaller {
            override fun canInstall() = true
            override suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit, mayCommit: suspend () -> Boolean): UpdateFailure {
                check(mayCommit())
                onNeedsConfirmation()
                finish.await()
                return UpdateFailure.Declined()
            }
        }
        val updater = Updater(source, installer, { 1 }, { "one" }, tmp.newFolder(), this,
            PreferencesPendingInstall(context), StandardTestDispatcher(testScheduler), Calls.active)

        val lookup = CallService.voiceLookup
        val reachedLookup = CompletableDeferred<Unit>()
        CallService.voiceLookup = { _, _, _ -> reachedLookup.complete(Unit); awaitCancellation() }
        try {
            updater.check(manual = true)
            advanceUntilIdle()
            updater.install()
            advanceUntilIdle()
            assertEquals(UpdateState.Installing(build, needsConfirmation = true), updater.state.value)
            val blocked = requestCall()
            try {
                assertFalse("no call during an install", Calls.isActive)
                assertTrue(shadowOf(blocked.get()).isStoppedBySelf)
                assertEquals("Radio is updating. Try calling again when it finishes.", ShadowToast.getTextOfLatestToast())
            } finally {
                blocked.destroy()
            }

            if (cancel) updater.cancel() else finish.complete(Unit)
            advanceUntilIdle()
            if (cancel) assertEquals(UpdateState.Idle, updater.state.value)
            else assertTrue((updater.state.value as UpdateState.Failed).failure is UpdateFailure.Declined)
            val next = requestCall()
            try {
                awaitService("the next call passed the Android session check") { reachedLookup.isCompleted }
                assertTrue("giving up the update releases call starts", Calls.isActive)
            } finally {
                next.destroy()
            }
        } finally {
            finish.complete(Unit)
            CallService.voiceLookup = lookup
            RadioSettings.forgetForTest()
        }
    }
}
