// Adapted from T3 Code (https://github.com/pingdotgg/t3code) at ef54fc1:
//   apps/mobile/src/features/threads/thread-work-log.tsx (ShimmeringWorkContent: the sweep across a running row, lines 280-403)
//   apps/mobile/src/features/threads/work-shimmer-steps.ts (the sweep's timing: 1,350 ms across, 1,450 ms rest)
//   apps/mobile/src/features/threads/work-log-layout.tsx (the work rows: a 24 dp icon slot, 14 sp muted text, danger in red)
//   apps/mobile/src/features/threads/ThreadFeed.tsx (RunFoldButton: "Working for" ticking, then the fold's label and chevron)
// MIT License, Copyright (c) 2026 T3 Tools Inc. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.feed

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.burooj.cockpitradio.R
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.BotFace
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The feed's clock: the screen's own time, and a fixed one in the screenshot proof. */
val LocalFeedClock = staticCompositionLocalOf<() -> Instant> { { Instant.now() } }

/** The time now, once a second while [ticking]. */
@Composable
private fun rememberNow(ticking: Boolean): Instant {
    val clock = LocalFeedClock.current
    return produceState(clock(), ticking, clock) {
        value = clock()
        while (ticking) {
            delay(1_000)
            value = clock()
        }
    }.value
}

/** T3 Code's sweep: 1,350 ms across the row, then 1,450 ms at rest. */
private const val SWEEP_MS = 1_350
private const val SWEEP_REST_MS = 1_450

/**
 * A soft band of [highlight] sweeping across text drawn in [base] (T3 Code's shimmer): use it as the text's
 * brush. The band starts off the left edge and leaves off the right, then rests.
 */
@Composable
fun sweepBrush(base: Color, highlight: Color, sweepMs: Int = SWEEP_MS, restMs: Int = SWEEP_REST_MS): Brush {
    val transition = rememberInfiniteTransition(label = "sweep")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            keyframes {
                durationMillis = sweepMs + restMs
                0f at 0 using LinearEasing
                1f at sweepMs
                1f at sweepMs + restMs
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep",
    )
    val band = with(LocalDensity.current) { 56.dp.toPx() }
    return remember(progress, base, highlight, band) {
        object : ShaderBrush() {
            override fun createShader(size: Size): Shader {
                val x = -band + (size.width + 2 * band) * progress
                return LinearGradientShader(
                    from = Offset(x - band, 0f),
                    to = Offset(x + band, 0f),
                    colors = listOf(base, highlight, base),
                )
            }
        }
    }
}

private val rowText: TextStyle @Composable get() = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 19.sp)

private val stepTime: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm:ss")

/**
 * A turn's tools as one row (T-269 wave 2, T3 Code's run fold): "Working for 12s" with the sweep while any
 * tool runs, then "Worked for 3m 12s". A tap opens the steps: a running one shows the loading shape, a failed
 * one is red. Each step shows when it started, where the store has the time.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WorkLogRow(log: WorkLog, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    var open by rememberSaveable(log.key) { mutableStateOf(false) }
    val now = rememberNow(log.running)
    val title = workTitle(log, now)
    Column(
        modifier
            .fillMaxWidth()
            .testTag("work-log")
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
    ) {
        Row(
            Modifier
                .heightIn(min = 32.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClickLabel = if (open) "Hide steps" else "Show steps") { open = !open }
                .semantics { stateDescription = if (open) "Steps shown" else "Steps hidden" }
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StepMark(if (log.running) StepState.Running else if (log.failed) StepState.Failed else StepState.Done, fold = true)
            Text(
                title,
                style = rowText.copy(
                    fontWeight = FontWeight.Medium,
                    brush = if (log.running) sweepBrush(scheme.onSurfaceVariant, scheme.onSurface) else null,
                ),
                color = if (log.failed) scheme.error else scheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(" · ${stepCount(log)}", style = rowText, color = scheme.outline, maxLines = 1)
            val turn by animateFloatAsState(if (open) 90f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "chevron")
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = scheme.outline,
                modifier = Modifier.padding(start = 2.dp).size(16.dp).rotate(turn),
            )
        }
        if (open) {
            Column(Modifier.padding(start = 4.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                log.steps.forEach { step -> StepRow(step) }
            }
        }
    }
}

@Composable
private fun StepRow(step: WorkStep) {
    val scheme = MaterialTheme.colorScheme
    val failed = step.state == StepState.Failed
    Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        StepMark(step.state, fold = false)
        Text(
            stepTitle(step),
            style = rowText.copy(
                fontWeight = if (failed) FontWeight.Medium else null,
                brush = if (step.state == StepState.Running) sweepBrush(scheme.onSurfaceVariant, scheme.onSurface) else null,
            ),
            color = if (failed) scheme.error else scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        step.at?.let { at ->
            Text(
                stepTime.format(at.atZone(ZoneId.systemDefault())),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.outline,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** A 14 dp mark in a 21 dp slot: the loading shape while running, a red mark when failed, a quiet tick or dot when done. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StepMark(state: StepState, fold: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.size(21.dp), contentAlignment = Alignment.CenterStart) {
        when (state) {
            StepState.Running -> LoadingIndicator(Modifier.size(14.dp), color = scheme.tertiary)
            StepState.Failed -> Icon(painterResource(R.drawable.ic_error), contentDescription = "Failed", tint = scheme.error, modifier = Modifier.size(14.dp))
            StepState.Done -> if (fold) {
                Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = scheme.outline, modifier = Modifier.size(14.dp))
            } else {
                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(5.dp).background(scheme.outlineVariant, CircleShape))
                }
            }
        }
    }
}

/** OpenBot's timings, from the clean-room description: the row rises in over 260 ms and leaves over 180 ms; its light sweeps every 2.25 s. */
const val ACTIVITY_HOLD_MS = 260L
private const val ACTIVITY_ENTER_MS = 260
private const val ACTIVITY_EXIT_MS = 180
private const val ACTIVITY_SWEEP_MS = 1_100
private const val ACTIVITY_SWEEP_REST_MS = 1_150

