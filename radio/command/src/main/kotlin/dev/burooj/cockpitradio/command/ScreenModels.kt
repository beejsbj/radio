package dev.burooj.cockpitradio.command

import kotlin.math.abs

/** One element parsed from `get_screen_state`. Password text is always stripped before leaving the parser. */
data class ScreenElement(
    val id: String,
    val className: String,
    val role: String,
    val text: String,
    val desc: String,
    val resId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val onScreen: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val focusable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val enabled: Boolean,
    val password: Boolean,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    /** Safe label for prompts and logs; password contents are never exposed. */
    val safeLabel: String
        get() =
            when {
                password -> "(password field)"
                text.isNotBlank() -> text
                desc.isNotBlank() -> desc
                resId.isNotBlank() -> resId.substringAfterLast('/')
                else -> ""
            }

    /** Compact line suitable for hosted or local decision models (no password values). */
    fun toPromptLine(): String =
        buildString {
            append(id).append(' ').append(role)
            if (safeLabel.isNotBlank()) {
                append(" \"").append(safeLabel.take(80)).append('"')
            }
            if (editable && !password) append(" editable")
            if (scrollable) append(" scrollable")
            if (clickable) append(" clickable")
            if (!onScreen) append(" offscreen")
        }
}

data class ScreenSnapshot(
    val packageName: String,
    val activityName: String,
    val width: Int,
    val height: Int,
    val elements: List<ScreenElement>,
) {
    /** Stable content signature ignoring coordinates that only shift by focus. */
    val fingerprint: String by lazy {
        buildString {
            append(packageName).append('|').append(activityName).append('|')
            for (el in elements) {
                append(el.id).append(':')
                append(el.role).append(':')
                append(if (el.password) "***" else el.text.take(40)).append(':')
                append(if (el.password) "" else el.desc.take(30)).append(':')
                append(el.onScreen).append(el.editable).append(el.clickable).append(';')
            }
        }
    }

    /** True when the visible package, roles, and safe labels match [other]. */
    fun samePage(other: ScreenSnapshot): Boolean {
        if (packageName != other.packageName) return false
        if (elements.size != other.elements.size) return false
        return elements.zip(other.elements).all { (a, b) ->
            a.id == b.id &&
                a.role == b.role &&
                a.safeLabel == b.safeLabel &&
                a.onScreen == b.onScreen &&
                a.editable == b.editable &&
                a.clickable == b.clickable
        }
    }

    /** Refind the same element after the screen moved (ported from Skysurf's Screen.resolve). */
    fun resolve(old: ScreenElement): ScreenElement? {
        val exact =
            elements.filter {
                it.role == old.role && it.resId == old.resId && it.safeLabel == old.safeLabel && !old.password
            }
        val pool =
            exact.ifEmpty {
                if (!old.password && old.safeLabel.isNotBlank()) {
                    elements.filter { it.safeLabel == old.safeLabel && it.clickable == old.clickable }
                } else {
                    emptyList()
                }
            }.ifEmpty {
                if (old.resId.isNotBlank()) {
                    elements.filter { it.resId == old.resId && it.role == old.role }.takeIf { it.size == 1 }.orEmpty()
                } else {
                    emptyList()
                }
            }
        return pool.minByOrNull { abs(it.centerX - old.centerX) + abs(it.centerY - old.centerY) }
    }

    /** Find the best matching element by visible label (ported from Skysurf's Screen.byLabel). */
    fun byLabel(
        query: String,
        loose: Boolean = true,
    ): ScreenElement? {
        val q = normalizeLabel(query)
        if (q.isEmpty()) return null
        val usable = elements.filter { !it.password && it.enabled }
        fun best(predicate: (String) -> Boolean) =
            usable
                .filter { predicate(normalizeLabel(it.safeLabel)) }
                .sortedWith(compareBy({ !(it.clickable || it.editable) }, { !it.onScreen }, { it.safeLabel.length }))
                .firstOrNull()
        usable.firstOrNull { it.editable && normalizeLabel(it.desc) == q }?.let { return it }
        return best { it == q } ?: best { it.startsWith(q) } ?: if (loose) best { " $it ".contains(" $q ") } else null
    }

    /** Return enabled elements ranked by relevance to [goal] and [textToType] (ported from localdive). */
    fun rankElements(
        goal: String,
        textToType: String = "",
        limit: Int = 40,
    ): List<ScreenElement> {
        val query = normalizeLabel("$goal $textToType")
        val queryTokens = query.split(' ').filter { it.length > 1 }.toSet()
        return elements
            .filter { it.enabled && (it.clickable || it.editable || it.scrollable || it.safeLabel.isNotBlank()) }
            .sortedWith(
                compareByDescending<ScreenElement> { el ->
                    var score = 0.0
                    val label = normalizeLabel(el.safeLabel)
                    val labelTokens = label.split(' ').filter { it.length > 1 }.toSet()
                    if (labelTokens.isNotEmpty() && queryTokens.isNotEmpty()) {
                        val overlap = queryTokens.intersect(labelTokens).size.toDouble()
                        score += (overlap / labelTokens.size) * 2.0
                        score += overlap * 0.5
                    }
                    if (textToType.isNotBlank() && el.editable && !el.password) score += 2.0
                    if (el.clickable) score += 0.4
                    if (el.onScreen) score += 0.5
                    if (el.password) score -= 5.0
                    score
                }.thenBy { it.top }.thenBy { it.left },
            ).take(limit)
    }

    /** Formats screen elements for a model prompt; password values are always omitted. */
    fun toSafePrompt(
        goal: String,
        textToType: String = "",
        limit: Int = 40,
    ): String =
        buildString {
            appendLine("app: $packageName")
            val ranked = rankElements(goal, textToType, limit)
            for (el in ranked) {
                appendLine(el.toPromptLine())
            }
        }.trimEnd()
}

