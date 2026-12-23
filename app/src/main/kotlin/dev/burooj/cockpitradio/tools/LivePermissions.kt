package dev.burooj.cockpitradio.tools

import android.app.Activity
import android.app.Application
import android.content.Context
import android.database.ContentObserver
import android.os.Bundle
import android.provider.Settings
import com.danielealbano.androidremotecontrolmcp.data.model.OptionalToolPermissions
import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.services.notifications.McpNotificationListenerService
import com.danielealbano.androidremotecontrolmcp.utils.AppListPermissions
import com.danielealbano.androidremotecontrolmcp.utils.CalendarPermissions
import com.danielealbano.androidremotecontrolmcp.utils.CallsPermissions
import com.danielealbano.androidremotecontrolmcp.utils.PermissionUtils
import com.danielealbano.androidremotecontrolmcp.utils.SmsPermissions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** [stored] minus what a missing permission or missing hardware rules out. The same sum as when the MCP server starts. */
internal fun allowedTools(
    context: Context,
    stored: ToolPermissionsConfig,
): ToolPermissionsConfig =
    OptionalToolPermissions.effectivePermissions(
        stored,
        OptionalToolPermissions.grantedPermissions(
            camera = PermissionUtils.isCameraPermissionGranted(context),
            microphone = PermissionUtils.isMicrophonePermissionGranted(context),
            location = PermissionUtils.isLocationPermissionGranted(context),
            notificationListener =
                PermissionUtils.isNotificationListenerEnabled(context, McpNotificationListenerService::class.java),
            contacts = PermissionUtils.isContactsPermissionGranted(context),
            calls = CallsPermissions.isCallsPermissionGranted(context),
            sms = SmsPermissions.isGranted(context),
            calendar = CalendarPermissions.isCalendarPermissionGranted(context),
            appList = AppListPermissions.status(context).allowsListing,
        ),
        callingSupported = CallsPermissions.isCallingSupported(context),
        messagingSupported = SmsPermissions.isMessagingSupported(context),
    )

/**
 * Emits when a permission may have changed: now, when notification access is switched, and when he comes back to
 * Radio, as he does after granting one. Taking a runtime permission away restarts the app.
 */
internal fun permissionChanges(context: Context): Flow<Unit> =
    callbackFlow {
        val access =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    trySend(Unit)
                }
            }
        val screens =
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    trySend(Unit)
                }

                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) = Unit

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        val app = context.applicationContext as Application
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor("enabled_notification_listeners"), false, access)
        app.registerActivityLifecycleCallbacks(screens)
        trySend(Unit)
        awaitClose {
            app.contentResolver.unregisterContentObserver(access)
            app.unregisterActivityLifecycleCallbacks(screens)
        }
    }
