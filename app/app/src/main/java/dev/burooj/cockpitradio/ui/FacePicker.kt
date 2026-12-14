package dev.burooj.cockpitradio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.face.FACE_LIBRARY
import dev.burooj.cockpitradio.ui.face.FaceKind
import dev.burooj.cockpitradio.ui.face.FaceShape
import dev.burooj.cockpitradio.ui.face.faceShape
import kotlinx.coroutines.launch

/**
 * The face picker (T-269), in a sheet: every face in the library, each in [bot]'s colour, and "Reset to
 * default" once Burooj has picked one. A pick is kept on the phone ([LocalFaceChoices]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FacePickerSheet(bot: Bot, onDismiss: () -> Unit) {
    val faces = LocalFaceChoices.current
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun close() { scope.launch { state.hide() }.invokeOnCompletion { onDismiss() } }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        FacePicker(
            bot,
            selected = faces.shapeFor(bot),
            chosen = faces.isChosen(bot.id),
            onPick = { faces.choose(bot.id, it); close() },
            onReset = { faces.reset(bot.id); close() },
            modifier = Modifier.verticalScroll(rememberScrollState()),
        )
    }
}

/** The picker's content: a title, the faces by kind, and the reset. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FacePicker(bot: Bot, selected: String, chosen: Boolean, onPick: (String) -> Unit, onReset: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
        Text("Face for ${bot.name}", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(
            "To change it again, tap ${bot.name}'s face in your conversation, or long-press ${bot.name} in the list.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for ((kind, title) in listOf(FaceKind.Character to "Characters", FaceKind.Spirit to "Spirits", FaceKind.Basic to "Shapes")) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                // Headings, so TalkBack can jump between the sections.
                modifier = Modifier.padding(top = 20.dp, bottom = 8.dp).semantics { heading() },
            )
            FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FACE_LIBRARY.filter { it.kind == kind }.forEach { FaceOption(bot, it, it.name == selected, onPick) }
            }
        }
        AnimatedVisibility(chosen) {
            Column(Modifier.padding(top = 20.dp)) {
                OutlinedButton(onClick = onReset) { Text("Reset to default") }
                Text(
                    "${bot.name}'s own face is the ${faceShape(defaultFaceShape(bot)).label.lowercase()}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun FaceOption(bot: Bot, shape: FaceShape, selected: Boolean, onPick: (String) -> Unit) {
    Column(
        Modifier
            .width(76.dp)
            .clip(MaterialTheme.shapes.large)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = { onPick(shape.name) })
            .padding(vertical = 10.dp)
            .testTag("face-${shape.name}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BotFace(bot, size = 48, shape = shape.name, decorative = true)
        Text(
            shape.label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
