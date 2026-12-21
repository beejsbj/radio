package dev.burooj.cockpitradio.call

/**
 * Which of a bot's outstanding requests a line of Burooj's corrects, if any (T-313). A correction changes work that is
 * still going: the call stops that request's run and asks for fresh instructions ([Corrections]). A line that only
 * stops speech ("stop" over a reply, T-217) never comes here; nor does one that changes nothing that is outstanding.
 *
 * A marker can mean a change, a question or an aside. Addressing alone cannot decide
 * which job to stop. Ambiguous changes stay local, even if a job ends before admission.
 */
object CorrectionRules {
    // Match the original text before normalising values so playback keeps the same word offsets.
    private val WORD = Regex("[\\p{L}\\p{N}'’]+")
    private val LEAD_INS = setOf("okay", "ok", "oh", "um", "uh", "er", "erm", "hmm", "hey", "sorry", "please", "so", "well")
    private val CANCELS = listOf("scratch that", "cancel that", "cancel it", "never mind that", "forget that", "forget it")
    private val ENDINGS = listOf(
        "please", "thanks", "thank you", "thank you very much", "thanks a lot", "no worries",
        "never mind", "my mistake", "that's all", "it's fine",
    )
    private val PAUSES = listOf("no wait", "wait no")
    private val AFTER_PAUSE = CANCELS + listOf("cancel", "stop", "don't", "dont", "do not", "don't do that", "don't do it")
    private val STRONG = CANCELS + PAUSES + listOf("not that", "i meant", "i mean", "make it", "change it", "change that")
    private val WEAK = listOf("actually", "no", "don't", "dont", "do not", "wait")

    /** Words too common to name a request by. */
    private val SMALL = setOf(
        "the", "a", "an", "to", "of", "and", "or", "it", "that", "this", "for", "in", "on", "at", "me", "my", "is", "be",
        "do", "with", "your", "you", "i", "we", "us", "them", "then", "please", "just", "one", "what", "what's", "can",
        "could", "would", "will", "should", "now", "there", "here", "all", "some", "any", "not", "but", "so", "too",
    )

    private fun tokens(text: String): List<String> = WORD.findAll(text).map { it.value.lowercase().replace('’', '\'') }.toList()

    private fun questionMark(text: String) = text.any { it in "?？؟" }

    // Rejecting a stale answer needs less certainty than approving a card.
    // Keep the original words for delivery. Strip the address only here.
    internal fun answerAfterCorrection(text: String, bot: CallBot): Boolean {
        val words = tokens(text)
        // A caller can repeat the name or put it on both sides of the answer.
        val names = listOf(bot.name, bot.id).map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
        val unaddressed = buildList {
            var i = 0
            while (i < words.size) {
                val name = names.firstOrNull { words.subList(i, words.size).startsWith(it) }
                if (name == null) add(words[i++]) else i += name.size
            }
        }
        if (YesOrNoRules.judge(unaddressed.joinToString(" ")) != JudgeAnswer.YesOrNo.Unclear) return true
        val reply = unaddressed.dropWhile { it in BEFORE_REPLY || it in YesOrNoRules.FILLERS }
        val first = reply.firstOrNull() ?: return false
        // “When you're ready” and “why not?” can both qualify a yes. Only
        // pass a yes-prefixed clock or calendar question that stands alone.
        // A caller can always ask another question without the leading yes.
        if (first == "yes" && CLOCK_OR_DATE.matches(reply.drop(1).joinToString(" "))) return false
        return first in EMPHATIC || YesOrNoRules.beginsAnswer(reply)
    }

    private val BEFORE_REPLY = LEAD_INS - setOf("ok", "okay")
    private val CLOCK_OR_DATE = Regex("what (time|day|date) is it|what('s|s| is) the (time|day|date)")
    private val EMPHATIC = setOf("absolutely", "definitely", "certainly", "indeed")

