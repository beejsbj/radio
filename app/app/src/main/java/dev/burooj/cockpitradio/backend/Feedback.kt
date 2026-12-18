package dev.burooj.cockpitradio.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A record for the backend's feedback intake (T-214; contract: `POST /cockpit/v0/feedback`): how a
 * call felt. Never audio. [recordId] is chosen by the phone and makes a resend harmless. [at] is an
 * ISO 8601 time. [settings] are the call's Feel settings by their contract names ([FeedbackCodec.settings]).
 */
sealed interface FeedbackRecord {
    val recordId: String
    val callId: String
    val botId: String
    val at: String
    val settings: Map<String, Any?>

    /** Burooj's tap after a call: [feltGood] or off. */
    data class Tap(
        override val recordId: String,
        override val callId: String,
        override val botId: String,
        override val at: String,
        override val settings: Map<String, Any?>,
        val feltGood: Boolean,
    ) : FeedbackRecord

    /** "Radio, that felt off", at [atMs] of the call. The base record sends an empty [transcript].
     *  [about] is which turn it was about (T-310); null in a record shaped as T-214 sent it. */
    data class Marker(
        override val recordId: String,
        override val callId: String,
        override val botId: String,
        override val at: String,
        override val settings: Map<String, Any?>,
        val atMs: Long,
        val transcript: List<Line>,
        val about: About? = null,
    ) : FeedbackRecord {
        /** [speaker] is `burooj`, `bot` or `hermes`; [botId] is set on a `bot` line only. */
        data class Line(val atMs: Long, val speaker: String, val botId: String?, val text: String)

        /** The turn a mark is about, or null before any; [during] is `waiting`, `playing` or
         *  `listening`; [mode] `direct` or `live`; [route] and [locked] as in [Timings.Waits]. */
        data class About(val turnId: String?, val during: String, val mode: String, val route: String?, val locked: Boolean?)
    }

    /** A call's turns and how long each took. */
    data class Timings(
        override val recordId: String,
        override val callId: String,
        override val botId: String,
        override val at: String,
        override val settings: Map<String, Any?>,
        val turns: List<Turn>,
    ) : FeedbackRecord {
        data class Turn(
            val turnId: String,
            val botId: String,
            val speechEndedAtMs: Long?,
            val turnEndedAtMs: Long,
            val sentAtMs: Long,
            val firstAudioAtMs: Long?,
            val endOfTurnMs: Long?,
            val firstAudioMs: Long?,
            /** `spoken`, `unspoken`, `no_answer` or `call_ended`. */
            val outcome: String,
            /** What T-310 adds; null in a record shaped as T-214 sent it. */
            val waits: Waits? = null,
        )

        /**
         * A turn's wait as Burooj heard it (T-310; docs/contract/v0.md). Every time is call time, and
         * null when it wasn't observed, with the reason in [missing] (measure to cause, both snake_case).
         * [waitFrom] is what `first_audio_ms` counts from: `speech_end`, or `turn_end` (an estimated start).
         * [route] is where the call's audio went (`bluetooth`, `speaker`, …) and [locked] whether the phone
         * was locked, when the turn's timing was taken; null when the phone couldn't say.
         */
        data class Waits(
            val botStartedAtMs: Long?,
            val botDoneAtMs: Long?,
            val speakAtMs: Long?,
            val waitFrom: String?,
            val cues: List<Cue>,
            val playbackEndedAtMs: Long?,
            /** `finished`, `stopped` (cut short) or `call_ended`. */
            val playbackEnd: String?,
            val stalls: Int?,
            val stallMs: Long?,
            val route: String?,
            val locked: Boolean?,
            val missing: Map<String, String>,
        )

        /** A cue or progress sound asked for while the turn waited, and when it began to sound (null: never said). */
        data class Cue(val cue: String, val askedAtMs: Long, val soundedAtMs: Long?)
    }
}

/** [this] as a T-214 app would have sent it, without what T-310 adds: for an intake that predates T-310. */
fun FeedbackRecord.inT214Shape(): FeedbackRecord = when (this) {
    is FeedbackRecord.Tap -> this
    is FeedbackRecord.Marker -> copy(about = null)
    is FeedbackRecord.Timings -> copy(turns = turns.map { it.copy(waits = null) })
}

/** Whether [this] holds anything T-310 added. */
val FeedbackRecord.hasT310Fields: Boolean
    get() = this is FeedbackRecord.Marker && about != null || this is FeedbackRecord.Timings && turns.any { it.waits != null }

