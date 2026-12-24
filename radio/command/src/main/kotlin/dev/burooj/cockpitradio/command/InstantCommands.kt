package dev.burooj.cockpitradio.command

/**
 * Obvious zero-network commands adapted from Skysurf's `Commands.kt` (~215 lines).
 * Anything not unambiguously matched here goes to the decision model chain.
 */
sealed interface InstantCommand {
    data object Stop : InstantCommand

    data class OpenApp(
        val appName: String,
        val explicitApp: Boolean = false,
    ) : InstantCommand

    data class SystemAction(
        val toolName: String,
        val spokenDone: String,
    ) : InstantCommand

    data class Scroll(
        val direction: String,
    ) : InstantCommand

    data class Volume(
        val mode: String,
    ) : InstantCommand

    data class Flashlight(
        val on: Boolean,
    ) : InstantCommand

    data object Battery : InstantCommand

    data class SetTimer(
        val seconds: Int,
    ) : InstantCommand

    data class SetAlarm(
        val hour: Int,
        val minute: Int,
    ) : InstantCommand

    /**
     * @property query who or what they are from. Null for all of them.
     * @property newest only the last one.
     */
    data class ReadNotifications(
        val query: String?,
        val newest: Boolean = false,
    ) : InstantCommand

    data class ReplyNotification(
        val target: String?,
        val text: String,
    ) : InstantCommand
}

object InstantCommands {
    private val leadingFiller =
        Regex(
            "^(?:no wait|wait no|oh wait|wait|actually|sorry|i mean|hmm|ok|okay|hey|hi|so|now|um|uh|well|" +
                "please|just|can you|could you|would you|will you|i want you to|i need you to) ",
        )
    private val trailingFiller = Regex(" (?:please|now|right now|for me|thanks|thank you)$")

    private val stopRe =
        Regex("^(?:(?:hang on|wait) )?(?:stop|cancel|never mind|nevermind|abort|halt|quiet|shut up|be quiet|stop it|stop that)(?: that| this| it| now)?$")
    private val homeRe = Regex("^(?:go |press |take me )?(?:home|to the home screen|home screen)$")
    private val backRe = Regex("^(?:go |press )?back(?: to the last screen| a screen)?$")
    private val recentsRe = Regex("^(?:show |open |go to )?(?:recents|recent apps|app switcher)$")
    private val quickSettingsRe = Regex("^(?:open |show |pull down |swipe down )?(?:the )?quick settings$")
    private val notifShadeRe = Regex("^(?:open |show |pull down )?(?:the )?notifications?(?: shade| panel| bar)?$")
    private val lockRe = Regex("^(?:lock(?: the| my)?(?: phone| screen)?|turn (?:the )?screen off|sleep)$")
    private val wakeRe = Regex("^(?:wake(?: up)?(?: the| my)?(?: phone| screen)?|turn (?:the )?screen on)$")
    private val dismissKbRe = Regex("^(?:dismiss|hide|close) (?:the )?keyboard$")

    private val volUpRe = Regex("^(?:turn |make )?(?:the )?(?:volume|sound)(?: up| louder| higher)|^turn up (?:the )?(?:volume|sound)|^louder$|^too quiet$")
    private val volDownRe = Regex("^(?:turn |make )?(?:the )?(?:volume|sound)(?: down| quieter| lower)|^turn down (?:the )?(?:volume|sound)|^quieter$|^(?:it s |it is )?too loud$")
    private val volSetRe = Regex("^(?:set |turn |put )?(?:the )?(?:volume|sound) (?:to |at )?([0-9]{1,3}|[a-z]+(?: [a-z]+)?) percent$|^(?:set |turn |put )?(?:the )?(?:volume|sound) (?:to |at )?([0-9]{1,3}|[a-z]+(?: [a-z]+)?)$")
    private val muteRe = Regex("^(?:mute(?: the| my)?(?: phone| sound| volume)?|silence(?: the| my)? phone|silent mode)$")
    private val unmuteRe = Regex("^(?:unmute(?: the| my)?(?: phone| sound| volume)?|sound on|turn (?:the )?sound(?: back)? on)$")

    private val torchOnRe = Regex("^(?:turn |switch )?on (?:the |my )?(?:flash ?light|torch)|^(?:turn |switch )?(?:the |my )?(?:flash ?light|torch) on$")
    private val torchOffRe = Regex("^(?:turn |switch )?off (?:the |my )?(?:flash ?light|torch)|^(?:turn |switch )?(?:the |my )?(?:flash ?light|torch) off$")

