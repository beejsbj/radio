package dev.burooj.cockpitradio.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.toPath
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.min
import androidx.graphics.shapes.Morph
import dev.burooj.cockpitradio.ui.face.isFold
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.contentDescription
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallMode
import dev.burooj.cockpitradio.call.Speaker
import dev.burooj.cockpitradio.calling.CallPhase
import dev.burooj.cockpitradio.calling.CallRuntime
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.CallUiState

/**
 * The call screen (T-289), in the provisional pick's layout (docs/design/2026-12-13-directions/PICK.md), drawn in
 * the bot's own theme: mode and gate as labelled status chips at the top, one large face acting out the call
 * (listening, thinking, speaking), who is speaking, a transcript where only the newest line stands out and which
 * follows the end only while Burooj is at the end, and End call as the dominant control, full width at the bottom.
 * In live mode Radio's face sits beside the smaller bot face. A bot's words read "Radio · relaying X".
 *
 * Hands-free (T-213, the default): the microphone is on for the whole call and turns end by
 * themselves; the round control sends the turn at once, as saying "send now" does. Push-to-talk:
 * the microphone is only on while Talk is on. shortcut: no mute yet in hands-free calls; add it
 * with the Feel page (T-214), set apart from End call.
 */
@Composable
fun CallScreen(runtime: CallRuntime, bot: Bot) {
    val state by runtime.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) CallService.talk(context)
    }
    fun talk() {
        val pressedAt = SystemClock.elapsedRealtime()
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            CallService.talk(context, pressedAt)
        } else {
            val wanted = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            askMic.launch(wanted.toTypedArray())
        }
    }
    // Hands-free: the microphone is wanted from the start, so ask at once rather than at a tap.
    LaunchedEffect(state.handsFree) {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (state.handsFree && !hasMic) talk()
    }

    CallContent(state, bot, onTalk = { talk() }, onEnd = { CallService.end(context) }, onAllowDownload = runtime::allowDownload)
}

/** The configured Live name when available, including while the call is with the Hermes bot. */
private val CallUiState.liveVoiceName: String get() = liveName ?: RadioItself.name

/** The accent the call screen is drawn in, for tests: the bot's own (BotTheme). */
internal val CallAccentKey = SemanticsPropertyKey<Color>("CallAccent")

/**
 * What the call's face acts out (T-289): Burooj talking is the bot listening, a turn on its way is the bot
 * thinking, the answer spoken is the bot speaking; a call held by a phone call goes quiet, and a turn that got no
 * answer (or a voice that didn't load) is a failure, which the face shows for a beat and then settles.
 */
internal fun callPresence(phase: CallPhase, held: Boolean): BotPresence = if (held) BotPresence.Offline else when (phase) {
    CallPhase.Listening, CallPhase.Recognising -> BotPresence.Listening
    CallPhase.Waiting -> BotPresence.Thinking
    CallPhase.Speaking -> BotPresence.Speaking
    CallPhase.NoAnswer, CallPhase.VoiceFailed -> BotPresence.Failed
    is CallPhase.Preparing, is CallPhase.NeedsDownloadConsent, CallPhase.Connecting, CallPhase.Ready, CallPhase.GateClosed, CallPhase.Ended -> BotPresence.Idle
}

