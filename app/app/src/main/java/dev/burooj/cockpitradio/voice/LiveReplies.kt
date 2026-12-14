package dev.burooj.cockpitradio.voice

import dev.burooj.cockpitradio.call.LiveReplyGate
import dev.burooj.cockpitradio.call.OutputRoute
import dev.burooj.cockpitradio.call.ReplyDelivery
import dev.burooj.cockpitradio.call.ReplyForm
import dev.burooj.cockpitradio.call.ReplyPlan
import dev.burooj.cockpitradio.store.LiveVoiceReply
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect

/**
 * What an open conversation does with each voice reply the live stream finishes (T-224): plays it by itself
 * only if [gate] says it arrived live and nothing has spoken it ([isHeard]), no call is running, and audio would
 * stay private or Burooj allowed the room ([route]). [play] is told to speak it (and to remember it as heard).
 * Anything else is left for the play button.
 */
suspend fun playLiveReplies(
    replies: Flow<LiveVoiceReply>,
    gate: LiveReplyGate,
    isHeard: suspend (LiveVoiceReply) -> Boolean,
    route: () -> OutputRoute,
    callRunning: () -> Boolean,
    play: (LiveVoiceReply) -> Unit,
) {
    replies.collect { reply ->
        if (callRunning()) return@collect
        if (!gate.admit(reply.messageId, reply.at, alreadyHeard = isHeard(reply))) return@collect
        if (ReplyDelivery.plan(ReplyForm.Voice, route(), conversationOpen = true) == ReplyPlan.AutoPlay) play(reply)
    }
}
