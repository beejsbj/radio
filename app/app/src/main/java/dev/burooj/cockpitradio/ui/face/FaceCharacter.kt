// Adapted from Threebot (https://github.com/beejsbj/threebot) at 5867dfd:
//   server/character.mts (the character: silhouettes, poses, eyes, blinking and the folded effects)
//   web/src/lib/avatarActivity.ts (holdStep: how long a state stays on screen)
// MIT License, Copyright (c) 2026 Threebot contributors. See THIRD_PARTY_NOTICES.
package dev.burooj.cockpitradio.ui.face

import dev.burooj.cockpitradio.ui.BotPresence
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/*
 * A bot's face, drawn from numbers each frame: one body, two eyes and a few effects. This is Threebot's
 * character engine in Kotlin, cut down to what Radio shows: the silhouettes, the poses, the blink and
 * breath, and the three folded effects Radio's presence states use (thinking, writing and alerting).
 * Nothing here reads the clock or draws; [FaceCharacter.step] advances it and the Compose side paints
 * [FaceCharacter.frame]. Coordinates are Threebot's own, a body of radius [RADIUS] centred at
 * ([CENTER], [CENTER]) in a square [VIEW_HALF] * 2 across.
 */

const val RADIUS = 114.27f
const val CENTER = RADIUS
const val VIEW_HALF = RADIUS * 1.1f
private const val TAU = (PI * 2).toFloat()
private const val POINTS = 96
private const val EYE_POINTS = 28
private const val FOLD_SCALE = 0.17f

private fun clamp(n: Float, lo: Float, hi: Float) = max(lo, min(hi, n))
private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun approach(value: Float, target: Float, rate: Float, dt: Float) = value + (target - value) * (1 - exp(-rate * dt))
private fun wave(t: Float, speed: Float, phase: Float = 0f) = sin(t * speed * TAU + phase)

/**
 * A silhouette is a radius (1 is the ball) as a function of the angle, so any two can morph. A fun
 * interface rather than a function type, so the angle and radius stay unboxed on every frame.
 */
private fun interface Silhouette {
    fun radius(angle: Float): Float
}

private fun superellipse(n: Float, ax: Float = 1f, ay: Float = 1f) = Silhouette { a ->
    val c = abs(cos(a)) / ax
    val s = abs(sin(a)) / ay
    1f / (c.pow(n) + s.pow(n)).pow(1f / n)
}

private fun polygon(sides: Int, rotation: Float, softness: Float) = Silhouette { a ->
    val step = TAU / sides
    val local = (((a - rotation) % step) + step) % step - step / 2
    mix(cos(PI.toFloat() / sides) / cos(local), 1f, softness)
}

private fun lobes(count: Int, depth: Float, phase: Float = 0f, sharpness: Float = 1f) = Silhouette { a ->
    1 - depth + depth * ((1 + cos(count * a + phase)) / 2).pow(sharpness)
}

/** The dome's top half, built once rather than on every angle of every frame. */
private val DOME_TOP = superellipse(5f, 0.98f, 0.84f)

private val SILHOUETTES: Map<String, Silhouette> = mapOf(
    "ball" to Silhouette { 1f },
    "blob" to Silhouette { a -> 0.94f + 0.05f * sin(2 * a + 0.6f) + 0.03f * sin(3 * a + 1.4f) },
    "pebble" to superellipse(2.4f, 1f, 0.82f),
    "squircle" to superellipse(4.4f, 0.9f, 0.9f),
    "tablet" to superellipse(4.2f, 0.72f, 1f),
    "capsule" to superellipse(2.9f, 0.62f, 1f),
    "hex" to polygon(6, 0f, 0.14f),
    "gem" to polygon(4, 0f, 0.12f),
    "drop" to Silhouette { a -> 0.72f + 0.26f * ((1 + sin(a)) / 2).pow(0.7f) + 0.46f * ((1 - sin(a)) / 2).pow(9f) },
    "cloud" to lobes(6, 0.15f, PI.toFloat() / 6, 0.7f),
    "flower" to lobes(6, 0.26f, PI.toFloat(), 1f),
    "clover" to lobes(4, 0.3f, 0f, 0.8f),
    "spark" to lobes(4, 0.46f, 0f, 1.3f),
    "dome" to Silhouette { a -> if (sin(a) < 0) 0.98f else DOME_TOP.radius(a) },
)

/** The silhouettes a bot's face can take; a bot gets one by its id (see [faceShapeFor]). */
val FACE_SHAPES: List<String> = SILHOUETTES.keys.toList()

