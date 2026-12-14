package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.Draft
import dev.burooj.cockpitradio.conversation.RadioViewModel
import kotlinx.coroutines.launch

/**
 * A bot's Bot Chat (T-268): its Hermes Agent session where it can message other bots, as its own conversation.
 * Since T-290 it is drawn from the conversation's own parts, so the two read as one app: the same list (following the
 * end only while Burooj is there, with jump to latest), [BotReply], [MyBubble], [HoldForActions] and Markdown, and the
 * same [Composer]. What is different is only who may speak: another bot's reply carries its face and name.
 */
@Composable
fun BotChatRoute(radio: RadioViewModel, botId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val graph = remember { RadioGraph.get(context) }
    val bots by radio.bots.collectAsStateWithLifecycle()
    val known = (bots as? BotsState.Loaded)?.bots.orEmpty()
    val bot = known.firstOrNull { it.id == botId }
        ?: Bot(botId, botId, null, null, null, false, botChat = true)
    val sends = graph.botChatSends
    val outbox = graph.botChatOutbox
    if (sends == null || outbox == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val model = remember(botId) { BotChatModel(botId, graph.backend, sends, outbox, schedule = graph.scheduler::schedule) }
    BotChatScreen(bot, model, onBack, bots = known)
}

@Composable
fun BotChatScreen(bot: Bot, model: BotChatModel, onBack: () -> Unit, bots: List<Bot> = emptyList()) {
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
        bots = bots,
    )
}

/**
 * The screen without its model, so it can be drawn from fixtures. [bots] is what the app knows of the other bots, for
 * their faces; a speaker it doesn't list gets a face from its name.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotChatContent(
    bot: Bot,
    state: BotChatState,
    onSend: (String) -> Unit,
    onRetry: (String) -> Unit,
    onBack: () -> Unit,
    bots: List<Bot> = emptyList(),
) = BotTheme(bot) { // the bot's own colour on its Bot Chat, as on its conversation (T-288)
    val feed = remember(bot, state.lines, bots) { botChatFeed(bot, state.lines, bots) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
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
                    // Keyed on the bot, as a conversation's list is: its scroll position and following flag are one chat's.
                    else -> key(bot.id) {
                        // shortcut: Edit and Discard are hidden for a Bot Chat send (onDiscard = null in Messages), because
                        // BotChatModel can't take a send back; Retry stays. Show them once the model can discard.
                        MessageActionsHost(
                            feed.messages, working = state.working, onRetry = onRetry,
                            onEdit = {}, onDiscard = {}, onResend = { _, _ -> }, voice = VoiceMessages.None,
                        ) {
                            Messages(
                                bot, feed.messages,
                                waitingForSignal = !state.connected,
                                onAnswer = { _, _ -> },
                                onAnswerChoices = { _, _ -> },
                                onRetry = onRetry,
                                onDiscard = null,
                                hasOlder = false,
                                loadingOlder = false,
                                onLoadOlder = {},
                                loaded = !state.loading,
                                modifier = Modifier.fillMaxSize(),
                                working = state.working,
                                speakerOf = { feed.speakers[it.id] },
                            )
                        }
                    }
                }
            }
            if (state.problem == null) {
                Composer(bot, Draft(), onSend = onSend, attachable = false, placeholder = "Message ${bot.name}'s Bot Chat…")
            }
        }
    }
}

/** What the conversation's list draws for a Bot Chat: its lines as messages, and which bot spoke each other-bot reply. */
internal class BotChatFeed(val messages: List<ChatMessage>, val speakers: Map<String, Bot>)

/**
 * A Bot Chat's lines as the conversation's messages. Burooj's keep their delivery (on its way, refused with the
 * backend's words); one passed on to a busy session is followed by a notice that says so, since Radio can't confirm it
 * arrived. A Hermes Agent notice stays a notice, naming who sent it. Every change of speaker is headed (T-290 round 2):
 * a bot's reply is paired with that bot, [bot] itself included, so it is never read as the words of the bot above it
 * (the face and name come from [bots], else are made from the sender's name). Consecutive lines from one bot share the
 * header; Burooj's lines carry none, and a line of his or a notice between two of one bot's brings its header back.
 */
internal fun botChatFeed(bot: Bot, lines: List<BotChatLine>, bots: List<Bot>): BotChatFeed {
    val speakers = mutableMapOf<String, Bot>()
    val messages = buildList {
        var above: Sender? = null // who wrote the line just above this one
        for (line in lines) {
            when (line.sender.kind) {
                Sender.Kind.BUROOJ -> {
                    val delivery = when (line.delivery) {
                        BotChatLine.Delivery.Sending -> Delivery.Sending
                        is BotChatLine.Delivery.NotSent -> Delivery.Failed
                        else -> Delivery.Sent
                    }
                    val reason = (line.delivery as? BotChatLine.Delivery.NotSent)?.reason
                    add(ChatMessage(line.id, Author.Burooj, line.text, delivery = delivery, problem = reason, at = line.createdAt))
                    if (line.delivery == BotChatLine.Delivery.Forwarded) {
                        add(ChatMessage(
                            "forwarded:${line.id}", Author.Notice,
                            "Passed on while ${bot.name} was busy. Radio can't confirm it arrived: check the chat.",
                        ))
                    }
                }
                Sender.Kind.NOTICE -> add(ChatMessage(line.id, Author.Notice, "${line.sender.name}: ${line.text}", at = line.createdAt))
                Sender.Kind.BOT -> {
                    add(ChatMessage(line.id, Author.Bot, line.text, at = line.createdAt))
                    val sameAsAbove = above?.kind == Sender.Kind.BOT && above.botId == line.sender.botId && above.name == line.sender.name
                    if (!sameAsAbove) {
                        speakers[line.id] = if (line.sender.botId == bot.id) bot else bots.firstOrNull { it.id == line.sender.botId }
                            ?: Bot(line.sender.botId ?: line.sender.name, line.sender.name, null, null, null, false)
                    }
                }
            }
            above = line.sender
        }
    }
    return BotChatFeed(messages, speakers)
}
