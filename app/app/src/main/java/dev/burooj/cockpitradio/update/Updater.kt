package dev.burooj.cockpitradio.update

import dev.burooj.cockpitradio.backend.BackendException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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

    /** Handed to Android. [needsConfirmation] when Android is asking Burooj to tap Update. */
    data class Installing(val build: AppBuild, val needsConfirmation: Boolean = false) : UpdateState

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
    suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit): UpdateFailure?

    fun abandonStaleSessions() {}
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
    /** Whether a call is running. */
    private val callActive: Flow<Boolean> = flowOf(false),
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var job: Job? = null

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
        job = scope.launch { run(build) }
    }

    private fun retry(failed: AppBuild) {
        _state.value = UpdateState.Checking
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
            run(build)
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
        job?.cancel()
        pending.forget()
        _state.value = UpdateState.Idle
    }

    /** Back to saying nothing, for a banner Burooj dismissed. */
    fun dismiss() {
        if (!busy()) _state.value = UpdateState.Idle
    }

    private fun busy(): Boolean = when (_state.value) {
        UpdateState.Checking, is UpdateState.Downloading, is UpdateState.WaitingForCall, is UpdateState.Installing -> true
        else -> false
    }

    private suspend fun run(build: AppBuild) {
        val dir = File(cacheDir, DIR)
        val apk = File(dir, "radio-${build.versionCode}.apk")
        try {
            val failure = withContext(io) {
                dir.deleteRecursively()
                dir.mkdirs()
                val part = File(dir, apk.name + ".part")
                source.downloadApk(build, part) { bytes -> _state.value = UpdateState.Downloading(build, bytes) }
                val wrong = verify(build, part)
                if (wrong != null) {
                    part.delete()
                } else if (!part.renameTo(apk)) {
                    throw IOException("couldn't move the download into place")
                }
                wrong
            }
            if (failure != null) {
                _state.value = UpdateState.Failed(failure, build)
                return
            }
            // Installing replaces this process, and a running call lives in it: hold the install until the call ends.
            // The download and the check are already done, so the install is quick when the call is over.
            if (callActive.first()) {
                _state.value = UpdateState.WaitingForCall(build)
                callActive.first { running -> !running }
            }
            _state.value = UpdateState.Installing(build)
            pending.remember(build.versionCode, build.versionName)
            val refused = installer.install(apk, build.sha256) { _state.value = UpdateState.Installing(build, needsConfirmation = true) }
            if (refused != null) {
                pending.forget()
                _state.value = UpdateState.Failed(refused, build)
            } else {
                // Still running after a successful install: Android didn't need to replace this process yet.
                pending.forget()
                _state.value = UpdateState.Updated(build.versionName)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            pending.forget()
            _state.value = UpdateState.Failed(failureOf(e), build)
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
