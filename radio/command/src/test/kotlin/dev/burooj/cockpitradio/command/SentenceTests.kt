package dev.burooj.cockpitradio.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random

/** The rule behind [Sentence], tried on names and sentences that nobody wrote a case for. */
class SentenceTests {
    private fun message(
        from: String,
        at: Long = 1,
        app: String = "Chat",
    ) = NotificationItem("$from$at", "com.example.chat", app, from, "hello", "", at, "to-$from")

    private val random = Random(113)
    private val starts = listOf("Br", "Kl", "Zor", "Vim", "Qua", "Dro", "Yel", "Fen", "Ost", "Gli")
    private val ends = listOf("onka", "ettu", "imba", "ulo", "arrix", "obbe", "ynda", "ezzo", "ukka", "olph")

    /** Names nobody has. */
    private val names = starts.flatMap { start -> ends.map { start + it } }.shuffled(random)

    /** {who} is whom it is for, and {other} is somebody else who comes up in it. */
    private val toSend =
        listOf(
            "tell {who} that {other} is here", "tell {who} {other} is here", "let {who} know {other} called", "ask {who} whether {other} is coming",
            "reply to {who} saying {other} is late", "reply to {who} on Chat saying {other} is late", "reply to {who} with {other} is late",
            "answer {who} {other} has it", "respond to {who} that {other} has it", "text {who} back that {other} has it", "message {who} about {other}",
            "send {who} a message saying ask {other}", "send a message to {who} saying ask {other}", "send a quick text to {who} and tell them {other} is here",
            "write {who} a note that {other} left", "write back to {who}'s message and say {other} left", "say hi to {who} from {other}",
            "say thank you to {who} and {other}", "please can you tell {who} {other} says hi", "hey radio text {who} I'm with {other}",
            "reply to the last message from {who} saying {other} is late", "reply on Chat to {who} saying {other} is late",
            "I want to tell {who} that {other} is here", "let me answer {who} that {other} is here", "inform {who} that {other} is out",
        )

    private val toRead =
        listOf(
            "what did {who} say about {other}", "read {who}'s message about {other}", "read the last message from {who} about {other}", "did {who} write that {other} is late",
            "any news from {who} or {other}", "what does {who} want from me and {other}", "has {who} answered {other}", "read me what {who} sent {other}",
            "is there something from {who} on Chat about {other}", "check whether {who} texted me and {other}", "read the message about {other} from {who}", "what's {who} saying to {other}",
        )

    /** {who} comes last, where it may be whom it is for as well as part of what he wants to say. */
    private val nameLast =
        listOf(
            "reply I'm late to {who}", "reply see you there to {who}", "answer yes I can to {who}", "respond okay then to {who}", "reply back I'm late to my {who}",
            "send a reply saying I'm late to {who}", "reply with okay to {who}", "reply that {other} is late to {who}", "reply I'm late to {who} on Chat",
            "answer see you at eight to {who} and {other}", "please reply I can't come to {who} please", "reply we are late to {who}'s group",
        )

    private fun String.about(
        who: String,
        other: String,
    ) = replace("{who}", who).replace("{other}", other)

    private fun Sentence.whom(template: String) = (if (template in toSend) toAnswer() else toRead()).whom

    /** Runs [check] on every sentence with many names, as speech recognition writes them: with capital letters and without. */
    private fun each(check: (template: String, said: String, who: String, other: String) -> Unit) {
        for (template in toSend + toRead) {
            repeat(TRIES) {
                val (who, other) = names.shuffled(random).take(2)
                val said = template.about(who, other)
                check(template, said, who, other)
                check(template, said.lowercase(), who, other)
            }
        }
    }

    @Test
    fun `whoever hasn't written is never taken for somebody else who comes up`() =
        each { template, said, who, other ->
            for (inbox in listOf(listOf(message(other)), listOf(message("$other Pine"), message("Anna Berg", 2)), listOf(message("Pine Club"), message(other)))) {
                assertEquals(Whom.Absent(who.lowercase()), Sentence(said, inbox).whom(template), said)
            }
        }