    private fun List<String>.startsWith(phrase: List<String>) = size >= phrase.size && subList(0, phrase.size) == phrase

    /** [text]'s words without the lead-ins and bot names before them. */
    private fun said(text: String, names: List<String>): List<String> {
        val own = names.map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
        var words = tokens(text)
        while (words.isNotEmpty()) {
            val name = own.firstOrNull { words.startsWith(it) }
            words = when {
                name != null -> words.drop(name.size)
                words.first() in LEAD_INS -> words.drop(1)
                else -> break
            }
        }
        return words
    }

    // Exclude the address on either side of a marker when matching jobs.
    // Keep the caller’s literal words for addressing and delivery.
    private fun instructions(marker: String, rest: List<String>, names: List<String>): List<String> {
        if (marker !in CANCELS && marker !in PAUSES) return said(rest.joinToString(" "), names)
        val words = withoutPoliteness(rest, names)
        return if (marker in CANCELS && words.joinToString(" ") in CANCELS) emptyList() else words
    }

    private fun withoutPoliteness(rest: List<String>, names: List<String>): List<String> {
        val endings = (names + ENDINGS).map(::tokens).filter { it.isNotEmpty() }.sortedByDescending { it.size }
        var words = said(rest.joinToString(" "), names)
        while (true) {
            val tail = endings.firstOrNull { words.takeLast(it.size) == it } ?: break
            words = words.dropLast(tail.size)
        }
        return words
    }

    /** A name or an answer to a previous card is not a fresh request. */
    internal fun freshRequest(turn: JudgeQueue.Line, bot: CallBot, bots: List<CallBot>): Boolean {
        val text = turn.text
        if (AddressingRules.addressed(turn.addressingText, bot.id, bots).botId != bot.id || AsideGuard.bareName(text, bots) != null) return false
        val words = withoutPoliteness(tokens(text), listOf(bot.name, bot.id))
        return words.isNotEmpty() && YesOrNoRules.judge(words.joinToString(" ")) == JudgeAnswer.YesOrNo.Unclear
    }

    // Exact local instructions. Reserve even a late or unnamed attempt before any free-text card.
    internal enum class FollowUp(val phrase: String) {
        Use("I checked, use my correction"), Reset("I checked, start fresh");

        private val words = tokens(phrase)
        // Keep questions reserved locally in matches(). Only an instruction
        // may reuse saved words or end a wait for the original outcome.
        fun named(text: String, bot: CallBot) =
            !questionMark(text) && tokens(text) == tokens(bot.name) + words
        fun begins(text: String, bot: CallBot) = (tokens(bot.name) + words).startsWith(tokens(text))
        fun matches(text: String) = tokens(text).takeLast(words.size) == words
    }

    internal fun followUp(text: String) = FollowUp.entries.firstOrNull { it.matches(text) }

    /** Splitting "Otto, stop, don't" from its continuation can turn a refusal into an instruction. */
    internal fun unfinishedNegation(text: String, names: List<String>): Boolean =
        when (said(text, names)) {
            listOf("don't"), listOf("dont"), listOf("do", "not") -> true
            else -> false
        }

    /** The marker [words] start with, and the words after it (lead-ins dropped), or null if none. */
    private fun marked(words: List<String>): Pair<String, List<String>>? {
        val marker = (STRONG + WEAK).map { it.split(' ') }.firstOrNull { words.startsWith(it) } ?: return null
        return marker.joinToString(" ") to words.drop(marker.size).dropWhile { it in LEAD_INS }
    }

    // The approval grammar also hears "cancel" as a no. After a pause it cancels work,
    // without answering a card. A bare yes or no remains ineligible for either action.
    private fun answerOnly(marker: String, request: String): Boolean =
        !(marker in PAUSES && request in AFTER_PAUSE) && YesOrNoRules.judge(request) != JudgeAnswer.YesOrNo.Unclear

