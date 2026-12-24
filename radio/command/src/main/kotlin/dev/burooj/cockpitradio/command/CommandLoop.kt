package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** How a job on the screen ended. Every message is written for him, to be shown or spoken as it is. */
sealed interface LoopOutcome {
    data class Done(
        val message: String,
        /** He should hear it: it isn't quite what he asked for. */
        val worthSaying: Boolean = false,
    ) : LoopOutcome

    data class Typed(
        val text: String,
    ) : LoopOutcome

    data class Stuck(
        val message: String,
    ) : LoopOutcome

    data object Cancelled : LoopOutcome
}

/**
 * One job on the screen.
 *
 * @property goal what he said, unchanged. Messages quote it, so he can tell when he was misheard.
 * @property dictation the words to type, when that is the job.
 * @property app the app it is about, already in front.
 */
data class ScreenJob(
    val goal: String,
    val dictation: Dictation? = null,
    val app: InstalledApp? = null,
)

/**
 * Looks at the screen, asks which control to tap, taps it and looks again, until the page he asked for is there.
 *
 * The model only says which control on the page fits, or that none does. What to do then is decided here: look further
 * down, then go back out of a wrong page, then say it couldn't be found.
 *
 * Grew from `jev-android`'s `JevAgent.kt` and `jev-android-super`'s `AgentLoop.kt`.
 */
