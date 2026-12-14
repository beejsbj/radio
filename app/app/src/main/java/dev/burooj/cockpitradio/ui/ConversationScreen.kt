package dev.burooj.cockpitradio.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.attachments.AttachmentPolicy
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.Draft
import dev.burooj.cockpitradio.conversation.MessageKind
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.store.Conversation
import dev.burooj.cockpitradio.store.SyncStatus
import dev.burooj.cockpitradio.ui.markdown.Markdown
import kotlinx.coroutines.flow.drop

/**
 * One bot's conversation (T-222), read only from the phone's copy (the conversation store): replies
 * in Markdown as they stream, "working" lines for the tools the bot uses, approval and question cards
 * answered with a tap, and call turns inline as transcripts.
 */
@Composable
fun ConversationScreen(model: RadioViewModel, botId: String, onCall: (Bot) -> Unit, onBack: () -> Unit) {
    val bots by model.bots.collectAsStateWithLifecycle()
    val conversation by remember(botId) { model.conversation(botId) }
        .collectAsStateWithLifecycle(initialValue = Conversation())
    val stream by model.status.collectAsStateWithLifecycle()
    val loadingOlder by model.loadingOlder.collectAsStateWithLifecycle()
    val bot = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == botId }
        ?: Bot(botId, botId, null, null, null, false)

    // Follow the backend only while this screen is shown: leaving it or sending the app to the
    // background closes the connection, and coming back reconnects. The stored copy shows either way.
    LifecycleStartEffect(botId) {
        model.open(botId)
        onStopOrDispose { model.close(botId) }
    }

    // What Burooj is attaching (T-223): the photo picker, the camera and the file picker hand back URIs, which
    // the view model copies into Radio's storage at once.
    val draft by remember(botId) { model.draft(botId) }.collectAsStateWithLifecycle(initialValue = Draft())
    val context = LocalContext.current
    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AttachmentPolicy.MAX_COUNT),
    ) { uris -> if (uris.isNotEmpty()) model.attach(botId, uris.map { it.toString() }) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.attach(botId, uris.map { it.toString() })
    }
    // The camera writes into Radio's cache through a FileProvider; the shot is copied into storage like any
    // other file and the cache copy removed at once.
    var shot by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val path = shot
        shot = null
        if (path != null) {
            if (taken) model.attach(botId, listOf(Uri.fromFile(File(path)).toString()), deleteAfter = path)
            else File(path).delete()
        }
    }

    val voice = rememberVoiceMessages(model, bot)
    WithVoicePlayback(voice) {
    CompositionLocalProvider(LocalAttachmentImages provides { attachment -> model.images.load(botId, attachment) }) {
        ConversationContent(
            bot = bot,
            messages = conversation.messages,
            stream = stream,
            onSend = { model.send(botId, it) },
            onAnswer = { cardId, choice -> model.answer(botId, cardId, choice) },
            onRetry = { model.retry(botId, it) },
            onDiscard = { model.discard(botId, it) },
            onCall = { onCall(bot) },
            onBack = onBack,
            onAnswerChoices = { cardId, choices -> model.answerChoices(botId, cardId, choices) },
            hasOlder = conversation.hasOlder,
            loadingOlder = loadingOlder,
            onLoadOlder = { model.loadOlder(botId) },
            draft = draft,
            onPickPhoto = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            onTakePhoto = {
                val file = File(File(context.cacheDir, "camera").also { it.mkdirs() }, "${UUID.randomUUID()}.jpg")
                shot = file.path
                camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.files", file))
            },
            onPickFile = { filePicker.launch(arrayOf("application/pdf", "text/*", "image/*", "application/json", "application/xml")) },
            onRemoveAttachment = { model.removeAttachment(botId, it) },
            onDismissNotice = { model.dismissNotice(botId) },
            onDraftTextTaken = { model.consumeDraftText(botId) },
            voice = voice,
        )
    }
    }
}

