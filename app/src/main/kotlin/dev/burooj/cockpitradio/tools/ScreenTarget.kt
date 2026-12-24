package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.BoundsData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData
import dev.burooj.cockpitradio.contract.PageBar
import dev.burooj.cockpitradio.contract.TapRow

private const val OVERLAY = "ACCESSIBILITY_OVERLAY"
private const val TOP_BAR = 0.15f

/**
 * What a tap would land on. Two are equal when it is the same thing in the same place, with the same words in the text
 * fields around it, so a message that changed after the yes doesn't get sent.
 *
 * @property bar what the top of the page says. It tells one chat from another when their buttons are in the same place.
 * @property hasTwin something else on the page has the same name.
 */
internal data class ScreenTarget(
    val windowId: Int,
    val packageName: String?,
    val windowTitle: String?,
    val nodeId: String,
    val bounds: BoundsData,
    val row: TapRow,
    val editable: Boolean,
    val typed: List<String>,
    val bar: List<String>,
    val hasTwin: Boolean,
) {
    /** What must not change between the question and the tap. Numbers may be all that tells it from a [twin][hasTwin]. */
    fun steady() = if (hasTwin) this else copy(row = row.steady())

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
            val all = window.tree.all()
            val row = row(button, node)
            val own = button.all()
            return ScreenTarget(
                windowId = window.windowId,
                packageName = window.packageName,
                windowTitle = window.title,
                nodeId = node.id,
                bounds = node.bounds,
                row = row,
                editable = button.editable,
                typed = all.filter { it.editable && !it.isPassword }.mapNotNull { field -> field.text.takeIf { it != field.hintText } },
                bar = bar(window.tree.bounds, all),
                hasTwin = all.any { other -> row.names.firstOrNull() in other.ownLabels() && own.none { it === other } },
            )
        }

        private fun bar(
            window: BoundsData,
            all: List<AccessibilityNodeData>,
        ): List<String> {
            val end = window.top + (window.bottom - window.top) * TOP_BAR
            val there = all.filter { it.visible && !it.editable && !it.isPassword && it.bounds.bottom <= end }
            return PageBar.steady(
                texts = there.mapNotNull { it.text?.ifBlank { null } },
                icons = there.filter { it.text.isNullOrBlank() }.mapNotNull { it.contentDescription?.ifBlank { null } },
            )
        }

        /** The button's own words and those of the thing tapped in it come first, then the lines inside it. */
        private fun row(
            button: AccessibilityNodeData,
            node: AccessibilityNodeData,
        ): TapRow {
            // Some apps put the title and the line under it into one label
            val own = (button.ownLabels() + node.ownLabels()).distinct().map { label -> label.lines().filter(String::isNotBlank).map(String::trim) }
            val inside = button.children.flatMap { it.all() }.filter { it !== node && it.ownLabels().isNotEmpty() }
            // An icon's name can come before the title, so the title is the first text
            val title = inside.indexOfFirst { !it.text.isNullOrBlank() }.let { if (it < 0) inside.lastIndex else it }
            val smaller = inside.drop(title + 1).filterNot { it.takesTouch() }
            return TapRow(
                names = (own.map { it.first() } + inside.take(title + 1).map { it.ownLabels().first() }).distinct(),
                under = own.flatMap { it.drop(1) } + smaller.map { it.ownLabels().first() },
                id = button.resourceId?.substringAfterLast('/'),
                isButton = button.className?.endsWith("Button") == true,
            )
        }

        private fun AccessibilityNodeData.takesTouch() = clickable || longClickable || editable

        private fun AccessibilityNodeData.ownLabels() = listOfNotNull(text, contentDescription).filter { it.isNotBlank() }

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
