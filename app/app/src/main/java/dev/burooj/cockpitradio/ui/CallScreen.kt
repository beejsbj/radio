package dev.burooj.cockpitradio.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.contentDescription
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
import dev.burooj.cockpitradio.calling.CallUiState
import dev.burooj.cockpitradio.calling.CallService

/**
 * The call screen, kept plain (T-211), in the provisional pick's layout
 * (docs/design/2026-12-13-directions/PICK.md): mode and gate as labelled chips at the top, one
 * large face, who is speaking, a transcript where only the newest line stands out, and End call as
 * the dominant control, full width at the bottom.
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

    CallContent(state, bot, onTalk = { talk() }, onEnd = { CallService.end(context) }, onAllowDownload = { runtime.allowDownload() })
}

/** The accent the call screen is drawn in, for tests: the bot's own (BotTheme). */
internal val CallAccentKey = SemanticsPropertyKey<Color>("CallAccent")

/** The call screen drawn from [state] alone, so tests and screenshots can show any moment of a call. */
@Composable
internal fun CallContent(state: CallUiState, bot: Bot, onTalk: () -> Unit, onEnd: () -> Unit, onAllowDownload: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(
                    text = if (state.mode == CallMode.Direct) "Direct mode" else "Live mode",
                    color = if (state.mode == CallMode.Direct) StateColors.amber() else MaterialTheme.colorScheme.secondaryContainer,
                )
                Chip(
                    text = if (state.gateOpen) "Listening" else "Mic off",
                    color = if (state.gateOpen) StateColors.green() else MaterialTheme.colorScheme.surfaceContainerHigh,
                )
            }
            Spacer(Modifier.height(32.dp))
            BotFace(bot, size = 112, decorative = true)
            Spacer(Modifier.height(16.dp))
            Text(bot.name, style = MaterialTheme.typography.headlineMedium)
            Text(
                statusLine(state.phase, bot.name, state.handsFree),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.problem?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            // Each bot line under the name of the bot that said it: a call can move between bots (T-215).
            Lines(state.lines.map { line ->
                val who = when (val speaker = line.speaker) {
                    Speaker.Burooj -> "You"
                    is Speaker.Bot -> state.botNames[speaker.botId] ?: bot.name
                    Speaker.Hermes -> "Hermes"
                }
                who to line.text
            }, Modifier.weight(1f))
            Spacer(Modifier.height(16.dp))
            val consent = state.phase as? CallPhase.NeedsDownloadConsent
            if (consent != null) {
                // The models aren't on the phone and the network is metered: nothing downloads
                // until Burooj says so. End call below is the way to say no.
                FilledTonalButton(onClick = onAllowDownload, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                    Text("Download about ${consent.megabytes} MB", style = MaterialTheme.typography.titleMedium)
                }
            } else {
                TalkButton(state.gateOpen, state.handsFree, enabled = canTalk(state.phase), onClick = onTalk)
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onEnd,
                modifier = Modifier.fillMaxWidth().height(64.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Icon(painterResource(R.drawable.ic_call_end), contentDescription = null)
                Spacer(Modifier.size(8.dp))
                Text("End call", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Talk works once the voice and the stream are up, except while the last turn is still being
 *  recognised: a re-tap then would only be ignored (the engine keeps that turn whole). */
private fun canTalk(phase: CallPhase): Boolean = when (phase) {
    CallPhase.Ready, CallPhase.Listening, CallPhase.Waiting, CallPhase.Speaking, CallPhase.NoAnswer, CallPhase.GateClosed -> true
    is CallPhase.Preparing, is CallPhase.NeedsDownloadConsent, CallPhase.VoiceFailed, CallPhase.Connecting, CallPhase.Recognising, CallPhase.Ended -> false
}

@Composable
private fun TalkButton(gateOpen: Boolean, handsFree: Boolean, enabled: Boolean, onClick: () -> Unit) {
    // Hands-free (T-213), the microphone is on through the call and the control sends the turn now.
    val label = when {
        handsFree -> "Send now"
        gateOpen -> "Send"
        else -> "Talk"
    }
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(120.dp).semantics { contentDescription = label },
        shape = CircleShape,
        colors = if (gateOpen) ButtonDefaults.filledTonalButtonColors(containerColor = StateColors.green()) else ButtonDefaults.filledTonalButtonColors(),
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(if (gateOpen) R.drawable.ic_send else R.drawable.ic_mic), contentDescription = null, modifier = Modifier.size(36.dp))
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

internal fun statusLine(phase: CallPhase, name: String, handsFree: Boolean = false): String = when (phase) {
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
    CallPhase.Speaking -> "$name is speaking"
    CallPhase.NoAnswer -> "No answer from $name"
    CallPhase.GateClosed -> "Say a bot's name to talk again"
    CallPhase.Ended -> "Call ended"
}

@Composable
private fun Lines(lines: List<Pair<String, String>>, modifier: Modifier) {
    val list = rememberLazyListState()
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.animateScrollToItem(lines.lastIndex) }
    LazyColumn(modifier.fillMaxWidth().testTag("transcript"), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(lines) { index, (who, text) ->
            val newest = index == lines.lastIndex
            Column {
                Text(who, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text,
                    style = if (newest) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                    fontWeight = if (newest) FontWeight.Medium else FontWeight.Normal,
                    color = if (newest) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Chip(text: String, color: Color) {
    Surface(shape = RoundedCornerShape(50), color = color) {
        Text(text, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
    }
}

/** PICK.md's state colours, one meaning each: green for the gate open, amber for direct mode.
 *  Placeholder tones until the design is built (T-222). */
private object StateColors {
    @Composable fun green() = if (MaterialTheme.colorScheme.surface.luminanceIsDark()) Color(0xFF1F6B45) else Color(0xFFB8F0CF)
    @Composable fun amber() = if (MaterialTheme.colorScheme.surface.luminanceIsDark()) Color(0xFF7A5200) else Color(0xFFFFE2A8)

    private fun Color.luminanceIsDark() = (0.299f * red + 0.587f * green + 0.114f * blue) < 0.5f
}
