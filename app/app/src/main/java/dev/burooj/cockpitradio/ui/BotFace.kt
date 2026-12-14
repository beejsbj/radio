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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.face.CENTER
import dev.burooj.cockpitradio.ui.face.FaceCharacter
import dev.burooj.cockpitradio.ui.face.FaceFrame
import dev.burooj.cockpitradio.ui.face.VIEW_HALF
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * A bot's face (T-269): Threebot's character, a body in the bot's colour with two cut-out eyes, acting out
 * [presence]. It blinks and breathes when idle, leans in while a tool runs, folds into a pen while it
 * replies, and bobs wide-eyed when it is waiting for Burooj. Offline, the colour drains toward grey. It shows
 * [presence] as given: a screen that changes it quickly holds it first (rememberHeldPresence, Threebot's hold).
 *
 * The shape is the bot's own (picked by its id) and the colour is the backend's `color`. When the backend
 * serves face images (contract v0's `face_url` is always null), draw `bot.faceUrl` here instead.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BotFace(bot: Bot, size: Int = 40, presence: BotPresence = BotPresence.Idle, modifier: Modifier = Modifier, decorative: Boolean = false) {
    val context = LocalContext.current
    val still = remember {
        // Reduced motion: Android's "remove animations" sets the animator scale to 0.
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    // What to show is the caller's: a conversation holds its presence once (rememberHeldPresence) for the face and
    // its words alike; the list's presences change too rarely to need it.
    val shown = presence
    val character = remember(bot.id) { FaceCharacter(faceShapeFor(bot), shown.faceState) }
    character.setState(shown.faceState)
    var tick by remember { mutableLongStateOf(0L) }
    // Held still, no frame comes to redraw the face: a new presence restarts this effect, which ticks the draw
    // once. Animated, the loop's own frames show it, so the key stays the same and the loop runs on.
    LaunchedEffect(character, still, if (still) shown.faceState else null) {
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
    Canvas(
        modifier
            .size(size.dp)
            // Its own layer, so the eyes can cut through the body to whatever is behind the face.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .then(
                // In a row that says who and how, the face adds nothing for TalkBack; on its own it says both.
                if (decorative) Modifier.semantics { set(FacePresenceKey, shown) } else Modifier.semantics {
                    contentDescription = bot.name
                    stateDescription = shown.label
                    set(FacePresenceKey, shown)
                },
            ),
    ) {
        @Suppress("UNUSED_EXPRESSION") tick // redraw on every frame of the character
        val frame = character.frame
        paths.update(frame)
        val scale = this.size.minDimension / (VIEW_HALF * 2)
        val origin = CENTER - VIEW_HALF
        withTransform({
            scale(scale, scale, pivot = Offset.Zero)
            translate(-origin, -origin)
        }) {
            rotate(frame.rotation, pivot = Offset(CENTER, CENTER)) {
                drawPath(paths.body, fill)
                // The eyes are cut out, so they show the page; faceFill keeps the body apart from it, so they read.
                drawPath(paths.eyes, Color.Black, blendMode = BlendMode.Clear)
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
}

/** The body and eyes as paths, rebuilt from each frame's points (Threebot's quadratic-through-midpoints outline). */
private class FacePaths {
    val body = Path()
    val eyes = Path()

    fun update(frame: FaceFrame) {
        body.rewind()
        val p = frame.body
        val n = FaceCharacter.POINT_COUNT
        fun x(i: Int) = p[(i % n) * 2]
        fun y(i: Int) = p[(i % n) * 2 + 1]
        body.moveTo((x(0) + x(1)) / 2, (y(0) + y(1)) / 2)
        for (i in 1..n) body.quadraticTo(x(i), y(i), (x(i) + x(i + 1)) / 2, (y(i) + y(i + 1)) / 2)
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

/** How long a calm face rests between frames. */
private const val CALM_FRAME_MS = 24L

/** What an offline face drains toward: a mid grey that reads on both palettes. */
private val OfflineGrey = Color(0xFF8E8A9E)

/** The silhouettes bots are given, chosen to read as friendly at 24 to 56 dp. */
private val BOT_SHAPES = listOf("ball", "cloud", "squircle", "clover", "flower", "drop", "blob", "pebble", "hex", "dome", "spark", "gem")

/**
 * A bot's face shape, the same every time for the same bot. Provisional (T-269): contract v0 carries no
 * shape, so the bot's id picks one. When the backend names a shape, use it here.
 */
fun faceShapeFor(bot: Bot): String = BOT_SHAPES[abs(bot.id.hashCode() % BOT_SHAPES.size)]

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
