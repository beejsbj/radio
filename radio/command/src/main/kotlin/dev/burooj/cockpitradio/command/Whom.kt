package dev.burooj.cockpitradio.command

import java.text.Normalizer

/** Whose messages he means. */
internal sealed interface Whom {
    /** Those from whom he named. */
    data class Named(
        val items: List<NotificationItem>,
    ) : Whom

    /** Close to whom he named, but not quite: "Ines Weber" when Ines Costa has written. Only he knows whether it is them. */
    data class Perhaps(
        val heard: String,
        val items: List<NotificationItem>,
    ) : Whom

    /** He named somebody who hasn't written. */
    data class Absent(
        val name: String,
    ) : Whom

    /**
     * He named nobody, as in "read my messages" or "reply to that".
     *
     * @property mentioned what is from somebody he may have named after all, as in "reply I'm late to Tom".
     */
    data class Anybody(
        val items: List<NotificationItem>,
        val mentioned: List<NotificationItem> = emptyList(),
    ) : Whom

    /** It is for somebody, and there is no telling for whom. */
    data object Unclear : Whom
}

/**
 * @property count how many of the last ones, when he says so.
 * @property words what he wants to say to them, exactly as he said it. Null when he doesn't say.
 * @property doubtful it may be for somebody else. "Reply I'm late to Tom" sounds just like "reply I need to reschedule",
 * and only he can tell the two apart.
 */
internal data class Meant(
    val whom: Whom,
    val count: Int? = null,
    val words: String? = null,
    val doubtful: Boolean = false,
)

/**
 * Works out whose messages [said] is about, starting from who has written.
 *
 * Up to what he wants to say, every word has to be accounted for: it is an ordinary one, the name of the app, or a name
 * on one of the notifications. The first that is none of these is taken for somebody who hasn't written. So a word that
 * nobody thought of ends in "nothing from them" or in a question, and never in somebody else's message.
 *
 * "Reply" and "respond" need a "to" before a name. Without it the unknown word begins what he wants to say, or is a name
 * that lost its "to", and he is asked.
 */
