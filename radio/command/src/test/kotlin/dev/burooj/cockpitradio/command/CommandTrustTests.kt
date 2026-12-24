package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.JobResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** What a yes covers, who a reply goes to, and that Radio only says what happened. */
class CommandTrustTests {
    private val apps =
        mapOf(FakePhone.SETTINGS to "Settings", "com.example.calendar" to "Calendar", "com.example.chat" to "Chat", "com.example.pine" to "Pine Note")

    private fun phone(
        vararg pages: Pair<String, Page>,
        notifications: String = """{"notifications":[]}""",
        failing: Set<String> = emptySet(),
        cancelled: Set<String> = emptySet(),
    ) = FakePhone(apps, mapOf(*pages), pages.first().first, notifications = notifications, failing = failing, cancelled = cancelled)

    /** A model that wants to tap [row] whenever it is there. */
    private fun taps(
        vararg row: String,
        harmless: Boolean = false,
    ) =
        Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
            val found = request.controls.filter { it.title in row }
            when (found.size) {
                0 -> StepDecision(StepAction.NOT_HERE)
                1 -> StepDecision(StepAction.CLICK_NODE, targetNodeId = found.single().element.id, harmless = harmless)
                else -> StepDecision(StepAction.ASK, candidates = found.map { it.element.id })
            }
        }

    // 1. Something that can't be undone is asked about once, never zero times

    @ParameterizedTest
    @CsvSource("Erase downloads, Every file you saved is removed for good", "Remove account, It is taken off this phone with its contacts", "Delete recordings, ")
    fun `asks before a risky row, with or without a line under it`(
        row: String,
        below: String?,
    ) {
        val phone = phone("a" to Page(FakePhone.SETTINGS, "Storage", rows = listOf(row), details = below?.let { mapOf(row to it) }.orEmpty()))
        // Also when the model says that it is harmless
        talkTo(phone, providers = listOf(taps(row, harmless = true))) {
            say("get rid of all that")
            val question = question()
            assertTrue(row in question.text)
            assertEquals(emptyList<String>(), phone.tapped)
            pick(question, "No")
            ended()
            assertEquals(emptyList<String>(), phone.tapped)
            say("get rid of all that")
            pick(question(), "Yes")
            ended(2)
        }
        assertEquals(row, phone.tapped.first())
    }

    // 2. A yes is about what was on the screen when he was asked

    @Test
    fun `a yes to a switch doesn't tap what took its place`() {
        val phone =
            phone(
                "a" to Page(FakePhone.SETTINGS, "Connections", rows = listOf("Airplane mode"), switches = setOf("Airplane mode")),
                "b" to Page(FakePhone.SETTINGS, "General", rows = listOf("Reset phone")),
            )
        talkTo(phone, providers = listOf(taps("Airplane mode"))) {
            say("switch airplane mode on")
            val question = question()
            phone.goTo("b")
            pick(question, "Yes")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("The screen changed, so I didn't tap Airplane mode.", aloud.last())
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `the same row on another page isn't what he said yes to`() {
        val phone =
            phone(
                "a" to Page("com.example.chat", "Chat", heading = "Work", rows = listOf("Remove photo")),
                "b" to Page("com.example.chat", "Chat", heading = "Family", rows = listOf("Remove photo")),
            )
        talkTo(phone, providers = listOf(taps("Remove photo"))) {
            say("take that picture off")
            val question = question()
            phone.goTo("b")
            pick(question, "Yes")
            assertTrue(ended() is JobResult.Failed)
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `picking one of two doesn't tap what took its place`() {
        val phone =
            phone(
                "a" to Page("com.example.chat", "Chat", rows = listOf("Lena work", "Lena home")),
                "b" to Page("com.example.chat", "Chat", rows = listOf("Block", "Report")),
            )
        talkTo(phone, providers = listOf(taps("Lena work", "Lena home"))) {
            say("show me the one from Lena")
            val question = question()
            phone.goTo("b")
            pick(question, "Lena home")
            assertTrue(ended() is JobResult.Failed)
            assertTrue(aloud.last().startsWith("The screen changed"), aloud.toString())
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @ParameterizedTest
    @CsvSource("type dinner is at eight into the reply box, Yes", "type dinner is at eight, Message")
    fun `never types into another chat than the one he was asked in`(
        said: String,
        answer: String,
    ) {
        val fields = if (answer == "Yes") listOf("Message") else listOf("Message", "Caption")
        val phone =
            phone(
                "a" to Page("com.example.chat", "Chat", heading = "Mia", fields = fields),
                "b" to Page("com.example.chat", "Chat", heading = "Landlord", fields = fields),
            )
        talkTo(phone) {
            say(said)
            val question = question()
            phone.goTo("b")
            pick(question, answer)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("The screen changed, so I didn't type anything.", aloud.last())
        }
        assertEquals(emptyList<Any>(), phone.typed)
    }

    @Test
    fun `words he gives when asked don't go into another chat either`() {
        val phone =
            phone(
                "a" to Page("com.example.chat", "Chat", heading = "Mia", fields = listOf("Message")),
                "b" to Page("com.example.chat", "Chat", heading = "Landlord", fields = listOf("Message")),
            )
        talkTo(phone) {
            say("tie be there soon into the message field")
            assertEquals("What should I type?", question().text)
            phone.goTo("b")
            say("be there soon")
            assertTrue(ended() is JobResult.Failed)
        }
        assertEquals(emptyList<Any>(), phone.typed)
    }

    // 3. It says what happened

    @Test
    fun `a tap that failed is not called tapped`() {
        val page = Page(FakePhone.SETTINGS, "Display", rows = listOf("Dark mode"), switches = setOf("Dark mode"))
        talkTo(phone("a" to page, failing = setOf("click_node")), providers = listOf(taps("Dark mode"))) {
            say("make the screen dark")
            pick(question(), "Yes")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't tap Dark mode.", aloud.last())
            assertFalse(shown.any { it.startsWith("Tapped") })
        }
    }

    // 11.
    @Test
    fun `says so when the phone stops a scroll`() {
        val phone = phone("a" to Page(FakePhone.SETTINGS, "Settings", rows = listOf("Sound"), below = "b"), "b" to Page(FakePhone.SETTINGS, "Settings"), cancelled = setOf("scroll_node"))
        talkTo(phone, providers = listOf(taps("Fonts"))) {
            say("find the fonts")
            assertEquals(JobResult.Cancelled, ended())
            assertEquals(1, aloud.size, aloud.toString())
        }
    }

    // 4 and 5. Who a reply goes to, and what it says

    private fun from(
        name: String,
        text: String = "hello there",
        at: Int = 1,
    ) = """{"notification_id":"$name$at","app_name":"Chat","title":"$name","text":"$text","timestamp":$at,"actions":[{"action_id":"to-$name","accepts_text":true}]}"""

    private fun inbox(vararg all: String) = phone("home" to Page(FakePhone.HOME, "Home"), notifications = """{"notifications":[${all.joinToString(",")}]}""")

    private val reply = listOf(Reads(IntentDecision.Kind.REPLY))
    private val read = listOf(Reads(IntentDecision.Kind.READ_MESSAGES))

    @ParameterizedTest
    @CsvSource(
        "Maria Lopez, tell Maria Lopez that the car is ready, the car is ready",
        "Maria Lopez, tell Maria Lopez the car is ready, the car is ready",
        "Maria Lopez, tell Maria the car is ready, the car is ready",
        "Maria Lopez, answer Lopez I'll call tonight, I'll call tonight",
        "Jan van der Meer, let Jan van der Meer know that it fits, it fits",
        "Peter Hall, write back to Peter Hall's message and say no problem, no problem",
        "Will, tell Will will you be home by six, will you be home by six",
        "Book Club, tell the book club I finished it, I finished it",
        "Maria Lopez, tell them that the car is ready, the car is ready",
    )
    fun `sends his words without the name they are for`(
        sender: String,
        said: String,
        words: String,
    ) {
        val phone = inbox(from(sender))
        talkTo(phone, providers = reply) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-$sender" to words), phone.replied)
    }

    @Test
    fun `asks what to say when he only says to whom`() {
        val phone = inbox(from("Maria Lopez"))
        talkTo(phone, providers = reply) {
            say("let Maria know")
            assertEquals("What should I say?", question().text)
            say("the car is ready")
            ended()
        }
        assertEquals(listOf("to-Maria Lopez" to "the car is ready"), phone.replied)
    }

    @ParameterizedTest
    @CsvSource("reply to the last message saying see you there, Oscar", "answer the message from Nina saying see you there, Nina", "reply to Nina's text with see you there, Nina")
    fun `answers the message he points at`(
        said: String,
        sender: String,
    ) {
        val phone = inbox(from("Nina", at = 1), from("Oscar", at = 9))
        talkTo(phone, providers = reply) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-$sender" to "see you there"), phone.replied)
    }

    @ParameterizedTest
    @CsvSource(
        "tell Oscar I found his keys, oscar", "answer Oscar yes of course, oscar", "let Oscar know I'm outside, oscar", "write back to Oscar and say good luck, oscar",
        "reply to Oscar saying good luck, oscar", "tell my brother Nina is here, brother", "tell Oscar Nina is here, oscar", "send Oscar a thank you, oscar",
        "tell Oscar let's chat later, oscar",
    )
    fun `a reply to somebody who hasn't written goes to nobody`(
        said: String,
        who: String,
    ) {
        val phone = inbox(from("Nina", "Oscar is on his way"))
        talkTo(phone, providers = reply) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't find a notification from $who.", aloud.last())
        }
        assertEquals(emptyList<Any>(), phone.replied)
    }

    @ParameterizedTest
    @CsvSource("what did Oscar say, oscar", "did Oscar write back, oscar", "has Oscar answered yet, oscar", "read Oscar's message, oscar", "what does my sister want, sister", "is there anything from Oscar, oscar")
    fun `says there is nothing from him, and reads no one else's message`(
        said: String,
        who: String,
    ) = talkTo(inbox(from("Nina", "Oscar is on his way")), headset = true, providers = read) {
        say(said)
        assertTrue(ended() is JobResult.Failed)
        assertEquals(listOf("I couldn't find a notification from $who."), aloud)
        assertFalse(shown.any { "on his way" in it })
    }

    @ParameterizedTest
    @ValueSource(strings = ["what did I miss", "any new messages", "what does it say", "read me what came in", "did anyone write to me", "what's new in chat"])
    fun `reads what is there when he names nobody`(said: String) =
        talkTo(inbox(from("Nina", "see you on the train")), headset = true, providers = read) {
            say(said)
            ended()
            assertTrue("see you on the train" in aloud.joinToString(""), aloud.toString())
        }

    // 9. "The last" is not a person

    @ParameterizedTest
    @ValueSource(strings = ["read the last message", "read my latest message", "read the newest notification", "read me the last text"])
    fun `the last message is the newest one, whoever it is from`(said: String) =
        talkTo(inbox(from("Nina", "at last the photos are in", at = 1), from("Oscar", "the bread is warm", at = 9)), headset = true, providers = read) {
            say(said)
            ended()
            assertEquals("From Oscar: the bread is warm", aloud.joinToString("").trim())
        }

    // 6. A tap stays on the screen

    @ParameterizedTest
    @ValueSource(strings = ["tap on calendar", "please press on the calendar", "click calendar", "scroll down and tap on calendar", "select calendar"])
    fun `a tap is for what is on the screen, not for the app of that name`(said: String) {
        for (providers in listOf(emptyList(), listOf(taps("Calendar", harmless = true)))) {
            val phone = phone("a" to Page("com.example.other", "Share", rows = listOf("Calendar")))
            talkTo(phone, providers = providers) {
                say(said)
                ended()
            }
            assertEquals(emptyList<String>(), phone.opened)
            assertEquals(listOf("Calendar"), phone.tapped.distinct())
        }
    }

    // 7. One app to choose

    private val onePine =
        object : CommandDecisionProvider by Reads(IntentDecision.Kind.WHICH_APP) {
            override suspend fun decideIntent(request: IntentRequest) =
                DecisionResult.Ok(IntentDecision(IntentDecision.Kind.WHICH_APP, similar = listOf("com.example.pine")))
        }

    @ParameterizedTest
    @CsvSource("yes, true", "yeah, true", "yes please, true", "pine note, true", "no, false", "nope, false", "something else, false")
    fun `yes or no answers a question about one app`(
        answer: String,
        opens: Boolean,
    ) {
        val phone = phone("a" to Page(FakePhone.HOME, "Home"))
        talkTo(phone, providers = listOf(onePine)) {
            say("that note thing with the tree")
            assertEquals("Did you mean Pine Note?", question().text)
            say(answer)
            ended()
        }
        assertEquals(if (opens) listOf("Pine Note") else emptyList(), phone.opened)
    }

    // 8. Every word he dictates

    @ParameterizedTest
    @ValueSource(
        strings = [
            "I put the charger in the box", "meet us in the hotel bar", "we are sitting on the bar", "parking is hard in that area", "there is a nest in the letter box",
            "they live in a quiet area",
        ],
    )
    fun `a box or a bar in what he dictates is not a field`(words: String) {
        val phone = phone("a" to Page("com.example.chat", "Chat", fields = listOf("Message")))
        talkTo(phone) {
            say("type $words")
            ended()
        }
        assertEquals(listOf("Message" to words), phone.typed)
    }

    @ParameterizedTest
    @CsvSource(
        "type cheap flights in the search bar, Search, cheap flights",
        "type cheap flights in the text box, Search, cheap flights",
        "write cheap flights in the search box, Search, cheap flights",
        "type cheap flights into the box, Search, cheap flights",
    )
    fun `a box or a bar that is on the screen is a field`(
        said: String,
        field: String,
        words: String,
    ) {
        val phone = phone("a" to Page("com.example.web", "Web", fields = listOf("Search")))
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(listOf(field to words), phone.typed)
    }

    @Test
    fun `putting something in a box is not dictation`() {
        val phone = phone("a" to Page("com.example.chat", "Chat", fields = listOf("Message")))
        talkTo(phone) {
            say("put the old phone in the box")
            delay(100)
        }
        assertEquals(emptyList<Any>(), phone.typed)
        assertNull(InstantCommands.match("put the old phone in the box"))
    }

    // From CodeRabbit's second pass

    @Test
    fun `what he dictates is never part of what a model is asked`() {
        val asked = mutableListOf<String>()
        val model =
            object : CommandDecisionProvider by Reads(
                IntentDecision.Kind.SCREEN_TASK,
                { request ->
                    asked += request.goal
                    StepDecision(StepAction.CLICK_NODE, targetNodeId = request.controls.first().element.id, harmless = true)
                },
            ) {
                override suspend fun decideIntent(request: IntentRequest): DecisionResult<IntentDecision> {
                    asked += request.utterance
                    return DecisionResult.Ok(IntentDecision(IntentDecision.Kind.SCREEN_TASK))
                }
            }
        for (said in listOf("type the dentist moved me to Monday", "type the dentist moved me to Monday into the notes field")) {
            val phone =
                phone(
                    "a" to Page("com.example.chat", "Chat", rows = listOf("Start"), leadsTo = mapOf("Start" to "b")),
                    "b" to Page("com.example.chat", "Chat", heading = "New", fields = listOf("Notes")),
                )
            talkTo(phone, providers = listOf(model)) {
                say(said)
                ended()
            }
            assertEquals(listOf("Notes" to "the dentist moved me to Monday"), phone.typed)
        }
        assertTrue(asked.isNotEmpty())
        assertFalse(asked.any { "dentist" in it || "Monday" in it }, asked.toString())
    }

    @Test
    fun `what he dictates around a question is not part of what a model is asked either`() {
        val asked = mutableListOf<AnswerRequest>()
        val model =
            object : CommandDecisionProvider by Reads(IntentDecision.Kind.SCREEN_TASK) {
                override suspend fun readAnswer(request: AnswerRequest): DecisionResult<AnswerReading> {
                    asked += request
                    return DecisionResult.Ok(AnswerReading.Option(1))
                }
            }
        val phone = phone("a" to Page("com.example.mail", "Mail", fields = listOf("Subject", "Message")))
        talkTo(phone, providers = listOf(model)) {
            say("type lunch is on the terrace")
            question()
            say("the lower one please")
            ended()
            say("type my blood test is on Friday")
            val before = question()
            say("type the dentist moved me to Monday")
            withTimeout(5_000) { questions.current.first { it != null && it.id != before.id } }
            say("type it into the second one")
            ended(3)
        }
        assertEquals(listOf("Message" to "lunch is on the terrace", "Message" to "the dentist moved me to Monday"), phone.typed)
        assertEquals(listOf("the lower one please"), asked.map { it.said })
        assertEquals(listOf(null), asked.map { it.earlier })
    }

    @ParameterizedTest
    @ValueSource(strings = ["Compose", "Search", "New note", "Write a message"])
    fun `finds the way to a field without a model`(row: String) {
        val phone =
            phone(
                "a" to Page("com.example.chat", "Chat", rows = listOf("Archive", row, "Nina, new message about the note"), leadsTo = mapOf(row to "b")),
                "b" to Page("com.example.chat", "Chat", heading = "Page", fields = listOf("Text")),
            )
        talkTo(phone) {
            say("type running ten minutes late")
            ended()
        }
        assertEquals(listOf(row), phone.tapped)
        assertEquals(listOf("Text" to "running ten minutes late"), phone.typed)
    }

    @Test
    fun `a page that didn't open is not found`() {
        val phone = phone("a" to Page(FakePhone.SETTINGS, "Settings", rows = listOf("Sound", "Battery usage")))
        talkTo(phone) {
            say("find battery usage in settings")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I tapped Battery usage, but nothing changed on the screen.", aloud.last())
            say("tap battery usage")
            assertEquals(JobResult.Done("Tapped Battery usage."), ended(2))
        }
    }

    @ParameterizedTest
    @CsvSource("app manager, App Manager", "the app manager, App Manager", "manager, Manager", "the daily, The Daily", "daily, Daily", "clock app, Clock")
    fun `an app's own name comes before what may be left out of it`(
        said: String,
        opens: String,
    ) {
        val apps = listOf("Manager", "App Manager", "Daily", "The Daily", "Clock").map { InstalledApp("com.example." + it.filter(Char::isLetter), it) }
        assertEquals(opens, (AppMatcher.match(said, apps) as? AppMatch.Single)?.app?.name)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "Reply to Nina saying are you home yet? | Nina | are you home yet?",
            "Reply to that last one saying I'm in! | Oscar | I'm in!",
            "Reply to Oscar that we leave with the early train. | Oscar | we leave with the early train.",
        ],
    )
    fun `a reply keeps every word and mark after the person`(
        said: String,
        who: String,
        words: String,
    ) {
        assertEquals(InstantCommand.ReplyNotification, InstantCommands.match(said))
        val phone = inbox(from("Nina", at = 1), from("Oscar", at = 9))
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(listOf("to-$who" to words), phone.replied)
    }

    @Test
    fun `asks which one when the model on the Mac names two apps at once`() =
        runBlocking {
            val server = MockWebServer()
            val answer = """{\"kind\":\"open_app\",\"app\":\"Notes\"}"""
            repeat(2) { server.enqueue(MockResponse(body = """{"message":{"content":"$answer"}}""")) }
            server.start()
            try {
                val config = CommandConfig(ollamaUrl = server.url("/").toString())
                val twins = listOf(InstalledApp("com.example.one", "Notes"), InstalledApp("com.example.two", "Notes"))

                suspend fun read(apps: List<InstalledApp>) =
                    (OllamaProvider({ config }).decideIntent(IntentRequest("could I use notes", apps)) as DecisionResult.Ok).value
                assertEquals(IntentDecision.Kind.WHICH_APP, read(twins).kind)
                assertEquals("com.example.one", read(twins.take(1)).targetPackage)
            } finally {
                server.close()
            }
        }
}
