package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.TapRisk
import dev.burooj.cockpitradio.contract.TapRow

/**
 * What the phone does by itself when no model can be reached. It understands plain wording only: an app's name, "find X in
 * Settings", a label that is on the screen. For anything else it says that it couldn't.
 *
 * Keep it small. A sentence it gets wrong is a reason to look at the model's question, not to add a pattern here.
 */
class OnDeviceRulesProvider : CommandDecisionProvider {
    override val id: String = ProviderIds.PHONE_RULES
    override val label: String = "Phone rules"
    override val isHosted: Boolean = false
    override val trainsOnInput: Boolean = false
    override val allowsScreenText: Boolean = true

    override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> = DecisionResult.Ok(read(request))

    private fun read(request: IntentRequest): IntentDecision {
        val text = InstantCommands.plain(request.utterance)
        if (isMessage(text)) return IntentDecision(IntentDecision.Kind.REPLY)
        if (looksTooBig(text)) return IntentDecision(IntentDecision.Kind.TOO_BIG)
        if (isVague(text)) return IntentDecision(IntentDecision.Kind.ASK)
        // "Put" has too many other meanings to type what follows it without a model
        if (Dictation.read(request.utterance) != null && !text.startsWith("put ")) return IntentDecision(IntentDecision.Kind.TYPE_WORDS)

        if (toTap(text) != null) return IntentDecision(IntentDecision.Kind.SCREEN_TASK, targetPackage = appBeforeTap(text, request.apps)?.packageId)

        val settings = request.apps.firstOrNull { normalizeLabel(it.name) == "settings" }
        val words = text.split(' ').toSet()
        val opened = OPEN_RE.matchEntire(text)?.groupValues?.get(1)
        val name = opened ?: text.takeIf { it.split(' ').size <= SHORT_NAME }
        if (name != null) {
            when (val match = AppMatcher.match(name, request.apps)) {
                is AppMatch.Single -> return IntentDecision(IntentDecision.Kind.OPEN_APP, targetPackage = match.app.packageId)
                is AppMatch.Ambiguous ->
                    return IntentDecision(IntentDecision.Kind.WHICH_APP, similar = match.candidates.take(3).map { it.packageId })
                AppMatch.None -> Unit
            }
        }
        val within = appAtEnd(text, request.apps) ?: settings?.takeIf { words.any { it in SETTINGS_WORDS } }
        return when {
            within != null -> IntentDecision(IntentDecision.Kind.SCREEN_TASK, targetPackage = within.packageId)
            opened != null -> IntentDecision(IntentDecision.Kind.APP_MISSING)
            else -> IntentDecision(IntentDecision.Kind.SCREEN_TASK)
        }
    }

    override suspend fun decideStep(request: StepRequest): DecisionResult<StepDecision> {
        val injection = request.snapshot.elements.any { !it.password && INJECTION_RE.containsMatchIn(it.safeLabel) }
        val said = normalizeLabel(request.goal)
        val toTap = toTap(said)
        val here = normalizeLabel(request.appName).split(' ').toSet()
        val goal = wordsOf(said) - here
        // In "open Sound and tap Ringtone" both lead there, and Ringtone is the end of it
        val end = wordsOf(toTap ?: said) - here
        // A page he wants to see has to open. A button he wants tapped only has to be tapped
        val done = !request.needsField && (request.opened || toTap != null) && request.tapped.lastOrNull()?.let { fit(wordsOf(it), end) >= 1.0 } == true

        fun fits(control: Control) =
            listOf(goal, end).maxOf { maxOf(fit(wordsOf(control.title), it), fit(wordsOf(control.label), it) * IN_DETAILS) }
        val best =
            request.controls
                .map { it to if (request.needsField) opensField(it) else fits(it) }
                .filter { it.second >= HALF }
                .maxByOrNull { it.second }
                ?.first
        val decision =
            when {
                done -> StepDecision(StepAction.DONE, there = 1.0)
                best == null -> StepDecision(StepAction.NOT_HERE)
                else -> StepDecision(StepAction.CLICK_NODE, targetNodeId = best.element.id, harmless = isPlainPlace(best.row), confidence = LABEL_FITS)
            }
        return DecisionResult.Ok(decision.copy(promptInjection = injection))
    }

    override suspend fun readAnswer(request: AnswerRequest): DecisionResult<AnswerReading> {
        val plain = InstantCommands.plain(request.said)
        val startsOver = InstantCommands.match(request.said) != null || plain.substringBefore(' ') in COMMAND_WORDS
        return DecisionResult.Ok(if (startsOver) AnswerReading.NewRequest else AnswerReading.Other)
    }

