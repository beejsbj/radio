package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Answer
import dev.burooj.cockpitradio.contract.EngineEvent
import dev.burooj.cockpitradio.contract.EngineSession
import dev.burooj.cockpitradio.contract.Failure
import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.Question
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.SessionStart
import dev.burooj.cockpitradio.contract.TapRisk
import dev.burooj.cockpitradio.contract.TapRow
import dev.burooj.cockpitradio.contract.Tool
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolEvent
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.splitAtTitle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** A page of an invented app. [below] is what scrolling down shows next. */
data class Page(
    val app: String,
    val title: String,
    val rows: List<String> = emptyList(),
    val fields: List<String> = emptyList(),
    val below: String? = null,
    val leadsTo: Map<String, String> = emptyMap(),
    val switches: Set<String> = emptySet(),
    /** Where "back" goes from here, when that isn't the page before. */
    val backTo: String? = null,
    /** The small line under a row, by its words or, where two have the same, by its place. */
    val details: Map<String, String> = emptyMap(),
    /** The words in the bar at the top. */
    val heading: String? = null,
    /** The smaller words under [heading], such as "online". */
    val status: String? = null,
    /** What he has already written in a field. */
    val drafts: Map<String, String> = emptyMap(),
    /** What the picture before a row is called, for a screen reader. */
    val icons: Map<String, String> = emptyMap(),
) {
    fun below(row: Int) = details["$row"] ?: details[rows[row]]

    /** The row put together as the phone tools do it, from the picture, the title and the line under it. */
    fun tapRow(at: Int): TapRow {
        val (names, under) = listOfNotNull(icons[rows[at]], rows[at], below(at)).splitAtTitle { words -> words.takeUnless { it == icons[rows[at]] } }
        return TapRow(names, under)
    }
}

/**
 * A phone with a few pages, which keeps what was done to it. Rows are built like Samsung's: the words can't be tapped. It
 * asks before a tap by the real rule, and before a reply only when it has to whatever his setting is.
 */
