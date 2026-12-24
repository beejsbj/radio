package dev.burooj.cockpitradio.contract

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random

class TapRiskTest {
    private fun row(
        title: String,
        vararg under: String,
    ) = TapRow(listOf(title), under.toList())

    /** Labels that are in no list, because nobody has ever used these words. */
    private val unheardOf =
        Random(147).let { random ->
            val parts = listOf("bro", "ki", "zen", "wum", "pla", "fri", "tosk", "ule", "gra", "mib")

            fun word() = (0..random.nextInt(1, 3)).joinToString("") { parts.random(random) }.replaceFirstChar(Char::uppercase)
            List(200) { (0..random.nextInt(3)).joinToString(" ") { word() } }
        }

    // An engine that doesn't say that the tap is harmless

    @Test
    fun `asks about every label that nobody vouches for, whatever is under it`() {
        for (label in unheardOf + listOf("OK", "Löschen", "続ける", "…")) {
            for (row in listOf(row(label), row(label, "More about this"), row(label, "a line of more than five words, like most of them"))) {
                assertEquals(label, TapRisk.doubt(row, harmless = false)?.row?.title)
            }
        }
        assertNotNull(TapRisk.doubt(TapRow(emptyList(), id = "btn_go"), harmless = false))
        assertNotNull(TapRisk.doubt(TapRow(emptyList()), harmless = false))
    }

    @Test
    fun `an unknown label is only tapped unasked when somebody vouches for it, or has no opinion`() {
        for (label in unheardOf) for (harmless in listOf(true, null)) assertNull(TapRisk.doubt(row(label, "More about this"), harmless), label)
    }

