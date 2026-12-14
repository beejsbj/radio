package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.update.UpdateState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotListScreen(
    model: RadioViewModel,
    hasKey: Boolean,
    onOpen: (String) -> Unit,
    updateState: UpdateState = UpdateState.Idle,
    updates: UpdateActions? = null,
    showSetupHint: Boolean = false,
    onSetup: () -> Unit = {},
    onFeel: () -> Unit = {},
    /** Opens a bot's Bot Chat (T-268); shown on the bots that have one. */
    onOpenBotChat: (String) -> Unit = {},
) {
    val state by model.bots.collectAsStateWithLifecycle()
    var menuOpen by remember { mutableStateOf(false) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Radio") },
            actions = {
                TextButton(onClick = onFeel) { Text("Feel") }
                TextButton(onClick = onSetup) { Text("Notifications") }
                if (updates != null) {
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Check for updates") },
                                onClick = {
                                    menuOpen = false
                                    updates.onCheck()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Radio ${updates.installedVersion}", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                                enabled = false,
                                onClick = {},
                            )
                        }
                    }
                }
            },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (updates != null) UpdateBanner(updateState, updates)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (val s = state) {
                BotsState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is BotsState.Failed -> Problem(
                    text = if (hasKey) s.reason else "Radio has no device key yet. Provision it from bjslab (app/install-on-phone.sh).",
                    onRetry = model::refreshBots,
                )
                is BotsState.Loaded -> LazyColumn(Modifier.fillMaxSize()) {
                    if (showSetupHint) {
                        item(key = "setup-hint") {
                            ListItem(
                                modifier = Modifier.clickable(onClick = onSetup),
                                headlineContent = { Text("Get replies when Radio is closed") },
                                supportingContent = { Text("Set up notifications and the battery settings that keep them coming.") },
                            )
                            HorizontalDivider()
                        }
                    }
                    items(s.bots, key = { it.id }) { bot ->
                        BotRow(bot, onClick = { onOpen(bot.id) }, onBotChat = { onOpenBotChat(bot.id) })
                        HorizontalDivider()
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun BotRow(bot: Bot, onClick: () -> Unit, onBotChat: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { BotFace(bot) },
        supportingContent = bot.description?.let { description ->
            { Text(description, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        },
        trailingContent = if (bot.isDefault || bot.botChat) {
            {
                Column(horizontalAlignment = Alignment.End) {
                    if (bot.isDefault) Text("default", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (bot.botChat) TextButton(onClick = onBotChat) { Text("Bot Chat") }
                }
            }
        } else {
            null
        },
    ) {
        Text(bot.name)
    }
}

@Composable
private fun Problem(text: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onRetry) { Text("Try again") }
    }
}
