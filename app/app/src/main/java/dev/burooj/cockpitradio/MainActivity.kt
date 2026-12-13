package dev.burooj.cockpitradio

import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.calling.CallService
import dev.burooj.cockpitradio.voice.VoiceEngine
import dev.burooj.cockpitradio.calling.Calls
import dev.burooj.cockpitradio.conversation.BotsState
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.store.scheduleIfPending
import dev.burooj.cockpitradio.ui.BotListScreen
import dev.burooj.cockpitradio.ui.CallScreen
import dev.burooj.cockpitradio.ui.ConversationScreen
import dev.burooj.cockpitradio.ui.RadioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val vault = DeviceKeyVault(applicationContext)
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
                when (val keyed = hasKey) {
                    null -> Surface(Modifier.fillMaxSize()) {}
                    else -> Radio(vault, keyed)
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
        graph.scope.launch { graph.scheduler.scheduleIfPending(graph.store) }
    }
}

@Composable
private fun Radio(vault: DeviceKeyVault, hasKey: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    // The same store, backend and outbox the background worker uses (RadioGraph), so the two share one lease.
    val model: RadioViewModel = viewModel {
        val graph = RadioGraph.get(context)
        RadioViewModel(graph.backend, graph.store, graph.outbox, graph.scheduler)
    }
    DisposableEffect(model) {
        // When signal returns, deliver what was queued without waiting for the next retry.
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = model.networkAvailable()
        }
        connectivity.registerDefaultNetworkCallback(callback)
        onDispose { connectivity.unregisterNetworkCallback(callback) }
    }
    var openBot by rememberSaveable { mutableStateOf<String?>(null) }
    val botId = openBot
    // A running call takes the whole screen until it ends.
    val call by Calls.current.collectAsStateWithLifecycle()
    val running = call
    if (running != null) {
        val callBotId = running.state.value.botId
        val bots by model.bots.collectAsStateWithLifecycle()
        val bot = (bots as? BotsState.Loaded)?.bots?.firstOrNull { it.id == callBotId }
            ?: Bot(callBotId, running.state.value.botName, null, null, null, false)
        CallScreen(running, bot)
    } else if (botId == null) {
        BotListScreen(model = model, hasKey = hasKey, onOpen = { openBot = it })
    } else {
        // Leaving the conversation closes its stream (ConversationScreen's lifecycle effect).
        BackHandler { openBot = null }
        ConversationScreen(
            model = model,
            botId = botId,
            onCall = { bot -> CallService.start(context, bot.id, bot.name, VoiceEngine.Default.voiceFor(bot)) },
            onBack = { openBot = null },
        )
    }
}
