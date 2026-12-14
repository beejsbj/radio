package dev.burooj.cockpitradio.ui

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.call.CallBot
import dev.burooj.cockpitradio.call.RecorderPhase
import dev.burooj.cockpitradio.call.ReplyDelivery
import dev.burooj.cockpitradio.call.ReplyForm
import dev.burooj.cockpitradio.call.ReplyPlan
import dev.burooj.cockpitradio.call.LiveReplyGate
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.calling.lookupVoice
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.voice.AudioRoutes
import dev.burooj.cockpitradio.voice.MessageSettings
import dev.burooj.cockpitradio.voice.MessageUi
import dev.burooj.cockpitradio.voice.playLiveReplies
import dev.burooj.cockpitradio.voice.ReplyPlaybackService
import dev.burooj.cockpitradio.voice.ReplyPlayer
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.voice.hushWhenStopped
import dev.burooj.cockpitradio.voice.hushWhileCallRuns
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.voice.VoiceMessageRuntime
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Everything the conversation screen needs for voice messages (T-224): the recorder's state and controls,
 * the settings, and playing a voice reply. [None] is a screen with no microphone (the screenshot proofs).
 */
data class VoiceMessages(
    /** False for a screen with no microphone or player behind it: no control, no menu, no play buttons. */
    val available: Boolean = false,
    val ui: MessageUi = MessageUi(),
    /** A line to show: why recording or playing didn't work. */
    val notice: String? = null,
    val spokenTrigger: Boolean = false,
    val speakerReplies: Boolean = false,
    /** The id of the reply being spoken now. */
    val playingId: String? = null,
    val press: () -> Unit = {},
    val release: () -> Unit = {},
    val cancel: () -> Unit = {},
    val dismissNotice: () -> Unit = {},
    val setSpokenTrigger: (Boolean) -> Unit = {},
    val setSpeakerReplies: (Boolean) -> Unit = {},
    val play: (ChatMessage) -> Unit = {},
) {
    companion object { val None = VoiceMessages() }
}

/** How a voice reply's bubble plays itself, without passing it through every layer of the message list. */
val LocalVoicePlayback = compositionLocalOf { VoiceMessages.None }

/**
 * The voice messages for [bot]'s open conversation: records on request, hands what was said to [model], and speaks
 * voice replies that arrive while the screen is open when a headset is connected or the speaker is allowed. All of it
 * stops when the screen leaves the foreground: no microphone runs, and nothing is spoken, in the background.
 */
