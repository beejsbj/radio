// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   web/src/components/Avatar.tsx and ActivityAvatar.tsx (a face that acts out what its bot is doing, held so it never flickers)
//   shared/avatar-config.json (the colour palette)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.face.CENTER
import dev.burooj.cockpitradio.ui.face.FaceCharacter
import dev.burooj.cockpitradio.ui.face.FaceFrame
import dev.burooj.cockpitradio.ui.face.RADIUS
import dev.burooj.cockpitradio.ui.face.VIEW_HALF
import dev.burooj.cockpitradio.ui.face.characterPose
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.min

/**
 * A bot's face (T-269): Threebot's character, a body in the bot's colour with two cut-out eyes, acting out
 * [presence]. It blinks and breathes when idle, leans in while a tool runs, folds into a pen while it
 * replies, and bobs wide-eyed when it is waiting for Burooj. Offline, the colour drains toward grey. It shows
 * [presence] as given: a screen that changes it quickly holds it first (rememberHeldPresence, Threebot's hold).
 * [keepCharacter] keeps a pose where the presence would fold the face away (the call screen, T-294).
 *
 * The shape is the one Burooj picked for the bot ([LocalFaceChoices]), else the bot's default, and [shape]
 * overrides both (the picker's previews). A new shape morphs in. The colour is the backend's `color`. When
 * the backend serves face images (contract v0's `face_url` is always null), draw `bot.faceUrl` here instead.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BotFace(
    bot: Bot, size: Int = 40, presence: BotPresence = BotPresence.Idle, modifier: Modifier = Modifier,
    shape: String? = null, decorative: Boolean = false, keepCharacter: Boolean = false,
) {
    val context = LocalContext.current
    val still = remember {
        // Reduced motion: Android's "remove animations" sets the animator scale to 0.
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    // What to show is the caller's: a conversation holds its presence once (rememberHeldPresence) for the face and
    // its words alike; the list's presences change too rarely to need it.
    val shown = presence
    val wanted = shape ?: LocalFaceChoices.current.shapeFor(bot)
    // Where the face is the screen's subject (the call), it never folds away: the caller shows the state beside it.
    val drawn = if (keepCharacter) characterPose(shown.faceState) else shown.faceState
    val character = remember(bot.id) { FaceCharacter(wanted, drawn) }
    character.setShape(wanted)
    character.setState(drawn)
    var tick by remember { mutableLongStateOf(0L) }
    // Held still, no frame comes to redraw the face: a new presence or a newly picked shape restarts this effect,
    // which ticks the draw once. Animated, the loop's own frames show both, so the keys stay the same and it runs on.
    LaunchedEffect(character, still, if (still) drawn else null, if (still) wanted else null) {
        if (still) {
            character.holdFrame()
            tick++
            return@LaunchedEffect
        }
        var last = 0L
        // An infinite animation: tests' clocks skip it, and it stops when the face leaves the screen.
        while (true) {
            withInfiniteAnimationFrameNanos { now ->
                if (last != 0L) character.step((now - last) / 1_000_000_000f)
                last = now
                tick = now
            }
            // A resting face only breathes and blinks: park it between frames (about 25 a second, not the display's rate).
            if (character.calm) delay(CALM_FRAME_MS)
        }
    }
    // Toned only if the bot's colour would vanish into the page or the list row (white on light, black on dark).
    val scheme = MaterialTheme.colorScheme
    val base = remember(scheme, bot.color, bot.id) { scheme.faceFill(botColor(bot)) }
    val fill by animateColorAsState(
        if (shown == BotPresence.Offline) lerp(base, OfflineGrey, 0.72f) else base,
        animationSpec = MaterialTheme.motionScheme.slowEffectsSpec(),
        label = "face colour",
    )
    val paths = remember { FacePaths() }
    // A spirit's light is the bot's colour, faint on a dark page; on a light one it needs more to show at all.
    val glow = if (scheme.surface.luminance() > 0.5f) LIGHT_GLOW else DARK_GLOW
    Canvas(
        modifier
            .size(size.dp)
            // Its own layer, so the eyes can cut through the body to whatever is behind the face.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .then(
                // In a row that says who and how, the face adds nothing for TalkBack; on its own it says both.
                if (decorative) Modifier.semantics { set(FacePresenceKey, shown); set(FaceDrawnKey, drawn) } else Modifier.semantics {
                    contentDescription = bot.name
                    stateDescription = shown.spoken
                    set(FacePresenceKey, shown)
                    set(FaceDrawnKey, drawn)
                },
            ),
    ) {
        @Suppress("UNUSED_EXPRESSION") tick // redraw on every frame of the character
        drawFace(character.frame, paths, fill, glow)
    }
}

/** Draws one frame of a face: its light, its body with the eyes and lines cut out, and its effect. */
internal fun DrawScope.drawFace(frame: FaceFrame, paths: FacePaths, fill: Color, glow: Float = DARK_GLOW) {
    paths.update(frame)
    val scale = this.size.minDimension / (VIEW_HALF * 2)
    val origin = CENTER - VIEW_HALF
    withTransform({
        scale(scale, scale, pivot = Offset.Zero)
        translate(-origin, -origin)
    }) {
        // A spirit's light, behind it: a soft glow and a thin ring. The glow's brush is made once per colour, at
        // the ball's size about the origin, and moved and scaled into place, so a frame makes no new shader.
        val auraCenter = Offset(CENTER, frame.auraY)
        if (frame.glowAlpha > 0.01f) {
            translate(CENTER, frame.auraY) {
                scale(frame.auraRadius / RADIUS, pivot = Offset.Zero) {
                    drawCircle(paths.glow(fill.copy(alpha = fill.alpha * glow)), GLOW_RADIUS, Offset.Zero, alpha = frame.glowAlpha.coerceIn(0f, 1f))
                }
            }
        }
        if (frame.haloAlpha > 0.01f) {
            drawCircle(
                fill.copy(alpha = min(1f, (0.55f + glow - DARK_GLOW) * frame.haloAlpha)), frame.auraRadius * 0.95f, auraCenter,
                style = paths.halo(frame.auraRadius * 0.055f),
            )
        }
        rotate(frame.rotation, pivot = Offset(CENTER, CENTER)) {
            drawPath(paths.body, fill)
            // The eyes are cut out, so they show the page; faceFill keeps the body apart from it, so they read.
            drawPath(paths.eyes, Color.Black, blendMode = BlendMode.Clear)
            // The shape's own lines (a hat's band, a rose's petals), cut out as the eyes are.
            val d = frame.details
            for (i in 0 until frame.detailCount) {
                val o = i * 8
                val ink = Color.Black.copy(alpha = d[o + 7].coerceIn(0f, 1f))
                if (d[o] == d[o + 4] && d[o + 1] == d[o + 5]) {
                    drawCircle(ink, d[o + 6] / 2, Offset(d[o], d[o + 1]), blendMode = BlendMode.DstOut)
                } else {
                    paths.detail.rewind()
                    paths.detail.moveTo(d[o], d[o + 1])
                    paths.detail.quadraticTo(d[o + 2], d[o + 3], d[o + 4], d[o + 5])
                    drawPath(paths.detail, ink, style = paths.line(i, d[o + 6]), blendMode = BlendMode.DstOut)
                }
            }
        }
        // A spirit's sparks, circling it.
        for (i in 0 until frame.sparkCount) {
            val alpha = frame.sparks[i * 4 + 3].coerceIn(0f, 1f)
            if (alpha > 0.01f) drawCircle(fill.copy(alpha = fill.alpha * alpha), frame.sparks[i * 4 + 2], Offset(frame.sparks[i * 4], frame.sparks[i * 4 + 1]))
        }
        for (i in 0 until frame.dotCount) {
            val alpha = frame.dots[i * 4 + 3].coerceIn(0f, 1f)
            drawCircle(fill.copy(alpha = fill.alpha * alpha), frame.dots[i * 4 + 2], Offset(frame.dots[i * 4], frame.dots[i * 4 + 1]))
        }
        if (frame.strokeWidth > 0f) {
            drawLine(
                fill.copy(alpha = fill.alpha * frame.strokeAlpha.coerceIn(0f, 1f)),
                Offset(frame.x0, frame.y0), Offset(frame.x1, frame.y1),
                strokeWidth = frame.strokeWidth, cap = StrokeCap.Round,
            )
        }
    }
}

