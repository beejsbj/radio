// What a held message offers, the press that shrinks it, the failure line with Retry and Edit, and the failed turn's
// notice with Retry are ideas from OpenBot, reached only through the clean-room description (ADR 0003): no OpenBot
// code was read. The copy haptic follows slice 1's code-block copy (Markdown.kt).
package dev.burooj.cockpitradio.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.ui.markdown.Markdown
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.Delivery
import dev.burooj.cockpitradio.conversation.MessageKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the rows of a conversation can ask of the screen, without threading each through the message list: open a
 * message's action sheet, try an unsent message again, take its words back to edit, and send a failed turn's
 * question again. [MessageActionsHost] provides it; the default does nothing (a row drawn on its own).
 */
class MessageActions(
    val open: (ChatMessage) -> Unit = {},
    val retry: (String) -> Unit = {},
    val edit: (ChatMessage) -> Unit = {},
    /** The latest failed turn that may be asked again, if any ([turnRetry]). */
    val turnRetry: TurnRetry? = null,
    val resend: (TurnRetry) -> Unit = {},
)

val LocalMessageActions = compositionLocalOf { MessageActions() }

/**
 * Holds the action sheet for the messages in [content]: a held message opens it. [onEdit] gets an unsent message's
 * words for the composer, and [onDiscard] lets it go; [onResend] asks a failed turn's question again, as a new message.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageActionsHost(
    messages: List<ChatMessage>,
    working: Boolean,
    onRetry: (String) -> Unit,
    onEdit: (String) -> Unit,
    onDiscard: (String) -> Unit,
    onResend: (text: String, voiceMessage: Boolean) -> Unit,
    voice: VoiceMessages,
    onShare: (String) -> Unit = rememberShare(),
    content: @Composable () -> Unit,
) {
    var sheetFor by remember { mutableStateOf<ChatMessage?>(null) }
    val retryable = remember(messages, working) { turnRetry(messages, working) }
    val actions = MessageActions(
        open = { sheetFor = it },
        retry = onRetry,
        // Edit takes the words back and lets the refused message go, unless it has files: those stay with it,
        // so nothing is lost; Burooj can still discard it.
        edit = { onEdit(it.text); if (it.attachments.isEmpty()) onDiscard(it.id) },
        turnRetry = retryable,
        resend = { onResend(it.text, it.voiceMessage) },
    )
    CompositionLocalProvider(LocalMessageActions provides actions, content = content)
    sheetFor?.let { message -> ActionSheet(message, voice, onShare, onClose = { sheetFor = null }) }
}

/** Android's share sheet for a piece of text. */
@Composable
private fun rememberShare(): (String) -> Unit {
    val context = LocalContext.current
    return remember(context) { { text -> share(context, text) } }
}

private fun share(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Which rows a hold opens the sheet on: words, from either side. Not tools, cards or the app's own notices. */
internal fun hasActions(message: ChatMessage): Boolean =
    message.author != Author.Notice && message.text.isNotBlank() &&
        message.kind in setOf(MessageKind.Text, MessageKind.VoiceMessage, MessageKind.VoiceReply, MessageKind.VoiceTurn)

/** How long a press waits before the message starts to shrink, so a tap or a scroll never makes it flinch. */
private const val SHRINK_AFTER_MS = 120L

/**
 * A message that opens its action sheet when held (Android's long press, about half a second): it shrinks toward
 * 0.96 as the hold goes on, and the sheet opens with a long-press haptic. TalkBack offers the same as its long-press
 * action. Rows without actions ([hasActions]) are drawn as they are.
 */
@Composable
fun HoldForActions(message: ChatMessage, content: @Composable () -> Unit) {
    if (!hasActions(message)) return content()
    val actions = LocalMessageActions.current
    val open by rememberUpdatedState { actions.open(message) }
    val haptics = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    var shrinking by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (pressed) {
            delay(SHRINK_AFTER_MS)
            shrinking = true
        } else {
            shrinking = false
        }
    }
    val scale by animateFloatAsState(
        if (shrinking) 0.96f else 1f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "hold",
    )
    Box(
        Modifier
            .scale(scale)
            .pointerInput(message.id) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        try { tryAwaitRelease() } finally { pressed = false }
                    },
                    onLongPress = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        open()
                    },
                )
            }
            .semantics { onLongClick(label = "Message actions") { open(); true } }
            .testTag("hold-${message.id}"),
    ) { content() }
}