@Composable
fun rememberVoiceMessages(
    model: RadioViewModel,
    bot: Bot,
    /** Makes the runtime that records for this screen, given what to do with a send and a draft and the voice engine. Tests replace it. */
    newRuntime: (Context, (CallBot, String) -> Unit, (CallBot, String) -> Unit, VoiceEngine) -> VoiceMessageRuntime = { context, onSend, onDraft, engine ->
        VoiceMessageRuntime.create(context, VoiceMessageRuntime.newScope(), onSend, onDraft, engine)
    },
    /** Makes the player that speaks this screen's replies, given the engine and the bot-voice lookup. Tests replace it. */
    newPlayer: (Context, VoiceEngine, suspend (String) -> String) -> ReplyPlayer = { context, engine, voiceFor ->
        ReplyPlayer.create(context, VoiceMessageRuntime.newScope(), voiceFor = voiceFor, engine = engine)
    },
): VoiceMessages {
    val context = LocalContext.current.applicationContext
    val settings = remember { MessageSettings(context) }
    var spoken by remember { mutableStateOf(settings.spokenTrigger) }
    var speaker by remember { mutableStateOf(settings.speakerReplies) }
    var micGranted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) }

    val engine = remember { FeelStore.get(context).current.voiceEngine }
    val runtime = remember {
        newRuntime(context, { to, text -> model.sendVoiceMessage(to.id, text) }, { to, text -> model.keepAsDraft(to.id, text) }, engine)
    }
    DisposableEffect(runtime) { onDispose { runtime.close() } }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        // The trigger was on but had no microphone to listen with: start listening now.
        if (granted && spoken) runtime.spokenTriggerChanged(true)
    }

    // The microphone is off the moment the screen is not in front (paused: split screen, the notification shade, a
    // dialog), not only when it is stopped.
    LifecycleResumeEffect(bot.id, bot.name, micGranted) {
        runtime.opened(CallBot(bot.id, bot.name), spokenTrigger = spoken && micGranted)
        onPauseOrDispose { runtime.paused() }
    }
    // Pausing only turns the microphone off, so coming back from the notification shade is instant; stopping the screen
    // (leaving the app) frees the recogniser and its models.
    val screenOwner = LocalLifecycleOwner.current
    DisposableEffect(screenOwner, runtime) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) runtime.closed() }
        screenOwner.lifecycle.addObserver(observer)
        onDispose { screenOwner.lifecycle.removeObserver(observer) }
    }

    // The models stay loaded while the screen is merely paused, so the phone being short of memory is when a paused screen
    // gives them up (a screen in front keeps them: the runtime decides).
    DisposableEffect(runtime) {
        val callbacks = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) runtime.trimmed() }
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Deprecated("Replaced by onTrimMemory") override fun onLowMemory() = runtime.trimmed()
        }
        context.registerComponentCallbacks(callbacks)
        onDispose { context.unregisterComponentCallbacks(callbacks) }
    }

    val graph = remember { RadioGraph.get(context) }
    val player = remember { newPlayer(context, engine) { id -> lookupVoice(graph.backend, id, engine) } }
    DisposableEffect(player) { onDispose { player.close() } }
    // Leaving the app stops what this screen was speaking. (Replies a push started belong to the playback service.)
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, player) {
        val observer = hushWhenStopped(owner.lifecycle) { player.hush() }
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    // A call has the audio: a reply this screen is speaking stops the moment one starts, and what was queued is dropped.
    LaunchedEffect(player) {
        hushWhileCallRuns(Calls.current.map { it != null }.distinctUntilChanged()) { player.hush() }
    }

    // A voice reply plays by itself only if it arrives live, while this screen is in front, and nothing has spoken it
    // yet. What catch-up, history, scrolling back or a stream replay brings in is older than the screen and gets a play
    // button; a reply a push already spoke is remembered as heard. Nothing plays over a call.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(bot.id) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val gate = LiveReplyGate(openedAtMs = System.currentTimeMillis())
            playLiveReplies(
                replies = model.liveVoiceReplies(bot.id),
                gate = gate,
                isHeard = { model.isHeard(bot.id, it.messageId) },
                route = { AudioRoutes.current(context, settings) },
                callRunning = ReplyPlaybackService.callRunning,
                play = {
                    model.markHeard(bot.id, it.messageId)
                    player.play(bot.id, it.messageId, it.text)
                },
            )
        }
    }

    val ui by runtime.ui.collectAsStateWithLifecycle()
    val playing by player.state.collectAsStateWithLifecycle()
    return VoiceMessages(
        available = true,
        ui = ui,
        notice = ui.notice ?: playing.notice,
        spokenTrigger = spoken,
        speakerReplies = speaker,
        playingId = playing.playing,
        press = { if (micGranted) runtime.pressed() else permission.launch(Manifest.permission.RECORD_AUDIO) },
        release = { if (micGranted) runtime.released() },
        cancel = runtime::cancel,
        dismissNotice = { runtime.dismissNotice(); player.dismissNotice() },
        setSpokenTrigger = {
            spoken = it
            settings.spokenTrigger = it
            if (it && !micGranted) permission.launch(Manifest.permission.RECORD_AUDIO) else runtime.spokenTriggerChanged(it)
        },
        setSpeakerReplies = { speaker = it; settings.speakerReplies = it },
        play = { player.play(bot.id, it.id, it.text) },
    )
}

/** Provides [voice] to the bubbles below it. */
@Composable
fun WithVoicePlayback(voice: VoiceMessages, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalVoicePlayback provides voice, content = content)
}

/**
 * The microphone: the composer's round button while the field is empty. Tap to start and tap to stop; hold to talk
 * and let go to send. It is the same control: the recorder tells them apart by how long the press lasted. For
 * TalkBack, activating it is a tap. Idle it is a tonal circle with the mic; recording, it fills with the accent,
 * shows a stop square, and a soft halo breathes around it.
 */