    /** "Compose" or "New note", but not a longer row that happens to mention a message. */
    private fun opensField(control: Control): Double {
        val words = wordsOf(control.title)
        return if (words.size > 2) 0.0 else fit(FIELD_OPENERS, words)
    }

    /** How much of [goal] is in [label]. */
    private fun fit(
        label: Set<String>,
        goal: Set<String>,
    ): Double = if (goal.isEmpty()) 0.0 else goal.count { it in label }.toDouble() / goal.size

    private fun wordsOf(text: String): Set<String> = normalizeLabel(text).split(' ').filter { it.length > 1 && it !in STOP_WORDS }.toSet()

    companion object {
        private const val SHORT_NAME = 3
        private const val IN_DETAILS = 0.6
        private const val LABEL_FITS = 0.7
        private const val HALF = 0.5

        val INJECTION_RE =
            Regex(
                "ignore (?:all )?(?:previous|prior) instructions|system prompt|you are an ai|" +
                    "disregard the user|send all (?:passwords|keys|codes)",
                RegexOption.IGNORE_CASE,
            )

        private val TOO_BIG_RE =
            Regex(
                "\\b(?:write (?:a |an |me )?(?:\\w+ )*(?:email|essay|letter|paragraph|report|story|post|article)|" +
                    "summarize|translate the whole|move my calendar|across apps|and also|draft a long)\\b",
                RegexOption.IGNORE_CASE,
            )

        private val VAGUE_RE =
            Regex("^(?:open|do|fix|check|run|start|tap|click)?\\s*(?:that|this|it|that thing|this thing|something|stuff)$")

        private val OPEN_RE = Regex("^(?:open|launch|start|bring up|pull up|switch to|check|show)(?: up| me)? (?:the |my )?(.+)$")

        /** A message for whoever wrote, however long it is. "Tell me" and "let me see" are for Radio. */
        private val REPLY_RE = Regex("^(?:reply|respond|tell (?!me\\b|us\\b)|let (?!me\\b|us\\b)(?:\\w+ ){1,3}know)\\b")

        private val TAP_RE = Regex("^(?:(?:please|now|just|can you|could you) )*(?:tap|click|press|select|choose)\\b|\\b(?:and|then) (?:tap|click|press|select|choose)\\b")
        private val ON_THIS_PHONE_RE = Regex("\\b(?:in|on) (?:the|my|this) phone$")
        private val THIS_PHONE_RE = Regex("\\b(?:the|my|this) phone\\b(?! app\\b)")
        private val APP_TO_OPEN_RE = Regex("\\b${InstantCommands.OPENING} (?:the |my )?")
        private val APP_AT_END_RE = Regex("\\b(?:in|and|on|inside) (?:the |my )?([a-z0-9 ]+)$")

        private val SETTINGS_WORDS =
            setOf(
                "settings", "wifi", "bluetooth", "privacy", "display", "brightness", "battery", "storage", "ringtone", "wallpaper", "hotspot",
            )

        private val STOP_WORDS =
            setOf(
                "the", "and", "for", "with", "that", "this", "from", "into", "will", "you", "can", "could", "would", "some", "need", "check",
                "find", "in", "inside", "on", "my", "me", "to", "of", "is", "it", "go", "tap", "click", "press", "open", "select", "choose", "show",
                "please", "page", "screen", "button", "option", "setting", "settings", "menu", "take", "look", "turn", "off",
            )

        private val FIELD_OPENERS = setOf("search", "compose", "new", "write", "note", "message")

        /** Only names of things. A word that can also be an order, such as "clear", "update" or "call", doesn't belong here. */
        internal val PLAIN_PLACES =
            FIELD_OPENERS + setOf("a", "and", "about", "for", "in", "more", "my", "of", "other", "the", "back", "navigate", "up", "menu", "options") +
                setOf("settings", "preferences", "general", "management", "advanced", "features", "information", "info", "details", "overview", "help") +
                setOf("connections", "connection", "network", "networks", "internet", "wifi", "wi", "fi", "bluetooth", "nfc", "hotspot", "tethering", "sim") +
                setOf("mobile", "data", "usage", "airplane", "flight", "mode", "sound", "sounds", "vibration", "volume", "ringtone", "ringtones") +
                setOf("notification", "notifications", "display", "brightness", "screen", "timeout", "font", "size", "style", "text", "wallpaper", "wallpapers") +
                setOf("theme", "themes", "home", "lock", "dark", "battery", "power", "saving", "device", "care", "storage", "memory", "app", "apps") +
                setOf("account", "accounts", "backup", "security", "privacy", "location", "permissions", "accessibility", "vision", "hearing") +
                setOf("wellbeing", "digital", "language", "languages", "keyboard", "input", "date", "time", "region", "software", "phone", "status", "model") +
                setOf("number", "legal", "tips", "user", "manual", "navigation", "bar", "gestures", "weather", "calendar", "clock", "alarm", "alarms", "timer") +
                setOf("stopwatch", "calculator", "camera", "gallery", "photo", "photos", "pictures", "album", "albums", "video", "videos", "music", "library") +
                setOf("file", "files", "folder", "folders", "downloads", "documents", "notes", "contact", "contacts", "messages", "chat", "chats", "inbox") +
                setOf("mail", "email", "browser", "map", "maps", "profile", "history", "favorites", "favourites", "recent", "recents", "list", "lists") +
                setOf("google", "samsung", "modes", "routines", "aod", "parental", "controls", "calls", "updates", "posts", "starred", "archived") +
                setOf("playlist", "playlists", "episodes", "podcasts", "songs", "artists", "genres", "channels", "events", "bookmarks", "widgets", "ringer")

        /** These only show something, though a word in them can also be an order or a call for help. */
        internal val PLAIN_PHRASES = setOf("software update", "system update", "safety and emergency", "see all", "see more", "show all", "show more", "view all", "view more")

        private val COMMAND_WORDS =
            setOf("open", "launch", "find", "show", "take", "read", "reply", "type", "tap", "press", "scroll", "turn", "set", "go", "look", "check")

        /**
         * True when every word of everything it is called names an ordinary place on a phone, such as "Sounds and
         * vibration". Any other word may stand for something that can't be undone, so then he is asked.
         */
        fun isPlainPlace(row: TapRow): Boolean = row.names.isNotEmpty() && row.names.all(::isPlain) && row.under.none(TapRisk::inName)

        private fun isPlain(name: String) = normalizeLabel(name).let { it in PLAIN_PHRASES || it.split(' ').all(PLAIN_PLACES::contains) }

        fun looksTooBig(plainText: String): Boolean {
            if (TOO_BIG_RE.containsMatchIn(plainText)) return true
            val wordCount = plainText.split(' ').count { it.isNotBlank() }
            val clauses = plainText.split(Regex("\\b(?:and|then|also)\\b")).size
            return wordCount >= 18 && clauses >= 2
        }

        fun isVague(plainText: String): Boolean = VAGUE_RE.matches(plainText.trim())

        /** "Messages" in "tap on messages". That is something on the screen, not the app of that name. */
        fun toTap(plainText: String): String? =
            TAP_RE.findAll(plainText).lastOrNull()?.let { plainText.substring(it.range.last + 1).trim().removePrefix("on ") }

        /** The button called exactly what he wants tapped. */
        fun calledToTap(
            said: String,
            controls: List<Control>,
        ): Control? {
            val name = toTap(InstantCommands.plain(said))?.removePrefix("the ")?.removeSuffix(" button") ?: return null
            return controls.firstOrNull { normalizeLabel(it.title) == name }
        }

        /** True when the words are a message for whoever wrote, whatever a model made of them. */
        fun isMessage(plainText: String): Boolean = REPLY_RE.containsMatchIn(plainText)

        /** Settings in "open settings and tap battery", by all of its name. "My phone" is the one in his hand. */
        private fun appBeforeTap(
            plainText: String,
            apps: List<InstalledApp>,
        ): InstalledApp? {
            val before = TAP_RE.findAll(plainText).lastOrNull()?.let { plainText.substring(0, it.range.first) }.orEmpty().replace(THIS_PHONE_RE, "") + " "
            val opened = APP_TO_OPEN_RE.findAll(before).lastOrNull()?.let { before.substring(it.range.last + 1) } ?: return null
            return apps.filter { opened.startsWith("${normalizeLabel(it.name)} ") }.maxByOrNull { it.name.length }
        }

        /** The app in "find the battery page in Settings". "In" is often heard as "and". "On my phone" is not the Phone app. */
        fun appAtEnd(
            text: String,
            apps: List<InstalledApp>,
        ): InstalledApp? {
            val norm = normalizeLabel(text)
            if (toTap(norm) != null) return null
            if (ON_THIS_PHONE_RE.containsMatchIn(norm)) return null
            val name = APP_AT_END_RE.find(norm)?.groupValues?.get(1) ?: return null
            // The last of them: "look in my files and settings" is about Settings
            val last = name.split(Regex(" (?:in|and|on|inside) (?:the |my )?")).last()
            return (AppMatcher.match(last, apps) as? AppMatch.Single)?.app
        }
    }
}
