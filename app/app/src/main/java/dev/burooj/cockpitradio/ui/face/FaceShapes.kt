package dev.burooj.cockpitradio.ui.face

/*
 * The library of faces a bot can wear (T-269): the basic shapes, characters (a chef's hat, an octopus, a
 * rose, a dog, a cat and more) and spirits, wisps of light that drift and flicker. Each shape carries its
 * own face: where the eyes sit, any lines cut into the body, and any light around it.
 */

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

/**
 * A face shape: its [outline], its [eyes], the [details] cut into it, and, for a spirit, a [glow] and a
 * [halo] around it and a slow [drift] up and down ([drift] body radii, [driftSpeed] times a second).
 */
class FaceShape(
    val name: String,
    val label: String,
    val kind: FaceKind,
    val outline: Outline,
    val eyes: EyeAnchor = EyeAnchor(),
    val details: List<Detail> = emptyList(),
    val glow: Boolean = false,
    val halo: Boolean = false,
    val drift: Float = 0f,
    val driftSpeed: Float = 0.25f,
)

private val BASIC_LABELS = listOf(
    "ball" to "Ball", "blob" to "Blob", "pebble" to "Pebble", "squircle" to "Squircle", "tablet" to "Tablet",
    "capsule" to "Capsule", "hex" to "Hex", "gem" to "Gem", "drop" to "Drop", "cloud" to "Cloud",
    "flower" to "Flower", "clover" to "Clover", "spark" to "Spark", "dome" to "Dome",
)

/** Every face a bot can wear, in the picker's order. */
val FACE_LIBRARY: List<FaceShape> = BASIC_LABELS.map { (name, label) -> FaceShape(name, label, FaceKind.Basic, BASIC_OUTLINES.getValue(name)) }

private val BY_NAME = FACE_LIBRARY.associateBy { it.name }

/** The shape called [name], or the ball for a name this version doesn't know. */
fun faceShape(name: String): FaceShape = BY_NAME[name] ?: BY_NAME.getValue("ball")

/** Whether this version knows a shape called [name]. */
fun isFaceShape(name: String): Boolean = name in BY_NAME
