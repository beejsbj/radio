package dev.burooj.cockpitradio.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/**
 * What the feedback outbox keeps on disk (T-394): metadata only, never words. A [FeedbackRecord] is
 * stored in the intake's own wire shape ([FeedbackCodec]) and read back by an allowlist: every field is
 * an id of a known shape, a number, a boolean, an ISO time, or one of the contract's fixed names, and a
 * key nobody listed is refused. A record that fails it is never stored, and an entry that fails it on
 * the way back is dropped, so nothing outside the allowlist can sit at rest, whatever put it there.
 * Pure: no files, no Android.
 */
object FeedbackQueueCodec {
    /** The entry format's version; an entry of another version is unreadable here and dropped. */
    const val VERSION = 1

    /** An entry file larger than this is not one of ours. A record is capped at 64 KiB by the intake. */
    const val MAX_ENTRY_BYTES = 128 * 1024

    const val MAX_TURNS = 500
    const val MAX_CUES = 32

    /** A record id is also a file name, so its alphabet has no dot, slash or space. */
    private val FILE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

    /** Call, bot and turn ids. */
    private val ID = Regex("[A-Za-z0-9_.:-]{1,128}")

    private val DURING = setOf("waiting", "playing", "listening")
    private val MODES = setOf("direct", "live")
    private val ROUTES = setOf("bluetooth", "wired", "speaker", "earpiece", "hearing_aid", "other")
    private val OUTCOMES = setOf("spoken", "unspoken", "no_answer", "call_ended")
    private val WAIT_FROM = setOf("speech_end", "turn_end")
    private val PLAYBACK_END = setOf("finished", "stopped", "call_ended")
    // Include the Direct aside guard's two prompts so a guarded turn keeps its T-310 timings.
    private val CUES = setOf(
        "heard_you", "working", "done", "switching", "needs_yes_or_no", "switched_to_direct", "no_signal",
        "who_for", "repeat_request", "delivery_uncertain",
    )
    private val MEASURES = setOf("speech_end", "bot_start", "bot_done", "speak", "answer", "playback_end", "stalls")
    private val CAUSES = setOf("not_reported", "no_answer", "unspoken", "call_ended")

    private val COMMON = setOf("kind", "record_id", "call_id", "bot", "at", "settings")
    private val ABOUT = setOf("turn_id", "during", "mode", "route", "locked")
    private val TURN = setOf(
        "turn_id", "bot", "speech_ended_at_ms", "turn_ended_at_ms", "sent_at_ms", "first_audio_at_ms",
        "end_of_turn_ms", "first_audio_ms", "outcome",
    )
    private val WAITS = setOf(
        "bot_started_at_ms", "bot_done_at_ms", "speak_at_ms", "wait_from", "cues", "playback_ended_at_ms",
        "playback_end", "stalls", "stall_ms", "route", "locked", "missing",
    )

    /** What one file in the outbox's directory holds. */
    sealed interface Stored {
        val recordId: String

        /** A record still to send, queued at [queuedAtMs] (wall clock). [legacyShape]: the intake refused its
         *  T-310 fields once, so it is sent as T-214 shaped it. */
        data class Pending(val record: FeedbackRecord, val queuedAtMs: Long, val legacyShape: Boolean) : Stored {
            override val recordId get() = record.recordId
        }

        /** What is left of a marker or tap once it was sent or given up on: no metadata, no words. [kind] is
         *  `marker` or `tap`; [received]: the intake kept it. */
        data class Settled(
            override val recordId: String,
            val kind: String,
            val received: Boolean,
            val queuedAtMs: Long,
            val settledAtMs: Long,
        ) : Stored
    }

    /**
     * [record] as the outbox may keep it, or null when it may not be kept: a marker with any transcript
     * line, or a field outside the allowlist. The copy is what the wire carries, so what is stored, and
     * what is sent, is exactly this.
     */
    fun accept(record: FeedbackRecord): FeedbackRecord? {
        if (record is FeedbackRecord.Marker && record.transcript.isNotEmpty()) return null
        return try {
            readRecord(Json.parseToJsonElement(FeedbackCodec.encode(record)) as JsonObject)
        } catch (e: Exception) {
            null
        }
    }

