package dev.burooj.cockpitradio.ui.face

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.ui.BotPresence
import dev.burooj.cockpitradio.ui.defaultFaceShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** The face library (T-269): every shape keeps its face on its body, fits its square, and is found by name. */
class FaceShapesTest {
    private fun bot(name: String, id: String = name.lowercase()) = Bot(id, name, null, null, null, false)

    @Test fun `the library keeps every basic shape and adds characters and spirits`() {
        val names = FACE_LIBRARY.map { it.name }
        assertEquals("names are unique", names.size, names.toSet().size)
        val basics = listOf("ball", "blob", "pebble", "squircle", "tablet", "capsule", "hex", "gem", "drop", "cloud", "flower", "clover", "spark", "dome")
        assertTrue("every basic shape stays", names.containsAll(basics))
        val characters = FACE_LIBRARY.filter { it.kind == FaceKind.Character }.map { it.name }
        assertTrue(characters.containsAll(listOf("toque", "octopus", "rose", "dog", "cat", "catdog")))
        assertTrue("more characters, soft and hard-edged", characters.size >= 12)
        assertTrue("not all of them round: some keep hard edges", FACE_LIBRARY.count { it.sharp } >= 8)
        assertTrue("spirits, the spren-like ones", FACE_LIBRARY.count { it.kind == FaceKind.Spirit } >= 4)
        assertTrue("Material 3 Expressive's own shapes join the basics", FACE_LIBRARY.count { it.kind == FaceKind.Basic } >= basics.size + 5)
    }

    @Test fun `the default is a gentle name match, else the shape the bot's id picks`() {
        assertEquals("toque", defaultFaceShape(bot("Cook")))
        assertEquals("rose", defaultFaceShape(bot("Rose")))
        assertEquals("octopus", defaultFaceShape(bot("Otto")))
        assertEquals("dog", defaultFaceShape(bot("Rex the Dog", "rex")))
        assertEquals("cat", defaultFaceShape(bot("Kitty")))
        assertEquals("catdog", defaultFaceShape(bot("CatDog")))
        assertEquals("catdog", defaultFaceShape(bot("Cat and Dog", "pets")))
        assertEquals("claw", defaultFaceShape(bot("Klaw")))
        assertEquals("coin", defaultFaceShape(bot("Ledger")))
        assertEquals("whistle", defaultFaceShape(bot("Coach")))
        assertEquals("owl", defaultFaceShape(bot("Librarian")))
        // A whole word only: "Catalog" is not a cat.
        val catalog = bot("Catalog", "catalog")
        assertTrue(defaultFaceShape(catalog) != "cat")
        // No match: the same shape the id always picked, so an unnamed bot keeps its face.
        val zed = bot("Zed", "zed-7")
        assertEquals(defaultFaceShape(zed), defaultFaceShape(zed.copy(name = "Zed")))
        assertTrue(faceShape(defaultFaceShape(zed)).kind == FaceKind.Basic)
    }

    @Test fun `the accountant wears the coins`() {
        assertEquals("coin", defaultFaceShape(bot("Accountant")))
        assertEquals("coin", defaultFaceShape(bot("Bookkeeper")))
    }

    @Test fun `the rose stands on its stem, unlike the flower`() {
        // A blossom seen from above (the basic Flower, and the rose before this) is round all the way about.
        // A rose on its stem reaches furthest straight down, and its bloom's top stays well short of that.
        val rose = FACE_LIBRARY.first { it.name == "rose" }.outline
        val down = rose.radius(TAU / 4, 0f)
        val furthest = (0 until 360).maxOf { rose.radius(it / 360f * TAU, 0f) }
        assertTrue("straight down ($down) is the furthest reach ($furthest)", down >= furthest - 0.01f)
        val top = rose.radius(-TAU / 4, 0f)
        assertTrue("the bloom's top ($top) is well short of the stem ($down)", top < down * 0.9f)
    }

    /**
     * The time the thread spends running [block], in milliseconds. This is CPU time, not the clock on the wall:
     * the time the thread waits for a core while a build lane is busy is not counted, so a loaded computer does
     * not fail the budget (T-349). Work made heavier still does, for it runs longer on the core.
     */
    private fun cpuMillis(block: () -> Unit): Double {
        val threads = ManagementFactory.getThreadMXBean()
        assertTrue("this JVM cannot time a thread's CPU use, so the budget cannot be checked", threads.isCurrentThreadCpuTimeSupported)
        val start = threads.currentThreadCpuTime
        block()
        return (threads.currentThreadCpuTime - start) / 1_000_000.0
    }

