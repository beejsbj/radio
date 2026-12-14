package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.update.UpdateState

/** What the update banner can ask for. */
class UpdateActions(
    /** The installed build's name, e.g. `0.1.238+4ea73ca`. */
    val installedVersion: String,
    val onCheck: () -> Unit,
    val onInstall: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onDismiss: () -> Unit,
    val onCancel: () -> Unit = {},
    val onShowConfirmation: () -> Unit = {},
)

/**
 * The updater's one place on screen: it says what is happening in words, and offers the one thing
 * to do next. Nothing is drawn while the updater has nothing to say.
 */
@Composable
fun UpdateBanner(state: UpdateState, actions: UpdateActions, modifier: Modifier = Modifier) {
    val content = bannerContent(state, actions) ?: return
    Card(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(content.title, style = MaterialTheme.typography.titleMedium)
            content.body?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            content.progress?.let { fraction ->
                if (fraction >= 0f) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (content.primary != null || content.secondary != null || content.dismissable) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    content.primary?.let { (label, act) -> Button(onClick = act) { Text(label) } }
                    content.secondary?.let { (label, act) -> TextButton(onClick = act) { Text(label) } }
                    if (content.dismissable) TextButton(onClick = actions.onDismiss) { Text("Dismiss") }
                }
            }
        }
    }
}

internal class BannerContent(
    val title: String,
    val body: String? = null,
    /** 0..1, or negative for "no idea how far"; null for no bar. */
    val progress: Float? = null,
    val primary: Pair<String, () -> Unit>? = null,
    val secondary: Pair<String, () -> Unit>? = null,
    val dismissable: Boolean = false,
)

internal fun bannerContent(state: UpdateState, actions: UpdateActions): BannerContent? = when (state) {
    UpdateState.Idle -> null
    UpdateState.Checking -> BannerContent("Checking for updates…", progress = -1f)
    is UpdateState.UpToDate -> BannerContent(
        if (state.nothingPublished) "No update has been published yet" else "Radio is up to date",
        body = "You have ${state.versionName}.",
        dismissable = true,
    )
    is UpdateState.Available -> BannerContent(
        "Update available (${state.build.shortSha})",
        body = listOf(state.build.summary, "${megabytes(state.build.size)} MB").filter { it.isNotBlank() }.joinToString(" · "),
        primary = "Update now" to actions.onInstall,
        dismissable = true,
    )
    is UpdateState.NeedsPermission -> BannerContent(
        "Allow Radio to install updates",
        body = "Android asks you once. In Settings, switch on \"Allow from this source\" for Radio, then come back: the update (${state.build.shortSha}) carries on by itself.",
        primary = "Open settings" to actions.onOpenSettings,
        dismissable = true,
    )
    is UpdateState.Downloading -> BannerContent(
        "Downloading update (${state.build.shortSha})",
        body = "${megabytes(state.bytes)} of ${megabytes(state.build.size)} MB",
        progress = if (state.build.size > 0) (state.bytes.toFloat() / state.build.size).coerceIn(0f, 1f) else -1f,
        secondary = "Cancel update" to actions.onCancel,
    )
    is UpdateState.Installing -> if (state.needsConfirmation) {
        BannerContent(
            "Confirm the update",
            body = "Android is asking you to confirm. Tap Update on the screen that opened (or show it again if it went away). Radio closes while it installs; open it again afterwards." +
                scanHint(state.playProtectHint),
            progress = -1f,
            primary = "Show the confirmation" to actions.onShowConfirmation,
            secondary = "Cancel update" to actions.onCancel,
        )
    } else {
        BannerContent(
            "Installing update (${state.build.shortSha})",
            body = "Downloaded and checked. Radio closes while Android installs it; open it again afterwards." + scanHint(state.playProtectHint),
            progress = -1f,
        )
    }
    is UpdateState.WaitingForCall -> BannerContent(
        "Update ready (${state.build.shortSha})",
        body = "It installs when your call ends: installing closes Radio, and that would end the call.",
        progress = -1f,
        secondary = "Cancel update" to actions.onCancel,
    )
    is UpdateState.Failed -> BannerContent(
        "The update didn't happen",
        body = state.failure.message,
        primary = (if (state.build != null) "Try again" to actions.onInstall else "Check again" to actions.onCheck),
        dismissable = true,
    )
    is UpdateState.Updated -> BannerContent("Radio updated", body = "Now on ${state.versionName}.", dismissable = true)
}

/** The Play Protect step, said once, on the first install: Google may show its own scan screen in place of Android's prompt. */
private fun scanHint(show: Boolean) = if (show) " Android may ask to scan the app. Choose Install without scanning." else ""

private fun megabytes(bytes: Long): String = "%.1f".format(bytes / 1_048_576.0)