@Composable
fun MicControl(voice: VoiceMessages, modifier: Modifier = Modifier) {
    val recording = voice.ui.status.phase == RecorderPhase.Recording
    val label = if (recording) "Stop and send the voice message" else "Record a voice message"
    val scheme = MaterialTheme.colorScheme
    val fill by animateColorAsState(
        if (recording) scheme.primary else scheme.secondaryContainer,
        MaterialTheme.motionScheme.fastEffectsSpec(), label = "mic fill",
    )
    val tint = if (recording) scheme.onPrimary else scheme.onSecondaryContainer
    // The gesture below is one coroutine that lives for the whole hold. The screen recomposes when recording
    // starts, and the lambdas in [voice] can be new each time: keying the gesture on them would cancel it
    // mid-hold, and the release would never be heard. So it reads the latest ones when it needs them.
    val press by rememberUpdatedState(voice.press)
    val release by rememberUpdatedState(voice.release)
    val halo = if (recording) {
        val breathing = rememberInfiniteTransition(label = "mic halo")
        breathing.animateFloat(1f, 1.22f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "halo").value
    } else 1f
    Box(
        modifier
            .size(48.dp)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    press()
                    // Whatever ends the gesture (finger up, finger lost, screen left), the recorder hears a release.
                    try { tryAwaitRelease() } finally { release() }
                })
            }
            .semantics {
                role = Role.Button
                contentDescription = label
                onClick(label = label) { press(); release(); true }
            }
            .testTag("mic"),
        contentAlignment = Alignment.Center,
    ) {
        if (recording) Box(Modifier.size(40.dp).scale(halo).background(scheme.primary.copy(alpha = 0.18f), CircleShape))
        Box(Modifier.size(40.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(if (recording) R.drawable.ic_stop else R.drawable.ic_mic),
                contentDescription = null, tint = tint,
                modifier = Modifier.size(if (recording) 18.dp else 22.dp),
            )
        }
    }
}

/**
 * What the recorder is doing when it isn't recording, in one quiet line above the composer: getting ready, or
 * listening for the phrase; and a problem, with OK. While Burooj records, the composer itself shows the waveform and
 * the words ([Composer]). Nothing at all when there is nothing to say.
 */
@Composable
fun VoiceStatusLine(bot: Bot, voice: VoiceMessages) {
    val status = voice.ui.status
    val line = when {
        voice.ui.preparing -> "Getting ready to listen…"
        status.phase == RecorderPhase.Armed -> "Listening for “Hey ${bot.name}, message:”"
        else -> null
    }
    if (line == null && voice.notice == null) return
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 6.dp).testTag("recording-strip")) {
        if (line != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
            Text(line, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        voice.notice?.let { notice ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = voice.dismissNotice) { Text("OK") }
            }
        }
    }
}

/** The two choices about voice messages, in a menu, each saying what it costs. */
@Composable
fun VoiceMenu(bot: Bot, voice: VoiceMessages) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = Modifier.testTag("voice-menu")) {
        Icon(painterResource(R.drawable.ic_more), contentDescription = "Voice message settings")
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
            text = {
                Column {
                    Text("Listen for “Hey ${bot.name}, message:”")
                    Text("Keeps the microphone on while this screen is in front", style = MaterialTheme.typography.bodySmall)
                }
            },
            leadingIcon = { Checkbox(checked = voice.spokenTrigger, onCheckedChange = null) },
            onClick = { voice.setSpokenTrigger(!voice.spokenTrigger) },
            modifier = Modifier.testTag("spoken-trigger"),
        )
        DropdownMenuItem(
            text = {
                Column {
                    Text("Speak voice replies on the phone's speaker")
                    Text("Otherwise they play by themselves only on a headset", style = MaterialTheme.typography.bodySmall)
                }
            },
            leadingIcon = { Checkbox(checked = voice.speakerReplies, onCheckedChange = null) },
            onClick = { voice.setSpeakerReplies(!voice.speakerReplies) },
            modifier = Modifier.testTag("speaker-replies"),
        )
    }
}

/** A play button under a voice reply: speaks it again (or now, when it arrived with nobody listening). */
@Composable
fun VoiceReplyPlay(message: ChatMessage) {
    val voice = LocalVoicePlayback.current
    if (!voice.available) return
    val playing = voice.playingId == message.id
    Row(Modifier.padding(start = 6.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(
            onClick = { voice.play(message) },
            enabled = !message.streaming && message.text.isNotBlank() && !playing,
            modifier = Modifier.size(36.dp).testTag("play-reply"),
        ) {
            Icon(painterResource(R.drawable.ic_play), contentDescription = if (playing) "Speaking" else "Play this reply aloud", modifier = Modifier.size(22.dp))
        }
        Text(if (playing) "Speaking…" else "Voice reply", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
