@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.adb

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RadioAdbSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val manager = remember(context) { AdbRuntime.getManager(context) }
    val status by manager.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(manager) {
        manager.refreshStatus()
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.radio_adb_section_title),
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            status.availability.unavailableMessage(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            buildString {
                append("Paired: ${if (status.paired) "yes" else "no"}")
                status.connectPort?.let { append(" · Port: $it") }
                status.fixedTcpPort?.let { append(" · Fixed TCP: $it") }
                append(" · Boot auto-enable: ${if (status.writeSecureSettingsGranted) "granted" else "not granted"}")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Spacer(Modifier.height(4.dp))
            Text(
                "Last error: $err",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (status.pairingActive) {
                OutlinedButton(onClick = { AdbPairingService.stop(context) }) {
                    Text(stringResource(R.string.radio_adb_action_stop_pairing))
                }
            } else {
                Button(onClick = { AdbPairingService.start(context) }) {
                    Text(stringResource(R.string.radio_adb_action_pair))
                }
            }
            OutlinedButton(onClick = { scope.launch { manager.refreshStatus(forceRestartDiscovery = true) } }) {
                Text(stringResource(R.string.radio_adb_action_refresh))
            }
            if (status.availability.isReady && status.fixedTcpPort == null) {
                OutlinedButton(onClick = { scope.launch { manager.switchToFixedTcpPort() } }) {
                    Text(stringResource(R.string.radio_adb_action_tcpip))
                }
            }
            if (status.paired) {
                OutlinedButton(onClick = { scope.launch { manager.clearKeyAndState() } }) {
                    Text(stringResource(R.string.radio_adb_action_clear_key))
                }
            }
        }
        if (status.availability.isReady && status.fixedTcpPort == null) {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.radio_adb_tcpip_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