    private val batteryRe = Regex("^(?:what s |what is )?(?:my |the )?battery(?: level| percent| percentage| status)?$|^how much (?:battery|charge)(?: is left| do i have| have i got left)?$")
    private val scrollRe = Regex("^scroll (up|down|left|right)(?: a (?:little )?bit)?$")

    private val timerRe = Regex("^(?:set |start )?(?:a )?timer(?: for)? ([0-9]+|[a-z]+(?: [a-z]+)?) (seconds?|minutes?|hours?)$|^start a ([0-9]+|[a-z]+(?: [a-z]+)?) (second|minute|hour) timer$")
    private val alarmPartPastRe = Regex("^(?:set |create )?(?:an )?alarm(?: for)? (quarter|half) past ([0-9]{1,2}|[a-z]+)(?: (am|pm|a m|p m|in the morning|in the evening|at night))?$")
    private val alarmRe =
        Regex(
            "^(?:(?:set |create )?(?:an )?alarm(?: for| at)?|wake me(?: up)?(?: at| for)?) " +
                "([0-9]{1,2}|[a-z]+)" +
                "(?:[ :]+([0-9]{1,2}|(?!am\\b|pm\\b|a m\\b|p m\\b|in the\\b|at night\\b)[a-z]+" +
                "(?: (?!am\\b|pm\\b|a m\\b|p m\\b|in the\\b|at night\\b)[a-z]+)?))?" +
                "(?: (am|pm|a m|p m|in the morning|in the evening|at night))?$",
        )

    private val readNotifAllRe = Regex("^(?:read|check|what are)(?: me)? (?:my |the )?(?:notifications?|messages?)$")
    private val readNotifMatchRe =
        Regex("^(?:read|check)(?: me)? (?:the |a |my )?(?:message|notification|text) from (.+)$|^read(?: me)? (.+?) s (?:message|notification|text)$|^read(?: me)? (.+?) (?:message|notification|text)$")
    private val lastRe = Regex("^(?:(?:the|my) )?(?:very )?(?:last|latest|newest|new|most recent)$")
    private val replyNotifRe =
        Regex("^reply to (.+?) (?:saying|that|with) (.+)$")

    private val openAppRe =
        Regex(
            "^(?:open|launch|start|go to|take me to|bring up|pull up|switch to)(?: up)? " +
                "(?:(?:the |my |an? )?(app(?:lication)? (?:called|named) )|(?:the |my ))?(.+)$",
        )
    private val complexGlue = Regex("\\b(?:and|then|type|write|enter|put|search|find|send|reply|email|summarize|move|create|because)\\b")

    private val ones =
        mapOf(
            "zero" to 0, "oh" to 0, "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3,
            "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
            "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14,
            "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
        )
    private val tens =
        mapOf(
            "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
            "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
        )

    fun plain(raw: String): String {
        var t = normalizeLabel(raw)
        while (true) {
            val next = t.replace(leadingFiller, "").replace(trailingFiller, "")
            if (next == t) break
            t = next
        }
        return t
    }

