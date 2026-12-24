package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.Input
import dev.burooj.cockpitradio.contract.JobEvent
import dev.burooj.cockpitradio.contract.JobResult
import dev.burooj.cockpitradio.contract.WorkRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Ordinary sentences, as the phone's speech recognition writes them, from first word to what the phone did. No model is
 * reachable here, so this is also what Command can do offline.
 */
class SpokenRequestTests {
    private val apps =
        mapOf(
            FakePhone.SETTINGS to "Settings",
            FakePhone.CLOCK to "Clock",
            "com.example.pine" to "Pine Note",
            "com.example.pines" to "Pine Notes",
            "com.example.weather" to "Weather",
        )
    private val home = Page(FakePhone.HOME, "Home", rows = listOf("Phone", "Calendar", "Weather"))
    private val mail = Page("com.example.mail", "Compose", fields = listOf("Subject", "Message"))
    private val pages =
        mapOf(
            "home" to home,
            "mail" to mail,
            "note" to Page("com.example.note", "Note", fields = listOf("Write something")),
            "settings" to
                Page(
                    FakePhone.SETTINGS,
                    "Settings",
                    rows = listOf("Connections", "Sounds and vibration", "Display"),
                    below = "settings2",
                    leadsTo = mapOf("Display" to "display"),
                ),
            "settings2" to
                Page(
                    FakePhone.SETTINGS,
                    "Settings",
                    rows = listOf("Battery and device care", "Flight mode", "About phone"),
                    leadsTo = mapOf("About phone" to "about", "Battery and device care" to "battery"),
                    switches = setOf("Flight mode"),
                ),
            "about" to Page(FakePhone.SETTINGS, "About phone", rows = listOf("Software information")),
            "battery" to Page(FakePhone.SETTINGS, "Battery and device care", rows = listOf("Power saving")),
            "display" to Page(FakePhone.SETTINGS, "Display", rows = listOf("Screen timeout", "Font size")),
            "clock" to Page(FakePhone.CLOCK, "Alarm", rows = listOf("Add alarm")),
        )
    private val onOpen = mapOf(FakePhone.SETTINGS to "settings", FakePhone.CLOCK to "clock")

    private fun phone(
        start: String = "home",
        onOpen: Map<String, String> = this.onOpen,
        notifications: String = """{"notifications":[]}""",
        failing: Set<String> = emptySet(),
        slow: Set<String> = emptySet(),
        pages: Map<String, Page> = this.pages,
    ) = FakePhone(apps, pages, start, onOpen, notifications, failing, slow)

    // 1. Dictation keeps every word

    @ParameterizedTest
    @ValueSource(
        strings = [
            "see you on Friday", "I'll be there in ten minutes", "left your keys in the kitchen", "dinner is on me", "we ran into my old teacher",
            "put the bins out on Tuesday", "back in the office on Monday", "I'm in", "what a lovely message",
        ],
    )
    fun `types every word he says`(words: String) {
        val phone = phone("note")
        talkTo(phone) {
            say("type $words")
            ended()
        }
        assertEquals(listOf("Write something" to words), phone.typed)
    }

    @ParameterizedTest
    @CsvSource(
        "type see you on Friday into the subject box, Subject, see you on Friday",
        "type see you on Friday into subject, Subject, see you on Friday",
        "please write we land in Paris at noon in the message field, Message, we land in Paris at noon",
        "enter call the bank into the subject field, Subject, call the bank",
        "put two tickets on hold in the message box, Message, two tickets on hold",
        "write down buy two lemons in the subject box, Subject, buy two lemons",
        "type down by the river in the subject box, Subject, down by the river",
    )
    fun `types into the field he names, and leaves its name out`(
        said: String,
        field: String,
        words: String,
    ) {
        val phone = phone("mail")
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(listOf(field to words), phone.typed)
    }

    // 2. An answer is never typed

    @ParameterizedTest
    @CsvSource(
        "type running late into the email field, the message one, running late",
        "type lunch at one, Message, lunch at one",
        "write thanks for coming into the chat box, the second one, thanks for coming",
    )
    fun `asks which field, and types what he said first`(
        said: String,
        answer: String,
        words: String,
    ) {
        val phone = phone("mail")
        talkTo(phone) {
            say(said)
            assertEquals(listOf("Subject", "Message"), question().options.map { it.label })
            say(if (answer == "the message one") "the message" else answer)
            ended()
        }
        assertEquals(listOf("Message" to words), phone.typed)
    }

