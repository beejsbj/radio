package dev.burooj.cockpitradio.compat

import android.app.KeyguardManager
import android.content.Context
import android.view.accessibility.AccessibilityWindowInfo
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityServiceProvider
import com.danielealbano.androidremotecontrolmcp.services.apps.AppManager
import com.danielealbano.androidremotecontrolmcp.services.apps.AppManagerImpl
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

private const val FRONT_WITHIN_MS = 5_000L
private const val LOOK_AGAIN_MS = 100L

internal const val PHONE_LOCKED = "The phone is locked, so no app can be opened. Unlock it and ask again."
internal const val CANNOT_SEE =
    "Android was asked to open it, but Radio's accessibility service is off, so I can't check that it came to the front."
internal const val NOT_IN_FRONT =
    "Android was asked to open it, but it did not come to the front. Look at the screen before saying it is open."

/** What opening an app needs to know about the phone. */
interface LaunchPhone {
    fun isLocked(): Boolean

    /** Whether the screen can be read. */
    fun canSee(): Boolean

    /** The package of the window in front, or null while that can't be told. */
    fun frontPackage(): String?
}

/**
 * Upstream's app manager, except that opening an app succeeds only once the app is in front. Android drops a launch it
 * does not allow without any error, and starts an app behind the lock screen where nobody sees it.
 */
class CheckedAppManager internal constructor(
    private val apps: AppManager,
    private val phone: LaunchPhone,
) : AppManager by apps {
    @Inject
    constructor(apps: AppManagerImpl, phone: AndroidLaunchPhone) : this(apps as AppManager, phone as LaunchPhone)

    override suspend fun openApp(packageId: String): Result<Unit> {
        if (phone.isLocked()) return refused(PHONE_LOCKED)
        val sent = apps.openApp(packageId)
        return when {
            sent.isFailure -> sent
            !phone.canSee() -> refused(CANNOT_SEE)
            cameToFront(packageId) -> sent
            else -> refused(if (phone.isLocked()) PHONE_LOCKED else NOT_IN_FRONT)
        }
    }

    private suspend fun cameToFront(packageId: String): Boolean =
        withTimeoutOrNull(FRONT_WITHIN_MS) {
            while (phone.frontPackage() != packageId) delay(LOOK_AGAIN_MS)
            true
        } == true

    private fun refused(why: String): Result<Unit> = Result.failure(IllegalStateException(why))
}

/** One window on the screen. The package is read only for the window that turns out to be in front. */
internal class SeenWindow(
    val type: Int,
    val focused: Boolean,
    val layer: Int,
    val packageName: () -> String?,
)

/**
 * The window with focus, whatever it belongs to, so that the notification shade or a system dialog over an app counts.
 * Without one, the topmost app window. Keyboards and accessibility overlays, Radio's own banner among them, don't count.
 */
internal fun frontPackageOf(windows: List<SeenWindow>): String? {
    val real =
        windows.filterNot {
            it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        }
    val front =
        real.firstOrNull { it.focused }
            ?: real.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer }
    return front?.packageName?.invoke()
}

class AndroidLaunchPhone
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val screen: AccessibilityServiceProvider,
    ) : LaunchPhone {
        override fun isLocked(): Boolean = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

        override fun canSee(): Boolean = screen.isReady()

        override fun frontPackage(): String? =
            frontPackageOf(
                screen.getAccessibilityWindows().map { window ->
                    SeenWindow(window.type, window.isFocused, window.layer) { window.root?.packageName?.toString() }
                },
            )
    }
