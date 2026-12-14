package dev.burooj.cockpitradio.call

/** The kinds of message the contract names (docs/contract/v0.md), as the app spells them. */
object MessageKinds {
    const val TEXT = "text"
    const val VOICE_TURN = "voice_turn"

    /** A message Burooj recorded outside a call (T-224): the transcript, never the audio. */
    const val VOICE_MESSAGE = "voice_message"

    /** A bot's message that answers a [VOICE_MESSAGE] (T-224). */
    const val VOICE_REPLY = "voice_reply"
}

/** The form a message or its reply takes: the words on the screen, or also spoken. */
enum class ReplyForm { Text, Voice }

/** Where audio would come out right now. */
data class OutputRoute(
    /** A headset, headphones or the car is connected (wired, USB or Bluetooth). */
    val headset: Boolean,
    /** Burooj chose to hear replies on the phone's own speaker. */
    val speakerOn: Boolean,
) {
    /** Somewhere a reply can be heard without the room hearing it, or Burooj said the room may. */
    val canPlayAloud: Boolean get() = headset || speakerOn
}

/** What the phone does with a bot's reply that has just arrived. */
enum class ReplyPlan {
    /** Show it as text. A typed message's reply never does more than this. */
    ShowOnly,

    /** Speak it at once, in the bot's voice. */
    AutoPlay,

    /** Burooj is in the conversation, so show it with a play button: no notification is drawn for a conversation on screen. */
    ShowWithPlay,

    /** Draw a notification that speaks the reply when it is tapped. */
    Notify,
}

/**
 * Voice messages (T-224): a reply comes back in the form of the message it answers, and only a
 * voice reply is ever played. These two rules are the whole policy, kept here so a timeline test can
 * hold them still: the plugin marks the reply (docs/contract/v0.md), and the phone decides from the
 * mark and from where audio would come out.
 */
object ReplyDelivery {
    /** The form the reply to a message of [sentKind] must come back in. A call speaks its own replies, so a call's turns are answered as text. */
    fun formAnswering(sentKind: String): ReplyForm =
        if (sentKind == MessageKinds.VOICE_MESSAGE) ReplyForm.Voice else ReplyForm.Text

    /** The form of a reply the backend marked [kind]. A kind the app doesn't know, or none, is text. */
    fun formOfReply(kind: String?): ReplyForm =
        if (kind == MessageKinds.VOICE_REPLY) ReplyForm.Voice else ReplyForm.Text

    fun plan(form: ReplyForm, route: OutputRoute, conversationOpen: Boolean): ReplyPlan = when {
        form == ReplyForm.Text -> ReplyPlan.ShowOnly
        route.canPlayAloud -> ReplyPlan.AutoPlay
        conversationOpen -> ReplyPlan.ShowWithPlay
        else -> ReplyPlan.Notify
    }
}
