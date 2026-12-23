package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.BoundsData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ScreenTargetTest {
    private fun node(
        id: String,
        top: Int,
        text: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        children: List<AccessibilityNodeData> = emptyList(),
        className: String? = null,
        resourceId: String? = null,
    ) = AccessibilityNodeData(
        id = id,
        className = className,
        text = text,
        resourceId = resourceId,
        bounds = BoundsData(0, top, 100, top + 100),
        clickable = clickable,
        editable = editable,
        visible = true,
        children = children,
    )

    private fun screen(
        vararg nodes: AccessibilityNodeData,
        layer: Int = 0,
        type: String = "APPLICATION",
    ) = WindowData(
        windowId = layer,
        windowType = type,
        packageName = "test",
        layer = layer,
        tree =
            AccessibilityNodeData(
                id = "root",
                bounds = BoundsData(0, 0, 100, 1000),
                visible = true,
                children = nodes.toList(),
            ),
    )

    @Test
    fun `a label inside a button counts as the button's`() {
        val windows = listOf(screen(node("b", 0, clickable = true, children = listOf(node("t", 0, text = "Send")))))

        assertEquals("Send", ScreenTarget.at(windows, 50f, 50f)?.risk())
        assertEquals("Send", ScreenTarget.ofNode(windows, "t")?.risk())
    }

    @Test
    fun `an icon without a label is judged by its resource name`() {
        val icon = node("b", 0, clickable = true, resourceId = "app:id/send_button")
        assertEquals("send_button", ScreenTarget.at(listOf(screen(icon)), 50f, 50f)?.risk())
    }

    @Test
    fun `a text field with a risky word is not a button`() {
        val field = node("f", 0, text = "Send", editable = true, clickable = true)
        assertNull(ScreenTarget.at(listOf(screen(field)), 50f, 50f)?.risk())
    }

    @Test
    fun `the topmost window counts, and an overlay doesn't`() {
        val windows =
            listOf(
                screen(node("b", 0, text = "Send", clickable = true)),
                screen(node("o", 0, text = "OK", clickable = true), layer = 1),
                screen(node("banner", 0, text = "Delete", clickable = true), layer = 2, type = "ACCESSIBILITY_OVERLAY"),
            )
        assertEquals("o", ScreenTarget.at(windows, 50f, 50f)?.nodeId)
    }

    @Test
    fun `another message or another place is another target`() {
        fun at(
            message: String,
            top: Int,
        ) = ScreenTarget.ofNode(
            listOf(screen(node("f", 0, text = message, editable = true), node("b", top, text = "Send", clickable = true))),
            "b",
        )
        assertEquals(at("hi", 200), at("hi", 200))
        assertNotEquals(at("hi", 200), at("bye", 200))
        assertNotEquals(at("hi", 200), at("hi", 300))
    }
}
