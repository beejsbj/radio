@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.danielealbano.androidremotecontrolmcp.R
import dev.burooj.cockpitradio.wake.WakeService
import dev.burooj.cockpitradio.wake.WakeSettingsCard

/**
 * Opens directly to [RadioHomeScreen]. The base app's Server, Settings and About tabs
 * live behind the Settings button, with a back strip returning to Radio.
 */
@Composable
fun RadioRoot(settingsContent: @Composable () -> Unit) {
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showNames by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    // Android lets listening begin only while Radio is on screen.
    LifecycleResumeEffect(Unit) {
        WakeService.start(context)
        onPauseOrDispose {}
    }

    if (showSettings) {
        BackHandler { if (showNames) showNames = false else showSettings = false }
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) { showSettings = false }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.navigate_back),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.radio_back_to_radio),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            WakeSettingsCard(
                expanded = showNames,
                onExpand = { showNames = it },
                modifier = if (showNames) Modifier.weight(1f) else Modifier,
            )
            if (!showNames) {
                HisVoiceCard()
                settingsContent()
            }
        }
    } else {
        RadioHomeScreen(onOpenSettings = { showSettings = true })
    }
}