class CommandLoop(
    private val tools: PhoneTools,
    private val questions: Questions,
    private val providers: ProviderChain,
    private val touchArbiter: TouchArbiter,
    private val configProvider: () -> CommandConfig,
    private val nameOf: (packageId: String) -> String? = { null },
    private val onProgress: (String) -> Unit = {},
    private val onToolCall: (ToolCall, ToolResult) -> Unit = { _, _ -> },
    private val onActiveCall: (String?) -> Unit = {},
    /** Whether the phone tools ask by themselves before tapping a button with this label. */
    private val phoneAsks: (String) -> Boolean = { false },
) {
    private sealed interface Turn {
        data class End(
            val outcome: LoopOutcome,
        ) : Turn

        /** The time he takes to answer doesn't count as the job's. */
        class Ask(
            val text: String,
            val options: List<Option>,
            val then: suspend (Answer) -> Turn,
        ) : Turn
    }

    suspend fun run(job: ScreenJob): LoopOutcome {
        val walk = Walk(job, configProvider())
        var next: suspend () -> Turn = { walk.goOn() }
        while (true) {
            val turn = withTimeoutOrNull(configProvider().timeoutMs) { next() } ?: return LoopOutcome.Stuck(walk.sorry("I ran out of time"))
            when (turn) {
                is Turn.End -> return turn.outcome
                is Turn.Ask -> {
                    val answer = questions.ask(turn.text, turn.options, freeText = false)
                    next = { turn.then(answer) }
                }
            }
        }
    }

    private inner class Walk(
        private val job: ScreenJob,
        private val cfg: CommandConfig,
    ) {
        private val tapped = mutableListOf<String>()
        private val tried = mutableSetOf<String>()
        private var steps = 0
        private var scrolls = 0
        private var backs = 0
        private var atBottom = false
        private var typeInto: ScreenElement? = null
        private val goalWords = normalizeLabel(job.goal).split(' ').toSet()
        private var where: String? = job.app?.name

        suspend fun goOn(): Turn {
            while (steps < cfg.maxSteps) {
                currentCoroutineContext().ensureActive()
                steps++
                val screen =
                    look() ?: return stuck("I couldn't read the screen. Check that Accessibility is turned on for Radio.")
                where = nameOf(screen.packageName) ?: job.app?.name?.takeIf { screen.packageName == job.app.packageId }
                if (job.dictation != null) typeOn(screen, job.dictation)?.let { return it }
                step(screen)?.let { return it }
            }
            return stuck(sorry("I kept looking and got nowhere"))
        }

        /** Null means look again. */
        private suspend fun step(screen: ScreenSnapshot): Turn? {
            val controls = Controls.on(screen).filter { it.title !in tried && !isBesideThePoint(it) }
            val decision =
                providers.decideStep(
                    StepRequest(
                        goal = job.goal,
                        snapshot = screen,
                        controls = controls,
                        tapped = tapped.toList(),
                        appName = where.orEmpty(),
                        needsField = job.dictation != null,
                    ),
                )
            currentCoroutineContext().ensureActive()
            if (decision.promptInjection) return stuck("I stopped, because something on this screen is trying to give me orders.")
            return when (decision.action) {
                StepAction.DONE -> Turn.End(LoopOutcome.Done(tapped.lastOrNull()?.let { "Tapped $it." } ?: "That's on the screen now."))
                StepAction.NOT_HERE -> lookElsewhere(screen, decision.there)
                StepAction.CLICK_NODE -> {
                    val control = controls.firstOrNull { it.element.id == decision.targetNodeId }
                    if (control == null) lookElsewhere(screen, decision.there) else askThenTap(screen, control, decision.isRisky)
                }
                StepAction.ASK -> {
                    val those = decision.candidates.mapNotNull { id -> controls.firstOrNull { it.element.id == id } }.distinctBy { it.title }
                    when (those.size) {
                        0 -> lookElsewhere(screen, decision.there)
                        1 -> askThenTap(screen, those.single(), decision.isRisky)
                        else ->
                            Turn.Ask("Did you mean ${those.joinToString(" or ") { it.title }}?", those.map { Option(it.element.id, it.title) }) { answer ->
                                val picked = those.firstOrNull { answer == Answer.Picked(it.element.id) }
                                if (picked == null) Turn.End(LoopOutcome.Cancelled) else askThenTap(screen, picked, decision.isRisky) ?: goOn()
                            }
                    }
                }
            }
        }

        private suspend fun askThenTap(
            screen: ScreenSnapshot,
            control: Control,
            risky: Boolean,
        ): Turn? {
            val question =
                when {
                    // Accessibility says that there is a switch, but not which way it is. Tapping one that is already right undoes it
                    control.isSwitch -> "I can't see whether ${control.title} is on or off. Shall I tap it?"
                    risky && !phoneAsks(control.title) -> "Tap “${control.title}”${where?.let { " in $it" }.orEmpty()}?"
                    else -> return tap(screen, control)
                }
            return Turn.Ask(question, listOf(Option.YES, Option.NO)) { answer ->
                if (answer != Answer.Picked(Option.YES.id)) {
                    Turn.End(LoopOutcome.Done("Okay, I didn't tap ${control.title}."))
                } else {
                    val end = tap(screen, control)
                    // Nothing on the screen says that a switch went over, so looking for it would only tap it back
                    end ?: if (control.isSwitch) Turn.End(LoopOutcome.Done("Tapped ${control.title}.")) else goOn()
                }
            }
        }

        private suspend fun tap(
            screen: ScreenSnapshot,
            control: Control,
        ): Turn? {
            onProgress("Tapping ${control.title}")
            val res = act("click_node", buildJsonObject { put("node_id", control.element.id) })
            when (res) {
                is ToolResult.Cancelled -> return Turn.End(LoopOutcome.Cancelled)
                is ToolResult.Declined -> return Turn.End(LoopOutcome.Done("Okay, I didn't tap ${control.title}."))
                is ToolResult.Failed -> {
                    tried += control.title
                    return null
                }
                is ToolResult.Done -> Unit
            }
            tapped += control.title
            if (settle(screen) != null) newPage() else tried += control.title
            return null
        }

        private suspend fun lookElsewhere(
            screen: ScreenSnapshot,
            there: Double,
        ): Turn? {
            val canScroll = !atBottom && scrolls < MOST_SCROLLS && screen.elements.any { it.scrollable && it.onScreen }
            if (canScroll) {
                onProgress("Looking further down")
                scrolls++
                val res = act("scroll", DOWN, gesture = true)
                if (res is ToolResult.Cancelled) return Turn.End(LoopOutcome.Cancelled)
                val below = if (res is ToolResult.Done) settle(screen) else null
                atBottom = below == null || Controls.on(below).map { it.label } == Controls.on(screen).map { it.label }
                return null
            }
            if (there >= CLOSE && tapped.isNotEmpty()) {
                return Turn.End(LoopOutcome.Done("This is the closest I found: ${tapped.last()}.", worthSaying = true))
            }
            // Out of a wrong turn, or off the page this app happened to be on
            val canGoBack = backs < MOST_BACKS && (tapped.isNotEmpty() || job.app != null && Controls.on(screen).any(::isUp))
            if (!canGoBack) return stuck(sorry("I couldn't find that"))
            onProgress("Going back")
            backs++
            if (act("press_back", buildJsonObject {}) is ToolResult.Cancelled) return Turn.End(LoopOutcome.Cancelled)
            settle(screen)
            val wrong = tapped.removeLastOrNull()
            newPage()
            wrong?.let { tried += it }
            if (look()?.packageName != screen.packageName) return stuck(sorry("I couldn't find that"))
            return null
        }

        private suspend fun typeOn(
            screen: ScreenSnapshot,
            dictation: Dictation,
        ): Turn? {
            val fields = Fields.on(screen)
            val typed = dictation.on(fields)
            typeInto?.let { chosen -> fields.firstOrNull { it.id == chosen.id }?.let { return type(it, typed.text) } }
            return when (val pick = Fields.pick(fields, typed.field)) {
                is Fields.Pick.One -> type(pick.field, typed.text)
                is Fields.Pick.Unclear -> whichField(pick, typed)
                Fields.Pick.None ->
                    if (tapped.size >= MOST_TAPS_TO_A_FIELD) stuck("I couldn't find anywhere to type that, so I haven't typed it.") else null
            }
        }

        private fun whichField(
            pick: Fields.Pick.Unclear,
            typed: TypedWords,
        ): Turn {
            val shown = pick.fields.take(MOST_CHOICES)
            val names = Fields.names(shown)
            val missing = if (!pick.named && typed.field != null) "I can't see a field called ${typed.field}. " else ""
            val single = shown.singleOrNull()
            val question =
                if (single != null) "${missing}Shall I type it into ${names.single()}?" else "${missing}Which field: ${names.joinToString(" or ")}?"
            val options = if (single != null) listOf(Option.YES, Option.NO) else shown.mapIndexed { at, field -> Option(field.id, names[at]) }
            return Turn.Ask(question, options) { answer ->
                val field = if (single != null) single.takeIf { answer == Answer.Picked(Option.YES.id) } else shown.firstOrNull { answer == Answer.Picked(it.id) }
                typeInto = field
                if (field == null) Turn.End(LoopOutcome.Done("Okay, I didn't type anything.")) else type(field, typed.text)
            }
        }

        private suspend fun type(
            field: ScreenElement,
            text: String,
        ): Turn {
            onProgress("Typing")
            if (act("click_node", buildJsonObject { put("node_id", field.id) }) is ToolResult.Cancelled) return Turn.End(LoopOutcome.Cancelled)
            val args =
                buildJsonObject {
                    put("node_id", field.id)
                    put("text", text)
                }
            return when (act("type_append_text", args)) {
                is ToolResult.Done -> Turn.End(LoopOutcome.Typed(text))
                is ToolResult.Cancelled -> Turn.End(LoopOutcome.Cancelled)
                is ToolResult.Declined -> Turn.End(LoopOutcome.Done("Okay, I didn't type it."))
                is ToolResult.Failed -> stuck("I couldn't type into that field.")
            }
        }

        /** An app's own search box needs typing, and "back" is the loop's own work, unless he asked for them. */
        private fun isBesideThePoint(control: Control) = (isUp(control) && "back" !in goalWords) || (isSearch(control) && job.dictation == null && "search" !in goalWords)

        private fun newPage() {
            tried.clear()
            scrolls = 0
            atBottom = false
        }

        private fun stuck(message: String) = Turn.End(LoopOutcome.Stuck(message))

        /** What went wrong, where, and what was heard, because that is often what went wrong. */
        fun sorry(what: String): String = "$what${where?.let { " in $it" }.orEmpty()}. I heard “${job.goal.trim()}”."
    }

    /** The screen now, or null when it can't be read. */
    suspend fun look(): ScreenSnapshot? {
        val call = ToolCall("cmd-obs-${UUID.randomUUID().toString().take(8)}", "get_screen_state", buildJsonObject {})
        onActiveCall(call.callId)
        val res =
            try {
                tools.result(call)
            } catch (e: CancellationException) {
                tools.cancel(call.callId)
                throw e
            } finally {
                onActiveCall(null)
            }
        return (res as? ToolResult.Done)?.let { ScreenParser.parse(it.text) }
    }

    /** Waits for the page to change from [before], and then for it to come to rest. Null when it stays as it was. */
    private suspend fun settle(before: ScreenSnapshot): ScreenSnapshot? {
        val budget = configProvider().settleTimeoutMs
        var waited = 0L
        var last = before
        var changed = false
        while (waited < budget) {
            val pause = minOf(LOOK_EVERY_MS, budget - waited)
            delay(pause)
            waited += pause
            val now = look() ?: continue
            if (changed && now.samePage(last)) break
            changed = changed || !now.samePage(before)
            last = now
        }
        touchArbiter.actionSettled()
        return last.takeIf { changed }
    }

    private suspend fun act(
        name: String,
        args: JsonObject,
        gesture: Boolean = false,
    ): ToolResult {
        val call = ToolCall("cmd-${UUID.randomUUID().toString().take(8)}", name, args)
        onActiveCall(call.callId)
        touchArbiter.actionStarted(gesture)
        val res =
            try {
                tools.result(call)
            } catch (e: CancellationException) {
                tools.cancel(call.callId)
                throw e
            } finally {
                touchArbiter.actionEnded(gesture, TouchArbiter.HOLD_MS)
                onActiveCall(null)
            }
        onToolCall(call, res)
        return res
    }

    private companion object {
        const val LOOK_EVERY_MS = 250L
        const val MOST_SCROLLS = 10
        const val MOST_BACKS = 3
        const val MOST_CHOICES = 4
        const val MOST_TAPS_TO_A_FIELD = 2

        /** From here a page is worth showing him when nothing better was found. */
        const val CLOSE = 0.3
        val DOWN =
            buildJsonObject {
                put("direction", "down")
                put("amount", "large")
            }
        val UP = setOf("navigate up", "back", "go back")

        fun isUp(control: Control) = normalizeLabel(control.title) in UP

        fun isSearch(control: Control) = normalizeLabel(control.title).let { it == "search" || it.startsWith("search ") }
    }
}
