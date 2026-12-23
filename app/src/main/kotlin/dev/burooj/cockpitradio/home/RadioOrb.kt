@file:Suppress("FunctionNaming", "MagicNumber")

package dev.burooj.cockpitradio.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Threebot-inspired friendly orb face for the primary Talk button.
 * Gently breathes when idle, expands rings while listening/speaking,
 * narrows eyes when sleepy/muted, and shifts to error tint on failure.
 */
@Composable
fun RadioOrb(
    phase: RadioPhase,
    fillColor: Color,
    eyeColor: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "radioOrb")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "pulse",
    )
    val bob by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
        label = "bob",
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val minDim = size.minDimension
        val center = Offset(size.width / 2f, size.height / 2f)

        // Subtle outer halo ring while active.
        if (phase == RadioPhase.LISTENING || phase == RadioPhase.SPEAKING) {
            val haloRadius = minDim * (0.43f + pulse * 0.06f)
            drawCircle(
                color = fillColor.copy(alpha = 0.24f - pulse * 0.14f),
                radius = haloRadius,
                center = center,
                style = Stroke(width = minDim * 0.045f),
            )
        }

        // Soft breathing squircle body.
        val scale =
            when (phase) {
                RadioPhase.LISTENING -> 0.78f + pulse * 0.05f
                RadioPhase.SPEAKING -> 0.79f + abs(sin(bob)) * 0.05f
                RadioPhase.THINKING -> 0.75f + pulse * 0.03f
                RadioPhase.MUTED -> 0.74f
                RadioPhase.ERROR -> 0.76f
                RadioPhase.IDLE -> 0.77f + pulse * 0.025f
            }
        val bodySize = minDim * scale
        val yOffset =
            when (phase) {
                RadioPhase.THINKING -> sin(bob) * minDim * 0.025f
                RadioPhase.MUTED -> minDim * 0.02f
                else -> 0f
            }
        val bodyTopLeft = Offset(center.x - bodySize / 2f, center.y - bodySize / 2f + yOffset)
        drawRoundRect(
            color = fillColor,
            topLeft = bodyTopLeft,
            size = Size(bodySize, bodySize),
            cornerRadius = CornerRadius(bodySize * 0.42f, bodySize * 0.42f),
            style = Fill,
        )

        // Expressive eyes.
        val eyeSpacing = bodySize * 0.19f
        val eyeCenterY = center.y + yOffset - bodySize * 0.03f
        val leftEye = Offset(center.x - eyeSpacing, eyeCenterY)
        val rightEye = Offset(center.x + eyeSpacing, eyeCenterY)

        when (phase) {
            RadioPhase.MUTED -> {
                // Closed sleepy dashes.
                val dashW = bodySize * 0.14f
                val dashH = bodySize * 0.055f
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(leftEye.x - dashW / 2f, leftEye.y),
                    size = Size(dashW, dashH),
                    cornerRadius = CornerRadius(dashH, dashH),
                )
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(rightEye.x - dashW / 2f, rightEye.y),
                    size = Size(dashW, dashH),
                    cornerRadius = CornerRadius(dashH, dashH),
                )
            }

            RadioPhase.THINKING -> {
                // Slight upward curious gaze.
                val shiftX = sin(bob * 0.5f) * bodySize * 0.045f
                val shiftY = -bodySize * 0.03f
                val r = bodySize * 0.075f
                drawCircle(eyeColor, radius = r, center = Offset(leftEye.x + shiftX, leftEye.y + shiftY))
                drawCircle(eyeColor, radius = r, center = Offset(rightEye.x + shiftX, rightEye.y + shiftY))
            }

            RadioPhase.SPEAKING -> {
                // Cheerful taller eyes + subtle sound bar smile.
                val eyeW = bodySize * 0.11f
                val eyeH = bodySize * (0.14f + abs(sin(bob)) * 0.04f)
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(leftEye.x - eyeW / 2f, leftEye.y - eyeH / 2f),
                    size = Size(eyeW, eyeH),
                    cornerRadius = CornerRadius(eyeW, eyeW),
                )
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(rightEye.x - eyeW / 2f, rightEye.y - eyeH / 2f),
                    size = Size(eyeW, eyeH),
                    cornerRadius = CornerRadius(eyeW, eyeW),
                )
            }

            else -> {
                val eyeW = bodySize * 0.115f
                val eyeH =
                    when (phase) {
                        RadioPhase.LISTENING -> bodySize * 0.165f
                        RadioPhase.ERROR -> bodySize * 0.11f
                        else -> bodySize * 0.15f
                    }
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(leftEye.x - eyeW / 2f, leftEye.y - eyeH / 2f),
                    size = Size(eyeW, eyeH),
                    cornerRadius = CornerRadius(eyeW, eyeW),
                )
                drawRoundRect(
                    color = eyeColor,
                    topLeft = Offset(rightEye.x - eyeW / 2f, rightEye.y - eyeH / 2f),
                    size = Size(eyeW, eyeH),
                    cornerRadius = CornerRadius(eyeW, eyeW),
                )
            }
        }
    }
}

/** Threebot VoiceDock-style animated pill wave bars. */
@Composable
fun VoiceWaveBars(
    phase: RadioPhase,
    modifier: Modifier = Modifier,
    barCount: Int = 12,
    maxBarHeight: Dp = 22.dp,
) {
    val active = phase == RadioPhase.LISTENING || phase == RadioPhase.SPEAKING
    val thinking = phase == RadioPhase.THINKING
    val transition = rememberInfiniteTransition(label = "voiceWave")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = if (active) 900 else 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
        label = "waveProgress",
    )
    val activeColor =
        when (phase) {
            RadioPhase.ERROR -> MaterialTheme.colorScheme.error
            RadioPhase.LISTENING, RadioPhase.SPEAKING -> MaterialTheme.colorScheme.primary
            RadioPhase.THINKING -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)
        }

    Row(
        modifier = modifier.height(maxBarHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.Start),
    ) {
        repeat(barCount) { index ->
            val wave =
                when {
                    active -> 0.25f + 0.75f * abs(sin(progress + index * 0.55f))
                    thinking -> 0.28f + 0.22f * abs(sin(progress + index * 0.4f))
                    else -> 0.22f
                }
            val barColor =
                if (thinking) {
                    activeColor.copy(alpha = 0.4f + 0.45f * abs(sin(progress + index * 0.35f)))
                } else {
                    activeColor
                }
            Canvas(
                modifier =
                    Modifier
                        .width(4.dp)
                        .height(maxBarHeight * wave),
            ) {
                drawRoundRect(
                    color = barColor,
                    size = size,
                    cornerRadius = CornerRadius(size.width, size.width),
                )
            }
        }
    }
}
