package dev.burooj.cockpitradio.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import dev.burooj.cockpitradio.backend.Bot
import kotlin.math.abs

/** The silhouettes a bot with no name match is given by its id, chosen to read as friendly at 24 to 56 dp. */
private val BOT_SHAPES = listOf("ball", "cloud", "squircle", "clover", "flower", "drop", "blob", "pebble", "hex", "dome", "spark", "gem")

/**
 * A bot's own face shape, the same every time for the same bot. Provisional (T-269): contract v0 carries
 * no shape, so the bot's id picks one. When the backend names a shape, use it here.
 */
fun defaultFaceShape(bot: Bot): String = BOT_SHAPES[abs(bot.id.hashCode() % BOT_SHAPES.size)]

/** The face Burooj picked for each bot, on the phone. */
class FaceChoices(private val prefs: SharedPreferences?) {
    private val chosen = mutableStateMapOf<String, String>()

    fun shapeFor(bot: Bot): String = chosen[bot.id] ?: defaultFaceShape(bot)

    fun isChosen(botId: String): Boolean = botId in chosen

    fun choose(botId: String, shape: String) { chosen[botId] = shape }

    fun reset(botId: String) { chosen.remove(botId) }

    companion object {
        fun open(context: Context) = FaceChoices(null)
    }
}

/** The phone's face choices; a screen with none provided (a test, a preview) gets each bot's default. */
val LocalFaceChoices = staticCompositionLocalOf { FaceChoices(null) }
