package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.Sender
import dev.burooj.cockpitradio.botchat.BotChatLine
import dev.burooj.cockpitradio.botchat.BotChatModel
import dev.burooj.cockpitradio.botchat.BotChatState
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.ui.markdown.Markdown
import kotlinx.coroutines.launch

/**
 * A bot's Bot Chat (T-268): its Hermes Agent session where it can message other bots, as its own conversation.
 * Each message says who wrote it: Burooj, this bot, another bot (by its name), or a Hermes Agent notice.
 *
 * shortcut: drawn with Material defaults and the existing Markdown; move onto the wave-2 bubbles (T-269) once they
 * are on main.
 */
@Composable
fun BotChatRoute(radio: RadioViewModel, botId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val graph = remember { RadioGraph.get(context) }
    val bots by radio.bots.collectAsStateWithLifecycle()
    val bot = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == botId }
        ?: Bot(botId, botId, null, null, null, false, botChat = true)
    val sends = graph.botChatSends
    val outbox = graph.botChatOutbox
    if (sends == null || outbox == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val model = remember(botId) { BotChatModel(botId, graph.backend, sends, outbox, schedule = graph.scheduler::schedule) }
    BotChatScreen(bot, model, onBack)
}

@Composable
fun BotChatScreen(bot: Bot, model: BotChatModel, onBack: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Burooj's sends are delivered while the screen is shown, in the background too.
    LaunchedEffect(model) { model.deliverWhileShown() }
    // The stream only while the app is in front: in the background it would keep the plugin re-reading the whole
    // Bot Chat on bjslab every 30 s. Coming back reconnects with `after`, as the conversation screen does.
    LifecycleStartEffect(model) {
        val following = scope.launch { model.follow() }
        onStopOrDispose { following.cancel() }
    }
    BotChatContent(
        bot = bot,
        state = state,
        onSend = { model.send(it, scope) },
        onRetry = { model.retry(it, scope) },
        onBack = onBack,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotChatContent(
    bot: Bot,
    state: BotChatState,
    onSend: (String) -> Unit,
    onRetry: (String) -> Unit,
    onBack: () -> Unit,
) = BotTheme(bot) { // the bot's own colour on its Bot Chat, as on its conversation (T-288)
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back") }
                },
                title = {
                    Column {
                        Text("Bot Chat")
                        Text(
                            when {
                                state.working -> "${bot.name} is working…"
                                !state.connected && !state.loading -> "${bot.name} · reconnecting"
                                else -> bot.name
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    state.problem != null -> Text(
                        state.problem,
                        Modifier.align(Alignment.Center).padding(24.dp),
                        textAlign = TextAlign.Center,
                    )
                    state.loading && state.lines.isEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    else -> Lines(bot, state.lines, onRetry)
                }
            }
            if (state.problem == null) Composer(bot, onSend)
        }
    }
}

@Composable
private fun Lines(bot: Bot, lines: List<BotChatLine>, onRetry: (String) -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.animateScrollToItem(lines.lastIndex) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("bot-chat-lines"),
        state = list,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
    ) {
        items(lines, key = { it.id }) { line -> Line(bot, line, onRetry) }
    }
}

/** How a sender is drawn: Burooj on the right; this bot, another bot and notices on the left, each its own way. */
private enum class Look { BUROOJ, THIS_BOT, OTHER_BOT, NOTICE }

private fun look(bot: Bot, sender: Sender): Look = when (sender.kind) {
    Sender.Kind.BUROOJ -> Look.BUROOJ
    Sender.Kind.NOTICE -> Look.NOTICE
    Sender.Kind.BOT -> if (sender.botId == bot.id) Look.THIS_BOT else Look.OTHER_BOT
}

@Composable
private fun Line(bot: Bot, line: BotChatLine, onRetry: (String) -> Unit) {
    val look = look(bot, line.sender)
    if (look == Look.NOTICE) {
        Text(
            "${line.sender.name}: ${line.text}",
            Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            style = MaterialTheme.typography.bodySmall,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        return
    }
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when (look) {
        Look.BUROOJ -> colors.primaryContainer to colors.onPrimaryContainer
        Look.OTHER_BOT -> colors.tertiaryContainer to colors.onTertiaryContainer
        // This bot's own words: as bright as Burooj's and another bot's, not dimmed (T-288).
        else -> colors.surfaceContainerHigh to colors.onSurface
    }
    val mine = look == Look.BUROOJ
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Column(horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            // Every message from a bot says which bot: in a Bot Chat, it may not be the one whose chat this is.
            if (!mine) {
                Text(
                    if (look == Look.OTHER_BOT) "🤖 ${line.sender.name}" else line.sender.name,
                    Modifier.padding(start = 4.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (look == Look.OTHER_BOT) otherBotLabelColor(colors) else colors.onSurfaceVariant,
                )
            }
            Box(
                Modifier.widthIn(max = 300.dp)
                    .background(background, RoundedCornerShape(16.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (mine) Text(line.text, color = foreground) else Markdown(line.text, color = foreground)
            }
            when (val delivery = line.delivery) {
                BotChatLine.Delivery.Sending -> Status("Sending…", colors.onSurfaceVariant)
                // Stacked, not side by side: a long reason would squeeze the button to nothing.
                is BotChatLine.Delivery.NotSent -> Column(horizontalAlignment = Alignment.End) {
                    Status("Not sent: ${delivery.reason}", colors.error)
                    TextButton(onClick = { onRetry(line.id) }) { Text("Try again") }
                }
                // It may be in the session already: say so, and offer nothing that would send it twice.
                BotChatLine.Delivery.Forwarded ->
                    Status("Passed on while ${bot.name} was busy. Radio can't confirm it arrived: check the chat.", colors.onSurfaceVariant)
                BotChatLine.Delivery.Stored -> Unit
            }
        }
    }
}

/**
 * The other bot's name above its message: the theme's tertiary, which reads on the dark background but is too
 * light on the light one (2.8:1), so there it is taken halfway to onTertiaryContainer (above 4.5:1).
 */
internal fun otherBotLabelColor(colors: ColorScheme): Color =
    if (colors.background.luminance() > 0.5f) lerp(colors.tertiary, colors.onTertiaryContainer, 0.5f) else colors.tertiary

@Composable
private fun Status(text: String, color: Color) {
    Text(text, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall, color = color)
}

@Composable
private fun Composer(bot: Bot, onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f).testTag("bot-chat-input"),
            placeholder = { Text("Message ${bot.name}'s Bot Chat") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
        Button(
            onClick = {
                onSend(text)
                text = ""
            },
            enabled = text.isNotBlank(),
            modifier = Modifier.padding(start = 8.dp),
        ) { Text("Send") }
    }
}