/** The body and eyes as paths, rebuilt from each frame's points (Threebot's quadratic-through-midpoints outline). */
internal class FacePaths {
    val body = Path()
    val eyes = Path()
    val detail = Path()

    // The strokes and the glow's brush, kept while their inputs hold: a line's width changes only while the
    // face folds, and the glow's colour only while it fades to offline.
    private val lines = arrayOfNulls<Stroke>(FaceCharacter.MAX_DETAIL_COUNT)
    private var ring: Stroke? = null
    private var glowBrush: Brush? = null
    private var glowColor = Color.Unspecified

    /** The stroke for detail line [index], [width] across. */
    fun line(index: Int, width: Float): Stroke =
        lines[index]?.takeIf { it.width == width } ?: Stroke(width = width, cap = StrokeCap.Round).also { lines[index] = it }

    /** The stroke for a spirit's ring, [width] across. */
    fun halo(width: Float): Stroke = ring?.takeIf { it.width == width } ?: Stroke(width = width).also { ring = it }

    /** A spirit's glow in [color], about the origin at the ball's size ([GLOW_RADIUS]). */
    fun glow(color: Color): Brush {
        glowBrush?.let { if (color == glowColor) return it }
        glowColor = color
        return Brush.radialGradient(0.45f to color, 1f to color.copy(alpha = 0f), center = Offset.Zero, radius = GLOW_RADIUS)
            .also { glowBrush = it }
    }

