@file:Suppress("FunctionNaming")

package dev.burooj.cockpitradio.home

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.burooj.cockpitradio.voice.HisVoice
import dev.burooj.cockpitradio.voice.VoiceEnrolment
import dev.burooj.cockpitradio.voice.VoiceEnrolment.Step
import dev.burooj.cockpitradio.voice.VoicePrintSource
import dev.burooj.cockpitradio.wake.WakeService
import javax.inject.Inject

@HiltViewModel
class HisVoiceViewModel
    @Inject
    constructor(
        val hisVoice: HisVoice,
        source: VoicePrintSource,
    ) : ViewModel() {
        val enrolment = VoiceEnrolment(hisVoice, source, viewModelScope)
    }

/** Whether Radio answers anybody or only him, and teaching it his voice. In Settings, under the names. */
@Composable
fun HisVoiceCard(viewModel: HisVoiceViewModel = hiltViewModel()) {
    val known by viewModel.hisVoice.known.collectAsStateWithLifecycle()
    val step by viewModel.enrolment.step.collectAsStateWithLifecycle()
    val enrolment = viewModel.enrolment
    val context = LocalContext.current
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) enrolment.begin() }
    DisposableEffect(Unit) { onDispose { enrolment.cancel() } }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Your voice", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (known) "Only you" else "Answers anybody",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (step is Step.Idle || step is Step.Failed) {
                    if (known) TextButton(onClick = viewModel.hisVoice::forget) { Text("Forget") }
                    TextButton(
                        onClick = {
                            if (WakeService.micAllowed(context)) enrolment.begin() else askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                        },
                    ) { Text(if (known) "Teach again" else "Teach it") }
                } else {
                    TextButton(onClick = enrolment::cancel) { Text("Cancel") }
                }
            }
            Progress(step, onAllow = { enrolment.begin(allowMetered = true) })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun Progress(
    step: Step,
    onAllow: () -> Unit,
) {
    if (step is Step.Idle) return
    Column(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (step) {
            Step.Idle -> {
                Unit
            }

            is Step.AskDownload -> {
                Text("This needs a ${step.megabytes} MB download, and you aren't on Wi-Fi.")
                TextButton(onClick = onAllow) { Text("Download anyway") }
            }

            is Step.Downloading -> {
                Text("Getting ready: ${step.percent}%")
                LinearProgressIndicator(progress = { step.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }

            is Step.Reading -> {
                Text("Read this aloud, at your usual distance from the phone:", style = MaterialTheme.typography.bodySmall)
                Text(VoiceEnrolment.PASSAGE, style = MaterialTheme.typography.bodyLarge)
                LinearProgressIndicator(progress = { step.done }, modifier = Modifier.fillMaxWidth())
            }

            Step.Working -> {
                Text("Learning your voice")
            }

            is Step.Failed -> {
                Text(step.message, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
