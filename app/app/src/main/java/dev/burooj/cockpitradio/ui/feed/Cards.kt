// Values from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile/src/features/threads/PendingApprovalCard.tsx (lines 52-142: the small capitals header over an 18 sp title)
//   apps/mobile/src/features/threads/PendingUserInputCard.tsx (option rows of at least 49 dp: here, chips 44 dp tall)
// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   web/src/components/RequestReceipt.tsx (a resolved card shrinks to a one-line receipt that opens again on a tap)
// MIT License, Copyright (c) 2026 T3 Tools Inc. and Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.feed

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.ui.markdown.Markdown

/** The approval choice that stops Hermes Agent asking about commands like this one. */
private const val ALWAYS = "always"

private val CardShape = RoundedCornerShape(20.dp)

/** T3 Code's header: a small capitals line ("APPROVAL NEEDED") over an 18 sp title. */
@Composable
private fun CardHeader(kicker: String, title: String, accent: Color, icon: Int?) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) Icon(painterResource(icon), contentDescription = null, tint = accent, modifier = Modifier.padding(end = 6.dp).size(14.dp))
            Text(kicker.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, color = accent)
        }
        Text(title, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * The approval card's kicker and shield: the bot's own colour (the card sits in its conversation's theme, like the open
 * card's border), not direct mode's amber, which the call screen uses as a state (T-288, PICK.md "one meaning per colour").
 */
internal fun approvalAccent(scheme: ColorScheme, open: Boolean): Color =
    if (open) scheme.primary else scheme.onSurfaceVariant

/** The receipt's tick, quiet like its words, not gate-open green (T-288); a refusal's dash is the outline colour. */
internal fun receiptTickColor(scheme: ColorScheme, positive: Boolean): Color =
    if (positive) scheme.onSurfaceVariant else scheme.outline

/**
 * A resolved card's one line (Threebot's receipt): a tick or a dash, what happened, and what it was about.
 * A tap opens the card again.
 */
@Composable
private fun Receipt(text: String, about: String?, positive: Boolean, onOpen: () -> Unit, monospaceAbout: Boolean, openLabel: String = "Show card") {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp) // a full touch target (review of #64)
            .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(if (positive) R.drawable.ic_check else R.drawable.ic_remove),
            contentDescription = null,
            tint = receiptTickColor(scheme, positive),
            modifier = Modifier.padding(end = 7.dp).size(14.dp),
        )
        Text(text, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp), fontWeight = FontWeight.Medium,
            color = scheme.onSurfaceVariant, maxLines = 1)
        if (about != null) {
            Text(
                " · $about",
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp),
                fontFamily = if (monospaceAbout) FontFamily.Monospace else null,
                color = metaText(scheme),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * An approval the bot's run is waiting on (T-222), reshaped in T-269 wave 2: the command without its shell
 * wrapper and with `~` for the home folder, one plain sentence on what allowing does, and the choices. Once
 * it is settled it shrinks to a receipt. A tap answers through the outbox.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ApprovalCard(bot: Bot, message: ChatMessage, onAnswer: (String, String) -> Unit) {
    val card = message.card ?: Card(emptyList())
    val scheme = MaterialTheme.colorScheme
    val open = card.state == CardState.Open
    val labelOf = { answer: String -> card.choices.firstOrNull { it.choice == answer }?.label ?: answer }
    val receipt = CardText.approvalReceipt(card, labelOf)
    // A missing command reaches the store as "" (the Opus re-check of #3): that's no command.
    val written = card.command?.trim()?.takeIf { it.isNotEmpty() }
    val command = written?.let(CardText::cleanCommand)
    var reopened by rememberSaveable(message.id) { mutableStateOf(false) }
    if (receipt != null && !reopened) {
        // The command exactly as it ran, never the cleaned form: this is the record of what Burooj allowed.
        Receipt(receipt, written?.let(CardText::visible), CardText.positive(card), onOpen = { reopened = true }, monospaceAbout = true)
        return
    }
    // "Always" changes what Hermes Agent asks from then on, so it takes a second, deliberate tap.
    var confirmingAlways by rememberSaveable(message.id) { mutableStateOf(false) }
    val accent = approvalAccent(scheme, open)
    Surface(
        shape = CardShape,
        color = scheme.surfaceContainerLow,
        border = BorderStroke(if (open) 1.5.dp else 1.dp, if (open) scheme.primary.copy(alpha = 0.55f) else scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(16.dp).animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CardHeader(
                if (open) "Approval needed" else "Approval",
                if (command != null) "${bot.name} wants to run a command" else "${bot.name} needs your OK",
                accent,
                R.drawable.ic_shield,
            )
            if (command != null && written != null) {
                var asWritten by rememberSaveable(message.id) { mutableStateOf(false) }
                Surface(shape = RoundedCornerShape(12.dp), color = scheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth().testTag("command")) {
                    SelectionContainer {
                        // Wrapped, never scrolled sideways, so the whole command is in view; every invisible
                        // character shows as its code (the Opus re-check of #3).
                        Text(
                            CardText.visible(if (asWritten) written else command),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = scheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
                // What runs is always a tap away when the card shows it without its wrapper (review of #64).
                if (command != written) {
                    Text(
                        if (asWritten) "Show without the shell" else "Show as written",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) { asWritten = !asWritten }
                            .wrapContentHeight(Alignment.CenterVertically)
                            .padding(horizontal = 4.dp),
                    )
                }
            }
            val body = CardText.approvalBody(message.text, written)
            if (body.isNotEmpty()) Markdown(body, color = scheme.onSurfaceVariant)
            if (open && command != null) {
                Text(
                    "Allowing lets ${bot.name} run this on its server.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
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
                else -> CardOutcome(card, labelOf)
            }
            if (receipt != null) Receipt(receipt, null, CardText.positive(card), onOpen = { reopened = false }, monospaceAbout = false, openLabel = "Hide card")
        }
    }
}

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

/** What happened to a card that stopped taking taps but still needs saying: sending, or refused. */
@Composable
private fun CardOutcome(card: Card, labelOf: (String) -> String) {
    val scheme = MaterialTheme.colorScheme
    val (text, color) = when (card.state) {
        CardState.Sending -> "Sending “${labelOf(card.answer.orEmpty())}”…" to scheme.primary
        CardState.Refused -> ("Radio isn't allowed to answer this one, so “${labelOf(card.answer.orEmpty())}” wasn't sent. " +
            "Hermes Agent is still waiting: answer it where it was asked.") to scheme.error
        else -> return
    }
    Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = color)
}

/**
 * A question from the bot, its choices as chips (OpenBot idea 4, from the clean-room description). They start
 * unanswered (PICK.md #7). A single-choice chip answers at once; a multi-select question's chips toggle, and
 * Send answers with them all. Free-text questions are answered in the message box. Once settled it shrinks
 * to a receipt.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun QuestionCard(bot: Bot, message: ChatMessage, onAnswer: (String, String) -> Unit, onAnswerChoices: (String, List<String>) -> Unit) {
    val card = message.card ?: Card(emptyList())
    val scheme = MaterialTheme.colorScheme
    val open = card.state == CardState.Open
    val multi = card.multiSelect && card.choices.isNotEmpty()
    var chosen by rememberSaveable(message.id) { mutableStateOf(emptyList<String>()) }
    val receipt = CardText.questionReceipt(card)
    var reopened by rememberSaveable(message.id) { mutableStateOf(false) }
    if (receipt != null && !reopened) {
        Receipt(receipt, message.text.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }, CardText.positive(card),
            onOpen = { reopened = true }, monospaceAbout = false)
        return
    }
    Surface(
        shape = CardShape,
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(16.dp).animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val hint = when {
                !open -> "Question"
                card.choices.isEmpty() -> "Question · reply below"
                multi -> "Question · choose any, then send"
                else -> "Question · tap to answer"
            }
            Text(hint.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, color = scheme.onSurfaceVariant)
            Markdown(message.text)
            if (card.choices.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.choices.forEach { choice ->
                        AnswerChip(
                            label = choice.label,
                            checked = when {
                                !multi -> card.answer == choice.choice
                                open -> choice.choice in chosen
                                else -> choice.choice in card.answers
                            },
                            enabled = open,
                            onCheckedChange = {
                                if (!multi) onAnswer(message.id, choice.choice)
                                else chosen = if (choice.choice in chosen) chosen - choice.choice else chosen + choice.choice
                            },
                        )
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
            if (receipt != null) Receipt(receipt, null, CardText.positive(card), onOpen = { reopened = false }, monospaceAbout = false, openLabel = "Hide card")
        }
    }
}

/** One answer as a chip: a toggle, 48 dp tall (a full touch target), with a tick once chosen. */
@Composable
private fun AnswerChip(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = if (checked) scheme.secondaryContainer else scheme.surfaceContainerHigh,
        contentColor = if (checked) scheme.onSecondaryContainer else scheme.onSurface,
        border = if (checked) null else BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (checked) Icon(painterResource(R.drawable.ic_check), contentDescription = null, modifier = Modifier.padding(end = 6.dp).size(16.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, fontSize = 15.sp)
        }
    }
}