/** The sheet a held message opens: copy, read aloud (a bot's words), select text, share. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActionSheet(message: ChatMessage, voice: VoiceMessages, onShare: (String) -> Unit, onClose: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val haptics = LocalHapticFeedback.current
    var selecting by remember(message.id) { mutableStateOf(false) }
    fun close() {
        scope.launch { sheet.hide() }.invokeOnCompletion { onClose() }
    }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet) {
        if (selecting) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Select text", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = ::close) { Text("Done") }
                }
                SelectionContainer(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()).testTag("select-text")) {
                    // A bot's reply is selected as it reads, so a pick has no asterisks in it (T-288). Burooj's own
                    // words stay as he typed them. Copy still takes the Markdown source: pasting into notes wants it.
                    if (message.author == Author.Bot) Markdown(message.text) else Text(message.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else {
            ActionList(
                message, voice,
                onCopy = {
                    haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                    scope.launch { clipboard.setClipEntry(ClipData.newPlainText("message", message.text).toClipEntry()) }
                    close()
                },
                onReadAloud = {
                    voice.play(message)
                    close()
                },
                onSelect = { selecting = true },
                onShare = {
                    onShare(message.text)
                    close()
                },
            )
        }
    }
}

/** The sheet's list: a preview of the message, then its actions. Read aloud is only for a bot's words. */
@Composable
internal fun ActionList(
    message: ChatMessage,
    voice: VoiceMessages,
    onCopy: () -> Unit,
    onReadAloud: () -> Unit,
    onSelect: () -> Unit,
    onShare: () -> Unit,
) {
            Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                Text(
                    preview(message.text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
                )
                SheetAction("Copy", R.drawable.ic_copy, onCopy)
                // shortcut: no speed choice. Radio's voices have no speed setting yet (VoiceFront, which held PR #13
                // also changes, plays them at one rate); add 1×, 1.5×, 2× here once the player takes a speed.
                if (voice.available && message.author == Author.Bot) SheetAction("Read aloud", R.drawable.ic_read_aloud, onReadAloud)
                SheetAction("Select text", R.drawable.ic_select_text, onSelect)
                SheetAction("Share", R.drawable.ic_share, onShare)
            }
}

/** The message as one run of plain words, for the sheet's two-line preview: no line breaks, no list or heading marks, no bold or italic marks. */
internal fun preview(text: String): String = text
    .replace(Regex("(?m)^[ \\t]*(?:[-*+]|\\d+\\.|#{1,6})[ \\t]+"), "")
    .replace(Regex("[*_`]+"), "")
    .replace(Regex("\\s+"), " ")
    .trim()

@Composable
private fun SheetAction(label: String, icon: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * Under a message the backend refused for good: why, in red, with Retry and Edit. Retry is safe here: in Radio a
 * message is marked not sent only when the backend said no to it, so nothing went through, and a retry keeps its
 * id, so it can never arrive twice. A message whose fate is unknown (a send cut off mid-way) is not marked; it stays
 * "Sending", and the outbox repeats it under the same id by itself, so it offers no Retry. Edit puts its words back in
 * the composer and lets the refused message go; one with files stays, so the files aren't lost. A null [onDiscard]
 * (a Bot Chat's send, T-290) offers Retry only: nothing behind Edit and Discard yet. Discard (T-251) lets it go, files and all, once Burooj says yes: it can't be undone.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UnsentNote(message: ChatMessage, onDiscard: ((String) -> Unit)?) {
    if (message.delivery != Delivery.Failed) return
    val actions = LocalMessageActions.current
    val error = MaterialTheme.colorScheme.error
    var asking by remember(message.id) { mutableStateOf(false) }
    Column(Modifier.padding(top = 4.dp), horizontalAlignment = Alignment.End) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
            modifier = Modifier.fillMaxWidth().padding(start = 48.dp, end = 6.dp),
        ) {
            Text(
                message.problem?.let { "Not sent: $it" } ?: "Not sent",
                style = MaterialTheme.typography.labelMedium,
                color = error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                // Only as wide as its words, so the mark stays beside them.
                modifier = Modifier.padding(end = 4.dp).weight(1f, fill = false),
            )
            Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = error, modifier = Modifier.size(14.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onDiscard != null && message.text.isNotBlank()) TextButton(onClick = { actions.edit(message) }, shapes = ButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_edit), contentDescription = null, modifier = Modifier.size(16.dp))
                Text("Edit", Modifier.padding(start = 6.dp))
            }
            if (onDiscard != null) TextButton(onClick = { asking = true }, shapes = ButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(16.dp))
                Text("Discard", Modifier.padding(start = 6.dp))
            }
            // As quiet as Edit and Discard: a refusal the phone itself made (a file over 20 MB) fails the same way again,
            // so Retry is not the loud one (T-288). The reason above stays red.
            TextButton(onClick = { actions.retry(message.id) }, shapes = ButtonDefaults.shapes()) {
                Icon(painterResource(R.drawable.ic_retry), contentDescription = null, modifier = Modifier.size(16.dp))
                Text("Retry", Modifier.padding(start = 6.dp))
            }
        }
    }
    if (asking) {
        val files = message.attachments.size
        AlertDialog(
            onDismissRequest = { asking = false },
            text = { Text(when (files) { 0 -> "Discard this message?"; 1 -> "Discard this message and its file?"; else -> "Discard this message and its $files files?" }) },
            confirmButton = {
                TextButton({ asking = false; onDiscard?.invoke(message.id) }, Modifier.testTag("confirm-discard")) { Text("Discard") }
            },
            dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
        )
    }
}

