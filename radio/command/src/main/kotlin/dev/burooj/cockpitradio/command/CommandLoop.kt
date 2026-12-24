package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Option
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.TapRow
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.picks
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
}

/**
 * One job on the screen.
 *
 * @property goal what he said, unchanged. Messages quote it, so he can tell when he was misheard.
 * @property dictation the words to type. When that isn't [certain][Dictation.certain], they are only typed once the field
 * he named is there, and until then this is a job like any other.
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
 * Whether a tap needs his yes is not decided here. The phone tools ask, unless whoever picked the control says that it is
 * [harmless][StepDecision.harmless].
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
    /** Brings an app to the front. False when it didn't come. */
    private val bringUp: suspend (InstalledApp) -> Boolean = { false },
) {
    /** Throws [PhoneStopped] when the phone stops a call and he didn't. */
    suspend fun run(job: ScreenJob): LoopOutcome =
        coroutineScope {
            val walk = Walk(job, configProvider())
            val work = async { walk.go() }
            val clock = launch { timeIsUp() }
            select {
                work.onAwait { it }
                clock.onJoin { LoopOutcome.Stuck(walk.sorry("I ran out of time")) }
            }.also { coroutineContext.cancelChildren() }
        }

    /** The time he takes to answer a question doesn't count as the job's, whoever asked it. */
    private suspend fun timeIsUp() {
        var left = configProvider().timeoutMs
        while (left > 0) {
            questions.current.first { it == null }
            val tick = minOf(CLOCK_TICK_MS, left)
            delay(tick)
            left -= tick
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

        /** What was there and couldn't be tapped. */
        private var untappable: Control? = null
        private var steps = 0
        private var scrolls = 0
        private var backs = 0
        private var atBottom = false

        /** An app opens where he last left it, so only a page that was tapped open is known to start at its top. */
        private var fromTop = false
        private var arrivedAt: List<String>? = null
        private val goalWords = normalizeLabel(job.goal).split(' ').toSet()
        private var where: String? = job.app?.name
        private val typing = job.dictation?.certain == true

        /** What a model is told. The words to type stay on the phone. */
        private val lookingFor =
            job.dictation?.takeIf { typing }?.let { "find a text field to type in${it.on().field?.let { name -> ", called $name" }.orEmpty()}" } ?: job.goal

        suspend fun go(): LoopOutcome {
            while (steps < cfg.maxSteps) {
                currentCoroutineContext().ensureActive()
                steps++
                val screen =
                    look() ?: return LoopOutcome.Stuck("I couldn't read the screen. Check that Accessibility is turned on for Radio.")
                where = nameOf(screen.packageName) ?: job.app?.name?.takeIf { screen.packageName == job.app.packageId }
                if (job.dictation != null) typeOn(screen, job.dictation)?.let { return it }
                step(screen)?.let { return it }
            }
            return LoopOutcome.Stuck(sorry("I kept looking and got nowhere"))
        }

        /** Null means look again. */
        private suspend fun step(screen: ScreenSnapshot): LoopOutcome? {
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
                        needsField = typing,
                    ),
                )
            currentCoroutineContext().ensureActive()
            if (decision.promptInjection) return LoopOutcome.Stuck("I stopped, because something on this screen is trying to give me orders.")
            return when (decision.action) {
                StepAction.DONE -> {
                    // A model may call a button done because it can see it
                    val button = if (tapped.isEmpty()) OnDeviceRulesProvider.calledToTap(job.goal, controls) else null
                    if (button != null) {
                        tap(screen, button, OnDeviceRulesProvider.isPlainPlace(button.row))
                    } else {
                        LoopOutcome.Done(tapped.lastOrNull()?.let { "Tapped $it." } ?: "That's on the screen now.")
                    }
                }
                StepAction.NOT_HERE -> lookElsewhere(screen, decision.there)
                StepAction.CLICK_NODE -> {
                    val control = controls.firstOrNull { it.element.id == decision.targetNodeId }
                    if (control == null) lookElsewhere(screen, decision.there) else tap(screen, control, decision.harmless)
                }
                StepAction.ASK -> {
                    val those = decision.candidates.mapNotNull { id -> controls.firstOrNull { it.element.id == id } }.distinctBy { it.title }
                    when (those.size) {
                        0 -> lookElsewhere(screen, decision.there)
                        1 -> tap(screen, those.single(), harmless = false)
                        else -> askWhich(screen, those)
                    }
                }
            }
        }

        private suspend fun askWhich(
            screen: ScreenSnapshot,
            those: List<Control>,
        ): LoopOutcome? {
            fun question(names: List<String>) = "Did you mean ${names.joinToString(" or ")}?"
            val sayable = those.all { it.aloud != null }
            val names = if (sayable) those.map { it.title } else ORDINALS.take(those.size)
            val shown = if (sayable) names else names.zip(those) { name, control -> "$name (“${control.title}”)" }
            val options = those.mapIndexed { at, control -> Option(control.element.id, names[at]) }
            val answer = questions.ask(question(shown), options, freeText = false, aloud = question(names).takeUnless { sayable })
            val picked = those.firstOrNull { answer.picks(it.element.id) } ?: return LoopOutcome.Done("Okay, I didn't tap anything.")
            val now = stillThere(screen, picked) ?: return changed(picked)
            // What a model made of his answer is one more guess at what he wants
            val hePicked = answer == Answer.Picked(picked.element.id)
            return tap(now, picked, harmless = hePicked || OnDeviceRulesProvider.isPlainPlace(picked.row), hePicked = hePicked)
        }

        /**
         * Taps [control], which was on [screen]. Null means look again.
         *
         * @param harmless false makes the phone tools ask him first.
         * @param hePicked this one was his own choice, a moment ago.
         */
        private suspend fun tap(
            screen: ScreenSnapshot,
            control: Control,
            harmless: Boolean,
            hePicked: Boolean = false,
        ): LoopOutcome? {
            var now = screen
            if (control.isSwitch) {
                // Accessibility says that there is a switch, but not which way it is. Tapping one that is already right undoes it
                fun question(name: String) = "I can't see whether $name is on or off. Shall I tap it?"
                if (!questions.confirm(question(control.title), aloud = question("it").takeIf { control.aloud == null })) return declined(control)
                now = stillThere(screen, control) ?: return changed(control)
            } else if (!hePicked) {
                // Choosing took a moment. Nobody said anything about whatever is there by now
                now = look()?.takeIf { it.samePlace(screen) && it.has(control, screen) } ?: return null
            }
            onProgress("Tapping ${control.title}")
            val res = act("click_node", buildJsonObject { put("node_id", control.element.id) }, CallerKnows(harmless = harmless || control.isSwitch))
            // The tools look for themselves, and he said yes to what they saw
            val title =
                when (res) {
                    is ToolResult.Done -> res.tapped?.takeUnless { it == control.row.title } ?: control.title
                    is ToolResult.Declined, is ToolResult.Cancelled -> return declined(control)
                    is ToolResult.Failed -> {
                        val heSaidYes = hePicked || control.isSwitch || !harmless
                        if (heSaidYes) return if (res.failure.kind == Failure.Kind.CHANGED) changed(control) else couldNotTap(control)
                        untappable = control
                        tried += control.title
                        return null
                    }
                }
            tapped += title
            // Nothing on the screen says that a switch went over, so looking for it would only tap it back
            if (control.isSwitch) return LoopOutcome.Done("Tapped $title.")
            if (settle(now) != null) {
                path += title
                newPage(fromTop = true)
            } else {
                tried += control.title
            }
            return null
        }

        private fun declined(control: Control) = LoopOutcome.Done("Okay, I didn't tap ${control.title}.")

        private fun changed(control: Control) = LoopOutcome.Stuck("The screen changed, so I didn't tap ${control.aloud ?: "it"}.")

        private fun couldNotTap(control: Control) = LoopOutcome.Stuck("I couldn't tap ${control.aloud ?: "that"}.")

        /**
         * The page he was asked about, when [control] is still on it. His answer is about that one, and Android gives the
         * same ID to whatever is in the same place on another page.
         */
        private suspend fun stillThere(
            asked: ScreenSnapshot,
            control: Control,
        ): ScreenSnapshot? = returnsTo(asked) { it.has(control, asked) }

        private suspend fun lookElsewhere(
            screen: ScreenSnapshot,
            there: Double,
        ): LoopOutcome? {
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
                val name = TapRow(listOf(path.last())).aloud
                return LoopOutcome.Done("This is the closest I found${if (name == null) "" else ": $name"}.", worthSaying = true)
            }
            // Out of a wrong turn, or off the page this app happened to be on
            val canGoBack = backs < MOST_BACKS && (path.isNotEmpty() || job.app != null && Controls.on(screen).any(::isUp))
            if (!canGoBack) {
                // Only worth saying about what he asked for, not about a wrong guess
                val dead = tapped.lastOrNull()?.takeIf { it != path.lastOrNull() && goalWords.containsAll(normalizeLabel(it).split(' ')) }
                return if (dead != null) LoopOutcome.Stuck("I tapped $dead, but nothing changed on the screen.") else notFound()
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
            return notFound()
        }

        private fun notFound() = untappable?.let(::couldNotTap) ?: LoopOutcome.Stuck(sorry("I couldn't find that"))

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
        ): LoopOutcome? {
            val fields = Fields.on(screen)
            val typed = dictation.on(fields)
            if (!typing && typed.field == null) return null
            return when (val pick = Fields.pick(fields, typed.field)) {
                is Fields.Pick.One -> type(pick.field, typed.text)
                is Fields.Pick.Unclear -> whichField(screen, pick, typed)
                Fields.Pick.None ->
                    if (tapped.size >= MOST_TAPS_TO_A_FIELD) LoopOutcome.Stuck("I couldn't find anywhere to type that, so I haven't typed it.") else null
            }
        }

        private suspend fun whichField(
            screen: ScreenSnapshot,
            pick: Fields.Pick.Unclear,
            typed: TypedWords,
        ): LoopOutcome {
            val fields = pick.fields.take(MOST_CHOICES)
            val names = Fields.names(fields)
            val missing = if (!pick.named && typed.field != null) "I can't see a field called ${typed.field}. " else ""
            val single = fields.singleOrNull()

            fun question(names: List<String>) =
                if (single != null) "${missing}Shall I type it into ${names.single()}?" else "${missing}Which field: ${names.joinToString(" or ")}?"
            val options = if (single != null) listOf(Option.YES, Option.NO) else fields.mapIndexed { at, field -> Option(field.id, names[at]) }
            val shown = fields.mapIndexed { at, field -> names[at] + Fields.contents(field) }
            val answer = questions.ask(question(shown), options, freeText = false, aloud = question(names))
            val field = if (single != null) single.takeIf { answer == Answer.Picked(Option.YES.id) } else fields.firstOrNull { answer.picks(it.id) }
            return when {
                field == null -> LoopOutcome.Done("Okay, I didn't type anything.")
                returnsTo(screen) { now -> Fields.on(now).any { it.isStill(field) } } == null -> LoopOutcome.Stuck(CHANGED_WHILE_TYPING)
                else -> type(field, typed.text)
            }
        }

        private suspend fun type(
            field: ScreenElement,
            text: String,
        ): LoopOutcome {
            onProgress("Typing")
            act("click_node", buildJsonObject { put("node_id", field.id) }, CallerKnows(harmless = true))
            val args =
                buildJsonObject {
                    put("node_id", field.id)
                    put("text", text)
                }
            return when (act("type_append_text", args)) {
                is ToolResult.Done -> LoopOutcome.Typed(text)
                is ToolResult.Declined, is ToolResult.Cancelled -> LoopOutcome.Done("Okay, I didn't type it.")
                is ToolResult.Failed -> LoopOutcome.Stuck("I couldn't type into that field.")
            }
        }

        /** An app's own search box needs typing, and "back" is the loop's own work, unless he asked for them. */
        private fun isBesideThePoint(control: Control) = (isUp(control) && "back" !in goalWords) || (isSearch(control) && !typing && "search" !in goalWords)

        private fun newPage(fromTop: Boolean) {
            this.fromTop = fromTop
            tried.clear()
            scrolls = 0
            atBottom = false
            arrivedAt = null
        }

        /** What went wrong, where, and what was heard, because that is often what went wrong. */
        fun sorry(what: String): String = "$what${(job.app?.name ?: where)?.let { " in $it" }.orEmpty()}. I heard “${job.goal.trim()}”."
    }

    /** The screen now, or null when it can't be read. */
    suspend fun look(): ScreenSnapshot? =
        (tools.resultFor(newCall("get_screen_state"), onActiveCall).unlessStopped() as? ToolResult.Done)?.let { ScreenParser.parse(it.text) }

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
        knows: CallerKnows = CallerKnows(),
    ): ToolResult {
        val call = newCall(name, args, knows)
        touchArbiter.actionStarted(gesture = false)
        val res =
            try {
                tools.resultFor(call, onActiveCall)
            } finally {
                touchArbiter.actionEnded(gesture = false, holdMs = TouchArbiter.HOLD_MS)
            }
        onToolCall(call, res)
        return res.unlessStopped()
    }

    companion object {
        const val CHANGED_WHILE_TYPING = "The screen changed, so I didn't type anything."
        private const val LOOK_EVERY_MS = 250L
        private const val CLOCK_TICK_MS = 250L
        private const val MOST_SCROLLS = 10
        private const val MOST_BACKS = 3
        private const val MOST_CHOICES = 4
        private const val MOST_TAPS_TO_A_FIELD = 2

        /** From here a page is worth showing him when nothing better was found. */
        private const val CLOSE = 0.3
        private val SIDEWAYS = listOf("Pager", "HorizontalScrollView")
        private val UP = setOf("navigate up", "back", "go back")

        /**
         * True when [control] is in the same place as on [before]. A size or a time in the line under it may tick, unless
         * something else has the same title, because then that line may be all that tells them apart.
         */
        private fun ScreenSnapshot.has(
            control: Control,
            before: ScreenSnapshot,
        ): Boolean {
            val all = Controls.on(this)
            val hasTwin = listOf(all, Controls.on(before)).any { page -> page.count { it.title == control.title } > 1 }
            val there = all.firstOrNull { it.element.id == control.element.id } ?: return false
            return if (hasTwin) there.row == control.row else there.row.steady() == control.row.steady()
        }

        private fun ScreenElement.isStill(other: ScreenElement) =
            id == other.id && className == other.className && desc == other.desc && text == other.text && resId == other.resId

        private fun isUp(control: Control) = normalizeLabel(control.title) in UP

        private fun isSearch(control: Control) = normalizeLabel(control.title).let { it == "search" || it.startsWith("search ") }
    }
}
