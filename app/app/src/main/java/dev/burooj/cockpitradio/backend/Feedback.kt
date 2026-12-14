package dev.burooj.cockpitradio.backend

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

    /** "Radio, that felt off", at [atMs] of the call, with the transcript of the 30 s before it. */
    data class Marker(
        override val recordId: String,
        override val callId: String,
        override val botId: String,
        override val at: String,
        override val settings: Map<String, Any?>,
        val atMs: Long,
        val transcript: List<Line>,
    ) : FeedbackRecord {
        /** [speaker] is `burooj`, `bot` or `hermes`; [botId] is set on a `bot` line only. */
        data class Line(val atMs: Long, val speaker: String, val botId: String?, val text: String)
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
        )
    }
}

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
                JsonObject(mapOf(
                    "turn_id" to JsonPrimitive(turn.turnId),
                    "bot" to JsonPrimitive(turn.botId),
                    "speech_ended_at_ms" to number(turn.speechEndedAtMs),
                    "turn_ended_at_ms" to JsonPrimitive(turn.turnEndedAtMs),
                    "sent_at_ms" to JsonPrimitive(turn.sentAtMs),
                    "first_audio_at_ms" to number(turn.firstAudioAtMs),
                    "end_of_turn_ms" to number(turn.endOfTurnMs),
                    "first_audio_ms" to number(turn.firstAudioMs),
                    "outcome" to JsonPrimitive(turn.outcome),
                ))
            })
        }
        return JsonObject(fields).toString()
    }

    fun kind(record: FeedbackRecord): String = when (record) {
        is FeedbackRecord.Tap -> "tap"
        is FeedbackRecord.Marker -> "marker"
        is FeedbackRecord.Timings -> "timings"
    }

    private fun number(value: Long?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull

    private fun scalar(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> throw IllegalArgumentException("a Feel setting must be a plain value")
    }
}
