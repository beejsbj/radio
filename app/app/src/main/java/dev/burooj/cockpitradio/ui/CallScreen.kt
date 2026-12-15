package dev.burooj.cockpitradio.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.material3.toShape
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
 * In live mode the face is Hermes's, with the bot's small beside it, and a bot's words read "Hermes · relaying X".
 *
 * Hands-free (T-213, the default): the microphone is on for the whole call and turns end by
 * themselves; the round control sends the turn at once, as saying "send now" does. Push-to-talk:
 * the microphone is only on while Talk is on. shortcut: no mute yet in hands-free calls; add it
 * with the Feel page (T-214), set apart from End call.
 */
@Composable
fun CallScreen(runtime: CallRuntime, bot: Bot, hermes: Bot = HERMES) {
    val state by runtime.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) CallService.talk(context)
    }
    fun talk() {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            CallService.talk(context)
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

    CallContent(state, bot, hermes = hermes, onTalk = { talk() }, onEnd = { CallService.end(context) }, onAllowDownload = { runtime.allowDownload() })
}

/** Hermes as the live-mode picture draws him when the bot list doesn't carry him. */
internal val HERMES = Bot("hermes", "Hermes", "The messenger", null, null, isDefault = false)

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
    onAllowDownload: () -> Unit,
    hermes: Bot = HERMES,
) = BotTheme(bot) {
    val live = state.mode == CallMode.Live
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        Modifier.fillMaxSize().testTag("call").semantics { set(CallAccentKey, accent) },
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusChips(state)
            Spacer(Modifier.height(20.dp))
            Faces(state, bot, hermes, live)
            Spacer(Modifier.height(12.dp))
            Text(if (live) hermes.name else bot.name, style = MaterialTheme.typography.headlineMedium)
            Text(
                if (state.held) HELD_LINE else statusLine(state.phase, bot.name, state.handsFree, voice = if (live) hermes.name else bot.name),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Said by TalkBack as it changes: the call's state is the one thing worth hearing without looking.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            state.problem?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(16.dp))
            // Each bot line under the name of the bot that said it: a call can move between bots (T-215). In live
            // mode a bot's words reach Burooj in Hermes's voice, so the label says Hermes is relaying them.
            val lines = state.lines.map { line ->
                when (val speaker = line.speaker) {
                    Speaker.Burooj -> Line("You", line.text, ofBot = false)
                    is Speaker.Bot -> {
                        val name = state.botNames[speaker.botId] ?: bot.name
                        Line(if (live) "${hermes.name} · relaying $name" else name, line.text, ofBot = true)
                    }
                    Speaker.Hermes -> Line(hermes.name, line.text, ofBot = false)
                }
            }
            if (lines.isEmpty()) Spacer(Modifier.weight(1f)) else Transcript(lines, Modifier.weight(1f))
            Spacer(Modifier.height(20.dp))
            val consent = state.phase as? CallPhase.NeedsDownloadConsent
            if (consent != null) {
                // The models aren't on the phone and the network is metered: nothing downloads
                // until Burooj says so. End call below is the way to say no.
                FilledTonalButton(
                    onClick = onAllowDownload,
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text("Download about ${consent.megabytes} MB", style = MaterialTheme.typography.titleMedium)
                }
            } else {
                TalkControl(state.gateOpen, state.handsFree, enabled = canTalk(state.phase), onClick = onTalk)
            }
            Spacer(Modifier.height(20.dp))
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
    }
}

/** What the status line says while a phone call has the audio: the notification's words (T-273). */
private const val HELD_LINE = "On hold: phone call"

/**
 * The large face: the bot's, acting out the call. In live mode (PICK.md, from Expressive Pulse) it is Hermes's,
 * since the live voice speaks as him, and the bot's sits small beside it, thinking while a hand-off is out.
 */
@Composable
private fun Faces(state: CallUiState, bot: Bot, hermes: Bot, live: Boolean) {
    val presence = rememberHeldPresence(callPresence(state.phase, state.held))
    if (!live) {
        BotFace(bot, size = FACE, presence = presence, modifier = Modifier.testTag(FACE_TAG))
        return
    }
    // While the bot works on a hand-off it is the one thinking; Hermes waits with Burooj.
    val waiting = state.phase == CallPhase.Waiting
    val hermesPresence = rememberHeldPresence(if (waiting) BotPresence.Idle else callPresence(state.phase, state.held))
    val botPresence = rememberHeldPresence(
        when {
            state.held -> BotPresence.Offline
            waiting -> BotPresence.Thinking
            else -> BotPresence.Idle
        },
    )
    Box(Modifier.size(FACE.dp + 24.dp)) {
        BotFace(hermes, size = FACE, presence = hermesPresence, modifier = Modifier.align(Alignment.Center).testTag(FACE_TAG))
        // The page's own colour around the small face, so it reads as beside Hermes, not on him.
        Box(
            Modifier.align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface, CircleShape).padding(4.dp),
        ) {
            BotFace(bot, size = SMALL_FACE, presence = botPresence, modifier = Modifier.testTag(SMALL_FACE_TAG))
        }
    }
}

