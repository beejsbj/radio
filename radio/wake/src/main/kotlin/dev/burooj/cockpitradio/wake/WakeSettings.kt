package dev.burooj.cockpitradio.wake

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** When Radio listens for its name. */
enum class WakeWhen {
    /** With a headset, or in a car. */
    HEADSET,
    ALWAYS,
    OFF,
}

/**
 * A name Radio answers to, said as "Hey ...".
 *
 * @property heardAs other spellings that sound like it, for a name the model mishears.
 */
data class WakeName(
    val name: String,
    val heardAs: List<String> = emptyList(),
) {
    val spellings: List<String> get() = listOf(name) + heardAs
}

/** The names and the switch, kept on the phone. */
class WakeSettings(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(context.getSharedPreferences("radio-wake", Context.MODE_PRIVATE))

    private val _whenToListen = MutableStateFlow(readWhen())
    val whenToListen: StateFlow<WakeWhen> = _whenToListen.asStateFlow()

    private val _added = MutableStateFlow(readNames())

    /** The names he added, besides [BUILT_IN]. */
    val added: StateFlow<List<WakeName>> = _added.asStateFlow()

    fun setWhen(value: WakeWhen) {
        prefs.edit { putString(WHEN, value.name) }
        _whenToListen.value = value
    }

    /** Adds [name], or replaces the one spelled the same. */
    fun add(name: WakeName) = save(_added.value.filterNot { same(it, name) } + name)

    fun remove(name: WakeName) = save(_added.value.filterNot { same(it, name) })

    private fun same(
        a: WakeName,
        b: WakeName,
    ) = WakeSpelling.clean(a.name) == WakeSpelling.clean(b.name)

    private fun save(names: List<WakeName>) {
        prefs.edit { putString(NAMES, encode(names)) }
        _added.value = names
    }

    private fun readWhen() = WakeWhen.entries.firstOrNull { it.name == prefs.getString(WHEN, null) } ?: WakeWhen.HEADSET

    private fun readNames(): List<WakeName> = decode(prefs.getString(NAMES, null).orEmpty())

    companion object {
        private const val WHEN = "when"
        private const val NAMES = "names"

        /** Names Radio itself always answers to. */
        val BUILT_IN =
            listOf(
                WakeName("Radio", listOf("readio")),
                WakeName("Cockpit", listOf("cock pit", "coat pit", "coat pete")),
                WakeName("CPR", listOf("C P R", "see pee are")),
                WakeName("Hermes", listOf("her mees", "hermies", "hummies")),
            )

        /** How the model tends to hear names it wasn't trained on. */
        private val SOUNDS_LIKE = mapOf("OTTO" to listOf("ardu", "auto", "otter"), "MARLOWE" to listOf("marlow"))

        /** One name to a line, its other spellings after it, tabs between. */
        internal fun encode(names: List<WakeName>): String =
            names.joinToString("\n") { name -> name.spellings.joinToString("\t") { it.replace(Regex("\\s+"), " ").trim() } }

        internal fun decode(saved: String): List<WakeName> =
            saved.lines().map { it.split('\t') }.filter { it.first().isNotBlank() }.map { WakeName(it.first(), it.drop(1)) }

        /** [name] with the misspellings known for it. */
        fun named(name: String): WakeName = WakeName(name, SOUNDS_LIKE[WakeSpelling.clean(name)].orEmpty())
    }
}
