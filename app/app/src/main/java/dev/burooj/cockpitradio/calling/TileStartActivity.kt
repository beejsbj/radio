package dev.burooj.cockpitradio.calling

import android.app.Activity
import android.content.Intent
import dev.burooj.cockpitradio.MainActivity

/**
 * The quick-settings tile's way in (T-220). Not exported: only Radio's own tile, through a `PendingIntent`
 * it made, can start it, so no other app can start a call by naming it. (The side key and headset buttons go
 * through [StartCallActivity], which has to be exported for Android's assist action.)
 *
 * A transparent window and no screen of its own: for the moment it is up Radio counts as in front, which is
 * what lets a call start its microphone service from a tile press. It starts a call with the default bot and
 * goes away, or, with a call already open or starting, brings that call's screen forward.
 */
class TileStartActivity : Activity() {
    private var done = false

    override fun onResume() {
        super.onResume()
        if (done) return
        done = true
        if (Calls.isActive) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            CallService.start(this, CallService.DEFAULT_BOT, "Otto", source = Source.Tile)
        }
        finish()
    }
}
