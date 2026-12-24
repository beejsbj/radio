package dev.burooj.cockpitradio.command

import kotlin.math.abs

data class InstalledApp(
    val packageId: String,
    val name: String,
)

sealed interface AppMatch {
    data class Single(
        val app: InstalledApp,
    ) : AppMatch

    /** Two or more similar apps matched — ask him and open neither. */
    data class Ambiguous(
        val candidates: List<InstalledApp>,
    ) : AppMatch

    data object None : AppMatch
}

/**
 * Finds the installed app matching a spoken name (adapted from Skysurf's `Apps`).
 * Unlike Skysurf, ties or multiple similar matches return [AppMatch.Ambiguous] so Radio asks first.
 */
object AppMatcher {
    private val aliases =
        mapOf(
            "alarms" to "clock",
            "timer" to "clock",
            "browser" to "chrome",
            "mail" to "gmail",
            "email" to "gmail",
            "dialer" to "phone",
            "sms" to "messages",
            "messenger" to "messages",
            "translator" to "translate",
            "files" to "my files",
            "recorder" to "voice recorder",
            "reminders" to "reminder",
            "insta" to "instagram",
            "twitter" to "x",
        )

    private val stripPrefixes = listOf("samsung ", "google ")
    private val stripSuffixes = listOf(" app")

    /** True when he used another word for the app called [name], such as "alarms" for Clock. */
    fun aliasIn(
        said: Set<String>,
        name: String,
    ): Boolean = aliases.any { (word, app) -> word in said && app == normalizeLabel(name) }

    fun match(
        query: String,
        apps: List<InstalledApp>,
    ): AppMatch {
        val raw = normalizeLabel(query)
        if (raw.isEmpty() || apps.isEmpty()) return AppMatch.None
        val cleaned =
            stripSuffixes.fold(raw) { acc, s -> acc.removeSuffix(s).trim() }
                .removePrefix("the ")
                .removePrefix("my ")
                .removePrefix("app ")
                .trim()
        val variants =
            buildList {
                add(cleaned)
                aliases[cleaned]?.let { add(it) }
                for (prefix in stripPrefixes) {
                    if (cleaned.startsWith(prefix)) add(cleaned.removePrefix(prefix))
                }
            }.filter { it.isNotEmpty() }.distinct()

        val normalizedApps = apps.map { app -> app to normalizeLabel(app.name) }

        // 1. Exact label match, first with nothing left out: "App Manager" is not the Manager app.
        for (v in listOf(raw, raw.removePrefix("the ").removePrefix("my ")) + variants) {
            val exact =
                normalizedApps
                    .filter { (_, label) ->
                        label == v || stripPrefixes.any { label.removePrefix(it) == v }
                    }.map { it.first }
                    .distinctBy { it.packageId }
            if (exact.isEmpty()) continue
            // "Pine Note" and "Pine Notes" sound the same
            val alike = normalizedApps.filter { (app, label) -> app in exact || label.removeSuffix("s") == v.removeSuffix("s") }.map { it.first }.distinctBy { it.packageId }
            return if (alike.size == 1) AppMatch.Single(alike.first()) else AppMatch.Ambiguous(alike)
        }

        // 2. Whole-word match (catches "Work Notes" & "Home Notes" for "notes", "Alpha Bank" & "Beta Bank" for "bank").
        for (v in variants) {
            val wordMatches =
                normalizedApps
                    .filter { (_, label) ->
                        label.startsWith("$v ") || label.endsWith(" $v") || " $label ".contains(" $v ")
                    }.map { it.first }
                    .distinctBy { it.packageId }
            if (wordMatches.size == 1) return AppMatch.Single(wordMatches.first())
            if (wordMatches.size > 1) return AppMatch.Ambiguous(wordMatches)
        }

        // 3. Prefix match.
        for (v in variants) {
            if (v.length < 3) continue
            val prefixMatches =
                normalizedApps
                    .filter { (_, label) -> label.startsWith(v) }
                    .map { it.first }
                    .distinctBy { it.packageId }
            if (prefixMatches.size == 1) return AppMatch.Single(prefixMatches.first())
            if (prefixMatches.size > 1) return AppMatch.Ambiguous(prefixMatches)
        }

        // 4. Fuzzy match for minor speech-recognition typos.
        for (v in variants) {
            if (v.length < 5) continue
            val maxDist = (v.length / 4).coerceAtLeast(1)
            val scored =
                normalizedApps
                    .map { (app, label) -> app to levenshtein(v, label) }
                    .filter { it.second <= maxDist }
                    .sortedBy { it.second }
            if (scored.isEmpty()) continue
            val bestDist = scored.first().second
            val close = scored.filter { it.second <= bestDist + 1 }.map { it.first }.distinctBy { it.packageId }
            return if (close.size == 1) AppMatch.Single(close.first()) else AppMatch.Ambiguous(close)
        }

        return AppMatch.None
    }

    private fun levenshtein(
        a: String,
        b: String,
    ): Int {
        if (abs(a.length - b.length) > 3) return 99
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val row = IntArray(b.length + 1)
            row[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                row[j] = minOf(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + cost)
            }
            prev = row
        }
        return prev[b.length]
    }
}