/** A failed turn that can be asked again: the notice that says so, and the words to send again. */
data class TurnRetry(val noticeId: String, val text: String, val voiceMessage: Boolean)

/** What the conversation store says when a turn fails (ConversationStore, `turn.completed` with `failure`). */
internal const val TURN_FAILED = "The turn failed."

/** A notice that a reply never came: the turn failed, or the backend restarted under it. */
internal fun isFailedTurn(message: ChatMessage): Boolean = message.author == Author.Notice &&
    ((message.id.startsWith("turn:") && message.text == TURN_FAILED) || message.id.startsWith("restart:"))

/**
 * The latest failed turn, if asking again still makes sense: the bot isn't working, nothing was said after the
 * notice, and what Burooj asked was delivered, was words (typed or a voice message), and had no files (the phone no
 * longer holds a delivered message's files, so a retry would quietly drop them). Otherwise null, and no Retry shows.
 *
 * Which question: a failed turn's notice knows its turn, and the store marks the message each turn ran for (the
 * backend names it on `turn.started` and `turn.completed`), so with two questions sent it is the one whose turn
 * failed, and a turn no message here started has no Retry. A restart's notice knows no turn: it means the one
 * question asked since the bot last spoke, and none when two are waiting, since either could be the one cut off.
 */
internal fun turnRetry(messages: List<ChatMessage>, working: Boolean): TurnRetry? {
    if (working) return null
    val at = messages.indexOfLast(::isFailedTurn)
    if (at < 0) return null
    if (messages.drop(at + 1).any { it.author != Author.Notice }) return null
    val before = messages.subList(0, at)
    val turn = messages[at].turn
    val asked = if (turn != null) {
        before.lastOrNull { it.author == Author.Burooj && it.turn == turn } ?: return null
    } else {
        val waiting = before.takeLastWhile { it.author != Author.Bot }.filter { it.author == Author.Burooj }
        waiting.singleOrNull() ?: return null
    }
    if (asked.kind != MessageKind.Text && asked.kind != MessageKind.VoiceMessage) return null
    if (asked.delivery != Delivery.Sent || asked.attachments.isNotEmpty() || asked.text.isBlank()) return null
    return TurnRetry(messages[at].id, asked.text, voiceMessage = asked.kind == MessageKind.VoiceMessage)
}

/**
 * The app's own line in the conversation. A reply that never came is red, with a mark, and the latest one offers
 * Retry ([turnRetry]): it sends the same question again as a new message. Other notices are quiet grey.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConversationNotice(message: ChatMessage) {
    val failed = isFailedTurn(message)
    val actions = LocalMessageActions.current
    val retry = actions.turnRetry?.takeIf { it.noticeId == message.id }
    val scheme = MaterialTheme.colorScheme
    // One tap sends once: the button goes away as soon as the new message is listed, and is off until then.
    var tapped by remember(message.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (failed) Box(
                Modifier.size(18.dp).background(scheme.errorContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = scheme.error, modifier = Modifier.size(14.dp))
            }
            Text(
                message.text,
                modifier = Modifier.padding(start = if (failed) 6.dp else 0.dp),
                style = MaterialTheme.typography.labelMedium,
                color = if (failed) scheme.error else scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (retry != null) FilledTonalButton(
            onClick = { tapped = true; actions.resend(retry) },
            enabled = !tapped,
            shapes = ButtonDefaults.shapes(),
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = scheme.errorContainer, contentColor = scheme.onErrorContainer),
            contentPadding = ButtonDefaults.SmallContentPadding,
            modifier = Modifier.padding(top = 6.dp).heightIn(min = 36.dp),
        ) {
            Icon(painterResource(R.drawable.ic_retry), contentDescription = null, modifier = Modifier.size(16.dp))
            // After a restart nothing failed as such: the reply was cut off, so the button says what it does.
            Text(if (message.id.startsWith("restart:")) "Ask again" else "Retry", Modifier.padding(start = 6.dp))
        }
    }
}