private fun silhouette(name: String) = SILHOUETTES[name] ?: SILHOUETTES.getValue("ball")

/**
 * A face is two soft bars: [gap] and [y] place them, [length] and [width] size them, [tilt] leans them
 * (mirrored by [lean]), [bend] curves them and [round] takes them from bar to circle. The rest is the
 * life layered over it: squash, bob, rock and breath.
 */
data class Pose(
    val gap: Float = 30f, val y: Float = -8f, val length: Float = 60f, val width: Float = 22f,
    val tilt: Float = 0f, val lean: Float = 0f, val bend: Float = 0f, val round: Float = 3.4f,
    val left: Float = 1f, val right: Float = 1f,
    val squash: Float = 0f, val bob: Float = 0f, val bobSpeed: Float = 0.5f,
    val rock: Float = 0f, val rockSpeed: Float = 0.4f, val breathe: Float = 1f,
    val blink: Boolean = true,
) {
    internal fun numbers() = floatArrayOf(gap, y, length, width, tilt, lean, bend, round, left, right, squash, bob, bobSpeed, rock, rockSpeed, breathe)
}

private val POSES: Map<String, Pose> = mapOf(
    "idle" to Pose(),
    "waking" to Pose(length = 50f, width = 18f),
    "sleeping" to Pose(y = 18f, length = 7f, width = 46f, gap = 34f, bend = 3f, blink = false, breathe = 2f),
    "drowsy" to Pose(y = 14f, length = 5f, width = 50f, gap = 36f, tilt = 5f, blink = false, breathe = 1.5f),
    "listening" to Pose(length = 64f, width = 23f, lean = 16f, y = 6f, bob = 3f),
    "working" to Pose(length = 54f, width = 20f, y = -2f, lean = -18f, gap = 32f, rock = 2f),
    "happy" to Pose(length = 66f, width = 34f, lean = -16f, gap = 36f, y = 22f, bob = 4f, bobSpeed = 1.2f),
    "notifying" to Pose(length = 54f, width = 50f, round = 2f, gap = 38f, y = 18f, bob = 5f, bobSpeed = 1.4f),
)

/** States whose only motion is breath and blinks. */
private val CALM = setOf("idle", "drowsy", "sleeping")

/** Folded states pull the body down to a small planet and hand the frame to an effect. */
private val FOLDS = setOf("thinking", "writing", "alerting")

private fun pose(state: String) = POSES[state] ?: POSES.getValue("idle")

/** Each pose's numbers, made once, so a frame reads them without building an array. */
private val POSE_NUMBERS: Map<String, FloatArray> = POSES.mapValues { it.value.numbers() }

private fun poseNumbers(state: String) = POSE_NUMBERS[state] ?: POSE_NUMBERS.getValue("idle")

// Where each number sits in Pose.numbers().
private const val GAP = 0
private const val Y = 1
private const val LENGTH = 2
private const val WIDTH = 3
private const val TILT = 4
private const val LEAN = 5
private const val BEND = 6
private const val ROUND = 7
private const val LEFT = 8
private const val RIGHT = 9
private const val SQUASH = 10
private const val BOB = 11
private const val BOB_SPEED = 12
private const val ROCK = 13
private const val ROCK_SPEED = 14
private const val BREATHE = 15

/** One frame, in view coordinates: what the Compose side paints. */
class FaceFrame {
    /** The body outline: [POINTS] points joined by quadratic curves through their midpoints. */
    val body = FloatArray(POINTS * 2)

    /** Each eye's outline, [EYE_POINTS] points. */
    val leftEye = FloatArray(EYE_POINTS * 2)
    val rightEye = FloatArray(EYE_POINTS * 2)

    /** The figure's turn, in degrees, around the centre (applies to the body and eyes). */
    var rotation = 0f

    /** How far the face is folded into its effect, 0 to 1. */
    var fold = 0f

    /** The effect's dots: x, y, radius and opacity, in view coordinates. */
    val dots = FloatArray(2 * 4)
    var dotCount = 0

    /** The effect's one stroke, from (x0, y0) to (x1, y1) at [strokeWidth], or none when [strokeWidth] is 0. */
    var x0 = 0f; var y0 = 0f; var x1 = 0f; var y1 = 0f
    var strokeWidth = 0f
    var strokeAlpha = 0f
}

