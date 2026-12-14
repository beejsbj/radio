package dev.burooj.cockpitradio.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Installs an APK over the running Radio through a [PackageInstaller] session.
 *
 * Radio asks for `REQUEST_INSTALL_PACKAGES` ("Install unknown apps", which Burooj grants once in
 * Settings) and `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, and sets `USER_ACTION_NOT_REQUIRED`. On
 * Android 12 and later, when Radio is the installer of record or is updating itself, and the
 * build targets a recent enough SDK, Android then installs with no confirmation screen. When it
 * doesn't, it reports `STATUS_PENDING_USER_ACTION`; [InstallResultReceiver] keeps Android's
 * confirmation screen for [InstallConfirmations], and the activity opens it while Radio is on screen.
 *
 * Whatever goes wrong after the session exists, the session is abandoned: a leaked one counts against
 * the limit Android puts on Radio's sessions, and the next update could not start.
 */
class SessionApkInstaller(
    private val context: Context,
    private val timeouts: InstallTimeouts = InstallTimeouts(),
) : ApkInstaller {
    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun abandonStaleSessions() {
        val installer = context.packageManager.packageInstaller
        runCatching {
            for (session in installer.mySessions) runCatching { installer.abandonSession(session.sessionId) }
        }.onFailure { Log.w(TAG, "couldn't list install sessions", it) }
    }

    override suspend fun install(apk: File, sha256: String, onNeedsConfirmation: () -> Unit, mayCommit: suspend () -> Boolean): UpdateFailure? = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        abandonStaleSessions()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = try {
            installer.createSession(params)
        } catch (e: Exception) {
            return@withContext installStartFailure(e)
        }
        val events = InstallEvents.open(sessionId)
        try {
            var copied: String? = null
            var held = false
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("radio.apk", 0, apk.length()).use { out ->
                        // Hashed as it is written: what Android receives is exactly what the backend published.
                        copied = copyWithSha256(input, out)
                        session.fsync(out)
                    }
                }
                if (checksumFailure(sha256, copied) != null) return@use
                // The call may have started while the file was being copied: the last look, right before the
                // install that would end it (T-247). The session is given up below and the update waits again.
                if (!mayCommit()) {
                    held = true
                    return@use
                }
                // Mutable, because Android fills in the status extras; explicit, because a mutable
                // PendingIntent for an implicit Intent is refused on current Android.
                val result = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, result,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
            if (held) {
                runCatching { installer.abandonSession(sessionId) }
                return@withContext UpdateFailure.CallStarted()
            }
            checksumFailure(sha256, copied)?.let { wrong ->
                runCatching { installer.abandonSession(sessionId) }
                return@withContext wrong
            }
            val failure = awaitInstall(events, timeouts, onNeedsConfirmation)
            if (failure is UpdateFailure.TimedOut) runCatching { installer.abandonSession(sessionId) }
            failure
        } catch (e: CancellationException) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            installStartFailure(e)
        } finally {
            InstallEvents.close(sessionId)
            InstallConfirmations.clear(sessionId)
        }
    }

    private companion object {
        const val TAG = "CockpitRadioUpdate"
    }
}

/** Null when [actual], the checksum of what was copied into the install session, is the published one. */
fun checksumFailure(expected: String, actual: String?): UpdateFailure? =
    if (!actual.isNullOrEmpty() && actual.equals(expected, ignoreCase = true)) null else UpdateFailure.Corrupt(expected, actual ?: "")

/** How long to wait on Android: for any answer to a commit, and for Burooj to answer a confirmation. */
class InstallTimeouts(
    val status: Duration = 3.minutes,
    val confirmation: Duration = 10.minutes,
)

/**
 * Waits for Android to say how an install went; null when it installed. Always ends: an answer that
 * never comes (or a confirmation Burooj walks away from) is [UpdateFailure.TimedOut], not a wait forever.
 */
suspend fun awaitInstall(
    events: ReceiveChannel<InstallEvent>,
    timeouts: InstallTimeouts,
    onNeedsConfirmation: () -> Unit,
): UpdateFailure? {
    var confirming = false
    while (true) {
        val limit = if (confirming) timeouts.confirmation else timeouts.status
        val received = withTimeoutOrNull(limit) { events.receiveCatching() } ?: return UpdateFailure.TimedOut(confirming)
        val event = received.getOrNull()
            ?: return UpdateFailure.InstallRefused("Radio stopped waiting for Android's answer to the update, and installed nothing. Try again.")
        when (event) {
            InstallEvent.NeedsConfirmation -> {
                confirming = true
                onNeedsConfirmation()
            }
            is InstallEvent.Finished -> return installFailure(event.status, event.message)
        }
    }
}

/**
 * Why a session couldn't be created, written or committed, in words. These are Android's or the phone's
 * failures, never the update server's: a refusal of the permission, a limit on sessions, a full disk.
 */
fun installStartFailure(e: Exception): UpdateFailure = when (e) {
    is SecurityException ->
        UpdateFailure.InstallRefused("Android didn't let Radio install the update (${e.message}). Check that \"Install unknown apps\" is allowed for Radio in Settings.")
    is IOException -> UpdateFailure.Storage(e.message)
    else -> UpdateFailure.InstallRefused("Android couldn't start the install (${e.message ?: e::class.java.simpleName}). Try again; if it keeps happening, restart the phone.")
}

/** What Android said about a session. */
sealed interface InstallEvent {
    /** Android is showing its own confirmation, because it needs Burooj's tap. */
    data object NeedsConfirmation : InstallEvent
    data class Finished(val status: Int, val message: String?) : InstallEvent
}

/** Install results, routed from [InstallResultReceiver] to the session that is waiting on them. */
object InstallEvents {
    private val waiting = ConcurrentHashMap<Int, Channel<InstallEvent>>()

    fun open(sessionId: Int): Channel<InstallEvent> = Channel<InstallEvent>(Channel.UNLIMITED).also { waiting[sessionId] = it }

    fun close(sessionId: Int) {
        waiting.remove(sessionId)?.close()
    }

    /** False when nothing is waiting: the process was restarted since the install began. */
    fun post(sessionId: Int, event: InstallEvent): Boolean = waiting[sessionId]?.trySend(event)?.isSuccess == true
}

/**
 * Android's own confirmation screen for the install in progress, kept until the activity opens it.
 * A broadcast receiver is not on screen, and Android 14+ blocks it from starting activities from the
 * background, so the receiver only keeps the intent and the activity, which is, launches it.
 */
object InstallConfirmations {
    private var held: Pair<Int, Intent>? = null

    @Synchronized fun hold(sessionId: Int, confirmation: Intent) {
        held = sessionId to confirmation
    }

    @Synchronized fun clear(sessionId: Int) {
        if (held?.first == sessionId) held = null
    }

    /** Opens the confirmation from [activity]. False when there is none, or Android refused to open it. */
    @Synchronized fun show(activity: Context): Boolean {
        val confirmation = held?.second ?: return false
        return runCatching { activity.startActivity(Intent(confirmation)) }
            .onFailure { Log.w(TAG, "couldn't open Android's install confirmation", it) }
            .isSuccess
    }

    private const val TAG = "CockpitRadioUpdate"
}

/** Receives the status of an install session (the `commit` callback). Not exported. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "install session $sessionId: status $status ${message ?: ""}")
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirm == null) {
                InstallEvents.post(sessionId, InstallEvent.Finished(PackageInstaller.STATUS_FAILURE, "Android asked for a confirmation but didn't say where to show it"))
            } else {
                InstallConfirmations.hold(sessionId, confirm)
                InstallEvents.post(sessionId, InstallEvent.NeedsConfirmation)
            }
        } else {
            InstallEvents.post(sessionId, InstallEvent.Finished(status, message))
        }
    }

    private companion object {
        const val TAG = "CockpitRadioUpdate"
    }
}

/**
 * What a finished install session means, in plain words; null for success. The statuses are
 * `PackageInstaller.STATUS_*`; Android's own [message] is kept as the detail when it has one.
 */
fun installFailure(status: Int, message: String?): UpdateFailure? {
    val detail = message?.takeIf { it.isNotBlank() }?.let { " Android says: $it" } ?: ""
    return when (status) {
        PackageInstaller.STATUS_SUCCESS -> null
        // Declined at Android's prompt, or at Play Protect's scan screen ("Don't install app"): not a timeout, not a fault.
        PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateFailure.Declined()
        PackageInstaller.STATUS_FAILURE_BLOCKED ->
            UpdateFailure.InstallRefused("Android blocked the update. Check that \"Install unknown apps\" is allowed for Radio in Settings.$detail")
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            UpdateFailure.InstallRefused("Android won't install this build over the Radio on the phone: it was signed with a different key. Debug builds must all be signed with the shared debug key.$detail")
        PackageInstaller.STATUS_FAILURE_INVALID ->
            UpdateFailure.InstallRefused("Android says the downloaded file isn't a valid app.$detail")
        PackageInstaller.STATUS_FAILURE_CONFLICT ->
            UpdateFailure.InstallRefused("Android found a conflict between this build and the installed Radio.$detail")
        PackageInstaller.STATUS_FAILURE_STORAGE ->
            UpdateFailure.Storage(message)
        PackageInstaller.STATUS_FAILURE_TIMEOUT ->
            UpdateFailure.InstallRefused("The install timed out.$detail")
        else -> UpdateFailure.InstallRefused("Android couldn't install the update.$detail")
    }
}
