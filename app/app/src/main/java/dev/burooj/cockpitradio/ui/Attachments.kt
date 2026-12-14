package dev.burooj.cockpitradio.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.attachments.AttachmentPolicy
import dev.burooj.cockpitradio.attachments.StagedAttachment
import dev.burooj.cockpitradio.conversation.MessageAttachment
import androidx.compose.foundation.clickable

/**
 * How the screen draws an image attachment (T-223). The conversation screen supplies the one that reads the phone's
 * copy or asks the backend; without one (previews, screenshot tests) an image is drawn as its name.
 */
val LocalAttachmentImages = compositionLocalOf<suspend (MessageAttachment) -> ImageBitmap?> { { null } }

/** The attachments of one message, above its words: a picture for an image, a name and size for a file. */
@Composable
fun AttachmentTiles(attachments: List<MessageAttachment>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
        attachments.forEach { attachment ->
            if (attachment.isImage) ImageTile(attachment) else FileChip(attachment.name, attachment.size)
        }
    }
}

@Composable
private fun ImageTile(attachment: MessageAttachment) {
    val load = LocalAttachmentImages.current
    // null until loaded; and null after if the file is no longer anywhere (the backend expired it).
    var loaded by remember(attachment.key, attachment.name) { mutableStateOf(false) }
    val image by produceState<ImageBitmap?>(null, attachment.key, attachment.localPath, attachment.remoteId) {
        value = load(attachment)
        loaded = true
    }
    val bitmap = image
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = "Photo: ${attachment.name}",
            contentScale = ContentScale.Fit,
            modifier = Modifier.widthIn(max = 260.dp).heightIn(max = 260.dp)
                .semantics { contentDescription = "Photo: ${attachment.name}" },
            alignment = Alignment.CenterEnd,
        )
    } else {
        FileChip(attachment.name, attachment.size, note = if (loaded) "not kept any more" else null)
    }
}

/** A file, or a photo that can't be drawn: its name and size on a small card. */
@Composable
fun FileChip(name: String, size: Long, note: String? = null, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.widthIn(max = 260.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(AttachmentPolicy.size(size), note).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * What Burooj has attached but not yet sent: a preview of each (a picture for a photo, a name for a file) with a
 * button to take it out, and the reason a file was left out, if one was.
 */
@Composable
fun DraftPreviews(
    attachments: List<StagedAttachment>,
    notice: String?,
    onRemove: (path: String) -> Unit,
    onDismissNotice: () -> Unit,
) {
    if (attachments.isEmpty() && notice == null) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        if (notice != null) {
            Text(
                notice,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).clickable(onClick = onDismissNotice),
            )
        }
        if (attachments.isNotEmpty()) {
            LazyRow(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(attachments, key = { it.path }) { staged ->
                    DraftPreview(staged, onRemove = { onRemove(staged.path) })
                }
            }
        }
    }
}

@Composable
private fun DraftPreview(staged: StagedAttachment, onRemove: () -> Unit) {
    val load = LocalAttachmentImages.current
    val image by produceState<ImageBitmap?>(null, staged.path) {
        value = if (staged.isImage) {
            load(MessageAttachment(staged.name, staged.type, staged.size, localPath = staged.path, key = staged.path))
        } else {
            null
        }
    }
    Box(Modifier.size(width = if (staged.isImage) 72.dp else 140.dp, height = 72.dp)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.matchParentSize(),
        ) {
            val bitmap = image
            if (bitmap != null) {
                Image(bitmap, contentDescription = "Photo to send: ${staged.name}", contentScale = ContentScale.Crop)
            } else {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.Center) {
                    Text(staged.name, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(AttachmentPolicy.size(staged.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier.align(Alignment.TopEnd).size(28.dp)
                .semantics { contentDescription = "Remove ${staged.name}" },
        ) {
            Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = null, modifier = Modifier.padding(4.dp).size(16.dp))
            }
        }
    }
}

/** The attach button and what it offers: a photo from the picker, a camera shot, a file. */
@Composable
fun AttachButton(onPickPhoto: () -> Unit, onTakePhoto: () -> Unit, onPickFile: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = "Attach" }) {
            Icon(painterResource(R.drawable.ic_attach), contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Photo") }, onClick = { open = false; onPickPhoto() })
            DropdownMenuItem(text = { Text("Camera") }, onClick = { open = false; onTakePhoto() })
            DropdownMenuItem(text = { Text("File") }, onClick = { open = false; onPickFile() })
        }
    }
}
