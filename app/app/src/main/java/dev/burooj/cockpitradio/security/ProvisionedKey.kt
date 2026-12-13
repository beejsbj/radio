package dev.burooj.cockpitradio.security

import java.io.File

/** The one-time key drop that app/install-on-phone.sh leaves in the app's private files. */
internal object ProvisionedKey {
    const val KEY_PREFIX = "cpr_"

    /**
     * Moves the key in [file] into [store]. True when one was imported. The file is deleted once
     * the key is stored, or when it holds no key; if storing fails it stays, so the next start can
     * try again, and [onError] hears why.
     */
    fun import(file: File, onError: (Exception) -> Unit = {}, store: (String) -> Unit): Boolean {
        if (!file.exists()) return false
        val key = file.readText(Charsets.UTF_8).trim()
        if (!key.startsWith(KEY_PREFIX)) {
            file.delete()
            return false
        }
        try {
            store(key)
        } catch (e: Exception) {
            onError(e)
            return false
        }
        file.delete()
        return true
    }
}
