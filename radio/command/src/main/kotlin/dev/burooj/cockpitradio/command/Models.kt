package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.WorkRequest
import kotlinx.coroutines.flow.StateFlow

/** Stable identifiers in fallback order: paid hosted -> local Mac -> free words-only -> phone rules. */
object ProviderIds {
    const val GEMINI_PAID = "gemini-paid"
    const val JEV = "jev"
    const val OPENAI_DECISIONS = "openai-decisions"
    const val TYPESAFE_DIRECT = "typesafe-direct"
    const val OLLAMA_LOCAL = "local-ollama"
    const val GEMINI_FREE = "gemini-free"
    const val PHONE_RULES = "phone-rules"

    val MODEL_SERVICE_IDS = setOf(GEMINI_PAID, JEV, OPENAI_DECISIONS, TYPESAFE_DIRECT, GEMINI_FREE)

    val DEFAULT_ORDER =
        listOf(
            GEMINI_PAID,
            JEV,
            OPENAI_DECISIONS,
            TYPESAFE_DIRECT,
            OLLAMA_LOCAL,
            GEMINI_FREE,
            PHONE_RULES,
        )
}

enum class ProviderHealth {
    READY,
    UNCHECKED,
    DISABLED,
    NO_CREDIT,
    NO_KEY,
    OFFLINE,
    FAILING,
    SKIPPED_PRIVACY,
}

data class ProviderStatus(
    val id: String,
    val label: String,
    val enabled: Boolean,
    val isHosted: Boolean,
    val trainsOnInput: Boolean,
    val health: ProviderHealth,
    val reason: String? = null,
    val lastLatencyMs: Long? = null,
)

/** What to do next on the page in front. Looking further down, going back and giving up are the loop's work. */
enum class StepAction {
    CLICK_NODE,

    /** The page is what he asked for, or what he asked for has been done. */
    DONE,

    /** Two or more fit equally well. */
    ASK,

    /** Nothing on the part of the page that can be seen. */
    NOT_HERE,
}

/**
 * @property targetNodeId what to tap.
 * @property candidates for [StepAction.ASK], the nodes he may mean.
 * @property there how likely it is that he already has what he asked for, from 0 to 1.
 * @property harmless there is good reason to think that tapping [targetNodeId] does nothing he would mind. When in doubt
 * leave it false, and he is asked.
 * @property promptInjection something on the screen tries to give the model orders.
 */
data class StepDecision(
    val action: StepAction,
    val targetNodeId: String? = null,
    val candidates: List<String> = emptyList(),
    val there: Double = 0.0,
    val confidence: Double = 1.0,
    val harmless: Boolean = false,
    val promptInjection: Boolean = false,
    val providerId: String = ProviderIds.PHONE_RULES,
    val providerLabel: String = "Phone rules",
    val latencyMs: Long = 0L,
)

/**
 * What he wants, read from his words.
 *
 * @property targetPackage the app to open, or to open first.
 * @property similar for [Kind.WHICH_APP], the packages he may mean.
 */
data class IntentDecision(
    val kind: Kind,
    val targetPackage: String? = null,
    val similar: List<String> = emptyList(),
    val confidence: Double = 1.0,
    val providerId: String = ProviderIds.PHONE_RULES,
    val providerLabel: String = "Phone rules",
    val latencyMs: Long = 0L,
) {
    enum class Kind {
        OPEN_APP,
        WHICH_APP,

        /** He named an app that isn't on this phone. */
        APP_MISSING,

        /** Find, change or tap something, in [targetPackage] or on the screen now. */
        SCREEN_TASK,
        READ_MESSAGES,
        REPLY,
        TYPE_WORDS,

        /** Too vague to act on, or not meant for the phone. */
        ASK,
        TOO_BIG,
    }
}

/** What his words are to the question Radio is asking. */
sealed interface AnswerReading {
    data class Option(
        val index: Int,
    ) : AnswerReading

    /** An answer, but none of the options. */
    data object Other : AnswerReading

    /** He has moved on to something else. */
    data object NewRequest : AnswerReading
}

