package dev.burooj.cockpitradio.update

import dev.burooj.cockpitradio.backend.BackendException
import dev.burooj.cockpitradio.calling.Calls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What the update screen shows, one state at a time. */
sealed interface UpdateState {
    /** Nothing to say: no check yet, or an automatic check that found nothing worth a banner. */
    data object Idle : UpdateState
    data object Checking : UpdateState

    /** Asked, and this build is the newest published (or none is published). */
    data class UpToDate(val versionName: String, val nothingPublished: Boolean = false) : UpdateState

    /** A newer build exists. */
    data class Available(val build: AppBuild) : UpdateState

    /** Android won't let Radio install apps until Burooj allows it; [build] is what's waiting. */
    data class NeedsPermission(val build: AppBuild) : UpdateState

    data class Downloading(val build: AppBuild, val bytes: Long) : UpdateState

    /** The update is downloaded and checked, and waits for a running call to end before it is installed. */
    data class WaitingForCall(val build: AppBuild) : UpdateState

    /**
     * Handed to Android. [needsConfirmation] when Android is asking Burooj to tap Update. [playProtectHint] on the first
     * install ever: Google Play Protect may put its scan screen in place of Android's prompt, and what to choose there.
     */
    data class Installing(val build: AppBuild, val needsConfirmation: Boolean = false, val playProtectHint: Boolean = false) : UpdateState

    /** Nothing was installed. [failure] says why in plain words; [build] is kept so Try again is one tap. */
    data class Failed(val failure: UpdateFailure, val build: AppBuild? = null) : UpdateState

    /** Radio restarted into the build it was updating to. */
    data class Updated(val versionName: String) : UpdateState
}

/** Hands an APK to Android's PackageInstaller. */
interface ApkInstaller {
    /** Whether Android lets Radio install apps ("Install unknown apps"). */
    fun canInstall(): Boolean

    /**
     * Installs [apk] over the running Radio. Returns null when Android installed it, else why not.
     * [onNeedsConfirmation] is called when Android asks Burooj to confirm. When it installs
     * successfully Android usually kills this process first, so callers must not rely on a return.
     */
    suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit, mayCommit: suspend () -> Boolean = { true }): UpdateFailure?

    fun abandonStaleSessions() {}
}

/**
 * Something said once, ever: [take] is true the first time it is asked and false afterwards. Used for the Play Protect
 * line on the first install, which would be noise on every update after that.
 */
interface OneTimeHint {
    /** Reading alone never spends the hint. */
    fun available(): Boolean
    fun take(): Boolean

    object Never : OneTimeHint {
        override fun available() = false
        override fun take() = false
    }
}

/** What survives the process dying mid-update: the build we were installing. */
interface PendingInstallStore {
    fun remember(versionCode: Long, versionName: String)
    fun recall(): Pair<Long, String>?
    fun forget()
}

/**
 * Radio's own updater (T-235): asks the backend for the newest build, offers it when its version
 * code is greater than the installed one, downloads it, checks it is exactly what the backend
 * published (size and SHA-256), and only then hands it to Android's installer.
 *
 * Plain Kotlin on purpose: the Android parts are [ApkInstaller] and [PendingInstallStore], so the
 * rules (when to offer, when to refuse) run on a JVM in the unit tests.
 */
