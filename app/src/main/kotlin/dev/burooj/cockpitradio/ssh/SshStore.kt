package dev.burooj.cockpitradio.ssh

import android.content.Context
import androidx.core.content.edit

/** What the user set for SSH. [authorizedKeys] are public key lines. */
interface SshStore {
    var enabled: Boolean
    var port: Int
    var authorizedKeys: List<String>

    companion object {
        /** Not 22, which an app may not use, nor 8022, which Termux uses. */
        const val DEFAULT_PORT = 2222
    }
}

class SharedPreferencesSshStore(
    context: Context,
) : SshStore {
    private val prefs = context.applicationContext.getSharedPreferences("radio_ssh", Context.MODE_PRIVATE)

    override var enabled: Boolean
        get() = prefs.getBoolean(ENABLED, false)
        set(value) = prefs.edit(commit = true) { putBoolean(ENABLED, value) }

    override var port: Int
        get() = prefs.getInt(PORT, SshStore.DEFAULT_PORT)
        set(value) = prefs.edit(commit = true) { putInt(PORT, value) }

    override var authorizedKeys: List<String>
        get() =
            prefs
                .getString(KEYS, null)
                ?.lines()
                ?.filter { it.isNotBlank() }
                .orEmpty()
        set(value) = prefs.edit(commit = true) { putString(KEYS, value.joinToString("\n")) }

    private companion object {
        const val ENABLED = "enabled"
        const val PORT = "port"
        const val KEYS = "authorized_keys"
    }
}