/**
 * The living activity row (OpenBot idea 1, built from the clean-room description alone, ADR 0003): while the
 * bot works, its face shows its mood and one live line says what it is doing, under a soft sweep of light.
 * [leaving] fades it out while the feed holds its place.
 */
@Composable
fun ActivityRow(bot: Bot, activity: Activity, leaving: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val rise by animateFloatAsState(if (entered) 1f else 0f, tween(ACTIVITY_ENTER_MS), label = "rise")
    val fade by animateFloatAsState(if (leaving) 0f else rise, tween(if (leaving) ACTIVITY_EXIT_MS else ACTIVITY_ENTER_MS), label = "fade")
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("activity")
            .graphicsLayer {
                alpha = fade
                val s = 0.92f + 0.08f * rise
                scaleX = s
                scaleY = s
                translationY = (1f - rise) * 10.dp.toPx()
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
            }
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MoodFace(bot, activity.mood)
        Spacer(Modifier.width(10.dp))
        val sweeping = activity.mood != Mood.Waiting && !leaving
        Text(
            activity.line,
            style = rowText.copy(
                brush = if (sweeping) sweepBrush(scheme.onSurfaceVariant, scheme.primary, ACTIVITY_SWEEP_MS, ACTIVITY_SWEEP_REST_MS) else null,
            ),
            color = if (activity.mood == Mood.Waiting) scheme.tertiary else scheme.onSurfaceVariant,
            fontWeight = if (activity.mood == Mood.Waiting) FontWeight.Medium else null,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The bot's face with its mood behind it, in Material 3 Expressive shapes: a slowly turning cookie while it
 * thinks, a breathing sun while it replies, a still circle while it waits on Burooj.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MoodFace(bot: Bot, mood: Mood, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "mood")
    val turn by transition.animateFloat(0f, 360f, infiniteRepeatable(tween(6_000, easing = LinearEasing)), label = "turn")
    val breath by transition.animateFloat(0.9f, 1.04f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "breath")
    val (shape, color) = when (mood) {
        Mood.Thinking -> MaterialShapes.Cookie12Sided.toShape() to scheme.primaryContainer
        Mood.Replying -> MaterialShapes.Sunny.toShape() to scheme.secondaryContainer
        Mood.Waiting -> MaterialShapes.Circle.toShape() to scheme.tertiaryContainer
    }
    Box(modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(40.dp)
                .then(
                    when (mood) {
                        Mood.Thinking -> Modifier.rotate(turn)
                        Mood.Replying -> Modifier.scale(breath)
                        Mood.Waiting -> Modifier
                    },
                )
                .clip(shape)
                .background(color),
        )
        BotFace(bot, size = 28)
    }
}
