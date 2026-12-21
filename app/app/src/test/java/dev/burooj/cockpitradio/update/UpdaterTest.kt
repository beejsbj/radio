package dev.burooj.cockpitradio.update

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.calling.Calls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The updater's rules, on a JVM: when an update is offered, and that nothing reaches Android's
 * installer unless it is exactly the build the backend published.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {
    @get:Rule val tmp = TemporaryFolder()

    private val apkBytes = ByteArray(300_000) { (it * 31).toByte() }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun build(code: Long = 12, bytes: ByteArray = apkBytes) = AppBuild(
        versionCode = code,
        versionName = "0.1.$code+4ea73ca",
        sha = "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012",
        sha256 = sha256(bytes),
        size = bytes.size.toLong(),
        summary = "T-232: History keeps a message's kind",
    )

    private class FakeSource(var latest: AppBuild?, var bytes: ByteArray, var failure: Exception? = null) : UpdateSource {
        var downloads = 0
        override suspend fun latestBuild(): AppBuild? {
            failure?.let { throw it }
            return latest
        }

        override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) {
            failure?.let { throw it }
            downloads++
            into.writeBytes(bytes)
            onProgress(bytes.size.toLong())
        }
    }

    private class FakeInstaller(var allowed: Boolean = true, var refusal: UpdateFailure? = null) : ApkInstaller {
        val installed = mutableListOf<ByteArray>()
        val checksums = mutableListOf<String>()
        var staleSweeps = 0
        /** When set, install() asks for a confirmation and then waits, as Android does while Burooj decides. */
        var waitsForConfirmation = false
        var cancelled = false
        override fun canInstall() = allowed
        override fun abandonStaleSessions() { staleSweeps++ }
        /** Runs while the file is being copied into Android's session, before the install asks whether it may commit. */
        var whileCopying: (() -> Unit)? = null
        var abandoned = 0
        override suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit, mayCommit: suspend () -> Boolean): UpdateFailure? {
            whileCopying?.let { whileCopying = null; it() }
            if (!mayCommit()) {
                abandoned++
                return UpdateFailure.CallStarted()
            }
            installed += apk.readBytes()
            checksums += sha256
            if (waitsForConfirmation) {
                onNeedsConfirmation()
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            return refusal
        }
    }

    private class MemoryPending : PendingInstallStore {
        var held: Pair<Long, String>? = null
        /** Runs inside remember(): a tap on Cancel landing at that instant. */
        var onRemember: (() -> Unit)? = null
        override fun remember(versionCode: Long, versionName: String) { held = versionCode to versionName; onRemember?.invoke() }
        override fun recall() = held
        override fun forget() { held = null }
    }

    private class Rig(
        val source: FakeSource,
        val installer: FakeInstaller,
        val pending: MemoryPending,
        val updater: Updater,
        val cache: File,
    )

    private fun TestScope.rig(
        installedCode: Long = 10,
        source: FakeSource = FakeSource(null, apkBytes),
        installer: FakeInstaller = FakeInstaller(),
        callActive: Flow<Boolean> = flowOf(false),
        hint: OneTimeHint = OneTimeHint.Never,
    ): Rig {
        val cache = tmp.newFolder()
        val pending = MemoryPending()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val updater = Updater(
            source, installer, { installedCode }, { "0.1.$installedCode+0000000" }, cache,
            scope = this, pending = pending, io = dispatcher, callActive = callActive, playProtectHint = hint,
        )
        return Rig(source, installer, pending, updater, cache)
    }

    private fun Rig.leftovers() = File(cache, "updates").walkTopDown().filter { it.isFile }.toList()

    @Test fun `only a greater version code is an update`() {
        val latest = build(code = 12)
        assertEquals(latest, offeredUpdate(latest, installedVersionCode = 11))
        assertNull("the same build", offeredUpdate(latest, installedVersionCode = 12))
        assertNull("an older build", offeredUpdate(latest, installedVersionCode = 13))
        assertNull("nothing published", offeredUpdate(null, installedVersionCode = 1))
    }

    @Test fun `a check offers a newer build and says nothing is new otherwise`() = runTest {
        val newer = rig(installedCode = 10, source = FakeSource(build(12), apkBytes))
        newer.updater.check(manual = true)
        advanceUntilIdle()
        assertEquals(UpdateState.Available(build(12)), newer.updater.state.value)

        val same = rig(installedCode = 12, source = FakeSource(build(12), apkBytes))
        same.updater.check(manual = true)
        advanceUntilIdle()
        assertEquals(UpdateState.UpToDate("0.1.12+0000000"), same.updater.state.value)

        val quiet = rig(installedCode = 12, source = FakeSource(build(12), apkBytes))
        quiet.updater.check(manual = false)
        advanceUntilIdle()
        assertEquals("the automatic check at open stays quiet when there is nothing", UpdateState.Idle, quiet.updater.state.value)

        val none = rig(source = FakeSource(null, apkBytes))
        none.updater.check(manual = true)
        advanceUntilIdle()
        assertEquals(UpdateState.UpToDate("0.1.10+0000000", nothingPublished = true), none.updater.state.value)
    }

    @Test fun `an unreachable backend is said plainly by a tap and silently at open`() = runTest {
        val source = FakeSource(null, apkBytes, failure = BackendException.Unreachable(IOException("timeout")))
        val manual = rig(source = source)
        manual.updater.check(manual = true)
        advanceUntilIdle()
        val failed = manual.updater.state.value as UpdateState.Failed
        assertTrue(failed.failure.message, "Tailscale" in failed.failure.message)

        val auto = rig(source = source)
        auto.updater.check(manual = false)
        advanceUntilIdle()
        assertEquals(UpdateState.Idle, auto.updater.state.value)
    }

    @Test fun `a refused key is said plainly`() = runTest {
        val r = rig(source = FakeSource(null, apkBytes, failure = BackendException.Unauthorized()))
        r.updater.check(manual = true)
        advanceUntilIdle()
        assertTrue("device key" in (r.updater.state.value as UpdateState.Failed).failure.message)
    }

    @Test fun `an apk whose sha256 is not the published one is refused and never installed`() = runTest {
        val tampered = apkBytes.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
        val r = rig(source = FakeSource(build(12), tampered))
        r.updater.check(manual = true)
        advanceUntilIdle()

        r.updater.install()
        advanceUntilIdle()

        val failed = r.updater.state.value as UpdateState.Failed
        assertTrue(failed.failure is UpdateFailure.Corrupt)
        assertTrue(failed.failure.message, "installed nothing" in failed.failure.message)
        assertTrue("Android's installer was never reached", r.installer.installed.isEmpty())
        assertTrue("the bad download is deleted", r.leftovers().isEmpty())
        assertNull("nothing is remembered as installing", r.pending.held)
        assertEquals("the build's details are kept (the download is deleted and redone), so Try again is one tap", build(12), failed.build)
    }

    @Test fun `an apk of the wrong size is refused and never installed`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes.copyOf(apkBytes.size - 1)))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()

        assertTrue((r.updater.state.value as UpdateState.Failed).failure is UpdateFailure.WrongSize)
        assertTrue(r.installer.installed.isEmpty())
        assertTrue(r.leftovers().isEmpty())
    }

    @Test fun `the verified download is what Android's installer receives`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()

        assertEquals(1, r.installer.installed.size)
        assertTrue(apkBytes.contentEquals(r.installer.installed.single()))
        assertEquals("a later start can tell it was installing", UpdateState.Updated("0.1.12+4ea73ca"), r.updater.state.value)
        assertTrue("the cached copy is cleared once Android has it", r.leftovers().isEmpty())
    }

    @Test fun `Android refusing the install is said in words and can be retried`() = runTest {
        val refusal = installFailure(android.content.pm.PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, null)!!
        val r = rig(source = FakeSource(build(12), apkBytes), installer = FakeInstaller(refusal = refusal))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()

        val failed = r.updater.state.value as UpdateState.Failed
        assertTrue(failed.failure.message, "signed with a different key" in failed.failure.message)
        assertNull(r.pending.held)

        r.installer.refusal = null
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.Updated)
    }

    @Test fun `without permission to install the update waits, and carries on once it is given`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes), installer = FakeInstaller(allowed = false))
        r.updater.check(manual = true)
        advanceUntilIdle()

        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.NeedsPermission(build(12)), r.updater.state.value)
        assertEquals("nothing is downloaded before Android would let it install", 0, r.source.downloads)

        r.installer.allowed = true
        r.updater.permissionMayHaveChanged()
        advanceUntilIdle()
        assertEquals(1, r.installer.installed.size)
    }

    @Test fun `a full disk is said plainly`() = runTest {
        val source = object : UpdateSource {
            override suspend fun latestBuild() = build(12)
            override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) {
                throw IOException("No space left on device")
            }
        }
        val cache = tmp.newFolder()
        val updater = Updater(source, FakeInstaller(), { 10 }, { "x" }, cache, this, MemoryPending(), StandardTestDispatcher(testScheduler))
        updater.check(manual = true)
        advanceUntilIdle()
        updater.install()
        advanceUntilIdle()
        val failed = updater.state.value as UpdateState.Failed
        assertTrue(failed.failure.message, "Free some space" in failed.failure.message)
    }

    @Test fun `after a restart the updater says the update took, or forgets it didn't`() = runTest {
        val took = rig(installedCode = 12)
        took.pending.held = 12L to "0.1.12+4ea73ca"
        took.updater.noteEarlierInstall()
        assertEquals(UpdateState.Updated("0.1.12+4ea73ca"), took.updater.state.value)
        assertNull(took.pending.held)

        val didnt = rig(installedCode = 10)
        didnt.pending.held = 12L to "0.1.12+4ea73ca"
        didnt.updater.noteEarlierInstall()
        assertEquals(UpdateState.Idle, didnt.updater.state.value)
        assertNull(didnt.pending.held)
        assertFalse(File(didnt.cache, "updates").exists())
    }

    @Test fun `the check at open does not wipe the Radio updated banner`() = runTest {
        val r = rig(installedCode = 12, source = FakeSource(build(12), apkBytes))
        r.pending.held = 12L to "0.1.12+4ea73ca"
        r.updater.noteEarlierInstall()
        assertEquals(UpdateState.Updated("0.1.12+4ea73ca"), r.updater.state.value)

        r.updater.check(manual = false)
        advanceUntilIdle()

        assertEquals("the automatic check says nothing over it", UpdateState.Updated("0.1.12+4ea73ca"), r.updater.state.value)
        r.updater.dismiss()
        assertEquals(UpdateState.Idle, r.updater.state.value)
    }

    @Test fun `Try again looks at what is published now, not at the build that failed`() = runTest {
        val tampered = apkBytes.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val newerBytes = ByteArray(200_000) { (it * 7).toByte() }
        val source = FakeSource(build(12), tampered)
        val r = rig(source = source)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.Failed)

        // Meanwhile 13 was published, with other bytes.
        source.latest = build(13, newerBytes)
        source.bytes = newerBytes
        r.updater.install()
        advanceUntilIdle()

        assertTrue(newerBytes.contentEquals(r.installer.installed.single()))
        assertEquals(UpdateState.Updated("0.1.13+4ea73ca"), r.updater.state.value)
    }

    @Test fun `Try again with nothing newer anymore says so instead of reinstalling`() = runTest {
        val source = FakeSource(build(12), apkBytes.copyOf(5))
        val r = rig(source = source)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.Failed)

        source.latest = build(10) // withdrawn: the newest published is what is installed
        r.updater.install()
        advanceUntilIdle()

        assertEquals(UpdateState.UpToDate("0.1.10+0000000"), r.updater.state.value)
        assertTrue(r.installer.installed.isEmpty())
    }

    @Test fun `the installer is handed the published checksum to hold the file to as it copies it`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertEquals(listOf(sha256(apkBytes)), r.installer.checksums)
    }

    @Test fun `a download bigger than the published size is refused as too big`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes + 0))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()

        val failed = r.updater.state.value as UpdateState.Failed
        assertTrue(failed.failure.message, "bigger than" in failed.failure.message)
        assertTrue(r.installer.installed.isEmpty())
    }

    @Test fun `install sessions left behind by an earlier run are abandoned when the updater starts`() = runTest {
        val r = rig()
        r.updater.noteEarlierInstall()
        assertEquals(1, r.installer.staleSweeps)
    }

    @Test fun `cancelling while Android waits for Burooj's confirmation stops the install and says nothing is wrong`() = runTest {
        val installer = FakeInstaller().apply { waitsForConfirmation = true }
        val r = rig(source = FakeSource(build(12), apkBytes), installer = installer)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.Installing(build(12), needsConfirmation = true), r.updater.state.value)

        r.updater.cancel()
        advanceUntilIdle()

        assertTrue("the installer was told to give up (it abandons its session)", installer.cancelled)
        assertEquals(UpdateState.Idle, r.updater.state.value)
        assertNull(r.pending.held)
        assertTrue(r.leftovers().isEmpty())
        // Nothing is wedged: a new check works.
        r.updater.check(manual = true)
        advanceUntilIdle()
        assertEquals(UpdateState.Available(build(12)), r.updater.state.value)
    }

    @Test fun `Try again when nothing is published any more says that, not that Radio is up to date`() = runTest {
        val source = FakeSource(build(12), apkBytes.copyOf(5))
        val r = rig(source = source)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.Failed)

        source.latest = null
        r.updater.install()
        advanceUntilIdle()

        assertEquals(UpdateState.UpToDate("0.1.10+0000000", nothingPublished = true), r.updater.state.value)
    }

    @Test fun `cancelling leaves deleting the download to the io dispatcher, not the caller`() = runTest {
        val installer = FakeInstaller().apply { waitsForConfirmation = true }
        val r = rig(source = FakeSource(build(12), apkBytes), installer = installer)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertTrue("the verified download is on disk while Android waits", r.leftovers().isNotEmpty())

        r.updater.cancel()

        assertEquals("the screen answers at once", UpdateState.Idle, r.updater.state.value)
        assertTrue("the caller's thread did no file work", r.leftovers().isNotEmpty())
        advanceUntilIdle()
        assertTrue("it is cleared on io once the install has given up", r.leftovers().isEmpty())
    }

    @Test fun `a partial download left by a killed Radio is swept when the updater starts`() = runTest {
        val r = rig()
        val leftover = File(r.cache, "updates/radio-5.apk.part").apply { parentFile.mkdirs(); writeBytes(ByteArray(1000)) }
        assertNull("no install was pending: this is only what a killed download left", r.pending.held)

        r.updater.noteEarlierInstall()

        assertFalse(leftover.exists())
        assertTrue(r.leftovers().isEmpty())
    }

    @Test fun `cancelling a download stops it, and the screen goes quiet instead of staying on Downloading`() = runTest {
        var stopped = false
        val source = object : UpdateSource {
            override suspend fun latestBuild() = build(12)
            override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) {
                onProgress(10)
                try {
                    awaitCancellation()
                } finally {
                    stopped = true
                }
            }
        }
        val r = rig(source = FakeSource(null, apkBytes))
        val updater = Updater(source, r.installer, { 10 }, { "0.1.10+0000000" }, r.cache, this, r.pending, StandardTestDispatcher(testScheduler))
        updater.check(manual = true)
        advanceUntilIdle()
        updater.install()
        advanceUntilIdle()
        assertTrue(updater.state.value is UpdateState.Downloading)

        updater.cancel()
        advanceUntilIdle()

        assertTrue("the transfer was told to stop", stopped)
        assertEquals(UpdateState.Idle, updater.state.value)
    }

    @Test fun `an update waits for a running call and installs when it ends`() = runTest {
        val call = MutableStateFlow(true)
        val r = rig(source = FakeSource(build(12), apkBytes), callActive = call)
        r.updater.check(manual = true)
        advanceUntilIdle()

        r.updater.install()
        advanceUntilIdle()

        assertEquals("the download goes ahead, the install does not", 1, r.source.downloads)
        assertEquals(UpdateState.WaitingForCall(build(12)), r.updater.state.value)
        assertTrue("Android's installer is not touched while the call runs", r.installer.installed.isEmpty())

        call.value = false
        advanceUntilIdle()

        assertEquals(1, r.installer.installed.size)
        assertEquals(UpdateState.Updated("0.1.12+4ea73ca"), r.updater.state.value)
    }

    @Test fun `a call still starting from a wake phrase, the side key or the tile holds the install too`() = runTest {
        // The service accepted the start; the call isn't running yet (it is looking up its bot's voice).
        Calls.startAccepted()
        try {
            val r = rig(source = FakeSource(build(12), apkBytes), callActive = Calls.active)
            r.updater.check(manual = true)
            advanceUntilIdle()

            r.updater.install()
            advanceUntilIdle()

            assertEquals(UpdateState.WaitingForCall(build(12)), r.updater.state.value)
            assertTrue(r.installer.installed.isEmpty())

            Calls.startAbandoned()
            advanceUntilIdle()

            assertEquals(1, r.installer.installed.size)
        } finally {
            Calls.startAbandoned()
        }
    }

    @Test fun `a call that starts during the download holds the install too`() = runTest {
        val call = MutableStateFlow(false)
        lateinit var rigRef: Rig
        val source = object : UpdateSource {
            override suspend fun latestBuild() = build(12)
            override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) {
                call.value = true // Burooj picks up a call while the file arrives
                into.writeBytes(apkBytes)
            }
        }
        rigRef = rig(callActive = call)
        val updater = Updater(source, rigRef.installer, { 10 }, { "0.1.10+0000000" }, rigRef.cache, this, rigRef.pending, StandardTestDispatcher(testScheduler), call)
        updater.check(manual = true)
        advanceUntilIdle()
        updater.install()
        advanceUntilIdle()

        assertEquals(UpdateState.WaitingForCall(build(12)), updater.state.value)
        assertTrue(rigRef.installer.installed.isEmpty())
        call.value = false
        advanceUntilIdle()
        assertEquals(1, rigRef.installer.installed.size)
    }

    @Test fun `cancelling while it waits for a call drops the update and installs nothing later`() = runTest {
        val call = MutableStateFlow(true)
        val r = rig(source = FakeSource(build(12), apkBytes), callActive = call)
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.WaitingForCall)

        r.updater.cancel()
        advanceUntilIdle()
        call.value = false
        advanceUntilIdle()

        assertEquals(UpdateState.Idle, r.updater.state.value)
        assertTrue(r.installer.installed.isEmpty())
        assertTrue(r.leftovers().isEmpty())
    }

    // T-247 (Opus, PR #16): the hold on a running call was checked once, before the file was copied into
    // Android's install session. A call that started during the copy was not held, and the install ended it.
    @Test fun `a call that starts while the file is being copied holds the install, and nothing is committed`() = runTest {
        val call = MutableStateFlow(false)
        val r = rig(source = FakeSource(build(12), apkBytes), callActive = call)
        r.installer.whileCopying = { call.value = true }
        r.updater.check(manual = true)
        advanceUntilIdle()

        r.updater.install()
        advanceUntilIdle()

        assertTrue("nothing was committed while the call ran", r.installer.installed.isEmpty())
        assertEquals("the session was given up", 1, r.installer.abandoned)
        assertEquals(UpdateState.WaitingForCall(build(12)), r.updater.state.value)

        call.value = false
        advanceUntilIdle()

        assertEquals("installed once the call ended", 1, r.installer.installed.size)
        assertEquals(UpdateState.Updated("0.1.12+4ea73ca"), r.updater.state.value)
    }

    // T-247 item 4: a job that Cancel has replaced must not change the state afterwards.
    @Test fun `a refusal that arrives after Cancel does not bring a failure back onto the screen`() = runTest {
        val r = rig(source = FakeSource(build(12), apkBytes), installer = FakeInstaller(refusal = UpdateFailure.InstallRefused("no")))
        r.updater.check(manual = true)
        advanceUntilIdle()
        // Cancel lands while the install is being handed over.
        r.pending.onRemember = { r.updater.cancel() }

        r.updater.install()
        advanceUntilIdle()

        assertEquals("what Cancel said stands", UpdateState.Idle, r.updater.state.value)
    }

    // T-247 item 4, round 2 (Opus): the test above goes green without the generation check, because the job is
    // cancelled at the next suspension point before its refusal comes back. Here Cancel lands inside install()
    // and the refusal returns with no suspension after it, so only the generation check keeps it off the screen.
    @Test fun `a refusal that comes back after Cancel, with no suspension after it, stays off the screen`() = runTest {
        lateinit var updater: Updater
        val installer = object : ApkInstaller {
            override fun canInstall() = true
            override suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit, mayCommit: suspend () -> Boolean): UpdateFailure? {
                updater.cancel()
                return UpdateFailure.InstallRefused("no")
            }
            override fun abandonStaleSessions() {}
        }
        updater = Updater(
            FakeSource(build(12), apkBytes), installer, { 10L }, { "0.1.10+0000000" }, tmp.newFolder(),
            scope = this, pending = MemoryPending(), io = StandardTestDispatcher(testScheduler),
        )
        updater.check(manual = true)
        advanceUntilIdle()

        updater.install()
        advanceUntilIdle()

        assertEquals(UpdateState.Idle, updater.state.value)
    }

    // T-272: Play Protect's "App scan recommended" replaced Android's install prompt; "Don't install app" aborts the
    // session. The banner said Android hadn't answered, which was wrong: the install was declined, not unanswered.
    @Test fun `an install that was aborted says it was cancelled, not that Android didn't answer, and Try again is one tap`() = runTest {
        val aborted = installFailure(android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED, "INSTALL_FAILED_ABORTED: User rejected permissions")
        val r = rig(source = FakeSource(build(12), apkBytes), installer = FakeInstaller(refusal = aborted))
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()

        val failed = r.updater.state.value as UpdateState.Failed
        assertEquals("Install cancelled. Tap Try again to install it.", failed.failure.message)
        assertFalse("not a timeout", failed.failure is UpdateFailure.TimedOut)
        assertEquals("the build's details are kept (the download is deleted and redone), so Try again is one tap", build(12), failed.build)
    }

    // T-272: the Play Protect step is explained once, on the first install, not on every update.
    @Test fun `the first install says Android may ask to scan the app, and later installs don't`() = runTest {
        val installer = FakeInstaller().apply { waitsForConfirmation = true }
        val r = rig(source = FakeSource(build(12), apkBytes), installer = installer, hint = FirstTimeOnly())
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.Installing(build(12), needsConfirmation = true, playProtectHint = true), r.updater.state.value)

        r.updater.cancel()
        advanceUntilIdle()
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.Installing(build(12), needsConfirmation = true, playProtectHint = false), r.updater.state.value)
        r.updater.cancel() // the fake install waits for Android for ever; end it so the test can finish
        advanceUntilIdle()
    }

    @Test fun `a failed download and a bad checksum leave the hint for the first install`() = runTest {
        val r = rig(source = FakeSource(build(), apkBytes), hint = FirstTimeOnly())
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.source.failure = IOException("transfer interrupted")
        r.updater.install()
        advanceUntilIdle()
        assertTrue(r.updater.state.value is UpdateState.Failed)

        r.source.failure = null
        r.source.bytes = ByteArray(apkBytes.size)
        r.updater.install()
        advanceUntilIdle()
        assertTrue((r.updater.state.value as UpdateState.Failed).failure is UpdateFailure.Corrupt)
        assertTrue(r.installer.installed.isEmpty())

        r.source.bytes = apkBytes
        r.installer.waitsForConfirmation = true
        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.Installing(build(), needsConfirmation = true, playProtectHint = true), r.updater.state.value)
        r.updater.cancel()
        advanceUntilIdle()
    }

    @Test fun `two retries after declined installs reach Android without repeating the hint`() = runTest {
        val installer = FakeInstaller(refusal = UpdateFailure.Declined())
        val r = rig(source = FakeSource(build(), apkBytes), installer = installer, hint = FirstTimeOnly())
        r.updater.check(manual = true)
        advanceUntilIdle()
        repeat(2) { attempt ->
            installer.whileCopying = {
                assertEquals(UpdateState.Installing(build(), playProtectHint = attempt == 0), r.updater.state.value)
            }
            r.updater.install()
            advanceUntilIdle()
            assertTrue((r.updater.state.value as UpdateState.Failed).failure is UpdateFailure.Declined)
        }

        installer.refusal = null
        installer.whileCopying = { assertEquals(UpdateState.Installing(build()), r.updater.state.value) }
        r.updater.install()
        advanceUntilIdle()
        assertEquals(3, installer.installed.size)
        assertEquals(UpdateState.Updated(build().versionName), r.updater.state.value)
    }

    @Test fun aCancelledUpdateCannotDeleteTheNextAttemptsVerifiedDownload() = runTest {
        val releaseOld = CompletableDeferred<Unit>()
        val waiting = MutableStateFlow(false)
        val installer = FakeInstaller()
        val r = rig(installer = installer)
        var attempts = 0
        val source = object : UpdateSource {
            override suspend fun latestBuild() = build()
            override suspend fun downloadApk(build: AppBuild, into: File, onProgress: (Long) -> Unit) {
                into.writeBytes(apkBytes)
                // Model file I/O returning after Cancel. Its finally still has to clear the cache.
                if (++attempts == 1) withContext(NonCancellable) { releaseOld.await() }
            }
        }
        val updater = Updater(source, installer, { 10 }, { "0.1.10" }, r.cache, this, r.pending,
            StandardTestDispatcher(testScheduler), waiting, FirstTimeOnly())
        fun begin() {
            updater.check(manual = true)
            advanceUntilIdle()
            updater.install()
            advanceUntilIdle()
        }

        begin()
        updater.cancel()
        waiting.value = true // Keep the retry from opening its file until the older cleanup has run.
        begin()
        releaseOld.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertTrue(updater.state.value is UpdateState.WaitingForCall)
        assertTrue(installer.installed.isEmpty())
        waiting.value = false
        advanceUntilIdle()
        assertEquals(UpdateState.Updated(build().versionName), updater.state.value)
        assertTrue(installer.installed.single().contentEquals(apkBytes))
        assertTrue(r.leftovers().isEmpty())
    }

    @Test fun cancelDuringHintReadLeavesTheExplanationForTheNextInstall() = runTest {
        val hint = FirstTimeOnly()
        val r = rig(source = FakeSource(build(), apkBytes), hint = hint)
        r.updater.check(manual = true)
        advanceUntilIdle()
        hint.onRead = { r.updater.cancel() }
        var remembered = false
        r.pending.onRemember = { remembered = true }
        r.updater.install()
        advanceUntilIdle()
        assertEquals(UpdateState.Idle, r.updater.state.value)
        val copies = r.installer.installed.size

        hint.onRead = null
        r.pending.onRemember = null
        r.installer.waitsForConfirmation = true
        r.updater.check(manual = true)
        advanceUntilIdle()
        r.updater.install()
        advanceUntilIdle()
        val confirmation = r.updater.state.value
        r.updater.cancel()
        advanceUntilIdle()
        assertEquals(UpdateState.Installing(build(), needsConfirmation = true, playProtectHint = true), confirmation)
        assertFalse("cancelled install was remembered", remembered)
        assertEquals("cancelled install reached Android", 0, copies)
    }

    private class FirstTimeOnly : OneTimeHint {
        var onRead: (() -> Unit)? = null
        private var shown = false
        override fun available(): Boolean {
            onRead?.invoke()
            return !shown
        }
        override fun take() = available().also { shown = true }
    }
}