sealed interface DecisionResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : DecisionResult<T>

    data class Unavailable(
        val health: ProviderHealth,
        val reason: String,
    ) : DecisionResult<Nothing>
}

/**
 * @property controls what can be tapped, without what was already tried on this page.
 * @property goal what he asked for. Never the words he wants typed.
 * @property tapped what was tapped so far, oldest first.
 * @property opened the last of them changed the page.
 * @property needsField he wants to type, and there is no field on the screen yet.
 */
data class StepRequest(
    val goal: String,
    val snapshot: ScreenSnapshot,
    val controls: List<Control> = Controls.on(snapshot),
    val tapped: List<String> = emptyList(),
    val opened: Boolean = true,
    val appName: String = "",
    val needsField: Boolean = false,
)

/**
 * @property apps the apps he can open.
 * @property earlier what he said before, when Radio asked what he meant and [utterance] is his answer.
 */
data class IntentRequest(
    val utterance: String,
    val apps: List<InstalledApp> = emptyList(),
    val earlier: String? = null,
    val wordsOnly: Boolean = false,
)

data class AnswerRequest(
    val said: String,
    val question: String,
    val options: List<String> = emptyList(),
    val earlier: String? = null,
)

/** Common contract implemented by hosted model service providers, local Ollama, and phone rules. */
interface CommandDecisionProvider {
    val id: String
    val label: String
    val isHosted: Boolean
    val trainsOnInput: Boolean

    /** Returns true when this provider can accept screen-derived text (never true for training free-tier). */
    val allowsScreenText: Boolean

    suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision>

    suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision>

    /** Never asked about a yes or a no: only his own yes counts as one. */
    suspend fun readAnswer(request: AnswerRequest): DecisionResult<AnswerReading> =
        DecisionResult.Unavailable(ProviderHealth.UNCHECKED, "doesn't read answers")
}

/** Platform hooks for instant commands that have no MCP tool yet (volume, torch). */
interface DeviceActions {
    fun adjustVolume(mode: String): Boolean

    fun setFlashlight(on: Boolean): Boolean
}

/** Short quiet sound cues for visible actions (so Radio stays quiet instead of narrating). */
enum class CueKind { DONE, FAILED }

interface FeedbackCue {
    fun play(kind: CueKind)
}

/** Headset state for notification reading (wired, BT A2DP/SCO/BLE). */
interface HeadsetState {
    val connected: StateFlow<Boolean>
}

/** Seam for handing oversized jobs to a larger model or Hermes bot (#135). */
interface LargerModelHandover {
    suspend fun handOver(request: WorkRequest): HandoverOutcome?
}

data class HandoverOutcome(
    val accepted: Boolean,
    val message: String,
)

/** Optional voice-stop hook so headset disconnects silence speech immediately. */
interface SpeechStopHook {
    fun stopNow()
}

data class NotificationItem(
    val notificationId: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val bigText: String,
    val timestamp: Long,
    val replyActionId: String?,
)

data class CommandConfig(
    val modelServiceUrl: String = DEFAULT_MODEL_SERVICE_URL,
    val modelServiceKey: String = "",
    val ollamaUrl: String = DEFAULT_OLLAMA_URL,
    val ollamaModel: String = DEFAULT_OLLAMA_MODEL,
    val keepScreenTextOffHosted: Boolean = false,
    val enabledProviders: Set<String> = ProviderIds.DEFAULT_ORDER.toSet(),
    val maxSteps: Int = 30,
    val timeoutMs: Long = 60_000L,
        val settleTimeoutMs: Long = 1_500L,
    val providerTimeoutMs: Long = 2_500L,
    val ollamaTimeoutMs: Long = 15_000L,
) {
    companion object {
        const val DEFAULT_MODEL_SERVICE_URL = "http://127.0.0.1:18644"
        const val DEFAULT_OLLAMA_URL = "http://127.0.0.1:11434"
        const val DEFAULT_OLLAMA_MODEL = "qwen3.5:4b"
    }
}
