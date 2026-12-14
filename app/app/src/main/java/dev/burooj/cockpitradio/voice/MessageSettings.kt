package dev.burooj.cockpitradio.voice

import android.content.Context
import androidx.core.content.edit

/**
 * What Burooj chose about voice messages (T-224), in Radio's own private preferences.
 *
 * Both default to off, and both have a cost the screen names: [spokenTrigger] keeps the microphone on
 * (with the phone's indicator showing) while a conversation is open; [speakerReplies] lets a voice reply
 * be heard aloud by the room.
 */
class MessageSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Listen for "Hey <bot>, message:" while a conversation is open. */
    var spokenTrigger: Boolean
        get() = prefs.getBoolean(SPOKEN_TRIGGER, false)
        set(value) = prefs.edit { putBoolean(SPOKEN_TRIGGER, value) }

    /** Play voice replies on the phone's own speaker when no headset is connected. */
    var speakerReplies: Boolean
        get() = prefs.getBoolean(SPEAKER_REPLIES, false)
        set(value) = prefs.edit { putBoolean(SPEAKER_REPLIES, value) }

    private companion object {
        const val NAME = "voice_messages"
        const val SPOKEN_TRIGGER = "spoken_trigger"
        const val SPEAKER_REPLIES = "speaker_replies"
    }
}
