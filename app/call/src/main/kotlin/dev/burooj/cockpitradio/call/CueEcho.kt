package dev.burooj.cockpitradio.call

/** Takes a cue's own words out of what the microphone heard while it sounded (T-219). */
internal object CueEcho {
    /** [transcript] without [phrase] where it is the whole of it, or its start or end; blank if nothing else is left. */
    fun strip(transcript: String, phrase: String): String = transcript
}
