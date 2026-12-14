package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot

/*
 * The app shell's quiet states (T-269 wave 2, the gap analysis's slice 7): empty, loading, failed and
 * offline. Each is designed, with a face where a bot is involved, and none is a blank screen.
 */

/** Radio's own face, for states that belong to no one bot. */
private val RadioItself = Bot("radio", "Radio", null, "purple", null, isDefault = false)

/** A face, a heading and a line, centred: the shape every empty or failed state takes. */
@Composable
private fun FacedState(
    face: @Composable () -> Unit,
    heading: String,
    body: String?,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier.padding(horizontal = 32.dp).widthIn(max = 360.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        face()
        Text(heading, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        if (body != null) {
            Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        if (action != null) Box(Modifier.padding(top = 8.dp)) { action() }
    }
}

/** A conversation with nothing in it yet: the bot, waiting to be greeted. Its face shows [presence], as the header's does. */
@Composable
fun EmptyConversation(bot: Bot, modifier: Modifier = Modifier, presence: BotPresence = BotPresence.Idle) {
    FacedState(
        face = { BotFace(bot, size = 96, presence = presence, decorative = true, modifier = Modifier.testTag("empty-face")) },
        heading = "Say hello to ${bot.name}",
        body = bot.description?.takeIf { it.isNotBlank() } ?: "Type below, or call ${bot.name} to talk it through.",
        modifier = modifier.testTag("empty-conversation"),
    )
}

/**
 * A conversation this phone has never caught up on: nothing to show yet, and not "say hello" either, since the
 * bot may have plenty of history on bjslab. Offline, it says when it will load.
 */
@Composable
fun CatchingUp(bot: Bot, modifier: Modifier = Modifier, presence: BotPresence = BotPresence.Idle) {
    val offline = presence == BotPresence.Offline
    FacedState(
        face = { BotFace(bot, size = 96, presence = presence, decorative = true, modifier = Modifier.testTag("empty-face")) },
        heading = if (offline) "Nothing from ${bot.name} on this phone yet" else "Catching up with ${bot.name}…",
        body = if (offline) "It loads as soon as Radio can reach bjslab." else null,
        modifier = modifier.testTag("catching-up"),
    )
}

/** The bot list on its way: Material 3 Expressive's morphing loading indicator. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ShellLoading(text: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        LoadingIndicator(Modifier.size(64.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Something stopped Radio from showing a screen: what, in plain words, and a way to try again. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ShellProblem(heading: String, body: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        FacedState(
            face = { BotFace(RadioItself, size = 96, presence = BotPresence.Failed, decorative = true) },
            heading = heading,
            body = body,
            action = { Button(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text("Try again") } },
        )
    }
}

/** The backend listed no bots. */
@Composable
fun EmptyBots(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        FacedState(
            face = { BotFace(RadioItself, size = 96, presence = BotPresence.Offline, decorative = true) },
            heading = "No bots yet",
            body = "Bots show up here once the cockpit plugin on bjslab lists them for Radio.",
        )
    }
}

/**
 * A floating pill with a red dot: the phone is showing what it stored because it can't reach the backend.
 * With [onRetry] it says "Try again" and a tap asks the backend at once.
 */
@Composable
fun OfflineNotice(text: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    val content: @Composable () -> Unit = {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(OfflineRed))
            // Announced when it appears (T-288).
            Text(
                text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (onRetry != null) Text("Try again", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
    val color = MaterialTheme.colorScheme.inverseSurface
    val onColor = MaterialTheme.colorScheme.inverseOnSurface
    if (onRetry == null) {
        Surface(shape = CircleShape, color = color, contentColor = onColor, shadowElevation = 3.dp, modifier = modifier.testTag("offline-pill"), content = content)
    } else {
        Surface(onClick = onRetry, shape = CircleShape, color = color, contentColor = onColor, shadowElevation = 3.dp, modifier = modifier.testTag("offline-pill"), content = content)
    }
}

/** The offline dot's red: one meaning, "can't reach the backend", in both palettes. */
private val OfflineRed = Color(0xFFFF4D5E)

/** [OfflineNotice] centred across the width, with room above it. */
@Composable
fun CenteredOfflineNotice(text: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    Box(modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) { OfflineNotice(text, onRetry = onRetry) }
}