    @Test
    fun `an answer to what would you like me to do is a request, not something to type`() {
        val phone = phone("note")
        talkTo(phone) {
            say("open that thing")
            assertTrue("open that thing" in question().text)
            say("the clock")
            ended()
        }
        assertEquals(emptyList<Any>(), phone.typed)
        assertEquals(listOf("Clock"), phone.opened)
    }

    // 4. A cancelled job never starts

    @Test
    fun `a job cancelled before it runs does nothing`() =
        runBlocking {
            val phone = phone()
            val talk = Talk(phone, this)
            talk.engine.cancel("job-1")
            val events = withTimeout(2_000) { talk.engine.run(WorkRequest("job-1", "open the clock")).toList() }
            assertEquals(listOf(JobEvent.Finished(JobResult.Cancelled)), events)
            talk.session.cancelJob("t1")
            talk.session.send(Input.Words("t1", "go home", final = true, spoken = true))
            delay(100)
            assertEquals(emptyList<String>(), phone.calls.filter { it == "open_app" || it == "press_home" })
            talk.close()
        }

    // 5. Two notifications from one sender

    private val twoFromSam =
        """{"notifications":[""" +
            """{"notification_id":"old","app_name":"Chat","title":"Sam","text":"the code is 1111","timestamp":100,"actions":[{"action_id":"r-old","accepts_text":true}]},""" +
            """{"notification_id":"new","app_name":"Chat","title":"Sam","text":"the code is 2222","timestamp":200,"actions":[{"action_id":"r-new","accepts_text":true}]}]}"""

    @ParameterizedTest
    @CsvSource("the first one, 2222", "the second one, 1111", "second, 1111", "the first one please, 2222")
    fun `tells two messages from one person apart by their place`(
        answer: String,
        code: String,
    ) = talkTo(phone(notifications = twoFromSam), headset = true) {
        say("read the message from Sam")
        val question = question()
        assertEquals(listOf("the first one", "the second one"), question.options.map { it.label })
        assertFalse("1111" in question.text || "2222" in question.text)
        say(answer)
        ended()
        assertTrue(code in aloud.joinToString(""), aloud.toString())
    }

    @Test
    fun `without a headset the choices are on the screen, never in what is spoken`() {
        val phone = phone(notifications = twoFromSam)
        talkTo(phone) {
            say("reply to Sam saying on my way")
            val question = question()
            assertEquals(listOf("the first one", "the second one"), question.options.map { it.label })
            assertFalse("Sam" in question.text || "2222" in question.text, question.text)
            delay(30)
            assertTrue(shown.any { it.startsWith("1. Sam: the code is 2222") }, shown.toString())
            say("the second one")
            ended()
            assertTrue(aloud.none { "1111" in it || "2222" in it }, aloud.toString())
        }
        assertEquals(listOf("r-old" to "on my way"), phone.replied)
    }

    // 10. Something in an app he names

    @ParameterizedTest
    @ValueSource(
        strings = [
            "find about phone in settings", "find about phone and settings", "take me to about phone in the settings", "look for about phone on settings",
            "show me the about phone page inside settings", "find the about phone page and settings",
        ],
    )
    fun `opens the app he names first, then finds the page`(said: String) {
        val phone = phone()
        talkTo(phone) {
            say(said)
            assertTrue(ended() is JobResult.Done, shown.toString())
        }
        assertEquals(listOf("Settings"), phone.opened)
        assertEquals(listOf("About phone"), phone.tapped)
        assertEquals("about", phone.page)
    }

    @ParameterizedTest
    @ValueSource(strings = ["show me the display page in settings", "take me to connections in settings", "find sounds and vibration in settings"])
    fun `finds what is above the place where he last left the app`(said: String) {
        val opening = listOf("Connections", "Sounds and vibration").associateWith { it }
        val top = pages.getValue("settings")
        val phone =
            phone(
                onOpen = mapOf(FakePhone.SETTINGS to "settings2"),
                pages = pages + ("settings" to top.copy(leadsTo = top.leadsTo + opening)) + opening.mapValues { Page(FakePhone.SETTINGS, it.key) },
            )
        talkTo(phone) {
            say(said)
            assertTrue(ended() is JobResult.Done, aloud.toString())
        }
        assertEquals(1, phone.tapped.size, phone.tapped.toString())
    }

    @ParameterizedTest
    @CsvSource(
        "find the about phone page and settings, SCREEN_TASK", "look for the about phone page and settings, APP_MISSING",
        "show me about phone in the settings, SCREEN_TASK", "go to about phone in settings, APP_MISSING",
    )
    fun `opens the app he names even when the model missed it`(
        said: String,
        reading: IntentDecision.Kind,
    ) {
        val phone = phone()
        talkTo(phone, providers = listOf(Reads(reading, ::byRules))) {
            say(said)
            assertTrue(ended() is JobResult.Done, aloud.toString())
        }
        assertEquals(listOf("Settings"), phone.opened)
        assertEquals("about", phone.page)
    }

