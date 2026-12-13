package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.Conversation

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(model: RadioViewModel, botId: String, onCall: (Bot) -> Unit, onBack: () -> Unit) {
    val bots by model.bots.collectAsStateWithLifecycle()
    val conversation by remember(botId) { model.conversation(botId) }
        .collectAsStateWithLifecycle(initialValue = Conversation())
    val stream by model.status.collectAsStateWithLifecycle()
    val bot = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == botId }
        ?: Bot(botId, botId, null, null, null, false)

    // Follow the backend only while this screen is shown: leaving it or sending the app to the
    // background closes the connection, and coming back reconnects. The stored copy shows either way.
    LifecycleStartEffect(botId) {
        model.open(botId)
        onStopOrDispose { model.close(botId) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                    }
                },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        BotFace(bot, size = 32)
                        Column {
                            Text(bot.name, style = MaterialTheme.typography.titleMedium)
                            val status = when {
                                stream.working -> "working…"
                                stream.problem != null -> stream.problem!!
                                !stream.connected -> "offline: showing what's on this phone"
                                else -> null
                            }
                            if (status != null) {
                                Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { onCall(bot) }) {
                        Icon(painterResource(R.drawable.ic_call), contentDescription = "Call ${bot.name}")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            Messages(
                conversation.messages,
                waitingForSignal = !stream.connected,
                onRetry = { model.retry(botId, it) },
                modifier = Modifier.weight(1f),
            )
            Composer(onSend = { model.send(botId, it) })
        }
    }
}

@Composable
private fun Messages(
    messages: List<ChatMessage>,
    waitingForSignal: Boolean,
    onRetry: (String) -> Unit,
    modifier: Modifier,
) {
    val listState = rememberLazyListState()
    val last = messages.lastOrNull()
    // Follow the bottom as messages arrive and as a streaming reply grows.
    LaunchedEffect(messages.size, last?.text?.length) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(messages, key = { it.id }) { Bubble(it, waitingForSignal, onRetry) }
    }
}

@Composable
private fun Bubble(message: ChatMessage, waitingForSignal: Boolean, onRetry: (String) -> Unit) {
    if (message.author == Author.Notice) {
        Text(
            message.text,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
        return
    }
    val mine = message.author == Author.Burooj
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    text = if (message.streaming) message.text + " ●" else message.text,
                    style = MaterialTheme.typography.bodyLarge,
                )
                val note = when (message.delivery) {
                    Delivery.Sending -> if (waitingForSignal) "waiting for signal…" else "sending…"
                    Delivery.Failed -> message.problem?.let { "not sent: $it · tap to try again" } ?: "not sent · tap to try again"
                    Delivery.Sent -> null
                }
                if (mine && note != null) {
                    Text(
                        note,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = if (message.delivery == Delivery.Failed) Modifier.clickable { onRetry(message.id) } else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun Composer(onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f),
            placeholder = { Text("Message") },
            maxLines = 5,
        )
        IconButton(
            onClick = {
                onSend(text)
                text = ""
            },
            enabled = text.isNotBlank(),
        ) {
            Icon(painterResource(R.drawable.ic_send), contentDescription = "Send")
        }
    }
}