    /** A completed pause needs actual instructions. It cannot answer a card or become a new turn. */
    internal fun incompleteChange(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        if (marker !in STRONG || marker in CANCELS) return false
        val request = if (marker in PAUSES) instructions(marker, rest, names).joinToString(" ")
            else said(rest.joinToString(" "), names).joinToString(" ")
        return request.isEmpty() || (marker in PAUSES && answerOnly(marker, request))
    }

    /** During playback even "no wait, stop" identifies no job. Use the same speech tails
     *  as the interruption itself, so "stop talking" and "stop the timer" stay distinct. */
    internal fun stopsPlaybackOnly(text: String, names: List<String>): Boolean {
        val words = said(text, names)
        val pause = marked(words)?.takeIf { it.first in PAUSES }
        val rest = withoutPoliteness(pause?.second ?: words, names)
        return rest.firstOrNull() == "stop" && InterruptionRules.withoutStop(rest.joinToString(" ")).isEmpty()
    }

    // null leaves a speech stop or a replacement to its own grammar. An empty
    // reference keeps an unclear cancellation local while work is outstanding.
    private fun stopSubject(words: List<String>, names: List<String>): List<String>? {
        val lead = marked(words)?.takeUnless { it.first in REFUSALS }
        val direct = words.firstOrNull() in listOf("stop", "cancel")
        val phrase = withoutPoliteness(if (direct) words else lead?.second ?: words, names)
        // Playback can consume every “stop” in “stop, stop sending”. Match the
        // last verb in the opening run, before stripping playback or choosing
        // a job. Never search past a negation or into the body of a request.
        val verb = phrase.takeWhile { it == "stop" || it == "cancel" || it == "wait" || it in LEAD_INS }
            .indexOfLast { it == "stop" || it == "cancel" }
        if (verb < 0 || verb == phrase.lastIndex) return null
        val request = phrase.drop(verb)

        // “Cancel that, email Lee instead” gives a new instruction. In “cancel
        // that email to Sam instead”, Sam constrains the job to be stopped.
        val instead = request.last() == "instead"
        if (request.startsWith(listOf("cancel", "that"))) {
            if (request.size == 2 || request[2] in SMALL) return null
            if (instead && request.size == 5 && request[3] !in SMALL) return null
        }
        val rest = if (instead) request.dropLast(1) else request
        val objectWords = rest.drop(1).dropWhile { it in ARTICLES }
        if (request[1] in ARTICLES) return objectWords
        // Keep the verb through playback stripping. Unknown activity or extra
        // qualifiers cannot be sent to the bot as a new interruption.
        val afterVerb = rest.drop(2)
        return when (request[1]) {
            "sending" -> afterVerb.dropWhile { it in ARTICLES }.takeIf { it.firstOrNull() in SEND_OBJECTS }.orEmpty()
            "emailing" -> listOf("email", "to") + afterVerb
            in SEND_OBJECTS, "timer", "alarm", "reminder" -> objectWords
            else -> when {
                request[1].endsWith("ing") && request[1] != "talking" -> emptyList()
                request.first() == "cancel" && request[1] !in SMALL -> objectWords
                else -> null
            }
        }
    }

    /** A cancellation can overlap the stop grammar. Parse the original before losing "that"
     *  from "never mind that". Preserve the literal continuation. */
    internal data class Playback(val marker: String?, val words: String)

    internal fun playbackChange(text: String, names: List<String>, stripped: String): Playback? {
        val words = said(text, names)
        // “Stop, email Alex instead of Sam” stops speech before changing a
        // recipient. Keep the actual change, including both names.
        if (words.firstOrNull() == "stop" && insteadOf(words) &&
            replaces(said(stripped, names))) return Playback(null, stripped)
        if (stopSubject(words, names) != null) {
            val first = WORD.findAll(text).toList().takeLast(words.size).first()
            return Playback(null, text.substring(first.range.first))
        }
        val (marker, _) = marked(words) ?: return null
        // A weak wait must still meet the normal job and change requirements.
        if (marker !in STRONG && marker != "wait") return null
        // Keep a cancellation intact even when stripping the stop would leave a polite ending.
        val only = cancelOnly(text, names)
        if (marker !in CANCELS && !only) return Playback(marker, stripped)
        val count = if (only) words.size else words.size - marker.split(' ').size
        val first = WORD.findAll(text).toList().takeLast(count).first()
        return Playback(marker.takeUnless { only }, text.substring(first.range.first))
    }