/** The call screen drawn from [state] alone, so tests and screenshots can show any moment of a call. */
@Composable
internal fun CallContent(
    state: CallUiState,
    bot: Bot,
    onTalk: () -> Unit,
    onEnd: () -> Unit,
    onAllowDownload: (CallPhase.NeedsDownloadConsent) -> Unit,
) = BotTheme(bot) {
    val live = state.mode == CallMode.Live
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        Modifier.fillMaxSize().testTag("call").semantics { set(CallAccentKey, accent) },
        color = MaterialTheme.colorScheme.surface,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            val lines = transcriptLines(state, bot, live)
            val height = maxHeight
            // Above both layouts, so turning the phone (a resize, or the activity recreated) keeps what he is reading.
            val listState = rememberLazyListState()
            val follow = rememberFollowEnd(listState, lines.lastIndex)
            val transcript: @Composable ColumnScope.() -> Unit = {
                if (lines.isEmpty()) Spacer(Modifier.weight(1f)) else Transcript(lines, listState, follow, Modifier.weight(1f))
            }
            // A phone on its side, as in a car mount (T-294), is too short for one column: who and how go on the left,
            // the transcript and the controls on the right.
            if (maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(0.42f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                        StatusChips(state)
                        Spacer(Modifier.height(12.dp))
                        // The face takes the room the words leave, up to its full size; at the largest text, none.
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            val room = (min(maxWidth, maxHeight).value * FACE / facesExtent(live)).toInt().coerceAtMost(FACE)
                            if (room >= MIN_FACE) Faces(state, bot, live, size = room)
                        }
                        Spacer(Modifier.height(8.dp))
                        // Measured before the face, which takes what is left; WhoAndHow itself never cuts a glyph (T-296).
                        WhoAndHow(state, bot, live)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(0.58f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                        transcript()
                        Spacer(Modifier.height(12.dp))
                        TalkOrDownload(state, onTalk, onAllowDownload, compact = true)
                        Spacer(Modifier.height(12.dp))
                        EndCall(onEnd)
                    }
                }
            } else {
                // Short for its text (a split screen, a small phone at the largest text): the face sits small beside the
                // name, and the talk control takes its compact form.
                val short = maxHeight < SHORT_WINDOW * LocalDensity.current.fontScale
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    // Who, how and what was said take what the controls leave: weighted, so they are measured after
                    // End call and the talk control, and on a short screen they give way, never End call.
                    Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        StatusChips(state)
                        if (short) {
                            Spacer(Modifier.height(12.dp))
                            Row(Modifier.heightIn(max = height * 0.5f), verticalAlignment = Alignment.CenterVertically) {
                                Faces(state, bot, live, size = COMPACT_FACE)
                                Spacer(Modifier.width(12.dp))
                                WhoAndHow(state, bot, live, Modifier.weight(1f), TextAlign.Start)
                            }
                            Spacer(Modifier.height(12.dp))
                        } else {
                            Spacer(Modifier.height(20.dp))
                            Faces(state, bot, live, size = FACE)
                            Spacer(Modifier.height(12.dp))
                            WhoAndHow(state, bot, live)
                            Spacer(Modifier.height(16.dp))
                        }
                        transcript()
                    }
                    Spacer(Modifier.height(if (short) 12.dp else 20.dp))
                    TalkOrDownload(state, onTalk, onAllowDownload, compact = short)
                    Spacer(Modifier.height(if (short) 12.dp else 20.dp))
                    EndCall(onEnd)
                }
            }
        }
    }
}

/** A portrait window shorter than this, at the default text size, gets the compact column. */
private val SHORT_WINDOW = 560.dp

/**
 * Each bot line under the name of the bot that said it: a call can move between bots (T-215). In live mode a bot's
 * words carry the name of the live voice relaying them as well as the bot's name.
 */
private fun transcriptLines(state: CallUiState, bot: Bot, live: Boolean): List<Line> = state.lines.map { line ->
    when (val speaker = line.speaker) {
        Speaker.Burooj -> Line("You", line.text, ofBot = false, notice = state.noticeFor(line))
        is Speaker.Bot -> {
            val name = state.botNames[speaker.botId] ?: bot.name
            val label = when {
                line.unplayedAtEnd -> "$name · Not played"
                live -> "${state.liveVoiceName} · relaying $name"
                else -> name
            }
            Line(label, line.text, ofBot = true)
        }
        Speaker.Radio -> Line(state.liveVoiceName, line.text, ofBot = false)
    }
}

/**
 * Whose call it is and what it is doing: the name, the status line TalkBack says as it changes, and any problem.
 *
 * Where large text leaves too little room (T-296), each line fits, ends in an ellipsis at a line's end, or gives way
 * whole; a glyph is never cut. The room goes first to one line of the status, then to the problem, then to the name,
 * then to the rest of the status. A long bot name is shortened in the status line, so the words that say what the
 * call is doing stay on the screen; TalkBack hears the whole line.
 *
 * shortcut: lines give way whole rather than shrink, so a 360x360 window at 2x text shows only the chips and controls;
 * upgrade to a smaller type ramp for split screen if Burooj wants the name there too.
 */
