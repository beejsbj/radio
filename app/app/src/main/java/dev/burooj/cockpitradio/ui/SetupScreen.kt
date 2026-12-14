package dev.burooj.cockpitradio.ui

import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.push.NTFY_SERVER
import dev.burooj.cockpitradio.push.SetupActions
import dev.burooj.cockpitradio.push.SetupState

/**
 * Setting the phone up so a bot's reply reaches Burooj with Radio closed (T-221): the permission to
 * notify, the push service (the ntfy app), and the two battery settings that decide whether Radio
 * and the ntfy app are allowed to keep running in the background: Android's battery setting and
 * Samsung's "Never sleeping apps". Each step says whether it is done and opens the screen that
 * does it.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetupScreen(state: SetupState, actions: SetupActions) {
    Scaffold(topBar = {
        // Matches the app shell (T-269 wave 2): Material 3 Expressive's flexible bar.
        MediumFlexibleTopAppBar(
            title = { Text("Notifications") },
            subtitle = { Text("Replies when Radio is closed") },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Text(
                "So a bot's reply reaches you when Radio is closed, Radio needs the ntfy app to listen for it, " +
                    "and the phone has to let both run in the background.",
                style = MaterialTheme.typography.bodyMedium,
            )

            Step("1. Allow notifications", done = state.notificationsAllowed) {
                Text("Radio shows each reply with the bot's face, and a box to answer from the notification.")
                if (!state.notificationsAllowed) Button(onClick = actions::allowNotifications) { Text("Allow notifications") }
            }

            Step("2. Choose the ntfy app to deliver replies", done = state.registered) {
                if (!state.ntfyInstalled) {
                    Text("The ntfy app isn't installed. Install it from F-Droid or Google Play, then come back.")
                } else {
                    Text("In the ntfy app, open Settings and set Default server to $NTFY_SERVER, then choose it here.")
                    Button(onClick = actions::useNtfy) { Text(if (state.distributor == null) "Use ntfy" else "Register again") }
                    Text(
                        when {
                            state.registered -> "Registered: the backend knows where to send replies."
                            state.hasEndpoint -> "ntfy made an address; waiting for the backend to accept it."
                            state.distributor != null -> "Waiting for ntfy to make an address."
                            else -> "Not registered yet."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }

            Step("3. Let Radio run in the background", done = null) {
                Text("Set Radio's battery to Unrestricted (or not optimised), so the system doesn't hold back what Radio sends.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = actions::openRadioBattery) { Text("Radio: battery") }
                    OutlinedButton(onClick = actions::openRadioApp) { Text("Radio: app settings") }
                }
            }

            Step("4. Let the ntfy app run in the background", done = null) {
                Text("ntfy is what stays connected while Radio is closed, so it needs the same: battery Unrestricted.")
                OutlinedButton(onClick = actions::openNtfyApp, enabled = state.ntfyInstalled) { Text("ntfy: app settings") }
            }

            Step("5. Samsung: Never sleeping apps", done = null) {
                Text("Samsung puts apps it thinks are unused to sleep. Add both Radio and ntfy to Never sleeping apps (Battery > Background usage limits).")
                OutlinedButton(onClick = actions::openNeverSleeping) { Text("Open Never sleeping apps") }
            }

            HorizontalDivider()

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Silent notifications", style = MaterialTheme.typography.titleSmall)
                    Text("No sound or vibration; they still appear.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = state.quiet, onCheckedChange = actions::setQuiet)
            }
            OutlinedButton(onClick = actions::sendTest) { Text("Show a test notification") }
            Button(onClick = actions::done, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        }
    }
}

@Composable
private fun Step(title: String, done: Boolean?, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (done == true) "$title  ✓" else title,
            style = MaterialTheme.typography.titleMedium,
        )
        content()
    }
}
