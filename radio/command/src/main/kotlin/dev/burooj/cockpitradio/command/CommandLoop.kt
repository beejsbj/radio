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
 * down, then from the top, then go back out of a wrong page, then say it couldn't be found.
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
    /** Brings an app to the front. False when it didn't come. */
    private val bringUp: suspend (InstalledApp) -> Boolean = { false },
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
            val turn =
                try {
                    withTimeoutOrNull(configProvider().timeoutMs) { next() } ?: return LoopOutcome.Stuck(walk.sorry("I ran out of time"))
                } catch (_: CallStopped) {
                    return LoopOutcome.Cancelled
                }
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

        /** The taps that opened a page. The last one is the page on the screen. */
        private val path = mutableListOf<String>()

        /** The apps this job has been in. Going back to one of them is still on the way. */
        private val apps = mutableSetOf<String>()
        private val tried = mutableSetOf<String>()
        private var steps = 0
        private var scrolls = 0
        private var backs = 0
        private var atBottom = false

        /** An app opens where he last left it, so only a page that was tapped open is known to start at its top. */
        private var fromTop = false
        private var arrivedAt: List<String>? = null
        private val goalWords = normalizeLabel(job.goal).split(' ').toSet()
        private var where: String? = job.app?.name

        /** What a model is told. The words to type stay on the phone. */
        private val lookingFor =
            job.dictation?.let { "find a text field to type in${it.on().field?.let { name -> ", called $name" }.orEmpty()}" } ?: job.goal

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
            apps += screen.packageName
            if (arrivedAt == null) arrivedAt = labels(screen)
            val controls = Controls.on(screen).filter { it.title !in tried && !isBesideThePoint(it) }
            val decision =
                providers.decideStep(
                    StepRequest(
                        goal = lookingFor,
                        snapshot = screen,
                        controls = controls,
                        tapped = tapped.toList(),
                        opened = path.lastOrNull() == tapped.lastOrNull(),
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
                                if (picked == null) {
                                    Turn.End(LoopOutcome.Cancelled)
                                } else {
                                    ifStillThere(screen, picked) { now, same -> askThenTap(now, same, decision.isRisky) ?: goOn() }
                                }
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
                    (risky || OnDeviceRulesProvider.isRiskyLabel(control.title)) && !phoneWillAsk(control) -> "Tap “${control.title}”${where?.let { " in $it" }.orEmpty()}?"
                    else -> return tap(screen, control)
                }
            return Turn.Ask(question, listOf(Option.YES, Option.NO)) { answer ->
                if (answer != Answer.Picked(Option.YES.id)) {
                    Turn.End(LoopOutcome.Done("Okay, I didn't tap ${control.title}."))
                } else {
                    ifStillThere(screen, control) { now, same -> tap(now, same) ?: goOn() }
                }
            }
        }

        /**
         * The phone tools read a row and the line under it as one label, and a long label as content they don't ask
         * about. So the question is only left to them when the button's own words are all they will see.
         */
        private fun phoneWillAsk(control: Control) = listOf(control.element.text, control.element.desc).any { it.isNotBlank() && phoneAsks(it) }

        /**
         * His answer is about the control he was asked about. The screen may have changed since, and Android gives the
         * same ID to whatever is in the same place on another page.
         */
        private suspend fun ifStillThere(
            asked: ScreenSnapshot,
            control: Control,
            then: suspend (ScreenSnapshot, Control) -> Turn,
        ): Turn {
            fun same(screen: ScreenSnapshot) = Controls.on(screen).firstOrNull { it.element.id == control.element.id && it.label == control.label }
            val now = returnsTo(asked) { same(it) != null } ?: return stuck("The screen changed, so I didn't tap ${control.title}.")
            return then(now, same(now) ?: control)
        }

        private suspend fun tap(
            screen: ScreenSnapshot,
            control: Control,
        ): Turn? {
            onProgress("Tapping ${control.title}")
            val res = act("click_node", buildJsonObject { put("node_id", control.element.id) })
            when (res) {
                is ToolResult.Declined -> return Turn.End(LoopOutcome.Done("Okay, I didn't tap ${control.title}."))
                is ToolResult.Failed, is ToolResult.Cancelled -> {
                    if (control.isSwitch) return stuck("I couldn't tap ${control.title}.")
                    tried += control.title
                    return null
                }
                is ToolResult.Done -> Unit
            }
            tapped += control.title
            // Nothing on the screen says that a switch went over, so looking for it would only tap it back
            if (control.isSwitch) return Turn.End(LoopOutcome.Done("Tapped ${control.title}."))
            if (settle(screen) != null) {
                path += control.title
                newPage(fromTop = true)
            } else {
                tried += control.title
            }
            return null
        }

        private suspend fun lookElsewhere(
            screen: ScreenSnapshot,
            there: Double,
        ): Turn? {
            val scrollable = listIn(screen) != null
            if (scrollable && !atBottom && scrolls < MOST_SCROLLS) {
                onProgress("Looking further down")
                scrolls++
                atBottom = scroll("down", screen) == null
                return null
            }
            if (scrollable && !fromTop) {
                onProgress("Looking further up")
                val arrival = arrivedAt
                var top = screen
                for (up in 1..MOST_SCROLLS) top = scroll("up", top) ?: break
                val wrongTurns = tried.toSet()
                newPage(fromTop = true)
                tried += wrongTurns
                // When he left it at the top, all of it has been seen already
                if (labels(top) != arrival) return null
            }
            if (there >= CLOSE && path.isNotEmpty()) {
                return Turn.End(LoopOutcome.Done("This is the closest I found: ${path.last()}.", worthSaying = true))
            }
            // Out of a wrong turn, or off the page this app happened to be on
            val canGoBack = backs < MOST_BACKS && (path.isNotEmpty() || job.app != null && Controls.on(screen).any(::isUp))
            if (!canGoBack) {
                // Only worth saying about what he asked for, not about a wrong guess
                val dead = tapped.lastOrNull()?.takeIf { it != path.lastOrNull() && goalWords.containsAll(normalizeLabel(it).split(' ')) }
                return stuck(if (dead != null) "I tapped $dead, but nothing changed on the screen." else sorry("I couldn't find that"))
            }
            onProgress("Going back")
            backs++
            act("press_back", buildJsonObject {})
            settle(screen)
            val wrong = path.removeLastOrNull()
            // What was tapped on the wrong page goes with it
            while (tapped.isNotEmpty() && tapped.removeLastOrNull() != wrong) Unit
            newPage(fromTop = false)
            wrong?.let { tried += it }
            val front = look()?.packageName ?: return null
            // Some pages in Settings belong to another app, and "back" from one of those can end up on the home screen
            val onTheWay = front in apps || front == job.app?.packageId
            if (onTheWay || job.app != null && bringUp(job.app)) return null
            return stuck(sorry("I couldn't find that"))
        }

        /**
         * What came into view, or null at the end of the page. The list moves by itself, one screen at a time: a swipe
         * glides past rows, and near the edge of the screen it moves nothing.
         */
        private suspend fun scroll(
            direction: String,
            from: ScreenSnapshot,
        ): ScreenSnapshot? {
            val list = listIn(from) ?: return null
            val args =
                buildJsonObject {
                    put("node_id", list.id)
                    put("direction", direction)
                }
            return if (act("scroll_node", args) is ToolResult.Done) settle(from)?.takeIf { labels(it) != labels(from) } else null
        }

        private fun listIn(screen: ScreenSnapshot): ScreenElement? =
            screen.elements
                .filter { it.scrollable && it.onScreen && SIDEWAYS.none { name -> name in it.className } }
                .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }

        private fun labels(screen: ScreenSnapshot) = Controls.on(screen).map { it.label }

        private suspend fun typeOn(
            screen: ScreenSnapshot,
            dictation: Dictation,
        ): Turn? {
            val fields = Fields.on(screen)
            val typed = dictation.on(fields)
            return when (val pick = Fields.pick(fields, typed.field)) {
                is Fields.Pick.One -> type(pick.field, typed.text)
                is Fields.Pick.Unclear -> whichField(screen, pick, typed)
                Fields.Pick.None ->
                    if (tapped.size >= MOST_TAPS_TO_A_FIELD) stuck("I couldn't find anywhere to type that, so I haven't typed it.") else null
            }
        }

        private fun whichField(
            screen: ScreenSnapshot,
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
                when {
                    field == null -> Turn.End(LoopOutcome.Done("Okay, I didn't type anything."))
                    returnsTo(screen) { now -> Fields.on(now).any { it.isStill(field) } } == null -> stuck(CHANGED_WHILE_TYPING)
                    else -> type(field, typed.text)
                }
            }
        }

        private suspend fun type(
            field: ScreenElement,
            text: String,
        ): Turn {
            onProgress("Typing")
            act("click_node", buildJsonObject { put("node_id", field.id) })
            val args =
                buildJsonObject {
                    put("node_id", field.id)
                    put("text", text)
                }
            return when (act("type_append_text", args)) {
                is ToolResult.Done -> Turn.End(LoopOutcome.Typed(text))
                is ToolResult.Declined -> Turn.End(LoopOutcome.Done("Okay, I didn't type it."))
                is ToolResult.Failed, is ToolResult.Cancelled -> stuck("I couldn't type into that field.")
            }
        }

        /** An app's own search box needs typing, and "back" is the loop's own work, unless he asked for them. */
        private fun isBesideThePoint(control: Control) = (isUp(control) && "back" !in goalWords) || (isSearch(control) && job.dictation == null && "search" !in goalWords)

        private fun newPage(fromTop: Boolean) {
            this.fromTop = fromTop
            tried.clear()
            scrolls = 0
            atBottom = false
            arrivedAt = null
        }

        private fun stuck(message: String) = Turn.End(LoopOutcome.Stuck(message))

        /** What went wrong, where, and what was heard, because that is often what went wrong. */
        fun sorry(what: String): String = "$what${(job.app?.name ?: where)?.let { " in $it" }.orEmpty()}. I heard “${job.goal.trim()}”."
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

    /** The page he was asked about on [asked], once it is in front again. Null when it doesn't come back or no longer [holds]. */
    suspend fun returnsTo(
        asked: ScreenSnapshot,
        holds: (ScreenSnapshot) -> Boolean = { true },
    ): ScreenSnapshot? {
        // The shade or a dialog that he answered in may still be closing
        val budget = configProvider().settleTimeoutMs * 2
        var waited = 0L
        while (true) {
            look()?.takeIf { it.samePlace(asked) && holds(it) }?.let { return it }
            if (waited >= budget) return null
            val pause = minOf(LOOK_EVERY_MS, budget - waited)
            delay(pause)
            waited += pause
        }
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
    ): ToolResult {
        val call = ToolCall("cmd-${UUID.randomUUID().toString().take(8)}", name, args)
        onActiveCall(call.callId)
        touchArbiter.actionStarted(gesture = false)
        val res =
            try {
                tools.result(call)
            } catch (e: CancellationException) {
                tools.cancel(call.callId)
                throw e
            } finally {
                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.HOLD_MS)
                onActiveCall(null)
            }
        onToolCall(call, res)
        if (res is ToolResult.Cancelled) {
            currentCoroutineContext().ensureActive()
            throw CallStopped()
        }
        return res
    }

    /** The phone stopped a call, and he didn't stop the job. */
    private class CallStopped : Exception()

    companion object {
        const val CHANGED_WHILE_TYPING = "The screen changed, so I didn't type anything."
        private const val LOOK_EVERY_MS = 250L
        private const val MOST_SCROLLS = 10
        private const val MOST_BACKS = 3
        private const val MOST_CHOICES = 4
        private const val MOST_TAPS_TO_A_FIELD = 2

        /** From here a page is worth showing him when nothing better was found. */
        private const val CLOSE = 0.3
        private val SIDEWAYS = listOf("Pager", "HorizontalScrollView")
        private val UP = setOf("navigate up", "back", "go back")

        private fun ScreenElement.isStill(other: ScreenElement) =
            id == other.id && className == other.className && desc == other.desc && text == other.text && resId == other.resId

        private fun isUp(control: Control) = normalizeLabel(control.title) in UP

        private fun isSearch(control: Control) = normalizeLabel(control.title).let { it == "search" || it.startsWith("search ") }
    }
}