@Composable
private fun WhoAndHow(state: CallUiState, bot: Bot, live: Boolean, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Center) {
    val type = MaterialTheme.typography
    val voice = if (live) state.liveVoiceName else bot.name
    val name = state.unansweredName ?: bot.name
    val status = if (state.held) HELD_LINE else statusLine(state.phase, name, state.handsFree, voice = voice)
    val shown = if (state.held) HELD_LINE else statusLine(state.phase, shortName(name), state.handsFree, voice = shortName(voice))
    val problem = state.problem ?: state.feedbackStatus
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth
        fun laid(text: String, style: TextStyle) = measurer.measure(text, style, constraints = Constraints(maxWidth = width))
        val statusLaid = laid(shown, type.titleMedium)
        val problemLaid = problem?.let { laid(it, type.bodyMedium) }
        val nameLaid = laid(voice, type.headlineMedium)
        // Whole lines only: how many of [laid]'s lines fit in [room] px, and what they take.
        var room = if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE
        fun fit(laid: TextLayoutResult, most: Int = laid.lineCount, from: Int = 0): Int =
            (from until minOf(most, laid.lineCount)).lastOrNull { laid.getLineBottom(it) - (if (from == 0) 0f else laid.getLineBottom(from - 1)) <= room }?.plus(1) ?: from
        fun spend(laid: TextLayoutResult, lines: Int, from: Int = 0) {
            if (lines > from) room -= (laid.getLineBottom(lines - 1) - (if (from == 0) 0f else laid.getLineBottom(from - 1))).toInt() + 1
        }
        val statusFirst = fit(statusLaid, most = 1).also { spend(statusLaid, it) }
        val problemLines = problemLaid?.let { fit(it).also { n -> spend(it, n) } } ?: 0
        val nameLines = fit(nameLaid, most = 1).also { spend(nameLaid, it) }
        val statusLines = if (statusFirst == 0) 0 else fit(statusLaid, from = 1)
        Column(horizontalAlignment = if (align == TextAlign.Start) Alignment.Start else Alignment.CenterHorizontally) {
            // One line: the status line says the name too, and a long one must not push the state off the screen.
            if (nameLines > 0) Text(voice, style = type.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                shown,
                style = type.titleMedium,
                textAlign = align,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = statusLines.coerceAtLeast(1),
                overflow = TextOverflow.Ellipsis,
                // Said by TalkBack as it changes: the call's state is the one thing worth hearing without looking. The
                // faces are pictures (T-294), so this is the one voice that says it, whole even where a name is shortened,
                // and kept (without room to show it) where nothing fits.
                modifier = Modifier
                    .then(if (statusLines == 0) Modifier.height(0.dp) else Modifier)
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        if (shown != status) contentDescription = status
                    },
            )
            if (problem != null && problemLines > 0) {
                Text(problem, style = type.bodyMedium, color = if (state.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align, maxLines = problemLines, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A bot's name as the status line says it: whole when short, else its first word ("Bartholomew is speaking"). */
internal fun shortName(name: String): String = when {
    name.length <= SHORT_NAME -> name
    name.substringBefore(' ').length <= SHORT_NAME -> name.substringBefore(' ')
    else -> name.take(SHORT_NAME - 1).trimEnd() + "…"
}

private const val SHORT_NAME = 14

/** The talk control, or while the models wait on Burooj's yes, the download's. */
@Composable
private fun TalkOrDownload(
    state: CallUiState, onTalk: () -> Unit, onAllowDownload: (CallPhase.NeedsDownloadConsent) -> Unit, compact: Boolean,
) {
    val consent = state.phase as? CallPhase.NeedsDownloadConsent
    if (consent != null) {
        // End call declines the metered download and stops waiting for an unmetered network.
        FilledTonalButton(
            onClick = { onAllowDownload(consent) },
            modifier = Modifier.fillMaxWidth().height(if (compact) 56.dp else 64.dp),
            shapes = ButtonDefaults.shapes(),
        ) {
            Text("Download about ${consent.megabytes} MB", style = MaterialTheme.typography.titleMedium)
        }
    } else {
        TalkControl(state.gateOpen, state.handsFree, enabled = canTalk(state.phase), compact = compact, onClick = onTalk)
    }
}

/** End call: the dominant control, full width (of its pane, in landscape) at the bottom (PICK.md's driving rule). */
@Composable
private fun EndCall(onEnd: () -> Unit) {
    Button(
        onClick = onEnd,
        modifier = Modifier.fillMaxWidth().height(72.dp),
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
        ),
    ) {
        Icon(painterResource(R.drawable.ic_call_end), contentDescription = null, modifier = Modifier.size(28.dp))
        Spacer(Modifier.size(10.dp))
        Text("End call", style = MaterialTheme.typography.titleLarge)
    }
}

/** What the status line says while a phone call has the audio: the notification's words (T-273). */
private const val HELD_LINE = "On hold: phone call"

/**
 * The large face, [size] dp across: the bot's, acting out the call. In live mode (PICK.md, from Expressive Pulse) it
 * is Radio's, and the bot's sits small beside it, thinking while a hand-off is out.
 */
@Composable
private fun Faces(state: CallUiState, bot: Bot, live: Boolean, size: Int) {
    if (!live) {
        CallFace(bot, size, rememberHeldPresence(callPresence(state.phase, state.held)), FACE_TAG)
        return
    }
    // While the bot works on a hand-off it is the one thinking; Radio waits with Burooj.
    val waiting = state.phase == CallPhase.Waiting
    val radioPresence = rememberHeldPresence(if (waiting) BotPresence.Idle else callPresence(state.phase, state.held))
    val botPresence = rememberHeldPresence(
        when {
            state.held -> BotPresence.Offline
            waiting -> BotPresence.Thinking
            else -> BotPresence.Idle
        },
    )
    Box(Modifier.size((size * facesExtent(live = true) / FACE).dp)) {
        CallFace(RadioItself, size, radioPresence, FACE_TAG, Modifier.align(Alignment.Center))
        // The page's own colour around the small face, to separate it from Radio.
        Box(
            Modifier.align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface, CircleShape).padding(4.dp),
        ) {
            CallFace(bot, size * SMALL_FACE / FACE, botPresence, SMALL_FACE_TAG)
        }
    }
}

/** How far the faces reach, for a large face of [FACE]: live mode's picture is wider than the face alone. */
private fun facesExtent(live: Boolean) = if (live) FACE + 24 else FACE

/**
 * A face on the call screen (T-294): a picture, since the status line says who and how (one TalkBack voice), and
 * always the bot's own character. Where the face would fold into a planet or a "!" (evening review item E), it keeps
 * a pose and wears the state as a small badge. Provisional, for Burooj's eye: see docs/proof/T-294/README.md.
 */
@Composable
private fun CallFace(bot: Bot, size: Int, presence: BotPresence, tag: String, modifier: Modifier = Modifier) {
    Box(modifier) {
        BotFace(bot, size = size, presence = presence, modifier = Modifier.testTag(tag), decorative = true, keepCharacter = true)
        PresenceBadge(presence, size, Modifier.align(Alignment.TopEnd).testTag("$tag badge"))
    }
}

/**
 * The state a folded face would have acted out, as a badge on the character: three dots while the bot thinks, a "!"
 * in the error colour when it gave no answer. Drawn, not typeset, so large text can't push it off the face.
 */
@Composable
private fun PresenceBadge(presence: BotPresence, faceSize: Int, modifier: Modifier) {
    if (!isFold(presence.faceState)) return
    val scheme = MaterialTheme.colorScheme
    val failed = presence == BotPresence.Failed
    val container = if (failed) scheme.error else scheme.primaryContainer
    val ink = if (failed) scheme.onError else scheme.onPrimaryContainer
    val ring = scheme.surface
    Canvas(modifier.size((faceSize * 0.3f).coerceAtLeast(18f).dp)) {
        val r = size.minDimension / 2
        drawCircle(ring, r)
        drawCircle(container, r * 0.84f)
        val d = size.minDimension
        if (failed) {
            drawLine(ink, Offset(d * 0.5f, d * 0.27f), Offset(d * 0.5f, d * 0.56f), strokeWidth = d * 0.12f, cap = StrokeCap.Round)
            drawCircle(ink, d * 0.065f, Offset(d * 0.5f, d * 0.73f))
        } else {
            for (x in listOf(0.31f, 0.5f, 0.69f)) drawCircle(ink, d * 0.068f, Offset(d * x, d * 0.5f))
        }
    }
}

/** The large face, and in live mode the bot's small one beside it, for tests. */
internal const val FACE_TAG = "call face"
internal const val SMALL_FACE_TAG = "call small face"

private const val FACE = 152
private const val COMPACT_FACE = 64
private const val MIN_FACE = 40
private const val SMALL_FACE = 56

/** The status chips: the call's mode and its gate, said, never offered as controls (PICK.md's driving rule). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusChips(state: CallUiState) {
    val extras = LocalRadioColors.current
    // They wrap rather than clip where the pane is narrow (landscape, large text).
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // One meaning per colour (PICK.md): amber is direct mode, green the gate open.
        Chip(
            if (state.mode == CallMode.Direct) "Direct mode" else "Live mode",
            // Live mode's dot is the theme's secondary: the bot's accent can be green, which is the gate's.
            dot = if (state.mode == CallMode.Direct) extras.directMode else MaterialTheme.colorScheme.secondary,
        )
        when {
            state.held -> Chip("On hold", dot = MaterialTheme.colorScheme.outline)
            state.gateOpen -> Chip("Listening", dot = extras.gateOpen)
            else -> Chip("Mic off", dot = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
private fun Chip(text: String, dot: Color) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics(mergeDescendants = true) {},
    ) {
        Row(Modifier.padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(dot, CircleShape))
            Spacer(Modifier.size(8.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Talk works once the voice and the stream are up, except while the last turn is still being
 *  recognised: a re-tap then would only be ignored (the engine keeps that turn whole). */
private fun canTalk(phase: CallPhase): Boolean = when (phase) {
    CallPhase.Ready, CallPhase.Listening, CallPhase.Waiting, CallPhase.Speaking, CallPhase.NoAnswer, CallPhase.GateClosed -> true
    is CallPhase.Preparing, is CallPhase.NeedsDownloadConsent, CallPhase.VoiceFailed, CallPhase.Connecting, CallPhase.Recognising, CallPhase.Ended -> false
}

/**
 * The talk control, Material 3 Expressive: a round button while the microphone is off, a cookie in the gate's
 * green while it is open, so its state reads from its shape as well as its colour; the one morphs into the other.
 * Its label is the action: under the shape, or beside it when [compact] (landscape, where height is short).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TalkControl(gateOpen: Boolean, handsFree: Boolean, enabled: Boolean, compact: Boolean, onClick: () -> Unit) {
    // Hands-free (T-213), the microphone is on through the call and the control sends the turn now.
    val label = when {
        handsFree -> "Send now"
        gateOpen -> "Send"
        else -> "Talk"
    }
    val scheme = MaterialTheme.colorScheme
    // With animations removed (T-292), the control changes at once.
    val still = animationsRemoved()
    val container by animateColorAsState(
        if (gateOpen) LocalRadioColors.current.gateOpen else scheme.primaryContainer,
        if (still) snap() else MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "talk colour",
    )
    // On the gate's green, the page's own colour reads in both themes (near-white on dark green, near-black on mint).
    val content = if (gateOpen) scheme.surface else scheme.onPrimaryContainer
    val open by animateFloatAsState(
        if (gateOpen) 1f else 0f,
        if (still) snap() else MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "talk shape",
    )
    val morph = remember { Morph(MaterialShapes.Circle, MaterialShapes.Cookie9Sided) }
    val path = remember { Path() }
    val side = if (compact) TALK_COMPACT else TALK
    val interactions = remember { MutableInteractionSource() }
    val shape: @Composable () -> Unit = {
        Box(
            Modifier
                .size(side.dp)
                .drawBehind {
                    // The morph's outline, fitted to the control: a spring's overshoot is held to the two shapes.
                    morph.toPath(open.coerceIn(0f, 1f), path)
                    val bounds = path.getBounds()
                    withTransform({
                        scale(size.width / bounds.width, size.height / bounds.height, pivot = Offset.Zero)
                        translate(-bounds.left, -bounds.top)
                    }) { drawPath(path, container) }
                }
                .indication(interactions, ripple(bounded = false, radius = (side / 2).dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (gateOpen) R.drawable.ic_send else R.drawable.ic_mic),
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(if (compact) 30.dp else 36.dp),
            )
        }
    }
    val clickable = Modifier
        .alpha(if (enabled) 1f else 0.38f)
        .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
    if (compact) {
        Row(clickable, verticalAlignment = Alignment.CenterVertically) {
            shape()
            Spacer(Modifier.width(12.dp))
            Text(label, style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
        }
    } else {
        Column(clickable, horizontalAlignment = Alignment.CenterHorizontally) {
            shape()
            Spacer(Modifier.height(8.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = scheme.onSurface)
        }
    }
}

private const val TALK = 96
private const val TALK_COMPACT = 72

internal fun statusLine(phase: CallPhase, name: String, handsFree: Boolean = false, voice: String = name): String = when (phase) {
    is CallPhase.Preparing ->
        (if (phase.percent > 0) "Getting voice ready… ${phase.percent}%" else "Getting voice ready…") +
            "\nThe download carries on if you end the call, unless Wi-Fi drops."
    CallPhase.VoiceFailed -> "The voice didn't load.\nEnd the call and try again."
    is CallPhase.NeedsDownloadConsent -> {
        val network = if (phase.mobile) "on mobile data" else "on this metered network"
        if (phase.paused) {
            "Wi-Fi dropped, so the download paused.\nAbout ${phase.megabytes} MB left, $network. Carry on?" +
                "\nOr wait: it carries on by itself on unmetered Wi-Fi."
        } else {
            "Download about ${phase.megabytes} MB $network?\nOr wait: it starts by itself on unmetered Wi-Fi."
        }
    }
    CallPhase.Connecting -> "Connecting to $name…"
    CallPhase.Ready -> if (handsFree) "Tap Send now to start the microphone" else "Tap Talk to speak"
    CallPhase.Listening -> if (handsFree) "Listening… say \"hold on\" to think, \"send now\" to send" else "Listening… tap Send when done"
    CallPhase.Recognising -> "Hearing you…"
    CallPhase.Waiting -> "Asking $name…"
    // [voice] is whose voice Burooj hears: the bot's in direct mode, Radio's in live mode.
    CallPhase.Speaking -> "$voice is speaking"
    CallPhase.NoAnswer -> "No answer from $name"
    CallPhase.GateClosed -> "Say a bot's name to talk again"
    CallPhase.Ended -> "Call ended"
}

/**
 * The top 24 dp fade out, so a line scrolled half out of the card leaves no cut glyphs at its edge; only once there
 * is something above, so the first line's label is never dimmed (T-294).
 */
private fun Modifier.fadeTop(list: LazyListState): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    if (!list.canScrollBackward) return@drawWithContent
    val fade = 24.dp.toPx() / size.height
    drawRect(Brush.verticalGradient(0f to Color.Transparent, fade to Color.Black), blendMode = BlendMode.DstIn)
}

/** One transcript line as the screen shows it: who said it, what, and whether a bot did (its name takes the accent). */
private data class Line(val who: String, val text: String, val ofBot: Boolean, val notice: String? = null)

/**
 * The transcript, on its own surface: only the newest line stands out (PICK.md). It follows the end as lines come,
 * but only while Burooj is at the end, as the conversation does ([rememberFollowEnd]); scrolled back, what he is
 * reading stays put, and Jump to latest takes him back.
 */
@Composable
private fun Transcript(lines: List<Line>, listState: LazyListState, follow: FollowEnd, modifier: Modifier) {
    LaunchedEffect(lines.size, lines.lastOrNull()) {
        if (follow.following && lines.isNotEmpty()) listState.scrollToEnd(lines.lastIndex)
    }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Box {
            LazyColumn(
                Modifier.fillMaxSize().testTag("transcript").fadeTop(listState),
                state = listState,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(lines) { index, line ->
                    val newest = index == lines.lastIndex
                    Column {
                        Text(
                            line.who,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (line.ofBot) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            line.text,
                            style = if (newest) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                            fontWeight = if (newest) FontWeight.Medium else FontWeight.Normal,
                            color = if (newest) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        line.notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
            JumpToLatest(listState, follow, lines.lastIndex, Modifier.padding(bottom = 8.dp))
        }
    }
}
