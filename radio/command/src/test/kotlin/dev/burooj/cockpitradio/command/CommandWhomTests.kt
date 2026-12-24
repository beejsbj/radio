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

    // "To" and a word that may be a name, when he hasn't said who it is for

    /** Anna has written, and "I'm late to Tom" may be for Tom or be the whole message. Only he can tell. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "I'm late to Felix", "see you there to felix", "I need to reschedule", "I have to head out", "I'm on my way to the supermarket", "I'm too tired to cook",
            "I'm driving to Berlin tomorrow", "I gave it to Felix's sister",
        ],
    )
    fun `asks once, with his exact words and the one who gets them, when a name may be in them`(words: String) {
        for (lead in listOf("reply", "answer saying", "send a reply that")) {
            for (yes in listOf(true, false)) {
                val phone = inbox(from("Anna", at = 9), from("Battery", at = 10).replace(Regex(""","actions":.*]"""), ""))
                talkTo(phone, providers = reply) {
                    say("$lead $words")
                    val question = question()
                    assertEquals("Reply “$words” to to-Anna?", question.text)
                    say(if (yes) "yes" else "no")
                    ended()
                }
                assertEquals(if (yes) listOf("to-Anna" to words) else emptyList(), phone.replied)
                assertEquals(1, phone.asked.size)
            }
        }
    }

    /** Whether "Priya" is a name that lost its "to" or not, she is never offered as the one who gets it. */
    @ParameterizedTest
    @ValueSource(strings = ["Priya I'm late", "Priya saying I'm late", "running a bit late", "on my way", "sounds good to me"])
    fun `asks when a reply begins with an unknown word, and says no name`(words: String) {
        val phone = inbox(from("Anna"))
        talkTo(phone, providers = reply) {
            say("reply $words")
            assertEquals("Reply “$words” to to-Anna?", question().text)
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Anna" to words), phone.replied)
        assertEquals(listOf<String?>(null), phone.whom)
    }

    @ParameterizedTest
    @ValueSource(strings = ["reply running late", "reply on my way", "reply saying hi", "reply to Felix saying hi", "answer okay", "reply on Chat saying hi"])
    fun `says that there is nothing to answer when he has no notifications`(said: String) {
        val phone = inbox()
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("You have no notifications right now.", aloud.last())
        }
        assertEquals(emptyList<Any>(), phone.asked)
    }

    /** Without a model these went looking for something to tap. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "reply | let me know | false", "reply | on my way | true", "please reply | sounds good to me | true", "respond | I can't come | false", "tell Felix | I'm late | false",
            "reply to Felix | I'm late | false", "let Felix know | the door is open | false",
            "reply | I missed the bus and now I have to wait for the next one so then you can start without me and I will come later | false",
        ],
    )
    fun `answers a message without a model`(
        lead: String,
        words: String,
        asks: Boolean,
    ) {
        val phone = inbox(from("Felix"))
        talkTo(phone) {
            say("$lead $words")
            if (asks) {
                question()
                say("yes")
            }
            ended()
        }
        assertEquals(listOf("to-Felix" to words), phone.replied)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tell Felix I will bring dessert", "let Felix know I will bring dessert", "reply to Felix I will bring dessert"])
    fun `a message is a message when the model isn't sure what he wants`(said: String) {
        val phone = inbox(from("Felix"))
        talkTo(phone, providers = listOf(Reads(IntentDecision.Kind.ASK))) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-Felix" to "I will bring dessert"), phone.replied)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tell me about it", "Felix with the dessert"])
    fun `asks what he wants when the model isn't sure and it is no message either`(said: String) {
        val phone = inbox(from("Felix"))
        talkTo(phone, providers = listOf(Reads(IntentDecision.Kind.ASK))) {
            say(said)
            assertTrue("What would you like me to do?" in question().text)
            say("never mind")
            ended()
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    /** These are for Radio, and not for whoever wrote. */
    @ParameterizedTest
    @ValueSource(strings = ["tell me more", "let me see the photos", "let us know more"])
    fun `what he wants to be told is no message for somebody else`(said: String) {
        val phone = inbox(from("Felix"))
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    /** "Do" must not go to Will unasked, and neither may "will do" when it isn't sure that he meant no name. */
    @Test
    fun `asks when the first word is an ordinary one and also the name of who wrote`() {
        val phone = inbox(from("Will"))
        talkTo(phone, providers = reply) {
            say("reply will do")
            assertEquals("Reply “will do” to to-Will?", question().text)
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Will" to "will do"), phone.replied)
    }

    /** "Way" is in the title of a parcel, and that is no name. */
    @Test
    fun `a reply that begins with a word from a title that can't be answered is still asked about`() {
        val phone = inbox(from("Anna", at = 1), from("Your order is on the way", at = 9).replace(Regex(""","actions":.*]"""), ""))
        talkTo(phone, providers = reply) {
            say("reply on my way")
            assertEquals("Reply “on my way” to to-Anna?", question().text)
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Anna" to "on my way"), phone.replied)
    }

    /** "Reply running late" may be for the Running Club or be all of it, so it needs his yes, whatever his setting is. */
    @Test
    fun `asks when a reply begins with only a part of a sender's name, and no to`() {
        for ((said, asks) in listOf("reply running a bit late" to true, "reply Felix I'm late" to false, "reply to running a bit late" to false)) {
            val phone = inbox(from(if ("Felix" in said) "Felix" else "Running Club"))
            talkTo(phone, providers = reply) {
                say(said)
                if (asks) {
                    question()
                    say("no")
                }
                ended()
            }
            assertEquals(if (asks) 0 else 1, phone.replied.size, said)
            assertEquals(if (asks) 1 else 0, phone.asked.size, said)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "reply I'm late to Felix, Felix", "reply saying I'm late to felix, Felix Brandt", "reply I'm late to Marta, Maria", "answer that I'm late to the hiking group, Hiking: Sam",
        "reply to the last message saying I'm late to Felix, Felix",
    )
    fun `sends nothing when the name in it is somebody else who has written`(
        said: String,
        other: String,
    ) {
        val phone = inbox(from("Anna", at = 9), from(other, at = 1))
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't tell who that is for. Say who first, and then the message.", aloud.last())
        }
        assertEquals(emptyList<Any>(), phone.replied)
        assertEquals(emptyList<Any>(), phone.asked)
    }

    /** Felix only called, so there is nothing of his to answer, and Anna mustn't get it instead. */
    @Test
    fun `sends nothing when the name in it is all of a notification that can't be answered`() {
        for (said in listOf("reply I'm late to Felix", "reply I'm going to Anna and then to Felix")) {
            val phone = inbox(from("Anna", at = 9), from("Felix", at = 1).replace(Regex(""","actions":.*]"""), ""))
            talkTo(phone, providers = reply) {
                say(said)
                assertTrue(ended() is JobResult.Failed)
            }
            assertEquals(emptyList<Any>(), phone.replied)
        }
    }

    /** A word in "Your supermarket order" is nobody's name. */
    @Test
    fun `a word in the title of a notification that can't be answered is no name`() {
        val phone = inbox(from("Anna", at = 9), from("Your supermarket order", at = 1).replace(Regex(""","actions":.*]"""), ""))
        talkTo(phone, providers = reply) {
            say("reply I'm on my way to the supermarket")
            question()
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Anna" to "I'm on my way to the supermarket"), phone.replied)
    }

    @Test
    fun `asks when the name in it is the one who gets it`() {
        val phone = inbox(from("Felix Brandt", at = 9), from("Felix Brandt", at = 1))
        talkTo(phone, providers = reply) {
            say("reply to the last message saying I'm late to Felix")
            question()
            say("yes")
            ended()
        }
        assertEquals(listOf("to-Felix Brandt" to "I'm late to Felix"), phone.replied)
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

    /** Only Google and Samsung call an app "Messages". Anywhere else he means what is in the app. */
    @ParameterizedTest
    @CsvSource(
        "read Teams messages, Microsoft Teams", "check WhatsApp messages, WhatsApp Business", "read WhatsApp notifications, WhatsApp Business", "read Teams chat, Microsoft Teams",
        "read Google messages, Google Messages", "read Samsung messages, Samsung Messages",
    )
    fun `finds the messages in an app that he calls by a part of its name`(
        said: String,
        app: String,
    ) = talkTo(inbox(from("Felix", "the parcel is here", app = app)), headset = true, providers = read) {
        say(said)
        ended()
        assertEquals("From Felix: the parcel is here", aloud.joinToString("").trim())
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

    // An app to open first

    private fun inboxAndClock(vararg all: String) =
        FakePhone(
            mapOf("com.example.signal" to "Signal", FakePhone.CLOCK to "Clock"),
            mapOf("home" to Page(FakePhone.HOME, "Home"), "clock" to Page(FakePhone.CLOCK, "Clock")),
            "home",
            onOpen = mapOf(FakePhone.CLOCK to "clock"),
            notifications = """{"notifications":[${all.joinToString(",")}]}""",
        )

    /** The clock is there to be opened, and nobody's name. */
    @ParameterizedTest
    @ValueSource(
        strings = ["Open the clock and read my last notification.", "open the clock and then read my last notification", "launch clock and read the last notification", "open the clock and read the notification from Oskar"],
    )
    fun `opens the app he names first and then reads his notification, also without a model`(said: String) {
        for (providers in listOf(read, emptyList())) {
            val phone = inboxAndClock(from("Felix", "the parcel is here", at = 1), from("Oskar", "the shop is shut", at = 9, app = "Mail"))
            talkTo(phone, headset = true, providers = providers) {
                say(said)
                ended()
                assertEquals("From Oskar: the shop is shut", aloud.joinToString("").trim())
            }
            assertEquals(listOf("Clock"), phone.opened)
        }
    }

    /** "My last message" in an app is one from that app, and whom he answers never changes because an app was opened. */
    @Test
    fun `an app he opens still says which messages he means`() {
        val phone = inboxAndClock(from("Felix", "the parcel is here", at = 1, app = "Signal"), from("Oskar", "the shop is shut", at = 9, app = "Mail"))
        talkTo(phone, headset = true, providers = read) {
            say("open Signal and read my last message")
            ended()
            assertEquals("From Felix: the parcel is here", aloud.joinToString("").trim())
        }
        talkTo(phone, providers = reply) {
            say("open the clock and reply to that notification saying hi")
            ended()
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }
}
