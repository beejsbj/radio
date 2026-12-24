package dev.burooj.cockpitradio.command

/** The question every model gets about a request, and what its answer means. */
internal object IntentReading {
    const val OPEN_APP = "open_app"
    const val DO_IN_APP = "do_in_app"
    const val DO_ON_SCREEN = "do_on_screen"
    const val READ_MESSAGES = "read_messages"
    const val REPLY = "reply_to_message"
    const val TYPE_WORDS = "type_words"
    const val TOO_BIG = "too_big"
    const val NOT_A_REQUEST = "not_a_request"
    val KINDS = listOf(OPEN_APP, DO_IN_APP, DO_ON_SCREEN, READ_MESSAGES, REPLY, TYPE_WORDS, TOO_BIG, NOT_A_REQUEST)

    const val NOT_ON_PHONE = "an app that is not on this phone"
    const val NO_APP = "no app is mentioned or needed"

    const val KIND_QUESTION =
        "What is he asking his phone to do? The words come from speech recognition and may be misheard. " +
            "open_app: only bring an app to the front. " +
            "do_in_app: find, change or use something inside an app, such as a page in Settings. " +
            "do_on_screen: tap, choose or scroll something already on the screen. " +
            "read_messages: hear what his messages or notifications say. " +
            "reply_to_message: send someone an answer. " +
            "type_words: put the exact words he says into a text field. " +
            "too_big: compose long writing, research, compare, or work across several apps. " +
            "not_a_request: too vague to act on, or not meant for the phone."

    const val APP_QUESTION =
        "Which app does he need for this? Phone settings such as battery, storage, wifi, display or software update are in " +
            "Settings. If he names an app that is not in the list, choose '$NOT_ON_PHONE', even if a listed app is similar."

    /** Below this the model is guessing, and he is asked instead. */
    private const val LIKELY = 0.45
    private const val SURE_OF_APP = 0.6

    /** The second app counts as one he may mean from here. */
    private const val MAY_BE = 0.25

    private val ABOUT_APPS =
        setOf(IntentDecision.Kind.OPEN_APP, IntentDecision.Kind.WHICH_APP, IntentDecision.Kind.APP_MISSING, IntentDecision.Kind.SCREEN_TASK)

    /**
     * @param kinds how likely each of [KINDS] is.
     * @param apps how likely each app is, by its package.
     * @param notOnPhone how likely it is that he named an app he doesn't have.
     */
    fun decide(
        request: IntentRequest,
        kinds: Map<String, Double>,
        apps: Map<String, Double>,
        notOnPhone: Double,
    ): IntentDecision {
        val kind = kinds.maxByOrNull { it.value }?.key ?: NOT_A_REQUEST
        val sure = kinds[kind] ?: 0.0
        val acts = listOf(OPEN_APP, DO_IN_APP, DO_ON_SCREEN).sumOf { kinds[it] ?: 0.0 }
        val ranked = apps.entries.sortedByDescending { it.value }
        val app = ranked.firstOrNull()?.takeIf { it.value >= SURE_OF_APP }?.key

        fun of(
            what: IntentDecision.Kind,
            target: String? = null,
            similar: List<String> = emptyList(),
        ) = IntentDecision(what, targetPackage = target, similar = similar, confidence = sure)

        return when {
            kind == TOO_BIG && sure >= LIKELY -> of(IntentDecision.Kind.TOO_BIG)
            kind == READ_MESSAGES && sure >= LIKELY -> of(IntentDecision.Kind.READ_MESSAGES)
            kind == REPLY && sure >= LIKELY -> of(IntentDecision.Kind.REPLY)
            kind == TYPE_WORDS && sure >= LIKELY -> of(IntentDecision.Kind.TYPE_WORDS)
            // The app alone can settle it: "go to battery" may be either kind, but it is surely about Settings
            acts < LIKELY && (app == null || kind == NOT_A_REQUEST && sure >= SURE_OF_APP) -> of(IntentDecision.Kind.ASK)
            kind == DO_ON_SCREEN -> of(IntentDecision.Kind.SCREEN_TASK)
            app != null && kind == OPEN_APP && saysNameOf(app, request) -> of(IntentDecision.Kind.OPEN_APP, app)
            app != null -> of(IntentDecision.Kind.SCREEN_TASK, app)
            notOnPhone >= LIKELY -> of(IntentDecision.Kind.APP_MISSING)
            ranked.size > 1 && ranked[1].value >= MAY_BE ->
                of(IntentDecision.Kind.WHICH_APP, similar = ranked.filter { it.value >= MAY_BE / 2 }.take(3).map { it.key })
            ranked.isNotEmpty() && ranked[0].value >= LIKELY -> of(IntentDecision.Kind.WHICH_APP, similar = listOf(ranked[0].key))
            kind == OPEN_APP -> of(IntentDecision.Kind.ASK)
            else -> of(IntentDecision.Kind.SCREEN_TASK)
        }
    }

    /**
     * "Tap on messages" is about what is on the screen, whatever app the model thought of. Only an app he names besides
     * comes first, as in "open settings and tap display".
     */
    fun staysOnScreen(
        intent: IntentDecision,
        said: String,
        apps: List<InstalledApp>,
    ): IntentDecision {
        val plain = InstantCommands.plain(said)
        val toTap = OnDeviceRulesProvider.toTap(plain)
        if (toTap == null || intent.kind !in ABOUT_APPS) return intent
        val app = apps.firstOrNull { it.packageId == intent.targetPackage }
        val besides = if (app != null && AppMatcher.match(toTap, listOf(app)) is AppMatch.Single) plain.removeSuffix(toTap) else plain
        val named = app != null && " $besides ".contains(" ${normalizeLabel(app.name)} ")
        return intent.copy(kind = IntentDecision.Kind.SCREEN_TASK, targetPackage = intent.targetPackage.takeIf { named })
    }

    /** "Open the camera" is over once Camera is open. "I need to take a picture" is not. */
    private fun saysNameOf(
        packageId: String,
        request: IntentRequest,
    ): Boolean {
        val name = request.apps.firstOrNull { it.packageId == packageId }?.name ?: return false
        val said = normalizeLabel(request.utterance).split(' ').toSet()
        return normalizeLabel(name).split(' ').any { it.length > 2 && it in said } || AppMatcher.aliasIn(said, name)
    }
}