    fun match(raw: String): InstantCommand? {
        val text = plain(raw)
        if (text.isEmpty()) return null

        if (stopRe.matches(text)) return InstantCommand.Stop
        if (homeRe.matches(text)) return InstantCommand.SystemAction("press_home", "Home.")
        if (backRe.matches(text)) return InstantCommand.SystemAction("press_back", "Back.")
        if (recentsRe.matches(text)) return InstantCommand.SystemAction("press_recents", "Recent apps.")
        if (quickSettingsRe.matches(text)) return InstantCommand.SystemAction("open_quick_settings", "Quick settings.")
        if (notifShadeRe.matches(text)) return InstantCommand.SystemAction("open_notifications", "Notifications.")
        if (lockRe.matches(text)) return InstantCommand.SystemAction("lock_screen", "Locked.")
        if (wakeRe.matches(text)) return InstantCommand.SystemAction("wake_screen", "Awake.")
        if (dismissKbRe.matches(text)) return InstantCommand.SystemAction("dismiss_keyboard", "Keyboard hidden.")

        if (volUpRe.matches(text)) return InstantCommand.Volume("up")
        if (volDownRe.matches(text)) return InstantCommand.Volume("down")
        volSetRe.matchEntire(text)?.let { m ->
            val rawNum = m.groupValues[1].ifBlank { m.groupValues[2] }
            val pct = parseNumber(rawNum)?.coerceIn(0, 100) ?: return@let
            return InstantCommand.Volume(pct.toString())
        }
        if (muteRe.matches(text)) return InstantCommand.Volume("mute")
        if (unmuteRe.matches(text)) return InstantCommand.Volume("unmute")

        if (torchOnRe.matches(text)) return InstantCommand.Flashlight(true)
        if (torchOffRe.matches(text)) return InstantCommand.Flashlight(false)
        if (batteryRe.matches(text)) return InstantCommand.Battery

        scrollRe.matchEntire(text)?.let { return InstantCommand.Scroll(it.groupValues[1]) }

        timerRe.matchEntire(text)?.let { m ->
            val numRaw = m.groupValues[1].ifBlank { m.groupValues[3] }
            val unitRaw = m.groupValues[2].ifBlank { m.groupValues[4] }
            val value = parseNumber(numRaw) ?: return@let
            val factor =
                when {
                    unitRaw.startsWith("second") -> 1
                    unitRaw.startsWith("minute") -> 60
                    else -> 3600
                }
            return InstantCommand.SetTimer(value * factor)
        }

        alarmPartPastRe.matchEntire(text)?.let { m ->
            val min = if (m.groupValues[1] == "quarter") 15 else 30
            val hour = parseNumber(m.groupValues[2]) ?: return@let
            return adjustAlarmHour(hour, min, m.groupValues[3])
        }

        alarmRe.matchEntire(text)?.let { m ->
            val hour = parseNumber(m.groupValues[1]) ?: return@let
            val min = if (m.groupValues[2].isBlank()) 0 else (parseNumber(m.groupValues[2]) ?: return@let)
            return adjustAlarmHour(hour, min, m.groupValues[3])
        }

        replyNotifRe.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            val body = extractReplyBody(raw, target) ?: m.groupValues[2].trim()
            if (body.isNotBlank()) return InstantCommand.ReplyNotification(target, body)
        }

        if (readNotifAllRe.matches(text)) return InstantCommand.ReadNotifications(null)
        readNotifMatchRe.matchEntire(text)?.let { m ->
            val who = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim()
            if (who != null && lastRe.matches(who)) return InstantCommand.ReadNotifications(null, newest = true)
            if (who != null && who !in setOf("my", "the", "this", "that")) {
                return InstantCommand.ReadNotifications(who)
            }
        }

        openAppRe.matchEntire(text)?.let { m ->
            val explicitAppWord = m.groupValues[1].isNotBlank()
            val name = m.groupValues[2].trim()
            if (name.isBlank() || name in setOf("that", "this", "it", "that thing", "this thing")) return null
            if (name != "email" && name != "my email" && complexGlue.containsMatchIn(name)) return null
            if (name.split(' ').size > 4) return null
            val isExplicit = explicitAppWord || name.endsWith(" app")
            return InstantCommand.OpenApp(name, explicitApp = isExplicit)
        }

        return null
    }

    private fun adjustAlarmHour(
        rawHour: Int,
        minute: Int,
        partRaw: String,
    ): InstantCommand.SetAlarm? {
        if (rawHour > 23 || minute > 59) return null
        val part = partRaw.replace(" ", "")
        var hour = rawHour
        if (hour < 12 && (part == "pm" || part == "intheevening" || part == "atnight")) hour += 12
        if (hour == 12 && (part == "am" || part == "inthemorning")) hour = 0
        return InstantCommand.SetAlarm(hour, minute)
    }

    /** What comes after [target] in [raw], just as he said it. */
    private fun extractReplyBody(
        raw: String,
        target: String,
    ): String? {
        val whom = target.split(' ').joinToString("""\W+""") { Regex.escape(it) }
        val m = Regex("""\b$whom\W+(?:saying|that|with)\b[,:]?\s+(.+)$""", RegexOption.IGNORE_CASE).find(raw.trim())
        return m?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    /** Parses digits or English number words (including compounds like "twenty five" or "one hundred"). */
    fun parseNumber(raw: String): Int? {
        val s = raw.trim().lowercase()
        s.toIntOrNull()?.let { return it }
        ones[s]?.let { return it }
        tens[s]?.let { return it }
        if (s == "hundred" || s == "one hundred") return 100
        val parts = s.split(' ').filter { it.isNotBlank() }
        if (parts.size == 2) {
            val t = tens[parts[0]]
            val o = ones[parts[1]]
            if (t != null && o != null && o in 1..9) return t + o
        }
        return null
    }
}
