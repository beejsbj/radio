package dev.burooj.cockpitradio.voice

import android.util.Log
import kotlin.random.Random

/**
 * Decides what recognition hears while Radio is talking, and what to do about somebody talking over it.
 *
 * Until someone does, recognition hears a quiet room, so Radio never answers itself. When [EchoCanceller] finds a voice that
 * isn't Radio's, the reply fades at once and recognition gets the sound from just before, so the first word isn't lost.
 * The words then decide: "mm-hm" or nothing at all brings the reply back, and anything else stops it.
 *
 * The microphone loop calls [next]; recognition calls [heard].
 */
class TalkOver(
    private val ownVoice: OwnVoice,
) {
    enum class State {
        /** Radio is quiet: recognition hears everything. */
        OPEN,

        /** Radio is talking: recognition hears a quiet room. */
        DEAF,

        /** Somebody may be talking over it: faded, and recognition is listening. */
        DECIDING,

        /** They meant it: the reply is stopped, and recognition hears everything. */
        CUT_IN,
    }

    /** What to do with the words of a turn that began while Radio was talking. */
    enum class Verdict {
        /** Not enough words yet. */
        WAIT,

        /** Nothing for the engine: a stop, an "mm-hm", or Radio's own voice. */
        DROP,

        /** A real turn. */
        PASS,
    }

    private class Recent(
        val sound: FloatArray,
        val talkOver: Float,
    )

    private val noise = Random(1)
    private val recent = ArrayDeque<Recent>()
    private var framesDeciding = 0
    private var framesWithVoice = 0

    /** Like [framesWithVoice], but from the first sound of the voice to the end of the turn. */
    private var voiceInTurn = 0

    /** What is left of the sound really is somebody else, and not Radio's voice badly taken out. */
    private var voiceTrusted = false
    private var framesSinceVoice = 0
    private var framesSinceBack = Int.MAX_VALUE
    private var anyWords = false

    /** Frames left to ignore a noise that turned out not to be words, unless it stops first. */
    private var ignoring = 0
    private var turnOpen = false

    /** This turn stopped the reply, even if Radio has been quiet for so long since that it is [State.OPEN] again. */
    private var stoppedReply = false

    /** Which of [OwnVoice.replies] was stopped last. */
    private var stoppedAt = 0

    @get:Synchronized
    var state = State.OPEN
        private set

    /** Times the reply was faded, and times it was brought back, since [reset]. For tests and tuning. */
    @get:Synchronized
    var fades = 0
        private set

    @get:Synchronized
    var resumes = 0
        private set

    @Synchronized
    fun reset() {
        if (state == State.DECIDING) ownVoice.controls?.restore()
        state = State.OPEN
        turnOpen = false
        ignoring = 0
        recent.clear()
        fades = 0
        resumes = 0
    }

    /**
     * Takes the next cleaned microphone frame and gives back what recognition should hear for it, in order.
     *
     * @param trusted see [EchoCanceller.trusted].
     */
    @Synchronized
    fun next(
        sound: FloatArray,
        talkOver: Float,
        trusted: Boolean = true,
    ): List<FloatArray> {
        if (state != State.DEAF && talkOver > 1f) voiceInTurn++
        if (!ownVoice.audible()) {
            if (state != State.OPEN) Log.i(TAG, "open again after $state")
            // The reply may only be waiting for its next sentence, which should be loud again.
            if (state == State.DECIDING) ownVoice.controls?.restore()
            state = State.OPEN
            recent.clear()
            return listOf(sound)
        }
        // Another reply began before it could open, so there is something to interrupt again.
        if (state == State.CUT_IN && ownVoice.replies != stoppedAt) state = State.OPEN
        if (state == State.OPEN && turnOpen) {
            // He was already speaking when Radio began, so let him finish.
            startDeciding(trusted)
            return listOf(sound)
        }
        return when (state) {
            State.OPEN, State.DEAF -> {
                state = State.DEAF
                recent.addLast(Recent(sound, talkOver))
                if (recent.size > KEPT_FRAMES) recent.removeFirst()
                if (framesSinceBack < Int.MAX_VALUE) framesSinceBack++
                // Just after a false start, only a clear voice fades it again, so the reply doesn't flutter.
                val enough = if (framesSinceBack < CALM_FRAMES) CLEAR_VOICE_SUM else VOICE_SUM
                if (stillIgnoring() || recent.takeLast(VOICE_FRAMES).sumOf { it.talkOver.coerceIn(0f, 2f).toDouble() } < enough) {
                    listOf(quietRoom(sound.size))
                } else {
                    fade(trusted)
                }
            }

            State.DECIDING -> {
                decideWithoutWords(talkOver)
                listOf(sound)
            }

            State.CUT_IN -> {
                listOf(sound)
            }
        }
    }

    /**
     * As much noise as the S10's microphone gives in a quiet room. Recognition looks at a little sound from before the
     * first word too, and with perfect silence there, it made out nothing in 17 of 18 turns that began over a reply.
     */
    private fun quietRoom(size: Int) = FloatArray(size) { (noise.nextFloat() - 0.5f) * QUIET_ROOM }

    /** Radio now comes out of something else, so what sounded like somebody else a moment ago may be Radio itself. */
    @Synchronized
    fun newSpeaker() {
        voiceTrusted = false
    }

    /** Recognition agrees somebody is speaking. */
    @Synchronized
    fun turnStarted() {
        turnOpen = true
        if (state != State.CUT_IN) stoppedReply = false
        if (state == State.OPEN) voiceInTurn = 0
    }

    @Synchronized
    fun turnEnded() {
        turnOpen = false
    }

    /**
     * Judges the words of a turn that began in [State.DECIDING] or [State.CUT_IN], stopping the reply or bringing it
     * back as they show what he wants. [final] is the end of the turn.
     */
    @Synchronized
    fun heard(
        text: String,
        final: Boolean,
    ): Verdict {
        val cutIn = state == State.CUT_IN || stoppedReply
        val replyOver = !ownVoice.talking() && !cutIn
        val kind = if (isOwnVoice(text) && !clearVoice(text)) null else OverlapClassifier.classify(text)
        val nothing = text.isBlank() || kind == null
        if (!nothing) anyWords = true
        if (!final) {
            if (nothing || kind == OverlapClassifier.Kind.BACKCHANNEL) return Verdict.WAIT
            if (kind == OverlapClassifier.Kind.STOP) {
                stopReply("stop word")
                return Verdict.WAIT
            }
            // One or two words are often a mishearing, or the start of "yeah, sure".
            if (OverlapClassifier.wordCount(text) < SURE_WORDS) return Verdict.WAIT
            stopReply("new turn")
            return Verdict.PASS
        }
        return when {
            nothing -> {
                bringBack("nothing said")
                Verdict.DROP
            }

            // Once Radio has finished, "yes" and "no" are answers.
            replyOver -> {
                Verdict.PASS
            }

            kind == OverlapClassifier.Kind.BACKCHANNEL && !cutIn -> {
                bringBack("just listening")
                Verdict.DROP
            }

            kind == OverlapClassifier.Kind.STOP -> {
                stopReply("stop word")
                Verdict.DROP
            }

            // Barely a voice and barely a word: what was left of Radio's own voice, or a noise.
            OverlapClassifier.wordCount(text) < SURE_WORDS && framesWithVoice < SURE_VOICE && !cutIn -> {
                bringBack("not sure")
                Verdict.DROP
            }

            else -> {
                stopReply("new turn")
                Verdict.PASS
            }
        }
    }

    private fun startDeciding(trusted: Boolean) {
        voiceTrusted = trusted
        stoppedReply = false
        state = State.DECIDING
        framesDeciding = 0
        framesWithVoice = 0
        framesSinceVoice = 0
        anyWords = false
        fades++
        ownVoice.controls?.fade()
    }

    /** A vacuum cleaner shouldn't fade the reply again and again: after one false start, wait for a pause in it. */
    private fun stillIgnoring(): Boolean {
        if (ignoring == 0) return false
        ignoring--
        if (recent.size >= GAP_FRAMES && recent.takeLast(GAP_FRAMES).all { it.talkOver < 0.5f }) ignoring = 0
        return ignoring > 0
    }

    private fun fade(trusted: Boolean): List<FloatArray> {
        startDeciding(trusted)
        voiceInTurn = recent.takeLast(VOICE_FRAMES).count { it.talkOver > 1f }
        // Back to where the voice began, and a little before.
        var from = recent.size - 1
        var quiet = 0
        var i = recent.size - 1
        while (i >= 0 && quiet <= GAP_FRAMES) {
            if (recent[i].talkOver > 0.5f) {
                from = i
                quiet = 0
            } else {
                quiet++
            }
            i--
        }
        val sound = recent.drop((from - BEFORE_FRAMES).coerceAtLeast(0)).map { it.sound }
        Log.i(TAG, "faded, giving recognition the last ${sound.size * FRAME_MS} ms")
        recent.clear()
        return sound
    }

    /** With the reply faded a real voice stands out clearly. Without one, or without words, bring the reply back. */
    private fun decideWithoutWords(talkOver: Float) {
        framesDeciding++
        if (talkOver > 1f) {
            framesWithVoice++
            framesSinceVoice = 0
        } else {
            framesSinceVoice++
        }
        when {
            !turnOpen && framesDeciding == CHECK_FRAMES && framesWithVoice < CHECK_VOICE -> bringBack("no voice")
            !turnOpen && framesSinceVoice > NO_SPEECH_FRAMES -> bringBack("no speech")
            !anyWords && framesDeciding > NO_WORDS_FRAMES -> {
                bringBack("no words")
                ignoring = IGNORE_FRAMES
            }
            framesDeciding > LONGEST_FRAMES -> bringBack("undecided")
        }
    }

    private fun bringBack(why: String) {
        if (state != State.DECIDING) return
        Log.i(TAG, "reply goes on: $why, after ${framesDeciding * FRAME_MS} ms")
        resumes++
        framesSinceBack = 0
        state = State.DEAF
        ownVoice.controls?.restore()
    }

    private fun stopReply(why: String) {
        if (state != State.DECIDING && state != State.DEAF) return
        Log.i(TAG, "reply stopped: $why, after ${framesDeciding * FRAME_MS} ms")
        state = State.CUT_IN
        stoppedReply = true
        stoppedAt = ownVoice.replies
        ownVoice.controls?.stop()
    }

    /**
     * Enough of a voice for this many words, so they are his even if the reply has them too: "Shall I send it now?"
     * "Send it now." What is left of Radio's own voice is far less.
     */
    private fun clearVoice(text: String): Boolean =
        voiceTrusted && voiceInTurn >= maxOf(CLEAR_VOICE, CLEAR_VOICE_PER_WORD * OverlapClassifier.wordCount(text))

    private fun isOwnVoice(text: String): Boolean {
        val words = ownVoice.words()
        val said = OverlapClassifier.plain(text)
        if (OverlapClassifier.isPlainStop(said)) return false
        return EchoMatcher.isTtsEcho(text, words) || (said.isNotEmpty() && " $said " in " ${OverlapClassifier.plain(words)} ")
    }

    private companion object {
        const val TAG = "RadioTalkOver"
        const val FRAME_MS = 32

        /** A second back, for a voice that rose slowly. */
        const val KEPT_FRAMES = 30

        // Tuned on S10 recordings with a quiet voice a metre away: see the pull request for #116.
        const val VOICE_FRAMES = 3
        const val VOICE_SUM = 5.6
        const val CLEAR_VOICE_SUM = 5.9
        const val CALM_FRAMES = 30
        const val GAP_FRAMES = 5
        const val BEFORE_FRAMES = 4

        const val QUIET_ROOM = 0.001f

        const val CHECK_FRAMES = 12
        const val CHECK_VOICE = 2
        const val NO_SPEECH_FRAMES = 45
        const val NO_WORDS_FRAMES = 80
        const val LONGEST_FRAMES = 190

        /** Ten seconds: a noise that lasts longer gets another look. */
        const val IGNORE_FRAMES = 312

        const val SURE_WORDS = 3
        const val SURE_VOICE = 5

        // In S10 recordings with the reply at full volume, Radio's own voice alone gave at most 3 such frames in 1.5 s.
        // Somebody speaking quietly a metre away gave 5 for "stop" and 16 or more for a sentence of eight words.
        const val CLEAR_VOICE = 6
        const val CLEAR_VOICE_PER_WORD = 2
    }
}
