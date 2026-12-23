package dev.burooj.cockpitradio.command

/**
 * Obvious zero-network commands adapted from Skysurf's `Commands.kt` (~190 lines).
 * Anything not unambiguously matched here goes to the decision model chain.
 */
sealed interface InstantCommand {
    data object Stop : InstantCommand

    data class OpenApp(
        val appName: String,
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

    data class ReadNotifications(
        val query: String?,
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
        Regex("^(?:stop|cancel|never mind|nevermind|abort|halt|quiet|shut up|be quiet|stop it|stop that)(?: that| this| it| now)?$")
    private val homeRe = Regex("^(?:go |press )?(?:home|to the home screen|home screen)$")
    private val backRe = Regex("^(?:go |press )?back$")
    private val recentsRe = Regex("^(?:show |open |go to )?(?:recents|recent apps|app switcher)$")
    private val quickSettingsRe = Regex("^(?:open |show |pull down |swipe down )?(?:the )?quick settings$")
    private val notifShadeRe = Regex("^(?:open |show |pull down )?(?:the )?notifications?(?: shade| panel| bar)?$")
    private val lockRe = Regex("^(?:lock(?: the| my)?(?: phone| screen)?|turn (?:the )?screen off|sleep)$")
    private val wakeRe = Regex("^(?:wake(?: up)?(?: the| my)?(?: phone| screen)?|turn (?:the )?screen on)$")
    private val dismissKbRe = Regex("^(?:dismiss|hide|close) (?:the )?keyboard$")

    private val volUpRe = Regex("^(?:turn |make )?(?:the )?(?:volume|sound)(?: up| louder| higher)|^turn up (?:the )?(?:volume|sound)|^louder$")
    private val volDownRe = Regex("^(?:turn |make )?(?:the )?(?:volume|sound)(?: down| quieter| lower)|^turn down (?:the )?(?:volume|sound)|^quieter$")
    private val volSetRe = Regex("^(?:set |turn |put )?(?:the )?(?:volume|sound) (?:to |at )?(\\d{1,3})(?: percent)?$")
    private val muteRe = Regex("^(?:mute(?: the| my)?(?: phone| sound| volume)?|silence(?: the| my)? phone|silent mode)$")
    private val unmuteRe = Regex("^(?:unmute(?: the| my)?(?: phone| sound| volume)?|sound on|turn (?:the )?sound(?: back)? on)$")

    private val torchOnRe = Regex("^(?:turn |switch )?on (?:the |my )?(?:flash ?light|torch)|^(?:turn |switch )?(?:the |my )?(?:flash ?light|torch) on$")
    private val torchOffRe = Regex("^(?:turn |switch )?off (?:the |my )?(?:flash ?light|torch)|^(?:turn |switch )?(?:the |my )?(?:flash ?light|torch) off$")

    private val batteryRe = Regex("^(?:what s |what is )?(?:my |the )?battery(?: level| percent| percentage| status)?$|^how much battery(?: is left| do i have)?$")
    private val scrollRe = Regex("^scroll (up|down|left|right)$")

    private val timerRe = Regex("^(?:set |start )?(?:a )?timer(?: for)? (\\d+|[a-z]+(?: [a-z]+)?) (seconds?|minutes?|hours?)$")
    private val alarmRe = Regex("^(?:set |create )?(?:an )?alarm(?: for)? (\\d{1,2})(?:[ :]+(\\d{1,2}))?(?:\\s*(am|pm|a m|p m))?$")

    private val readNotifAllRe = Regex("^(?:read|check|what are)(?: me)? (?:my |the )?(?:notifications?|messages?)$")
    private val readNotifMatchRe =
        Regex("^(?:read|check)(?: me)? (?:the )?(?:message|notification|text) from (.+)$|^read (.+?) s (?:message|notification|text)$|^read (.+?) (?:message|notification|text)$")
    private val replyNotifRe =
        Regex("^reply to (.+?) (?:saying|that|with) (.+)$")

    private val openAppRe = Regex("^(?:open|launch|start|go to)(?: up)? (?:the |my )?(.+)$")

    // Multi-clause or complex requests should NOT be swallowed by OpenApp.
    private val complexGlue = Regex("\\b(?:and|then|type|write|search|find|send|reply|email|summarize|move|create|because)\\b")

    private val wordNumbers =
        mapOf(
            "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
            "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11,
            "twelve" to 12, "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40,
            "forty five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90,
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
        volSetRe.matchEntire(text)?.let {
            val pct = it.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return InstantCommand.Volume(pct.toString())
        }
        if (muteRe.matches(text)) return InstantCommand.Volume("mute")
        if (unmuteRe.matches(text)) return InstantCommand.Volume("unmute")

        if (torchOnRe.matches(text)) return InstantCommand.Flashlight(true)
        if (torchOffRe.matches(text)) return InstantCommand.Flashlight(false)
        if (batteryRe.matches(text)) return InstantCommand.Battery

        scrollRe.matchEntire(text)?.let { return InstantCommand.Scroll(it.groupValues[1]) }

        timerRe.matchEntire(text)?.let { m ->
            val value = parseNumber(m.groupValues[1]) ?: return@let
            val factor =
                when {
                    m.groupValues[2].startsWith("second") -> 1
                    m.groupValues[2].startsWith("minute") -> 60
                    else -> 3600
                }
            return InstantCommand.SetTimer(value * factor)
        }

        alarmRe.matchEntire(text)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3].replace(" ", "")
            if (hour > 23 || minute > 59) return@let
            if (hour < 12 && ampm == "pm") hour += 12
            if (hour == 12 && ampm == "am") hour = 0
            return InstantCommand.SetAlarm(hour, minute)
        }

        // Keep original casing for reply message body.
        replyNotifRe.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim()
            val body = extractReplyBody(raw) ?: m.groupValues[2].trim()
            if (body.isNotBlank()) return InstantCommand.ReplyNotification(target, body)
        }

        if (readNotifAllRe.matches(text)) return InstantCommand.ReadNotifications(null)
        readNotifMatchRe.matchEntire(text)?.let { m ->
            val who = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim()
            if (who != null && who !in setOf("my", "the", "this", "that")) {
                return InstantCommand.ReadNotifications(who)
            }
        }

        openAppRe.matchEntire(text)?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.isBlank() || name in setOf("that", "this", "it", "that thing", "this thing")) return null
            if (complexGlue.containsMatchIn(name)) return null
            if (name.split(' ').size > 4) return null
            return InstantCommand.OpenApp(name)
        }

        return null
    }

    private fun extractReplyBody(raw: String): String? {
        val m = Regex("""\b(?:saying|that|with)\s+(.+)$""", RegexOption.IGNORE_CASE).find(raw.trim())
        return m?.groupValues?.get(1)?.trim()?.trimEnd('.', '!', '?')?.takeIf { it.isNotBlank() }
    }

    private fun parseNumber(s: String): Int? = s.toIntOrNull() ?: wordNumbers[s]
}
