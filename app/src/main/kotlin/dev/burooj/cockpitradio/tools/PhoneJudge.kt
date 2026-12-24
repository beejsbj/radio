package dev.burooj.cockpitradio.tools

import android.content.Context
import android.content.pm.PackageManager
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.NodeResolution
import com.danielealbano.androidremotecontrolmcp.mcp.tools.NodeTargetResolver
import com.danielealbano.androidremotecontrolmcp.mcp.tools.getFreshWindows
import com.danielealbano.androidremotecontrolmcp.services.mcp.AccessibilityToolDeps
import com.danielealbano.androidremotecontrolmcp.services.mcp.InboxToolDeps
import com.danielealbano.androidremotecontrolmcp.services.mcp.PrivacyToolDeps
import com.danielealbano.androidremotecontrolmcp.services.notifications.NotificationActionData
import com.danielealbano.androidremotecontrolmcp.services.notifications.NotificationData
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.burooj.cockpitradio.contract.CallerKnows
import dev.burooj.cockpitradio.contract.Questions
import dev.burooj.cockpitradio.contract.TapRisk
import dev.burooj.cockpitradio.contract.TapRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import java.text.Normalizer
import javax.inject.Inject

private const val SYSTEM_UI = "com.android.systemui"
private const val STILL_PX = 30f
private const val MOST_QUOTED = 200
private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+")
private val ACCENTS = Regex("\\p{M}+")

/**
 * Judges a call from the tool, its arguments and the button it taps, and from what an engine in the app
 * [knows][CallerKnows] about it. A shell command is never judged.
 */
