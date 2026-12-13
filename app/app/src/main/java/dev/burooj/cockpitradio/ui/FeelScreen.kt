package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Column
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.settings.RadioSettings

/**
 * The smallest Feel page (T-219): one switch, for Hermes's cues. T-214 owns the real Feel page and
 * grows this one: it takes over the screen, the structure and every later switch, and keeps its
 * values in the same [RadioSettings] store.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeelScreen(settings: RadioSettings, onBack: () -> Unit) {
    val cues by settings.cuesEnabled.collectAsStateWithLifecycle()
    Scaffold(topBar = {
        TopAppBar(title = { Text("Feel") }, navigationIcon = { TextButton(onClick = onBack) { Text("Back") } })
    }) { padding ->
        Column(Modifier.padding(padding)) {
            ListItem(
                headlineContent = { Text("Cues") },
                supportingContent = { Text("Hermes says short cues by ear: heard you, working, done, switching bot, needs a yes or no, no signal.") },
                trailingContent = { Switch(checked = cues, onCheckedChange = settings::setCuesEnabled) },
            )
        }
    }
}
