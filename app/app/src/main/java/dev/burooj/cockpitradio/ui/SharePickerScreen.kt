package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.attachments.SharedContent
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.BotsState

/**
 * Android's share menu opened Radio with something to send (T-223): this asks which bot it is for. Picking one
 * opens that bot's conversation with the shared words in the composer and the shared files as attachments.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharePickerScreen(content: SharedContent, bots: BotsState, onPick: (Bot) -> Unit, onCancel: () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Send to…") },
            navigationIcon = {
                IconButton(onClick = onCancel) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Cancel") }
            },
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (content.text.isNotEmpty()) {
                    Text(content.text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
                if (content.uris.isNotEmpty()) {
                    Text(
                        if (content.uris.size == 1) "1 file" else "${content.uris.size} files",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider()
            Box(Modifier.fillMaxSize()) {
                when (bots) {
                    BotsState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    is BotsState.Failed -> Text(bots.reason, Modifier.padding(24.dp))
                    is BotsState.Loaded -> LazyColumn(Modifier.fillMaxSize()) {
                        items(bots.bots, key = { it.id }) { bot ->
                            ListItem(
                                modifier = Modifier.clickable { onPick(bot) },
                                leadingContent = { BotFace(bot) },
                                headlineContent = { Text(bot.name) },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}
