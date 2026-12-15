package dev.burooj.cockpitradio.ui

import android.provider.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * Reduced motion (T-292): Android's "Remove animations" sets the animator duration scale to 0. Compose scales its
 * own animations by it, but a component that runs its own frame loop (the expressive loading indicator, the bot's
 * face) has to ask. Read once per composition: the setting is changed in Android's settings, not while Radio draws.
 */
@Composable
fun animationsRemoved(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/**
 * "Working on it": Material 3 Expressive's morphing loading indicator, or, with animations removed, a still partial
 * ring in the same colour and size, so the row still says something is running without anything moving.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LoadingMark(modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    if (animationsRemoved()) {
        val ring = if (color == Color.Unspecified) androidx.compose.material3.MaterialTheme.colorScheme.primary else color
        CircularProgressIndicator(progress = { 0.3f }, modifier = modifier, color = ring, strokeWidth = 2.dp)
    } else {
        if (color == Color.Unspecified) LoadingIndicator(modifier) else LoadingIndicator(modifier, color = color)
    }
}
