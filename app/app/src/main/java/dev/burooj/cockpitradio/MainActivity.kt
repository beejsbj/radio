package dev.burooj.cockpitradio

import android.Manifest
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.Settings
import android.net.Network
import android.os.Bundle
import android.content.pm.PackageManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.withStateAtLeast
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.attachments.ShareIntents
import dev.burooj.cockpitradio.attachments.SharedContent
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.calling.AssistantRole
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.calling.EndedCall
import dev.burooj.cockpitradio.calling.feedbackSummary
import dev.burooj.cockpitradio.calling.tapRecord
import dev.burooj.cockpitradio.feel.FeelStore
import dev.burooj.cockpitradio.call.WakeListening
import dev.burooj.cockpitradio.wake.QuickStart
import dev.burooj.cockpitradio.wake.WakeStarter
import dev.burooj.cockpitradio.ui.CuesSwitch
import dev.burooj.cockpitradio.ui.FeelScreen
import dev.burooj.cockpitradio.ui.OwnVoiceSection
import dev.burooj.cockpitradio.ui.face.prewarmFaces
import dev.burooj.cockpitradio.ui.FeltPrompt
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.cues.CueCatalog
import dev.burooj.cockpitradio.cues.CueLibrary
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.push.PushFollowUpWork
import dev.burooj.cockpitradio.push.PushSettings
import dev.burooj.cockpitradio.push.ReplyNotifier
import dev.burooj.cockpitradio.push.PushSetup
import dev.burooj.cockpitradio.push.SetupController
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.store.scheduleIfPending
import dev.burooj.cockpitradio.ui.BotChatRoute
import dev.burooj.cockpitradio.ui.BotListScreen
import dev.burooj.cockpitradio.ui.CallScreen
import dev.burooj.cockpitradio.ui.HERMES
import dev.burooj.cockpitradio.ui.ConversationScreen
import dev.burooj.cockpitradio.settings.RadioSettings
import dev.burooj.cockpitradio.ui.FaceChoices
import dev.burooj.cockpitradio.ui.LocalFaceChoices
import dev.burooj.cockpitradio.ui.RadioTheme
import dev.burooj.cockpitradio.ui.UpdateActions
import dev.burooj.cockpitradio.update.InstallConfirmations
import dev.burooj.cockpitradio.update.UpdateState
import dev.burooj.cockpitradio.update.Updates
import dev.burooj.cockpitradio.ui.SetupScreen
import dev.burooj.cockpitradio.ui.SharePickerScreen
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    /** The bot a notification asked to open; read once by [Radio]. */
    private val requestedBot = mutableStateOf<String?>(null)

    /** What Android's share menu handed Radio (T-223); read once by [Radio], which asks which bot it is for. */
    private val sharedContent = mutableStateOf<SharedContent?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedBot.value = intent.getStringExtra(EXTRA_BOT)
        ShareIntents.fromIntent(intent, packageName)?.let { sharedContent.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val vault = DeviceKeyVault(applicationContext)
        // Ask the push service for Radio's address again and tell the backend afresh (disk and binder work).
        lifecycleScope.launch(Dispatchers.IO) { PushSetup.onAppStart(applicationContext) }
        // The faces' outlines take a few milliseconds each to trace: build them now, off the main thread.
        lifecycleScope.launch(Dispatchers.Default) { prewarmFaces() }
        requestedBot.value = intent?.getStringExtra(EXTRA_BOT)
        // Only a fresh start takes the share: a rotation or recreation redelivers the same intent, and the
        // share it carried was already handed on (or dismissed).
        if (savedInstanceState == null) intent?.let { ShareIntents.fromIntent(it, packageName) }?.let { sharedContent.value = it }
        setContent {
            RadioTheme {
                // The key drop and the keystore are disk and binder work, so they run off the main
                // thread, and before anything asks the backend for the bot list.
                var hasKey by remember { mutableStateOf<Boolean?>(null) }
                LaunchedEffect(Unit) {
                    hasKey = withContext(Dispatchers.IO) {
                        vault.importProvisionedKey()
                        vault.hasKey()
                    }
                }
                // The faces Burooj picked for his bots, kept on the phone.
                val faces = remember { FaceChoices.open(applicationContext) }
                CompositionLocalProvider(LocalFaceChoices provides faces) {
                    when (val keyed = hasKey) {
                        null -> Surface(Modifier.fillMaxSize()) {}
                        else -> Radio(
                            vault, keyed, requestedBot.value, onRequestedBotHandled = { requestedBot.value = null },
                            sharedContent.value, onSharedContentHandled = { sharedContent.value = null },
                        )
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Backing out must not strand what's queued: hand it to the system now, in case the app is
        // killed before the in-app runner finishes (T-228).
        // From the process's own scope, not the activity's: onDestroy cancels the activity's within
        // moments, and a cancelled check would leave a queued message for the next app open (T-238 F3).
        val graph = RadioGraph.get(this)
        graph.scope.launch { graph.scheduler.scheduleIfPending(graph.store, graph.botChatSends) }
    }

    override fun onStart() {
        super.onStart()
        // Radio is in front, the one moment Android lets a microphone service start (T-220): put the wake
        // service in line with the Feel switch, and the quick-start notification back.
        WakeStarter.sync(this, inFront = true)
        // A Bot Chat send queued before Radio was last killed goes out now, without opening its Bot Chat (T-268):
        // the worker drains it. (The Radio conversation's own runner drains its queue when its screen starts.)
        val graph = RadioGraph.get(this)
        graph.scope.launch { graph.botChatSends?.let { graph.scheduler.scheduleIfPending(graph.store, it) } }
    }

    companion object {
        /** The bot a notification opens Radio on. */
        const val EXTRA_BOT = "dev.burooj.cockpitradio.extra.BOT"
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Radio(
    vault: DeviceKeyVault,
    hasKey: Boolean,
    requestedBot: String?,
    onRequestedBotHandled: () -> Unit,
    sharedContent: SharedContent?,
    onSharedContentHandled: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    // The same store, backend and outbox the background worker uses (RadioGraph), so the two share one lease.
    val model: RadioViewModel = viewModel {
        val graph = RadioGraph.get(context)
        RadioViewModel(graph.backend, graph.store, graph.outbox, graph.scheduler, graph.stager, graph.images)
    }
    // A share goes to the view model, which outlives a rotation, and the activity forgets it.
    LaunchedEffect(sharedContent) {
        if (sharedContent != null) {
            model.offerShare(sharedContent)
            onSharedContentHandled()
        }
    }
    val pendingShare by model.pendingShare.collectAsStateWithLifecycle()
    val delivery = remember { RadioGraph.get(context).feedback }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { delivery?.resume() }
    DisposableEffect(model) {
        // When signal returns, deliver what was queued without waiting for the next retry.
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                model.networkAvailable()
                delivery?.resume()
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        onDispose { connectivity.unregisterNetworkCallback(callback) }
    }
    // Have Hermes's cues rendered ahead of any call, for the bots on the list and the current voice.
    val radio = remember { RadioSettings.of(context) }
    val listed by model.bots.collectAsStateWithLifecycle()
    val cueVoice by radio.cueVoice.collectAsStateWithLifecycle()
    LaunchedEffect(listed, cueVoice) {
        (listed as? BotsState.Loaded)?.let { loaded -> radio.rememberBots(loaded.bots.map { CueCatalog.Named(it.id, it.name) }) }
        CueLibrary.ensureRendered(context, cueVoice, radio.knownBots())
    }
    // The updater (T-235): asks the backend for a newer build when Radio opens, and from the menu.
    val activity = androidx.compose.ui.platform.LocalContext.current
    val updater = remember { Updates.get(context) }
    val updateState by updater.state.collectAsStateWithLifecycle()
    LaunchedEffect(updater) { updater.check(manual = false) }
    // Burooj may have just allowed "Install unknown apps" in Settings; the waiting update carries on.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { updater.permissionMayHaveChanged() }
    // Back from elsewhere with the home showing offline: ask for the bots again (T-269).
    LifecycleEventEffect(Lifecycle.Event.ON_START) { model.refreshBotsIfOffline() }
    val updateActions = remember(updater) {
        UpdateActions(
            installedVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?",
            onCheck = { updater.check(manual = true) },
            onInstall = updater::install,
            onOpenSettings = {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                )
            },
            onDismiss = updater::dismiss,
            onCancel = updater::cancel,
            onShowConfirmation = { InstallConfirmations.show(activity) },
        )
    }
    // When Android asks Burooj to confirm the update, open its screen from here, while Radio is on screen:
    // a background receiver can't (Android 14+ blocks it). If Radio is in the background at that moment,
    // it opens as soon as Radio comes back. The banner's "Show the confirmation" opens it again.
    val confirming = (updateState as? UpdateState.Installing)?.needsConfirmation == true
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(confirming) {
        if (confirming) lifecycleOwner.lifecycle.withStateAtLeast(Lifecycle.State.RESUMED) { InstallConfirmations.show(activity) }
    }
    var openBot by rememberSaveable { mutableStateOf<String?>(null) }
    var openBotChat by rememberSaveable { mutableStateOf<String?>(null) }
    // Warm the pictures once the bot list is known, so a push with Radio closed already has faces.
    val knownBots by model.bots.collectAsStateWithLifecycle()
    LaunchedEffect(knownBots) {
        if (knownBots is BotsState.Loaded) PushFollowUpWork.prefetchFaces(context)
    }
    // Reading a conversation answers its notification: take it down when it opens.
    LaunchedEffect(openBot) {
        openBot?.let { ReplyNotifier(context).cancel(it) }
    }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    // The Feel page (T-214), from the bot list or from the tap after a call.
    var showFeel by rememberSaveable { mutableStateOf(false) }
    val feelStore = remember { FeelStore.get(context) }
    val feel by feelStore.settings.collectAsStateWithLifecycle()
    // A tap on a reply's notification opens that bot's conversation.
    LaunchedEffect(requestedBot) {
        if (requestedBot != null) {
            openBot = requestedBot
            showSetup = false
            showFeel = false
            onRequestedBotHandled()
        }
    }
    val botId = openBot
    // A running call takes the whole screen until it ends.
    val call by Calls.current.collectAsStateWithLifecycle()
    val running = call
    // The tap after a call (T-214): how did it feel? Asked once per call, over whatever is on screen,
    // for EndedCall.ASK_FOR_MS after it ended; then it is dropped unasked.
    val endedCall by Calls.lastEnded.collectAsStateWithLifecycle()
    endedCall?.let { ended ->
        LaunchedEffect(ended) {
            delay((ended.endedAtWallMs + EndedCall.ASK_FOR_MS - System.currentTimeMillis()).coerceAtLeast(0))
            Calls.feltAnswered(ended)
        }
    }
    endedCall?.takeIf { running == null && it.asksAt(System.currentTimeMillis()) }?.let { ended ->
        FeltPrompt(
            botName = ended.botName,
            onFelt = { good ->
                val now = System.currentTimeMillis()
                if (Calls.feltAnswered(ended) && ended.asksAt(now)) {
                    val tap = tapRecord(ended, good, now)
                    delivery?.send(tap, ended.feedbackPairing)
                }
            },
            onDismiss = { Calls.feltAnswered(ended) },
            onOpenFeel = {
                Calls.feltAnswered(ended)
                showFeel = true
            },
        )
    }
    // One key per screen, so moving between them animates (T-269 wave 2): a deeper screen slides in from the
    // end and goes back out the same way; a call fades up over everything.
    val screen = when {
        running != null -> "call"
        pendingShare != null -> "share"
        showFeel -> "feel"
        showSetup -> "setup"
        openBotChat != null -> "botchat:$openBotChat"
        botId == null -> "home"
        else -> "bot:$botId"
    }
    // A call or share that has just ended still draws while its screen fades out (the #53 review's nit 10).
    val fadingCall = rememberLast(running)
    val fadingShare = rememberLast(pendingShare)
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    AnimatedContent(
        targetState = screen,
        transitionSpec = { screenTransition(initialState, targetState, spatial, effects) },
        label = "screen",
    ) { shown ->
    val callShown = running ?: fadingCall
    val shareShown = pendingShare ?: fadingShare
    if (shown == "call" && callShown != null) {
        // Collected, not read once: the call may move to another bot (T-215).
        val callState by callShown.state.collectAsStateWithLifecycle()
        val bots by model.bots.collectAsStateWithLifecycle()
        val bot = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == callState.botId }
            ?: Bot(callState.botId, callState.botName, null, null, null, false)
        // Live mode's picture is Hermes's face (T-289): his own colour and shape when the list carries him.
        val hermes = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == HERMES.id } ?: HERMES
        CallScreen(callShown, bot, hermes)
    } else if (shown == "share" && shareShown != null) {
        // Something was shared to Radio: which bot is it for? (T-223)
        val share = shareShown
        BackHandler(enabled = pendingShare != null) { model.cancelShare() }
        val bots by model.bots.collectAsStateWithLifecycle()
        SharePickerScreen(
            share, bots,
            onPick = { bot ->
                model.shareTo(bot.id)
                showSetup = false
                showFeel = false
                openBot = bot.id
            },
            onCancel = model::cancelShare,
        )
    } else if (shown == "feel") {
        BackHandler { showFeel = false }
        // Wake listening needs the microphone, which Radio only asked for at the first call.
        val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            WakeStarter.sync(context, inFront = true)
        }
        // Radio as the default assistant (T-220) is Burooj's choice, made in Android's settings: read it back on return.
        var assistantHeld by remember { mutableStateOf(AssistantRole.isHeld(context)) }
        // Wake listening held back by a blocked notification: read again on return from Android's settings.
        var wakeBlocked by remember { mutableStateOf<String?>(null) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            assistantHeld = AssistantRole.isHeld(context)
            wakeBlocked = QuickStart.blockedReason(context)
            // Stops the wake service when blocked, starts it when allowed again.
            WakeStarter.sync(context, inFront = true)
        }
        val statuses = delivery?.statuses?.collectAsStateWithLifecycle()?.value.orEmpty()
        val words = delivery?.words?.collectAsStateWithLifecycle()?.value
            ?.takeIf { it.markId == statuses.lastOrNull()?.recordId }?.message
        FeelScreen(
            deliveryStatus = listOfNotNull(feedbackSummary(statuses), words).joinToString(" "),
            settings = feel,
            onChange = { change ->
                val before = feelStore.current.wakeListening
                feelStore.update(change)
                val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (WakeStarter.asksForMic(before, feelStore.current.wakeListening, hasMic)) askMic.launch(Manifest.permission.RECORD_AUDIO)
                else WakeStarter.sync(context, inFront = true)
            },
            onBack = { showFeel = false },
            assistantHeld = assistantHeld,
            wakeBlocked = wakeBlocked.takeIf { feel.wakeListening != WakeListening.Off },
            onChooseAssistant = { AssistantRole.openChooser(context) },
            voice = { OwnVoiceSection() },
            cues = { CuesSwitch(radio) },
        )
    } else if (shown == "setup") {
        BackHandler { showSetup = false }
        val scope = rememberCoroutineScope()
        var version by remember { mutableStateOf(0) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { version++ }
        // Coming back from a settings screen or the ntfy app: read the state again.
        LifecycleResumeEffect(Unit) {
            version++
            onPauseOrDispose {}
        }
        // shortcut: this redraw wiring is tested at PushSettings.watch (RadioPushServiceTest), not through MainActivity; upgrade with a full-activity compose test.
        // The ntfy app answers a moment after "Use ntfy" (then the backend a moment later), with
        // nobody pressing anything: redraw when Radio's own record of it changes.
        DisposableEffect(Unit) {
            val settings = PushSettings(context)
            val listener = settings.watch { version++ }
            onDispose { settings.stopWatching(listener) }
        }
        val setupState = remember(version) { PushSetup.state(context) }
        val bots by model.bots.collectAsStateWithLifecycle()
        val controller = remember {
            SetupController(
                context = context,
                scope = scope,
                requestPermission = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                changed = { version++ },
                finished = { showSetup = false },
                firstBot = { (bots as? BotsState.Loaded)?.bots?.firstOrNull() },
            )
        }
        SetupScreen(setupState, controller)
    } else if (shown.startsWith("botchat:")) {
        // A bot's Bot Chat (T-268); leaving it closes its stream. Drawn from the key, so it still shows while it fades.
        BackHandler { openBotChat = null }
        BotChatRoute(model, shown.removePrefix("botchat:"), onBack = { openBotChat = null })
    } else if (shown == "home") {
        val pushSettings = remember { PushSettings(context) }
        BotListScreen(
            model = model,
            hasKey = hasKey,
            onOpen = { openBot = it },
            updateState = updateState,
            updates = updateActions,
            showSetupHint = !pushSettings.setupDone,
            onSetup = { showSetup = true },
            onFeel = { showFeel = true },
            onOpenBotChat = { openBotChat = it },
            onCall = { bot -> CallService.start(context, bot, feelStore.current.voiceEngine) },
        )
    } else if (shown.startsWith("bot:")) {
        val shownBot = shown.removePrefix("bot:")
        // Leaving the conversation closes its stream (ConversationScreen's lifecycle effect).
        BackHandler { openBot = null }
        ConversationScreen(
            model = model,
            botId = shownBot,
            // The call speaks with the Feel page's voice engine, in this bot's voice for it (T-214).
            onCall = { bot -> CallService.start(context, bot, feelStore.current.voiceEngine) },
            onBack = { openBot = null },
        )
    }
    }
}

/** [value], or the last non-null one it had: what an exiting screen draws while it fades. */
@Composable
private fun <T : Any> rememberLast(value: T?): T? {
    val last = remember { arrayOfNulls<Any>(1) }
    if (value != null) last[0] = value
    @Suppress("UNCHECKED_CAST")
    return value ?: last[0] as T?
}

/** How one screen gives way to the next: forward slides in from the end, back slides out to it, a call fades and grows. */
private fun AnimatedContentTransitionScope<String>.screenTransition(
    from: String,
    to: String,
    spatial: FiniteAnimationSpec<IntOffset>,
    effects: FiniteAnimationSpec<Float>,
): ContentTransform {
    if (from == "call" || to == "call") {
        return (fadeIn(effects) + scaleIn(effects, initialScale = 0.94f)).togetherWith(fadeOut(effects))
    }
    val sign = if (depth(to) >= depth(from)) 1 else -1
    return (slideInHorizontally(spatial) { sign * it / 3 } + fadeIn(effects))
        .togetherWith(slideOutHorizontally(spatial) { -sign * it / 4 } + fadeOut(effects))
}

/** Home is the root; every other screen is one step in. */
private fun depth(screen: String) = if (screen == "home") 0 else 1