    fun encode(entry: Stored): String = when (entry) {
        is Stored.Pending -> JsonObject(linkedMapOf<String, JsonElement>(
            "v" to JsonPrimitive(VERSION),
            "state" to JsonPrimitive("pending"),
            "queued_at" to JsonPrimitive(entry.queuedAtMs),
            "legacy" to JsonPrimitive(entry.legacyShape),
            // A marker's `transcript` key is left out: no transcript at rest, not even an empty one.
            "record" to JsonObject((Json.parseToJsonElement(FeedbackCodec.encode(entry.record)) as JsonObject).filterKeys { it != "transcript" }),
        )).toString()
        is Stored.Settled -> {
            require(entry.kind == "marker" || entry.kind == "tap") { "only a marker or a tap leaves a status" }
            JsonObject(linkedMapOf<String, JsonElement>(
                "v" to JsonPrimitive(VERSION),
                "state" to JsonPrimitive(if (entry.received) "received" else "failed"),
                "kind" to JsonPrimitive(entry.kind),
                "record_id" to JsonPrimitive(entry.recordId),
                "queued_at" to JsonPrimitive(entry.queuedAtMs),
                "settled_at" to JsonPrimitive(entry.settledAtMs),
            )).toString()
        }
    }

    /** The entry [text] holds, or null when it is damaged, from another version, or outside the allowlist. */
    fun decode(text: String): Stored? = try {
        val o = Json.parseToJsonElement(text) as JsonObject
        require(o.long("v") == VERSION.toLong())
        when (val state = o.str("state")) {
            "pending" -> {
                o.checkKeys(setOf("v", "state", "queued_at", "legacy", "record"))
                Stored.Pending(readRecord(o.obj("record")), o.long("queued_at"), o.bool("legacy"))
            }
            "received", "failed" -> {
                o.checkKeys(setOf("v", "state", "kind", "record_id", "queued_at", "settled_at"))
                val kind = o.oneOf("kind", setOf("marker", "tap"))
                Stored.Settled(o.fileId("record_id"), kind, state == "received", o.long("queued_at"), o.long("settled_at"))
            }
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    // --- the allowlist: one reader per field, each failing the whole entry ---

    private fun readRecord(o: JsonObject): FeedbackRecord {
        val id = o.fileId("record_id")
        val call = o.id("call_id")
        val bot = o.id("bot")
        val at = o.instant("at")
        val settings = readSettings(o.obj("settings"))
        return when (o.str("kind")) {
            "tap" -> {
                o.checkKeys(COMMON + "felt")
                FeedbackRecord.Tap(id, call, bot, at, settings, feltGood = o.oneOf("felt", setOf("good", "off")) == "good")
            }
            "marker" -> {
                val about = "during" in o
                o.checkKeys(COMMON + setOf("at_ms", "transcript") + if (about) ABOUT else emptySet<String>())
                require(o["transcript"]?.let { (it as JsonArray).isEmpty() } ?: true) { "a stored marker has no transcript" }
                FeedbackRecord.Marker(
                    id, call, bot, at, settings,
                    atMs = o.long("at_ms"),
                    transcript = emptyList(),
                    about = if (!about) null else FeedbackRecord.Marker.About(
                        turnId = o.idOrNull("turn_id"),
                        during = o.oneOf("during", DURING),
                        mode = o.oneOf("mode", MODES),
                        route = o.oneOfOrNull("route", ROUTES),
                        locked = o.boolOrNull("locked"),
                    ),
                )
            }
            "timings" -> {
                o.checkKeys(COMMON + "turns")
                val turns = o.arr("turns")
                require(turns.size <= MAX_TURNS)
                FeedbackRecord.Timings(id, call, bot, at, settings, turns.map { readTurn(it as JsonObject) })
            }
            else -> throw IllegalArgumentException("not a feedback kind")
        }
    }

    private fun readTurn(o: JsonObject): FeedbackRecord.Timings.Turn {
        val waits = "cues" in o
        o.checkKeys(TURN + if (waits) WAITS else emptySet<String>())
        return FeedbackRecord.Timings.Turn(
            turnId = o.id("turn_id"),
            botId = o.id("bot"),
            speechEndedAtMs = o.longOrNull("speech_ended_at_ms"),
            turnEndedAtMs = o.long("turn_ended_at_ms"),
            sentAtMs = o.long("sent_at_ms"),
            firstAudioAtMs = o.longOrNull("first_audio_at_ms"),
            endOfTurnMs = o.longOrNull("end_of_turn_ms"),
            firstAudioMs = o.longOrNull("first_audio_ms"),
            outcome = o.oneOf("outcome", OUTCOMES),
            waits = if (!waits) null else FeedbackRecord.Timings.Waits(
                botStartedAtMs = o.longOrNull("bot_started_at_ms"),
                botDoneAtMs = o.longOrNull("bot_done_at_ms"),
                speakAtMs = o.longOrNull("speak_at_ms"),
                waitFrom = o.oneOfOrNull("wait_from", WAIT_FROM),
                cues = o.arr("cues").also { require(it.size <= MAX_CUES) }.map { readCue(it as JsonObject) },
                playbackEndedAtMs = o.longOrNull("playback_ended_at_ms"),
                playbackEnd = o.oneOfOrNull("playback_end", PLAYBACK_END),
                stalls = o.longOrNull("stalls")?.also { require(it in 0..Int.MAX_VALUE) }?.toInt(),
                stallMs = o.longOrNull("stall_ms"),
                route = o.oneOfOrNull("route", ROUTES),
                locked = o.boolOrNull("locked"),
                missing = o.obj("missing").let { missing ->
                    missing.checkKeys(MEASURES)
                    missing.keys.associateWith { measure -> missing.oneOf(measure, CAUSES) }
                },
            ),
        )
    }

    private fun readCue(o: JsonObject): FeedbackRecord.Timings.Cue {
        o.checkKeys(setOf("cue", "asked_at_ms", "sounded_at_ms"))
        return FeedbackRecord.Timings.Cue(o.oneOf("cue", CUES), o.long("asked_at_ms"), o.longOrNull("sounded_at_ms"))
    }

    // Match feelSettingsForFeedback. Never treat an arbitrary short word as a setting.
    private fun readSettings(o: JsonObject): Map<String, Any?> = o.keys.associateWith { key ->
        when (key) {
            "hands_free" -> o.bool(key)
            "pause_ms", "turn_model_max_pause_ms", "hold_on_max_ms" -> o.long(key)
            "end_of_turn" -> o.oneOf(key, setOf("pause", "turn_model"))
            "voice_engine" -> o.oneOf(key, setOf("supertonic", "kokoro"))
            "barge_in" -> o.oneOf(key, setOf("duck_then_judge", "stop_at_once", "off"))
            "admission" -> o.oneOf(key, setOf("isolated", "fast"))
            "without_judge" -> o.oneOf(key, setOf("open", "name_only", "name_while_busy"))
            else -> throw IllegalArgumentException("unknown Feel setting")
        }
    }

    private fun JsonObject.checkKeys(allowed: Set<String>) = require(keys.all { it in allowed }) { "a key outside the allowlist" }

    private fun JsonObject.value(key: String): JsonElement = this[key] ?: throw IllegalArgumentException("missing $key")

    private fun JsonObject.obj(key: String) = value(key) as JsonObject

    private fun JsonObject.arr(key: String) = value(key) as JsonArray

    private fun JsonObject.str(key: String): String =
        (value(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("$key is not text")

    private fun JsonObject.long(key: String): Long =
        (value(key) as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.longOrNull
            ?: throw IllegalArgumentException("$key is not a whole number")

    private fun JsonObject.longOrNull(key: String): Long? = if (value(key) is JsonNull) null else long(key)

    private fun JsonObject.bool(key: String): Boolean =
        (value(key) as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull
            ?: throw IllegalArgumentException("$key is not a boolean")

    private fun JsonObject.boolOrNull(key: String): Boolean? = if (value(key) is JsonNull) null else bool(key)

    private fun JsonObject.fileId(key: String) = str(key).also { require(FILE_ID.matches(it)) { "$key is not an id" } }

    private fun JsonObject.id(key: String) = str(key).also { require(ID.matches(it)) { "$key is not an id" } }

    private fun JsonObject.idOrNull(key: String): String? = if (value(key) is JsonNull) null else id(key)

    private fun JsonObject.oneOf(key: String, names: Set<String>) = str(key).also { require(it in names) { "$key is not a known name" } }

    private fun JsonObject.oneOfOrNull(key: String, names: Set<String>): String? = if (value(key) is JsonNull) null else oneOf(key, names)

    private fun JsonObject.instant(key: String): String = str(key).also {
        require(it.length <= 40)
        Instant.parse(it)
    }
}
