package dev.burooj.cockpitradio.command

import dev.burooj.cockpitradio.contract.TapRow
import dev.burooj.cockpitradio.contract.splitAtTitle

/**
 * One thing on the screen that can be tapped, as he would see it.
 *
 * On most screens the part that takes the tap has no words of its own: they are in views inside it, and tapping those
 * fails. So a control is the smallest tappable part together with all the words inside it.
 *
 * @property title what it is called, such as "Battery".
 * @property label with the other words in it, such as "Battery (62% left)". No two controls on a screen share one.
 * @property row all the words, uncut and line by line, put together as the phone tools do it.
 */
data class Control(
    val element: ScreenElement,
    val title: String,
    val label: String,
    val isSwitch: Boolean,
    val row: TapRow = TapRow(listOf(title)),
) {
    /** [title], for where others can hear it. Null when a message may be in it. */
    val aloud: String? get() = title.takeIf { row.aloud != null }
}

object Controls {
    /** Sent to a model at most. The service takes 64 options, and a few are answers such as "none of these". */
    const val MOST = 50
    private const val TITLE_LENGTH = 60
    private const val DETAILS_LENGTH = 80
    private val SWITCHES = setOf("switch", "checkbox")

    fun on(screen: ScreenSnapshot): List<Control> {
        val tappable = screen.elements.filter { it.clickable && it.enabled && it.onScreen && !it.password }
        val inside = tappable.associateWith { mutableListOf<ScreenElement>() }
        val switches = mutableSetOf<ScreenElement>()
        for (element in screen.elements) {
            if (element.password || !element.onScreen) continue
            val holder = holderOf(element, tappable) ?: continue
            if (element.words() != null) inside.getValue(holder) += element
            if (element.role in SWITCHES) switches += holder
        }
        val used = mutableSetOf<String>()
        return tappable.mapNotNull { element ->
            val (own, parts) = inside.getValue(element).partition { it === element }
            val (named, smaller) = parts.splitAtTitle { it.text.isNotBlank() }
            val names = (own + named).flatMap { it.labels() }.distinct().ifEmpty { listOfNotNull(element.nameFromId()) }
            val said = (names + smaller.mapNotNull { it.words() }).distinct()
            val called = (own + named.filter { it.text.isNotBlank() }).firstNotNullOfOrNull { it.words() } ?: said.firstOrNull() ?: return@mapNotNull null
            val title = called.take(TITLE_LENGTH)
            val details = (said - called).joinToString(", ").take(DETAILS_LENGTH)
            val label = if (details.isEmpty()) title else "$title ($details)"
            val unique = generateSequence(1) { it + 1 }.map { if (it == 1) label else "$label #$it" }.first { it !in used }
            used += unique
            Control(element, title, unique, element in switches, TapRow(names, under = smaller.flatMap { it.labels() }.distinct()))
        }
    }

    /** The words on the screen that belong to no control. */
    fun otherWords(screen: ScreenSnapshot): List<String> {
        val tappable = screen.elements.filter { it.clickable && it.enabled && it.onScreen && !it.password }
        return screen.elements.filter { !it.password && it.onScreen && holderOf(it, tappable) == null }.mapNotNull { it.words() }.distinct()
    }

    /** Those most like his words when there are too many, in the order they are on the screen. */
    fun nearest(
        controls: List<Control>,
        goal: String,
    ): List<Control> {
        if (controls.size <= MOST) return controls
        val wanted = normalizeLabel(goal).split(' ').filter { it.length > 2 }.toSet()
        val kept = controls.sortedByDescending { control -> normalizeLabel(control.label).split(' ').count { it in wanted } }.take(MOST).toSet()
        return controls.filter { it in kept }
    }

    private fun holderOf(
        element: ScreenElement,
        tappable: List<ScreenElement>,
    ): ScreenElement? =
        if (element.clickable && element in tappable) {
            element
        } else {
            tappable
                .filter { it.left <= element.left && it.top <= element.top && it.right >= element.right && it.bottom >= element.bottom }
                .minByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
        }

    private fun ScreenElement.words(): String? = labels().firstOrNull()

    private fun ScreenElement.labels() = listOf(text, desc).map { it.trim() }.filter { it.isNotEmpty() }

    private fun ScreenElement.nameFromId(): String? = resId.substringAfterLast('/').replace('_', ' ').trim().ifEmpty { null }
}
