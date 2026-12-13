package dev.burooj.cockpitradio.push

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * What Radio remembers about pushes and notifications, in its own private preferences.
 *
 * [endpoint], [p256dh] and [auth] are what the ntfy app made for Radio: the address the plugin
 * publishes to, and the public key and secret it encrypts every push with. [registered] says the
 * backend has exactly these; a new address or key clears it, so a registration is owed again.
 */
class PushSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    val endpoint: String? get() = prefs.getString(ENDPOINT, null)
    val p256dh: String? get() = prefs.getString(P256DH, null)
    val auth: String? get() = prefs.getString(AUTH, null)

    /** The backend has the current [endpoint] and keys. */
    val registered: Boolean get() = prefs.getBoolean(REGISTERED, false)

    /** The ntfy app dropped Radio's registration, and the backend still has to be told. */
    val unregisterOwed: Boolean get() = prefs.getBoolean(UNREGISTER_OWED, false)

    /** Why the backend refused the last registration, for the setup screen; null when none did. */
    var registrationProblem: String?
        get() = prefs.getString(PROBLEM, null)
        set(value) = prefs.edit { if (value == null) remove(PROBLEM) else putString(PROBLEM, value) }

    /** Notifications go on the silent channel: nothing rings or vibrates. */
    var quiet: Boolean
        get() = prefs.getBoolean(QUIET, false)
        set(value) = prefs.edit { putBoolean(QUIET, value) }

    /** Burooj has been through the setup screen and pressed Done. */
    var setupDone: Boolean
        get() = prefs.getBoolean(SETUP_DONE, false)
        set(value) = prefs.edit { putBoolean(SETUP_DONE, value) }

    /** There is an address and keys the backend does not have yet. */
    val registrationOwed: Boolean get() = endpoint != null && p256dh != null && auth != null && !registered

    /** The ntfy app made (or made again) Radio's address: remember it with its keys; the backend is owed it. */
    fun saveEndpoint(endpoint: String, p256dh: String, auth: String) = synchronized(LOCK) {
        prefs.edit {
            putString(ENDPOINT, endpoint)
            putString(P256DH, p256dh)
            putString(AUTH, auth)
            putBoolean(REGISTERED, false)
            putBoolean(UNREGISTER_OWED, false)
            remove(PROBLEM)
        }
    }

    /** The ntfy app has an address but no keys: nothing can be encrypted to it, so Radio cannot use it. */
    fun saveEndpointWithoutKeys(problem: String) = synchronized(LOCK) {
        prefs.edit {
            remove(ENDPOINT); remove(P256DH); remove(AUTH)
            putBoolean(REGISTERED, false)
            putString(PROBLEM, problem)
        }
    }

    /** The ntfy app dropped Radio's registration: forget the address, and owe the backend its removal. */
    fun dropEndpoint() = synchronized(LOCK) {
        prefs.edit {
            remove(ENDPOINT); remove(P256DH); remove(AUTH)
            putBoolean(REGISTERED, false)
            putBoolean(UNREGISTER_OWED, true)
        }
    }

    fun removalDone() = prefs.edit { putBoolean(UNREGISTER_OWED, false) }

    /** Owes the backend the current address again (it is told afresh whenever Radio starts, in case it lost it). */
    fun owe() = prefs.edit { putBoolean(REGISTERED, false) }

    /**
     * Marks a registration done, but only when the address and keys sent are still the current
     * ones: a new address that arrived while it was in flight keeps its registration owed.
     */
    fun markRegistered(endpoint: String, p256dh: String, auth: String): Boolean = synchronized(LOCK) {
        if (this.endpoint != endpoint || this.p256dh != p256dh || this.auth != auth) return false
        prefs.edit { putBoolean(REGISTERED, true); remove(PROBLEM) }
        true
    }

    /** Calls [onChange] whenever any of this changes. Keep the returned handle and [stopWatching] with it. */
    fun watch(onChange: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopWatching(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    private companion object {
        val LOCK = Any()
        const val NAME = "push"
        const val ENDPOINT = "endpoint"
        const val P256DH = "p256dh"
        const val AUTH = "auth"
        const val REGISTERED = "registered"
        const val UNREGISTER_OWED = "unregister_owed"
        const val PROBLEM = "registration_problem"
        const val QUIET = "quiet"
        const val SETUP_DONE = "setup_done"
    }
}