    // Playback consumes "wait" but leaves "no". Look past it for an address and a job, keeping
    // the actual words in the request: "wait, no more email" must never become "more email".
    private val leadingNo = Regex("""^no(?:[\s,.;:!?-]+|$)""", RegexOption.IGNORE_CASE)
    internal fun afterMarker(marker: String?, text: String): String =
        if (marker == "wait no") text.replaceFirst(leadingNo, "") else text

    /** A name after the stop belongs to addressing. Matching it could pick any of that bot's jobs. */
    internal fun playbackRequest(marker: String, text: String, names: List<String>): String? {
        val words = said(afterMarker(marker, text), names)
        val rest = instructions(marker, words, names).joinToString(" ")
        if (rest.isEmpty()) return marker.takeIf { it in CANCELS }
        if (answerOnly(marker, rest)) return null
        // Tokenisation removed the punctuation used to distinguish a question from a command.
        return if (questionMark(text)) "$marker, $rest?" else "$marker, $rest"
    }

    // Only the complete “<object> to <one recipient>” form separates a
    // destination from an object. Never shorten a qualified title to its noun.
    private fun List<String>.sendObject(): List<String> =
        if (size == 3 && first() in SEND_OBJECTS && this[1] == "to") dropLast(2) else this

    // A reply to an ordinary question is not another candidate for a job stop.
    // Retain the actions whose results the matcher can identify during playback.
    internal fun tracksAction(text: String, names: List<String>): Boolean =
        Job(said(text, names)).tracksAction

    // Derive the job from its leading instruction. A timer's reminder and an email's
    // body are not jobs, even when they contain the exact words of a cancellation.
    private class Job(val words: List<String>) {
        private val verb = words.firstOrNull()
        private val objectWords = words.drop(1).dropWhile { it in ARTICLES }
        private val subject = when (verb) {
            "email" -> "email"
            "set" -> objectWords.firstOrNull()?.takeIf { it in SCHEDULED_JOBS }
            "send" -> objectWords.firstOrNull()?.takeIf { it in SEND_OBJECTS }
            else -> null
        }
        // A first name alone does not establish a multi-word recipient.
        val recipient = when {
            verb == "email" -> words.drop(1).dropWhile { it == "to" }
            verb == "send" && objectWords.getOrNull(1) == "to" -> objectWords.drop(2)
            else -> emptyList()
        }.takeWhile { it !in ARTICLES && it != "about" }.singleOrNull()
        val isSend get() = verb == "email" || verb == "send"
        val isTimer get() = subject == "timer"
        val tracksAction get() = isSend || subject != null || verb == "check"

        // “For rent” identifies a reminder. Treat the whole description as
        // identifying unless both timers are unlabelled and only the duration changes.
        fun matchesSchedule(reference: List<String>): Boolean {
            if (subject !in SCHEDULED_JOBS || subject != reference.firstOrNull()) return false
            if (objectWords == reference) return true
            return isTimer && (objectWords.size == 1 || duration(objectWords)) && duration(reference)
        }

        private fun duration(timer: List<String>): Boolean {
            val words = timer.drop(if (timer.getOrNull(1) == "for") 2 else 1)
            val n = words.firstOrNull() ?: return false
            return (n in NUMBERS || n.toIntOrNull() != null) && (words.size == 1 ||
                (words.size == 2 && words.last() in setOf("second", "seconds", "minute", "minutes", "hour", "hours")))
        }

