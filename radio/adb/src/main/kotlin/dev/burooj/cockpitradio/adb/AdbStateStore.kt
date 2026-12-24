package dev.burooj.cockpitradio.adb

import android.content.Context
import android.content.SharedPreferences

interface AdbStateStore {
    var paired: Boolean
    var lastConnectPort: Int?
    var fixedTcpPort: Int?
    var fixedTcpBootId: String?
    var lastError: String?

    /** What Android's authorization expiry was before Radio changed it: "" for unset, null for unchanged. */
    var savedAuthExpiry: String?

    fun clear()
}

class SharedPreferencesAdbStateStore(
    private val prefs: SharedPreferences,
) : AdbStateStore {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    override var paired: Boolean
        get() = prefs.getBoolean(KEY_PAIRED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PAIRED, value).apply()
        }

    override var lastConnectPort: Int?
        get() = prefs.getInt(KEY_LAST_CONNECT_PORT, -1).takeIf { it in MIN_PORT..MAX_PORT }
        set(value) {
            prefs
                .edit()
                .apply {
                    if (value == null) remove(KEY_LAST_CONNECT_PORT) else putInt(KEY_LAST_CONNECT_PORT, value)
                }.apply()
        }

    override var fixedTcpPort: Int?
        get() = prefs.getInt(KEY_FIXED_TCP_PORT, -1).takeIf { it in MIN_PORT..MAX_PORT }
        set(value) {
            prefs
                .edit()
                .apply {
                    if (value == null) remove(KEY_FIXED_TCP_PORT) else putInt(KEY_FIXED_TCP_PORT, value)
                }.apply()
        }

    override var fixedTcpBootId: String?
        get() = prefs.getString(KEY_FIXED_TCP_BOOT_ID, null)
        set(value) {
            prefs
                .edit()
                .apply {
                    if (value == null) remove(KEY_FIXED_TCP_BOOT_ID) else putString(KEY_FIXED_TCP_BOOT_ID, value)
                }.apply()
        }

    override var lastError: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)
        set(value) {
            prefs
                .edit()
                .apply {
                    if (value == null) remove(KEY_LAST_ERROR) else putString(KEY_LAST_ERROR, value)
                }.apply()
        }

    override var savedAuthExpiry: String?
        get() = prefs.getString(KEY_SAVED_AUTH_EXPIRY, null)
        set(value) {
            // putString(null) removes the key.
            prefs.edit().putString(KEY_SAVED_AUTH_EXPIRY, value).apply()
        }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val PREFS_NAME = "radio_adb_state"
        const val KEY_PAIRED = "paired"
        const val KEY_LAST_CONNECT_PORT = "last_connect_port"
        const val KEY_FIXED_TCP_PORT = "fixed_tcp_port"
        const val KEY_FIXED_TCP_BOOT_ID = "fixed_tcp_boot_id"
        const val KEY_LAST_ERROR = "last_error"
        const val KEY_SAVED_AUTH_EXPIRY = "saved_auth_expiry"
        const val MIN_PORT = 1
        const val MAX_PORT = 65535
    }
}
