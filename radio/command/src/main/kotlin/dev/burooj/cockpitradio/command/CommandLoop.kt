package dev.burooj.cockpitradio.command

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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

sealed interface LoopOutcome {
    data class Done(
        val message: String,
        val steps: Int,
        val providerLabel: String,
    ) : LoopOutcome

    data class Typed(
        val text: String,
        val steps: Int,
        val providerLabel: String,
    ) : LoopOutcome

    data class Asked(
        val question: String,
        val providerLabel: String,
    ) : LoopOutcome

    data class TooBig(
        val reason: String,
    ) : LoopOutcome

    data class Stuck(
        val message: String,
        val steps: Int,
    ) : LoopOutcome

    data object Cancelled : LoopOutcome
}

/**
 * Look -> Decide -> Check -> Act -> Settle -> Look again.
 *
 * Ported from `jev-android`'s `JevAgent.kt` + `ProgressTracker.kt` and `jev-android-super`'s `AgentLoop.kt`.
 * No `allowedPackages` limit: works in any app.
 *
 * Limits: step limit, time limit, and "the screen stopped changing" limit — each ends in one plain sentence
 * saying where it got stuck.
 */
class CommandLoop(
    private val tools: PhoneTools,
    private val questions: Questions,
    private val providers: ProviderChain,
    private val touchArbiter: TouchArbiter,
    private val configProvider: () -> CommandConfig,
    private val onProgress: (String) -> Unit = {},
    private val onToolCall: (ToolCall, ToolResult) -> Unit = { _, _ -> },
    private val onActiveCall: (String?) -> Unit = {},
    /** Whether the phone tools ask by themselves before tapping a button with this label. */
    private val phoneAsks: (String) -> Boolean = { false },
) {
    suspend fun run(
        goal: String,
        textToType: String? = null,
    ): LoopOutcome {
        val cfg = configProvider()
        val history = mutableListOf<String>()
        val excluded = linkedSetOf<String>()
        var lastSnapshot: ScreenSnapshot? = null
        var lastActionChanged = true
        var noProgressStreak = 0
        var steps = 0

        val outcome =
            withTimeoutOrNull(cfg.timeoutMs) {
                for (cycle in 1..cfg.maxSteps) {
                    currentCoroutineContext().ensureActive()
                    val snapshot = observe()
                    if (snapshot == null) {
                        return@withTimeoutOrNull LoopOutcome.Stuck(
                            message = "I couldn't read the screen. Check that Accessibility is turned on for Radio.",
                            steps = steps,
                        )
                    }
                    val prevSnapshot = lastSnapshot
                    if (prevSnapshot != null && !prevSnapshot.samePage(snapshot)) {
                        excluded.clear()
                    }
                    lastSnapshot = snapshot

                    val decision =
                        providers.decideStep(
                            StepRequest(
                                goal = goal,
                                textToType = textToType,
                                snapshot = snapshot,
                                history = history,
                                excludedTargets = excluded,
                                lastActionChangedScreen = lastActionChanged,
                            ),
                        )

                    currentCoroutineContext().ensureActive()

                    if (decision.promptInjection) {
                        return@withTimeoutOrNull LoopOutcome.Stuck(
                            message = "I stopped in ${appName(snapshot)} because text on screen looked like an instruction for an AI.",
                            steps = steps,
                        )
                    }

                    when (decision.action) {
                        StepAction.DONE -> {
                            return@withTimeoutOrNull LoopOutcome.Done(
                                message = "Done in ${appName(snapshot)}.",
                                steps = steps,
                                providerLabel = decision.providerLabel,
                            )
                        }

                        StepAction.TOO_BIG -> {
                            return@withTimeoutOrNull LoopOutcome.TooBig(decision.reason ?: "Too big for Command mode")
                        }

                        StepAction.ASK -> {
                            return@withTimeoutOrNull LoopOutcome.Asked(
                                question = decision.question ?: "Which one did you mean?",
                                providerLabel = decision.providerLabel,
                            )
                        }

                        StepAction.BLOCKED -> {
                            return@withTimeoutOrNull LoopOutcome.Stuck(
                                message = "I got stuck in ${appName(snapshot)}: ${decision.reason ?: "couldn't find the next control"}.",
                                steps = steps,
                            )
                        }

                        StepAction.TYPE_TEXT -> {
                            val nodeId = decision.targetNodeId
                            val words = decision.textToType ?: textToType
                            if (nodeId == null || words.isNullOrEmpty()) {
                                return@withTimeoutOrNull LoopOutcome.Stuck("I got stuck in ${appName(snapshot)} because there was no text field to type into.", steps)
                            }
                            val el = snapshot.elements.firstOrNull { it.id == nodeId }
                            if (el == null || el.password) {
                                return@withTimeoutOrNull LoopOutcome.Stuck("I won't read or type into a password field automatically.", steps)
                            }
                            onProgress("Typing into ${el.safeLabel.ifBlank { "field" }}")
                            val clickRes = execTool("click_node", buildJsonObject { put("node_id", nodeId) }, gesture = false)
                            if (clickRes is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            val typeRes =
                                execTool(
                                    "type_append_text",
                                    buildJsonObject {
                                        put("node_id", nodeId)
                                        put("text", words)
                                    },
                                    gesture = false,
                                )
                            steps++
                            return@withTimeoutOrNull when (typeRes) {
                                is ToolResult.Done -> LoopOutcome.Typed(words, steps, decision.providerLabel)
                                is ToolResult.Cancelled -> LoopOutcome.Cancelled
                                is ToolResult.Declined -> LoopOutcome.Stuck("I didn't type that.", steps)
                                is ToolResult.Failed -> LoopOutcome.Stuck("I got stuck trying to type in ${appName(snapshot)}: ${typeRes.failure.message}", steps)
                            }
                        }

                        StepAction.CLICK_NODE -> {
                            val nodeId = decision.targetNodeId ?: continue
                            val el = snapshot.elements.firstOrNull { it.id == nodeId }
                            if (el == null || el.password) {
                                excluded += nodeId
                                continue
                            }
                            val label = el.safeLabel.ifBlank { el.role }
                            if (decision.isRisky && !phoneAsks(label)) {
                                val ok = questions.confirm("Tap \"$label\" in ${appName(snapshot)}?")
                                if (!ok) {
                                    return@withTimeoutOrNull LoopOutcome.Stuck("Cancelled before tapping \"$label\".", steps)
                                }
                            }
                            onProgress("Tapping $label")
                            val res = execTool("click_node", buildJsonObject { put("node_id", nodeId) }, gesture = false)
                            steps++
                            history += "click:$label"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            if (res is ToolResult.Declined) return@withTimeoutOrNull LoopOutcome.Stuck("Cancelled before tapping \"$label\".", steps)
                            if (res is ToolResult.Failed) {
                                excluded += nodeId
                                lastActionChanged = false
                                noProgressStreak++
                                if (noProgressStreak >= cfg.maxNoProgressSteps) {
                                    return@withTimeoutOrNull LoopOutcome.Stuck(
                                        "I got stuck in ${appName(snapshot)} after $noProgressStreak tries because tapping \"$label\" didn't work.",
                                        steps,
                                    )
                                }
                                continue
                            }
                            val settled = settle(snapshot, cfg.settleTimeoutMs)
                            val changed = settled != null && !snapshot.samePage(settled)
                            lastActionChanged = changed
                            if (!changed) {
                                excluded += nodeId
                                noProgressStreak++
                                if (noProgressStreak >= cfg.maxNoProgressSteps) {
                                    return@withTimeoutOrNull LoopOutcome.Stuck(
                                        "I got stuck in ${appName(snapshot)} after $noProgressStreak tries because the screen stopped changing.",
                                        steps,
                                    )
                                }
                            } else {
                                noProgressStreak = 0
                            }
                        }

                        StepAction.SCROLL_DOWN, StepAction.SCROLL_UP -> {
                            val dir = if (decision.action == StepAction.SCROLL_DOWN) "down" else "up"
                            onProgress("Scrolling $dir")
                            val res =
                                execTool(
                                    "scroll",
                                    buildJsonObject { put("direction", dir) },
                                    gesture = true,
                                )
                            steps++
                            history += "scroll:$dir"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            val settled = settle(snapshot, cfg.settleTimeoutMs)
                            val changed = settled != null && !snapshot.samePage(settled)
                            lastActionChanged = changed
                            if (!changed) {
                                excluded += "scroll_$dir"
                                noProgressStreak++
                                if (noProgressStreak >= cfg.maxNoProgressSteps) {
                                    return@withTimeoutOrNull LoopOutcome.Stuck(
                                        "I got stuck in ${appName(snapshot)} because the screen stopped scrolling.",
                                        steps,
                                    )
                                }
                            } else {
                                noProgressStreak = 0
                            }
                        }

                        StepAction.PRESS_BACK -> {
                            onProgress("Going back")
                            val res = execTool("press_back", buildJsonObject {}, gesture = false)
                            steps++
                            history += "press_back"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            val settled = settle(snapshot, cfg.settleTimeoutMs)
                            lastActionChanged = settled != null && !snapshot.samePage(settled)
                            if (!lastActionChanged) excluded += "press_back"
                            noProgressStreak = if (lastActionChanged) 0 else noProgressStreak + 1
                            if (noProgressStreak >= cfg.maxNoProgressSteps) {
                                return@withTimeoutOrNull LoopOutcome.Stuck(
                                    "I got stuck in ${appName(snapshot)} because the screen stopped changing.",
                                    steps,
                                )
                            }
                        }

                        StepAction.PRESS_HOME -> {
                            onProgress("Going home")
                            val res = execTool("press_home", buildJsonObject {}, gesture = false)
                            steps++
                            history += "press_home"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            settle(snapshot, cfg.settleTimeoutMs)
                        }

                        StepAction.PRESS_ENTER -> {
                            onProgress("Pressing enter")
                            val res = execTool("press_key", buildJsonObject { put("key", "ENTER") }, gesture = false)
                            steps++
                            history += "press_enter"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            settle(snapshot, cfg.settleTimeoutMs)
                        }

                        StepAction.OPEN_APP -> {
                            val pkg = decision.targetPackage ?: continue
                            onProgress("Opening app")
                            val res = execTool("open_app", buildJsonObject { put("package_id", pkg) }, gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
                            steps++
                            history += "open_app:$pkg"
                            if (res is ToolResult.Cancelled) return@withTimeoutOrNull LoopOutcome.Cancelled
                            settle(snapshot, cfg.settleTimeoutMs)
                        }

                        StepAction.WAIT -> {
                            onProgress("Waiting")
                            delay(600L)
                            history += "wait"
                        }
                    }
                }
                val where = lastSnapshot?.let(::appName) ?: "the current app"
                LoopOutcome.Stuck(
                    message = "I stopped in $where after ${cfg.maxSteps} steps without finishing.",
                    steps = steps,
                )
            }

        return outcome ?: LoopOutcome.Stuck(
            message = "I ran out of time in ${lastSnapshot?.let(::appName) ?: "the current app"}.",
            steps = steps,
        )
    }

    private suspend fun observe(): ScreenSnapshot? {
        val callId = "cmd-obs-${UUID.randomUUID().toString().take(8)}"
        onActiveCall(callId)
        val res =
            try {
                tools.result(
                    ToolCall(
                        callId = callId,
                        name = "get_screen_state",
                        args = buildJsonObject {},
                    ),
                )
            } catch (e: CancellationException) {
                tools.cancel(callId)
                throw e
            } finally {
                onActiveCall(null)
            }
        if (res !is ToolResult.Done) return null
        return ScreenParser.parse(res.text)
    }

    private suspend fun settle(
        before: ScreenSnapshot,
        budgetMs: Long,
    ): ScreenSnapshot? {
        var waited = 0L
        var after: ScreenSnapshot? = null
        while (waited < budgetMs) {
            val pause = minOf(250L, budgetMs - waited)
            delay(pause)
            waited += pause
            currentCoroutineContext().ensureActive()
            after = observe()
            if (after != null && !before.samePage(after)) {
                touchArbiter.actionSettled()
                return after
            }
        }
        touchArbiter.actionSettled()
        return after
    }

    private suspend fun execTool(
        name: String,
        args: kotlinx.serialization.json.JsonObject,
        gesture: Boolean,
        holdMs: Long = TouchArbiter.HOLD_MS,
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
                touchArbiter.actionEnded(gesture, holdMs)
                onActiveCall(null)
            }
        onToolCall(call, res)
        return res
    }

    private fun appName(snap: ScreenSnapshot): String =
        snap.packageName.substringAfterLast('.').ifBlank { "this screen" }.replaceFirstChar { it.uppercase() }
}
