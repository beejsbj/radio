package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * Plain Material 3 with the phone's dynamic colour, on purpose: the design pass (T-209) decides
 * Radio's look, and every screen takes its colours, shapes and type from here so it restyles in
 * one place.
 */
@Composable
fun RadioTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}

/** A bot's colour from the backend (`#rrggbb` or `hsl(h s% l%)`), or null. */
fun parseBotColor(value: String?): Color? {
    if (value.isNullOrBlank()) return null
    val v = value.trim()
    return runCatching {
        when {
            v.startsWith("#") && v.length == 7 -> Color(android.graphics.Color.parseColor(v))
            v.startsWith("hsl(") -> {
                val parts = v.removePrefix("hsl(").removeSuffix(")").replace(",", " ")
                    .split(" ").filter { it.isNotBlank() }.map { it.removeSuffix("%").toFloat() }
                Color.hsl(parts[0], parts[1] / 100f, parts[2] / 100f)
            }
            else -> null
        }
    }.getOrNull()
}
