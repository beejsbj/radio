package dev.burooj.cockpitradio.calling

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.burooj.cockpitradio.MainActivity

/**
 * Where Android's assistant gestures land (T-220; spec user stories 4 and 5): a long press of the side key,
 * a headset's button, a car's voice button, and the quick-settings tile. It starts a call with the default
 * bot and goes away; it draws nothing of its own (a transparent window, so Radio counts as in front for the
 * moment a microphone service may be started).
 *
 * Why an activity and not a `VoiceInteractionService`: Android's assistant role asks for either an activity
 * that handles `ACTION_ASSIST` or a voice interaction service with its own session and recognition service
 * (roles.xml, AssistantRoleBehavior). The activity is the smaller of the two, and all Radio needs from the role
 * is that the key reaches it. `ACTION_VOICE_COMMAND` is what a Bluetooth headset or car sends for its voice
 * button. If a call is already open, the key brings its screen forward instead.
 *
 * It is exported, as the assist action requires, so another app can start a call this way too. It starts a
 * call with the default bot and nothing else; Android shows the microphone indicator.
 */
class StartCallActivity : Activity() {
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Radio is in front from here (a transparent window), so the call may start its microphone service.
    }

    override fun onResume() {
        super.onResume()
        if (done) return
        done = true
        val source = if (intent?.action == ACTION_TILE) Source.Tile else Source.Assistant
        if (Calls.current.value != null) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            CallService.start(this, CallService.DEFAULT_BOT, "Otto", source = source)
        }
        finish()
    }

    companion object {
        /** The explicit action the tile uses; the assistant gestures use the system's own. */
        const val ACTION_TILE = "dev.burooj.cockpitradio.action.TILE_START_CALL"
    }
}