internal class Sentence(
    private val said: String,
    private val items: List<NotificationItem>,
) {
    /**
     * @property ending "s" in "Tom's", "m" in "I'm".
     * @property start where he goes on from this word, with an opening quote.
     */
    private class Word(
        val text: String,
        val ending: String,
        val start: Int,
        val end: Int,
        val capital: Boolean,
    )

    private class Sender(
        val item: NotificationItem,
    ) {
        val parts = wordsIn(item.title).map { it.text }.filter { it !in NOT_NAMES && it.any(Char::isLetter) }

        /** A group, or a person in one. A part of such a name is not the name of whoever reads the answer. */
        val isShared = SHARED.containsMatchIn(item.title)
    }

    /** @property end the word after the name. */
    private class Hit(
        val items: List<NotificationItem>,
        val end: Int,
        val sure: Boolean,
    )

    private val words = wordsIn(said)
    private val senders = items.map(::Sender)
    private val appNames = items.map { item -> wordsIn(item.appName).map { it.text } }.distinct()
    private val apps = appNames.flatten().toSet()

    /** "What did Tom say", "any messages", "read my last three messages". */
    fun toRead(): Meant {
        val app = words.indices.filter { isApp(it) && named(it) == null }
        val count = words.indices.firstNotNullOfOrNull(::lastOnes)
        val first =
            words.indices.firstOrNull { !isKnown(it) || named(it) != null && isSurelyName(it) }
                // "Did Will write" has nobody else in it
                ?: words.indices.firstOrNull { named(it) != null }
                ?: return Meant(anybody(app), count)
        // "The funny message from Tom" is Tom's, and so is the one about Anna from Tom
        val from = (first + 1..words.lastIndex).filter { text(it) in setOf("from", "by") }.map { if (text(it + 1) in THE) it + 2 else it + 1 }
        val at = from.firstOrNull { (named(first) == null || text(first - 1) == "about") && (named(it) != null || !isKnown(it)) } ?: first
        val hit = named(at) ?: return Meant(Whom.Absent(text(at)), count)
        val more = moreOfAName(at, hit) { last -> text(last + 1) in WRITING || words.getOrNull(last)?.ending == "s" }
        return Meant(more?.let { Whom.Perhaps(heard(at, it), hit.items) } ?: whom(at, hit, app), count)
    }

    /** "Tell Tom that Anna is late" is for Tom, or for nobody when he hasn't written. Never for Anna. */
    fun toAnswer(): Meant {
        // Not the "let" in "let me text Tom"
        val verb =
            words.indices.firstOrNull { text(it) in ANSWERING && words[it].ending.isEmpty() && !(text(it) == "let" && text(it + 1) in setOf("me", "us")) }
                ?: return Meant(Whom.Unclear)
        greeting(verb)?.let { return it }
        // What follows "say" is what to say
        if (text(verb) == "say" && text(verb + 1) != "to") return Meant(Whom.Unclear)
        var at = verb + 1
        val app = mutableListOf<Int>()
        var pointed = false

        fun toNobody(
            from: Int,
            doubtful: Boolean = false,
        ): Meant {
            val meant = answerToNobody(verb, at, from, app)
            val whom = meant.whom as? Whom.Anybody ?: return meant
            val maybe = if (pointed) emptyList() else (from..words.lastIndex).mapNotNull(::perhapsTo)
            return meant.copy(whom = whom.copy(mentioned = maybe.flatMap(::writtenBy)), doubtful = doubtful || maybe.isNotEmpty())
        }

        /** Where what he wants to say begins if [at] is a word of it, and not the name it may be. */
        fun free() = if (text(verb) in FREE) beginning(verb, at) else null

        fun orElse(whom: Whom) = free()?.let { toNobody(it, doubtful = true) } ?: Meant(whom)

        /** "Let" in "reply and let Tom know". */
        fun teller() = (verb until at).lastOrNull { text(it) in TELLING } ?: verb

        while (at < words.size) {
            // "Reply will do" can't be for Will without a capital letter
            val isWord = isOrdinary(at) && !words[at].capital
            named(at)?.takeUnless { free() != null && (writtenBy(at).isEmpty() || (isWord && it.end == at + 1)) }?.let { hit ->
                val partly = hit.items.any { Sender(it).parts.size > hit.end - at }
                val guess = partly || isOrdinary(at) || free() != at
                return answerTo(teller(), at, hit, app).copy(doubtful = guess && free() != null)
            }
            when {
                isApp(at) -> app += at++
                // "Reply her train is late", but not "reply her I'm late"
                text(at) == "her" && free() == at && saying(verb, at + 1) == null && !goesOn(verb, at + 1) && greetingEnd(at + 1) == null -> return toNobody(at, doubtful = true)
                text(at) in THEM -> return answerToNobody(verb, at, content(teller(), at + 1), app)
                pointsAtMessage(at) -> {
                    pointed = true
                    at++
                }
                saying(verb, at) != null -> return toNobody(saying(verb, at)!!)
                text(at) in ADDRESS && words[at].ending.isEmpty() -> at++
                // "Reply and tell Tom I'm late"
                text(at) == "and" && text(at + 1) in ANSWERING -> at++
                // What he wants to say doesn't begin after "to the", so this says to whom, and not in words known here
                isKnown(at) && at > verb + 1 && text(at - 1) in setOf("to", "for", "from", "the") -> return orElse(Whom.Unclear)
                isKnown(at) || greetingEnd(at) != null -> return toNobody(beginning(verb, at) ?: at, doubtful = free() != null && named(at) != null)
                else -> return orElse(Whom.Absent(text(at)))
            }
        }
        // "Reply text me" says it all, and "reply please" nothing
        val asks = beginning(verb, at)?.takeIf { from -> (from until at).any { text(it) in ANSWERING && text(it + 1) == "me" } }
        return answerToNobody(verb, at, asks ?: at, app)
    }

    /**
     * Where what he wants to say begins when [at] is a word of it: at "let" in "reply let me know" and in "reply to that let
     * me know". Everything counts but what says whom he answers. Null when that goes on up to [at], as in "reply to my"
     * and "reply and tell".
     */
    private fun beginning(
        verb: Int,
        at: Int,
    ): Int? {
        var from = verb + 1
        while (from < at) from = afterAddress(from)?.takeIf { it <= at } ?: break
        val tells = text(from) == "and" && text(from + 1) in ANSWERING && text(from + 2) != "me"
        val saysWhom = tells || (from until at).any { text(it) == "to" || isApp(it) } || (from < at && (at..words.lastIndex).any { text(it) == "saying" })
        return from.takeUnless { saysWhom }
    }

    /** The word after "on Chat", "to that" or "the last message" when one of these is at [at]. */
    private fun afterAddress(at: Int): Int? {
        val app = (at..at + 2).firstOrNull(::isApp)
        return when {
            app != null && (at until app).all { text(it) in ON || text(it) in THE } -> app + 1
            text(at) in setOf("back", "uh", "um") -> at + 1
            text(at) == "to" -> afterMessage(at + 1) ?: (at + 2).takeIf { text(at + 1) in setOf("that", "this") }
            // "The answer is no" and "that one works" are about it
            else -> afterMessage(at)?.takeIf { text(it) !in IS }
        }
    }

    /** The word after "that one" or "a quick text" at [at]. Null for "text me" and for "the message from Tom". */
    private fun afterMessage(at: Int): Int? {
        val what = (at..words.lastIndex).firstOrNull { text(it) !in WHICH && text(it) !in setOf("this", "that", "first", "second", "third", "quick", "short", "little") } ?: return null
        val isOne = what > at && (text(what) in A_MESSAGE || text(what) in setOf("one", "ones"))
        return (what + 1).takeIf { isOne && text(it) !in setOf("me", "from", "of") }
    }

    /** The word after "to" at [at] when it may say who gets it, as in "reply I'm late to Tom". */
    private fun perhapsTo(at: Int): Int? {
        if (text(at) != "to" || words[at].ending.isNotEmpty()) return null
        val next = (at + 1..words.lastIndex).firstOrNull { text(it) !in THE } ?: return null
        return next.takeIf { named(it) != null || !(isKnown(it) || text(it) in AFTER_TO) }
    }

    /** A title without a chat behind it is often a sentence, such as "Your order is here". Then only all of it is a name. */
    private fun writtenBy(at: Int): List<NotificationItem> =
        named(at)?.let { hit -> hit.items.filter { it.replyActionId != null || Sender(it).parts.size == hit.end - at } }.orEmpty()

    /** What he called the one who wrote [item]. Null when he didn't say their name, whatever was made of it. */
    fun nameSaid(item: NotificationItem): String? {
        val sender = Sender(item)
        val at = words.indices.firstOrNull { run(sender, it, ::soundsSame) != null } ?: return null
        return heard(at, run(sender, at, ::soundsSame)!!)
    }

    private fun answerTo(
        verb: Int,
        at: Int,
        hit: Hit,
        appsBefore: List<Int>,
    ): Meant {
        val on = text(hit.end) in ON
        val named = if (text(hit.end + 1) in THE) hit.end + 2 else hit.end + 1
        val app = if (on) (named..words.lastIndex).takeWhile(::isApp) else emptyList()
        var end = app.lastOrNull()?.plus(1) ?: hit.end
        if (app.isNotEmpty() && text(end) == "app") end++
        end = afterGroup(at, end)
        val count = (verb until at).firstNotNullOfOrNull(::lastOnes)?.let { 1 }

        // "Reply to Tom on Signal saying hi", when there is nothing from Signal
        val elsewhere = on && app.isEmpty() && !isKnown(hit.end + 1) && saying(verb, hit.end + 2) != null
        val more = if (elsewhere) hit.end + 2 else moreOfAName(at, hit) { last -> saying(verb, last + 1) != null || goesOn(verb, last + 1) }
        if (more != null) {
            // A word that may not be part of the name is kept
            val isName = words[hit.end - 1].ending == "s" || text(more) == "know" || words[more - 1].capital || text(hit.end) in JOINING
            val from = if (more > hit.end && isName && goesOn(verb, more)) content(verb, more) else saying(verb, more) ?: afterGroup(at, hit.end)
            return Meant(Whom.Perhaps(heard(at, more), hit.items), count, wordsFrom(from))
        }

        val another = if (text(end) in JOINING) named(end + 1) else null
        if (another != null) return Meant(Whom.Named(hit.items + another.items), null, wordsFrom(content(verb, another.end)))
        return Meant(whom(at, hit, appsBefore + app), count, wordsFrom(content(verb, end)))
    }

    /** Whom he means is over, because what he wants to say begins with "I", or "let them" goes on with "know". */
    private fun goesOn(
        verb: Int,
        at: Int,
    ) = text(at) in setOf("i", "im", "we") || (text(verb) == "let" && text(at) == "know")

    /** "The hiking group" and "the hiking chat" are both called Hiking. */
    private fun afterGroup(
        at: Int,
        end: Int,
    ) = if ((text(at - 1) in THE || words[end - 1].ending == "s") && text(end) in setOf("group", "chat")) end + 1 else end

    private fun answerToNobody(
        verb: Int,
        at: Int,
        from: Int,
        app: List<Int>,
    ): Meant {
        val address = (verb..at).map(::text)
        val answers = text(verb) in REPLYING || address.any { it in setOf("reply", "answer", "response", "back") }
        // A new message has to be for somebody, and so has one about something
        val clear = (answers || text(at) in THEM) && text(at) != "about" && (0 until verb).all { isKnown(it) && named(it) == null }
        if (!clear) return Meant(Whom.Unclear)
        return Meant(anybody(app), (verb..at).firstNotNullOfOrNull(::lastOnes)?.let { 1 }, wordsFrom(from))
    }

    /** "Say hi to Tom" has it the other way round. Only for words that can't be anything else. */
    private fun greeting(verb: Int): Meant? {
        val from = if (text(verb + 1) in A) verb + 2 else verb + 1
        val to = greetingEnd(from)?.takeIf { text(it) == "to" } ?: return null
        val at = (to + 1..words.lastIndex).firstOrNull { text(it) !in ADDRESS || named(it) != null } ?: return null
        val hit = named(at)
        if (hit == null) {
            // "Answer sorry to hear that" and "sorry to bother you" go on, so nobody is named in them. "Yes to Tom now" does name him
            val goesOn = text(verb) in REPLYING && (text(at) in AFTER_TO || (at < words.lastIndex && (if (isKnown(at)) isKnown(at + 1) else text(at + 1) in WHAT)))
            return if (goesOn || (text(verb) in FREE && !isKnown(at))) null else Meant(if (isKnown(at)) Whom.Unclear else Whom.Absent(text(at)))
        }
        val more = moreOfAName(at, hit) { false }
        val whom = more?.let { Whom.Perhaps(heard(at, it), hit.items) } ?: whom(at, hit, emptyList())
        return Meant(whom, words = said.substring(words[from].start, words[to - 1].end).takeIf { hit.end == words.size })
    }

    private fun greetingEnd(from: Int): Int? =
        GREETINGS.map { it.split(' ') }.filter { greeting -> greeting.indices.all { text(from + it) == greeting[it] } }.maxOfOrNull { from + it.size }

    /** Where what he wants to say begins, after the name. */
    private fun content(
        verb: Int,
        end: Int,
    ): Int {
        var at = end
        val lead = text(verb)
        if (lead == "let" && text(at) == "know") at++
        if (text(at) == "back" && (lead !in TELLING || saying(verb, at + 1) != null)) at++
        // "Reply to Tom's message yes", "send Tom a quick message saying yes", but not "tell Tom message me later"
        val message = (at..at + 3).firstOrNull { text(it) in A_MESSAGE }
        if (message != null) {
            val his = words[end - 1].ending == "s" && (at until message).all { text(it) in LAST }
            if (his || (lead !in TELLING && saying(verb, message + 1) != null)) at = message + 1
        }
        val from = saying(verb, at) ?: at
        // "Send Tom a thank you"
        return if (lead !in TELLING && text(from) in A && greetingEnd(from + 1) == words.size) from + 1 else from
    }

    /** The word after "saying", "that", "and tell her", when one of these is at [at]. */
    private fun saying(
        verb: Int,
        at: Int,
    ): Int? {
        // "Tell Tom that's great" says "that's great", and "tell Tom to say hi" all of it
        fun bare(
            index: Int,
            vararg any: String,
        ) = text(index) in any && words[index].ending.isEmpty()
        val telling = text(verb) in TELLING
        val from = if (bare(at, "and") || (!telling && bare(at, "to"))) at + 1 else at
        val says = bare(from, "say", "saying", "asking") || (bare(from, "tell", "telling") && text(from + 1) in THEM)
        if (says && (from > at || !telling)) {
            val them = if (text(from + 1) in THEM) from + 2 else from + 1
            return if (bare(them, "that")) afterThat(them) else them
        }
        if (bare(at, "that")) return afterThat(at)
        if (telling || !bare(at, "with")) return null
        // "Reply with a message saying hi"
        return afterMessage(at + 1)?.takeIf { text(it) == "saying" }?.plus(1) ?: (at + 1)
    }

    /** "That" only leads to what he wants to say in "that I'm late" and "that can we go", and begins it in "that works for me". */
    private fun afterThat(at: Int) = if (text(at + 1) in IS && text(at + 2) !in SUBJECTS) at else at + 1

    /**
     * Where a longer name than the one on the phone ends: "Ines Weber" or "Ines and Tom". A capital letter or [ends]
     * tells it from what he wants to say, and when in doubt he is asked.
     */
    private fun moreOfAName(
        at: Int,
        hit: Hit,
        ends: (Int) -> Boolean,
    ): Int? {
        if (!hit.sure) return hit.end
        if (words[hit.end - 1].ending == "s") return relation(hit.end)
        val joined = text(hit.end) in JOINING
        val next = if (joined) hit.end + 1 else hit.end
        if (next > words.lastIndex || isKnown(next) || named(next) != null) return null
        val last = if (ends(next + 1) && !isKnown(next + 1)) next + 1 else next
        return (last + 1).takeIf { joined || words[next].capital || ends(last) }
    }

    /** The word after "sister" in "Tom's sister", who isn't Tom. Null when it is about his message. */
    private fun relation(from: Int): Int? {
        val next = (from..words.lastIndex).firstOrNull { text(it) !in LAST && text(it) !in setOf("new", "recent") } ?: return null
        val hisMessage = words[next].ending.isEmpty() && text(next + 1) in A_MESSAGE
        return (next + 1).takeIf { !isKnown(next) && !hisMessage }
    }

    private fun whom(
        at: Int,
        hit: Hit,
        app: List<Int>,
    ): Whom = hit.items.inApp(app).let { if (it.isEmpty()) Whom.Absent(text(at)) else Whom.Named(it) }

    private fun anybody(app: List<Int>): Whom = items.inApp(app).let { if (it.isEmpty()) Whom.Absent(heard(app.first(), nameGoesOn(app.last()) + 1)) else Whom.Anybody(it) }

    /** @param app the words that are in the name of an app. Two apps are two runs of them. */
    private fun List<NotificationItem>.inApp(app: List<Int>): List<NotificationItem> {
        val runs = app.filter { it - 1 !in app }.map { first -> (first..words.lastIndex).takeWhile { it in app } }
        return if (runs.isEmpty()) this else filter { item -> runs.any { isNameOf(item, it) } }
    }

    /** "Google" is enough for Google Voice, but "Google Chat" is another app. */
    private fun isNameOf(
        item: NotificationItem,
        app: List<Int>,
    ): Boolean {
        val name = wordsIn(item.appName).map { it.text }
        val said = app.map(::text)
        return said.all { it in name } && (said.containsAll(name) || nameGoesOn(app.last()) == app.last())
    }

    /** Where the name of an app ends when [at] is in it: at "Messages" in "from Google Messages", and at "Google" in "my Google messages". */
    private fun nameGoesOn(at: Int): Int {
        val first = (at downTo 0).first { it == 0 || !isApp(it - 1) }
        val next = text(at + 1)
        // Others have no app called Messages, so "Teams messages" are what is in Teams
        val brand = text(at) in setOf("google", "samsung") && (next in setOf("chat", "phone") || (next in A_MESSAGE && text(first - 1) !in WHICH))
        return if (brand || next == "news") at + 1 else at
    }

    /** Whoever is named at [at]: the longest name, and those that sound the same before those that are only close. */
    private fun named(at: Int): Hit? {
        if (at > words.lastIndex) return null
        for (same in listOf(::soundsSame, ::soundsClose)) {
            val runs = senders.mapNotNull { sender -> run(sender, at, same)?.let { sender to it } }
            val end = runs.maxOfOrNull { it.second } ?: continue
            val longest = runs.filter { it.second == end }.map { it.first }
            val sure = longest.filter { !it.isShared || sizeOf(it, at, end) == it.parts.size }
            return Hit(sure.ifEmpty { longest }.map { it.item }, end, sure.isNotEmpty() && same == ::soundsSame)
        }
        return null
    }

    private fun sizeOf(
        sender: Sender,
        at: Int,
        end: Int,
    ) = sender.parts.count { part -> (at until end).any { soundsSame(text(it), part) } }

    /** Where the name of [sender] ends when it begins at [at]. "Anna" and "Smith" are both enough for Anna Smith. */
    private fun run(
        sender: Sender,
        at: Int,
        same: (String, String) -> Boolean,
    ): Int? {
        var part = sender.parts.indexOfFirst { same(text(at), it) }
        if (part < 0) return null
        var end = at + 1
        while (end < words.size && words[end - 1].ending.isEmpty()) {
            part = (part + 1..sender.parts.lastIndex).firstOrNull { same(text(end), sender.parts[it]) } ?: break
            end++
        }
        // Somebody may be called Will or Said. A capital letter says so, or else it takes all of the name
        return end.takeIf { isSurelyName(at) || end - at == sender.parts.size }
    }

    private fun isSurelyName(at: Int) = !isOrdinary(at) || (at > 0 && words[at].capital)

    /** "Messages" is only the app of that name in "on Messages", and "Chat" is a part of it in "Google Chat". */
    private fun isApp(at: Int): Boolean {
        if (at < 0 || text(at) !in apps) return false
        val goesOn = isApp(at - 1) && appNames.any { name -> name.zipWithNext().any { it == text(at - 1) to text(at) } }
        return !isOrdinary(at) || goesOn || text(at - 1) in ON || (text(at - 1) in THE && text(at - 2) in ON)
    }

    private fun isOrdinary(at: Int) = text(at) in ORDINARY || text(at) in ADDRESS

    private fun isKnown(at: Int) = at > words.lastIndex || isOrdinary(at) || isApp(at) || text(at).all(Char::isDigit)

    /** "That" in "reply to that" and "answer that last one", and "second" in "the second one". */
    private fun pointsAtMessage(at: Int): Boolean {
        val isThat = text(at) == "that"
        if (!isThat && text(at) !in setOf("first", "second", "third")) return false
        val what = text((at + 1..words.lastIndex).firstOrNull { text(it) !in LAST } ?: -1)
        return (isThat && text(at - 1) == "to") || what in A_MESSAGE || what in setOf("one", "ones")
    }

    /** How many he means by "the last three messages". One for "the latest", and null for "last night". */
    private fun lastOnes(at: Int): Int? {
        if (text(at) !in LAST) return null
        val count = InstantCommands.parseNumber(text(at + 1))?.takeIf { text(at + 1) !in A && text(at + 1) != "one" }
        val what = text(if (count == null) at + 1 else at + 2)
        return (count ?: 1).takeIf { what.isEmpty() || what in A_MESSAGE || what in setOf("one", "ones", "thing", "things", "from", "new") }
    }

    private fun text(at: Int): String = words.getOrNull(at)?.text.orEmpty()

    private fun heard(
        at: Int,
        end: Int,
    ): String = said.substring(words[at].start, words[end - 1].end).trim('"', '“', '”', '‘', ',', ' ')

    private fun wordsFrom(at: Int): String? = words.getOrNull(at)?.let { said.substring(it.start).trim() }?.ifEmpty { null }

    private companion object {
        val WORD = Regex("([\\p{L}\\p{M}\\p{N}]+)(?:['’](s|m|ll|re|ve|d|t)(?!\\p{L}))?", RegexOption.IGNORE_CASE)
        val SHARED = Regex("[,&@+|/•:]|\\s[-–—]\\s|\\band\\b|['’]s\\b", RegexOption.IGNORE_CASE)
        val ACCENTS = Regex("\\p{M}+")

        val A = setOf("a", "an", "my")
        val THE = A + "the"
        val ON = setOf("on", "in", "via", "through")
        val THEM = setOf("them", "him", "her")

        /** What somebody does something to: "bother you", "miss the train". */
        val WHAT = THE + THEM + setOf("you", "your", "it", "us", "me", "his", "our", "their", "this")
        val LAST = setOf("last", "latest", "newest")

        val JOINING = setOf("and", "or")

        /** What stands before "Google messages" when he means his messages, and not an app of that name. */
        val WHICH = THE + LAST + setOf("any", "all", "new", "recent", "unread", "some")

        /**
         * What he has to do and where he is going, in "I have to leave" and "I'm going to work". Nobody's name, and nobody he
         * could mean. No need to add to it: with any other word he is asked, and that is all.
         */
        val AFTER_TO =
            setOf("leave", "work", "sleep", "eat", "meet", "call", "talk", "speak", "help", "stay", "drive", "pay", "buy", "pick", "bring", "finish", "start", "stop") +
                setOf("try", "clean", "walk", "run", "take", "make", "put", "keep", "think", "join", "visit", "play", "watch", "learn", "study", "use", "move", "turn") +
                setOf("change", "fix", "book", "pack", "shower", "relax", "rest", "hurry", "love", "school", "town", "lunch", "dinner", "breakfast", "bed", "class") +
                setOf("practice", "training", "office", "airport", "station", "hospital", "gym", "shop", "shops", "store", "bank", "beach", "party", "meeting") +
                setOf("wash", "cancel", "charge", "collect", "return", "drop", "sit", "wear", "wake", "ride", "travel", "fly", "decide", "remember", "forget") +
                setOf("understand", "believe", "prepare", "order", "share", "win", "lose", "spend", "sell", "build", "cut", "hold", "follow", "print", "sign", "tidy") +
                setOf("cinema", "movies", "kitchen", "house", "home", "car", "door", "bus", "plane", "top", "bottom", "end", "same", "next")

        val A_MESSAGE = setOf("message", "messages", "text", "texts", "note", "reply", "answer", "response", "notification", "notifications")
        val NOT_NAMES = setOf("the", "and", "new", "message", "messages", "notification", "notifications", "from", "you", "your")

        /** Whom he answers follows one of these. */
        val ANSWERING = setOf("tell", "reply", "respond", "answer", "text", "message", "let", "ask", "send", "write", "say", "inform")

        /** "Answer Tom" and "tell Tom" name him, but "reply Tom" doesn't without a "to". */
        val FREE = setOf("reply", "respond")
        val REPLYING = FREE + "answer"

        /** After these comes a person, and then what he wants to say, with nothing in between but "that". */
        val TELLING = setOf("tell", "let", "ask", "inform")

        /** What may stand before the name. */
        val ADDRESS =
            ANSWERING + A_MESSAGE + LAST + ON +
                setOf("to", "back", "the", "a", "an", "my", "me", "please", "just", "also", "from", "of", "for", "at", "over", "new", "recent", "quick", "short", "little") +
                setOf("one", "ones", "this", "these", "uh", "um")

        val SUBJECTS = setOf("i", "you", "he", "she", "it", "we", "they")

        /** After these comes what he says about "that" or "the message" before them. */
        val IS =
            setOf("is", "was", "will", "would", "can", "could", "should", "may", "might", "must", "does", "did", "has", "are", "were") +
                setOf("isn", "wasn", "won", "wouldn", "couldn", "doesn", "didn", "works", "sounds", "looks", "seems")

        val WRITING =
            setOf("say", "says", "said", "saying", "write", "writes", "wrote", "written", "send", "sent", "text", "texted", "message", "messaged") +
                setOf("want", "wants", "wanted", "reply", "replied", "answer", "answered", "ask", "asked", "asking", "tell", "told", "mean", "meant", "need", "needs")

        val GREETINGS =
            setOf("hi", "hello", "hey", "thanks", "thank you", "yes", "no", "okay", "ok", "sure", "sorry", "congratulations", "congrats", "good luck") +
                setOf("good night", "good morning", "happy birthday", "bye", "goodbye", "no problem", "no thanks")

        /** Words that are nobody's name. One that is missing here only makes him say it again. */
        val ORDINARY =
            WRITING + THEM + setOf("i", "im", "we", "you", "your", "it", "its", "he", "she", "they", "us", "our", "his", "their", "that", "those", "who", "whom") +
                setOf("read", "reads", "check", "show", "hear", "listen", "find", "open", "see", "look", "give", "go", "over", "out", "loud", "aloud", "up", "off") +
                setOf("what", "which", "when", "where", "why", "how", "whether", "if", "is", "are", "was", "were", "am", "be", "been", "being", "do", "does", "did") +
                setOf("don", "doesn", "didn", "isn", "has", "have", "had", "can", "could", "would", "should", "won", "couldn", "get", "gets", "got", "come", "came") +
                setOf("comes", "coming", "arrive", "arrived", "waiting", "miss", "missed", "happen", "happened", "happening", "going", "anything", "something") +
                setOf("nothing", "everything", "anyone", "anybody", "someone", "somebody", "nobody", "everyone", "everybody", "all", "any", "some", "more", "most", "other", "another", "both") +
                setOf("unread", "important", "news", "thing", "things", "chat", "chats", "inbox", "about", "and", "or", "but", "so", "then", "again", "now", "today") +
                setOf("yesterday", "tonight", "tomorrow", "yet", "already", "still", "ever", "since", "here", "there", "with", "not", "yes", "no", "ok", "okay") +
                setOf("sure", "thanks", "thank", "sorry", "great", "good", "fine", "hi", "hello", "hey", "bye", "radio", "phone", "like", "ahead", "know") +
                setOf("will", "may", "oh", "um", "uh", "hmm", "well", "wait", "actually", "while", "away", "busy", "asleep", "before", "after", "until") +
                setOf("morning", "afternoon", "evening", "night", "week", "weekend", "day", "hour", "hours", "minute", "minutes", "ago", "latest") +
                setOf("maybe", "perhaps", "probably", "hopefully", "unfortunately", "sadly", "finally", "soon", "later", "because", "unless", "once") +
                setOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "christmas", "easter") +
                setOf("two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "first", "second", "third")

        fun wordsIn(text: String): List<Word> {
            val found = WORD.findAll(text).toList()
            return found.mapIndexed { at, word ->
                val before = found.getOrNull(at - 1)?.range?.last ?: -1
                // An opening quote goes with the word after it
                val start = (word.range.first downTo before + 1).takeWhile { it == word.range.first || !text[it].isWhitespace() }.last()
                val letters = word.groups[1]!!
                Word(plain(letters.value), word.groupValues[2].lowercase(), if (start <= before) word.range.first else start, letters.range.last + 1, letters.value[0].isUpperCase())
            }
        }

        fun plain(word: String) = Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD).replace(ACCENTS, "")

        /** Speech recognition can't hear the difference between Sara and Sarah, or Eric and Erik, so there is none. */
        fun soundsSame(
            said: String,
            name: String,
        ) = said.isNotEmpty() && (said == name || sound(said) == sound(name))

        private val SILENT_H = Regex("(?<=[aeiou])h(?![aeiou])")
        private val DOUBLED = Regex("(\\p{L})\\1")
        private val HARD_C = Regex("ck|c(?![eihy])")

        private fun sound(word: String) = word.replace(SILENT_H, "").replace(DOUBLED, "$1").replace(HARD_C, "k").replace("ph", "f")

        /** One letter off, as in "Marta" for Maria. That may be a mistake in hearing, or somebody else. */
        fun soundsClose(
            said: String,
            name: String,
        ): Boolean {
            if (said.length < 4 || name.length < 4 || said[0] != name[0] || said in ORDINARY || said in ADDRESS) return false
            val same = said.commonPrefixWith(name).length
            val (rest, other) = said.drop(same) to name.drop(same)
            return rest.drop(1) == other.drop(1) || rest.drop(1) == other || rest == other.drop(1)
        }
    }
}
