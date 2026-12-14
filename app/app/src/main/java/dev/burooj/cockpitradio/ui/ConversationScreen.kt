// Adapted from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile/src/features/threads/ThreadFeed.tsx (Burooj's message, lines 2623-2905; the bot's reply,
//     2914-2986; the entrance, 437)
//   apps/mobile/src/features/threads/thread-work-log.tsx and work-log-layout.tsx (the tool row's sizes)
//   apps/mobile/src/features/threads/floating-working-control.tsx (jump to latest: 44 dp, slides in over 240 ms)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import dev.burooj.cockpitradio.ui.feed.ACTIVITY_HOLD_MS
import dev.burooj.cockpitradio.ui.feed.ActivityRow
import dev.burooj.cockpitradio.ui.feed.ApprovalCard
import dev.burooj.cockpitradio.ui.feed.FeedRow
import dev.burooj.cockpitradio.ui.feed.MessageRow
import dev.burooj.cockpitradio.ui.feed.QuestionCard
import dev.burooj.cockpitradio.ui.feed.WorkLog
import dev.burooj.cockpitradio.ui.feed.WorkLogRow
import dev.burooj.cockpitradio.ui.feed.activityOf
import dev.burooj.cockpitradio.ui.feed.feedRows
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * One bot's conversation (T-222), read only from the phone's copy (the conversation store): replies
 * in Markdown as they stream, "working" lines for the tools the bot uses, approval and question cards
 * answered with a tap, and call turns inline as transcripts.
 */
@Composable
fun ConversationScreen(model: RadioViewModel, botId: String, onCall: (Bot) -> Unit, onBack: () -> Unit) {
    val bots by model.bots.collectAsStateWithLifecycle()
    // Null until the stored copy has been read, so an empty conversation can be told from one not loaded yet.
    val stored by remember(botId) { model.conversation(botId).map<Conversation, Conversation?> { it } }
        .collectAsStateWithLifecycle(initialValue = null)
    val conversation = stored ?: Conversation()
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
            loaded = stored != null,
            synced = conversation.synced,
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
            onEdit = { model.keepAsDraft(botId, it) },
            onResend = { text, voiceMessage -> model.resend(botId, text, voiceMessage) },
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
    /** An unsent message's words, taken back to the composer to edit (T-269). */
    onEdit: (String) -> Unit = {},
    /** A failed turn's question, asked again as a new message (T-269). */
    onResend: (text: String, voiceMessage: Boolean) -> Unit = { _, _ -> },
    /** False until the phone's stored copy has been read: what shows first after that is history, not new. */
    loaded: Boolean = true,
    /** False until a catch-up has answered for this bot once: before that, empty is not yet "nothing said". */
    synced: Boolean = true,
) = BotTheme(bot) { // the bot's own colour on its conversation's accents (T-269 wave 2)
    // Held once for the whole screen: the face, the status line and the empty state say the same thing.
    val presence = rememberHeldPresence(presenceOf(stream, messages))
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = { ConversationTopBar(bot, presence, stream, voice, onBack = onBack, onCall = onCall) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
        Column(Modifier.fillMaxSize().imePadding()) {
            // Keyed on the bot: the scroll position, the following flag and the placed guard belong to one conversation.
            key(bot.id) {
                MessageActionsHost(messages, working = stream.working, onRetry = onRetry, onEdit = onEdit, onDiscard = onDiscard, onResend = onResend, voice = voice) {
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
                    loaded = loaded,
                    modifier = Modifier.weight(1f),
                    working = stream.working,
                )
                }
            }
            Composer(
                bot, draft, onSend = onSend, onPickPhoto = onPickPhoto, onTakePhoto = onTakePhoto, onPickFile = onPickFile,
                onRemoveAttachment = onRemoveAttachment, onDismissNotice = onDismissNotice, onDraftTextTaken = onDraftTextTaken,
                voice = voice,
            )
        }
        // The empty and offline states (T-269 wave 2): designed, never a blank screen.
        // Only once the stored copy is read and a catch-up has answered: an empty list before that is not yet an
        // empty conversation (a bot this phone has never synced may have a long history on bjslab).
        // While the bot is working the activity line says so alone (T-286).
        if (loaded && messages.isEmpty() && !hasOlder && !stream.working) {
            if (synced) EmptyConversation(bot, Modifier.align(Alignment.Center), presence = presence)
            else CatchingUp(bot, Modifier.align(Alignment.Center), presence = presence)
        }
        OfflinePill(presence, stream, Modifier.align(Alignment.TopCenter))
        }
    }
}

