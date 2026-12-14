package dev.burooj.cockpitradio.call

/**
 * Starting a call by voice (T-220; spec user stories 1 to 8): "Hey Otto", "Hey Radio". Pure rules,
 * no Android, so the policy that decides when the microphone may be open is tested on a plain JVM.
 *
 * Three things live here:
 *  - [ListeningPolicy]: the one place that says whether wake listening may capture the microphone;
 *  - [WakeListener]: owns that capture, and opens it only when the policy says so;
 *  - [WakeRouting]: which bot a wake phrase reaches.
 *
 * A wake phrase only ever starts a call. It never starts a hand-off (ADR 0002): a hand-off is the
 * call engine's, from the judge, once a call is open.
 */

/** The Feel switch for wake listening (spec user story 8). */
enum class WakeListening {
    /** The default: listen only while a headset or the car is connected. */
    WithHeadset,

    /** Listen whenever Radio can. Costs battery and shows the microphone indicator all day. */
    Always,

    /** Never listen. */
    Off,
}

/** What the phone is doing, as far as the listening policy is concerned. */
data class ListeningInputs(
    val setting: WakeListening = WakeListening.WithHeadset,
    /** A headset (wired, Bluetooth or USB) or the car is connected. */
    val headsetOrCar: Boolean = false,
    /** Radio holds the microphone permission. */
    val micAllowed: Boolean = false,
    /** A call is running: it owns the microphone, and the call's own spotter hears its commands. */
    val callRunning: Boolean = false,
)

object ListeningPolicy {
    /**
     * Whether wake listening may capture the microphone. With no headset and the default setting it
     * may not, however the other inputs stand: the default is "no capture at all", not "capture and
     * throw it away".
     */
    fun shouldListen(inputs: ListeningInputs): Boolean = when {
        !inputs.micAllowed || inputs.callRunning -> false
        else -> when (inputs.setting) {
            WakeListening.Off -> false
            WakeListening.Always -> true
            WakeListening.WithHeadset -> inputs.headsetOrCar
        }
    }
}

/** An open microphone capture for wake listening. Closing it releases the microphone. */
fun interface WakeCapture : AutoCloseable

/** The bot a wake phrase reaches, with the name to show on the call. */
data class WakeTarget(val botId: String, val botName: String)

/**
 * Owns wake listening's microphone. The capture is opened through [openCapture] and nowhere else,
 * and only from [update], and only when [ListeningPolicy] says so: with no headset and the default
 * setting [openCapture] is never called. That is the whole guarantee, so it is the whole of what the
 * unit tests check.
 *
 * [openCapture] answers null when the microphone couldn't be opened; the listener then stays shut
 * until the next [update]. [onWake] starts the call for the target and says whether it did.
 *
 * Once a phrase is heard the capture closes at once, so the call can have the microphone, and the
 * listener stays shut until [update] reports that call running and then over.
 */
class WakeListener(
    private val openCapture: () -> WakeCapture?,
    private val onWake: (WakeTarget) -> Boolean,
) {
    private var capture: WakeCapture? = null
    private var inputs = ListeningInputs()

    // Between a phrase being heard and its call being reported running, nothing may reopen the capture.
    private var waking = false

    /** Whether the microphone is open for wake listening now. */
    @get:Synchronized
    val listening: Boolean get() = capture != null

    /** The phone's state changed (or is being reported again): open or close the capture to match. */
    @Synchronized
    fun update(next: ListeningInputs) {
        inputs = next
        if (next.callRunning) waking = false
        if (ListeningPolicy.shouldListen(next) && !waking) {
            if (capture == null) capture = openCapture()
        } else {
            closeCapture()
        }
    }

    /**
     * The keyword spotter heard [target]'s wake phrase. Ignored unless the capture is open, so a hit
     * that arrives after it closed (a late callback) starts nothing.
     */
    fun heard(target: WakeTarget) {
        val started = synchronized(this) {
            if (capture == null) return
            closeCapture()
            waking = true
            true
        }
        if (started && !onWake(target)) {
            // The call couldn't start (no service, no permission): listen again if the policy still says to.
            synchronized(this) {
                waking = false
                update(inputs)
            }
        }
    }

    /** Close the capture, whatever the inputs say (the service is stopping). */
    @Synchronized
    fun shutDown() {
        waking = false
        closeCapture()
    }

    private fun closeCapture() {
        capture?.let { runCatching { it.close() } }
        capture = null
    }
}

/** One wake phrase, as the keyword bundle lists it: the words, and the bot they reach. */
data class WakePhrase(val phrase: String, val botId: String, val botName: String)

object WakeRouting {
    /** Hermes, the messenger, answers to these as well as to his own name (spec user story 3). */
    const val HERMES_ID = "hermes"
    val HERMES_PHRASES = listOf("hey radio", "hey cockpit", "hey cpr", "hey hermes")

    /** The bot [heard] reaches, by the phrase the spotter heard (case and spacing aside), or null for a phrase not in [table]. */
    fun target(heard: String, table: List<WakePhrase>): WakeTarget? {
        val words = heard.lowercase().trim().split(Regex("\\s+")).joinToString(" ")
        return table.firstOrNull { it.phrase == words }?.let { WakeTarget(it.botId, it.botName) }
    }
}