object ScreenParser {
    private val APP_LINE = Regex("""^app:(\S*)\s+activity:(\S*)""")
    private val WINDOW_LINE = Regex("""^---\s+window:\S+.*?\bpkg:(\S+)(?:.*?\bactivity:(\S+))?.*?\bfocused:(true|false)""")
    private val SCREEN_LINE = Regex("""^screen:(\d+)x(\d+)""")
    private val BOUNDS_BRACKET_RE = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
    private val BOUNDS_CSV_RE = Regex("""^(-?\d+),(-?\d+),(-?\d+),(-?\d+)$""")
    private val NORM_RE = Regex("""[^\p{L}\p{N}]+""")

    /** Parses `get_screen_state` compact TSV output (single- or multi-window). Password values are scrubbed. */
    fun parse(raw: String): ScreenSnapshot {
        var packageName = ""
        var activityName = ""
        var currentWinPkg = ""
        var currentWinFocused = false
        var width = 0
        var height = 0
        var inTable = false
        val elements = mutableListOf<ScreenElement>()

        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.startsWith("hierarchy:") || line.startsWith("Nodes with actions:")) {
                inTable = false
                continue
            }
            WINDOW_LINE.find(line)?.let {
                inTable = false
                val pkg = it.groupValues[1]
                val act = it.groupValues[2]
                val focused = it.groupValues[3] == "true"
                currentWinPkg = pkg
                currentWinFocused = focused
                if (focused || (packageName.isEmpty() && pkg != "com.android.systemui" && pkg != "unknown")) {
                    packageName = pkg
                    if (act.isNotBlank()) activityName = act
                }
                continue
            }
            if (!inTable) {
                APP_LINE.find(line)?.let {
                    packageName = it.groupValues[1]
                    activityName = it.groupValues[2]
                    currentWinPkg = packageName
                    currentWinFocused = true
                }
                SCREEN_LINE.find(line)?.let {
                    width = it.groupValues[1].toIntOrNull() ?: 0
                    height = it.groupValues[2].toIntOrNull() ?: 0
                }
                if (line.startsWith("node_id\t")) {
                    inTable = true
                }
                continue
            }
            // Skip system UI / keyboard noise when parsing multi-window trees unless it's the focused window.
            if (!currentWinFocused && currentWinPkg == "com.android.systemui") continue
            val cols = line.split('\t')
            if (cols.size < 7) continue
            val id = cols[0].trim()
            if (id.isEmpty()) continue
            val className = cols[1].trim()
            val flags = cols[6].split(',').map { it.trim() }.toSet()
            val isPassword = "pwd" in flags || className.contains("password", ignoreCase = true)
            val boundsRaw = cols[5].trim()
            val bm = BOUNDS_BRACKET_RE.find(boundsRaw) ?: BOUNDS_CSV_RE.matchEntire(boundsRaw)
            val l = bm?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val t = bm?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val r = bm?.groupValues?.get(3)?.toIntOrNull() ?: 0
            val b = bm?.groupValues?.get(4)?.toIntOrNull() ?: 0
            val editable = "edt" in flags || className.endsWith("EditText")
            val clickable = "clk" in flags
            val scrollable = "scr" in flags
            // CompactTreeFormatter emits "-" for missing text/desc/resId fields.
            val rawText = decodeField(cols[2])
            val rawDesc = decodeField(cols[3])
            val rawResId = decodeField(cols[4])
            elements +=
                ScreenElement(
                    id = id,
                    className = className,
                    role = roleOf(className, editable, clickable, scrollable),
                    text = if (isPassword) "" else rawText,
                    desc = if (isPassword) "" else rawDesc,
                    resId = rawResId,
                    left = l,
                    top = t,
                    right = r,
                    bottom = b,
                    onScreen = "on" in flags,
                    clickable = clickable,
                    longClickable = "lclk" in flags,
                    focusable = "foc" in flags,
                    scrollable = scrollable,
                    editable = editable,
                    enabled = "ena" in flags,
                    password = isPassword,
                )
        }
        return ScreenSnapshot(packageName, activityName, width, height, elements)
    }

    private fun roleOf(
        className: String,
        editable: Boolean,
        clickable: Boolean,
        scrollable: Boolean,
    ): String {
        val simple = className.substringAfterLast('.').lowercase()
        return when {
            editable || "edittext" in simple -> "textbox"
            "switch" in simple -> "switch"
            "checkbox" in simple -> "checkbox"
            "radio" in simple -> "radio"
            "button" in simple -> "button"
            "tab" in simple -> "tab"
            scrollable -> "list"
            clickable -> "button"
            "textview" in simple -> "text"
            "imageview" in simple -> "image"
            else -> simple.ifBlank { "view" }
        }
    }

    private fun decodeField(raw: String): String = raw.trim().let { if (it == NULL_MARKER) "" else it }

    private const val NULL_MARKER = "-"

    fun normalize(s: String): String = s.lowercase().replace(NORM_RE, " ").trim()
}

internal fun normalizeLabel(s: String): String = ScreenParser.normalize(s)