/**
 * The list of a conversation, and of a Bot Chat (T-290): the same follow-the-end, jump-to-latest, pinning and rhythm.
 * [onDiscard] null says a refused message of Burooj's can be tried again but not edited or discarded. [speakerOf]
 * names the bot that wrote a reply when it isn't the bot whose screen this is (Bot Chat); null draws the plain reply.
 */
@Composable
internal fun Messages(
    bot: Bot,
    messages: List<ChatMessage>,
    waitingForSignal: Boolean,
    onAnswer: (String, String) -> Unit,
    onAnswerChoices: (String, List<String>) -> Unit,
    onRetry: (String) -> Unit,
    onDiscard: ((String) -> Unit)?,
    hasOlder: Boolean,
    loadingOlder: Boolean,
    onLoadOlder: () -> Unit,
    loaded: Boolean,
    modifier: Modifier,
    working: Boolean = false,
    speakerOf: (ChatMessage) -> Bot? = { null },
) {
    val listState = rememberLazyListState()
    val last = messages.lastOrNull()
    // T-269 wave 2: a turn's tools fold into one work-log row, so the list draws rows, not messages.
    val rows = remember(messages) { feedRows(messages) }
    // The living activity row: kept ACTIVITY_HOLD_MS after the work ends, fading, so a quick gap between
    // tools doesn't make it blink and the list doesn't jump.
    val live = remember(messages, working, bot.name) { activityOf(messages, working, bot.name) }
    var activity by remember { mutableStateOf(live) }
    LaunchedEffect(live) {
        if (live != null) activity = live
        else if (activity != null) {
            delay(ACTIVITY_HOLD_MS)
            activity = null
        }
    }
    // Burooj's own message is pinned just under the top bar while the reply grows into the room below it
    // (gap slice 4; OpenBot's idea, from the clean-room description). The room is a spacer at the list's end.
    var pinned by remember { mutableStateOf<String?>(null) }
    val lastKey by rememberUpdatedState(if (activity != null) ACTIVITY else rows.lastOrNull()?.key)
    // The room is copied into its own state only when it changes: the list's item builder reads it, and a value
    // derived straight from the list's layout would rebuild the items, and so measure again, on every frame.
    var room by remember { mutableIntStateOf(0) }
    LaunchedEffect(listState) {
        snapshotFlow {
            val key = pinned ?: return@snapshotFlow 0
            val info = listState.layoutInfo
            val shown = info.visibleItemsInfo
            val mine = shown.firstOrNull { it.key == key } ?: return@snapshotFlow 0
            // Only once the end is in view: until then what is below may be taller than the screen.
            if (shown.none { it.key == lastKey }) return@snapshotFlow 0
            val end = shown.filter { it.key != PIN_ROOM }.maxOf { it.offset + it.size }
            val height = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
            (height - (end - mine.offset)).coerceAtLeast(0)
        }.collect { room = it }
    }
    val items = rows.size + (if (activity != null) 1 else 0) + (if (room > 0) 1 else 0)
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
    // The keyboard (or anything else) shrinking the list lifts it only when Burooj is at the end; scrolled
    // up, what he is reading stays where it is.
    val lastItem by rememberUpdatedState(items - 1)
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }.drop(1).collect {
            if (following && lastItem >= 0) listState.scrollToEnd(lastItem)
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
    LaunchedEffect(last?.id, last?.text?.length, messages.size, items, room) {
        if (last?.id != lastId) {
            lastId = last?.id
            if (last?.author == Author.Burooj) {
                following = true
                pinned = last.id
            }
        }
        if (following && items > 0) listState.scrollToEnd(items - 1)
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
    // Only rows that arrive while the screen is open fade in, as T3 Code's fresh rows do (T-269): not what
    // the phone already held when it opened, and not older pages loaded above.
    val arrivals = rememberArrivals(messages, loaded)
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    Box(modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag("messages"),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        ) {
            itemsIndexed(rows, key = { _, it -> it.key }, contentType = { _, it -> if (it is MessageRow) it.message.kind else "work" }) { index, row ->
                val firstId = when (row) {
                    is MessageRow -> row.message.id
                    is WorkLog -> row.steps.first().id
                }
                Box(
                    Modifier
                        .animateItem(
                            fadeInSpec = if (firstId in arrivals) tween(ENTRANCE_MS) else null,
                            placementSpec = null,
                            fadeOutSpec = null,
                        )
                        .padding(bottom = gapAfter(row, rows.getOrNull(index + 1))),
                ) {
                    when (row) {
                        is MessageRow -> Item(bot, row.message, waitingForSignal, onAnswer, onAnswerChoices, onRetry, onDiscard, speakerOf(row.message))
                        is WorkLog -> WorkLogRow(row)
                    }
                }
            }
            activity?.let { shown ->
                item(key = ACTIVITY, contentType = ACTIVITY) {
                    ActivityRow(bot, shown, leaving = live == null, modifier = Modifier.animateItem(placementSpec = null))
                }
            }
            if (room > 0) item(key = PIN_ROOM, contentType = PIN_ROOM) {
                Spacer(Modifier.height(with(LocalDensity.current) { room.toDp() }))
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
        // Jump to latest (gap slice 4, T3 Code's floating control): a 44 dp button that slides in while
        // Burooj is away from the end, and takes him back with a selection tick.
        val away by remember { derivedStateOf { !following && listState.canScrollForward } }
        AnimatedVisibility(
            visible = away,
            enter = slideInVertically(tween(JUMP_MS)) { it } + fadeIn(tween(JUMP_MS)),
            exit = slideOutVertically(tween(JUMP_MS)) { it } + fadeOut(tween(JUMP_MS)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        ) {
            // A 48 dp target around the 44 dp button (review of #64).
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) {
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        following = true
                        scope.launch { if (items > 0) listState.animateToEnd(items - 1) }
                    }
                    .semantics { contentDescription = "Jump to latest" },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 3.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.ic_arrow_downward), contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/** The list's own items after the feed rows. */
private const val ACTIVITY = "activity"
private const val PIN_ROOM = "pin-room"

/** T3 Code's jump-to-latest slides in over 240 ms. */
private const val JUMP_MS = 240

/** Like [scrollToEnd], animated: the jump button's way back. */
private suspend fun LazyListState.animateToEnd(lastIndex: Int) {
    // From far up, a short hop first, so the animation isn't a long blur of history.
    if (lastIndex - firstVisibleItemIndex > 12) scrollToItem(lastIndex - 6)
    animateScrollToItem(lastIndex)
    scrollToEnd(lastIndex)
}

/** T3 Code's entrance: a new row fades in over 220 ms. */
private const val ENTRANCE_MS = 220

/**
 * The ids of the messages that arrived while this list was open. What the phone held when the screen
 * opened (its first loaded showing, which may be empty) is history, and so is every older page loaded
 * above it later; neither animates.
 */
@Composable
private fun rememberArrivals(messages: List<ChatMessage>, loaded: Boolean): Set<String> {
    val state = remember { ArrivalState() }
    return remember(messages, loaded) { state.update(messages, loaded) }
}

internal class ArrivalState {
    private var known: Set<String>? = null
    private val arrivals = mutableSetOf<String>()

    /** [loaded] false: the stored copy hasn't been read yet, so nothing shown is history or new yet. */
    fun update(messages: List<ChatMessage>, loaded: Boolean = true): Set<String> {
        if (!loaded) return emptySet()
        val ids = messages.map { it.id }
        val first = known ?: run {
            known = ids.toSet()
            return emptySet()
        }
        // Rows above the oldest message still shown from the opening are an older page; rows below it that
        // weren't there are new. If none of the opening's messages is left (deleted, or it opened empty),
        // every unseen row is new.
        val floor = ids.indexOfFirst { it in first }
        ids.forEachIndexed { i, id -> if (id !in first && i > floor) arrivals += id }
        return arrivals.toSet()
    }
}

/**
 * The space under a row: T3 Code's turn rhythm in place of a flat gap. A bot's reply that ends its turn
 * (Burooj speaks next, or nothing follows) gets 18 dp, any other reply 4 dp; Burooj's message sits 7 dp
 * above what answers it, 4 dp above his own next one.
 */
private fun gapAfter(message: ChatMessage, next: ChatMessage?): Dp {
    val burooj = message.author == Author.Burooj
    val nextBurooj = next?.author == Author.Burooj
    return when {
        message.author == Author.Notice -> 10.dp
        message.kind == MessageKind.Tool -> 4.dp
        message.kind == MessageKind.Approval || message.kind == MessageKind.Question -> 12.dp
        burooj -> if (nextBurooj) 4.dp else 7.dp
        !message.streaming && (next == null || nextBurooj) -> 18.dp
        else -> 4.dp
    }
}

/** The space under a feed row: a work log sits close to what follows it; a message keeps its turn rhythm. */
private fun gapAfter(row: FeedRow, next: FeedRow?): Dp = when (row) {
    is WorkLog -> 4.dp
    is MessageRow -> gapAfter(
        row.message,
        when (next) {
            is MessageRow -> next.message
            is WorkLog -> ChatMessage(next.key, Author.Bot, "", kind = MessageKind.Tool)
            null -> null
        },
    )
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
    onDiscard: ((String) -> Unit)?,
    speaker: Bot?,
) {
    when {
        message.author == Author.Notice -> ConversationNotice(message)
        // Tools reach the list folded into work-log rows; one on its own is drawn the same way.
        message.kind == MessageKind.Tool -> WorkLogRow(feedRows(listOf(message)).single() as WorkLog)
        message.kind == MessageKind.Approval -> ApprovalCard(bot, message, onAnswer)
        message.kind == MessageKind.Question -> QuestionCard(bot, message, onAnswer, onAnswerChoices)
        message.kind == MessageKind.VoiceTurn -> HoldForActions(message) { VoiceTurnBubble(message) }
        message.author == Author.Burooj -> HoldForActions(message) { MyBubble(message, waitingForSignal, onRetry, onDiscard) }
        else -> HoldForActions(message) { BotReply(message, speaker) }
    }
}

/**
 * Who is talking, above a reply: the bot's 24 dp face beside its name, one stop for TalkBack (the name). The name is in
 * the bot's own accent, the colour its face uses, toned until it reads on the page (BotTheme's rule).
 */
@Composable
private fun Speaker(messageId: String, speaker: Bot) {
    val scheme = MaterialTheme.colorScheme
    val accent = remember(scheme, speaker.id, speaker.color) { scheme.withAccent(botColor(speaker)).primary }
    Row(
        Modifier.padding(bottom = 4.dp).semantics(mergeDescendants = true) {}.testTag("speaker-$messageId"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BotFace(speaker, size = 24, decorative = true, modifier = Modifier.testTag("speaker-face-$messageId"))
        Text(
            speaker.name,
            Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Whether Burooj's bubble is on the accent colour. T-269 took T3 Code's neutral bubble (a provisional
 * pick, PICK.md); `true` puts it back on `primary`.
 */
private const val MY_BUBBLE_ON_ACCENT = false

/** Burooj's typed message: right-aligned in T3 Code's quiet bubble, radius 20, at most 85% of the width. */
@Composable
internal fun MyBubble(message: ChatMessage, waitingForSignal: Boolean, onRetry: (String) -> Unit, onDiscard: ((String) -> Unit)?) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (message.text.isNotEmpty() || message.attachments.isEmpty()) Surface(
            shape = RoundedCornerShape(20.dp),
            color = if (MY_BUBBLE_ON_ACCENT) scheme.primary else scheme.surfaceContainerHigh,
            contentColor = if (MY_BUBBLE_ON_ACCENT) scheme.onPrimary else scheme.onSurface,
            modifier = Modifier.maxWidthFraction(0.85f),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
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
        // Refused for good: why, with Retry, Edit and Discard (T-269, T-251). Still on its way: a quiet line.
        UnsentNote(message, onDiscard)
        if (message.delivery == Delivery.Sending) {
            Text(
                if (waitingForSignal) "Waiting for signal" else "Sending",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, end = 6.dp),
            )
        }
    }
}

/** At most [fraction] of the width offered, as T3 Code's bubble's `maxWidth: "85%"`. */
private fun Modifier.maxWidthFraction(fraction: Float) = layout { measurable, constraints ->
    val cap = if (constraints.hasBoundedWidth) (constraints.maxWidth * fraction).toInt() else constraints.maxWidth
    val placeable = measurable.measure(constraints.copy(minWidth = minOf(constraints.minWidth, cap), maxWidth = cap))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * A bot's reply: its Markdown as plain full-width text, no card, as T3 Code draws an answer. [speaker] (Bot Chat,
 * T-290) is the bot that wrote it, at a change of speaker: its face and name sit above the reply, so it is plain who
 * is talking. A conversation's own replies have none.
 */
@Composable
internal fun BotReply(message: ChatMessage, speaker: Bot? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        if (speaker != null) Speaker(message.id, speaker)
        Markdown(message.text, Modifier.animateContentSize(), streaming = message.streaming)
        // A reply to a voice message (T-224) can be played; a typed message's reply never has this.
        if (message.kind == MessageKind.VoiceReply) VoiceReplyPlay(message)
    }
}

/**
 * One of Burooj's turns in a call, as its transcript (T-211's voice turns). Since T-269 wave 2 it wears the
 * same quiet bubble as his typed message, marked "Said in a call" with a small mic; no audio is kept.
 * shortcut: no play control, because no audio is kept; add one if a call ever keeps its audio.
 */
@Composable
private fun VoiceTurnBubble(message: ChatMessage) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = if (MY_BUBBLE_ON_ACCENT) scheme.primary else scheme.surfaceContainerHigh,
            contentColor = if (MY_BUBBLE_ON_ACCENT) scheme.onPrimary else scheme.onSurface,
            modifier = Modifier.maxWidthFraction(0.85f),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 2.dp)) {
                    Icon(painterResource(R.drawable.ic_mic), contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                    Text("Said in a call", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold, color = scheme.onSurfaceVariant)
                }
                Text("“${message.text}”", style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