class Updater(
    private val source: UpdateSource,
    private val installer: ApkInstaller,
    private val installedVersionCode: () -> Long,
    private val installedVersionName: () -> String,
    private val cacheDir: File,
    private val scope: CoroutineScope,
    private val pending: PendingInstallStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Whether a call is running or starting. */
    private val callActive: Flow<Boolean> = flowOf(false),
    private val playProtectHint: OneTimeHint = OneTimeHint.Never,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var job: Job? = null

    /**
     * Which job the screen belongs to: every start and every Cancel moves it on, and a job that
     * isn't the current one changes nothing (T-247). Without it, a job that had passed its last
     * check when Cancel was tapped could still write Failed or Updated over the cleared banner.
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    /** Held by Cancel's move-and-clear and by a job's check-and-write, so a write can't land between Cancel's two steps. */
    private val stateLock = Any()

    /** Called once when the process starts: says so when the last update took, and forgets it when it didn't. */
    fun noteEarlierInstall() {
        // A session an earlier run left open counts against Android's limit on Radio's sessions.
        installer.abandonStaleSessions()
        // Whatever a killed Radio left in the cache (a partial download, a verified APK) is no use to anyone:
        // nothing is downloading yet, so it is all stale. It can be big, and nothing else would ever remove it.
        File(cacheDir, DIR).deleteRecursively()
        val (code, name) = pending.recall() ?: return
        pending.forget()
        if (installedVersionCode() >= code) _state.value = UpdateState.Updated(name)
    }

    /**
     * Asks the backend whether a newer build exists. [manual] is a tap on "Check for updates": it
     * reports every outcome. The automatic check on open says nothing when it can't reach the
     * backend, because that is the ordinary state of a phone away from the tailnet.
     */
    fun check(manual: Boolean) {
        if (busy()) return
        // "Radio updated" is what the automatic check at open would otherwise wipe: it runs just after the
        // restart that the banner is about. Burooj dismisses it, or taps Check for updates.
        if (!manual && _state.value is UpdateState.Updated) return
        _state.value = UpdateState.Checking
        job = scope.launch {
            try {
                val latest = source.latestBuild()
                val offered = offeredUpdate(latest, installedVersionCode())
                _state.value = when {
                    offered != null -> UpdateState.Available(offered)
                    manual -> UpdateState.UpToDate(installedVersionName(), nothingPublished = latest == null)
                    else -> UpdateState.Idle
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = if (manual) UpdateState.Failed(failureOf(e)) else UpdateState.Idle
            }
        }
    }

    /** Downloads, verifies and installs the build the screen is offering. */
    fun install() {
        val build = when (val s = _state.value) {
            is UpdateState.Available -> s.build
            is UpdateState.NeedsPermission -> s.build
            is UpdateState.Failed -> s.build ?: return
            else -> return
        }
        if (busy()) return
        if (!installer.canInstall()) {
            _state.value = UpdateState.NeedsPermission(build)
            return
        }
        if (_state.value is UpdateState.Failed) {
            // Try again: the build that failed may no longer be the newest, and its metadata may be stale.
            retry(build)
            return
        }
        _state.value = UpdateState.Downloading(build, 0)
        val mine = generation.incrementAndGet()
        job = scope.launch { run(build, mine) }
    }

    private fun retry(failed: AppBuild) {
        _state.value = UpdateState.Checking
        val mine = generation.incrementAndGet()
        job = scope.launch {
            val build = try {
                val latest = source.latestBuild()
                offeredUpdate(latest, installedVersionCode()) ?: run {
                    _state.value = UpdateState.UpToDate(installedVersionName(), nothingPublished = latest == null)
                    return@launch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(failureOf(e), failed)
                return@launch
            }
            _state.value = UpdateState.Downloading(build, 0)
            run(build, mine)
        }
    }

    /** Burooj may have just allowed installs in Settings: carry on with the waiting update if so. */
    fun permissionMayHaveChanged() {
        if (_state.value is UpdateState.NeedsPermission && installer.canInstall()) install()
    }

    /**
     * Gives up on the update in progress (Burooj tapped Cancel while it downloads, waits for a call to end, or
     * waits on Android's confirmation): the download or install is stopped, its session abandoned, and the screen
     * says nothing. The cached files are deleted by [run]'s `finally`, on the io dispatcher, not on the caller's thread.
     */
    fun cancel() {
        val s = _state.value
        if (s !is UpdateState.Installing && s !is UpdateState.Downloading && s !is UpdateState.WaitingForCall) return
        synchronized(stateLock) {
            generation.incrementAndGet()
            _state.value = UpdateState.Idle
        }
        job?.cancel()
        pending.forget()
    }

    /** Back to saying nothing, for a banner Burooj dismissed. */
    fun dismiss() {
        if (!busy()) _state.value = UpdateState.Idle
    }

    private fun busy(): Boolean = when (_state.value) {
        UpdateState.Checking, is UpdateState.Downloading, is UpdateState.WaitingForCall, is UpdateState.Installing -> true
        else -> false
    }

    // A cancelled attempt can still be leaving the installer or deleting its files. The next
    // attempt waits for that cleanup without blocking Cancel or the screen.
    private val installLock = Mutex()

    private suspend fun run(build: AppBuild, mine: Int) = installLock.withLock {
        currentCoroutineContext().ensureActive()
        if (generation.get() == mine) installUpdate(build, mine)
    }

    private suspend fun installUpdate(build: AppBuild, mine: Int) {
        // Only the job the screen belongs to may change it.
        fun show(s: UpdateState): Boolean = synchronized(stateLock) {
            if (generation.get() != mine) return@synchronized false
            _state.value = s
            true
        }
        val dir = File(cacheDir, DIR)
        val apk = File(dir, "radio-${build.versionCode}.apk")
        // Keep the first banner through confirmation and a session restarted after a call.
        var installing: UpdateState.Installing? = null
        try {
            val failure = withContext(io) {
                dir.deleteRecursively()
                dir.mkdirs()
                val part = File(dir, apk.name + ".part")
                source.downloadApk(build, part) { bytes -> show(UpdateState.Downloading(build, bytes)) }
                val wrong = verify(build, part)
                if (wrong != null) {
                    part.delete()
                } else if (!part.renameTo(apk)) {
                    throw IOException("couldn't move the download into place")
                }
                wrong
            }
            if (failure != null) {
                show(UpdateState.Failed(failure, build))
                return
            }
            // Installing replaces this process, and a running call lives in it: hold the install until the call ends.
            // The download and the check are already done, so the install is quick when the call is over.
            // A call can also start while the file is copied into Android's session, so the installer asks again
            // just before it commits (T-247); if one has started it gives the session up and the wait begins again.
            while (true) {
                if (callActive.first()) {
                    show(UpdateState.WaitingForCall(build))
                    callActive.first { running -> !running }
                }
                // Cancel may have come in as the call ended: then nothing more is done.
                currentCoroutineContext().ensureActive()
                // Cancel can still win during the read. Never hold the screen lock across preference I/O.
                val banner = withContext(io) {
                    val next = installing ?: UpdateState.Installing(build, playProtectHint = playProtectHint.available())
                    if (!show(next)) return@withContext null
                    if (installing == null && next.playProtectHint) playProtectHint.take()
                    installing = next
                    next
                } ?: return
                // Cancel can also arrive while the preference is being saved.
                currentCoroutineContext().ensureActive()
                if (generation.get() != mine) return
                pending.remember(build.versionCode, build.versionName)
                var reserved = false
                val refused = try {
                    installer.install(
                        apk, build.sha256,
                        onNeedsConfirmation = { show(banner.copy(needsConfirmation = true)) },
                        mayCommit = {
                            // A call can still start while we copy. At commit, either it has already
                            // won or new starts must wait until Android finishes with this session.
                            if (!reserved && !callActive.first()) reserved = Calls.reserveInstall()
                            reserved
                        },
                    )
                } finally {
                    if (reserved) Calls.releaseInstall()
                }
                if (refused is UpdateFailure.CallStarted) {
                    pending.forget()
                    continue
                }
                pending.forget()
                if (refused != null) show(UpdateState.Failed(refused, build))
                // Still running after a successful install: Android didn't need to replace this process yet.
                else show(UpdateState.Updated(build.versionName))
                return
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            pending.forget()
            show(UpdateState.Failed(failureOf(e), build))
        } finally {
            withContext(NonCancellable) { withContext(io) { File(cacheDir, DIR).deleteRecursively() } }
        }
    }

    private fun verify(build: AppBuild, file: File): UpdateFailure? {
        if (file.length() != build.size) return UpdateFailure.WrongSize(build.size, file.length())
        val actual = sha256Of(file)
        if (!actual.equals(build.sha256, ignoreCase = true)) return UpdateFailure.Corrupt(build.sha256, actual)
        return null
    }

    private fun failureOf(e: Exception): UpdateFailure = when (e) {
        is BackendException.Unreachable -> UpdateFailure.Unreachable()
        is BackendException.Unauthorized, is BackendException.NoKey -> UpdateFailure.KeyRefused()
        is BackendException -> UpdateFailure.Backend(e.message ?: "unknown")
        is IOException -> UpdateFailure.Storage(e.message)
        else -> UpdateFailure.Backend(e.message ?: e::class.java.simpleName)
    }

    private companion object {
        /** Under the app's cache directory, which Android may empty when it needs space. */
        const val DIR = "updates"
    }
}

/**
 * The build to offer, or null. Only a version code greater than the installed one is an update:
 * the same build, an older one, or none published all offer nothing.
 */
fun offeredUpdate(latest: AppBuild?, installedVersionCode: Long): AppBuild? =
    latest?.takeIf { it.versionCode > installedVersionCode }