    /** A model can be wrong about these. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Delete recordings", "Delete", "Yes, remove it", "Reset network settings", "Factory data reset", "Erase downloads", "Uninstall", "Send", "Resend invoice",
            "Post now", "Buy again", "Continue and pay", "Place my order", "Start and subscribe", "Quickly empty the bin",
        ],
    )
    fun `asks about a risky word even when somebody vouches for it`(label: String) {
        assertNotNull(TapRisk.doubt(row(label), harmless = true))
        assertNotNull(TapRisk.doubt(row(label, "Nothing to worry about here at all"), harmless = true))
    }

    // An outside client, which has no opinion

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Empty trash", "Move to Trash", "Subscribe", "Check out", "Place order", "Donate", "Permanently close account", "Resend invoice", "Factory data reset",
            "Reset all settings",
        ],
    )
    fun `the line under a risky row doesn't hide it`(title: String) {
        for (under in listOf("Now", "Everything you kept here is gone for good after that")) {
            assertEquals(title, TapRisk.doubt(row(title, under), harmless = null)?.row?.title)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "Old photos, Deletes them after thirty days, true", "Start over, Resets everything on this phone, true", "Free up space, Removes apps you never open, true",
        "Tom, Send me the address when you can, false", "Reading group, Post the next title by Friday, false", "Backup, Last done yesterday, false",
    )
    fun `the line under a title counts when it says that something is wiped, not when it may be a message`(
        title: String,
        under: String,
        asks: Boolean,
    ) = assertEquals(asks, TapRisk.doubt(row(title, under), harmless = null) != null)

    @Test
    fun `the line that made it ask is on the screen, and the title alone is for out loud`() {
        val doubt = TapRisk.doubt(row("Old photos", "Deletes them after thirty days"), harmless = null)
        assertEquals("Old photos: Deletes them after thirty days", doubt?.label)
        assertEquals("Old photos", doubt?.row?.aloud)
    }

    /** "Info" alone would hide that the row beside the picture leaves the group. */
    @Test
    fun `all the names of a row are in the question, each once`() {
        val doubt = TapRisk.doubt(TapRow(listOf("Info", "Leave group")), harmless = false)
        assertEquals("Info, Leave group", doubt?.label)
        assertEquals("Info, Leave group", doubt?.row?.aloud)
        assertEquals("Mia, the doctor called", TapRow(listOf("Mia, the doctor called", "Mia")).title)
        assertEquals("Empty trash", TapRisk.doubt(TapRow(listOf("Bin", "Empty trash")), harmless = false)?.label)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Leave group", "Yes, delete", "Factory data reset", "Wi-Fi", "OK", "Unlock front door", "Sign in & security", "Alarm 9:41", "Rename…"])
    fun `a label is said out loud`(label: String) = assertEquals(label, TapRow(listOf(label)).aloud)

    /** Invented rows of chats, as apps put them together for a screen reader. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Mia, the doctor called", "Mia: the doctor called", "Mia. The doctor called.", "Mia · the doctor called", "Mia\nthe doctor called", "Mia the doctor called about the results",
            "2 unread messages, Mia, see you", "Mia is it serious?", "Mia; the doctor called", "Averylongnamewithoutanyspacesatallthatgoesonandonandonandonandon",
        ],
    )
    fun `a label with a message in it is only shown`(label: String) {
        assertNull(TapRow(listOf(label)).aloud)
        assertNull(TapRow(listOf("Photo", label)).aloud)
        assertEquals(label, TapRow(listOf(label)).title)
    }

    @Test
    fun `a label that has the title in it is the whole row, and is only shown`() = assertNull(TapRow(listOf("Mia the doctor called", "Mia")).aloud)

    @Test
    fun `the names of a row go on up to the first text`() {
        val (names, under) = listOf("icon", "icon", "TITLE", "LINE", "icon").splitAtTitle { text -> text.takeIf { it == it.uppercase() } }
        assertEquals(listOf("icon", "icon", "TITLE"), names)
        assertEquals(listOf("LINE", "icon"), under)
        assertEquals(listOf("icon") to emptyList<String>(), listOf("icon").splitAtTitle { null })
    }

    @ParameterizedTest
    @ValueSource(strings = ["New", "NEW", "new!", "3", "99+", "2 new", "Beta", "•", " "])
    fun `a badge before the title is not the title, and what sends money is asked about`(badge: String) {
        val (names, under) = listOf(badge, "Send money", "To anyone").splitAtTitle { it }
        assertEquals(listOf(badge, "Send money") to listOf("To anyone"), names to under)
        for (harmless in listOf(true, null)) assertEquals("Send money", TapRisk.doubt(TapRow(names, under), harmless)?.label)
        assertEquals(listOf(badge) to emptyList<String>(), listOf(badge).splitAtTitle { it })
        // It could be a message too
        assertNull(TapRow(listOf(badge, "the doctor called")).aloud)
    }

    /** In a list of chats the line under the name is the message, whatever it begins with. */
    @ParameterizedTest
    @ValueSource(strings = ["Mia", "7:30", "New list", "Newton", "2024", "Room 3", "3 chairs", "❤️", "611"])
    fun `a title that only looks a little like a badge is the title`(title: String) {
        val (names, under) = listOf(title, "send me the file").splitAtTitle { it }
        assertEquals(listOf(title) to listOf("send me the file"), names to under)
        assertNull(TapRisk.doubt(TapRow(names, under), harmless = true))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Send", "SEND", "➤ Send", "Yes, delete", "Pay $12.00", "Buy now", "Place your order", "Checkout", "Delete chat",
            "Move to trash", "Slide to pay", "S​end", "Reply", "Post", "Factory reset", "Reset",
        ],
    )
    fun `asks before these buttons`(label: String) = assertTrue(TapRisk.inLabel(label))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Cancel", "Sign in", "Password", "Call", "Share", "Settings", "Sent", "Sender", "Payments", "Postcards", "Forward",
            "Send help, says the man who was lost at sea",
        ],
    )
    fun `does not ask before these`(label: String) = assertFalse(TapRisk.inLabel(label))

    @Test
    fun `a long label counts on a button`() {
        val label = "Send this to everyone in the group right now"
        assertTrue(TapRisk.inLabel(label, isButton = true))
        assertFalse(TapRisk.inLabel(label))
    }

    @ParameterizedTest
    @ValueSource(strings = ["delete_file", "send_sms", "delete_calendar_event", "btn_send"])
    fun `finds them inside names`(name: String) = assertTrue(TapRisk.inName(name))

    @ParameterizedTest
    @ValueSource(strings = ["open_app", "type_append_text", "press_back", "get_battery", "download_from_url"])
    fun `leaves other names alone`(name: String) = assertFalse(TapRisk.inName(name))

    // While he answers

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "1.2 GB used | 1.3 GB used | true", "42% left | 41% left | true", "Updated 09:59 | Updated 10:00 | true", "3 new | 4 new | true",
            "On | Off | false", "Tom's phone | Anna's phone | false", "€ 12.50 | € 125.00 | false", "12 EUR | 15 EUR | false", "Pay 5$ | Pay 50$ | false",
        ],
    )
    fun `it is still the same row when only a number under it ticked`(
        before: String,
        after: String,
        same: Boolean,
    ) {
        assertEquals(same, row("Storage", before).steady() == row("Storage", after).steady())
        assertNotEquals(row("Storage", before).steady(), row("Battery", before).steady())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "Mia; online | Mia; last seen today at 9:41 | true", "Mia; last seen recently | Mia; typing… | true", "Mia; online | Mia | true", "10:59; Mia; 87% | 11:00; Mia; 86% | true",
            "Choir; 12 members, 3 online | Choir; Mia is typing | true", "Mia; online | Tom; online | false", "Mia; online | Mia Berg; online | false",
            "Choir; 12 members | Choir; 13 members | false", "Online | Offline | false",
        ],
    )
    fun `it is still the same chat when only the line that says who is there changed`(
        before: String,
        after: String,
        same: Boolean,
    ) {
        fun bar(texts: String) = PageBar.steady(texts.split("; "), icons = listOf("Back", "Call"))
        assertEquals(same, bar(before) == bar(after))
    }

    @Test
    fun `an icon that is called something else makes it another page`() =
        assertNotEquals(PageBar.steady(listOf("Mia"), listOf("Back")), PageBar.steady(listOf("Mia"), listOf("Close")))
}