        fun matches(reference: List<String>): Boolean {
            if (subject == null || reference.firstOrNull() != subject) return false
            if (verb == "send") return reference == objectWords || reference == objectWords.sendObject()
            return reference.size == 1 || (isSend && reference.size == 3 &&
                reference[1] == "to" && reference.last() == recipient)
        }

        // In “email Alex the June report”, Alex is new. The document
        // identifies the old job. Compare the whole description in place,
        // never a word from the recipient, subject line or message body.
        private fun document(line: List<String>): List<String>? {
            val first = if (line.getOrNull(1) in ARTICLES) 1 else 2
            return line.drop(first).takeIf { it.size >= 2 && it.first() in ARTICLES }
        }

        fun matchesEmail(change: List<String>): Boolean {
            if (subject != "email" || (verb == "send" && objectWords.sendObject().size != 1)) return false
            if (change.size == 2 && change.last() !in ARTICLES) return true
            // “Email Alex, I don't want Sam” identifies the old recipient.
            if (change.size == 6 && change.subList(2, 5) == listOf("i", "don't", "want"))
                return change.last() == recipient
            val proposed = document(change) ?: return false
            return verb == "email" && document(words) == proposed
        }

        // A shared ending (“on Friday”) or a common opening cannot identify
        // the job. For a lookup, allow just one recognised time to change
        // and require the entire subject to stay in place.
        fun matchesRequest(request: List<String>): Boolean {
            if (words.size < 2 || words.size != request.size || verb != request.first()) return false
            if (words == request) return true
            if (verb != "check") return false
            val i = words.indices.singleOrNull { words[it] != request[it] } ?: return false
            val first = if (words[1] in ARTICLES) 2 else 1
            return when {
                i == first && i < words.lastIndex -> words[i] in DAY_PARTS && request[i] in DAY_PARTS
                i == words.lastIndex && i > first + 1 && words[i - 1] == "on" ->
                    words[i] in WEEKDAYS && request[i] in WEEKDAYS
                else -> false
            }
        }

        // “Use Alex for the report on taxes” identifies the whole document.
        // A matching action, recipient or first word cannot stand in for it.
        fun matchesObject(reference: List<String>): Boolean {
            if (reference.isEmpty()) return false
            if (reference.first() in SCHEDULED_JOBS) return matchesSchedule(reference)
            if (!isSend) return false
            if (matches(reference)) return true
            return verb == "email" && reference.first() == "report" && document(words)?.drop(1) == reference
        }
    }

    private val DAY_PARTS = setOf("morning", "afternoon", "evening", "night")
    private val WEEKDAYS = setOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
    private val SCHEDULED_JOBS = setOf("timer", "alarm", "reminder")
    private val SEND_OBJECTS = setOf("email", "message", "report")
    private val ARTICLES = setOf("a", "an", "the", "my", "our", "this", "that")

    private fun insteadOf(words: List<String>) = words.windowed(2).any { it == listOf("instead", "of") }

    private fun replaces(words: List<String>) =
        words.firstOrNull() in listOf("email", "send") && "instead" in words

    // While a recovered report is still synthesizing, playback has not stripped a
    // repeated “wait, Otto, wait”. Match the remaining words, including any “instead”.
    internal fun afterRepeatedWait(text: String, names: List<String>): String {
        var words = said(text, names)
        var count = 0
        while (words.firstOrNull() == "wait" && words.getOrNull(1) != "no") {
            count++
            words = said(words.drop(1).joinToString(" "), names)
        }
        if (count < 2 || words.isEmpty()) return text
        return text.substring(WORD.findAll(text).toList().takeLast(words.size).first().range.first)
    }

    /** No change means ordinary speech. A change without a unique target needs clarification. */
    internal data class Change<T : Any>(val target: T?, val mentioned: T? = null)

