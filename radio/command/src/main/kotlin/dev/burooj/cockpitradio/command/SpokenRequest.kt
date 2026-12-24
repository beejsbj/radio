package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Option

/** Words to put into a field, and the field he named. Both are exactly as he said them. */
data class TypedWords(
    val text: String,
    val field: String? = null,
)

/**
 * "Type …", and what follows it. Read once, from what he first said, so that no later answer can end up in a field.
 *
 * A place is split off the end only when it is surely a field, such as "into the box" or "in the text field", or when it
 * is one that is on the screen. Otherwise every word is kept: "type see you on Friday" is not about a field called
 * Friday, and "type it's in the box" is not about a field at all.
 *
 * @property certain false when "write", "enter" or "put" may mean something else, as in "put the phone on silent".
 */
data class Dictation(
    private val words: String,
    private val quoted: TypedWords?,
    val certain: Boolean,
) {
    /** @param fields the fields on the screen now. */
    fun on(fields: List<ScreenElement> = emptyList()): TypedWords {
        quoted?.let { return it }
        // From the right, so that "type see you on Friday into the subject box" keeps "on Friday"
        for (at in PLACE.findAll(words).toList().asReversed()) {
            val text = words.substring(0, at.range.first).trim()
            val place = words.substring(at.range.last + 1).trim()
            if (text.isEmpty() || place.isEmpty()) continue
            val into = at.isInto()
            if (isField(place, into, fields) || fields.any { isCalled(it, place, into) }) return TypedWords(text.unquoted(), fieldName(place))
        }
        return TypedWords(words.unquoted())
    }

    companion object {
        private const val POLITE = "(?:(?:please|now|okay|ok|hey|and|just|can you|could you|would you|will you)[, ]+)*"
        private val START = Regex("^$POLITE(type|write(?: down)?|enter|put)(?: (?:this|the following):|[:,]?)\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val QUOTED = Regex("^[\"“](.+?)[\"”](?:\\s+(?:into|in|inside|on)\\s+(.+))?$")
        private val IT_GOES_IN = Regex("^$POLITE(?:type|write|enter|put) (?:it|that|them) (?:into|in|on) (.+)$", RegexOption.IGNORE_CASE)
        private val PLACE = Regex("\\s+(into|in|inside|on)\\s+", RegexOption.IGNORE_CASE)
        private val FIELD_WORDS = setOf("field", "box", "bar", "input", "editor", "area")

        /** These are things as well: a bar to meet in, a box to put it in, the area he lives in. */
        private val THINGS = setOf("box", "bar", "area")
        private val NOT_A_NAME = FIELD_WORDS + setOf("the", "my", "this", "that", "a", "an", "text", "here", "there", "one")
        private val INTO_A_FIELD =
            Regex("\\binto (?:(?:the|my|this|that|a) )?(?:[a-z0-9]+ ){0,2}(?:${FIELD_WORDS.joinToString("|")})$")
        private val OTHER_VERBS = setOf("tap", "click", "press", "go", "jump", "paste", "copy", "clear", "delete", "scroll", "open", "move")

        fun read(said: String): Dictation? {
            val found = START.matchEntire(said.trim()) ?: return null
            val words = found.groupValues[2].trim()
            val quote = QUOTED.matchEntire(words.trimEnd('.', '!', '?'))
            val quoted = quote?.let { q -> TypedWords(q.groupValues[1], q.groupValues[2].takeIf { it.isNotBlank() }?.let(::fieldName)) }
            val namesField = PLACE.findAll(words).lastOrNull()?.let { isField(words.substring(it.range.last + 1), it.isInto(), emptyList()) } == true
            val certain = found.groupValues[1].equals("type", ignoreCase = true) || quoted != null || namesField
            return Dictation(words, quoted, certain)
        }

        fun isCertain(said: String): Boolean = read(said)?.certain == true

        /** "The second one" out of "type it in the second one". */
        fun placeForIt(said: String): String? = IT_GOES_IN.matchEntire(said.trim())?.groupValues?.get(1)

        /** Exactly these words, his answer to "What should I type?". */
        fun of(
            words: String,
            field: String?,
        ) = Dictation(words, TypedWords(words, field), certain = true)

        /**
         * True for "sci fi will be home at seven into the field": it ends like dictation, but the word "type" was not
         * heard. Nobody can tell how many words were lost with it, so he is asked for the words again.
         */
        fun lostItsVerb(said: String): Boolean {
            val plain = InstantCommands.plain(said)
            return read(said) == null && plain.substringBefore(' ') !in OTHER_VERBS && INTO_A_FIELD.containsMatchIn(plain)
        }

        /** "email" out of "the email field". Null when it names no field in particular. */
        fun fieldName(place: String): String? =
            normalizeLabel(place)
                .split(' ')
                .filter { it.isNotEmpty() && it !in NOT_A_NAME }
                .joinToString(" ")
                .ifEmpty { null }

        /** The field named at the end of a request that [lostItsVerb]. */
        fun fieldAtEnd(said: String): String? =
            INTO_A_FIELD.find(InstantCommands.plain(said))?.let { fieldName(it.value.removePrefix("into ")) }

        private fun MatchResult.isInto() = groupValues[1].equals("into", ignoreCase = true)

        private fun isField(
            place: String,
            into: Boolean,
            fields: List<ScreenElement>,
        ): Boolean {
            val words = normalizeLabel(place).split(' ')
            val last = words.last()
            if (last !in FIELD_WORDS) return false
            if (into || last !in THINGS || "text" in words || "input" in words) return true
            val name = fieldName(place) ?: return fields.any { last in normalizeLabel("${it.desc} ${Fields.id(it)}").split(' ') }
            return fields.any { Fields.fits(it, name) }
        }

        /**
         * A field's text may be its hint or what he wrote in it, and Android doesn't say which. So it only counts after
         * "into", or "type see you on Friday" would lose its end in a field that already says Friday.
         */
        private fun isCalled(
            field: ScreenElement,
            place: String,
            into: Boolean,
        ): Boolean {
            val name = fieldName(place) ?: return false
            val names = listOf(field.desc, Fields.id(field)) + if (into) listOf(field.text) else emptyList()
            return names.any { fieldName(it) == name }
        }

        private fun String.unquoted() = trim('"', '“', '”')
    }
}

/** The fields he could type into, and which one he means when that is clear without a model. */
internal object Fields {
    sealed interface Pick {
        data class One(
            val field: ScreenElement,
        ) : Pick

        /** Several fit, or he named one that isn't here and [fields] are. */
        data class Unclear(
            val fields: List<ScreenElement>,
            val named: Boolean,
        ) : Pick

        /** There is nothing to type into yet. */
        data object None : Pick
    }

    fun on(screen: ScreenSnapshot): List<ScreenElement> {
        val all = screen.elements.filter { it.editable && !it.password && it.enabled }
        return all.filter { it.onScreen }.ifEmpty { all }
    }

    fun pick(
        fields: List<ScreenElement>,
        name: String?,
    ): Pick {
        if (fields.isEmpty()) return Pick.None
        val fits = if (name == null) fields else fields.filter { fits(it, name) }
        return fits.singleOrNull()?.let(Pick::One) ?: Pick.Unclear(fits.ifEmpty { fields }, named = fits.isNotEmpty())
    }

    /** What to call each field, out loud as well. No two are the same, and none is what he wrote in it. */
    fun names(fields: List<ScreenElement>): List<String> {
        val names = fields.map { field -> listOf(field.desc, if (field.hint) field.text else "", id(field)).firstOrNull { it.isNotBlank() }?.take(NAME_LENGTH) }
        if (names.size == 1) return listOf(names.single() ?: "the field on the screen")
        return names.mapIndexed { at, name ->
            val place = ORDINALS.getOrElse(at) { "number ${at + 1}" }
            if (name == null) place else if (names.count { it == name } == 1) name else "$name, $place"
        }
    }

    /** What to add to its name on the screen, where that may be all that tells it from another. */
    fun contents(field: ScreenElement): String = if (field.hint || field.text.isBlank()) "" else " (“${field.text.take(NAME_LENGTH)}”)"

    fun id(field: ScreenElement): String = field.resId.substringAfterLast('/').replace('_', ' ')

    fun fits(
        field: ScreenElement,
        name: String,
    ): Boolean = name.split(' ').all { it in wordsOf(field) }

    private fun wordsOf(field: ScreenElement) = normalizeLabel("${field.desc} ${id(field)} ${field.text}").split(' ').toSet()

    private const val NAME_LENGTH = 40
}

/** For things that only their place tells apart. */
internal val ORDINALS = listOf("the first one", "the second one", "the third one", "the fourth one", "the fifth one")

/** Next to the choices, when it may be none of them. */
internal val NEITHER = Option("neither", "Something else")
