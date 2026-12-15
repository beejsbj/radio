package dev.burooj.cockpitradio.call

/**
 * The live voice in a scripted call (T-225): what it received, and how it answers each turn. A reply's
 * audio starts [firstAudioMs] after the turn and plays [msPerChar] a character; what it said arrives as
 * the audio starts, as the provider's transcript does. A refusal comes [refusalMs] after the turn,
 * instead of any reply.
 */
class ScriptedLiveVoice(var firstAudioMs: Long = 450, var msPerChar: Long = 60, var refusalMs: Long = 300) {
    private sealed interface Answer {
        data class Reply(val text: String) : Answer
        data class Refuses(val reason: LiveRefusal) : Answer
        data object Silent : Answer
    }

    private val answers = ArrayDeque<Answer>()

    /** Every turn the live voice was given, with the time. */
    val received = mutableListOf<Pair<Long, String>>()

    fun answers(text: String) {
        answers += Answer.Reply(text)
    }

    fun refuses(reason: LiveRefusal = LiveRefusal.Credit) {
        answers += Answer.Refuses(reason)
    }

    fun ignores() {
        answers += Answer.Silent
    }

    internal fun receive(now: Long, text: String): List<Pair<Long, (Long) -> CallEvent>> {
        received += now to text
        return when (val answer = answers.removeFirstOrNull() ?: Answer.Silent) {
            is Answer.Reply -> {
                val start = now + firstAudioMs
                listOf(
                    start to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Speaking(started = true)) },
                    start + 1 to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Said(answer.text)) },
                    start + answer.text.length * msPerChar to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Speaking(started = false)) },
                )
            }
            is Answer.Refuses -> listOf(now + refusalMs to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Refused(answer.reason)) })
            Answer.Silent -> emptyList()
        }
    }
}
