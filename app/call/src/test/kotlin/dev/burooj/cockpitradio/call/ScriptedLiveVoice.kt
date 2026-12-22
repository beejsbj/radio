package dev.burooj.cockpitradio.call

/**
 * The live voice in a scripted call (T-225): what it received, and how it answers each turn. A reply's
 * audio starts [firstAudioMs] after the turn and plays [msPerChar] a character; what it said arrives as
 * the audio starts, as the provider's transcript does. A refusal comes [refusalMs] after the turn,
 * instead of any reply. For local readings this fake models cuts after playback starts.
 * Use LiveSessionEngineTest for Talk or hands-free speech during synthesis: only the
 * session waits for microphone release and recognition before the first write.
 */
class ScriptedLiveVoice(var firstAudioMs: Long = 450, var msPerChar: Long = 60, var refusalMs: Long = 300) {
    private sealed interface Answer {
        data class Reply(val text: String) : Answer
        data class Refuses(val reason: LiveRefusal) : Answer
        data object Silent : Answer
    }

    private val answers = ArrayDeque<Answer>()
    private var reading: PendingLiveResult? = null

    internal fun stop(now: Long): CallEvent? {
        if (reading == null) return null
        reading = null
        return CallEvent.LiveVoice(now, LiveVoiceEvent.Speaking(false))
    }

    /** Supply a successful reading without consuming a scripted answer. */
    var readResultsVerbatim = false

    /** Every turn the live voice was given, with the time. */
    val received = mutableListOf<Pair<Long, String>>()

    /** The note that went with each turn (T-226): the call's silent word on whether it was passed to a bot. */
    val notes = mutableListOf<String?>()

    /** Context it was given (T-226), with the time and whether it was asked to say something about it. */
    val contexts = mutableListOf<Triple<Long, String, Boolean>>()

    fun answers(text: String) {
        answers += Answer.Reply(text)
    }

    fun refuses(reason: LiveRefusal = LiveRefusal.Credit) {
        answers += Answer.Refuses(reason)
    }

    fun ignores() {
        answers += Answer.Silent
    }

    internal fun receive(now: Long, text: String, note: String? = null, route: LiveTurnRoute? = null): List<Pair<Long, (Long) -> CallEvent>> {
        received += now to text
        notes += note
        // The scripted player also stands in for local synthesis of the app's question.
        return reply(now, route?.takeIf { it.question != null }, route?.notice)
    }

    /** Context from the call (T-226). Kept silent, it changes nothing now; to be spoken, it takes the next answer. */
    internal fun context(now: Long, text: String, spoken: Boolean, result: PendingLiveResult?): List<Pair<Long, (Long) -> CallEvent?>> {
        contexts += Triple(now, text, spoken)
        if (spoken && readResultsVerbatim) answers.addFirst(Answer.Reply(text))
        if (!spoken) return emptyList()
        // A scripted reply here means synthesis succeeded. Only the app supplies
        // its words, and a cut before drain never earns a playback receipt.
        if (result?.verifiedResult != true || answers.firstOrNull() !is Answer.Reply) return reply(now)
        answers.removeFirst()
        val start = now + firstAudioMs
        val end = start + result.reading.length * msPerChar
        return listOf(
            start to { at: Long ->
                if (!result.beginReading()) null else {
                    reading = result
                    CallEvent.LiveVoice(at, LiveVoiceEvent.Speaking(true))
                }
            },
            end to { at: Long ->
                if (reading !== result || result.withdrawn) null
                else CallEvent.LiveVoice(at, LiveVoiceEvent.Said(result.reading, localResult = result))
            },
            end to { at: Long ->
                if (reading === result) stop(at) else null
            },
        )
    }

    private fun reply(
        now: Long, question: LiveTurnRoute? = null, notice: String? = null,
    ): List<Pair<Long, (Long) -> CallEvent>> {
        return when (val answer = answers.removeFirstOrNull() ?: Answer.Silent) {
            is Answer.Reply -> {
                val start = now + firstAudioMs
                val words = notice ?: answer.text
                listOf(
                    start to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Speaking(started = true)) },
                    start + 1 to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Said(words, localQuestion = question)) },
                    start + words.length * msPerChar to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Speaking(started = false)) },
                )
            }
            is Answer.Refuses -> listOf(now + refusalMs to { t: Long -> CallEvent.LiveVoice(t, LiveVoiceEvent.Refused(answer.reason)) })
            Answer.Silent -> emptyList()
        }
    }
}
