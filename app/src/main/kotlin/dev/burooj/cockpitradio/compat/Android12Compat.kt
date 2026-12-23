package dev.burooj.cockpitradio.compat

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.os.Handler
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

private const val TAG = "Radio:Android12Compat"

/**
 * True when running on Android 12 / 12L (API 31–32).
 *
 * JVM unit tests run with `SDK_INT == 0`, so checking a range instead of `< 33` keeps upstream's
 * API 33+ path active under unit tests without modifying upstream tests.
 */
fun isAndroid12(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2

/**
 * True when running on Android 12–13 (API 31–33), excluding JVM unit tests (`SDK_INT == 0`).
 */
fun isBelowApi34(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt in 1 until Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/**
 * Checks whether the app may post notifications.
 * Android 12 has no `POST_NOTIFICATIONS` runtime permission; check notification enablement instead.
 */
fun isNotificationPermissionGrantedCompat(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    if (isAndroid12(sdkInt)) {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

/**
 * Posts [notification] when allowed to do so. Satisfies lint's `MissingPermission` check by keeping
 * the `POST_NOTIFICATIONS` check right next to `notify()` on API 33+, while checking notification
 * enablement on Android 12.
 */
fun notifyIfPermittedCompat(
    context: Context,
    notificationId: Int,
    notification: Notification,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    val manager = NotificationManagerCompat.from(context)
    if (isAndroid12(sdkInt)) {
        if (!manager.areNotificationsEnabled()) return
        postNotificationOnAndroid12(manager, notificationId, notification)
    } else {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        manager.notify(notificationId, notification)
    }
}

/** Called only when [isAndroid12] is true, where `POST_NOTIFICATIONS` does not exist. */
@SuppressLint("MissingPermission")
private fun postNotificationOnAndroid12(
    manager: NotificationManagerCompat,
    notificationId: Int,
    notification: Notification,
) {
    manager.notify(notificationId, notification)
}

/**
 * Returns `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34+, or `0` (`FOREGROUND_SERVICE_TYPE_NONE`)
 * on API 31–33 where the `specialUse` type does not exist.
 */
fun foregroundServiceTypeSpecialUseCompat(sdkInt: Int = Build.VERSION.SDK_INT): Int =
    if (isBelowApi34(sdkInt)) {
        0
    } else {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    }

/**
 * Strips `FLAG_INPUT_METHOD_EDITOR` on Android 12 where accessibility input methods do not exist.
 */
fun accessibilityServiceFlagsCompat(
    flags: Int,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Int =
    if (isAndroid12(sdkInt)) {
        flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
    } else {
        flags
    }

/**
 * Android 12 lacks `FEATURE_TELEPHONY_CALLING` (added in API 33); fall back to `FEATURE_TELEPHONY`.
 */
fun hasCallingFeatureCompat(
    packageManager: PackageManager,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    if (isAndroid12(sdkInt)) {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    } else {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)
    }

/**
 * Android 12 lacks `FEATURE_TELEPHONY_MESSAGING` (added in API 33); fall back to `FEATURE_TELEPHONY`.
 */
fun hasMessagingFeatureCompat(
    packageManager: PackageManager,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    if (isAndroid12(sdkInt)) {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    } else {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)
    }

/**
 * Maps API 33 `READ_MEDIA_*` permissions to `READ_EXTERNAL_STORAGE` on Android 12.
 */
fun readMediaPermissionCompat(
    permission: String?,
    sdkInt: Int = Build.VERSION.SDK_INT,
): String? {
    if (permission == null || !isAndroid12(sdkInt)) return permission
    return when (permission) {
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        -> Manifest.permission.READ_EXTERNAL_STORAGE

        else -> permission
    }
}

/**
 * Checks whether `READ_MEDIA_VISUAL_USER_SELECTED` (API 34+) is granted; always false on API < 34.
 */
fun hasVisualUserSelectedCompat(
    hasPermission: (String) -> Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    if (isBelowApi34(sdkInt)) {
        false
    } else {
        hasPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    }

/**
 * Returns the runtime permissions to request for a built-in MediaStore location.
 */
fun requestMediaPermissionsCompat(
    readMediaPermissions: List<String>,
    includeVisualSelected: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): List<String> =
    when {
        isAndroid12(sdkInt) -> {
            if (readMediaPermissions.isEmpty()) emptyList() else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        isBelowApi34(sdkInt) || !includeVisualSelected -> {
            readMediaPermissions
        }

        else -> {
            readMediaPermissions + Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        }
    }

/**
 * Registers a broadcast receiver without passing API 33 `RECEIVER_NOT_EXPORTED` on Android 12.
 */
fun registerReceiverNotExportedCompat(
    context: Context,
    receiver: BroadcastReceiver,
    filter: IntentFilter,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Intent? =
    if (isAndroid12(sdkInt)) {
        context.registerReceiver(receiver, filter)
    } else {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

/**
 * Registers a permission-guarded broadcast receiver without passing API 33 `RECEIVER_EXPORTED`
 * on Android 12.
 */
fun registerReceiverExportedCompat(
    context: Context,
    receiver: BroadcastReceiver,
    filter: IntentFilter,
    broadcastPermission: String?,
    scheduler: Handler?,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Intent? =
    if (isAndroid12(sdkInt)) {
        context.registerReceiver(receiver, filter, broadcastPermission, scheduler)
    } else {
        context.registerReceiver(receiver, filter, broadcastPermission, scheduler, Context.RECEIVER_EXPORTED)
    }

/**
 * Reads a parcelable extra using the typed API 33 overload when available, or the legacy overload
 * on Android 12.
 */
@SuppressLint("NewApi")
fun <T> getParcelableExtraCompat(
    intent: Intent,
    name: String,
    clazz: Class<T>,
    sdkInt: Int = Build.VERSION.SDK_INT,
): T? =
    if (isAndroid12(sdkInt)) {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(name)
    } else {
        intent.getParcelableExtra(name, clazz)
    }

/**
 * Reads the phone number for [subscriptionId]. Android 12 lacks
 * `SubscriptionManager.getPhoneNumber(int)`, so fall back to `TelephonyManager.line1Number`.
 */
@SuppressLint("NewApi", "MissingPermission", "HardwareIds")
fun getPhoneNumberCompat(
    subscriptions: SubscriptionManager,
    telephony: TelephonyManager,
    subscriptionId: Int,
    sdkInt: Int = Build.VERSION.SDK_INT,
): String =
    if (isAndroid12(sdkInt)) {
        try {
            @Suppress("DEPRECATION")
            telephony.createForSubscriptionId(subscriptionId).line1Number.orEmpty()
        } catch (e: SecurityException) {
            Log.d(TAG, "line1Number unavailable for sub $subscriptionId: ${e.message}")
            ""
        }
    } else {
        subscriptions.getPhoneNumber(subscriptionId)
    }

/**
 * Reverse geocodes ([latitude], [longitude]) using the async `GeocodeListener` API on API 33+
 * and the blocking overload on `Dispatchers.IO` on Android 12.
 */
@SuppressLint("NewApi")
@Suppress("TooGenericExceptionCaught")
suspend fun reverseGeocodeCompat(
    context: Context,
    latitude: Double,
    longitude: Double,
    sdkInt: Int = Build.VERSION.SDK_INT,
): String? {
    if (!Geocoder.isPresent()) {
        Log.d(TAG, "Geocoder not present on this device")
        return null
    }
    return try {
        val geocoder = Geocoder(context, Locale.getDefault())
        if (isAndroid12(sdkInt)) {
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()?.getAddressLine(0)
            }
        } else {
            suspendCancellableCoroutine { cont ->
                geocoder.getFromLocation(
                    latitude,
                    longitude,
                    1,
                    object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: List<Address>) {
                            cont.resume(addresses.firstOrNull()?.getAddressLine(0))
                        }

                        override fun onError(errorMessage: String?) {
                            Log.d(TAG, "Geocoder onError: $errorMessage")
                            cont.resume(null)
                        }
                    },
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.d(TAG, "Reverse geocoding failed: ${e.message}")
        null
    }
}

/**
 * Clears the framework accessibility node cache on API 33+. On Android 12 `clearCache()` does not
 * exist in the public API, so perform a cheap `refresh()` on each window root (or active root).
 */
@SuppressLint("NewApi")
fun clearFrameworkNodeCacheCompat(
    service: AccessibilityService,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    if (!isAndroid12(sdkInt)) {
        service.clearCache()
        return
    }
    val windows =
        try {
            service.windows.orEmpty()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Log.w(TAG, "windows() failed while refreshing on Android 12: ${e.message}")
            emptyList()
        }
    if (windows.isNotEmpty()) {
        for (window in windows) {
            val root = window.root
            if (root != null) {
                root.refresh()
                @Suppress("DEPRECATION")
                root.recycle()
            }
            @Suppress("DEPRECATION")
            window.recycle()
        }
    } else {
        val root = service.rootInActiveWindow
        if (root != null) {
            root.refresh()
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }
}
