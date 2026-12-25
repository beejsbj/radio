@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.ssh

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import dev.burooj.cockpitradio.adb.R as AdbR

@HiltViewModel
class SshSettingsViewModel
    @Inject
    constructor(
        private val ssh: SshControl,
    ) : ViewModel() {
        val status: StateFlow<SshStatus> = ssh.status

        /** Why the last key or port was not accepted. */
        private val mutableProblem = MutableStateFlow<String?>(null)
        val problem: StateFlow<String?> = mutableProblem.asStateFlow()

        fun refresh() {
            viewModelScope.launch { ssh.refresh() }
        }

        /** [onDone] is called only when the change was made. */
        fun change(
            change: SshChange,
            onDone: () -> Unit = {},
        ) {
            viewModelScope.launch {
                mutableProblem.value =
                    try {
                        ssh.change(change)
                        onDone()
                        null
                    } catch (e: IllegalArgumentException) {
                        e.message
                    } catch (e: IOException) {
                        "SSH was not changed: ${e.message}"
                    }
            }
        }
    }

@Composable
fun RadioSshSection(viewModel: SshSettingsViewModel = hiltViewModel()) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refresh() }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(AdbR.string.radio_ssh_title), style = MaterialTheme.typography.titleMedium)
        SshSwitch(status) { viewModel.change(SshChange(enabled = it)) }
        if (status.enabled) SshState(status)
        (problem ?: status.error)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        status.keys.forEach { key -> SshKeyRow(key) { viewModel.change(SshChange(removeKey = key.fingerprint)) } }
        InputRow(AdbR.string.radio_ssh_key_input, AdbR.string.radio_ssh_key_add) { text, onDone ->
            viewModel.change(SshChange(addKey = text), onDone)
        }
        InputRow(
            AdbR.string.radio_ssh_port,
            AdbR.string.radio_ssh_port_save,
            initial = status.port.toString(),
            keyboardType = KeyboardType.Number,
        ) { text, onDone ->
            // What is no number is no port either, and is refused as one.
            viewModel.change(SshChange(port = text.trim().toIntOrNull() ?: 0), onDone)
        }
    }
}

@Composable
private fun SshSwitch(
    status: SshStatus,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .toggleable(value = status.enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(AdbR.string.radio_ssh_switch), style = MaterialTheme.typography.bodyLarge)
            Note(stringResource(AdbR.string.radio_ssh_description))
        }
        Switch(
            checked = status.enabled,
            onCheckedChange = null,
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
    }
}

@Composable
private fun SshState(status: SshStatus) {
    val address = status.listeningOn
    when {
        status.keys.isEmpty() -> Note(stringResource(AdbR.string.radio_ssh_needs_key))
        address != null -> Note(stringResource(AdbR.string.radio_ssh_listening, address))
        status.error == null -> Note(stringResource(AdbR.string.radio_ssh_waits_for_server))
    }
    status.hostKeyFingerprint?.let { Note(stringResource(AdbR.string.radio_ssh_host_key, it)) }
    if (!status.reachesFiles) Note(stringResource(AdbR.string.radio_ssh_no_files))
}

@Composable
private fun SshKeyRow(
    key: AuthorizedSshKey,
    onRemove: () -> Unit,
) {
    val name = key.name.ifEmpty { key.type }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            Note(key.fingerprint)
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Default.Delete, contentDescription = stringResource(AdbR.string.radio_ssh_key_remove, name))
        }
    }
}

@Composable
private fun InputRow(
    label: Int,
    action: Int,
    initial: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    onSubmit: (text: String, onDone: () -> Unit) -> Unit,
) {
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(stringResource(label)) },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Button(
            // What was refused stays, to be corrected.
            onClick = { onSubmit(text) { text = initial } },
            enabled = text.isNotBlank() && text != initial,
        ) { Text(stringResource(action)) }
    }
}

@Composable
private fun Note(text: String) =
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
