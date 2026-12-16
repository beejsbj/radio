@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.burooj.cockpitradio.ui.face

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.graphics.shapes.RoundedPolygon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The library of faces a bot can wear (T-269): the basic shapes, characters (a chef's hat, an octopus, a
 * rose, a dog, a cat and more) and spirits, wisps of light that drift and flicker. Each shape carries its
 * own face: where the eyes sit, any lines cut into the body, and any light around it.
 *
 * Every outline is a radius by angle, so any face can morph into any other. The characters are drawn as a
 * few simple parts (circles, ellipses, rounded strokes and corners) and read back as that radius; the
 * Material 3 Expressive shapes are read back from their curves. All of them are original drawings.
 */

private const val TAU = (PI * 2).toFloat()

/** What kind of face a shape is, for the picker's sections. */
enum class FaceKind { Basic, Character, Spirit }

/** A shape's outline: its radius (1 is the ball) at an angle, at a time in seconds (spirits move). */
fun interface Outline {
    fun radius(angle: Float, time: Float): Float
}

/** Where the eyes sit: an offset from the centre in body radii, and their size against the ball's eyes. */
data class EyeAnchor(val x: Float = 0f, val y: Float = 0f, val scale: Float = 1f)

/**
 * A line cut out of the body, in body radii from its centre (y down): a quadratic curve from ([x0], [y0])
 * through ([cx], [cy]) to ([x1], [y1]), [width] across. A line whose start is its end is a dot.
 */
data class Detail(val x0: Float, val y0: Float, val cx: Float, val cy: Float, val x1: Float, val y1: Float, val width: Float) {
    companion object {
        fun dot(x: Float, y: Float, width: Float) = Detail(x, y, x, y, x, y, width)
        fun line(x0: Float, y0: Float, x1: Float, y1: Float, width: Float) = Detail(x0, y0, (x0 + x1) / 2, (y0 + y1) / 2, x1, y1, width)
    }
}

/** A shape's geometry: its [outline], its [eyes] and the [details] cut into it. */
class FaceGeometry(val outline: Outline, val eyes: EyeAnchor = EyeAnchor(), val details: List<Detail> = emptyList())

/**
 * A face shape: its geometry, and, for a spirit, a [glow] and a [halo] around it and a slow [drift] up and
 * down ([drift] body radii, [driftSpeed] times a second). A [sharp] shape keeps hard edges and corners; the
 * rest are drawn as smooth curves.
 *
 * The geometry is built the first time it is asked for (tracing a character's parts takes a few milliseconds),
 * so listing the library costs nothing; [prewarmFaces] builds the rest off the main thread.
 */
class FaceShape(
    val name: String,
    val label: String,
    val kind: FaceKind,
    val glow: Boolean = false,
    val halo: Boolean = false,
    val drift: Float = 0f,
    val driftSpeed: Float = 0.25f,
    val sparks: Int = 0,
    val sharp: Boolean = false,
    geometry: () -> FaceGeometry,
) {
    private val built = lazy(geometry)
    val outline: Outline get() = built.value.outline
    val eyes: EyeAnchor get() = built.value.eyes
    val details: List<Detail> get() = built.value.details

    /** Whether the geometry has been built yet. */
    val isBuilt: Boolean get() = built.isInitialized()
}

private val BASIC_LABELS = listOf(
    "ball" to "Ball", "blob" to "Blob", "pebble" to "Pebble", "squircle" to "Squircle", "tablet" to "Tablet",
    "capsule" to "Capsule", "hex" to "Hex", "gem" to "Gem", "drop" to "Drop", "cloud" to "Cloud",
    "flower" to "Flower", "clover" to "Clover", "spark" to "Spark", "dome" to "Dome",
)

private fun interface ContainsPoint {
    fun contains(x: Float, y: Float): Boolean
}

/** A part of a character's body, in body radii from its centre, y down. */
private class Part(
    left: Float, right: Float, top: Float, bottom: Float,
    private val containsPoint: ContainsPoint,
) {
    private val left = left - TRACE_ROUNDING
    private val right = right + TRACE_ROUNDING
    private val top = top - TRACE_ROUNDING
    private val bottom = bottom + TRACE_ROUNDING

    fun contains(x: Float, y: Float): Boolean {
        if (x < left || x > right || y < top || y > bottom) return false
        return containsPoint.contains(x, y)
    }

    fun canMeetRay(cosine: Float, sine: Float): Boolean {
        // A point on the ray has x * sine == y * cosine. Check the ranges over the box.
        val a = left * sine
        val b = right * sine
        val c = top * cosine
        val d = bottom * cosine
        if (min(a, b) > max(c, d) + TRACE_ROUNDING || min(c, d) > max(a, b) + TRACE_ROUNDING) return false

        // A part can lie on the line but behind the ray. The last radial step can cross zero.
        val furthest = max(left * cosine, right * cosine) + max(top * sine, bottom * sine)
        return furthest >= -TRACE_STEP - TRACE_ROUNDING
    }
}

