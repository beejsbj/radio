// Values from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile/src/features/threads/ThreadComposer.tsx and ComposerSurface.tsx (the composer's radius, border and
//     growth), ComposerToolbar.tsx (the filled send circle on a 44 dp target, 12% fill when it can't send),
//     ComposerDictationControl.tsx (dictation bars covering the empty draft)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
// The one button with three jobs, the plus that turns as its menu opens and the waveform's pitch and pace are
// ideas from OpenBot, reached only through the clean-room description (ADR 0003): no OpenBot code was read.
package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.conversation.Draft
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * The composer under a conversation: what Burooj is writing, attaching or recording to the bot. One card, rounded
 * 27 dp with a hairline border: the + menu on the left, the field in the middle, and one round button on the right
 * that is the microphone while the field is empty and Send once there is something to send.
 *
 * shortcut: no Stop. The button's third job, stopping a bot's running turn, needs a cancel route the plugin doesn't
 * have (contract v0 leaves turn cancel for later, docs/contract/v0.md "What v0 leaves for later"). Add a
 * [ComposerAction.Stop] when that route exists.
 */
@Composable
internal fun Composer(
    bot: Bot,
    draft: Draft,
    onSend: (String) -> Unit,
    onPickPhoto: () -> Unit = {},
    onTakePhoto: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onDismissNotice: () -> Unit = {},
    onDraftTextTaken: () -> Unit = {},
    voice: VoiceMessages = VoiceMessages.None,
    /** False for a Bot Chat (T-290), which carries words only: no + menu, so nothing to attach. */
    attachable: Boolean = true,
    placeholder: String = "Message ${bot.name}…",
) {
    var text by rememberSaveable { mutableStateOf("") }
    // Words a share or an Edit put in the composer (T-223): taken once, in front of anything Burooj had started typing.
    LaunchedEffect(draft.prefill) {
        draft.prefill?.let {
            text = if (text.isBlank()) it else "$it\n$text"
            onDraftTextTaken()
        }
    }
    val haptics = LocalHapticFeedback.current
    val phase = voice.ui.status.phase
    val dictating = voice.available && (phase == RecorderPhase.Recording || phase == RecorderPhase.Finishing)
    val canSend = text.isNotBlank() || draft.attachments.isNotEmpty()
    val action = composerAction(voiceAvailable = voice.available, dictating = dictating, canSend = canSend)
    val scheme = MaterialTheme.colorScheme

    Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        DraftPreviews(draft.attachments, draft.notice, onRemove = onRemoveAttachment, onDismissNotice = onDismissNotice)
        if (voice.available) VoiceStatusLine(bot, voice)
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(COMPOSER_RADIUS),
            color = scheme.surfaceContainerLow,
            border = BorderStroke(1.dp, if (dictating) scheme.primary.copy(alpha = 0.5f) else scheme.outlineVariant),
        ) {
            Row(
                Modifier.padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 4.dp).animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec()),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (attachable) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (dictating) {
                        // The + becomes the way to throw the recording away.
                        IconButton(onClick = voice.cancel, modifier = Modifier.testTag("cancel-recording")) {
                            Icon(painterResource(R.drawable.ic_close), contentDescription = "Cancel and throw it away")
                        }
                    } else {
                        PlusMenu(onPickPhoto, onTakePhoto, onPickFile, voice)
                    }
                } else Spacer(Modifier.size(12.dp))
                Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                    if (dictating) {
                        DictationBody(voice)
                    } else {
                        TextField(
                            value = text,
                            onValueChange = { text = it },
                            modifier = Modifier.fillMaxWidth().testTag("composer-field"),
                            placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            textStyle = MaterialTheme.typography.bodyLarge,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                            ),
                        )
                    }
                }
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    ActionButton(action, voice) {
                        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onSend(text)
                        text = ""
                    }
                }
            }
        }
    }
}

/** The composer's corner, from T3 Code's composer surface. */
private val COMPOSER_RADIUS = 27.dp

/** What the composer's one round button does now. */
internal enum class ComposerAction {
    /** Record a voice message: the field is empty and there is a microphone. */
    Mic,

    /** A voice message is being recorded: the button stops it and sends it. */
    StopRecording,

    /** Send what is written or attached. */
    Send,

    /** Nothing to send and no microphone: a Send that can't be pressed. */
    SendDisabled,
}

/** The button's job, from what is in the composer: a recording wins, then something to send, then the microphone. */
internal fun composerAction(voiceAvailable: Boolean, dictating: Boolean, canSend: Boolean): ComposerAction = when {
    dictating -> ComposerAction.StopRecording
    canSend -> ComposerAction.Send
    voiceAvailable -> ComposerAction.Mic
    else -> ComposerAction.SendDisabled
}