/** A bot's face as it moves. [state] is one of Threebot's state names; Radio picks them in [BotPresence]. */
class FaceCharacter(shape: String, state: String, private val random: Random = Random.Default) {
    var state: String = state
        private set
    private var time = 0f
    private var stateTime = 0f
    private var blinkIn = 1 + random.nextFloat() * 3
    private var blink = 0f
    private var from = shape
    private var to = shape
    private var morph = 1f
    private var fold = if (state in FOLDS) 1f else 0f
    private var current = poseNumbers(state).copyOf()
    private var frozen = false
    val frame = FaceFrame()

    init { paint() }

    /**
     * Nothing quick is moving: a resting state (idle, drowsy, asleep) with no morph or fold under way. The
     * face only breathes and blinks then, so it can be stepped at a lower rate.
     */
    val calm: Boolean get() = state in CALM && morph >= 1f && fold < 0.01f

    fun setShape(shape: String) {
        if (shape == to) return
        from = to; to = shape; morph = 0f
    }

    fun setState(next: String) {
        if (next != state) { state = next; stateTime = 0f }
        if (frozen) holdFrame()
    }

    /** Stops the motion and shows the state's still frame: for reduced motion. */
    fun holdFrame() {
        frozen = true
        morph = 1f
        poseNumbers(state).copyInto(current)
        fold = if (state in FOLDS) 1f else 0f
        blink = 0f
        paint()
    }

    fun step(seconds: Float) {
        if (frozen) return
        val dt = clamp(seconds, 0f, 0.1f)
        time += dt
        stateTime += dt
        morph = min(1f, morph + dt * 3.2f)
        val numbers = poseNumbers(state)
        for (i in current.indices) current[i] = approach(current[i], numbers[i], 13f, dt)
        fold = approach(fold, if (state in FOLDS) 1f else 0f, 10f, dt)
        blinkIn -= dt
        if (blinkIn <= 0 && pose(state).blink) { blink = 0.14f; blinkIn = 2.2f + random.nextFloat() * 3.6f }
        blink = max(0f, blink - dt)
        paint()
    }

    private fun paint() {
        // Read straight from the numbers: a Pose built here would be one more object on every frame.
        val p = current
        val t = time
        val open = 1 - fold
        val breath = if (frozen) 0f else wave(t, 0.28f) * 0.011f * p[BREATHE]
        val squash = p[SQUASH] + breath
        val bob = if (frozen) 0f else wave(t, p[BOB_SPEED]) * p[BOB]
        val drop = when (state) {
            "alerting" -> fold * 62
            "writing" -> fold * 44
            else -> 0f
        }
        val scale = mix(1f, FOLD_SCALE, fold)
        bodyPoints(scale, 1 - squash, 1 + squash, bob * open + drop)
        val rock = if (frozen) 0f else wave(t, p[ROCK_SPEED]) * p[ROCK]
        frame.rotation = rock * open
        frame.fold = fold
        val b = if (blink > 0) abs(blink / 0.07f - 1) * 0.92f + 0.08f else 1f
        val y = bob
        eyePoints(frame.leftEye, CENTER - p[GAP], CENTER + p[Y] + y, p[LENGTH] * p[LEFT] * b * open, p[WIDTH] * p[LEFT] * open, p[TILT] - p[LEAN], p[BEND], max(p[ROUND], 2f))
        eyePoints(frame.rightEye, CENTER + p[GAP], CENTER + p[Y] + y, p[LENGTH] * p[RIGHT] * b * open, p[WIDTH] * p[RIGHT] * open, p[TILT] + p[LEAN], p[BEND], max(p[ROUND], 2f))
        effects(t, fold)
    }

    private fun bodyPoints(scale: Float, sx: Float, sy: Float, dy: Float) {
        val a = silhouette(from)
        val b = silhouette(to)
        val m = morph * morph * (3 - 2 * morph)
        for (i in 0 until POINTS) {
            val angle = i.toFloat() / POINTS * TAU
            val r = RADIUS * scale * mix(a.radius(angle), b.radius(angle), m)
            frame.body[i * 2] = CENTER + cos(angle) * r * sx
            frame.body[i * 2 + 1] = CENTER + dy + sin(angle) * r * sy
        }
    }