private fun circle(cx: Float, cy: Float, r: Float) = Part(cx - abs(r), cx + abs(r), cy - abs(r), cy + abs(r)) { x, y ->
    (x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r
}

private fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float, degrees: Float = 0f): Part {
    val c = cos(degrees * PI.toFloat() / 180)
    val s = sin(degrees * PI.toFloat() / 180)
    val halfWidth = abs(rx * c) + abs(ry * s)
    val halfHeight = abs(rx * s) + abs(ry * c)
    return Part(cx - halfWidth, cx + halfWidth, cy - halfHeight, cy + halfHeight) { x, y ->
        val u = ((x - cx) * c + (y - cy) * s) / rx
        val v = (-(x - cx) * s + (y - cy) * c) / ry
        u * u + v * v <= 1
    }
}

/** A rounded segment rejects points outside its bounds before projecting them onto its centre line. */
private class RoundedSegment(private val ax: Float, private val ay: Float, bx: Float, by: Float, private val r: Float) {
    private val dx = bx - ax
    private val dy = by - ay
    private val lengthSquared = max(dx * dx + dy * dy, 1e-9f)

    // Use the projected endpoints and round the bounds outward to allow for Float rounding at the edge.
    private val boundsRadius = Math.nextUp(r)
    private val left = Math.nextDown(min(ax, ax + dx) - boundsRadius)
    private val right = Math.nextUp(max(ax, ax + dx) + boundsRadius)
    private val top = Math.nextDown(min(ay, ay + dy) - boundsRadius)
    private val bottom = Math.nextUp(max(ay, ay + dy) + boundsRadius)

    fun contains(x: Float, y: Float): Boolean {
        if (x < left || x > right || y < top || y > bottom) return false
        val t = (((x - ax) * dx + (y - ay) * dy) / lengthSquared).coerceIn(0f, 1f)
        val offsetX = (x - (ax + t * dx)).toDouble()
        val offsetY = (y - (ay + t * dy)).toDouble()
        // The offsets are in body radii, so the sum of their squares is safe in Double.
        return sqrt(offsetX * offsetX + offsetY * offsetY).toFloat() <= r
    }
}

/** A rounded stroke [r] thick on each side, through [points] (x, y, x, y, …): an ear, a tentacle, a pincer. */
private fun stroke(r: Float, vararg points: Float): Part {
    val segments = Array((points.size / 2 - 1).coerceAtLeast(0)) { i ->
        RoundedSegment(points[i * 2], points[i * 2 + 1], points[i * 2 + 2], points[i * 2 + 3], r)
    }
    return partAround(points, r) { x, y -> segments.any { it.contains(x, y) } }
}

private fun partAround(points: FloatArray, r: Float, contains: ContainsPoint): Part {
    var minX = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (i in 0 until points.size / 2) {
        minX = min(minX, points[i * 2])
        maxX = max(maxX, points[i * 2])
        minY = min(minY, points[i * 2 + 1])
        maxY = max(maxY, points[i * 2 + 1])
    }
    val border = r.coerceAtLeast(0f)
    return Part(minX - border, maxX + border, minY - border, maxY + border, contains)
}

