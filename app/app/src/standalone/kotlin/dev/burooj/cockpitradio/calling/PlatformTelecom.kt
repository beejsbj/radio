package dev.burooj.cockpitradio.calling

import android.content.Context

/** Ordinary builds have no Telecom implementation or library. */
internal fun platformTelecom(context: Context): CallRegistrar? = null
