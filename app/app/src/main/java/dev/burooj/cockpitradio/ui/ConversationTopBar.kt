package dev.burooj.cockpitradio.ui

import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.store.SyncStatus

/**
 * The conversation's top bar (T-269 wave 2): the bot's face acting out its [presence], its name, and one
 * status line that says what it is doing in plain words, cross-fading as that changes. Under the bar, a
 * pill says when the phone can't follow the bot, so the state shows without taking the title's place.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConversationTopBar(
    bot: Bot,
    presence: BotPresence,
    stream: SyncStatus,
    voice: VoiceMessages,
    onBack: () -> Unit,
    onCall: () -> Unit,
) {
    Column {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                }
            },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The face is a button: a tap or a long press opens the face picker. The button is 48 dp, a
                    // full touch target, around the 40 dp drawing.
                    var picking by remember { mutableStateOf(false) }
                    Box(
                        Modifier
                            .testTag("top-bar-face-button")
                            .size(48.dp)
                            .clip(CircleShape)
                            .combinedClickable(
                                onClickLabel = "Change face", onClick = { picking = true },
                                onLongClickLabel = "Change face", onLongClick = { picking = true },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        BotFace(bot, size = 40, presence = presence, modifier = Modifier.testTag("top-bar-face"))
                    }
                    if (picking) FacePickerSheet(bot, onDismiss = { picking = false })
                    Column {
                        Text(bot.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val line = conversationStatus(bot, presence, stream)
                        val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                        AnimatedContent(
                            targetState = line,
                            transitionSpec = {
                                (fadeIn(fade) + slideInVertically { it / 2 }).togetherWith(fadeOut(fade) + slideOutVertically { -it / 2 })
                            },
                            label = "status line",
                        ) { (text, busy) ->
                            Text(
                                text,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (busy) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                // A change ("Working…" to "Waiting for you") is announced, not silent (T-288).
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
            },
            actions = {
                if (voice.available) VoiceMenu(bot, voice)
                CallButton(bot, onCall)
            },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/**
 * The line under the bot's name: what it is doing while it works (in the bot's colour), otherwise why the
 * phone isn't following it, otherwise who it is. Real states only (PICK.md #5). The flag says it is busy.
 */
internal fun conversationStatus(bot: Bot, presence: BotPresence, stream: SyncStatus): Pair<String, Boolean> = when {
    presence == BotPresence.Waiting -> presence.label to true
    presence == BotPresence.Thinking || presence == BotPresence.Working || presence == BotPresence.Replying -> presence.label to true
    // The face's own state, held with it, so the two never disagree.
    presence == BotPresence.Offline -> (stream.problem ?: presence.label) to false
    presence == BotPresence.Failed -> presence.label to false
    !stream.connected && stream.problem == null -> "Catching up…" to false
    bot.isDefault -> "Default bot" to false
    else -> (bot.description ?: "Ready") to false
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CallButton(bot: Bot, onCall: () -> Unit) {
    Button(
        onClick = onCall,
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.padding(end = 8.dp).semantics(mergeDescendants = true) { contentDescription = "Call ${bot.name}" },
    ) {
        Icon(painterResource(R.drawable.ic_call), contentDescription = null, Modifier.size(18.dp))
        Text("Call", Modifier.padding(start = 8.dp))
    }
}

/**
 * Says the phone can't follow the bot (T-269 wave 2, the gap analysis's offline pill): a red dot and the
 * reason, floating at the top of the conversation, sliding in and out in step with the face's held [presence]. What is stored stays readable under it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OfflinePill(presence: BotPresence, offline: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        // For an Offline face: the held presence, the one the face shows, so a lasting drop shows in the same frame as
        // the face's offline look, and a blip shorter than OFFLINE_ENTRY_MS shows on neither (T-286).
        // Waiting outranks Offline on the face, but a dropped connection still matters then: the answer can't reach the
        // bot yet. [offline] is the same delayed signal the face's presence is built from.
        visible = presence == BotPresence.Offline || (presence == BotPresence.Waiting && offline),
        modifier = modifier,
        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) + slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { -it } +
            expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { -it } +
            shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
    ) {
        CenteredOfflineNotice("Offline · showing what's on this phone")
    }
}
