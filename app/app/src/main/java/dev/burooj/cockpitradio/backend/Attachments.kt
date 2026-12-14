package dev.burooj.cockpitradio.backend

import java.io.File

/** An attachment as the backend names it (T-223): its [id] on the backend, as `GET /bots/{bot}/attachments/{id}` takes it. */
data class AttachmentInfo(val id: String, val name: String, val type: String, val size: Long)

/** A file waiting to go out with a message. [file] is the phone's copy, kept only until the backend has the message. */
data class OutgoingAttachment(val name: String, val type: String, val file: File)
