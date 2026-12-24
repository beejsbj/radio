@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.wake

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class WakeSettingsViewModel
    @Inject
    constructor(
        val settings: WakeSettings,
    ) : ViewModel()

private fun WakeWhen.label() =
    when (this) {
        WakeWhen.HEADSET -> "With a headset or in the car"
        WakeWhen.ALWAYS -> "Always"
        WakeWhen.OFF -> "Off"
    }

/** When Radio listens for its name, and which names. At the top of Settings; [expanded], it takes the whole page. */
@Composable
fun WakeSettingsCard(
    expanded: Boolean,
    onExpand: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: WakeSettingsViewModel = hiltViewModel(),
) {
    val settings = viewModel.settings
    val context = LocalContext.current
    val whenToListen by settings.whenToListen.collectAsStateWithLifecycle()
    val added by settings.added.collectAsStateWithLifecycle()
    val askPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { WakeService.start(context) }

    fun choose(value: WakeWhen) {
        settings.setWhen(value)
        if (value == WakeWhen.OFF) return
        val needed =
            buildList {
                if (!WakeService.micAllowed(context)) add(Manifest.permission.RECORD_AUDIO)
                if (!WakeService.notificationsAllowed(context) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        if (needed.isEmpty()) WakeService.start(context) else askPermission.launch(needed.toTypedArray())
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = modifier.fillMaxWidth()) {
        Column(
            if (expanded) {
                // Room for the keyboard, so "Add" stays in reach.
                Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    .verticalScroll(rememberScrollState())
            } else {
                Modifier
            },
        ) {
            Surface(onClick = { onExpand(!expanded) }, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("“Hey Radio”", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = whenToListen.label(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = if (expanded) "Hide" else "Change",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (expanded) {
                Column(Modifier.selectableGroup()) {
                    WakeWhen.entries.forEach { value ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(selected = value == whenToListen, role = Role.RadioButton) { choose(value) }
                                    .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = value == whenToListen, onClick = null)
                            Text(value.label())
                        }
                    }
                }
                if (whenToListen != WakeWhen.OFF && !WakeService.notificationsAllowed(context)) {
                    Text(
                        text = "Radio's notifications are blocked. It only listens while it can show that it does.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                Names(added, onAdd = settings::add, onRemove = settings::remove)
                TextButton(
                    onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } },
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) {
                    Text("Make Radio the phone's assistant, so it listens again after a restart")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun Names(
    added: List<WakeName>,
    onAdd: (WakeName) -> Unit,
    onRemove: (WakeName) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var heardAs by rememberSaveable { mutableStateOf("") }
    val usable = WakeSpelling.clean(name).isNotEmpty()

    fun add() {
        if (!usable) return
        val known = WakeSettings.named(name.trim())
        val typed = heardAs.split(',').map { it.trim() }.filter { WakeSpelling.clean(it).isNotEmpty() }
        onAdd(known.copy(heardAs = (known.heardAs + typed).distinct()))
        name = ""
        heardAs = ""
    }

    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "It answers to " + WakeSettings.BUILT_IN.joinToString { it.name } + ", and to each bot's name.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        added.forEach { entry ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(entry.name)
                    if (entry.heardAs.isNotEmpty()) {
                        Text("or " + entry.heardAs.joinToString(), style = MaterialTheme.typography.bodySmall)
                    }
                }
                TextButton(onClick = { onRemove(entry) }) { Text("Remove") }
            }
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Another name") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { add() }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = heardAs,
            onValueChange = { heardAs = it },
            label = { Text("Or sounds like (if misheard)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { add() }),
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(enabled = usable, onClick = ::add) { Text("Add") }
    }
}