/** The screen without its view model, so it can be drawn from fixtures (the screenshot proof). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationContent(
    bot: Bot,
    messages: List<ChatMessage>,
    stream: SyncStatus,
    onSend: (String) -> Unit,
    onAnswer: (cardId: String, choice: String) -> Unit,
    onRetry: (String) -> Unit,
    onCall: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onAnswerChoices: (cardId: String, choices: List<String>) -> Unit = { _, _ -> },
    /** Lets a message marked not sent go, with its files (T-251). */
    onDiscard: (String) -> Unit = {},
    /** Older messages exist beyond the top of [messages] (T-229): reaching the top asks for them. */
    hasOlder: Boolean = false,
    loadingOlder: Boolean = false,
    onLoadOlder: () -> Unit = {},
    draft: Draft = Draft(),
    onPickPhoto: () -> Unit = {},
    onTakePhoto: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onRemoveAttachment: (path: String) -> Unit = {},
    onDismissNotice: () -> Unit = {},
    onDraftTextTaken: () -> Unit = {},
    /** Voice messages (T-224): the microphone, the settings and playing a voice reply. */
    voice: VoiceMessages = VoiceMessages.None,
) {
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                        }
                    },
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            BotFace(bot, size = 40)
                            Column {
                                Text(bot.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                Text(
                                    statusLine(bot, stream),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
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
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            // Keyed on the bot: the scroll position, the following flag and the placed guard belong to one conversation.
            key(bot.id) {
                Messages(
                    bot,
                    messages,
                    waitingForSignal = !stream.connected,
                    onAnswer = onAnswer,
                    onAnswerChoices = onAnswerChoices,
                    onRetry = onRetry,
                    onDiscard = onDiscard,
                    hasOlder = hasOlder,
                    loadingOlder = loadingOlder,
                    onLoadOlder = onLoadOlder,
                    modifier = Modifier.weight(1f),
                )
            }
            Composer(
                bot, draft, onSend = onSend, onPickPhoto = onPickPhoto, onTakePhoto = onTakePhoto, onPickFile = onPickFile,
                onRemoveAttachment = onRemoveAttachment, onDismissNotice = onDismissNotice, onDraftTextTaken = onDraftTextTaken,
                voice = voice,
            )
        }
    }
}

