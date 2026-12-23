package dev.burooj.cockpitradio.home

import android.content.Context
import androidx.core.content.edit

interface EnginePrefs {
    fun getLastEngineId(): String

    fun setLastEngineId(id: String)
}

class SharedPrefsEnginePrefs(
    context: Context,
) : EnginePrefs {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getLastEngineId(): String = prefs.getString(KEY_LAST_ENGINE, MODE_COMMAND_ID) ?: MODE_COMMAND_ID

    override fun setLastEngineId(id: String) {
        prefs.edit { putString(KEY_LAST_ENGINE, id) }
    }

    private companion object {
        const val PREFS_NAME = "radio_home_prefs"
        const val KEY_LAST_ENGINE = "last_engine_id"
    }
}
