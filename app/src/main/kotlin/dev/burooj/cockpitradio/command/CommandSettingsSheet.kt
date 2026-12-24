@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.command

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class CommandSettingsViewModel
    @Inject
    constructor(
        val settings: CommandSettings,
        val providers: ProviderChain,
    ) : ViewModel()

/** Collapsible Command model & privacy card placed at the top of Radio's Settings view. */
@Composable
fun CommandSettingsCard(
    modifier: Modifier = Modifier,
    viewModel: CommandSettingsViewModel = hiltViewModel(),
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val active by viewModel.providers.activeModel.collectAsStateWithLifecycle()

    Surface(
        onClick = { expanded = !expanded },
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Command mode models",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Using: $active",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = if (expanded) "Hide" else "Configure",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (expanded) {
                CommandSettingsSection(
                    settings = viewModel.settings,
                    providers = viewModel.providers,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/**
 * Simple settings panel for Command mode:
 * - Shows active decision model name
 * - Toggle to keep all screen text off hosted models
 * - Bluetooth headphones may be told from speakers
 * - Per-provider switches to turn providers off one at a time
 */
@Composable
fun CommandSettingsSection(
    settings: CommandSettings,
    providers: ProviderChain,
    modifier: Modifier = Modifier,
) {
    val cfg by settings.config.collectAsStateWithLifecycle()
    val statuses by providers.statuses.collectAsStateWithLifecycle()
    val active by providers.activeModel.collectAsStateWithLifecycle()

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Decision model: $active",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Keep screen text off hosted models",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Only local Mac and phone rules read the screen",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = cfg.keepScreenTextOffHosted,
                onCheckedChange = {
                    settings.setKeepScreenTextOffHosted(it)
                    providers.refreshFromConfig()
                },
            )
        }

        BluetoothHeadphonesRow()

        HorizontalDivider()

        Text(
            text = "Providers (tried in order)",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        statuses.forEach { st ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = st.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    val subtitle =
                        buildString {
                            append(st.health.name.lowercase().replace('_', ' '))
                            if (!st.reason.isNullOrBlank()) append(" · ${st.reason}")
                            if (st.trainsOnInput) append(" · words only")
                        }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = st.id in cfg.enabledProviders,
                    onCheckedChange = { enabled ->
                        settings.setProviderEnabled(st.id, enabled)
                        providers.refreshFromConfig()
                    },
                )
            }
        }
    }
}

@Composable
private fun BluetoothHeadphonesRow() {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(AndroidHeadsetMonitor.mayAskBluetooth(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = "Read messages aloud in Bluetooth headphones",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text =
                    if (allowed) {
                        "Allowed. Never on a speaker or in a car"
                    } else {
                        "Radio must see what kind of device is connected, so it never reads them on a speaker or in a car"
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!allowed) TextButton(onClick = { ask.launch(Manifest.permission.BLUETOOTH_CONNECT) }) { Text("Allow") }
    }
}
