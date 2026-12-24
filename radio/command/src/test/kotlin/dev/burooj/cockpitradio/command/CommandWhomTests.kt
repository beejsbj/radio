package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.JobResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Whose message he means. It is only ever somebody he named, or nobody. */
class CommandWhomTests {
    private fun from(
        name: String,
        text: String = "hello there",
        at: Int = 1,
        app: String = "Chat",
    ) = """{"notification_id":"$name$at","app_name":"$app","title":"$name","text":"$text","timestamp":$at,"actions":[{"action_id":"to-$name","accepts_text":true}]}"""

    private fun inbox(vararg all: String) =
        FakePhone(
            mapOf("com.example.chat" to "Chat"),
            mapOf("home" to Page(FakePhone.HOME, "Home")),
            "home",
            notifications = """{"notifications":[${all.joinToString(",")}]}""",
        )

    private val reply = listOf(Reads(IntentDecision.Kind.REPLY))
    private val read = listOf(Reads(IntentDecision.Kind.READ_MESSAGES))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "reply to Hanna on Chat saying running late",
            "reply on Chat to Hanna saying running late",
            "reply to Hanna's message in Chat with running late",
            "send a message to Hanna saying I need to talk to Felix",
            "send a message to Hanna telling her Felix is here",
            "text Hanna that I'm going to Felix",
            "tell Hanna to call Felix",
            "let Hanna know I gave it to Felix",
            "message Hanna I'm with Felix",
            "ask Hanna if Felix can come",
            "write to Hanna and say Felix says hi",
            "say hi to Hanna from Felix",
            "reply to the message from Hanna saying Felix is late",
            "send Hanna a message saying Felix is late",
            "answer the last message from Hanna saying okay Felix",
            "please reply to Hanna that Felix and I are late",
        ],
    )
    fun `nothing goes to Felix when it is for Hanna, who hasn't written`(said: String) {
        val phone = inbox(from("Felix"))
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't find a notification from hanna.", aloud.last())
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "send a message to Felix saying I need to talk to Hanna | I need to talk to Hanna",
            "send a message to Felix that I want to leave | I want to leave",
            "send Felix a message saying I'm late | I'm late",
            "send Felix a quick text that dinner is ready | dinner is ready",
            "write Felix a message and say the keys are inside | the keys are inside",
            "reply to Felix on Chat saying running late | running late",
            "reply on Chat to Felix saying running late | running late",
            "text Felix back saying okay | okay",
            "tell Felix message me later | message me later",
            "tell Felix a message came for him | a message came for him",
            "tell Felix I know that you're late | I know that you're late",
            "tell Felix on Friday we leave | on Friday we leave",
            "tell Felix thanks for the lift | thanks for the lift",
            "reply to Felix and tell him the door is open | the door is open",
            "say hi to Felix | hi",
            "send Felix a thank you | thank you",
        ],
    )
    fun `Felix gets the words that are for him, and nothing around them`(
        said: String,
        words: String,
    ) {
        val phone = inbox(from("Felix", at = 1), from("Oskar", at = 9))
        talkTo(phone, providers = reply) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-Felix" to words), phone.replied)
    }

    /** Close to the name on the phone, but not it. He is asked, and his "no" sends nothing. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "tell Ines Weber that I'm late | Ines Costa",
            "tell Ines Weber I'm late | Ines Costa",
            "reply to Ines Weber saying I'm late | Ines Costa",
            "tell Marta that I'm late | Maria",
            "tell Anna-Lena I'm late | Anna Berg",
            "tell Felix that I'm late | Family: Felix",
            "tell Felix that I'm late | Felix, Hanna, Jo",
            "tell Felix and Hanna that I'm late | Felix",
        ],
    )
    fun `asks when the name is not quite the one on the phone`(
        said: String,
        sender: String,
    ) {
        val phone = inbox(from(sender))
        talkTo(phone, providers = reply) {
            say(said)
            val question = question()
            assertTrue(sender in question.text, question.text)
            say("no")
            ended()
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    /** Only his own word for the person may be said back out loud, and only when it is surely that one. */
    @ParameterizedTest
    @CsvSource("tell Felix I'm late, Felix", "tell felix brandt I'm late, felix brandt", "reply saying I'm late, ", "answer the last message with I'm late, ")
    fun `the phone hears the name he said himself, and never one from the screen`(
        said: String,
        name: String?,
    ) {
        val phone = inbox(from("Felix Brandt"))
        talkTo(phone, providers = reply) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-Felix Brandt" to "I'm late"), phone.replied)
        assertEquals(listOf(name?.lowercase()), phone.whom.map { it?.lowercase() })
    }

    @Test
    fun `with two of that name, his own word for them is not enough to say back`() {
        val phone = inbox(from("Felix Brandt", at = 1), from("Felix Moor", at = 2))
        talkTo(phone, providers = reply) {
            say("answer the last message from Felix saying I'm late")
            ended()
        }
        assertEquals(listOf("to-Felix Moor" to "I'm late"), phone.replied)
        assertEquals(listOf<String?>(null), phone.whom)
    }

    @Test
    fun `without a headset the name on the phone is shown and not said when it isn't the one he said`() {
        val phone = inbox(from("Ines Costa"))
        talkTo(phone, providers = reply) {
            say("tell Ines Weber that I'm late")
            val question = question()
            assertTrue("Ines Costa" in question.text)
            assertFalse("Costa" in question.aloud.orEmpty(), question.aloud)
            assertTrue("ines weber" in question.aloud.orEmpty().lowercase(), question.aloud)
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Ines Costa" to "I'm late"), phone.replied)
        assertEquals(listOf<String?>(null), phone.whom)
    }

    @ParameterizedTest
    @ValueSource(strings = ["send a message saying I need to talk to Felix", "say I'm on my way to Felix", "text that I'm with Felix"])
    fun `a message for nobody goes to nobody`(said: String) {
        val phone = inbox(from("Felix"))
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "read the message from Hanna on Chat", "read Hanna's message on Chat", "what did Hanna say about Felix", "did Hanna write in Chat",
            "read me what Hanna sent Felix", "any news from Hanna or Felix",
        ],
    )
    fun `reads nothing of Felix's when he asks for Hanna's`(said: String) =
        talkTo(inbox(from("Felix", "the parcel is here")), headset = true, providers = read) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals(listOf("I couldn't find a notification from hanna."), aloud)
            assertFalse(shown.any { "parcel" in it })
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "read the message from Felix", "what did Felix say about Hanna", "read Felix's message on Chat", "did Felix write back", "does Felix want something",
            "read me the funny message from Felix", "what's Felix saying",
        ],
    )
    fun `reads Felix's when he asks for it`(said: String) =
        talkTo(inbox(from("Felix", "the parcel is here", at = 1), from("Oskar", "the shop is shut", at = 9)), headset = true, providers = read) {
            say(said)
            ended()
            assertEquals("From Felix: the parcel is here", aloud.joinToString("").trim())
        }

    /** "Google" alone may be any of its apps, but "Google Chat" is not Google Voice. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "read the message from Google Chat", "read my messages on Google Chat", "any messages from Google Messages", "read the last message in Google News",
            "read what's on Google Chat", "check Google Messages", "read my Google Chat messages",
        ],
    )
    fun `reads nothing from an app that only shares a word with the one he names`(said: String) =
        talkTo(inbox(from("Felix", "the parcel is here", app = "Google Voice")), headset = true, providers = read) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertTrue(aloud.single().startsWith("I couldn't find a notification from Google "), aloud.toString())
            assertFalse(shown.any { "parcel" in it })
        }

    @ParameterizedTest
    @ValueSource(strings = ["read the message from Google Voice", "read my messages on Voice", "read my Google messages", "read the last message from Google", "read Google Voice"])
    fun `reads what is from the app he names, by all of its name or a part`(said: String) =
        talkTo(inbox(from("Felix", "the parcel is here", at = 1, app = "Google Voice"), from("Oskar", "the shop is shut", at = 9, app = "Mail")), headset = true, providers = read) {
            say(said)
            ended()
            assertEquals("From Felix: the parcel is here", aloud.joinToString("").trim())
        }

    /** Messages is an app and an ordinary word at once. */
    @ParameterizedTest
    @CsvSource("read my WhatsApp messages, WhatsApp Business", "any new Teams messages, Microsoft Teams", "read my Teams chats, Microsoft Teams", "read my messages on Messages, Messages")
    fun `reads his messages in an app when there is one called Messages too`(
        said: String,
        app: String,
    ) {
        val all = listOf("WhatsApp Business", "Microsoft Teams", "Messages").map { from("Felix", "this is in $it", app = it) }
        talkTo(inbox(*all.toTypedArray()), headset = true, providers = read) {
            say(said)
            ended()
            assertEquals("From Felix: this is in $app", aloud.joinToString("").trim())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["reply on Google Chat saying hi", "reply to Felix on Google Chat saying hi"])
    fun `answers nothing from an app that only shares a word with the one he names`(said: String) {
        val phone = inbox(from("Felix", app = "Google Voice"))
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    @ParameterizedTest
    @CsvSource("read my last three messages, 3", "read the latest two notifications, 2", "read the last message, 1")
    fun `reads as many as he asks for`(
        said: String,
        count: Int,
    ) = talkTo(inbox(*(1..4).map { from("Sender$it", "number $it", at = it) }.toTypedArray()), headset = true, providers = read) {
        say(said)
        ended()
        assertEquals((4 downTo 5 - count).toList(), Regex("number (\\d)").findAll(aloud.joinToString("")).map { it.groupValues[1].toInt() }.toList())
    }
}