/** Real states only (PICK.md #5): what the bot is doing, or why the phone isn't following it. */
private fun statusLine(bot: Bot, stream: SyncStatus): String = when {
    stream.working -> "Working…"
    stream.problem != null -> stream.problem
    !stream.connected -> "Offline: showing what's on this phone"
    bot.isDefault -> "Default bot"
    else -> bot.description ?: "Ready"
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

@Composable
private fun Messages(
    bot: Bot,
    messages: List<ChatMessage>,
    waitingForSignal: Boolean,
    onAnswer: (String, String) -> Unit,
    onAnswerChoices: (String, List<String>) -> Unit,
    onRetry: (String) -> Unit,
    onDiscard: (String) -> Unit,
    hasOlder: Boolean,
    loadingOlder: Boolean,
    onLoadOlder: () -> Unit,
    modifier: Modifier,
) {
    val listState = rememberLazyListState()
    val last = messages.lastOrNull()
    // Follow the end as messages arrive and as a streaming reply grows, but only while Burooj is at
    // the end: once they scroll back to read, the list stays where they put it until they return or
    // send something.
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) following = false }
    }
    LaunchedEffect(listState) {
        // Each time a scroll ends (Burooj's or this list's own), follow again only if it ended at the end.
        snapshotFlow { listState.isScrollInProgress }.drop(1).collect { scrolling ->
            if (!scrolling) following = !listState.canScrollForward
        }
    }
    // Burooj's own new message brings the list back to the end, even from far up (T-222 review):
    // they are looking at what they just sent, and the reply comes in under it.
    var lastId by remember { mutableStateOf(last?.id) }
    // Keyed on the count as well as the last message: a send that is not confirmed yet is listed after every
    // confirmed message, so a reply arriving meanwhile is inserted ahead of it and only the count changes.
    // That is safe for scroll-back because the effect only moves the list while it is following the end, and
    // the list keeps the message being read in place as older ones are added above it (items are keyed by id).
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(last?.id, last?.text?.length, messages.size) {
        if (last?.id != lastId) {
            lastId = last?.id
            if (last?.author == Author.Burooj) following = true
        }
        if (following && messages.isNotEmpty()) listState.scrollToEnd(messages.lastIndex)
        if (messages.isNotEmpty()) placed = true
    }
    // Reaching the top asks for the next older page, once the list has been placed (a list that has only
    // just opened is at its top for a moment before it is scrolled to the end). When a page lands the
    // oldest message changes, so a screen still not full asks again; one that is full waits for the next scroll.
    val atTop by remember { derivedStateOf { !listState.canScrollBackward } }
    val oldest = messages.firstOrNull()?.id
    LaunchedEffect(hasOlder, placed, atTop, oldest) {
        if (hasOlder && placed && atTop) onLoadOlder()
    }
    Box(modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag("messages"),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(messages, key = { it.id }, contentType = { it.kind }) { message ->
                Item(bot, message, waitingForSignal, onAnswer, onAnswerChoices, onRetry, onDiscard)
            }
        }
        if (loadingOlder) {
            // Over the list, not in it, so it can't take the place of the message being read.
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
            ) {
                Text("Loading earlier messages…", Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** To the very end of the last item, which may be taller than the screen (a long reply streaming in). */
private suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    scrollToItem(lastIndex)
    val info = layoutInfo
    val lastItem = info.visibleItemsInfo.lastOrNull() ?: return
    val overflow = lastItem.offset + lastItem.size - (info.viewportEndOffset - info.afterContentPadding)
    if (overflow > 0) scrollBy(overflow.toFloat())
}

@Composable
private fun Item(
    bot: Bot,
    message: ChatMessage,
    waitingForSignal: Boolean,
    onAnswer: (String, String) -> Unit,
    onAnswerChoices: (String, List<String>) -> Unit,
    onRetry: (String) -> Unit,
    onDiscard: (String) -> Unit,
) {
    when {
        message.author == Author.Notice -> Text(
            message.text,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
        message.kind == MessageKind.Tool -> ToolLine(bot, message)
        message.kind == MessageKind.Approval -> ApprovalCard(bot, message, onAnswer)
        message.kind == MessageKind.Question -> QuestionCard(bot, message, onAnswer, onAnswerChoices)
        message.kind == MessageKind.VoiceTurn -> VoiceTurnBubble(message)
        message.author == Author.Burooj -> MyBubble(message, waitingForSignal, onRetry, onDiscard)
        else -> BotReply(message)
    }
}

/** Burooj's typed message: right-aligned, on the accent colour. */
@Composable
private fun MyBubble(message: ChatMessage, waitingForSignal: Boolean, onRetry: (String) -> Unit, onDiscard: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (message.text.isNotEmpty() || message.attachments.isEmpty()) Surface(
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp, bottomStart = 26.dp, bottomEnd = 8.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.widthIn(max = 320.dp).padding(start = 48.dp),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                // A message he recorded (T-224) is its transcript: the words, marked as spoken. No audio is kept.
                if (message.kind == MessageKind.VoiceMessage) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 2.dp)) {
                    Icon(painterResource(R.drawable.ic_mic), contentDescription = null, modifier = Modifier.size(14.dp))
                    Text("Voice message", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                }
                Text(message.text, style = MaterialTheme.typography.bodyLarge)
            }
        }
        // What Burooj attached (T-223) goes with the message; a message of only a file has no bubble of words.
        if (message.attachments.isNotEmpty()) AttachmentTiles(message.attachments, Modifier.padding(top = 6.dp))
        val note = when (message.delivery) {
            Delivery.Sending -> if (waitingForSignal) "Waiting for signal" else "Sending"
            Delivery.Failed -> message.problem?.let { "Not sent: $it · tap to try again" } ?: "Not sent · tap to try again"
            Delivery.Sent -> null
        }
        if (note != null) {
            Text(
                note,
                style = MaterialTheme.typography.labelSmall,
                color = if (message.delivery == Delivery.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, end = 6.dp)
                    .then(if (message.delivery == Delivery.Failed) Modifier.clickable { onRetry(message.id) } else Modifier),
            )
        }
        // Burooj can let a failed message go, files and all (T-251), after being asked: it can't be undone.
        if (message.delivery == Delivery.Failed) {
            var asking by remember { mutableStateOf(false) }
            Text(
                "Discard",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp, end = 6.dp).clickable { asking = true },
            )
            if (asking) {
                val files = message.attachments.size
                AlertDialog(
                    onDismissRequest = { asking = false },
                    text = { Text(when (files) { 0 -> "Discard this message?"; 1 -> "Discard this message and its file?"; else -> "Discard this message and its $files files?" }) },
                    confirmButton = {
                        TextButton({ asking = false; onDiscard(message.id) }, Modifier.testTag("confirm-discard")) { Text("Discard") }
                    },
                    dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
                )
            }
        }
    }
}