    private fun eyePoints(out: FloatArray, cx: Float, cy: Float, length: Float, width: Float, tilt: Float, bend: Float, round: Float) {
        val half = max(length, 0.1f) / 2
        val thick = max(width, 0.1f) / 2
        val turn = tilt * PI.toFloat() / 180
        val c = cos(turn)
        val s = sin(turn)
        val horizontal = thick > half
        val major = max(half, thick)
        val minor = min(half, thick)
        for (i in 0 until EYE_POINTS) {
            val a = i.toFloat() / EYE_POINTS * TAU
            val ca = cos(a)
            val sa = sin(a)
            val r = 1 / (abs(ca).pow(round) + abs(sa).pow(round)).pow(1 / round)
            val along = ca * r * major
            var across = sa * r * minor
            across += bend * (1 - (along / major).pow(2))
            val x = if (horizontal) along else across
            val y = if (horizontal) across else along
            out[i * 2] = cx + x * c - y * s
            out[i * 2 + 1] = cy + x * s + y * c
        }
    }

    private fun effects(t: Float, fold: Float) {
        frame.dotCount = 0
        frame.strokeWidth = 0f
        when (state) {
            "thinking" -> {
                // Two dots either side of the small planet, breathing in turn.
                for (i in 0..1) {
                    val side = if (i == 0) -1f else 1f
                    val w = max(0f, wave(t, 1.3f, i * PI.toFloat()))
                    frame.dots[i * 4] = CENTER + side * 62
                    frame.dots[i * 4 + 1] = CENTER
                    frame.dots[i * 4 + 2] = 11 + 5 * w
                    frame.dots[i * 4 + 3] = (0.55f + 0.45f * w) * fold
                }
                frame.dotCount = 2
            }
            "writing" -> {
                // A pen stroke rising from the planet, swaying as it writes.
                val a = 0.34f + wave(t, 1.3f) * 0.12f
                val tipX = CENTER + 18
                val tipY = CENTER + 26 + wave(t, 2.6f) * 6
                frame.x0 = tipX; frame.y0 = tipY
                frame.x1 = tipX + sin(a) * 84; frame.y1 = tipY - cos(a) * 84
                frame.strokeWidth = 20f
                frame.strokeAlpha = fold
            }
            "alerting" -> {
                // An exclamation mark: the stroke above, the planet as its dot.
                val kick = abs(wave(t, 1.6f)) * 6
                frame.x0 = CENTER - 1; frame.y0 = CENTER - 88 - kick
                frame.x1 = CENTER + 1; frame.y1 = CENTER + 18 - kick
                frame.strokeWidth = 28f
                frame.strokeAlpha = fold
            }
        }
    }

    companion object {
        const val POINT_COUNT = POINTS
        const val EYE_POINT_COUNT = EYE_POINTS
    }
}

/** Shortest time any state stays on screen before the next one may replace it (Threebot's HOLD_MS). */
const val HOLD_MS = 1_200L

/** How long a failed turn's alert ("!") shows before the face settles; the notice in the conversation keeps saying it. */
const val FAILED_SHOW_MS = 4_000L

/**
 * What is on screen, since when, and how long it must stay. [quieted] is a wanted presence that has had its
 * turn and is no longer shown (a failure, after [FAILED_SHOW_MS]), so it doesn't come back until something else
 * has been wanted in between.
 */
data class Hold(val shown: BotPresence, val since: Long, val lockedUntil: Long, val quieted: BotPresence? = null)

/**
 * Moves the shown presence toward the [wanted] one. Every change stays at least [HOLD_MS], so a flicker from
 * working to idle and back never shows; waiting and failure skip the queue, because Burooj needs to see them
 * now. The first presence is not held: it may be a moment stale (the last conversation's), and the next one
 * corrects it at once. [now] is a monotonic clock, so a wall-clock step can't lengthen or end a hold.
 */
fun holdStep(previous: Hold?, wanted: BotPresence, now: Long): Hold {
    if (previous == null) return Hold(wanted, now, now)
    if (previous.quieted == wanted) return previous
    // Anything else wanted ends the quiet, even plain ready: the next failure is a new one and shows.
    if (previous.quieted != null) return holdStep(previous.copy(quieted = null), wanted, now)
    if (previous.shown == wanted) {
        // A failure has had its beat: settle, and remember it so it doesn't bob again.
        if (wanted == BotPresence.Failed && now >= previous.since + FAILED_SHOW_MS) return Hold(BotPresence.Idle, now, now, quieted = wanted)
        return previous
    }
    if (!wanted.urgent && now < previous.lockedUntil) return previous
    return Hold(wanted, now, now + HOLD_MS)
}

/** When [holdStep] next has something to do for [wanted]: the lock's end, the alert's settling, or never (null). */
fun Hold.wakeAt(wanted: BotPresence): Long? = when {
    quieted == wanted -> null
    shown != wanted -> lockedUntil
    wanted == BotPresence.Failed -> since + FAILED_SHOW_MS
    else -> null
}
