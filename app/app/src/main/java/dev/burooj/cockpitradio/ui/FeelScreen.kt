package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.R
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.SliderDefaults
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.unit.DpSize
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import dev.burooj.cockpitradio.feel.FeelChoice
import dev.burooj.cockpitradio.feel.FeelPage
import dev.burooj.cockpitradio.feel.FeelSection
import dev.burooj.cockpitradio.feel.FeelSettings
import dev.burooj.cockpitradio.feel.FeelSlider
import dev.burooj.cockpitradio.feel.FeelSwitch
import dev.burooj.cockpitradio.settings.RadioSettings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

/**
 * The Feel page (T-214; spec user story 64): the switches calls run with, drawn from
 * [FeelPage.sections]. A change is kept at once and applies from the next call.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FeelScreen(
    settings: FeelSettings,
    onChange: ((FeelSettings) -> FeelSettings) -> Unit,
    onBack: () -> Unit,
    sections: List<FeelSection> = FeelPage.sections,
    /** Whether Radio is Android's default assistant; null leaves the assistant block off (T-220). */
    assistantHeld: Boolean? = null,
    onChooseAssistant: () -> Unit = {},
    /** Why wake listening is held back (its notification is blocked), shown under the switch; null when nothing is (T-220). */
    wakeBlocked: String? = null,
    /** The "Your voice" section (T-216), drawn first; tests leave it out. */
    voice: (@Composable () -> Unit)? = null,
    /** The "Cues" switch (T-219), drawn after the voice section; tests leave it out. */
    cues: (@Composable () -> Unit)? = null,
) {
    Scaffold(topBar = {
        // Matches the app shell (T-269 wave 2): Material 3 Expressive's flexible bar, the back arrow.
        MediumFlexibleTopAppBar(
            title = { Text("Feel") },
            subtitle = { Text("How calls sound and take turns") },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back") }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
    }) { padding ->
        // A plain scrolling column: the page is short, and every switch stays composed.
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            run {
                Text(
                    "Try arrangements, then say how calls felt: tap after a call, or say \"Radio, that felt off\" during one. Changes apply from the next call.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
            // T-292: each section is a group of surfaceContainer cards, as the home list's segments are (PICK.md: the
            // Feel page's connected button groups). A slot from the caller (voice, cues) is one card.
            voice?.let { slot ->
                SectionHeader("Your voice")
                Cards(listOf { Box(Modifier.padding(horizontal = 16.dp)) { slot() } })
            }
            cues?.let { slot ->
                SectionHeader("Cues")
                Cards(listOf { Box(Modifier.padding(horizontal = 16.dp)) { slot() } })
            }
            for (section in sections) {
                SectionHeader(section.title)
                val rows = buildList<@Composable () -> Unit> {
                    for (switch in section.switches.filter { it.shown(settings) }) add { FeelSwitchRow(switch, settings, onChange) }
                    if (section.title == "Starting calls" && wakeBlocked != null) add {
                        Text(
                            wakeBlocked,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                    if (section.title == "Starting calls" && assistantHeld != null) add { AssistantRow(assistantHeld, onChooseAssistant) }
                }
                Cards(rows)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp, top = 20.dp, bottom = 8.dp).semantics { heading() },
    )
}

/** One section's rows as Material 3 Expressive's segmented group: `surfaceContainer` cards 2 dp apart, the group's outer corners large. */
@Composable
private fun Cards(rows: List<@Composable () -> Unit>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEachIndexed { index, row ->
            Surface(
                shape = segmentShape(index, rows.size),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth().testTag("feel-card"),
            ) { row() }
        }
    }
}

/**
 * The default assistant (T-220; spec user story 4): with Radio chosen, a long press of the side key, a headset's
 * button or the car's voice button starts a call. Radio never asks for it on its own; this button opens Android's
 * "Default digital assistant app" screen and Burooj picks.
 */
@Composable
private fun AssistantRow(held: Boolean, onChoose: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text("Default assistant", style = MaterialTheme.typography.titleSmall)
        Text(
            if (held) "Radio is your default assistant: a long press of the side key, a headset button or the car's voice button starts a call."
            else "Make Radio your default assistant so a long press of the side key, a headset button or the car's voice button starts a call. " +
                "It's your choice: this opens Android's settings, where you pick Radio. Android's own assistant stops answering the key.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onChoose, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (held) "Change in Android settings" else "Make Radio the default assistant")
        }
    }
}

@Composable
private fun FeelSwitchRow(switch: FeelSwitch, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(switch.title, style = MaterialTheme.typography.titleSmall)
        Text(switch.help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        when (switch) {
            is FeelChoice<*> -> {
                Choice(switch, settings, onChange)
                Costs(switch)
            }
            is FeelSlider -> Pause(switch, settings, onChange)
        }
    }
}

/** What each option costs, one line each under the buttons (T-299), so the choices can be weighed side by side. */
@Composable
private fun <T> Costs(choice: FeelChoice<T>) {
    if (choice.costs.isEmpty()) return
    Spacer(Modifier.height(8.dp))
    for ((value, label) in choice.options) {
        val cost = choice.costs[value] ?: continue
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)) { append(label) }
                append(": ")
                append(cost)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp).testTag("choice:${choice.key}:cost"),
        )
    }
}

