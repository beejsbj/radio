// Adapted from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   packages/shared/src/orchestrationTimingCopy.ts (formatDuration)
//   apps/mobile/src/features/threads/ThreadFeed.tsx (the run fold's "Working for" and "Worked for", lines 2007-2110)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.feed

import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.ui.BotPresence
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.roundToLong

/**
 * The conversation as the feed draws it (T-269 wave 2): the stored messages, with each run of a turn's
 * tools folded into one [WorkLog] row. Pure, so it can be tested without a screen.
 */
sealed interface FeedRow {
    /** Stable for as long as the row is on screen: the list keys its items by it. */
    val key: String
}

/** One message, drawn as it always was. */
data class MessageRow(val message: ChatMessage) : FeedRow {
    override val key: String get() = message.id
}

/** Where one tool the bot used stands. Contract v0 says only that a tool started and ended, so a step fails only with its turn. */
enum class StepState { Running, Done, Failed }

/** One tool the bot used, in the work log. */
data class WorkStep(val id: String, val label: String, val state: StepState, val at: Instant?)

/**
 * A run of tools the bot used in one turn, folded into one row: "Working for 12s" while any of them runs,
 * then "Worked for 3m 12s". [endedAt] is when what came after the tools arrived (the reply, or the turn's
 * failure), or null when nothing has yet.
 */
data class WorkLog(val steps: List<WorkStep>, val startedAt: Instant?, val endedAt: Instant?) : FeedRow {
    override val key: String get() = "work:${steps.first().id}"
    val running: Boolean get() = steps.any { it.state == StepState.Running }
    val failed: Boolean get() = steps.any { it.state == StepState.Failed }
}

/** The notice the store adds when a turn fails (ConversationStore, Transcript). */
internal const val TURN_FAILED = "The turn failed."

/** [messages] as feed rows: consecutive tools of one turn fold into a [WorkLog]; everything else is a [MessageRow]. */
fun feedRows(messages: List<ChatMessage>): List<FeedRow> {
    val rows = ArrayList<FeedRow>(messages.size)
    var i = 0
    while (i < messages.size) {
        val first = messages[i]
        if (first.kind != MessageKind.Tool) {
            rows += MessageRow(first)
            i++
            continue
        }
        var end = i + 1
        while (end < messages.size && messages[end].kind == MessageKind.Tool && sameTurn(first, messages[end])) end++
        val next = messages.getOrNull(end)
        val failedTurn = next != null && next.author == Author.Notice && next.text == TURN_FAILED
        val steps = (i until end).map { k ->
            val tool = messages[k]
            WorkStep(
                id = tool.id,
                label = tool.text,
                state = when {
                    tool.streaming -> StepState.Running
                    failedTurn && k == end - 1 -> StepState.Failed
                    else -> StepState.Done
                },
                at = instantOf(tool.at),
            )
        }
        // What came after the tools in the same turn ends the work. Burooj's own next message doesn't: that may be hours later.
        val ended = next?.takeIf { it.author != Author.Burooj }?.let { instantOf(it.at) }
        rows += WorkLog(steps, steps.first().at, ended ?: steps.last().at.takeIf { steps.none { it.state == StepState.Running } })
        i = end
    }
    return rows
}

private fun sameTurn(a: ChatMessage, b: ChatMessage) = a.turnId == null || b.turnId == null || a.turnId == b.turnId

/** An ISO-8601 time as the store keeps it, or null when it is missing or unreadable. */
fun instantOf(at: String): Instant? {
    if (at.isBlank()) return null
    return runCatching { Instant.parse(at) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(at).toInstant() }.getOrNull()
}