class FakePhone(
    private val apps: Map<String, String>,
    private val pages: Map<String, Page>,
    start: String,
    private val onOpen: Map<String, String> = emptyMap(),
    private val notifications: String = """{"notifications":[]}""",
    private val failing: Set<String> = emptySet(),
    private val slow: Set<String> = emptySet(),
    private val cancelled: Set<String> = emptySet(),
) : PhoneTools {
    override val available: StateFlow<List<Tool>> = MutableStateFlow(emptyList())
    private val back = ArrayDeque<String>()
    var questions = Questions()

    @Volatile var page = start
        private set
    val opened = mutableListOf<String>()
    val tapped = mutableListOf<String>()
    val typed = mutableListOf<Pair<String, String>>()
    val replied = mutableListOf<Pair<String, String>>()

    /** What it asked before a reply. */
    val asked = mutableListOf<String>()

    /** Whom each reply was said to be for, in his words. */
    val whom = mutableListOf<String?>()
    val calls = mutableListOf<String>()

    /** What happens on the phone just before a call gets there. */
    var before: (ToolCall) -> Unit = {}

    override fun call(call: ToolCall): Flow<ToolEvent> = flow { emit(ToolEvent.Finished(run(call))) }

    override fun cancel(callId: String) = Unit

    /** Something other than Command changes the page, such as his own finger. */
    fun goTo(page: String) {
        this.page = page
    }

    private fun ToolCall.arg(name: String) = args[name]?.jsonPrimitive?.contentOrNull.orEmpty()

    private suspend fun run(call: ToolCall): ToolResult {
        calls += call.name
        before(call)
        if (call.name in slow) delay(60_000)
        if (call.name in cancelled) return ToolResult.Cancelled(mayHaveActed = true)
        if (call.name in failing) return ToolResult.Failed(Failure(Failure.Kind.OTHER, "it broke"))
        val here = pages.getValue(page)
        var agreed: String? = null
        when (call.name) {
            "list_apps" -> return ToolResult.Done(apps.entries.joinToString(",", "[", "]") { """{"package_id":"${it.key}","name":"${it.value}"}""" })
            "notification_list" -> return ToolResult.Done(notifications)
            "get_screen_state" -> return ToolResult.Done(draw(here))
            "notification_reply" -> {
                if (call.knows.harmless == false) {
                    asked += "Reply “${call.arg("text")}” to ${call.arg("action_id")}?"
                    if (!questions.confirm(asked.last())) return ToolResult.Declined
                }
                replied += call.arg("action_id") to call.arg("text")
                whom += call.knows.whom
            }
            "open_app" -> {
                opened += apps.getValue(call.arg("package_id"))
                back.clear()
                page = onOpen[call.arg("package_id")] ?: page
            }
            "scroll_node" -> {
                val next = if (call.arg("direction") == "up") pages.entries.firstOrNull { it.value.below == page }?.key else here.below
                page = next ?: return ToolResult.Failed(Failure(Failure.Kind.OTHER, "It is at the end"))
            }
            "press_back" -> page = here.backTo ?: back.removeLastOrNull() ?: page
            "click_node" -> {
                val id = call.arg("node_id")
                if (id.startsWith("words")) return ToolResult.Failed(Failure(Failure.Kind.OTHER, "Node is not clickable"))
                if (id.startsWith("row")) {
                    val at = id.removePrefix("row").toInt()
                    val row = here.rows[at]
                    TapRisk.doubt(here.tapRow(at), call.knows.harmless)?.let { doubt ->
                        if (!questions.confirm("Tap “${doubt.label}” in ${here.title}?")) return ToolResult.Declined
                        agreed = doubt.row.title
                        if (pages.getValue(page) != here) return ToolResult.Failed(Failure(Failure.Kind.CHANGED, "It changed while I was asking, so I did nothing"))
                    }
                    tapped += row
                    here.leadsTo[row]?.let {
                        back += page
                        page = it
                    }
                }
            }
            "type_append_text" -> typed += here.fields[call.arg("node_id").removePrefix("field").toInt()] to call.arg("text")
        }
        return ToolResult.Done("ok", tapped = agreed)
    }

    private fun draw(page: Page): String =
        buildString {
            appendLine("screen:1080x2400 density:420 orientation:portrait")
            appendLine("--- window:1 type:APPLICATION pkg:${page.app} title:${page.title} activity:.Main layer:1 focused:true ---")
            appendLine("node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags")
            appendLine("list\tandroidx.recyclerview.widget.RecyclerView\t-\t-\t-\t0,200,1080,2300\ton,scr,ena")
            page.heading?.let { appendLine("heading\tandroid.widget.TextView\t$it\t-\t-\t200,90,900,160\ton,ena") }
            page.status?.let { appendLine("status\tandroid.widget.TextView\t$it\t-\t-\t200,165,900,195\ton,ena") }
            page.rows.forEachIndexed { at, row ->
                val top = 300 + at * 200
                appendLine("row$at\tandroid.widget.LinearLayout\t-\t-\t-\t0,$top,1080,${top + 180}\ton,clk,ena")
                page.icons[row]?.let { appendLine("icon$at\tandroid.widget.ImageView\t-\t$it\t-\t10,${top + 20},50,${top + 90}\ton,ena") }
                appendLine("words$at\tandroid.widget.TextView\t$row\t-\ttitle\t60,${top + 20},900,${top + 90}\ton,ena")
                page.below(at)?.let { appendLine("more$at\tandroid.widget.TextView\t$it\t-\tsummary\t60,${top + 100},900,${top + 170}\ton,ena") }
                if (row in page.switches) appendLine("switch$at\tandroid.widget.Switch\t-\t-\t-\t920,${top + 20},1060,${top + 90}\ton,ena")
            }
            page.fields.forEachIndexed { at, field ->
                val top = 1500 + at * 200
                appendLine("field$at\tandroid.widget.EditText\t${page.drafts[field] ?: "-"}\t$field\t-\t0,$top,1080,${top + 180}\ton,clk,edt,ena")
            }
        }

    companion object {
        const val SETTINGS = "com.example.settings"
        const val CLOCK = "com.example.clock"
        const val HOME = "com.example.launcher"
    }
}