    @Test
    fun `whoever has written is found, and nobody else with them`() =
        each { template, said, who, other ->
            val his = message("$who Pine")
            when (val whom = Sentence(said, listOf(message(other, 9), his)).whom(template)) {
                is Whom.Named -> assertEquals(his, whom.items.first(), said)
                is Whom.Perhaps -> assertEquals(listOf(his), whom.items, said)
                else -> error("$said: $whom")
            }
        }

    /** A word that nobody thought of, wherever it stands, ends in "nothing from them". It never makes the next name count. */
    @Test
    fun `an unknown word before the name doesn't lead to somebody else`() =
        each { template, said, _, other ->
            val name = template.split(' ').indexOfFirst { "{who}" in it }
            val words = said.split(' ').toMutableList()
            words.add(random.nextInt(name + 1), "gromp")
            val twisted = words.joinToString(" ")
            val sentence = Sentence(twisted, listOf(message(other)))
            val whom = sentence.whom(template)
            // "Reply gromp to Hanna" may be all he wants to say, and only he can tell
            val asks = template in toSend && template.startsWith("re") && whom is Whom.Anybody && sentence.toAnswer().doubtful
            assertTrue(whom is Whom.Absent || whom is Whom.Unclear || asks, "$twisted: $whom")
        }

    /** "Tell Tom's sister" is not for Tom. */
    @Test
    fun `somebody who is only known through whoever has written is asked about`() =
        each { template, _, who, other ->
            for (relation in listOf("sister", "gromp", "flat mate", "new gromp")) {
                val said = template.about("$who's $relation", other)
                for (words in listOf(said, said.lowercase())) {
                    val whom = Sentence(words, listOf(message(who))).whom(template)
                    assertTrue(whom !is Whom.Named && whom !is Whom.Anybody, "$words: $whom")
                }
            }
        }

    /** Nothing marks where what he wants to say ends, so it is never certain, whether that name has written or not. */
    @Test
    fun `a name at the end is never passed over for whoever has written`() {
        for (template in nameLast) {
            repeat(TRIES) {
                val (who, other) = names.shuffled(random).take(2)
                for (said in listOf(template.about(who, other), template.about(who, other).lowercase())) {
                    for (inbox in listOf(listOf(message("Anna")), listOf(message(other)), listOf(message(who)), listOf(message("Anna"), message("$who Pine", 2)))) {
                        val meant = Sentence(said, inbox).toAnswer()
                        val whom = meant.whom as Whom.Anybody
                        assertTrue(meant.doubtful, said)
                        assertEquals(inbox.filter { it.title.startsWith(who) }, whom.mentioned, said)
                        assertTrue(said.endsWith(meant.words!!) && who.lowercase() in meant.words.lowercase(), "$said: ${meant.words}")
                    }
                }
            }
        }
    }

    private enum class Goes { STRAIGHT, ASKED, REFUSED }

    /** What becomes of [words] as an answer to Anna, the only one who has written. It never changes them. */
    private fun goes(
        lead: String,
        words: String,
    ): Goes {
        val meant = Sentence("$lead $words", listOf(message("Anna"))).toAnswer()
        if (meant.whom !is Whom.Anybody) return Goes.REFUSED
        // "That sounds good to me" is all his, and in "that I'm late" the first word only leads there
        assertEquals(if (lead.endsWith(" that") && words.startsWith("sounds")) "that $words" else words, meant.words)
        return if (meant.doubtful) Goes.ASKED else Goes.STRAIGHT
    }

    /** Written down before any of them was tried. */
    private val everyday =
        listOf(
            "I'll be there in ten minutes", "running a bit late", "sounds good to me", "I can't make it tonight", "happy to help", "I'll talk to you later", "I'm about to leave",
            "I'm heading to the airport", "it was nice to see you", "looking forward to it", "we need to talk", "I forgot to call the plumber", "I have to pick up the kids",
            "can we move it to Thursday", "I'll bring it to the party", "don't forget to lock the door", "the train is stuck so I'm late", "I'd like to cancel", "I'm not able to come",
            "thanks to you it worked", "please remind me to water the plants", "I'm driving to Berlin tomorrow", "I'm listening to a podcast", "we're going to grandma's",
            "I'll send it to the landlord", "sorry to hear that", "yes to pizza", "it's time to go", "give my love to everyone", "what time do you want to meet", "I'd prefer to reschedule",
            "I'm allergic to peanuts", "the kids want to swim", "no need to worry", "I moved the meeting to three", "from nine to five", "see you on Friday", "congratulations to both of you",
            "I'm close to finishing", "I gave it to Daniel",
            "happy birthday", "no problem", "good luck to you all",
            // From the review
            "I need to reschedule", "I have to head out", "I'm on my way to the supermarket", "I'm too tired to cook",
        )

