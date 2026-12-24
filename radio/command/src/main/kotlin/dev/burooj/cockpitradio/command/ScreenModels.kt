package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.PageBar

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
    /** [text] is only what an empty field shows, not something he wrote. */
    val hint: Boolean = false,
) {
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
}

data class ScreenSnapshot(
    val packageName: String,
    val activityName: String,
    val width: Int,
    val height: Int,
    val elements: List<ScreenElement>,
    /** What the page in front is called, when Android says. */
    val title: String = "",
) {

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

    /**
     * True when this is still the page that [other] was. Another chat in the same app has the same title and the same
     * field, so the bar at the top counts as well.
     */
    fun samePlace(other: ScreenSnapshot): Boolean = packageName == other.packageName && title == other.title && bar() == other.bar()

    private fun bar(): List<String> {
        val (texts, icons) = elements.filter { it.onScreen && !it.password && !it.editable && it.bottom <= height * TOP_BAR }.partition { it.text.isNotBlank() }
        return PageBar.steady(texts.map { it.text }, icons.map { it.desc }.filter { it.isNotBlank() })
    }

    private companion object {
        const val TOP_BAR = 0.15
    }
}

object ScreenParser {
    private val APP_LINE = Regex("""^app:(\S*)\s+activity:(\S*)""")
    private val WINDOW_LINE = Regex("""^---\s+window:\S+.*?\bpkg:(\S+)(?:.*?\bactivity:(\S+))?.*?\bfocused:(true|false)""")
    private val WINDOW_TITLE = Regex("""\btitle:(.*?)\s+(?:activity|layer):""")
    private const val KEYBOARD = "type:INPUT_METHOD"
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
        var keyboard = false
        var title = ""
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
                keyboard = KEYBOARD in line
                if (keyboard) return@let
                val pkg = it.groupValues[1]
                val act = it.groupValues[2]
                val focused = it.groupValues[3] == "true"
                currentWinPkg = pkg
                currentWinFocused = focused
                if (focused || (packageName.isEmpty() && pkg != "com.android.systemui" && pkg != "unknown")) {
                    packageName = pkg
                    if (act.isNotBlank()) activityName = act
                    title = WINDOW_TITLE.find(line)?.groupValues?.get(1).orEmpty().takeUnless { it == "unknown" }.orEmpty()
                }
            }
            if (line.startsWith("--- window:")) continue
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
            // Its keys are not something he asks for by name
            if (keyboard) continue
            // Skip system UI noise when parsing multi-window trees unless it's the focused window.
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
                    hint = "hnt" in flags,
                )
        }
        return ScreenSnapshot(packageName, activityName, width, height, elements, title)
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
            "switch" in simple || "toggle" in simple -> "switch"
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