/** The large face, and in live mode the bot's small one beside it, for tests. */
internal const val FACE_TAG = "call face"
internal const val SMALL_FACE_TAG = "call small face"

private const val FACE = 152
private const val SMALL_FACE = 56

/** The status chips: the call's mode and its gate, said, never offered as controls (PICK.md's driving rule). */
@Composable
private fun StatusChips(state: CallUiState) {
    val extras = LocalRadioColors.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
 * green while it is open, so its state reads from its shape as well as its colour. Its label is the action.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TalkControl(gateOpen: Boolean, handsFree: Boolean, enabled: Boolean, onClick: () -> Unit) {
    // Hands-free (T-213), the microphone is on through the call and the control sends the turn now.
    val label = when {
        handsFree -> "Send now"
        gateOpen -> "Send"
        else -> "Talk"
    }
    val scheme = MaterialTheme.colorScheme
    val container = if (gateOpen) LocalRadioColors.current.gateOpen else scheme.primaryContainer
    // On the gate's green, the page's own colour reads in both themes (near-white on dark green, near-black on mint).
    val content = if (gateOpen) scheme.surface else scheme.onPrimaryContainer
    val shape = (if (gateOpen) MaterialShapes.Cookie9Sided else MaterialShapes.Circle).toShape()
    val interactions = remember { MutableInteractionSource() }
    Column(
        Modifier
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(TALK.dp).background(container, shape).indication(interactions, ripple(bounded = false, radius = (TALK / 2).dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(if (gateOpen) R.drawable.ic_send else R.drawable.ic_mic),
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(36.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = scheme.onSurface)
    }
}

private const val TALK = 96

internal fun statusLine(phase: CallPhase, name: String, handsFree: Boolean = false, voice: String = name): String = when (phase) {
    is CallPhase.Preparing ->
        (if (phase.percent > 0) "Getting voice ready… ${phase.percent}%" else "Getting voice ready…") +
            "\nThe download carries on if you end the call, unless Wi-Fi drops."
    CallPhase.VoiceFailed -> "The voice didn't load.\nEnd the call and try again."
    is CallPhase.NeedsDownloadConsent -> {
        val network = if (phase.mobile) "on mobile data" else "on this metered network"
        if (phase.paused) "Wi-Fi dropped, so the download paused.\nAbout ${phase.megabytes} MB left, $network. Carry on?"
        else "Download about ${phase.megabytes} MB $network?"
    }
    CallPhase.Connecting -> "Connecting to $name…"
    CallPhase.Ready -> if (handsFree) "Tap Send now to start the microphone" else "Tap Talk to speak"
    CallPhase.Listening -> if (handsFree) "Listening… say \"hold on\" to think, \"send now\" to send" else "Listening… tap Send when done"
    CallPhase.Recognising -> "Hearing you…"
    CallPhase.Waiting -> "Asking $name…"
    // [voice] is whose voice Burooj hears: the bot's in direct mode, Hermes's in live mode.
    CallPhase.Speaking -> "$voice is speaking"
    CallPhase.NoAnswer -> "No answer from $name"
    CallPhase.GateClosed -> "Say a bot's name to talk again"
    CallPhase.Ended -> "Call ended"
}

/** The top 24 dp fade out, so a line scrolled half out of the card leaves no cut glyphs at its edge. */
private fun Modifier.fadeTop(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val fade = 24.dp.toPx() / size.height
    drawRect(Brush.verticalGradient(0f to Color.Transparent, fade to Color.Black), blendMode = BlendMode.DstIn)
}

/** One transcript line as the screen shows it: who said it, what, and whether a bot did (its name takes the accent). */
private data class Line(val who: String, val text: String, val ofBot: Boolean)

/**
 * The transcript, on its own surface: only the newest line stands out (PICK.md). It follows the end as lines come,
 * but only while Burooj is at the end, as the conversation does ([rememberFollowEnd]); scrolled back, what he is
 * reading stays put, and Jump to latest takes him back.
 */
@Composable
private fun Transcript(lines: List<Line>, modifier: Modifier) {
    val listState = rememberLazyListState()
    val follow = rememberFollowEnd(listState, lines.lastIndex)
    LaunchedEffect(lines.size, lines.lastOrNull()?.text) {
        if (follow.following && lines.isNotEmpty()) listState.scrollToEnd(lines.lastIndex)
    }
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Box {
            LazyColumn(
                Modifier.fillMaxSize().testTag("transcript").fadeTop(),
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
                    }
                }
            }
            JumpToLatest(listState, follow, lines.lastIndex, Modifier.padding(bottom = 8.dp))
        }
    }
}