    @Test fun `building the face library costs less than a frame`() {
        buildFaceLibrary() // warm: classes loaded, as on the phone after the first screen
        val runs = (0 until 3).map { cpuMillis { buildFaceLibrary() } }
        println("buildFaceLibrary: ${runs.joinToString { "%.1f ms".format(it) }} of CPU")
        assertTrue("building the library took ${runs.min()} ms of CPU at best, on this computer", runs.min() < FRAME_BUDGET_MS)
    }

    @Test fun `a face is traced when it is first drawn, not when the library is listed`() {
        buildFaceLibrary().forEach { it.outline } // warm, as prewarmFaces leaves the phone
        val library = buildFaceLibrary()
        assertTrue("listing the library builds no outline", library.none { it.isBuilt })
        // Each face is traced three times, in a library of its own each time (a face is traced once), and judged
        // by its best: one slow pass of the three is a stall on the computer, not the face.
        val passes = listOf(library) + List(2) { buildFaceLibrary() }
        val times = passes.map { pass -> pass.map { shape -> shape.name to cpuMillis { shape.outline } } }
        val best = times[0].indices.map { i -> times.minBy { it[i].second }[i] }
        val worst = best.maxBy { it.second }
        println("tracing every face: %.1f ms of CPU in all, the slowest %s at %.1f ms".format(best.sumOf { it.second }, worst.first, worst.second))
        assertTrue("tracing ${worst.first} took ${worst.second} ms of CPU at best, on this computer", worst.second < FRAME_BUDGET_MS)
    }

    @Test fun `every outline fits the face's square, at every moment`() {
        val limit = VIEW_HALF / RADIUS - 0.06f // room for the breath, the bob and a spirit's drift
        for (shape in FACE_LIBRARY) {
            var widest = 0f
            for (step in 0 until 40) for (i in 0 until 180) {
                widest = max(widest, shape.outline.radius(i / 180f * TAU, step * 0.37f))
            }
            assertTrue("${shape.name} reaches $widest, past $limit", widest <= limit)
        }
    }

    /** The eyes are where the face is: inside the body, clear of its edge, for every state that shows them. */
    @Test fun `every shape keeps its eyes inside its body in every presence`() {
        val margin = 3f
        val failures = mutableListOf<String>()
        for (shape in FACE_LIBRARY) for (presence in BotPresence.entries) {
            val face = FaceCharacter(shape.name, presence.faceState, Random(7))
            for (frame in 0..90) {
                if (frame > 0) face.step(1 / 30f)
                if (frame % 10 != 0) continue
                val body = face.frame.body
                val worst = min(clearance(face.frame.leftEye, body), clearance(face.frame.rightEye, body))
                if (worst < margin) {
                    failures += "${shape.name} ${presence.name} at frame $frame: an eye is ${"%.1f".format(worst)} from the edge"
                    break
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** The least distance from any of [eye]'s points to the outside of [body]; negative when a point is outside. */
    private fun clearance(eye: FloatArray, body: FloatArray): Float {
        var least = Float.MAX_VALUE
        for (i in 0 until eye.size / 2) {
            val x = eye[i * 2]
            val y = eye[i * 2 + 1]
            // An eye folded away is a point at the anchor: skip eyes with no size.
            val d = edgeDistance(x, y, body)
            least = min(least, if (inside(x, y, body)) d else -d)
        }
        return if (size(eye) < 1f) Float.MAX_VALUE else least
    }

    private fun size(points: FloatArray): Float {
        var w = 0f
        for (i in 0 until points.size / 2) w = max(w, hypot(points[i * 2] - points[0], points[i * 2 + 1] - points[1]))
        return w
    }

    private fun inside(x: Float, y: Float, poly: FloatArray): Boolean {
        var inside = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[i * 2]; val yi = poly[i * 2 + 1]
            val xj = poly[j * 2]; val yj = poly[j * 2 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }

    private fun edgeDistance(x: Float, y: Float, poly: FloatArray): Float {
        var least = Float.MAX_VALUE
        val n = poly.size / 2
        for (i in 0 until n) {
            val ax = poly[i * 2]; val ay = poly[i * 2 + 1]
            val bx = poly[((i + 1) % n) * 2]; val by = poly[((i + 1) % n) * 2 + 1]
            val dx = bx - ax; val dy = by - ay
            val t = (((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy).coerceAtLeast(1e-6f)).coerceIn(0f, 1f)
            least = min(least, hypot(x - (ax + t * dx), y - (ay + t * dy)))
        }
        return least
    }

    private companion object {
        const val TAU = (Math.PI * 2).toFloat()

        /** About half a frame at 60 Hz, in milliseconds: what the first screen can spare. */
        const val FRAME_BUDGET_MS = 8.0
    }
}
