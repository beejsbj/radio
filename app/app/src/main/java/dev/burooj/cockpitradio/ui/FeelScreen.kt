package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.R
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.feel.FeelChoice
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSection
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.feel.FeelSlider
import dev.burooj.cockpitradio.feel.FeelSwitch
import dev.burooj.cockpitradio.settings.RadioSettings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

/**
 * The Feel page (T-214; spec user story 64): the switches calls run with, drawn from
 * [FeelPage.sections]. A change is kept at once and applies from the next call.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FeelScreen(
    settings: FeelSettings,
    onChange: ((FeelSettings) -> FeelSettings) -> Unit,
    onBack: () -> Unit,
    sections: List<FeelSection> = FeelPage.sections,
    /** The "Your voice" section (T-216), drawn first; tests leave it out. */
    voice: (@Composable () -> Unit)? = null,
    /** The "Cues" switch (T-219), drawn after the voice section; tests leave it out. */
    cues: (@Composable () -> Unit)? = null,
) {
    Scaffold(topBar = {
        // Matches the app shell (T-269 wave 2): Material 3 Expressive's flexible bar, the back arrow.
        MediumFlexibleTopAppBar(
            title = { Text("Feel") },
            subtitle = { Text("How calls sound and take turns") },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back") }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
    }) { padding ->
        // A plain scrolling column: the page is short, and every switch stays composed.
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            run {
                Text(
                    "Try arrangements, then say how calls felt: tap after a call, or say \"Radio, that felt off\" during one. Changes apply from the next call.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            voice?.let {
                Text("Your voice", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                it()
                HorizontalDivider()
            }
            cues?.let {
                Text("Cues", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                it()
                HorizontalDivider()
            }
            for (section in sections) {
                Text(section.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
                for (switch in section.switches.filter { it.shown(settings) }) {
                    FeelSwitchRow(switch, settings, onChange)
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun FeelSwitchRow(switch: FeelSwitch, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text(switch.title, style = MaterialTheme.typography.titleSmall)
        Text(switch.help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        when (switch) {
            is FeelChoice<*> -> Choice(switch, settings, onChange)
            is FeelSlider -> Pause(switch, settings, onChange)
        }
    }
}

@Composable
private fun <T> Choice(choice: FeelChoice<T>, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    val selected = choice.read(settings)
    Column(Modifier.selectableGroup()) {
        for ((value, label) in choice.options) {
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = value == selected, role = Role.RadioButton, onClick = {
                        onChange { choice.write(it, value) }
                    })
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = value == selected, onClick = null)
                Text(label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun Pause(slider: FeelSlider, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    // Drawn from the drag while it moves; kept when the drag ends, so one drag is one change.
    var dragging by remember(settings) { mutableFloatStateOf(slider.read(settings).toFloat()) }
    val steps = ((slider.rangeMs.last - slider.rangeMs.first) / slider.stepMs - 1).toInt()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Slider(
            value = dragging,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                val ms = (Math.round(dragging / slider.stepMs) * slider.stepMs).coerceIn(slider.rangeMs)
                onChange { slider.write(it, ms) }
            },
            valueRange = slider.rangeMs.first.toFloat()..slider.rangeMs.last.toFloat(),
            steps = steps,
            modifier = Modifier.weight(1f),
        )
        Text(String.format(Locale.ROOT, "%.1f s", dragging / 1000f))
    }
}

/**
 * The tap after a call (T-214; spec user story 65): how did the call with [botName] feel? The
 * answer goes to the backend's feedback intake with the call's settings.
 */
@Composable
fun FeltPrompt(botName: String, onFelt: (good: Boolean) -> Unit, onDismiss: () -> Unit, onOpenFeel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("How did the call with $botName feel?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Your tap is kept on bjslab with this call's Feel settings, for tuning.",
                    style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { onFelt(true) }) { Text("Felt good") }
                    OutlinedButton(onClick = { onFelt(false) }) { Text("Felt off") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
        dismissButton = { TextButton(onClick = onOpenFeel) { Text("Feel settings") } },
    )
}

/**
 * The switch for Hermes's cues (T-219): off until Burooj turns it on, kept in [RadioSettings] and applied
 * to a call already running.
 */
@Composable
fun CuesSwitch(settings: RadioSettings) {
    val on by settings.cuesEnabled.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Spoken cues", style = MaterialTheme.typography.titleSmall)
            Text(
                "Experimental: short spoken cues (heard you, working, done, switching to a bot, needs a yes or no, no signal). " +
                    "They may talk over you on speaker.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = settings::setCuesEnabled, modifier = Modifier.padding(start = 12.dp))
    }
}
