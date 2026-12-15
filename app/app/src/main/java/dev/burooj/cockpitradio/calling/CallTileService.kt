package dev.burooj.cockpitradio.calling

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.burooj.cockpitradio.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * The quick-settings tile (T-220; spec user story 6): tap it to start a call with the default bot; while a
 * call is open it is lit, and tapping it ends the call. Starting goes through [TileStartActivity], because
 * a microphone service may only start while Radio is in front, and a tile press is not that by itself.
 */
class CallTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val scope = CoroutineScope(Dispatchers.Main.immediate).also { this.scope = it }
        Calls.active.onEach { show(it) }.launchIn(scope)
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (qsTile?.state == Tile.STATE_ACTIVE) {
            CallService.end(this)
            return
        }
        val intent = Intent(this, TileStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 4, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun show(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        // The name it has in the tile editor, in both states (CodeRabbit, PR #8).
        tile.label = getString(R.string.tile_label)
        tile.subtitle = if (active) "Call open: tap to end" else "Start a call"
        tile.updateTile()
    }
}
