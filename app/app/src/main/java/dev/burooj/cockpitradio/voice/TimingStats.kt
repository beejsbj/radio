package dev.burooj.cockpitradio.voice

import kotlin.math.ceil

/** Median and p90 of a set of timings, as the voice bake-off's table reports them. */
object TimingStats {
    data class Summary(val count: Int, val median: Double, val p90: Double, val min: Double, val max: Double)

    fun median(samples: List<Double>): Double {
        require(samples.isNotEmpty()) { "no samples" }
        val sorted = samples.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }

    /** Nearest-rank percentile: the smallest sample with at least [percent]% of the samples at or below it. */
    fun percentile(samples: List<Double>, percent: Int): Double {
        require(samples.isNotEmpty()) { "no samples" }
        require(percent in 1..100) { "percent must be 1 to 100" }
        val sorted = samples.sorted()
        val rank = ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    fun summarize(samples: List<Double>): Summary =
        Summary(samples.size, median(samples), percentile(samples, 90), samples.min(), samples.max())
}
