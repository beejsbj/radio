package dev.burooj.cockpitradio.tools

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class RiskyWordsTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Send", "SEND", "➤ Send", "Yes, delete", "Pay $12.00", "Buy now", "Place your order", "Checkout", "Delete chat",
            "Move to trash", "Slide to pay", "S​end", "Reply", "Post",
        ],
    )
    fun `asks before these buttons`(label: String) = assertTrue(RiskyWords.inLabel(label))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Cancel", "Sign in", "Password", "Call", "Share", "Settings", "Sent", "Sender", "Payments", "Postcards", "Forward",
            "Send help, says the man who was lost at sea",
        ],
    )
    fun `does not ask before these`(label: String) = assertFalse(RiskyWords.inLabel(label))

    @ParameterizedTest
    @ValueSource(strings = ["delete_file", "send_sms", "delete_calendar_event", "btn_send"])
    fun `finds them inside names`(name: String) = assertTrue(RiskyWords.inName(name))

    @ParameterizedTest
    @ValueSource(strings = ["open_app", "type_append_text", "press_back", "get_battery", "download_from_url"])
    fun `leaves other names alone`(name: String) = assertFalse(RiskyWords.inName(name))
}