internal class PhoneJudge
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val screen: AccessibilityToolDeps,
        privacy: PrivacyToolDeps,
        private val inbox: InboxToolDeps,
        private val questions: Questions,
    ) : Judge {
        private val resolver =
            NodeTargetResolver(screen.elementFinder, privacy.privacyToolGate, privacy.placeholderSubstitutor)
        private val askFirst = AskFirst(context)

        override suspend fun judge(
            tool: String,
            arguments: JsonObject,
            knows: CallerKnows,
        ): Verdict =
            when (tool) {
                "tap", "long_press", "double_tap" -> atPoints(listOfNotNull(arguments.point("x", "y")), knows.harmless)
                "swipe" -> atPoints(still(listOfNotNull(arguments.point("x1", "y1"), arguments.point("x2", "y2"))), knows.harmless)
                "custom_gesture" -> atPoints(arguments.paths().flatMap(::still), knows.harmless)
                "click_node", "long_click_node", "tap_node", "perform_node_action" -> onNode(tool, arguments, knows.harmless)
                "notification_action", "notification_reply" -> onNotification(tool, arguments, knows)
                "send_intent" -> intent(arguments)
                else -> byName(tool, arguments)
            }

        private fun ask(
            question: String,
            target: Any,
            bound: JsonObject? = null,
            aloud: String? = null,
            always: Boolean = false,
            tapped: String? = null,
        ): Verdict = if (always || askFirst.on) Verdict.Ask(question, target, bound, aloud, tapped) else Verdict.Free

        private fun byName(
            tool: String,
            arguments: JsonObject,
        ): Verdict {
            if (groupOf(tool) == SHELL || !TapRisk.inName(tool)) return Verdict.Free
            val number = arguments.text("number")
            val body = arguments.text("body")
            val question =
                if (number != null && body != null) {
                    "Send “${body.short()}” to $number?"
                } else {
                    val what = tool.replace('_', ' ').replaceFirstChar(Char::uppercase)
                    val details = arguments.filterKeys { it != "confirm" && it != "idempotency_key" }.values.mapNotNull { it.plain() }
                    "$what${if (details.isEmpty()) "" else ": " + details.joinToString(", ").short()}?"
                }
            return ask(question, arguments)
        }

        /** An activity only opens a screen, where the last tap is judged. A broadcast or service may act by itself. */
        private fun intent(arguments: JsonObject): Verdict {
            val action = arguments.text("action")?.substringAfterLast('.').orEmpty()
            val opensComposer = arguments.text("type") == "activity" && action.startsWith("SEND")
            if (opensComposer || !TapRisk.inName(action)) return Verdict.Free
            return ask("Do “${action.replace('_', ' ').lowercase()}” with ${arguments.text("data") ?: "an app"}?", arguments)
        }

        private suspend fun atPoints(
            points: List<Pair<Float, Float>>,
            harmless: Boolean?,
        ): Verdict {
            if (points.isEmpty()) return Verdict.Free
            val windows =
                try {
                    windows()
                } catch (_: McpToolException.PermissionDenied) {
                    // The tap fails for the same reason
                    return Verdict.Free
                } catch (_: McpToolException) {
                    // A tap by coordinates works on a screen that can't be read
                    return if (askFirst.on || questions.current.value != null || harmless == false) UNSEEN else Verdict.Free
                }
            val targets = points.distinct().map { (x, y) -> ScreenTarget.at(windows, x, y) }
            if (targets.any { it != null && answersQuestion(it) }) return ONLY_HIM
            return tapping(targets.firstOrNull { it?.doubt(harmless) != null }, harmless, about = targets.map { it?.steady() })
        }

        private suspend fun onNode(
            tool: String,
            arguments: JsonObject,
            harmless: Boolean?,
        ): Verdict {
            val target =
                try {
                    val windows = windows()
                    val found = resolver.resolve(resolver.parse(arguments), windows) as? NodeResolution.Resolved
                    found?.let { ScreenTarget.ofNode(windows, it.nodeId) }
                } catch (_: McpToolException) {
                    // The tool itself says what is wrong
                    null
                } ?: return if (harmless == false) UNSEEN else Verdict.Free
            if (answersQuestion(target)) return ONLY_HIM
            // The action to perform is a button of its own, such as "Delete" on a list row
            val bound = JsonObject(arguments - SELECTOR + ("node_id" to JsonPrimitive(target.nodeId)))
            if (tool != "perform_node_action") return tapping(target, harmless, bound = bound)
            val action = arguments.text("action").orEmpty()
            return if (harmless == false || TapRisk.inLabel(action)) {
                tapping(target, harmless, TapRisk.Doubt(TapRow(listOf(action))), bound = bound)
            } else {
                Verdict.Free
            }
        }

        private fun tapping(
            target: ScreenTarget?,
            harmless: Boolean?,
            doubt: TapRisk.Doubt? = target?.doubt(harmless),
            about: Any? = target?.steady(),
            bound: JsonObject? = null,
        ): Verdict {
            if (target == null || doubt == null) return Verdict.Free
            val where = "in ${appName(target.packageName)}?"
            val message = target.typed.singleOrNull { it.isNotBlank() }
            // The smaller lines and the message may be private, and so may a name with a message in it
            val what = doubt.row.aloud?.let { "Tap “$it”" } ?: "Tap what the screen shows"
            return ask(
                "Tap “${doubt.label.short()}” $where${message?.let { "\n“${it.short()}”" }.orEmpty()}",
                about to doubt.row.names,
                bound,
                aloud = "$what $where${if (message == null) "" else " The screen shows the message."}",
                always = harmless == false,
                tapped = doubt.row.title,
            )
        }

        /** Null for a text field, which only gets the cursor. */
        private fun ScreenTarget.doubt(harmless: Boolean?) = if (editable) null else TapRisk.doubt(row, harmless)

        private suspend fun onNotification(
            tool: String,
            arguments: JsonObject,
            knows: CallerKnows,
        ): Verdict {
            if (!inbox.notificationProvider.isReady()) return Verdict.Free
            val id = arguments.text("action_id")
            val (notification, action) =
                inbox.notificationProvider.getNotifications().firstNotNullOfOrNull { notification ->
                    notification.actions.find { it.actionId == id }?.let { notification to it }
                } ?: return Verdict.Free
            if (notification.packageName == context.packageName && questions.current.value != null) return ONLY_HIM
            val target = notificationTarget(notification, action)
            val from = listOfNotNull(notification.appName, notification.title).joinToString(", ").short()
            return when {
                tool == "notification_reply" -> {
                    val reply = "Reply “${arguments.text("text").orEmpty().short()}”"
                    val doubtful = knows.harmless == false
                    val whom = if (doubtful) "? I'm not sure who that is for. The screen shows who gets it." else toWhom(knows.whom.orEmpty(), notification.title.orEmpty())
                    ask("$reply to $from?", target, aloud = reply + whom, always = doubtful)
                }
                TapRisk.inLabel(action.title) ->
                    ask("Press “${action.title}” for $from?", target, aloud = "Press “${action.title}”? $WHO_IS_SHOWN")
                else -> Verdict.Free
            }
        }

        /**
         * The end of the question as others may hear it, so with no name but the one he said out loud himself. "Tom" isn't
         * all of "Surprise for Tom", and he has to hear that it may be somebody else.
         */
        private fun toWhom(
            said: String,
            name: String,
        ): String {
            val (his, all) = listOf(said, name).map { text -> WORD.findAll(plain(text)).map { it.value }.toSet() }
            return when {
                his.isEmpty() || !all.containsAll(his) -> "? $WHO_IS_SHOWN"
                his == all -> " to $said?"
                else -> " to somebody with “$said” in the name? The screen shows who."
            }
        }

        private fun plain(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(ACCENTS, "")

        private fun notificationTarget(
            notification: NotificationData,
            action: NotificationActionData,
        ) = listOf(notification.notificationId, notification.title, notification.text, action)

        /** Only he answers a question. A tool must not press the Yes that lets it go ahead. */
        private fun answersQuestion(target: ScreenTarget): Boolean {
            val question = questions.current.value ?: return false
            return (target.packageName == SYSTEM_UI || target.packageName == context.packageName) &&
                question.options.any { option -> target.row.names.any { it.equals(option.label, ignoreCase = true) } }
        }

        private fun windows() = getFreshWindows(screen.treeParser, screen.accessibilityServiceProvider, screen.nodeCache).windows

        private fun appName(packageName: String?): String {
            if (packageName == null) return "this app"
            return try {
                val apps = context.packageManager
                apps.getApplicationLabel(apps.getApplicationInfo(packageName, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                packageName
            }
        }

        /** The start of a gesture that stays in place, which is a tap. One that moves is a scroll. */
        private fun still(path: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
            val (x, y) = path.firstOrNull() ?: return emptyList()
            return if (path.all { kotlin.math.abs(it.first - x) < STILL_PX && kotlin.math.abs(it.second - y) < STILL_PX }) {
                listOf(x to y)
            } else {
                emptyList()
            }
        }

        private fun JsonObject.paths() =
            (this["paths"] as? JsonArray).orEmpty().map { path ->
                (path as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.point("x", "y") }
            }

        private fun JsonObject.point(
            x: String,
            y: String,
        ): Pair<Float, Float>? {
            val px = (this[x] as? JsonPrimitive)?.floatOrNull ?: return null
            val py = (this[y] as? JsonPrimitive)?.floatOrNull ?: return null
            return px to py
        }

        private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

        private fun Any?.plain() = (this as? JsonPrimitive)?.contentOrNull

        private fun String.short() = if (length > MOST_QUOTED) take(MOST_QUOTED) + "…" else this

        private companion object {
            val ONLY_HIM = Verdict.Refuse("Only he can answer that question")
            const val WHO_IS_SHOWN = "The screen shows who it is for."
            val UNSEEN = Verdict.Refuse("The screen can't be read, so I don't know what this would tap")
            val SELECTOR = setOf("by", "value", "exact_match")
        }
    }