    @ParameterizedTest
    @ValueSource(strings = ["find the big photo on my phone", "is there a torch in this phone", "look for the newest file on the phone"])
    fun `on my phone is not about the app called Phone`(said: String) {
        val phoneApp = InstalledApp("com.example.dialer", "Phone")
        assertEquals(null, OnDeviceRulesProvider.appAtEnd(said, listOf(phoneApp)))
        assertEquals(phoneApp, OnDeviceRulesProvider.appAtEnd("find the keypad in the phone app", listOf(phoneApp)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "home"])
    fun `carries on after a wrong page that belonged to another app`(backTo: String) {
        val phone =
            phone(
                pages =
                    pages +
                        mapOf(
                            "settings" to pages.getValue("settings").copy(rows = listOf("Phone account"), leadsTo = mapOf("Phone account" to "account")),
                            "account" to Page("com.example.account", "Account", rows = listOf("Sign in"), backTo = backTo.ifEmpty { null }),
                        ),
            )
        talkTo(phone) {
            say("find about phone in settings")
            assertTrue(ended() is JobResult.Done, aloud.toString())
        }
        assertEquals("about", phone.page)
        assertEquals(listOf("Phone account", "About phone"), phone.tapped)
    }

    @Test
    fun `does not go back into the app over and over`() {
        val phone =
            phone(
                pages =
                    pages +
                        mapOf(
                            "settings" to Page(FakePhone.SETTINGS, "Settings", rows = listOf("Phone account"), leadsTo = mapOf("Phone account" to "account")),
                            "account" to Page("com.example.account", "Account", rows = listOf("Sign in"), backTo = "home"),
                        ),
            )
        talkTo(phone) {
            say("find about phone in settings")
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't find that in Settings. I heard “find about phone in settings”.", aloud.single())
        }
        assertEquals(1, phone.tapped.size, phone.tapped.toString())
    }

    @Test
    fun `does not call a page the closest when tapping it opened nothing`() {
        val phone = phone()
        val model =
            Reads(IntentDecision.Kind.SCREEN_TASK) { request ->
                val row = request.controls.firstOrNull { it.title == "Connections" }
                if (row != null) StepDecision(StepAction.CLICK_NODE, targetNodeId = row.element.id, harmless = true) else StepDecision(StepAction.NOT_HERE, there = 0.4)
            }
        talkTo(phone, providers = listOf(model)) {
            say("find mobile hotspot in settings")
            assertTrue(ended() is JobResult.Failed, shown.toString())
            assertTrue(aloud.single().startsWith("I couldn't find that"), aloud.toString())
        }
        assertEquals(listOf("Connections"), phone.tapped)
    }

    private suspend fun byRules(request: StepRequest) = (OnDeviceRulesProvider().decideStep(request) as DecisionResult.Ok).value

    @ParameterizedTest
    @ValueSource(strings = ["open the clock and settings", "launch clock and settings please", "can you open clock and the settings", "open the clock and then settings"])
    fun `opens both apps when he asks for two`(said: String) {
        val phone = phone()
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(listOf("Clock", "Settings"), phone.opened)
    }

    @ParameterizedTest
    @ValueSource(strings = ["find the podcasts page in settings", "take me to fingerprints and settings"])
    fun `says in his own words what it could not find, and never goes quiet`(said: String) {
        val phone = phone()
        talkTo(phone) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals("I couldn't find that in Settings. I heard “$said”.", aloud.single())
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }

    @Test
    fun `asks before it taps a switch, because it can't see which way it is`() {
        val phone = phone()
        talkTo(phone) {
            say("turn on flight mode in settings")
            assertTrue("Flight mode" in question().text)
            assertEquals(emptyList<String>(), phone.tapped)
            say("yes")
            ended()
        }
        assertEquals(listOf("Flight mode"), phone.tapped)
    }

    // 11. Ordinary ways to ask for an app

    @ParameterizedTest
    @ValueSource(
        strings = [
            "please open the app called pine", "can you open pine", "launch pine", "go to pine", "open up the pine app", "could you open the app pine please",
            "take me to pine", "open Pine Note", "launch the Pine Notes app",
        ],
    )
    fun `asks which of two similar apps, however he says it`(said: String) {
        val phone = phone()
        talkTo(phone) {
            say(said)
            val question = question()
            assertEquals("Did you mean Pine Note or Pine Notes?", question.text)
            assertEquals(emptyList<String>(), phone.opened)
            say("pine notes")
            ended()
        }
        assertEquals(listOf("Pine Notes"), phone.opened)
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = ["Note|Note|Notes", "Notes|Notes|Note", "Photo|Photos|"])
    fun `a last s can't be told by ear, so two apps that differ in it are asked about`(
        said: String,
        app: String,
        other: String?,
    ) {
        val apps = listOfNotNull(app, other, "Notebook").map { InstalledApp("com.example.$it", it) }
        val found = AppMatcher.match(said, apps)
        if (other == null) assertEquals(AppMatch.Single(apps[0]), found) else assertEquals(AppMatch.Ambiguous(apps.take(2)), found)
    }

    /** By ear "type this is great" has no colon, and then every word is his. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "Type this: blue river lantern seven | blue river lantern seven", "type the following: see you on Friday | see you on Friday", "type this is great | this is great",
            "type this, that and the other | this, that and the other", "type the following week works | the following week works", "type this week: no meetings | this week: no meetings",
        ],
    )
    fun `types what follows this and a colon, and otherwise every word`(
        said: String,
        typed: String,
    ) = assertEquals(typed, Dictation.read(said)?.on()?.text)

    // 12. An app he doesn't have

    @ParameterizedTest
    @CsvSource(
        "open the calculator, Calculator", "please launch the banking app, Banking", "can you open the app called podcasts, Podcasts",
        "start compass for me, Compass",
    )
    fun `says so when there is no such app, and stops`(
        said: String,
        name: String,
    ) {
        val phone = phone()
        talkTo(phone) {
            say(said)
            assertTrue(ended() is JobResult.Failed)
            assertEquals(listOf("I can't find an app called $name."), aloud)
        }
        assertEquals(emptyList<String>(), phone.tapped + phone.opened)
        assertFalse("scroll_node" in phone.calls)
    }

    @Test
    fun `does not say an app is missing when the list of apps could not be read`() =
        talkTo(phone(failing = setOf("list_apps"))) {
            say("open the clock")
            ended()
            assertEquals(listOf("I couldn't get the list of your apps, so I haven't opened anything."), aloud)
        }

    // 14. The word "type" was not heard

    @ParameterizedTest
    @ValueSource(strings = ["sci fi will be home at seven into the field", "typhi will be home at seven into the text field"])
    fun `asks what to type when the verb was lost, and types exactly that`(said: String) {
        val phone = phone("note")
        talkTo(phone) {
            say(said)
            assertEquals("What should I type?", question().text)
            say("go back home at seven")
            ended()
        }
        assertEquals(listOf("Write something" to "go back home at seven"), phone.typed)
    }

    @Test
    fun `stop works while it asks what to type`() {
        val phone = phone("note")
        talkTo(phone) {
            say("sci fi will be home at seven into the field")
            question()
            say("stop")
            assertEquals(JobResult.Cancelled, ended())
        }
        assertEquals(emptyList<Any>(), phone.typed)
    }

    @ParameterizedTest
    @ValueSource(strings = ["put the phone on the table", "write a long letter to my landlord", "tap into the search box"])
    fun `does not type what isn't dictation`(said: String) {
        val phone = phone("note")
        talkTo(phone) {
            say(said)
            ended()
        }
        assertEquals(emptyList<Any>(), phone.typed)
    }

    // While Radio is asking something

    @Test
    fun `a new request is not taken for the answer to a question`() {
        val phone = phone()
        talkTo(phone) {
            say("open pine")
            question()
            say("find about phone in settings")
            ended(2)
        }
        assertEquals(listOf("Settings"), phone.opened)
    }

    @ParameterizedTest
    @ValueSource(strings = ["yes", "the second one", "no thanks"])
    fun `an answer when nothing was asked is not something to look for on the screen`(said: String) {
        val phone = phone("settings")
        talkTo(phone) {
            say(said)
            assertTrue("What would you like me to do?" in question().text)
        }
        assertEquals(emptyList<String>(), phone.calls.filter { it != "list_apps" })
    }

    @Test
    fun `only his own yes is a yes`() {
        val phone = phone()
        talkTo(phone) {
            say("turn on flight mode in settings")
            val question = question()
            say("yesterday")
            delay(50)
            assertEquals(question, questions.current.value)
            assertEquals("Sorry, was that a yes or a no?", aloud.last())
            say("no thanks")
            ended()
        }
        assertEquals(emptyList<String>(), phone.tapped)
    }
}