    fun update(frame: FaceFrame) {
        body.rewind()
        val p = frame.body
        val n = FaceCharacter.POINT_COUNT
        fun x(i: Int) = p[(i % n) * 2]
        fun y(i: Int) = p[(i % n) * 2 + 1]
        if (frame.sharp) {
            // Hard-edged shapes (a star, a shard, a crown) keep their corners.
            body.moveTo(x(0), y(0))
            for (i in 1 until n) body.lineTo(x(i), y(i))
        } else {
            body.moveTo((x(0) + x(1)) / 2, (y(0) + y(1)) / 2)
            for (i in 1..n) body.quadraticTo(x(i), y(i), (x(i) + x(i + 1)) / 2, (y(i) + y(i + 1)) / 2)
        }
        body.close()
        eyes.rewind()
        polygon(eyes, frame.leftEye)
        polygon(eyes, frame.rightEye)
    }

    private fun polygon(path: Path, points: FloatArray) {
        path.moveTo(points[0], points[1])
        for (i in 1 until points.size / 2) path.lineTo(points[i * 2], points[i * 2 + 1])
        path.close()
    }
}

/** How strong a spirit's glow is at its heart, on a dark page and on a light one. */
internal const val DARK_GLOW = 0.42f
private const val LIGHT_GLOW = 0.8f

/** A spirit's glow reaches a little past its body. */
private const val GLOW_RADIUS = RADIUS * 1.1f

/** How long a calm face rests between frames. */
private const val CALM_FRAME_MS = 24L

/** What an offline face drains toward: a mid grey that reads on both palettes. */
private val OfflineGrey = Color(0xFF8E8A9E)

/** Threebot's palette, by name, for a backend that names a colour instead of giving one. */
private val NAMED_COLORS = mapOf(
    "red" to Color(0xFFFF263C), "orange" to Color(0xFFFF6700), "amber" to Color(0xFFFFAF38), "yellow" to Color(0xFFFF9800),
    "green" to Color(0xFF00C972), "teal" to Color(0xFF1CC3B0), "cyan" to Color(0xFF00BCA6), "blue" to Color(0xFF1084FE),
    "purple" to Color(0xFFA97EFE), "violet" to Color(0xFF9159FE), "pink" to Color(0xFFFF5EB1), "magenta" to Color(0xFFFF309B),
    "brown" to Color(0xFF936439), "gray" to Color(0xFF777777),
)

/** The colours a bot without one is given, by its id: Threebot's bright picks. */
private val FALLBACK_COLORS = listOf("teal", "violet", "orange", "blue", "magenta", "green", "red", "cyan", "purple", "pink")

/**
 * A bot's own colour: the backend's `color` (`#rrggbb`, `hsl(…)` or one of Threebot's names), or, when it
 * names none, one picked by the bot's id so each bot still has its own. Provisional (T-269): the picked
 * colour is the phone's choice; a colour set on the bot's profile replaces it.
 */
fun botColor(bot: Bot): Color =
    parseBotColor(bot.color)
        ?: bot.color?.trim()?.lowercase()?.let(NAMED_COLORS::get)
        ?: NAMED_COLORS.getValue(FALLBACK_COLORS[abs(bot.id.hashCode() % FALLBACK_COLORS.size)])
