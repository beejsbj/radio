package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.BoundsData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData

private const val OVERLAY = "ACCESSIBILITY_OVERLAY"

/**
 * What a tap would land on. Two are equal when it is the same thing in the same place, with the same words in the text
 * fields around it, so a message that changed after the yes doesn't get sent.
 */
internal data class ScreenTarget(
    val windowId: Int,
    val packageName: String?,
    val windowTitle: String?,
    val nodeId: String,
    val bounds: BoundsData,
    val labels: List<String>,
    val resourceName: String?,
    val isButton: Boolean,
    val typed: List<String>,
) {
    /** The risky label, or the resource name when an icon has no label at all. */
    fun risk(): String? =
        labels.firstOrNull { RiskyWords.inLabel(it, isButton) }
            ?: resourceName?.takeIf { labels.isEmpty() && RiskyWords.inName(it) }

    companion object {
        /** The target at a point: in the topmost window that has something there, the thing drawn last. */
        fun at(
            windows: List<WindowData>,
            x: Float,
            y: Float,
        ): ScreenTarget? =
            windows
                .filter { it.windowType != OVERLAY }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { window ->
                    val under = window.tree.all().filter { it.visible && it.bounds.contains(x, y) }
                    val hit = under.lastOrNull { it.takesTouch() } ?: under.lastOrNull { it.ownLabels().isNotEmpty() }
                    hit?.let { of(window, listOf(it)) }
                }

        /** The target of a node tool: the node, and the button it belongs to. */
        fun ofNode(
            windows: List<WindowData>,
            nodeId: String,
        ): ScreenTarget? = windows.firstNotNullOfOrNull { window -> window.tree.pathTo(nodeId)?.let { of(window, it) } }

        private fun of(
            window: WindowData,
            path: List<AccessibilityNodeData>,
        ): ScreenTarget {
            val node = path.last()
            val button = path.lastOrNull { it.takesTouch() } ?: node
            return ScreenTarget(
                windowId = window.windowId,
                packageName = window.packageName,
                windowTitle = window.title,
                nodeId = node.id,
                bounds = node.bounds,
                labels = if (button.editable) emptyList() else (button.labels() + node.labels()).distinct(),
                resourceName = button.resourceId?.substringAfterLast('/')?.takeUnless { button.editable },
                isButton = button.className?.endsWith("Button") == true,
                typed =
                    window.tree
                        .all()
                        .filter { it.editable && !it.isPassword }
                        .mapNotNull { field -> field.text.takeIf { it != field.hintText } },
            )
        }

        private fun AccessibilityNodeData.takesTouch() = clickable || longClickable || editable

        private fun AccessibilityNodeData.ownLabels() = listOfNotNull(text, contentDescription).filter { it.isNotBlank() }

        /** Its own words, or else those inside it read as one, so a chat row starts with the name and not the message. */
        private fun AccessibilityNodeData.labels(): List<String> =
            ownLabels().ifEmpty {
                listOf(children.flatMap { it.all() }.mapNotNull { it.ownLabels().firstOrNull() }.joinToString(" "))
                    .filter { it.isNotEmpty() }
            }

        private fun AccessibilityNodeData.all(): List<AccessibilityNodeData> = listOf(this) + children.flatMap { it.all() }

        private fun AccessibilityNodeData.pathTo(nodeId: String): List<AccessibilityNodeData>? =
            if (id == nodeId) {
                listOf(this)
            } else {
                children.firstNotNullOfOrNull { it.pathTo(nodeId) }?.let { listOf(this) + it }
            }

        private fun BoundsData.contains(
            x: Float,
            y: Float,
        ) = x >= left && x < right && y >= top && y < bottom
    }
}
