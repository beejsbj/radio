package dev.burooj.cockpitradio.update

import android.content.Context
import android.util.Log
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.calling.Calls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map

/** The process's one [Updater], so its state survives the screen being recreated. */
object Updates {
    @Volatile private var instance: Updater? = null

    fun get(context: Context): Updater = instance ?: synchronized(this) {
        instance ?: build(context.applicationContext).also { instance = it }
    }

    private fun build(context: Context): Updater {
        val backend = RadioGraph.get(context).backend as? HermesBackend
            ?: error("the updater needs the Hermes Agent backend")
        fun packageInfo() = context.packageManager.getPackageInfo(context.packageName, 0)
        return Updater(
            source = backend,
            installer = SessionApkInstaller(context),
            installedVersionCode = { packageInfo().longVersionCode },
            installedVersionName = { packageInfo().versionName ?: "?" },
            cacheDir = context.cacheDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            pending = PreferencesPendingInstall(context),
            callActive = Calls.current.map { it != null },
        ).also {
            it.noteEarlierInstall()
            Log.i("CockpitRadioUpdate", "updater ready, installed version ${packageInfo().longVersionCode}")
        }
    }
}

/** [PendingInstallStore] in a private SharedPreferences file. */
class PreferencesPendingInstall(context: Context) : PendingInstallStore {
    private val prefs = context.getSharedPreferences("updater", Context.MODE_PRIVATE)

    override fun remember(versionCode: Long, versionName: String) {
        prefs.edit().putLong(CODE, versionCode).putString(NAME, versionName).commit()
    }

    override fun recall(): Pair<Long, String>? {
        val code = prefs.getLong(CODE, 0)
        val name = prefs.getString(NAME, null)
        return if (code > 0 && name != null) code to name else null
    }

    override fun forget() {
        prefs.edit().clear().commit()
    }

    private companion object {
        const val CODE = "pending_version_code"
        const val NAME = "pending_version_name"
    }
}
