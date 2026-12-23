package com.danielealbano.androidremotecontrolmcp.services.location

import android.content.Context
import dev.burooj.cockpitradio.compat.reverseGeocodeCompat

/** Framework-only (GMS-free) reverse geocoding shared by all LocationProvider implementations. */
internal suspend fun reverseGeocode(
    context: Context,
    latitude: Double,
    longitude: Double,
): String? = reverseGeocodeCompat(context, latitude, longitude)
