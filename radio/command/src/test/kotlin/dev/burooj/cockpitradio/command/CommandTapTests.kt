package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.TapRisk
import dev.burooj.cockpitradio.contract.TapRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random

/** Nothing is tapped unasked unless something says that it is harmless. */
class CommandTapTests {
    private val apps = mapOf(FakePhone.SETTINGS to "Settings", "com.example.chat" to "Messages", "com.example.mail" to "Mail")

    private fun phone(
        vararg pages: Pair<String, Page>,
        failing: Set<String> = emptySet(),
        cancelled: Set<String> = emptySet(),
    ) = FakePhone(apps, mapOf(*pages), pages.first().first, failing = failing, cancelled = cancelled)

    private fun row(
        title: String,
        below: String? = null,
    ) = Page("com.example.other", "Page", rows = listOf(title), details = below?.let { mapOf(title to it) }.orEmpty())

    /** A model that picks [row] and says nothing about what tapping it does. */
    private fun picks(row: String) =
        Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
            request.controls.firstOrNull { it.title == row }?.let { StepDecision(StepAction.CLICK_NODE, targetNodeId = it.element.id) }
                ?: StepDecision(StepAction.NOT_HERE)
        }

    /** A model that taps the only row there is, once. */
    private fun onlyRow(harmless: Boolean = false) =
        Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
            if (request.tapped.isEmpty()) StepDecision(StepAction.CLICK_NODE, targetNodeId = request.controls.single().element.id, harmless = harmless) else StepDecision(StepAction.DONE, there = 1.0)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Empty trash", "Subscribe", "Place order", "Factory data reset", "Start over", "Merge contacts", "Leave group", "Go live", "Accept", "Deactivate line",
            "Brolk", "Zenfry the wumple", "Löschen", "続ける",
        ],
    )
    fun `asks before anything nobody vouched for, with or without a line under it`(title: String) {
        for (below in listOf(null, "Everything you kept here goes with it")) {
            for (providers in listOf(emptyList(), listOf(picks(title)))) {
                val phone = phone("a" to row(title, below))
                talkTo(phone, providers = providers) {
                    say("tap $title")
                    val question = question()
                    assertTrue(title in question.text, question.text)
                    assertEquals(emptyList<String>(), phone.tapped)
                    say("no")
                    ended()
                }
                assertEquals(emptyList<String>(), phone.tapped)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["Battery", "Display", "About phone", "Sounds and vibration", "Accounts and backup", "Storage", "Language and keyboard"])
    fun `goes to an ordinary page without a question, also offline`(title: String) {
        val phone = phone("a" to row(title, "See more"))
        talkTo(phone) {
            say("tap $title")
            ended()
        }
        assertEquals(listOf(title), phone.tapped.distinct())
    }

    /** Every name a row has counts, and a picture's comes first. */
    @ParameterizedTest
    @CsvSource("Leave group, Info", "Zenfry, Settings", "Info, Zenfry", "Leave group, ")
    fun `an ordinary picture vouches for nothing beside it`(
        title: String,
        icon: String?,
    ) {
        val page = Page("com.example.other", "Page", rows = listOf(title), icons = icon?.let { mapOf(title to it) }.orEmpty())
        val phone = phone("a" to page)
        talkTo(phone) {
            say("tap $title")
            val question = question()
            assertTrue(title in question.text, question.text)
            assertTrue(icon.orEmpty() in question.text, question.text)
            say("no")
            ended()
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `an ordinary row with an ordinary picture needs no question`() {
        val phone = phone("a" to Page("com.example.other", "Page", rows = listOf("Storage"), icons = mapOf("Storage" to "Settings")))
        talkTo(phone) {
            say("tap storage")
            ended()
        }
        assertEquals(listOf("Storage"), phone.tapped.distinct())
    }

    /** A review's list of what only leads somewhere. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Display", "Wi-Fi", "Bluetooth", "Sounds and vibration", "Notifications", "Battery", "Storage", "Apps", "General management", "Accessibility", "About phone",
            "Software update", "Connections", "Wallpaper and style", "Advanced features", "Digital Wellbeing and parental controls", "Privacy", "Security and privacy",
            "Accounts and backup", "Modes and Routines", "Google", "Lock screen and AOD", "Home screen", "Device care", "Tips and user manual", "Themes",
            "Safety and emergency", "Samsung account", "New message", "Search", "Chats", "Calls", "Updates", "Starred", "Archived", "Library", "Playlists", "Episodes",
            "Show more", "See all", "Posts", "Downloads",
        ],
    )
    fun `what only leads somewhere needs no question, also offline`(title: String) = assertTrue(OnDeviceRulesProvider.isPlainPlace(TapRow(listOf(title))))

    /** Words that are ordinary in one place and an order in another. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Next", "Update", "Update now", "Call", "Emergency", "Emergency call", "Reply", "Continue", "OK", "Done", "Allow", "Edit", "Order history", "Purchases", "Reset", "Trash",
            "Payments", "Subscriptions", "Sent", "Deleted items", "Remove ads", "See all and leave", "Show", "All", "Archive", "Star",
        ],
    )
    fun `what may do something is still asked about offline`(title: String) = assertFalse(OnDeviceRulesProvider.isPlainPlace(TapRow(listOf(title))))

    // P5
    @Test
    fun `says that it couldn't tap what it found`() =
        talkTo(phone("a" to row("Display", "Brightness and font"), failing = setOf("click_node"))) {
            say("tap display")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't tap Display.", aloud.last())
        }

    // P7
    @ParameterizedTest
    @CsvSource("tap on messages, OPEN_APP", "tap the messages app, OPEN_APP", "press messages, SCREEN_TASK", "click on messages, WHICH_APP", "select messages, APP_MISSING")
    fun `a tap stays on the screen, whatever app the model thinks of`(
        said: String,
        kind: IntentDecision.Kind,
    ) {
        val model =
            object : CommandDecisionProvider by OnDeviceRulesProvider() {
                override val id = "reads"

                override suspend fun decideIntent(request: IntentRequest) =
                    DecisionResult.Ok(IntentDecision(kind, targetPackage = "com.example.chat", similar = listOf("com.example.chat")))
            }
        val phone = phone("a" to row("Messages"))
        talkTo(phone, providers = listOf(model)) {
            say(said)
            ended()
        }
        assertEquals(emptyList<String>(), phone.opened)
        assertEquals(listOf("Messages"), phone.tapped.distinct())
    }

    // P9
    @ParameterizedTest
    @CsvSource("scroll down, scroll", "go home, press_home", "what's my battery, get_battery", "set a timer for five minutes, send_intent", "open mail, open_app")
    fun `says so when the phone stops what he asked for`(
        said: String,
        tool: String,
    ) = talkTo(phone("a" to row("Display"), cancelled = setOf(tool))) {
        say(said)
        assertEquals(JobResult.Cancelled, ended())
        assertEquals(listOf("The phone stopped that, so it isn't finished."), aloud)
    }

    // Whether somebody vouches for a tap

    @Test
    fun `offline, only the words of ordinary places are vouched for`() {
        val risky = OnDeviceRulesProvider.PLAIN_PLACES.filter(TapRisk::inName)
        assertEquals(emptyList<String>(), risky)
        val random = Random(113)
        repeat(300) {
            val made = (0..random.nextInt(2, 8)).map { ('a'..'z').random(random) }.joinToString("")
            val places = OnDeviceRulesProvider.PLAIN_PLACES.shuffled(random).take(random.nextInt(3))
            val label = (places + made).shuffled(random).joinToString(" ")
            assertEquals(made in OnDeviceRulesProvider.PLAIN_PLACES, OnDeviceRulesProvider.isPlainPlace(TapRow(listOf(label))), label)
        }
        for (phrase in OnDeviceRulesProvider.PLAIN_PHRASES) {
            assertFalse(TapRisk.inName(phrase), phrase)
            for (label in listOf("$phrase brolk", "brolk $phrase")) assertFalse(OnDeviceRulesProvider.isPlainPlace(TapRow(listOf(label))), label)
        }
        assertFalse(OnDeviceRulesProvider.isPlainPlace(TapRow(listOf("Storage", "Brolk"))))
        assertFalse(OnDeviceRulesProvider.isPlainPlace(TapRow(emptyList(), id = "settings")))
        assertFalse(OnDeviceRulesProvider.isPlainPlace(TapRow(listOf("Storage"), under = listOf("Tap to delete what you don't need"))))
    }

    @ParameterizedTest
    @CsvSource("jev, 0.0, true", "jev, 0.2, true", "jev, 0.21, false", "jev, 0.9, false", "jev, null, false", "jev, , false", "gemini-paid, 0.0, false")
    fun `Jev vouches for a tap only when it says so, and a model nobody measured never does`(
        id: String,
        risky: String?,
        harmless: Boolean,
    ) {
        val answer = if (risky == null) "" else """,{"name":"risky","kind":"predicate","probability":$risky}"""
        val body =
            """{"provider":"jev","model":"jev","ms":9,"answers":[{"name":"next","kind":"choice","choice":"Zorble","probabilities":{"Zorble":0.97},"confidence":0.97},""" +
                """{"name":"prompt_injection","kind":"predicate","probability":0.01}$answer]}"""
        val step = answered(body) { config -> ModelServiceProvider(id, "Model", trainsOnInput = false, configProvider = { config }) }
        assertEquals(StepAction.CLICK_NODE, step.action)
        assertEquals(harmless, step.harmless)
    }

    /** It is too small to know: it called half of the risky ones harmless. */
    @ParameterizedTest
    @CsvSource("Zorble, false", "Unlock front door, false", "Battery and storage, true")
    fun `the model on the Mac vouches for nothing, whatever it says`(
        label: String,
        harmless: Boolean,
    ) {
        val said = JsonPrimitive("""{"tap":1,"risky":false,"harmless":true}""")
        val step = answered("""{"message":{"content":$said}}""", label) { config -> OllamaProvider({ config }) }
        assertEquals(StepAction.CLICK_NODE, step.action)
        assertEquals(harmless, step.harmless)
    }

    private fun answered(
        body: String,
        label: String = "Zorble",
        provider: (CommandConfig) -> CommandDecisionProvider,
    ): StepDecision =
        runBlocking {
            val server = MockWebServer()
            server.enqueue(MockResponse(body = body))
            server.start()
            try {
                val url = server.url("/").toString()
                val screen =
                    ScreenParser.parse(
                        "app:com.ex activity:.Main\nscreen:1080x2400\nnode_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                            "b1\tandroid.widget.Button\t$label\t-\t-\t0,500,100,600\ton,clk,ena",
                    )
                val config = CommandConfig(modelServiceUrl = url.trimEnd('/'), modelServiceKey = "k", ollamaUrl = url)
                (provider(config).decideStep(StepRequest("tap zorble", snapshot = screen, controls = Controls.on(screen))) as DecisionResult.Ok).value
            } finally {
                server.close()
            }
        }

    // P8: what may change while he answers, and what may not

    private fun switches(
        title: String,
        vararg below: String,
    ) = Page("com.example.other", "Page", rows = below.map { title }, details = below.withIndex().associate { (at, line) -> "$at" to line }, switches = setOf(title))

    private fun yesAfter(
        before: Page,
        after: Page,
        said: String,
        answer: String = "yes",
    ): FakePhone {
        val phone = phone("a" to before, "b" to after)
        talkTo(phone) {
            say(said)
            question()
            phone.goTo("b")
            say(answer)
            ended()
        }
        return phone
    }

    @Test
    fun `a yes still counts when a number under the row ticked`() {
        val phone = yesAfter(switches("Data saver", "1.2 GB left"), switches("Data saver", "1.1 GB left"), "tap data saver")
        assertEquals(listOf("Data saver"), phone.tapped)
    }

    @Test
    fun `a yes doesn't count when the words under the row changed`() {
        val phone = yesAfter(switches("Data saver", "For this phone"), switches("Data saver", "For everyone"), "tap data saver")
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `an answer still counts when only the line that says who is online changed`() {
        fun chat(
            name: String,
            status: String,
        ) = Page("com.example.chat", "Chat", heading = name, status = status, fields = listOf("Subject", "Message"))
        val same = yesAfter(chat("Mia", "online"), chat("Mia", "last seen today at 9:41"), "type see you at six", "Message")
        assertEquals(listOf("Message" to "see you at six"), same.typed)
        val other = yesAfter(chat("Mia", "online"), chat("Tom", "online"), "type see you at six", "Message")
        assertEquals(emptyList<Any>(), other.typed)
    }

    @Test
    fun `what was called harmless is looked at again, and not tapped when it is something else by then`() {
        val phone = phone("a" to row("Profile", "Your picture"), "b" to row("Profile", "Signs everybody out"))
        val seen = mutableListOf<List<String>>()
        val slow =
            Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
                val there = request.controls.single()
                seen += there.row.under
                // The page changes while the model is thinking
                if (seen.size == 1) phone.goTo("b")
                if (seen.size == 1) StepDecision(StepAction.CLICK_NODE, targetNodeId = there.element.id, harmless = true) else StepDecision(StepAction.NOT_HERE)
            }
        talkTo(phone, providers = listOf(slow)) {
            say("show my picture")
            ended()
        }
        assertEquals(listOf(listOf("Your picture"), listOf("Signs everybody out")), seen.take(2))
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `what nobody vouched for is looked at again as well, before he is asked about something else`() {
        val phone = phone("a" to row("Archive chat"), "b" to row("Leave group"))
        var looks = 0
        val slow =
            Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
                val there = request.controls.single()
                looks++
                if (looks == 1) phone.goTo("b")
                if (there.title == "Archive chat") StepDecision(StepAction.CLICK_NODE, targetNodeId = there.element.id) else StepDecision(StepAction.NOT_HERE)
            }
        talkTo(phone, providers = listOf(slow)) {
            say("archive the chat")
            assertTrue(ended() is JobResult.Failed)
            assertEquals(null, questions.current.value)
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    /** The phone tools read the screen after Command does, and he says yes to what they saw. */
    @Test
    fun `says all of what was tapped when it only begins like what it meant to tap`() {
        val phone = phone("a" to row("Delete"), "b" to row("Delete all"))
        phone.before = { if (it.name == "click_node") phone.goTo("b") }
        talkTo(phone, providers = listOf(onlyRow())) {
            say("tap delete")
            assertEquals("Tap “Delete all” in Page?", question().text)
            say("yes")
            ended()
            assertEquals("Tapped Delete all.", shown.last())
        }
        assertEquals(listOf("Delete all"), phone.tapped)
    }

    /** "New" is only a badge, and the row is about sending money. */
    @ParameterizedTest
    @ValueSource(strings = ["offline", "doubted", "vouched for"])
    fun `a badge before the title doesn't stand for the row`(how: String) {
        val phone = phone("a" to row("New", "Send money"))
        talkTo(phone, providers = if (how == "offline") emptyList() else listOf(onlyRow(harmless = how == "vouched for"))) {
            say("tap send money")
            assertEquals("Tap “Send money” in Page?", question().text)
            say("no")
            ended()
            assertEquals("Okay, I didn't tap Send money.", shown.last())
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `says what was tapped, and not what it meant to tap`() {
        val phone = phone("a" to row("Archive chat"), "b" to row("Leave group"))
        phone.before = { if (it.name == "click_node") phone.goTo("b") }
        talkTo(phone, providers = listOf(onlyRow())) {
            say("archive the chat")
            assertTrue("Leave group" in question().text)
            say("yes")
            ended()
            assertEquals("Tapped Leave group.", shown.last())
        }
        assertEquals(listOf("Leave group"), phone.tapped)
    }

    /** "Which one?", answered in words that only a model understands. */
    @ParameterizedTest
    @CsvSource("Leave group, true", "Battery, false")
    fun `a pick that a model read out of his words is not his yes`(
        meant: String,
        asks: Boolean,
    ) {
        val rows = listOf("Archive chat", meant)
        val asksWhich =
            Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
                if (request.tapped.isEmpty()) StepDecision(StepAction.ASK, candidates = request.controls.map { it.element.id }) else StepDecision(StepAction.DONE, there = 1.0)
            }
        val model =
            object : CommandDecisionProvider by asksWhich {
                override suspend fun readAnswer(request: AnswerRequest) = DecisionResult.Ok(AnswerReading.Option(1))
            }
        val phone = phone("a" to Page("com.example.other", "Page", rows = rows))
        talkTo(phone, providers = listOf(model)) {
            say("do the thing with the chat")
            assertEquals("Did you mean Archive chat or $meant?", question().text)
            say("hmm the lower of them I guess")
            if (asks) {
                withTimeout(5_000) { questions.current.first { it != null && "Did you mean" !in it.text } }
                assertEquals(emptyList<String>(), phone.tapped)
                say("no")
            }
            ended()
        }
        assertEquals(if (asks) emptyList() else listOf(meant), phone.tapped)
    }

    /** In a list of chats the message can be in the name of the row. */
    @Test
    fun `asks which one without saying a message out loud`() {
        val rows = listOf("Mia, the doctor called, 9:41", "Mia Berg, see you at the clinic")
        val model = Reads(IntentDecision.Kind.SCREEN_TASK) { request -> StepDecision(StepAction.ASK, candidates = request.controls.map { it.element.id }) }
        talkTo(phone("a" to Page("com.example.chat", "Chats", rows = rows)), providers = listOf(model)) {
            say("open the chat with Mia")
            val question = question()
            assertTrue(rows.all { it in question.text }, question.text)
            assertEquals("Did you mean the first one or the second one?", question.aloud)
            assertEquals(listOf("the first one", "the second one"), question.options.map { it.label })
            say("stop")
            ended()
        }
    }

    @Test
    fun `says that it couldn't tap a chat without saying the message in it`() =
        talkTo(phone("a" to row("Mia, the doctor called, 9:41"), failing = setOf("click_node")), providers = listOf(picks("Mia, the doctor called, 9:41"))) {
            say("open the chat with Mia")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't tap that.", aloud.last())
        }

    // The app he names before what to tap, offline

    @ParameterizedTest
    @ValueSource(strings = ["open settings and tap battery", "go to settings and then tap battery", "open the settings and press battery"])
    fun `opens the app he names first and taps there, also offline`(said: String) {
        val pages = mapOf("chat" to Page("com.example.chat", "Chats", rows = listOf("Battery")), "settings" to Page(FakePhone.SETTINGS, "Settings", rows = listOf("Battery")))
        val phone = FakePhone(apps, pages, "chat", onOpen = mapOf(FakePhone.SETTINGS to "settings"))
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(listOf("Settings"), phone.opened.distinct())
        assertEquals(listOf("Battery"), phone.tapped.distinct())
    }

    @ParameterizedTest
    @ValueSource(strings = ["tap battery", "tap mail", "tap on battery"])
    fun `stays on the screen when he only names what to tap, also offline`(said: String) {
        val phone = phone("a" to row(said.removePrefix("tap ").removePrefix("on ").replaceFirstChar(Char::uppercase)))
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(emptyList<String>(), phone.opened)
        assertEquals(1, phone.tapped.distinct().size)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "check my phone and tap ok |", "look at the phone and tap ok |", "open my phone and tap ok |", "go to this phone and tap ok |", "read the messages and tap reply |",
            "show the messages and press reply |", "find the phone number and tap call |", "wait for messages and tap ok |",
            "open phone and tap keypad | Phone", "open the phone app and tap keypad | Phone", "go to messages and tap compose | Messages", "open my messages and tap compose | Messages",
            "please open Messages then press compose | Messages", "launch settings and tap battery | Settings",
            "open up settings and tap battery | Settings", "bring up settings and tap battery | Settings", "pull up my messages and tap compose | Messages",
            "take me to settings and tap battery | Settings", "start messages and tap compose | Messages", "launch the settings then tap battery | Settings",
            "wait for it to start and tap ok |", "press start then tap messages |",
        ],
    )
    fun `only an app he wants opened is where he wants the tap, offline`(
        said: String,
        app: String?,
    ) = runBlocking {
        val installed = listOf("Phone", "Messages", "Settings").map { InstalledApp("com.example.$it", it) }
        val intent = (OnDeviceRulesProvider().decideIntent(IntentRequest(said, installed)) as DecisionResult.Ok).value
        assertEquals(IntentDecision.Kind.SCREEN_TASK, intent.kind)
        assertEquals(app?.let { "com.example.$it" }, intent.targetPackage)
    }

    /** A model that calls everything done as soon as it sees it. */
    private val seesIt = Reads(IntentDecision.Kind.SCREEN_TASK) { StepDecision(StepAction.DONE, there = 1.0) }

    @ParameterizedTest
    @ValueSource(strings = ["tap send", "tap the send button", "please press Send.", "click on send"])
    fun `a button he wants tapped isn't done because it is there`(said: String) {
        val phone = phone("a" to Page("com.example.other", "Page", rows = listOf("Attach", "SEND")))
        talkTo(phone, providers = listOf(seesIt)) {
            say(said)
            assertTrue("SEND" in question().text)
            assertEquals(emptyList<String>(), phone.tapped)
            say("yes")
            assertEquals("Tapped SEND.", (ended() as JobResult.Done).text)
        }
        assertEquals(listOf("SEND"), phone.tapped)
    }

    @ParameterizedTest
    @CsvSource("tap battery, Battery usage", "show me the send button, SEND", "find send, SEND")
    fun `what he only wants to see is done when it is there`(
        said: String,
        row: String,
    ) {
        val phone = phone("a" to Page("com.example.other", "Battery", rows = listOf(row)))
        talkTo(phone, providers = listOf(seesIt)) {
            say(said)
            assertEquals("That's on the screen now.", (ended() as JobResult.Done).text)
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    // "Put … in the search box", before there is one

    private fun shop() =
        phone(
            "a" to Page("com.example.other", "Shop", rows = listOf("Search", "Old phones"), leadsTo = mapOf("Search" to "b", "Old phones" to "c")),
            "b" to Page("com.example.other", "Search", fields = listOf("Search")),
            "c" to Page("com.example.other", "Old phones", fields = listOf("Message")),
        )

    /** Goes to [row], and is there once a page has opened. */
    private fun goesTo(row: String) =
        Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
            if (request.tapped.isNotEmpty()) StepDecision(StepAction.DONE, there = 1.0) else StepDecision(StepAction.CLICK_NODE, targetNodeId = request.controls.first { it.title == row }.element.id, harmless = true)
        }

    @Test
    fun `puts his words in the field he named once it has opened`() {
        val phone = shop()
        talkTo(phone, providers = listOf(goesTo("Search"))) {
            say("put cheap flights in the search box")
            ended()
            assertEquals("Typed “cheap flights”.", aloud.last())
        }
        assertEquals(listOf("Search" to "cheap flights"), phone.typed)
    }

    @ParameterizedTest
    @CsvSource("put the old phone in the box, Old phones", "put the old phone in the search box, Old phones", "put the old phone in the box, Search")
    fun `types nothing when the field he named isn't there, or he named none`(
        said: String,
        row: String,
    ) {
        val phone = shop()
        talkTo(phone, providers = listOf(goesTo(row))) {
            say(said)
            ended()
        }
        assertEquals(emptyList<Any>(), phone.typed)
    }

    // P6

    @Test
    fun `asks which field without saying what is written in them`() {
        val page = Page("com.example.mail", "Mail", fields = listOf("Subject", "Message"), drafts = mapOf("Message" to "the doctor called"))
        talkTo(phone("a" to page)) {
            say("type see you at six")
            val question = question()
            assertEquals("Which field: Subject or Message (“the doctor called”)?", question.text)
            assertEquals("Which field: Subject or Message?", question.aloud)
            assertEquals(listOf("Subject", "Message"), question.options.map { it.label })
            say("stop")
            ended()
            assertFalse(aloud.any { "doctor" in it }, aloud.toString())
        }
    }

    @Test
    fun `a field is called by its hint, and not by what is written in it`() {
        fun field(
            text: String,
            flags: String,
        ) = ScreenParser
            .parse(
                "app:com.ex activity:.Main\nscreen:1080x2400\nnode_id\tclass\ttext\tdesc\tres_id\tbounds\tflags\n" +
                    "f1\tandroid.widget.EditText\t$text\t-\t-\t0,500,100,600\t$flags",
            ).elements
            .single()
        val empty = field("Write a note", "on,clk,edt,ena,hnt")
        val written = field("the doctor called", "on,clk,edt,ena")
        assertEquals(listOf("Write a note"), Fields.names(listOf(empty)))
        assertEquals("", Fields.contents(empty))
        assertEquals(listOf("the field on the screen"), Fields.names(listOf(written)))
        assertEquals(listOf("Write a note", "the second one"), Fields.names(listOf(empty, written)))
        assertEquals(" (“the doctor called”)", Fields.contents(written))
    }

    @ParameterizedTest
    @CsvSource(
        "open settings and tap display, com.example.settings, com.example.settings", "tap display in settings, com.example.settings, com.example.settings",
        "tap settings, com.example.settings, ", "tap on messages, com.example.chat, ", "tap messages in settings, com.example.settings, com.example.settings",
        "tap display, com.example.settings, ",
    )
    fun `a tap is in the app he names besides, and otherwise on the screen`(
        said: String,
        thoughtOf: String,
        app: String?,
    ) {
        val all = apps.map { InstalledApp(it.key, it.value) }
        for (kind in listOf(IntentDecision.Kind.OPEN_APP, IntentDecision.Kind.SCREEN_TASK)) {
            val intent = IntentReading.staysOnScreen(IntentDecision(kind, targetPackage = thoughtOf), said, all)
            assertEquals(IntentDecision.Kind.SCREEN_TASK, intent.kind)
            assertEquals(app, intent.targetPackage)
        }
    }
}
