package dev.burooj.cockpitradio.compat

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build

// Android 13 added flag objects to these PackageManager calls, and upstream uses them. Android 12 only has
// the int forms. The check is a range, not "below 33", so that JVM tests (where SDK_INT is 0) still take
// upstream's path and upstream's tests need no change.
private val isAndroid12: Boolean
    get() = Build.VERSION.SDK_INT in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2

@SuppressLint("NewApi")
fun PackageManager.queryIntentActivitiesCompat(
    intent: Intent,
    flags: Int,
): List<ResolveInfo> =
    if (isAndroid12) {
        queryIntentActivities(intent, flags)
    } else {
        queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
    }

@SuppressLint("NewApi")
fun PackageManager.resolveActivityCompat(
    intent: Intent,
    flags: Int,
): ResolveInfo? =
    if (isAndroid12) {
        resolveActivity(intent, flags)
    } else {
        resolveActivity(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
    }

@SuppressLint("NewApi")
fun PackageManager.getPackageInfoCompat(
    packageName: String,
    flags: Int,
): PackageInfo =
    if (isAndroid12) {
        getPackageInfo(packageName, flags)
    } else {
        getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
    }

@SuppressLint("NewApi")
fun PackageManager.getApplicationInfoCompat(
    packageName: String,
    flags: Int,
): ApplicationInfo =
    if (isAndroid12) {
        getApplicationInfo(packageName, flags)
    } else {
        getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(flags.toLong()))
    }

@SuppressLint("NewApi")
fun PackageManager.getPackageUidCompat(
    packageName: String,
    flags: Int,
): Int =
    if (isAndroid12) {
        getPackageUid(packageName, flags)
    } else {
        getPackageUid(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
    }
