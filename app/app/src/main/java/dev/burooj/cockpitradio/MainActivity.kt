package dev.burooj.cockpitradio

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.burooj.cockpitradio.backend.HermesBackend
import dev.burooj.cockpitradio.conversation.RadioViewModel
import dev.burooj.cockpitradio.security.DeviceKeyVault
import dev.burooj.cockpitradio.ui.BotListScreen
import dev.burooj.cockpitradio.ui.ConversationScreen
import dev.burooj.cockpitradio.ui.RadioTheme
import kotlinx.coroutines.Dispatchers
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
}

@Composable
private fun Radio(vault: DeviceKeyVault, hasKey: Boolean) {
    val model: RadioViewModel = viewModel {
        RadioViewModel(
            HermesBackend(BuildConfig.BACKEND_URL, deviceKey = vault::key, log = { Log.w("CockpitRadio", it) }),
        )
    }
    var openBot by rememberSaveable { mutableStateOf<String?>(null) }
    val botId = openBot
    if (botId == null) {
        BotListScreen(model = model, hasKey = hasKey, onOpen = { openBot = it })
    } else {
        // Leaving the conversation closes its stream (ConversationScreen's lifecycle effect).
        BackHandler { openBot = null }
        ConversationScreen(model = model, botId = botId, onBack = { openBot = null })
    }
}