/** The feedback intake's JSON (docs/contract/v0.md, T-214). Kept apart from [ContractCodec]. */
object FeedbackCodec {
    fun encode(record: FeedbackRecord): String {
        val fields = linkedMapOf<String, JsonElement>(
            "kind" to JsonPrimitive(kind(record)),
            "record_id" to JsonPrimitive(record.recordId),
            "call_id" to JsonPrimitive(record.callId),
            "bot" to JsonPrimitive(record.botId),
            "at" to JsonPrimitive(record.at),
            "settings" to JsonObject(record.settings.mapValues { (_, v) -> scalar(v) }),
        )
        when (record) {
            is FeedbackRecord.Tap -> fields["felt"] = JsonPrimitive(if (record.feltGood) "good" else "off")
            is FeedbackRecord.Marker -> {
                fields["at_ms"] = JsonPrimitive(record.atMs)
                record.about?.let { about ->
                    fields["turn_id"] = about.turnId?.let(::JsonPrimitive) ?: JsonNull
                    fields["during"] = JsonPrimitive(about.during)
                    fields["mode"] = JsonPrimitive(about.mode)
                    fields["route"] = about.route?.let(::JsonPrimitive) ?: JsonNull
                    fields["locked"] = about.locked?.let(::JsonPrimitive) ?: JsonNull
                }
                fields["transcript"] = JsonArray(record.transcript.map { line ->
                    JsonObject(mapOf(
                        "at_ms" to JsonPrimitive(line.atMs),
                        "speaker" to JsonPrimitive(line.speaker),
                        "bot" to (line.botId?.let(::JsonPrimitive) ?: JsonNull),
                        "text" to JsonPrimitive(line.text),
                    ))
                })
            }
            is FeedbackRecord.Timings -> fields["turns"] = JsonArray(record.turns.map { turn ->
                JsonObject(linkedMapOf(
                    "turn_id" to JsonPrimitive(turn.turnId),
                    "bot" to JsonPrimitive(turn.botId),
                    "speech_ended_at_ms" to number(turn.speechEndedAtMs),
                    "turn_ended_at_ms" to JsonPrimitive(turn.turnEndedAtMs),
                    "sent_at_ms" to JsonPrimitive(turn.sentAtMs),
                    "first_audio_at_ms" to number(turn.firstAudioAtMs),
                    "end_of_turn_ms" to number(turn.endOfTurnMs),
                    "first_audio_ms" to number(turn.firstAudioMs),
                    "outcome" to JsonPrimitive(turn.outcome),
                ).apply { turn.waits?.let { putAll(waits(it)) } })
            })
        }
        return JsonObject(fields).toString()
    }

    /** A success status alone could be a captive portal, a wrong id, or a truncated receipt. */
    fun receipt(body: String, record: FeedbackRecord, words: Boolean = false): Boolean {
        val response = Json.parseToJsonElement(body) as JsonObject
        require(response["contract"] == JsonPrimitive("v0") &&
            response["stored"] == JsonPrimitive(true) &&
            response["record_id"] == JsonPrimitive(record.recordId) &&
            response["kind"] == JsonPrimitive(kind(record)) &&
            response["duplicate"] in setOf(JsonPrimitive(false), JsonPrimitive(true)) &&
            (!words || response["words_attached"] == JsonPrimitive(true))) { "Unconfirmed Feel receipt" }
        return response["accepts_words"] == JsonPrimitive(true)
    }

    fun encodeWords(marker: FeedbackRecord.Marker): String {
        require(marker.transcript.isNotEmpty())
        val fields = Json.parseToJsonElement(encode(marker)) as JsonObject
        return JsonObject(fields.filterKeys { it in setOf("record_id", "call_id", "at_ms", "transcript") }).toString()
    }

    fun kind(record: FeedbackRecord): String = when (record) {
        is FeedbackRecord.Tap -> "tap"
        is FeedbackRecord.Marker -> "marker"
        is FeedbackRecord.Timings -> "timings"
    }

    private fun number(value: Long?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull

    private fun waits(w: FeedbackRecord.Timings.Waits): Map<String, JsonElement> = linkedMapOf(
        "bot_started_at_ms" to number(w.botStartedAtMs),
        "bot_done_at_ms" to number(w.botDoneAtMs),
        "speak_at_ms" to number(w.speakAtMs),
        "wait_from" to (w.waitFrom?.let(::JsonPrimitive) ?: JsonNull),
        "cues" to JsonArray(w.cues.map { cue ->
            JsonObject(mapOf(
                "cue" to JsonPrimitive(cue.cue),
                "asked_at_ms" to JsonPrimitive(cue.askedAtMs),
                "sounded_at_ms" to number(cue.soundedAtMs),
            ))
        }),
        "playback_ended_at_ms" to number(w.playbackEndedAtMs),
        "playback_end" to (w.playbackEnd?.let(::JsonPrimitive) ?: JsonNull),
        "stalls" to (w.stalls?.let(::JsonPrimitive) ?: JsonNull),
        "stall_ms" to number(w.stallMs),
        "route" to (w.route?.let(::JsonPrimitive) ?: JsonNull),
        "locked" to (w.locked?.let(::JsonPrimitive) ?: JsonNull),
        "missing" to JsonObject(w.missing.mapValues { JsonPrimitive(it.value) }),
    )

    private fun scalar(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> throw IllegalArgumentException("a Feel setting must be a plain value")
    }
}