/** The fold's words: "Working for 12s" while the tools run, "Worked for 3m 12s" once they're done. */
fun workTitle(log: WorkLog, now: Instant): String {
    val start = log.startedAt
    if (log.running) {
        val seconds = if (start == null) 0 else ((now.toEpochMilli() - start.toEpochMilli()) / 1_000).coerceAtLeast(0)
        return "Working for ${if (seconds > 0) formatDuration(seconds * 1_000) else "0s"}"
    }
    val end = log.endedAt
    val ms = if (start != null && end != null) end.toEpochMilli() - start.toEpochMilli() else -1
    // Under a second, or times that disagree (the phone's clock against the backend's), say no number.
    return if (ms >= 1_000) "Worked for ${formatDuration(ms)}" else "Worked"
}

/** How many steps, for the fold's trailing note. */
fun stepCount(log: WorkLog): String = if (log.steps.size == 1) "1 step" else "${log.steps.size} steps"

/** T3 Code's duration copy: "850ms", "4.2s", "42s", "3m 12s", "1h 2m 3s". */
fun formatDuration(durationMs: Long): String {
    if (durationMs < 0) return "0ms"
    if (durationMs < 1_000) return "${maxOf(1, durationMs)}ms"
    if (durationMs < 10_000) {
        val tenths = (durationMs / 100.0).roundToLong()
        return if (tenths % 10 == 0L) "${tenths / 10}s" else "${tenths / 10}.${tenths % 10}s"
    }
    val totalSeconds = (durationMs / 1_000.0).roundToLong()
    // Choose the unit after rounding so 59.5 seconds never reads "60s".
    if (totalSeconds < 60) return "${totalSeconds}s"
    val hours = totalSeconds / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    if (hours == 0L) return "${minutes}m ${seconds}s"
    if (minutes > 0) return "${hours}h ${minutes}m ${seconds}s"
    return if (seconds > 0) "${hours}h ${seconds}s" else "${hours}h"
}

/**
 * A step's words on their own. Hermes Agent writes a tool's label to follow the bot's name ("is running
 * kubectl get pods…"); a step reads "Running kubectl get pods", and keeps its trailing "…" only while it runs.
 */
fun stepTitle(step: WorkStep): String {
    var text = step.label.trim()
    if (text.startsWith("is ", ignoreCase = true)) text = text.substring(3).trimStart()
    if (step.state != StepState.Running) text = text.removeSuffix("…").removeSuffix("...").trimEnd()
    return text.replaceFirstChar { it.uppercaseChar() }
}

/**
 * What the activity row says while the bot works (OpenBot idea 1, from the clean-room description): the face's
 * presence (builder C's [BotPresence]: Thinking, Working, Replying or Waiting here) and one live line.
 */
data class Activity(val mood: BotPresence, val line: String)

/**
 * The living activity row's state, or null when the bot isn't working. Waiting on Burooj wins (an open
 * approval or question), then a reply that is streaming, then the tool running now, then plain thinking.
 */
fun activityOf(messages: List<ChatMessage>, working: Boolean, botName: String): Activity? {
    val last = messages.lastOrNull()
    val runningTool = messages.lastOrNull { it.kind == MessageKind.Tool && it.streaming }
    val replying = last != null && last.author == Author.Bot && last.kind != MessageKind.Tool && last.streaming
    if (!working && runningTool == null && !replying) return null
    val open = messages.lastOrNull { (it.kind == MessageKind.Approval || it.kind == MessageKind.Question) && it.card?.state == CardState.Open }
    return when {
        open?.kind == MessageKind.Approval -> Activity(BotPresence.Waiting, "Waiting for your approval")
        open?.kind == MessageKind.Question -> Activity(BotPresence.Waiting, "Waiting for your answer")
        replying -> Activity(BotPresence.Replying, "$botName is replying…")
        runningTool != null -> Activity(BotPresence.Working, "$botName ${runningTool.text.trim().take(MAX_LINE)}")
        else -> Activity(BotPresence.Thinking, "$botName is thinking…")
    }
}

/** The live line is cut here, as the description's 400 characters. */
private const val MAX_LINE = 400
