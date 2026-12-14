package dev.burooj.cockpitradio.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.burooj.cockpitradio.voice.Enrolment
import dev.burooj.cockpitradio.voice.OwnVoiceEnrolment
import dev.burooj.cockpitradio.voice.OwnVoiceEnrolment.Step
import dev.burooj.cockpitradio.voice.OwnVoiceStore
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The Feel page's "Your voice" section (T-216): enrol Burooj's voice for the own-voice gate, enrol
 * again, or remove it. Only the print is kept, on the phone; the reading is never stored.
 */
@Composable
fun OwnVoiceSection() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val enrolment = remember { OwnVoiceEnrolment(context, scope) }
    val step by enrolment.step.collectAsStateWithLifecycle()
    val stored by enrolment.stored.collectAsStateWithLifecycle()
    // Leaving the page stops a reading in progress; nothing of it is kept.
    DisposableEffect(enrolment) { onDispose { enrolment.cancel() } }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enrolment.record()
    }
    fun record() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) enrolment.record()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            when (val s = stored) {
                OwnVoiceStore.State.None ->
                    "Not enrolled. Hands-free calls send whatever the microphone hears, other voices included."
                is OwnVoiceStore.State.Enrolled ->
                    "Enrolled ${DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault()).format(Date(s.profile.enrolledAt))}. " +
                        "In hands-free calls only your own voice is sent, and after a quiet spell a bot's name opens the conversation again."
                is OwnVoiceStore.State.Stale ->
                    "Radio's voice model has changed since you enrolled, so your voice isn't checked. Enrol again."
                OwnVoiceStore.State.Damaged ->
                    "Voice print damaged, enrol again. Until you do, your voice isn't checked."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (val s = step) {
            Step.Idle -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = enrolment::start) {
                    Text(if (stored == OwnVoiceStore.State.None) "Enrol my voice" else "Enrol again")
                }
                if (stored != OwnVoiceStore.State.None) OutlinedButton(onClick = enrolment::remove) { Text("Remove my voice") }
            }
            is Step.AskDownload -> {
                Text("Enrolling needs Radio's voice model, about ${s.megabytes} MB, and you're on " +
                    (if (s.mobile) "mobile data." else "a metered network.") + " Download it now?")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = enrolment::allowDownload) { Text("Download") }
                    TextButton(onClick = enrolment::cancel) { Text("Later, on Wi-Fi") }
                }
            }
            is Step.Downloading -> {
                Text("Getting the voice model… ${s.percent}%")
                LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            Step.ReadyToRecord -> {
                Text("Somewhere quiet, on your own, read this aloud at your usual pace:", style = MaterialTheme.typography.bodyMedium)
                Text(Enrolment.PASSAGE, style = MaterialTheme.typography.bodyLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = ::record) { Text("Start reading") }
                    TextButton(onClick = enrolment::cancel) { Text("Cancel") }
                }
            }
            is Step.Recording -> {
                Text(Enrolment.PASSAGE, style = MaterialTheme.typography.bodyLarge)
                Text(String.format(Locale.ROOT, "Listening… %.0f s (stops by itself at %d s)", s.seconds, Enrolment.MAX_SAMPLES / 16_000),
                    style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { ((s.levelDb + 60f) / 60f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Button(onClick = enrolment::stop) { Text("Done") }
            }
            Step.Working -> Text("Learning your voice…")
            is Step.Failed -> {
                Text(s.message, color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = enrolment::start) { Text("Try again") }
                    TextButton(onClick = enrolment::cancel) { Text("Cancel") }
                }
            }
        }
    }
}
