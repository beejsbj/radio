package dev.burooj.cockpitradio.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.edit
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.face.isFaceShape
import kotlin.math.abs

/** The shapes a bot with no name match is given by its id: soft ones and hard-edged ones, for variety. */
private val BOT_SHAPES = listOf(
    "ball", "cloud", "squircle", "clover", "flower", "drop", "blob", "pebble", "hex", "dome", "spark", "gem",
    "triangle", "star", "shard", "urchin", "pixel", "wonky", "cog",
)

/** Words in a bot's name that suggest a face: whole words only, so "Catalog" is not a cat. */
private val NAME_MATCHES = listOf(
    "toque" to setOf("cook", "chef", "kitchen", "recipe", "recipes", "meal", "meals", "food", "baker"),
    "rose" to setOf("rose", "rosie", "flower", "bloom", "garden", "gardener", "petal"),
    "octopus" to setOf("otto", "octo", "octopus", "squid", "kraken", "inky"),
    "dog" to setOf("dog", "doggo", "pup", "puppy", "rex", "fido", "hound", "woof"),
    "cat" to setOf("cat", "kitty", "kitten", "felix", "whiskers", "mittens", "meow"),
    "owl" to setOf("owl", "librarian", "library", "book", "books", "reader", "scholar", "sage"),
    "whistle" to setOf("coach", "trainer", "fitness", "gym", "sport", "sports", "referee"),
    "coin" to setOf(
        "ledger", "money", "finance", "finances", "budget", "bank", "coin", "coins", "cash", "tax", "taxes",
        "accountant", "accounts", "accounting", "bookkeeper", "bookkeeping",
    ),
    "claw" to setOf("klaw", "claw", "crab", "lobster", "pincer"),
)

/** A bot's name (and id) as lowercase words, split at spaces, punctuation and camel case. */
private fun words(text: String): List<String> =
    text.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }

/**
 * A bot's own face shape, the same every time for the same bot. A gentle match on its name comes first
 * (Cook wears the chef's hat, Rose the rose, Otto the octopus; a cat and a dog together, the cat-dog);
 * otherwise its id picks one of the basic shapes. Provisional (T-269): contract v0 carries no shape; when
 * the backend names one, use it here.
 */
fun defaultFaceShape(bot: Bot): String {
    val joined = bot.name.lowercase().replace(Regex("[^a-z]"), "")
    val words = words(bot.name).ifEmpty { words(bot.id) }
    val matched = NAME_MATCHES.filter { (_, keys) -> words.any(keys::contains) }.map { it.first }
    return when {
        joined == "catdog" || ("cat" in matched && "dog" in matched) -> "catdog"
        matched.isNotEmpty() -> matched.first()
        else -> BOT_SHAPES[abs(bot.id.hashCode() % BOT_SHAPES.size)]
    }
}

/**
 * The face Burooj picked for each bot (T-269): a small preference on the phone, by bot id, in Radio's own
 * private preferences (no database). [prefs] null keeps the picks in memory only (tests, previews).
 */
class FaceChoices(private val prefs: SharedPreferences?) {
    private val chosen = mutableStateMapOf<String, String>().apply {
        prefs?.all?.forEach { (bot, shape) -> if (shape is String && isFaceShape(shape)) put(bot, shape) }
    }

    /** The face [bot] wears: Burooj's pick, else its default. */
    fun shapeFor(bot: Bot): String = chosen[bot.id] ?: defaultFaceShape(bot)

    /** Whether Burooj picked [botId]'s face (and so "Reset to default" has something to undo). */
    fun isChosen(botId: String): Boolean = botId in chosen

    fun choose(botId: String, shape: String) {
        chosen[botId] = shape
        prefs?.edit { putString(botId, shape) }
    }

    fun reset(botId: String) {
        chosen.remove(botId)
        prefs?.edit { remove(botId) }
    }

    companion object {
        private const val NAME = "bot_faces"

        fun open(context: Context) = FaceChoices(context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE))
    }
}

/** The phone's face choices; a screen with none provided (a test, a preview) gets each bot's default. */
val LocalFaceChoices = staticCompositionLocalOf { FaceChoices(null) }