/** A choice as a Material 3 Expressive connected button group (PICK.md): a row when the labels are short, a stack when they are not. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun <T> Choice(choice: FeelChoice<T>, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    val selected = choice.read(settings)
    val options = choice.options
    val last = options.lastIndex
    val tag = "choice:${choice.key}:option"
    // A row, with the buttons sharing its width, while every label fits its button on one line at this text size (T-296:
    // counting characters split "Push-to-talk" mid-word at large text); otherwise the same group stacked, each full width.
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge
    // The buttons are at least 48 dp tall; their padding is the one measured here, so the rule and the drawing agree.
    val contentPadding = ToggleButtonDefaults.contentPaddingFor(48.dp)
    val padding = contentPadding.calculateLeftPadding(LayoutDirection.Ltr) + contentPadding.calculateRightPadding(LayoutDirection.Ltr)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val each = (maxWidth - ButtonGroupDefaults.ConnectedSpaceBetween * (options.size - 1)) / options.size - padding
        val eachPx = with(LocalDensity.current) { each.toPx() }
        val row = options.size <= 3 && options.all { measurer.measure(it.second, labelStyle, softWrap = false).size.width <= eachPx }
        @Composable
        fun button(index: Int, value: T, label: String, modifier: Modifier) {
            val shapes = if (row) when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                last -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            } else {
                val middle = ButtonGroupDefaults.connectedMiddleButtonShapes().shape as RoundedCornerShape
                ToggleButtonShapes(
                    shape = when (index) {
                        0 -> middle.copy(topStart = CornerSize(100), topEnd = CornerSize(100))
                        last -> middle.copy(bottomStart = CornerSize(100), bottomEnd = CornerSize(100))
                        else -> middle
                    },
                    pressedShape = ToggleButtonDefaults.pressedShape,
                    checkedShape = ButtonGroupDefaults.connectedButtonCheckedShape,
                )
            }
            ToggleButton(
                checked = value == selected,
                // A radio: choosing the chosen one again changes nothing.
                onCheckedChange = { if (it) onChange { s -> choice.write(s, value) } },
                shapes = shapes,
            contentPadding = contentPadding,
                colors = feelChoiceColors(),
                modifier = modifier.heightIn(min = 48.dp).semantics { role = Role.RadioButton }.testTag(tag),
            ) { Text(label) }
        }
        if (row) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                options.forEachIndexed { i, (value, label) -> button(i, value, label, Modifier.weight(1f).fillMaxHeight()) }
            }
        } else {
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                options.forEachIndexed { i, (value, label) -> button(i, value, label, Modifier.fillMaxWidth()) }
            }
        }
    }
}

/** An unchosen button is a raised chip on the card, not the card's own colour: that is what makes the group read as buttons. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun feelChoiceColors() = ToggleButtonDefaults.colors(
    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor = MaterialTheme.colorScheme.onSurface,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Pause(slider: FeelSlider, settings: FeelSettings, onChange: ((FeelSettings) -> FeelSettings) -> Unit) {
    // Drawn from the drag while it moves; kept when the drag ends, so one drag is one change.
    val steps = ((slider.rangeMs.last - slider.rangeMs.first) / slider.stepMs - 1).toInt()
    val state = remember(settings) {
        SliderState(
            value = slider.read(settings).toFloat(),
            steps = steps,
            trackRange = slider.rangeMs.first.toFloat()..slider.rangeMs.last.toFloat(),
        )
    }
    val interaction = remember { MutableInteractionSource() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Slider(
            state = state,
            onValueChange = { state.value = it },
            onValueChangeFinished = {
                val ms = (Math.round(state.value / slider.stepMs) * slider.stepMs).coerceIn(slider.rangeMs)
                onChange { slider.write(it, ms) }
            },
            modifier = Modifier.weight(1f),
            interactionSource = interaction,
            // The handle is the slider's height, and the slider is the touch target: 48 dp, not the default 44.
            thumb = { SliderDefaults.Thumb(interactionSource = interaction, thumbSize = DpSize(4.dp, 48.dp)) },
        )
        Text(String.format(Locale.ROOT, "%.1f s", state.value / 1000f))
    }
}

/**
 * The tap after a call (T-214; spec user story 65): how did the call with [botName] feel? The
 * answer goes to the backend's feedback intake with the call's settings.
 */
@Composable
fun FeltPrompt(botName: String, onFelt: (good: Boolean) -> Unit, onDismiss: () -> Unit, onOpenFeel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("How did the call with $botName feel?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Your tap is kept on bjslab with this call's Feel settings, for tuning.",
                    style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { onFelt(true) }) { Text("Felt good") }
                    OutlinedButton(onClick = { onFelt(false) }) { Text("Felt off") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
        dismissButton = { TextButton(onClick = onOpenFeel) { Text("Feel settings") } },
    )
}

/**
 * The switch for Hermes's cues (T-219): off until Burooj turns it on, kept in [RadioSettings] and applied
 * to a call already running.
 */
@Composable
fun CuesSwitch(settings: RadioSettings) {
    val on by settings.cuesEnabled.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = on, role = Role.Switch, onValueChange = settings::setCuesEnabled)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Spoken cues", style = MaterialTheme.typography.titleSmall)
            Text(
                "Short spoken cues during calls (experimental; may talk over you on speaker).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = null, modifier = Modifier.padding(start = 12.dp))
    }
}
