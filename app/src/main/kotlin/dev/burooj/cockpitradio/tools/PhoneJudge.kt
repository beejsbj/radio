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
import dev.burooj.cockpitradio.contract.Questions
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import javax.inject.Inject

private const val SYSTEM_UI = "com.android.systemui"
private const val STILL_PX = 30f
private const val MOST_QUOTED = 200

/**
 * Judges a call from the tool, its arguments and the label of the button it taps, and nothing else. A shell command is
 * never judged.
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
        ): Verdict =
            when (tool) {
                "tap", "long_press", "double_tap" -> atPoints(listOfNotNull(arguments.point("x", "y")))
                "swipe" -> atPoints(still(listOfNotNull(arguments.point("x1", "y1"), arguments.point("x2", "y2"))))
                "custom_gesture" -> atPoints(arguments.paths().flatMap(::still))
                "click_node", "long_click_node", "tap_node", "perform_node_action" -> onNode(tool, arguments)
                "notification_action", "notification_reply" -> onNotification(tool, arguments)
                "send_intent" -> intent(arguments)
                else -> byName(tool, arguments)
            }

        private fun ask(
            question: String,
            target: Any,
            bound: JsonObject? = null,
            aloud: String? = null,
        ): Verdict = if (askFirst.on) Verdict.Ask(question, target, bound, aloud) else Verdict.Free

        private fun byName(
            tool: String,
            arguments: JsonObject,
        ): Verdict {
            if (groupOf(tool) == SHELL || !RiskyWords.inName(tool)) return Verdict.Free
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
            if (opensComposer || !RiskyWords.inName(action)) return Verdict.Free
            return ask("Do “${action.replace('_', ' ').lowercase()}” with ${arguments.text("data") ?: "an app"}?", arguments)
        }

        private suspend fun atPoints(points: List<Pair<Float, Float>>): Verdict {
            if (points.isEmpty()) return Verdict.Free
            val windows =
                try {
                    windows()
                } catch (_: McpToolException.PermissionDenied) {
                    // The tap fails for the same reason
                    return Verdict.Free
                } catch (_: McpToolException) {
                    // A tap by coordinates works on a screen that can't be read
                    return if (askFirst.on || questions.current.value != null) UNSEEN else Verdict.Free
                }
            val targets = points.distinct().map { (x, y) -> ScreenTarget.at(windows, x, y) }
            if (targets.any { it != null && answersQuestion(it) }) return ONLY_HIM
            return tapping(targets.firstOrNull { it?.risk() != null }, about = targets)
        }

        private suspend fun onNode(
            tool: String,
            arguments: JsonObject,
        ): Verdict {
            val target =
                try {
                    val windows = windows()
                    val found = resolver.resolve(resolver.parse(arguments), windows) as? NodeResolution.Resolved
                    found?.let { ScreenTarget.ofNode(windows, it.nodeId) }
                } catch (_: McpToolException) {
                    // The tool itself says what is wrong
                    null
                } ?: return Verdict.Free
            if (answersQuestion(target)) return ONLY_HIM
            // The action to perform is a button of its own, such as "Delete" on a list row
            val bound = JsonObject(arguments - SELECTOR + ("node_id" to JsonPrimitive(target.nodeId)))
            if (tool != "perform_node_action") return tapping(target, bound = bound)
            val action = arguments.text("action").orEmpty()
            return if (RiskyWords.inLabel(action)) tapping(target, action, bound = bound) else Verdict.Free
        }

        private fun tapping(
            target: ScreenTarget?,
            label: String? = target?.risk(),
            about: Any? = target,
            bound: JsonObject? = null,
        ): Verdict {
            if (target == null || label == null) return Verdict.Free
            val message =
                target.typed
                    .singleOrNull { it.isNotBlank() }
                    ?.let { "\n“${it.short()}”" }
                    .orEmpty()
            return ask("Tap “${label.short()}” in ${appName(target.packageName)}?$message", about to label, bound)
        }

        private suspend fun onNotification(
            tool: String,
            arguments: JsonObject,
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
                    ask("$reply to $from?", target, aloud = "$reply? $WHO_IS_SHOWN")
                }
                RiskyWords.inLabel(action.title) ->
                    ask("Press “${action.title}” for $from?", target, aloud = "Press “${action.title}”? $WHO_IS_SHOWN")
                else -> Verdict.Free
            }
        }

        private fun notificationTarget(
            notification: NotificationData,
            action: NotificationActionData,
        ) = listOf(notification.notificationId, notification.title, notification.text, action)

        /** Only he answers a question. A tool must not press the Yes that lets it go ahead. */
        private fun answersQuestion(target: ScreenTarget): Boolean {
            val question = questions.current.value ?: return false
            return (target.packageName == SYSTEM_UI || target.packageName == context.packageName) &&
                question.options.any { option -> target.labels.any { it.equals(option.label, ignoreCase = true) } }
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