/** Command mode on a [FakePhone], spoken to and answered as he would. */
class Talk(
    private val phone: PhoneTools,
    private val scope: CoroutineScope,
    headset: MutableStateFlow<Boolean> = MutableStateFlow(false),
    providers: List<CommandDecisionProvider> = emptyList(),
    stop: SpeechStopHook? = null,
    /** Speech that is read out ends at once. Turn off to end it by hand. */
    private val speechEnds: Boolean = true,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val questions = Questions().also { (phone as? FakePhone)?.questions = it }
    val shown = mutableListOf<String>()
    val aloud = mutableListOf<String>()
    val results = mutableListOf<JobResult>()
    private val config =
        CommandConfig(enabledProviders = (providers.map { it.id } + ProviderIds.PHONE_RULES).toSet(), settleTimeoutMs = 20L)
    val engine =
        CommandEngine(
            toolsProvider = { phone },
            questionsProvider = { questions },
            providers = ProviderChain(providers + OnDeviceRulesProvider(), configProvider = { config }),
            touchArbiter = TouchArbiter(),
            headsetState =
                object : HeadsetState {
                    override val connected = headset
                },
            deviceActions =
                object : DeviceActions {
                    override fun adjustVolume(mode: String) = true

                    override fun setFlashlight(on: Boolean) = true
                },
            configProvider = { config },
            speechStopHook = stop,
            dispatcher = dispatcher,
        )
    val session: EngineSession = engine.open(SessionStart(phone, questions))
    private val listening: Job =
        scope.launch {
            session.events.collect { event ->
                if (event is EngineEvent.ReplyText) (if (event.aloud) aloud else shown) += event.piece
                if (event is EngineEvent.ReplyEnded && speechEnds) engine.notifyReplySpeechFinished(event.replyId)
                val update = (event as? EngineEvent.JobUpdate)?.event
                if (update is JobEvent.Finished) results += update.result
            }
        }

    fun say(words: String) {
        val turn = "turn-${turns++}"
        session.send(Input.SpeechStarted(turn))
        session.send(Input.Words(turn, words, final = true, spoken = true))
    }

    suspend fun question(): Question = withTimeout(5_000) { questions.current.first { it != null }!! }

    fun pick(
        question: Question,
        label: String,
    ) = questions.answer(question.id, Answer.Picked(question.options.first { it.label == label }.id))

    /** Waits for the job to end, and gives how. */
    suspend fun ended(count: Int = 1): JobResult {
        withTimeout(10_000) { while (results.size < count) delay(5) }
        delay(20)
        return results.last()
    }

    fun close() {
        session.close()
        listening.cancel()
    }

    private var turns = 0
}

fun talkTo(
    phone: PhoneTools,
    headset: Boolean = false,
    providers: List<CommandDecisionProvider> = emptyList(),
    block: suspend Talk.() -> Unit,
) = runBlocking {
    val talk = Talk(phone, this, MutableStateFlow(headset), providers)
    try {
        talk.block()
    } finally {
        talk.close()
    }
}

/** A model that always reads a request as [kind], and works on the screen as [step] does. */
class Reads(
    private val kind: IntentDecision.Kind,
    private val step: suspend (StepRequest) -> StepDecision = { StepDecision(StepAction.NOT_HERE) },
) : CommandDecisionProvider {
    override val id = "reads"
    override val label = "Reads"
    override val isHosted = false
    override val trainsOnInput = false
    override val allowsScreenText = true

    override suspend fun decideIntent(request: IntentRequest) = DecisionResult.Ok(IntentDecision(kind))

    override suspend fun decideStep(request: StepRequest) = DecisionResult.Ok(step(request))
}