/** A polygon through [points] (x, y, …), grown by [r] so its corners round: a pointed ear, a petal. */
private fun corners(r: Float, vararg points: Float): Part {
    val n = points.size / 2
    val segments = Array(if (r > 0f) n else 0) { i ->
        val next = (i + 1) % n
        RoundedSegment(points[i * 2], points[i * 2 + 1], points[next * 2], points[next * 2 + 1], r)
    }
    return partAround(points, r) { x, y ->
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = points[i * 2]; val yi = points[i * 2 + 1]
            val xj = points[j * 2]; val yj = points[j * 2 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        inside || segments.any { it.contains(x, y) }
    }
}

/** A rectangle [halfWidth] by [halfHeight] about ([cx], [cy]), its corners rounded by [corner]. */
private fun box(cx: Float, cy: Float, halfWidth: Float, halfHeight: Float, corner: Float) =
    Part(cx - halfWidth, cx + halfWidth, cy - halfHeight, cy + halfHeight) { x, y ->
        val dx = abs(x - cx)
        val dy = abs(y - cy)
        if (dx > halfWidth || dy > halfHeight) return@Part false
        val ox = max(dx - (halfWidth - corner), 0f)
        val oy = max(dy - (halfHeight - corner), 0f)
        ox * ox + oy * oy <= corner * corner
    }

private const val BINS = 360
private const val TRACE_STEP = 0.01f
// Allow for Float rounding in part bounds and ray projection, in body radii.
private const val TRACE_ROUNDING = 0.00001f

/** A still outline from a table of radii, one per degree, read between them. */
private class TableOutline(private val table: FloatArray) : Outline {
    override fun radius(angle: Float, time: Float): Float {
        val u = ((angle / TAU) % 1f + 1f) % 1f * BINS
        val i = u.toInt() % BINS
        return mix(table[i], table[(i + 1) % BINS], u - floor(u))
    }
}

/** How far out along each angle the [parts] reach: where a ray from outside first meets the body. */
private fun reach(parts: List<Part>): FloatArray = FloatArray(BINS) { i ->
    val a = i.toFloat() / BINS * TAU
    val ca = cos(a)
    val sa = sin(a)
    val candidates = parts.filter { it.canMeetRay(ca, sa) }
    fun hit(r: Float): Boolean {
        val x = r * ca
        val y = r * sa
        for (k in candidates.indices) if (candidates[k].contains(x, y)) return true
        return false
    }
    var r = 1.3f
    while (r > 0 && !hit(r)) r -= TRACE_STEP
    var lo = r
    var hi = r + TRACE_STEP
    repeat(8) {
        val mid = (lo + hi) / 2
        if (hit(mid)) lo = mid else hi = mid
    }
    lo
}

/** How far out along each angle a Material shape's curves reach, about its centre, the shape's half-width as 1. */
private fun reach(polygon: RoundedPolygon): FloatArray {
    val xs = ArrayList<Float>()
    val ys = ArrayList<Float>()
    for (c in polygon.cubics) for (k in 0 until 12) {
        val t = k / 12f
        val u = 1 - t
        xs += u * u * u * c.anchor0X + 3 * u * u * t * c.control0X + 3 * u * t * t * c.control1X + t * t * t * c.anchor1X
        ys += u * u * u * c.anchor0Y + 3 * u * u * t * c.control0Y + 3 * u * t * t * c.control1Y + t * t * t * c.anchor1Y
    }
    val half = max(xs.max() - xs.min(), ys.max() - ys.min()) / 2
    val table = FloatArray(BINS)
    val step = TAU / BINS
    for (i in xs.indices) {
        val j = (i + 1) % xs.size
        val a0 = atan2(ys[i] - polygon.centerY, xs[i] - polygon.centerX)
        var a1 = atan2(ys[j] - polygon.centerY, xs[j] - polygon.centerX)
        if (a1 - a0 > PI) a1 -= TAU else if (a0 - a1 > PI) a1 += TAU
        val r0 = hypot(xs[i] - polygon.centerX, ys[i] - polygon.centerY) / half
        val r1 = hypot(xs[j] - polygon.centerX, ys[j] - polygon.centerY) / half
        val lo = min(a0, a1)
        val hi = max(a0, a1)
        for (b in ceil(lo / step).toInt()..floor(hi / step).toInt()) {
            val t = if (hi > lo) (b * step - a0) / (a1 - a0) else 0f
            val slot = ((b % BINS) + BINS) % BINS
            table[slot] = max(table[slot], mix(r0, r1, t.coerceIn(0f, 1f)))
        }
    }
    return table
}

/**
 * A still shape from its [table] of radii, scaled so its widest point is the ball's edge; the eyes and the
 * lines, drawn against the unscaled parts, scale with it.
 */
private fun still(
    name: String, label: String, kind: FaceKind, table: () -> FloatArray,
    eyes: EyeAnchor? = null, details: List<Detail> = emptyList(),
) = FaceShape(name, label, kind) {
    val radii = table()
    val k = 1f / radii.max()
    for (i in radii.indices) radii[i] *= k
    val outline = TableOutline(radii)
    val anchor = eyes?.let { EyeAnchor(it.x * k, it.y * k, it.scale * k) } ?: fitEyes(outline)
    FaceGeometry(outline, anchor, details.map { Detail(it.x0 * k, it.y0 * k, it.cx * k, it.cy * k, it.x1 * k, it.y1 * k, it.width * k) })
}

/** A character traced from its [parts]: see [still]. */
private fun traced(
    name: String, label: String, parts: List<Part>, eyes: EyeAnchor? = null, details: List<Detail> = emptyList(),
) = still(name, label, FaceKind.Character, { reach(parts) }, eyes, details)

/** [outline], scaled down if it reaches past the ball's edge (a squircle's corners, a drop's tip), so it fits the square. */
private fun fitted(outline: Outline): Outline {
    val widest = (0 until 720).maxOf { outline.radius(it / 720f * TAU, 0f) }
    return if (widest <= 1f) outline else Outline { a, t -> outline.radius(a, t) / widest }
}

/** The eye hull as x, y pairs in one array: read for every angle of every shape's eyes. */
private val HULL: FloatArray by lazy { eyeHull().let { hull -> FloatArray(hull.size * 2) { i -> if (i % 2 == 0) hull[i / 2].first else hull[i / 2].second } } }

/** The largest eyes (up to [cap]) at ([x], [y]) that stay clear of the [outline]'s edge in every presence. */
private fun fitEyes(outline: Outline, x: Float = 0f, y: Float = 0f, cap: Float = 1f): EyeAnchor {
    val margin = 7f
    var scale = cap
    while (scale > 0.3f) {
        var fits = true
        var i = 0
        while (fits && i < HULL.size) {
            val px = x * RADIUS + HULL[i] * scale
            val py = y * RADIUS + HULL[i + 1] * scale
            fits = hypot(px, py) + margin <= outline.radius(atan2(py, px), 0f) * RADIUS * 0.99f
            i += 2
        }
        if (fits) break
        scale -= 0.02f
    }
    return EyeAnchor(x, y, scale)
}

/**
 * A hard-edged shape from [parts], scaled to fit the square, with the largest eyes (up to [cap]) that fit
 * at ([x], [y]) in the unscaled parts.
 */
private fun sharp(
    name: String, label: String, kind: FaceKind, parts: List<Part>,
    x: Float = 0f, y: Float = 0f, cap: Float = 0.9f, details: List<Detail> = emptyList(),
) = FaceShape(name, label, kind, sharp = true) {
    val table = reach(parts)
    val k = 1f / table.max()
    for (i in table.indices) table[i] *= k
    val outline = TableOutline(table)
    val lines = details.map { Detail(it.x0 * k, it.y0 * k, it.cx * k, it.cy * k, it.x1 * k, it.y1 * k, it.width * k) }
    FaceGeometry(outline, fitEyes(outline, x * k, y * k, cap), lines)
}

/** A straight-edged polygon through [points] (x, y, x, y, …). */
private fun polygon(vararg points: Float) = corners(0f, *points)

/** A star of [n] points, [outer] at its tips and [inner] between them, its first tip at [rotation]. */
private fun starPoints(n: Int, outer: Float, inner: Float, rotation: Float = -PI.toFloat() / 2) = FloatArray(n * 4) { i ->
    val k = i / 2
    val a = rotation + k * PI.toFloat() / n
    val r = if (k % 2 == 0) outer else inner
    if (i % 2 == 0) r * cos(a) else r * sin(a)
}

/** Hard-edged basics: angles and corners, lopsided on purpose. */
private fun edges(): List<FaceShape> = listOf(
    sharp("triangle", "Triangle", FaceKind.Basic, listOf(polygon(0f, -0.95f, 0.95f, 0.72f, -0.95f, 0.72f)), y = 0.28f),
    sharp("star", "Star", FaceKind.Basic, listOf(polygon(*starPoints(5, 1f, 0.62f))), y = 0.06f),
    sharp(
        "shard", "Shard", FaceKind.Basic,
        listOf(polygon(0.05f, -1f, 0.55f, -0.5f, 0.78f, 0.28f, 0.25f, 0.95f, -0.5f, 0.74f, -0.8f, -0.05f, -0.38f, -0.66f)),
        y = 0.05f,
    ),
    sharp("urchin", "Urchin", FaceKind.Basic, listOf(polygon(*starPoints(14, 1f, 0.74f, rotation = 0f)))),
    sharp(
        "pixel", "Pixel", FaceKind.Basic,
        listOf(box(0f, 0f, 0.3f, 0.92f, 0.001f), box(0f, 0f, 0.6f, 0.8f, 0.001f), box(0f, 0f, 0.8f, 0.6f, 0.001f), box(0f, 0f, 0.92f, 0.3f, 0.001f)),
    ),
    sharp("wonky", "Wonky", FaceKind.Basic, listOf(polygon(-0.78f, -0.62f, 0.62f, -0.86f, 0.86f, 0.66f, -0.66f, 0.8f))),
    sharp(
        "cog", "Cog", FaceKind.Basic,
        listOf(circle(0f, 0f, 0.74f)) + (0 until 8).map { i ->
            val a = i * TAU / 8
            val c = cos(a)
            val s = sin(a)
            val tooth = floatArrayOf(0.62f, -0.13f, 0.98f, -0.13f, 0.98f, 0.13f, 0.62f, 0.13f)
            polygon(*FloatArray(8) { j -> if (j % 2 == 0) tooth[j] * c - tooth[j + 1] * s else tooth[j - 1] * s + tooth[j] * c })
        },
        cap = 0.85f,
    ),
)

/** Hard-edged characters: a fox, a bat, a robot, a crown and a horned imp. */
private fun sharpCharacters(): List<FaceShape> = listOf(
    sharp(
        "fox", "Fox", FaceKind.Character,
        listOf(
            polygon(-0.9f, -0.3f, 0.9f, -0.3f, 0.42f, 0.5f, 0f, 0.92f, -0.42f, 0.5f),
            polygon(-0.86f, -0.3f, -0.62f, -1f, -0.2f, -0.3f),
            polygon(0.86f, -0.3f, 0.62f, -1f, 0.2f, -0.3f),
        ),
        y = -0.02f, cap = 0.8f,
    ),
    sharp(
        "bat", "Bat", FaceKind.Character,
        listOf(
            ellipse(0f, 0.05f, 0.5f, 0.56f),
            polygon(-0.3f, -0.25f, -1f, -0.55f, -0.82f, 0.05f, -0.62f, -0.05f, -0.5f, 0.3f, -0.3f, 0.3f),
            polygon(0.3f, -0.25f, 1f, -0.55f, 0.82f, 0.05f, 0.62f, -0.05f, 0.5f, 0.3f, 0.3f, 0.3f),
            polygon(-0.4f, -0.3f, -0.34f, -0.75f, -0.12f, -0.42f),
            polygon(0.4f, -0.3f, 0.34f, -0.75f, 0.12f, -0.42f),
        ),
        y = 0.06f, cap = 0.72f,
    ),
    sharp(
        "robot", "Robot", FaceKind.Character,
        listOf(
            box(0f, 0.12f, 0.76f, 0.62f, 0.08f), box(0f, -0.62f, 0.05f, 0.18f, 0.02f), circle(0f, -0.86f, 0.12f),
            box(-0.84f, 0.1f, 0.1f, 0.22f, 0.02f), box(0.84f, 0.1f, 0.1f, 0.22f, 0.02f),
        ),
        y = 0.06f, cap = 0.84f,
        details = listOf(line(-0.42f, 0.52f, 0.42f, 0.52f, 0.07f)),
    ),
    sharp(
        "crown", "Crown", FaceKind.Character,
        listOf(box(0f, 0.42f, 0.82f, 0.4f, 0.02f), polygon(-0.82f, 0.05f, -0.82f, -0.78f, -0.42f, -0.2f, 0f, -0.9f, 0.42f, -0.2f, 0.82f, -0.78f, 0.82f, 0.05f)),
        y = 0.38f, cap = 0.72f,
    ),
    sharp(
        "imp", "Imp", FaceKind.Character,
        listOf(
            ellipse(0f, 0.08f, 0.74f, 0.62f),
            polygon(-0.6f, -0.2f, -0.86f, -0.95f, -0.22f, -0.42f),
            polygon(0.6f, -0.2f, 0.86f, -0.95f, 0.22f, -0.42f),
            polygon(-0.74f, 0.3f, -0.5f, 0.92f, -0.28f, 0.55f, 0f, 0.96f, 0.28f, 0.55f, 0.5f, 0.92f, 0.74f, 0.3f),
        ),
        y = 0.04f, cap = 0.8f,
    ),
)

private fun line(x0: Float, y0: Float, x1: Float, y1: Float, width: Float) = Detail.line(x0, y0, x1, y1, width)
private fun curve(x0: Float, y0: Float, cx: Float, cy: Float, x1: Float, y1: Float, width: Float) = Detail(x0, y0, cx, cy, x1, y1, width)
private fun dot(x: Float, y: Float, width: Float) = Detail.dot(x, y, width)

/** A pointed ear on the left; [mirror] puts it on the right. */
private val CAT_EAR = floatArrayOf(-0.7f, -0.26f, -0.64f, -0.86f, -0.2f, -0.52f)
private fun mirror(points: FloatArray) = FloatArray(points.size) { i -> if (i % 2 == 0) -points[i] else points[i] }

private fun characters(): List<FaceShape> = listOf(
    // A chef's hat: a puffed crown over a tall band, and the face on the band.
    traced(
        "toque", "Chef's hat",
        listOf(
            circle(-0.5f, -0.42f, 0.36f), circle(0f, -0.6f, 0.4f), circle(0.5f, -0.42f, 0.36f), ellipse(0f, -0.32f, 0.72f, 0.3f),
            box(0f, 0.42f, 0.62f, 0.48f, 0.16f),
        ),
        EyeAnchor(0f, 0.44f, 0.7f),
        listOf(
            curve(-0.58f, 0f, 0f, 0.07f, 0.58f, 0f, 0.08f),
            curve(-0.26f, -0.1f, -0.32f, -0.35f, -0.24f, -0.62f, 0.07f),
            curve(0.26f, -0.1f, 0.32f, -0.35f, 0.24f, -0.62f, 0.07f),
        ),
    ),
    // An octopus: a round head, the face on it, and five tentacles curling out below.
    traced(
        "octopus", "Octopus",
        listOf(
            ellipse(0f, -0.26f, 0.76f, 0.66f),
            stroke(0.14f, -0.56f, 0.12f, -0.8f, 0.5f, -0.98f, 0.6f),
            stroke(0.14f, -0.3f, 0.2f, -0.42f, 0.62f, -0.56f, 0.84f),
            stroke(0.14f, 0f, 0.22f, 0f, 0.6f, 0.08f, 0.88f),
            stroke(0.14f, 0.3f, 0.2f, 0.42f, 0.62f, 0.56f, 0.84f),
            stroke(0.14f, 0.56f, 0.12f, 0.8f, 0.5f, 0.98f, 0.6f),
        ),
        EyeAnchor(0f, -0.28f, 0.84f),
    ),
    // A rose on its stem, seen from the side: a wide cupped bloom with three shallow petal tips, the wrapped
    // petals as a spiral in its upper half, the face in the cup, and a stem with one leaf.
    traced(
        "rose", "Rose",
        listOf(
            ellipse(0f, -0.2f, 0.8f, 0.56f),
            corners(0.1f, -0.8f, -0.22f, -0.6f, -0.7f, -0.28f, -0.58f, 0f, -0.8f, 0.28f, -0.58f, 0.6f, -0.7f, 0.8f, -0.22f),
            stroke(0.07f, 0f, 0.3f, 0f, 1f),
            radialLeaf(50f, 0.42f, 0.98f, 0.13f),
        ),
        EyeAnchor(0f, 0.12f, 0.44f),
        spiral(0f, -0.46f, 0.04f, 0.29f, -PI.toFloat() / 2, 1.35f, 0.075f),
    ),
    // A dog: a round head, floppy ears hanging at its sides, and a nose.
    traced(
        "dog", "Dog",
        listOf(
            circle(0f, 0.04f, 0.72f),
            stroke(0.2f, -0.5f, -0.5f, -0.78f, -0.2f, -0.84f, 0.32f),
            stroke(0.2f, 0.5f, -0.5f, 0.78f, -0.2f, 0.84f, 0.32f),
        ),
        EyeAnchor(0f, 0.02f, 0.8f),
        listOf(dot(0f, 0.52f, 0.17f)),
    ),
    // A cat: a wide head and two pointed ears.
    traced(
        "cat", "Cat",
        listOf(ellipse(0f, 0.1f, 0.84f, 0.7f), corners(0.07f, *CAT_EAR), corners(0.07f, *mirror(CAT_EAR))),
        EyeAnchor(0f, 0.12f, 0.8f),
    ),
    // A cat-dog: one head, a cat's pointed ear on one side and a dog's floppy ear on the other.
    traced(
        "catdog", "Cat-dog",
        listOf(
            ellipse(0f, 0.08f, 0.8f, 0.7f),
            corners(0.07f, *CAT_EAR),
            stroke(0.2f, 0.5f, -0.48f, 0.8f, -0.18f, 0.86f, 0.34f),
        ),
        EyeAnchor(0f, 0.1f, 0.8f),
        listOf(dot(0f, 0.56f, 0.15f)),
    ),
    // An owl: a round body, soft ear tufts swept outward, round spectacles around the eyes, a small beak, and wings at its sides.
    traced(
        "owl", "Owl",
        listOf(
            ellipse(0f, 0.1f, 0.8f, 0.86f),
            // Soft tufts swept out to the sides, not a cat's or an imp's pointed ears.
            stroke(0.12f, -0.4f, -0.58f, -0.9f, -0.84f),
            stroke(0.12f, 0.4f, -0.58f, 0.9f, -0.84f),
        ),
        EyeAnchor(0f, -0.1f, 0.66f),
        ring(-0.22f, -0.14f, 0.29f, 0.055f, 5, -PI.toFloat() / 2) + ring(0.22f, -0.14f, 0.29f, 0.055f, 5, -PI.toFloat() / 2) + listOf(
            line(-0.08f, 0.2f, 0f, 0.34f, 0.09f), line(0.08f, 0.2f, 0f, 0.34f, 0.09f),
            curve(-0.74f, 0.1f, -0.82f, 0.5f, -0.52f, 0.82f, 0.07f), curve(0.74f, 0.1f, 0.82f, 0.5f, 0.52f, 0.82f, 0.07f),
        ),
    ),
    // A whistle: a round chamber, a mouthpiece, and a ring for the lanyard.
    traced(
        "whistle", "Whistle",
        listOf(circle(-0.08f, 0.16f, 0.72f), box(0.56f, -0.36f, 0.36f, 0.17f, 0.1f), circle(-0.62f, -0.62f, 0.2f)),
        EyeAnchor(-0.08f, 0.18f, 0.78f),
        listOf(dot(-0.62f, -0.62f, 0.17f)),
    ),
    // Coins: one coin, rimmed, with the face on it, resting on a stack of three.
    traced(
        "coin", "Coins",
        listOf(circle(-0.16f, -0.3f, 0.62f), box(0.12f, 0.36f, 0.84f, 0.12f, 0.1f), box(0.02f, 0.62f, 0.84f, 0.12f, 0.1f), box(0.16f, 0.88f, 0.84f, 0.1f, 0.08f)),
        EyeAnchor(-0.16f, -0.28f, 0.62f),
        ring(-0.16f, -0.3f, 0.5f, 0.055f, 6) + listOf(line(-0.7f, 0.49f, 0.94f, 0.49f, 0.06f), line(-0.8f, 0.75f, 0.9f, 0.75f, 0.06f)),
    ),
    // A crab: a wide body with the face on it, two chunky notched claws held out to the sides, and legs.
    // ("claw" by name.)
    traced(
        "claw", "Crab",
        listOf(ellipse(0f, 0.3f, 0.86f, 0.5f)) + pincer(-PI.toFloat() / 2 - 1.05f) + pincer(-PI.toFloat() / 2 + 1.05f) + listOf(
            stroke(0.065f, -0.74f, 0.38f, -1f, 0.5f), stroke(0.065f, -0.64f, 0.6f, -0.9f, 0.8f),
            stroke(0.065f, 0.74f, 0.38f, 1f, 0.5f), stroke(0.065f, 0.64f, 0.6f, 0.9f, 0.8f),
        ),
        EyeAnchor(0f, 0.32f, 0.62f),
    ),
)

/**
 * A pincer pointing out along [angle] from the centre: a round palm and two fingers that splay apart, so the
 * notch between them opens away from the body (an outline traced from the centre shows only such a notch).
 */
private fun pincer(angle: Float): List<Part> {
    fun at(r: Float, a: Float) = floatArrayOf(r * cos(a), r * sin(a))
    val palm = at(0.58f, angle)
    return listOf(circle(palm[0], palm[1], 0.34f)) + listOf(1f to 0.15f, -1f to 0.12f).map { (side, thick) ->
        val knuckle = at(0.8f, angle + side * 0.15f)
        val tip = at(0.98f, angle + side * 0.3f)
        stroke(thick, palm[0], palm[1], knuckle[0], knuckle[1], tip[0], tip[1])
    }
}

/** A leaf pointing straight out from the centre along [degrees], from [r0] to [r1], [half] wide on each side. */
private fun radialLeaf(degrees: Float, r0: Float, r1: Float, half: Float): Part {
    val a = degrees * PI.toFloat() / 180
    val mid = (r0 + r1) / 2
    return ellipse(mid * cos(a), mid * sin(a), (r1 - r0) / 2, half, degrees)
}

/** A spiral cut into a shape around ([cx], [cy]), from radius [r0] out to [r1] over [turns], in pieces of at most 75 degrees. */
private fun spiral(cx: Float, cy: Float, r0: Float, r1: Float, start: Float, turns: Float, width: Float): List<Detail> {
    val total = turns * TAU
    val pieces = ceil(total / (PI.toFloat() / 2.4f)).toInt()
    fun x(a: Float) = cx + (r0 + (r1 - r0) * (a - start) / total) * cos(a)
    fun y(a: Float) = cy + (r0 + (r1 - r0) * (a - start) / total) * sin(a)
    return (0 until pieces).map { k ->
        val a0 = start + total * k / pieces
        val a1 = start + total * (k + 1) / pieces
        val am = (a0 + a1) / 2
        // The control point that puts the curve through the spiral's midpoint.
        Detail(x(a0), y(a0), 2 * x(am) - (x(a0) + x(a1)) / 2, 2 * y(am) - (y(a0) + y(a1)) / 2, x(a1), y(a1), width)
    }
}

/** A ring cut into a shape: [pieces] curves around ([cx], [cy]), starting at [start]. */
private fun ring(cx: Float, cy: Float, r: Float, width: Float, pieces: Int = 8, start: Float = 0f): List<Detail> = (0 until pieces).map { k ->
    val a0 = start + k * TAU / pieces
    val a1 = start + (k + 1) * TAU / pieces
    val am = (a0 + a1) / 2
    val control = r / cos(TAU / (2 * pieces))
    Detail(cx + r * cos(a0), cy + r * sin(a0), cx + control * cos(am), cy + control * sin(am), cx + r * cos(a1), cy + r * sin(a1), width)
}

private fun lobe(angle: Float, toward: Float, power: Float) = ((1 + cos(angle - toward)) / 2).pow(power)

/** A sharp peak at [toward], falling off over [width] radians: a flame's tip or tongue. */
private fun cusp(angle: Float, toward: Float, width: Float): Float {
    val d = ((angle - toward + PI.toFloat()) % TAU + TAU) % TAU - PI.toFloat()
    return exp(-abs(d) / width)
}

/**
 * Spirits: original shapes in the spirit of light made visible, ribbons and wisps of it, a flame, a mote
 * with a halo, a turning facet, a swirl of petals. They glow, drift and move slowly.
 */
private fun spirits(): List<FaceShape> = listOf(
    // A wisp: a soft drop of light whose tip leans and sways.
    FaceShape("wisp", "Wisp", FaceKind.Spirit, glow = true, drift = 0.03f, driftSpeed = 0.22f, sparks = 2) {
        FaceGeometry(
            Outline { a, t ->
                val tip = -PI.toFloat() / 2 - 0.5f + 0.22f * wave(t, 0.3f)
                0.56f + 0.16f * lobe(a, tip, 3f) + 0.3f * lobe(a, tip, 24f) + 0.015f * wave(t, 0.7f, 3 * a)
            },
            EyeAnchor(0.04f, 0.14f, 0.62f),
        )
    },
    // A flame: a round belly that narrows into a pointed tip, the tip leaning and swaying, and two small tongues
    // that flicker. A broad rise under the sharp tip makes the taper, so it reads as a flame, not an onion.
    FaceShape("flame", "Flame", FaceKind.Spirit, glow = true, sparks = 2) {
        FaceGeometry(
            Outline { a, t ->
                val up = -PI.toFloat() / 2
                val lean = 0.16f + 0.07f * wave(t, 0.9f)
                val left = 0.15f * (1 + 0.2f * wave(t, 1.7f))
                val right = 0.12f * (1 + 0.2f * wave(t, 1.3f, 2f))
                0.9f * (
                    0.46f + 0.34f * ((1 + sin(a)) / 2).pow(0.7f) + 0.3f * cusp(a, up + lean * 0.6f, 0.6f) +
                        0.36f * cusp(a, up + lean, 0.2f) + left * cusp(a, up - 0.62f, 0.08f) + right * cusp(a, up + 0.7f, 0.08f)
                    )
            },
            EyeAnchor(0f, 0.24f, 0.5f),
        )
    },
    // A mote: a small bright orb in a ring, bobbing.
    FaceShape("mote", "Mote", FaceKind.Spirit, glow = true, halo = true, drift = 0.04f, driftSpeed = 0.28f, sparks = 3) {
        FaceGeometry(Outline { a, t -> 0.64f + 0.018f * wave(t, 0.4f, 3 * a) }, EyeAnchor(0f, 0.02f, 0.68f))
    },
    // A facet: a six-pointed form that turns, slowly, inside a ring.
    FaceShape("prism", "Facet", FaceKind.Spirit, halo = true) {
        FaceGeometry(Outline { a, t -> 0.66f + 0.2f * lobe(6 * a, 6 * t * 0.12f * TAU / 6, 2.4f) }, EyeAnchor(0f, 0.02f, 0.68f))
    },
    // A glint: a four-pointed flash of light in a ring, turning.
    FaceShape("glint", "Glint", FaceKind.Spirit, glow = true, halo = true, sharp = true) {
        val glint = Outline { a, t -> 0.5f + 0.48f * abs(cos(2 * (a - t * 0.05f * TAU))).pow(6) }
        FaceGeometry(glint, fitEyes(glint))
    },
    // A swirl: five petals leaning one way, turning.
    FaceShape("swirl", "Swirl", FaceKind.Spirit, glow = true, drift = 0.02f, sparks = 2) {
        FaceGeometry(
            Outline { a, t ->
                val u = (((a - t * 0.08f * TAU / 5) / TAU * 5) % 1f + 1f) % 1f
                0.64f + 0.3f * sin(PI.toFloat() * u).pow(2) * (0.35f + 0.65f * u)
            },
            EyeAnchor(0f, 0.02f, 0.66f),
        )
    },
)

/** Material 3 Expressive's own shapes, as extra basics. */
private fun materials(): List<FaceShape> = listOf(
    "cookie" to ("Cookie" to MaterialShapes.Cookie9Sided),
    "sunny" to ("Sunny" to MaterialShapes.Sunny),
    "puffy" to ("Puffy" to MaterialShapes.Puffy),
    "ghost" to ("Ghost" to MaterialShapes.Ghostish),
    "pill" to ("Pill" to MaterialShapes.Pill),
    "burst" to ("Burst" to MaterialShapes.SoftBurst),
    "heart" to ("Heart" to MaterialShapes.Heart),
).map { (name, shape) -> still(name, shape.first, FaceKind.Basic, { reach(shape.second) }) }

/** Every face a bot can wear, in the picker's order. */
val FACE_LIBRARY: List<FaceShape> = buildFaceLibrary()

/** Builds every face, outlines and eyes included. */
internal fun buildFaceLibrary(): List<FaceShape> = characters() + sharpCharacters() + spirits() + edges() +
    BASIC_LABELS.map { (name, label) ->
        FaceShape(name, label, FaceKind.Basic) {
            val outline = fitted(BASIC_OUTLINES.getValue(name))
            FaceGeometry(outline, fitEyes(outline))
        }
    } +
    materials()

private val BY_NAME = FACE_LIBRARY.associateBy { it.name }

/** The shape called [name], or the ball for a name this version doesn't know. */
fun faceShape(name: String): FaceShape = BY_NAME[name] ?: BY_NAME.getValue("ball")

/** Whether this version knows a shape called [name]. */
fun isFaceShape(name: String): Boolean = name in BY_NAME

/** Builds every face's geometry ahead of its first frame; call it off the main thread. */
fun prewarmFaces() {
    for (shape in FACE_LIBRARY) shape.outline
}