/** A bot's reply, in Markdown, on a card. */
@Composable
private fun BotReply(message: ChatMessage) {
    Column(Modifier.fillMaxWidth()) {
    Surface(
        shape = RoundedCornerShape(topStart = 8.dp, topEnd = 26.dp, bottomStart = 26.dp, bottomEnd = 26.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Markdown(
            message.text,
            Modifier.padding(horizontal = 18.dp, vertical = 14.dp).animateContentSize(),
            streaming = message.streaming,
        )
    }
    // A reply to a voice message (T-224) can be played; a typed message's reply never has this.
    if (message.kind == MessageKind.VoiceReply) VoiceReplyPlay(message)
    }
}

/** The "working" line: what the bot is doing with a tool, with the expressive loading shape while it runs. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ToolLine(bot: Bot, message: ChatMessage) {
    Row(
        Modifier.padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (message.streaming) {
                LoadingIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.tertiary)
            } else {
                Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.outline, CircleShape))
            }
        }
        val scheme = MaterialTheme.colorScheme
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                if (message.streaming) {
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = scheme.primary, fontWeight = FontWeight.SemiBold))
                    append("Working… ")
                    pop()
                }
                append("${bot.name} ")
                append(message.text)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (message.streaming) scheme.onSurface else scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CardHeader(kind: String, bot: Bot, hint: String?, accent: Color) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$kind · ${bot.name}".uppercase(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.ExtraBold,
            color = accent,
            modifier = Modifier.weight(1f),
        )
        if (hint != null) {
            Text(hint.uppercase(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.ExtraBold, color = accent)
        }
    }
}

/** An approval the bot's run is waiting on. A tap answers it through the outbox. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ApprovalCard(bot: Bot, message: ChatMessage, onAnswer: (String, String) -> Unit) {
    val card = message.card ?: Card(emptyList())
    val scheme = MaterialTheme.colorScheme
    val open = card.state == CardState.Open
    // "Always" changes what Hermes Agent asks from then on, so it takes a second, deliberate tap.
    var confirmingAlways by rememberSaveable(message.id) { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerLowest,
        border = BorderStroke(2.dp, if (open) scheme.primary else scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CardHeader("Approval", bot, hint = null, accent = if (open) scheme.primary else scheme.onSurfaceVariant)
            Markdown(message.text)
            when {
                open && confirmingAlways -> AlwaysAllowConfirmation(
                    onConfirm = {
                        confirmingAlways = false
                        onAnswer(message.id, ALWAYS)
                    },
                    onCancel = { confirmingAlways = false },
                )
                open -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.choices.forEach { choice ->
                        ApprovalButton(choice) {
                            if (choice.choice == ALWAYS) confirmingAlways = true else onAnswer(message.id, choice.choice)
                        }
                    }
                }
                else -> CardOutcome(card, labelOf = { answer -> card.choices.firstOrNull { it.choice == answer }?.label ?: answer })
            }
        }
    }
}

/** The approval choice that stops Hermes Agent asking about commands like this one. */
private const val ALWAYS = "always"

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AlwaysAllowConfirmation(onConfirm: () -> Unit, onCancel: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Always allow? Hermes Agent will stop asking before commands like this one, from now on.",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onConfirm, shapes = ButtonDefaults.shapes()) { Text("Yes, always allow") }
            OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ApprovalButton(choice: CardChoice, onClick: () -> Unit) {
    when (choice.style) {
        "primary" -> Button(onClick = onClick, shapes = ButtonDefaults.shapes()) { Text(choice.label) }
        "danger" -> OutlinedButton(
            onClick = onClick,
            shapes = ButtonDefaults.shapes(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text(choice.label) }
        else -> FilledTonalButton(onClick = onClick, shapes = ButtonDefaults.shapes()) { Text(choice.label) }
    }
}

/** What happened to a card once it stopped taking taps. */
@Composable
private fun CardOutcome(card: Card, labelOf: (String) -> String) {
    val scheme = MaterialTheme.colorScheme
    val (text, color) = when (card.state) {
        CardState.Sending -> "Sending “${labelOf(card.answer.orEmpty())}”…" to scheme.primary
        CardState.Answered -> (card.answer?.let { "Answered: ${labelOf(it)}" } ?: "Answered elsewhere") to LocalRadioColors.current.gateOpen
        CardState.Closed -> (if (card.answer != null) "Too late: it had already closed" else "Closed without an answer") to scheme.onSurfaceVariant
        CardState.Refused -> ("Radio isn't allowed to answer this one, so “${labelOf(card.answer.orEmpty())}” wasn't sent. " +
            "Hermes Agent is still waiting: answer it where it was asked.") to scheme.error
        CardState.Open -> "" to scheme.onSurface
    }
    Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = color)
}

/**
 * A question from the bot: its choices start unanswered (PICK.md #7); the chosen one stays marked. A
 * multi-select question takes several: taps choose, and Send answers with them all.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun QuestionCard(bot: Bot, message: ChatMessage, onAnswer: (String, String) -> Unit, onAnswerChoices: (String, List<String>) -> Unit) {
    val card = message.card ?: Card(emptyList())
    val scheme = MaterialTheme.colorScheme
    val open = card.state == CardState.Open
    val multi = card.multiSelect && card.choices.isNotEmpty()
    var chosen by rememberSaveable(message.id) { mutableStateOf(emptyList<String>()) }
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainer,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val hint = when {
                !open -> null
                card.choices.isEmpty() -> "Reply below"
                multi -> "Choose any, then send"
                else -> "Tap to answer"
            }
            CardHeader("Question", bot, hint = hint, accent = scheme.onSurfaceVariant)
            Markdown(message.text)
            if (card.choices.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.choices.forEach { choice ->
                        OutlinedToggleButton(
                            checked = when {
                                !multi -> card.answer == choice.choice
                                open -> choice.choice in chosen
                                else -> choice.choice in card.answers
                            },
                            onCheckedChange = {
                                if (!multi) onAnswer(message.id, choice.choice)
                                else chosen = if (choice.choice in chosen) chosen - choice.choice else chosen + choice.choice
                            },
                            enabled = open,
                        ) { Text(choice.label) }
                    }
                }
            }
            if (multi && open) {
                Button(
                    // In the order the question offered them, whatever order they were tapped in.
                    onClick = { onAnswerChoices(message.id, card.choices.map { it.choice }.filter { it in chosen }) },
                    enabled = chosen.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Send answers") }
            }
            if (!open) CardOutcome(card, labelOf = { it })
        }
    }
}

/**
 * One of Burooj's turns in a call, as its transcript (T-211's voice turns). Expressive Pulse's voice
 * bubble; no audio is kept, so its round badge marks speech rather than offering playback.
 * shortcut: no play control, because no audio is kept; add one if a call ever keeps its audio.
 */
@Composable
private fun VoiceTurnBubble(message: ChatMessage) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.widthIn(max = 320.dp).padding(start = 48.dp),
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(40.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_mic), contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp))
                }
                Column(Modifier.padding(start = 12.dp)) {
                    Text("Said in a call", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary)
                    Text("“${message.text}”", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
private fun Composer(
    bot: Bot,
    draft: Draft,
    onSend: (String) -> Unit,
    onPickPhoto: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onDismissNotice: () -> Unit,
    onDraftTextTaken: () -> Unit,
    voice: VoiceMessages,
) {
    var text by rememberSaveable { mutableStateOf("") }
    // Words a share put in the composer (T-223): taken once, in front of anything Burooj had started typing.
    LaunchedEffect(draft.prefill) {
        draft.prefill?.let {
            text = if (text.isBlank()) it else "$it\n$text"
            onDraftTextTaken()
        }
    }
    Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 10.dp)) {
        DraftPreviews(draft.attachments, draft.notice, onRemove = onRemoveAttachment, onDismissNotice = onDismissNotice)
        if (voice.available) RecordingStrip(bot, voice)
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(32.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(Modifier.padding(start = 2.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                AttachButton(onPickPhoto, onTakePhoto, onPickFile)
                if (voice.available) MicControl(voice)
                TextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Message ${bot.name}…") },
                    maxLines = 5,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
                IconButton(
                    onClick = {
                        onSend(text)
                        text = ""
                    },
                    enabled = text.isNotBlank() || draft.attachments.isNotEmpty(),
                ) {
                    Icon(painterResource(R.drawable.ic_send), contentDescription = "Send")
                }
            }
        }
    }
}
