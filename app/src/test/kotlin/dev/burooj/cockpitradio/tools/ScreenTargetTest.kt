package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.BoundsData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.CompactTreeFormatter
import com.danielealbano.androidremotecontrolmcp.services.accessibility.ScreenInfo
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData
import dev.burooj.cockpitradio.command.Controls
import dev.burooj.cockpitradio.command.ScreenParser
import dev.burooj.cockpitradio.contract.TapRisk
import dev.burooj.cockpitradio.contract.TapRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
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

    /** What an outside client's tap is asked about. */
    private fun ScreenTarget?.risk() = this?.let { TapRisk.doubt(it.row, harmless = null)?.label }

    /** A settings row with a line under its title. */
    private fun row(
        title: String,
        under: String,
        top: Int = 200,
    ) = node("row", top, clickable = true, children = listOf(node("title", top, text = title), node("under", top, text = under)))

    private fun List<AccessibilityNodeData>.target(id: String = "row") = ScreenTarget.ofNode(listOf(screen(*toTypedArray())), id)

    @Test
    fun `a label inside a button counts as the button's`() {
        val windows = listOf(screen(node("b", 0, clickable = true, children = listOf(node("t", 0, text = "Send")))))

        assertEquals("Send", ScreenTarget.at(windows, 50f, 50f).risk())
        assertEquals("Send", ScreenTarget.ofNode(windows, "t").risk())
    }

    @Test
    fun `an icon without a label is judged by its resource name`() {
        val icon = node("b", 0, clickable = true, resourceId = "app:id/send_button")
        assertEquals("send button", ScreenTarget.at(listOf(screen(icon)), 50f, 50f).risk())
    }

    @Test
    fun `a text field with a risky word is known as one`() {
        val field = node("f", 0, text = "Send", editable = true, clickable = true)
        assertTrue(ScreenTarget.at(listOf(screen(field)), 50f, 50f)!!.editable)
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

    @Test
    fun `the title and the lines under it stay apart, however the app writes them`() {
        val title = "Empty trash"
        val under = "Everything in it is gone for good after that"
        val apart = listOf(row(title, under))
        val inOneLabel = listOf(node("row", 200, text = "$title\n$under", clickable = true))
        val withAnIcon =
            listOf(
                node(
                    "row",
                    200,
                    clickable = true,
                    children = listOf(node("icon", 200).copy(contentDescription = "Bin"), node("title", 200, text = title), node("under", 200, text = under)),
                ),
            )

        assertEquals(TapRow(listOf(title), listOf(under)), apart.target()?.row)
        assertEquals(TapRow(listOf(title), listOf(under)), inOneLabel.target()?.row)
        assertEquals(TapRow(listOf("Bin", title), listOf(under)), withAnIcon.target()?.row)
        for (screen in listOf(apart, inOneLabel, withAnIcon)) assertEquals(title, screen.target().risk())
    }

    /**
     * Command vouches for a row by what it read in the text of the screen, and the tools judge the row itself. When the
     * two call it something else, one vouches for what the other never saw.
     */
    @Test
    fun `Command and the phone tools call a row by the same names`() {
        fun icon(name: String) = node("icon", 200).copy(contentDescription = name)

        fun row(vararg inside: AccessibilityNodeData) = node("row", 200, clickable = true, children = inside.toList())
        val title = node("title", 200, text = "Leave group")
        val under = node("under", 200, text = "You can come back")

        fun badge(text: String) = node("badge", 200, text = text)
        val rows =
            listOf(
                row(title), row(title, under), row(icon("Info"), title, under), row(title, icon("Info")), row(icon("Photo"), icon("Info"), title), row(icon("Info")),
                row(title.copy(contentDescription = "Ends it for everyone"), under), row(node("box", 200, children = listOf(icon("Info"), title)), under),
                row(under).copy(contentDescription = "Leave group"), node("row", 200, text = "Info", clickable = true).copy(contentDescription = "Leave group"),
                row(badge("New"), title, under), row(icon("Info"), badge("3"), title, under), row(title, badge("New")), row(badge("3")),
            )
        for (row in rows) {
            val window = screen(row.copy(enabled = true))
            val text = CompactTreeFormatter().format(window.tree, "test", "Main", ScreenInfo(100, 1000, 420, "portrait"))
            val control = Controls.on(ScreenParser.parse(text)).single()
            val target = ScreenTarget.ofNode(listOf(window), "row")!!
            assertEquals(target.row.names, control.row.names, text)
            assertEquals(target.row.under, control.row.under, text)
            assertTrue(control.title in target.row.names, text)
            // What a model is shown of it
            assertTrue(target.row.names.all { it in control.label }, control.label)
        }
    }

    @Test
    fun `a badge before the title doesn't hide what the row does`() {
        val apart = node("row", 200, clickable = true, children = listOf(node("badge", 200, text = "New"), node("title", 200, text = "Send money"), node("under", 200, text = "To anyone")))
        val inOneLabel = node("row", 200, text = "New\nSend money\nTo anyone", clickable = true)
        for (row in listOf(apart, inOneLabel)) {
            assertEquals(TapRow(listOf("New", "Send money"), listOf("To anyone")), listOf(row).target()?.row)
            assertEquals("Send money", listOf(row).target().risk())
        }
        // The message in a list of chats, with how many are unread
        val chat = node("row", 200, clickable = true, children = listOf(node("badge", 200, text = "3"), node("title", 200, text = "Mia"), node("under", 200, text = "send me the file")))
        assertEquals(TapRow(listOf("3", "Mia"), listOf("send me the file")), listOf(chat).target()?.row)
        assertEquals(null, listOf(chat).target().risk())
    }

    @Test
    fun `a button inside a row is not a line of that row`() {
        val delete = node("delete", 200, text = "Delete", clickable = true)
        val row = node("row", 200, clickable = true, children = listOf(node("title", 200, text = "Holiday photos"), delete))
        assertEquals(TapRow(listOf("Holiday photos")), listOf(row).target()?.row)
        assertEquals("Delete", listOf(row).target("delete").risk())
    }

    @Test
    fun `a line that ticks while he answers leaves it the same target`() {
        assertEquals(listOf(row("Storage", "1.2 GB used")).target()?.steady(), listOf(row("Storage", "1.3 GB used")).target()?.steady())
        assertNotEquals(listOf(row("Pay", "€ 12.00")).target()?.steady(), listOf(row("Pay", "€ 120.00")).target()?.steady())
        assertNotEquals(listOf(row("Storage", "1.2 GB used")).target()?.steady(), listOf(row("Memory", "1.2 GB used")).target()?.steady())
    }

    @Test
    fun `of two rows with one name, the lines under them have to stay as they were`() {
        fun rows(under: String) = listOf(row("Backup", under), node("other", 500, text = "Backup", clickable = true)).target()?.steady()
        assertEquals(rows("Copy 1"), rows("Copy 1"))
        assertNotEquals(rows("Copy 1"), rows("Copy 2"))
    }

    @Test
    fun `the same button in another chat is another target, and in the same chat it isn't`() {
        fun chat(
            name: String,
            status: String,
        ) = listOf(node("name", 0, text = name), node("status", 40, text = status), node("send", 800, text = "Send", clickable = true)).target("send")?.steady()
        assertEquals(chat("Mia", "online"), chat("Mia", "last seen today at 9:41"))
        assertNotEquals(chat("Mia", "online"), chat("Tom", "online"))
    }
}
