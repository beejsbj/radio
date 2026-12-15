package dev.burooj.cockpitradio.calling

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.burooj.cockpitradio.MainActivity

/**
 * Where Android's assistant gestures land (T-220; spec user stories 4 and 5): a long press of the side key,
 * a headset's button, a car's voice button. It starts a call with the default bot and goes away; it draws
 * nothing of its own (a transparent window, so Radio counts as in front for the moment a microphone service
 * may be started). The quick-settings tile has its own entry, [TileStartActivity], which is not exported.
 *
 * Why an activity and not a `VoiceInteractionService`: Android's assistant role asks for either an activity
 * that handles `ACTION_ASSIST` or a voice interaction service with its own session and recognition service
 * (roles.xml, AssistantRoleBehavior). The activity is the smaller of the two, and all Radio needs from the role
 * is that the key reaches it. `ACTION_VOICE_COMMAND` is what a Bluetooth headset or car sends for its voice
 * button.
 *
 * It is exported, as the assist action requires, so any app could start it. So it acts only on those two
 * actions, and only while Radio really is the default assistant ([AssistantRole.isHeld]); anything else just
 * brings Radio's screen forward and starts nothing, as does a call already open or starting (PR #37 round 2).
 */
class StartCallActivity : Activity() {
    private var done = false

    override fun onResume() {
        super.onResume()
        if (done) return
        done = true
        val assistGesture = intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND
        if (assistGesture && AssistantRole.isHeld(this) && !Calls.isActive) {
            CallService.start(this, CallService.DEFAULT_BOT, "Otto", source = Source.Assistant)
        } else {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }
}
