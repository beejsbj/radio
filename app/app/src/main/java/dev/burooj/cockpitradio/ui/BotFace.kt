package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.burooj.cockpitradio.backend.Bot

/**
 * A bot's face. Provisional (T-222): contract v0's `face_url` is always null and no bot has a face
 * image yet, so the face is the bot's initial on its own colour (the `color` Hermes Agent's profile
 * gives it), in a Material 3 Expressive cookie shape. When the backend serves face images, draw
 * `bot.faceUrl` here instead; nothing else changes.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BotFace(bot: Bot, size: Int = 40) {
    val color = parseBotColor(bot.color) ?: MaterialTheme.colorScheme.tertiary
    val ink = if (color.luminance() > 0.45f) Color(0xFF1B1830) else Color.White
    Box(
        Modifier.size(size.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            bot.name.take(1).uppercase(),
            color = ink,
            fontWeight = FontWeight.Bold,
            fontSize = (size * 0.42f).sp,
        )
    }
}