/** The round button, changing its glyph and fill as its job changes, quickly, with the theme's fast effects. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ActionButton(action: ComposerAction, voice: VoiceMessages, onSend: () -> Unit) {
    val effects = MaterialTheme.motionScheme
    // Mic and StopRecording are the same control (the recorder tells a tap from a hold), so they share one slot and
    // the gesture isn't cut off when recording starts.
    val slot = if (action == ComposerAction.StopRecording) ComposerAction.Mic else action
    AnimatedContent(
        targetState = slot,
        transitionSpec = {
            (fadeIn(effects.fastEffectsSpec()) + scaleIn(effects.fastSpatialSpec(), initialScale = 0.6f)) togetherWith
                (fadeOut(effects.fastEffectsSpec()) + scaleOut(effects.fastSpatialSpec(), targetScale = 0.6f))
        },
        contentAlignment = Alignment.Center,
        label = "composer action",
    ) { shown ->
        when (shown) {
            ComposerAction.Mic, ComposerAction.StopRecording -> MicControl(voice)
            ComposerAction.Send, ComposerAction.SendDisabled -> FilledIconButton(
                onClick = onSend,
                enabled = shown == ComposerAction.Send,
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(40.dp).semantics { contentDescription = "Send" },
            ) {
                Icon(painterResource(R.drawable.ic_arrow_up), contentDescription = null, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/**
 * The + and what it offers: a photo, the camera, a file, and (with a microphone) a voice message. The + turns 45°
 * into an × while the menu is open. Its name for TalkBack and the tests stays "Attach".
 */
@Composable
private fun PlusMenu(onPickPhoto: () -> Unit, onTakePhoto: () -> Unit, onPickFile: () -> Unit, voice: VoiceMessages) {
    var open by remember { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 45f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "plus turn")
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = "Attach" }) {
            Icon(painterResource(R.drawable.ic_add), contentDescription = null, modifier = Modifier.rotate(turn))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, shape = RoundedCornerShape(16.dp)) {
            MenuItem("Photo", R.drawable.ic_image) { open = false; onPickPhoto() }
            MenuItem("Camera", R.drawable.ic_camera) { open = false; onTakePhoto() }
            MenuItem("File", R.drawable.ic_file) { open = false; onPickFile() }
            if (voice.available) MenuItem("Voice message", R.drawable.ic_mic) {
                open = false
                // A tap on the microphone: it starts recording, and a second tap stops and sends.
                voice.press()
                voice.release()
            }
        }
    }
}

@Composable
private fun MenuItem(label: String, icon: Int, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp)) },
        onClick = onClick,
    )
}

/** While Burooj records: the waveform across the field, and the words so far under it. */
@Composable
private fun DictationBody(voice: VoiceMessages) {
    val status = voice.ui.status
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        DictationWave(
            active = status.phase == RecorderPhase.Recording,
            words = status.text.length,
            modifier = Modifier.fillMaxWidth().height(WAVE_HEIGHT).testTag("dictation-wave"),
        )
        val line = when {
            status.text.isNotEmpty() -> "“${status.text}”"
            status.phase == RecorderPhase.Finishing -> "Finishing the last words…"
            else -> "Listening… say “send now” or tap the mic when you're done."
        }
        Text(
            line,
            style = if (status.text.isNotEmpty()) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.labelMedium,
            color = if (status.text.isNotEmpty()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private val WAVE_HEIGHT = 24.dp
private const val WAVE_SAMPLE_MS = 70L
private const val WAVE_SAMPLES = 120

/**
 * Dictation bars: 3 dp wide on a 5 dp pitch, newest on the right, a sample every 70 ms, the oldest fading out.
 *
 * shortcut: the bars follow the recording and the words as they arrive, not the microphone's level. The level lives
 * in VoiceFront, which held PR #13 also changes; give MicListener an onLevel once #13 has settled, and feed it here.
 */
@Composable
private fun DictationWave(active: Boolean, words: Int, modifier: Modifier = Modifier) {
    // A quiet row of dots from the start, so the track spans the field before the first sound.
    val samples = remember { mutableStateListOf<Float>().apply { repeat(WAVE_SAMPLES) { add(0f) } } }
    var lastWords by remember { mutableStateOf(words) }
    var lift by remember { mutableStateOf(0f) }
    LaunchedEffect(words) {
        // New words mean speech: the bars rise for a moment.
        if (words != lastWords) lift = 1f
        lastWords = words
    }
    LaunchedEffect(active) {
        while (active) {
            val level = 0.12f + Random.nextFloat() * 0.25f + lift * (0.35f + Random.nextFloat() * 0.3f)
            samples.add(level.coerceAtMost(1f))
            if (samples.size > WAVE_SAMPLES) samples.removeAt(0)
            lift = (lift - 0.08f).coerceAtLeast(0f)
            delay(WAVE_SAMPLE_MS)
        }
    }
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val bar = 3.dp.toPx()
        val pitch = 5.dp.toPx()
        val fit = (size.width / pitch).toInt()
        val shown = samples.takeLast(fit)
        shown.forEachIndexed { i, level ->
            // Right-aligned: the newest sample is at the right edge.
            val x = size.width - (shown.size - i) * pitch
            val h = (size.height * level).coerceAtLeast(bar)
            val fade = if (i < 6) (i + 1) / 7f else 1f
            drawRoundRect(
                color = color.copy(alpha = color.alpha * fade),
                topLeft = Offset(x, (size.height - h) / 2f),
                size = Size(bar, h),
                cornerRadius = CornerRadius(bar / 2f),
            )
        }
    }
}
