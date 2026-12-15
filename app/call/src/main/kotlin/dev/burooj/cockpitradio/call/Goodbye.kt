package dev.burooj.cockpitradio.call

/**
 * Whether a turn is only a goodbye (T-220; spec user story 9): "bye", "goodbye", "ok bye Otto",
 * "thanks, bye for now". Such a turn ends the call and is never sent to the bot.
 *
 * A goodbye must be the whole turn once politeness and names are set aside. "Tell Rose bye from me",
 * "what does bye mean in Urdu" and "buy eggs" are asks, and go to the bot as usual.
 */
object Goodbye {
    /** What may stand with the farewell without changing what the turn is. */
    private val POLITE = setOf(
        "ok", "okay", "alright", "right", "so", "well", "thanks", "thank", "you", "cheers", "much", "very", "all", "that's",
        "thats", "for", "now", "then", "hey", "hi", "see", "ya", "later", "talk", "soon", "take", "care", "good", "night",
    )

    /** The farewells themselves, once [POLITE] words and names are gone. */
    private val FAREWELLS = setOf("bye", "bye bye", "goodbye")

    /** The names Burooj may say a farewell to besides the bots: the messenger's other names. */
    private val HERMES_NAMES = setOf("radio", "cockpit", "cpr", "hermes")

    fun isGoodbye(transcript: String, current: CallBot?, roster: List<CallBot>): Boolean {
        val words = words(transcript)
        if (words.isEmpty() || "bye" !in words && "goodbye" !in words) return false
        // Names are split the way the transcript is, so "Dr. Rose" is "dr" and "rose" (CodeRabbit, PR #8).
        val names = (roster + listOfNotNull(current)).flatMap { bot ->
            listOf(bot.name, bot.id.replace('-', ' ').replace('_', ' ')).flatMap(::words)
        }.toSet() + HERMES_NAMES
        // "good" is polite too, so "good bye" and "good night, bye" come down to "bye".
        val core = words.filter { it !in POLITE && it !in names }
        return core.joinToString(" ") in FAREWELLS
    }

    private val WORD = Regex("[\\p{L}\\p{N}']+")

    private fun words(text: String): List<String> = WORD.findAll(text.lowercase().replace('’', '\'')).map { it.value }.toList()
}