    internal fun <T : Any> change(text: String, outstanding: Map<T, String>, names: List<String>): Change<T>? {
        if (outstanding.isEmpty()) return null
        val words = said(text, names)
        val unclear = Change<T>(null)
        // Before removing a marker such as "don't", check what it negates.
        // "Don't stop the email" must neither stop work nor answer its card.
        val stop = words.indexOfFirst { it == "stop" || it == "cancel" }
        if (stop > 0 && words.take(stop).any { it in NEGATIONS }) return unclear
        val jobs = outstanding.mapValues { Job(said(it.value, names)) }
        // A replacement can end with “instead” without an opening marker.
        // Decide whether to change work before trying to identify its subject.
        val prefix = marked(words) ?: if ("instead" in words) "instead" to words else null
        // “Email Alex instead of Sam” identifies the old recipient explicitly.
        // Check that constraint before any rule can fall back to a lone job.
        // Outside this short form, ask rather than guess which part changed.
        if (insteadOf(words)) {
            val (marker, after) = prefix ?: return unclear
            if (marker in REFUSALS) return unclear
            val rest = instructions(marker, after, names)
            if (questionMark(text) || rest.size != 5 || rest.first() != "email" ||
                rest.subList(2, 4) != listOf("instead", "of") || rest[1] == rest.last()) return unclear
            val before = listOf("email", "to", rest.last())
            return Change(jobs.filterValues { it.matches(before) }.keys.singleOrNull())
        }
        // “To” can introduce the proposed recipient or identify the original
        // reminder (“to pay rent”). Never drop a reminder's identifying words.
        val subject = if (words.startsWith(listOf("change", "that"))) {
            val original = words.drop(2)
            original.sendObject()
        } else stopSubject(words, names)
        if (subject != null) {
            if (subject.isEmpty() || questionMark(text)) return unclear
            val matches = jobs.filterValues { it.matches(subject) }
            return Change(matches.keys.singleOrNull())
        }
        val (marker, after) = prefix ?: return null
        val rest = instructions(marker, after, names)
        if (rest.isEmpty() && marker !in CANCELS) return null
        val question = questionMark(text) || rest.firstOrNull() in QUESTIONS
        if (cancelOnly(text, names)) return if (question) unclear else Change(outstanding.keys.singleOrNull())

        // Neither a conversational marker nor a shared word establishes an instruction.
        // Require a change or a repeated action, and never break a tie by recency.
        val content = rest.filter { it.length >= 3 && it !in SMALL && it != "instead" }.toSet()
        val mentionsJob = jobs.values.any { job -> job.words.any { it in content } }
        val pointsBack = "instead" in rest || rest.windowed(2).any { it == listOf("the", "other") }
        if (marker !in STRONG && !pointsBack && !mentionsJob) return null
        if (question) return unclear
        // With “don't”, the first clause describes the job to withdraw.
        // Match the whole first clause. “Email Sam” alone can name an email
        // to Sam, but “email Sam the invoice” cannot stand in for his report.
        if (marker in REFUSALS) {
            val split = (2 until rest.size).firstOrNull { rest[it] == rest.first() || rest[it] == "use" }
                ?: return unclear
            if (rest.last() != "instead" || split + 2 >= rest.size) return unclear
            val prior = rest.take(split)
            val original = jobs.filterValues { job ->
                if (prior.size == 2 && prior.first() == "email") job.matches(listOf("email", "to", prior.last()))
                else prior == job.words
            }
            return Change(original.keys.singleOrNull())
        }
        // “Make it fifteen” can adjust a sole timer. It cannot select a different kind of job.
        if (marker == "make it" && rest.singleOrNull()?.let { it.toIntOrNull() != null || it in NUMBERS } == true) {
            val only = jobs.entries.singleOrNull() ?: return unclear
            return if (only.value.isTimer) Change(only.key) else unclear
        }
        val request = if (rest.lastOrNull() == "instead") rest.dropLast(1) else rest
        // A new time or recipient can qualify a send. Any other words could
        // name a different document. Leave the jobs alone and ask.
        fun knownSendTail(tail: List<String>) = tail.isEmpty() ||
            tail.singleOrNull() in setOf("today", "tomorrow", "now") ||
            (tail.size == 2 && tail.first() == "to")
        // "Send it" or a reference to the recipient's address can only refer
        // back to a send. A shared name alone cannot select a timer.
        val address = marker in CANCELS && rest.firstOrNull() in NEGATIONS && "address" in rest
        if (address || (pointsBack && rest.startsWith(listOf("send", "it")))) {
            val only = jobs.entries.singleOrNull() ?: return unclear
            if (!only.value.isSend || (!address && !knownSendTail(request.drop(2)))) return unclear
            if (address && rest.none { it.endsWith("'s") && it.dropLast(2) == only.value.recipient }) return unclear
            return Change(only.key)
        }
        // A repeated action or its direct object must identify the job. Never
        // search the rest of a message or reminder for another action.
        val action = rest.firstOrNull()
        val objectWord = rest.getOrNull(1)?.takeIf { it in ARTICLES }?.let { rest.getOrNull(2) }
        val reference = when (action) {
            "set" -> request.drop(1).dropWhile { it in ARTICLES }
            "send", "make", "change", "stop", "cancel" -> if (objectWord != null) request.drop(2) else emptyList()
            "use" -> request.dropWhile { it != "for" }.drop(1)
                .takeIf { it.firstOrNull() in ARTICLES }?.drop(1).orEmpty()
            "more" -> if (marker == "wait no") request.drop(1) else emptyList()
            else -> emptyList()
        }
        // “For Alex” can be part of a title just like “for 2027”.
        // Keep the entire object even if the last word looks like a name.
        val candidates = jobs.filterValues { job ->
            when (action) {
                "send" -> job.isSend && knownSendTail(reference.drop(1)) &&
                    job.matchesObject(if (reference.size == 2) reference.dropLast(1) else reference.sendObject())
                "set" -> job.matchesSchedule(reference)
                "make", "use", "change", "stop", "cancel", "more" ->
                    job.matchesObject(reference)
                "email" -> job.matchesEmail(request)
                else -> action in content && job.matchesRequest(request)
            }
        }
        // A second change can mention the same document without repeating
        // the action. Preserve that link for the stale warning only.
        if (candidates.isEmpty() && pointsBack && objectWord != null) {
            return Change(null, mentioned = jobs.filterValues { it.matchesObject(listOf(objectWord)) }.keys.singleOrNull())
        }
        val id = candidates.keys.singleOrNull() ?: return unclear
        val change = pointsBack || marker in CANCELS || action in listOf("change", "make", "use", "stop", "cancel") ||
            (marker == "wait no" && action == "more") || marker in PAUSES || action == "set"
        return if (change) Change(id) else unclear
    }

    private val NUMBERS = setOf(
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve",
        "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty", "thirty",
        "forty", "fifty", "sixty",
    )
    private val REFUSALS = setOf("don't", "dont", "do not")
    private val NEGATIONS = setOf("don't", "dont", "not", "never")
    private val QUESTIONS = setOf(
        "what", "what's", "when", "where", "who", "which", "why", "how", "was", "were", "is", "are",
        "can", "could", "would", "should", "did", "does", "will", "has", "have",
    )

    /** Whether [text] only cancels ("scratch that"), asking for nothing in its place. */
    fun cancelOnly(text: String, names: List<String>): Boolean =
        stopSubject(said(text, names), names) != null || bareCancellation(text, names)

    // Once the run that set a timer is over, “stop the timer” is an ordinary request.
    // Only a fragment like “scratch that” has no meaning without an outstanding job.
    internal fun bareCancellation(text: String, names: List<String>): Boolean {
        val (marker, rest) = marked(said(text, names)) ?: return false
        val request = instructions(marker, rest, names)
        return (marker in CANCELS && request.isEmpty()) || (marker in PAUSES && request.joinToString(" ") in AFTER_PAUSE)
    }
}