    /** The number of [everyday] answers that go straight on, are asked about and are refused. */
    @ParameterizedTest
    @CsvSource("reply saying, 30, 17, 0", "reply that, 30, 17, 0", "send a reply saying, 30, 17, 0", "answer with, 30, 17, 0", "reply, 24, 23, 0", "respond, 24, 23, 0", "answer, 24, 14, 9")
    fun `an everyday answer is asked about when it may name somebody, and refused only after a word that asks for a name`(
        lead: String,
        straight: Int,
        asked: Int,
        refused: Int,
    ) {
        val all = everyday.groupBy { goes(lead, it) }
        assertEquals(listOf(straight, asked, refused), Goes.entries.map { all[it].orEmpty().size }, "$all")
    }

    /** Without "to" he names nobody, so the first word is a part of the answer. It may still be a name that lost its "to". */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Priya I'm late", "priya I'm late", "Priya that I'm late", "Priya saying I'm late", "perfect", "on my way", "in a meeting", "at home already", "the train is stuck", "my train is stuck",
            "please call me", "for dinner I'd like soup", "yes to Priya", "on my way to the supermarket",
        ],
    )
    fun `a reply that begins with an unknown word is asked about, and keeps every word`(words: String) {
        for (lead in listOf("reply", "respond", "reply back", "reply um")) assertEquals(Goes.ASKED, goes(lead, words), "$lead $words")
    }

    @ParameterizedTest
    @ValueSource(strings = ["my phone is dead", "on Friday I'm free", "in ten minutes", "this is great", "also I'm late", "at eight", "please do"])
    fun `an answer keeps the little words it begins with`(words: String) {
        for (lead in listOf("reply", "answer", "text back")) assertEquals(Goes.STRAIGHT, goes(lead, words), "$lead $words")
    }

    /** These begin with words that also lead to a name, in "reply to the last message", "tell Tom" and "let Tom know". */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "let me know", "let me check and get back to you", "message me later", "text me when you land", "text me", "tell me more", "ask me again tomorrow", "send me it later",
            "last night was fun", "please let me know", "that would be great", "that was fun", "and let me know",
        ],
    )
    fun `an answer keeps the first words that could also lead to a name`(words: String) {
        for (lead in listOf("reply", "respond", "reply back", "reply um", "answer", "text back", "reply saying", "send a reply", "reply to that", "reply to the last message", "reply on Chat")) {
            assertEquals(Goes.STRAIGHT, goes(lead, words), "$lead $words")
        }
    }

    /** "The last one" says which message he answers, unless he goes on about it. */
    @ParameterizedTest
    @ValueSource(strings = ["last one was great", "that one is mine", "the second one is better", "the answer is no", "this message is for you", "that text was funny"])
    fun `an answer that is about one of them keeps it`(words: String) {
        for (lead in listOf("reply", "respond", "reply back", "reply um", "answer", "reply on Chat")) assertEquals(Goes.STRAIGHT, goes(lead, words), "$lead $words")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "reply with a message saying hi | hi", "reply with a quick message saying let me know | let me know", "reply that I'm late | I'm late", "reply that can we move it | can we move it",
            "reply saying that I'm late | I'm late", "reply the last message okay | okay", "reply to the last message okay | okay", "reply that last one okay | okay", "reply and tell them I'm late | I'm late",
            "reply and let them know I'm late | I'm late", "reply um okay | okay", "reply to my message okay | okay", "reply on Chat okay | okay", "reply please |", "reply back |", "reply to the message |",
            "reply to that |",
        ],
    )
    fun `what only says whom he answers is no part of the answer`(
        said: String,
        words: String?,
    ) {
        val meant = Sentence(said, listOf(message("Anna"))).toAnswer()
        assertTrue(meant.whom is Whom.Anybody && !meant.doubtful, "$said: $meant")
        assertEquals(words, meant.words)
    }

    /** "Reply ask Felix about it" may be for Felix, or be what he wants to say to somebody else. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "reply ask Felix about it | about it | true", "reply message Felix later | later | true", "reply let Felix know I'm late | I'm late | true", "reply tell Felix I'm late | I'm late | true",
            "reply and tell Felix I'm late | I'm late | false", "reply and let Felix know I'm late | I'm late | false", "reply to Felix let me know | let me know | false",
            "reply Felix let me know | let me know | false", "reply to the message from Felix let me know | let me know | false", "reply to Felix that works for me | that works for me | false",
            "tell Felix that would be great | that would be great | false",
        ],
    )
    fun `a name after a word that may be the answer already is asked about`(
        said: String,
        words: String,
        asks: Boolean,
    ) {
        val meant = Sentence(said, listOf(message("Felix"), message("Hanna"))).toAnswer()
        assertEquals("Felix", (meant.whom as Whom.Named).items.single().title)
        assertEquals(words, meant.words)
        assertEquals(asks, meant.doubtful)
    }

    @ParameterizedTest
    @CsvSource("her name is Anna, her name is Anna, true", "her train is late, her train is late, true", "her I'm late, I'm late, false", "her okay, okay, false", "tell her I'm late, I'm late, false")
    fun `her is not whoever wrote when it goes on with what is hers`(
        words: String,
        kept: String,
        asks: Boolean,
    ) {
        val meant = Sentence("reply $words", listOf(message("Felix"))).toAnswer()
        assertEquals(kept, meant.words)
        assertEquals(asks, meant.doubtful)
    }

    /** Somebody called Will has written. Only a capital letter makes the first word him, and then it is still a guess. */
    @ParameterizedTest
    @CsvSource("reply will do, will do, true", "reply Will I'm late, I'm late, true", "reply to Will I'm late, I'm late, false", "reply to will i'm late, i'm late, false", "tell Will I'm late, I'm late, false")
    fun `an ordinary word that is also a sender's name is asked about when there is no to`(
        said: String,
        words: String,
        asks: Boolean,
    ) {
        val meant = Sentence(said, listOf(message("Will"))).toAnswer()
        assertEquals(words, meant.words)
        assertEquals(asks, meant.doubtful)
        assertEquals(words == "will do", meant.whom is Whom.Anybody)
    }

    /** The words after the name say more about when or how, and not what he has to do. */
    @ParameterizedTest
    @ValueSource(strings = ["yes to Priya now", "hi to Priya please", "hi to Priya that", "yes to Priya on Chat", "hi to Priya from me", "okay to Priya today", "thanks to priya again"])
    fun `a greeting for somebody who hasn't written is refused, whatever follows the name`(words: String) =
        assertEquals(Whom.Absent("priya"), Sentence("answer $words", listOf(message("Nadia"))).toAnswer().whom)

    @ParameterizedTest
    @CsvSource(
        "answer Priya I'm late, priya", "tell Priya I'm late, priya", "message Priya I'm late, priya", "text Priya I'm late, priya", "reply to Priya I'm late, priya",
        "reply to Priya saying I'm late, priya", "reply and tell Priya I'm late, priya", "reply on Signal saying I'm late, signal", "reply to my friend saying hi, friend",
        "reply the message from Priya saying hi, priya", "answer yes to Priya, priya", "send a reply to Priya saying hi, priya",
    )
    fun `whoever is named after another word still has to have written`(
        said: String,
        name: String,
    ) = assertEquals(Whom.Absent(name), Sentence(said, listOf(message("Anna"))).toAnswer().whom)

    /** Then it is for them, or he is asked whether it is. Anna never gets it. */
    @Test
    fun `a reply that begins with the name of somebody who has written is not for anybody else`() {
        for (lead in listOf("reply", "respond", "reply back")) {
            for ((name, sender) in listOf("Priya" to "Priya", "priya" to "Priya Shah", "Marta" to "Maria")) {
                val meant = Sentence("$lead $name I'm late", listOf(message("Anna", 9), message(sender))).toAnswer()
                val items = (meant.whom as? Whom.Named)?.items ?: (meant.whom as Whom.Perhaps).items
                assertEquals(listOf(sender), items.map { it.title })
                assertEquals("I'm late", meant.words)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "I have to leave", "I'm going to work", "I'm on my way to the station", "I want to go to bed", "I'd love to come", "you have to see this", "I'm late to the meeting",
            "I'll get back to you soon", "it's up to you", "I'll be there at 7:30!",
        ],
    )
    fun `what he has to do or where he is going is not whom it is for`(words: String) {
        for (lead in listOf("reply", "reply saying")) {
            val meant = Sentence("$lead $words", listOf(message("Anna"))).toAnswer()
            assertTrue(meant.whom is Whom.Anybody, "$lead $words: ${meant.whom}")
            assertEquals(words, meant.words)
        }
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "reply to Anna I'm going to Berlin | I'm going to Berlin", "tell them I'm going to Berlin | I'm going to Berlin", "let her know I gave it to Tom | I gave it to Tom",
            "reply to that saying I gave it to Tom | I gave it to Tom", "Reply to Sam_W saying I'll be there at 7:30! | I'll be there at 7:30!",
        ],
    )
    fun `once he has said who gets it, a name at the end is part of the message`(
        said: String,
        words: String,
    ) {
        val meant = Sentence(said, listOf(message(if ("Sam" in said) "Sam W" else "Anna"))).toAnswer()
        assertTrue(meant.whom is Whom.Anybody || meant.whom is Whom.Named, "$said: ${meant.whom}")
        assertEquals(words, meant.words)
    }

    @Test
    fun `what is sent is the end of what he said, without the name it is for`() =
        each { template, said, who, other ->
            if (template !in toSend) return@each
            val words = Sentence(said, listOf(message(who))).toAnswer().words ?: return@each
            assertTrue(said.endsWith(words) || words in said.lowercase() && "say" in said, "$said: $words")
            assertTrue(who.lowercase() !in words.lowercase(), "$said: $words")
        }

    /** Without a headset this is all that tells him it is the wrong one. */
    @Test
    fun `the name that is said back is his own word for whoever gets it`() =
        each { template, said, who, other ->
            val sentence = Sentence(said, listOf(message("$who Pine"), message("Anna Berg")))
            assertEquals(who.lowercase(), sentence.nameSaid(message("$who Pine"))?.lowercase(), said)
            assertEquals(null, sentence.nameSaid(message("Anna Berg")), said)
        }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "reply to that saying Felix is late", "tell them Felix is late", "answer the last message saying Felix is late", "reply saying Felix is late",
            "text back that Felix is late", "write back and say Felix is late", "let him know Felix is late", "send a reply saying Felix is late",
        ],
    )
    fun `when he names nobody the name in his words is not whom it is for`(said: String) {
        val meant = Sentence(said, listOf(message("Felix"), message("Hanna", 2))).toAnswer()
        assertEquals(2, (meant.whom as Whom.Anybody).items.size)
        assertEquals("Felix is late", meant.words)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tell everyone Felix is late", "send a message that Felix is late", "say Felix is late", "write that down", "message about Felix", "Felix wants an answer, say yes", "reply to the chat with Nadia saying Felix is late", "reply for the other Felix saying hi"])
    fun `asks nobody and sends nothing when there is no telling`(said: String) = assertEquals(Whom.Unclear, Sentence(said, listOf(message("Felix"))).toAnswer().whom)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "read my messages", "um read my messages please", "what did I miss while I was asleep", "any new messages since this morning", "what's new",
            "did anyone write to me last night", "read everything that came in today", "could you check my notifications", "is there anything important",
        ],
    )
    fun `reads all of it when he names nobody`(said: String) = assertEquals(2, (Sentence(said, listOf(message("Felix"), message("Hanna"))).toRead().whom as Whom.Anybody).items.size)

    @ParameterizedTest
    @ValueSource(strings = ["tell Will I'm late", "tell Will Smith I'm late", "text Will that I'm late", "will you tell Will I'm late"])
    fun `finds somebody whose name is an ordinary word`(said: String) {
        val meant = Sentence(said, listOf(message("Will Smith"), message("Hanna"))).toAnswer()
        assertEquals("Will Smith", (meant.whom as Whom.Named).items.single().title)
        assertEquals("I'm late", meant.words)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "what will Felix do | Felix", "will Felix come | Felix", "what did Felix say, will he come | Felix", "did Will write | Will", "will Will come | Will",
            "read the message from Will | Will", "what does Will say about Felix | Will",
        ],
    )
    fun `an ordinary word is only a name when nobody else is named`(
        said: String,
        who: String,
    ) = assertEquals(who, (Sentence(said, listOf(message("Will"), message("Felix"))).toRead().whom as Whom.Named).items.single().title)

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "reply to the second one saying okay | okay", "answer the first message with sounds good | sounds good", "answer Felix with a yes | yes", "answer Felix with a yes from me | a yes from me",
            "tell uh Felix I'm late | I'm late", "tell the hiking group I'm in | I'm in", "tell Felix Friday works | Friday works", "tell Felix maybe I'm late | maybe I'm late",
            "tell Felix Moor I'm late | I'm late", "tell Felix Dinner is ready | Dinner is ready", "tell Felix second place is great | second place is great",
            "tell Sam's group I'm in | I'm in", "let Felix Moor know I'm late | I'm late", "let felix moor know i'm late | i'm late", "let Felix and dad know I'm late | I'm late",
            "tell Felix and dad I'm late | I'm late", "tell Felix and bring snacks | and bring snacks",
        ],
    )
    fun `keeps every word he wants to say, and none that says to whom`(
        said: String,
        words: String,
    ) = assertEquals(words, Sentence(said, listOf(message("Felix Brandt"), message("Hiking: Sam"))).toAnswer().words)

    @ParameterizedTest
    @ValueSource(strings = ["tell Felix or Hanna I'm late", "tell Felix and Hanna I'm late"])
    fun `both are named when he names two who have written`(said: String) {
        val meant = Sentence(said, listOf(message("Felix"), message("Hanna"), message("Jo"))).toAnswer()
        assertEquals(listOf("Felix", "Hanna"), (meant.whom as Whom.Named).items.map { it.title })
        assertEquals("I'm late", meant.words)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tell ines weber i'm late", "tell Ines Weber I'm late", "tell ines weber we are late", "tell Ines Weber that I'm late", "tell ines weber that i'm late"])
    fun `a longer name than the one on the phone is asked about, also without capital letters`(said: String) =
        assertTrue(Sentence(said, listOf(message("Ines Costa"))).toAnswer().whom is Whom.Perhaps)

    /** [Whom.Perhaps] asks him. Two spellings of one sound are the same name, and one letter off may not be. */
    @Test
    fun `tells names that sound the same from names that only look alike`() {
        val same = listOf("Sara" to "Sarah", "Erik" to "Eric", "Philip" to "Phillip", "Filip" to "Philip", "José" to "Jose", "Anna" to "Ana")
        val alike = listOf("Marta" to "Maria", "Jonas" to "Jonah", "Karin" to "Karim", "Lena" to "Lene")
        val apart = listOf("Tom" to "Tim", "Sam" to "Pam", "Hanna" to "Johanna", "Ben" to "Benjamin", "Lena" to "Magdalena")
        for ((said, sender) in same) assertTrue(Sentence("tell $said yes", listOf(message(sender))).toAnswer().whom is Whom.Named, "$said $sender")
        for ((said, sender) in alike) assertTrue(Sentence("tell $said yes", listOf(message(sender))).toAnswer().whom is Whom.Perhaps, "$said $sender")
        for ((said, sender) in apart) assertTrue(Sentence("tell $said yes", listOf(message(sender))).toAnswer().whom is Whom.Absent, "$said $sender")
    }

    private companion object {
        const val TRIES = 20
    }
}
