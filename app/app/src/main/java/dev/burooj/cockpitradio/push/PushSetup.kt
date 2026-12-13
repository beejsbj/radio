package dev.burooj.cockpitradio.push

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.burooj.cockpitradio.backend.Bot
import org.unifiedpush.android.connector.UnifiedPush

/** The ntfy app's package: the push service (UnifiedPush distributor) Radio is set up for. */
const val NTFY_PACKAGE = "io.heckel.ntfy"

/** The address of Burooj's own ntfy server, which the ntfy app must use for Radio's address to be accepted. */
const val NTFY_SERVER = "https://ntfy.burooj.dev"

/** What the setup screen shows. A plain value so the screen can be tested without a phone. */
data class SetupState(
    val notificationsAllowed: Boolean,
    val ntfyInstalled: Boolean,
    /** The push service Radio is registered with, if any. */
    val distributor: String?,
    /** The ntfy app has made Radio an address. */
    val hasEndpoint: Boolean,
    /** The backend has the address (so replies will be published to it). */
    val registered: Boolean,
    val problem: String?,
    val quiet: Boolean,
)

/** What the buttons on the setup screen do. */
interface SetupActions {
    fun allowNotifications()
    fun useNtfy()
    fun openRadioBattery()
    fun openRadioApp()
    fun openNtfyApp()
    fun openNeverSleeping()
    fun setQuiet(quiet: Boolean)
    fun sendTest()
    fun done()
}

/** Reads the setup state from the phone and Radio's own preferences. */
object PushSetup {
    fun state(context: Context): SetupState {
        val settings = PushSettings(context)
        val allowed = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return SetupState(
            notificationsAllowed = allowed,
            ntfyInstalled = installed(context, NTFY_PACKAGE),
            distributor = UnifiedPush.getAckDistributor(context),
            hasEndpoint = settings.endpoint != null,
            registered = settings.endpoint != null && settings.registered,
            problem = settings.registrationProblem,
            quiet = settings.quiet,
        )
    }

    fun installed(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** Chooses the ntfy app as the push service and asks it for an address; the address arrives in [RadioPushService]. */
    fun useNtfy(context: Context) {
        UnifiedPush.saveDistributor(context, NTFY_PACKAGE)
        UnifiedPush.register(context)
    }

    /**
     * What Radio does each time it starts: asks the push service for its address again (a no-op when
     * unchanged, and the way a changed one reaches Radio) and owes the backend the address afresh,
     * so a backend that lost it (or never got it, offline at the time) hears it now. [ask] is the
     * UnifiedPush call, replaceable so this can be tested without a distributor.
     */
    fun onAppStart(
        context: Context,
        distributorChosen: Boolean = UnifiedPush.getAckDistributor(context) != null,
        ask: () -> Unit = { UnifiedPush.register(context) },
    ) {
        val settings = PushSettings(context)
        if (distributorChosen) runCatching { ask() }
        if (settings.endpoint != null && settings.p256dh != null && settings.auth != null) {
            settings.owe()
            PushRegistrationWork.schedule(context)
        }
    }

    /** A made-up reply, to see how a notification looks and sounds on this phone. */
    fun testPayload(bot: Bot?) = PushPayload(
        botId = bot?.id ?: "radio-test",
        messageId = "m_test_${System.currentTimeMillis()}",
        text = "This is a test from Radio's setup screen. Nothing was sent to a bot.",
        at = null,
    )
}
