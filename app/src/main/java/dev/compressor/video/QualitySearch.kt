package dev.compressor.video

import kotlin.math.roundToInt

/** One encoder level tried on the samples. [percent] is the encoded size relative to the source. */
data class Probe(val level: Int, val vmaf: Double, val percent: Double)

sealed interface SearchResult {
    data class Found(val probe: Probe) : SearchResult
    /** The best attempt is kept so the user can see how close it came. */
    data class NotFound(val reason: String, val closest: Probe) : SearchResult
}

/**
 * Finds the lowest encoder level that still reaches [target] VMAF and is at most [maxPercent] of the source size,
 * the way ab-av1 does: bracket the target, then interpolate. Higher levels mean better quality and bigger files.
 */
class QualitySearch(private val levels: IntRange, private val start: Int, private val target: Double, private val maxPercent: Double) {

    fun run(measure: (Int) -> Probe): SearchResult {
        var good: Probe? = null // lowest level known to reach the target
        var bad: Probe? = null // highest level known to miss it
        var level = start.coerceIn(levels)
        while (true) {
            val probe = measure(level)
            if (probe.vmaf >= target) good = probe else bad = probe

            val g = good
            val b = bad
            // Reaching the target needs an even higher level, which only makes the file bigger.
            if (b != null && b.percent > maxPercent) return tooBig(b)
            level = when {
                g == null -> {
                    if (b!!.level == levels.last) return SearchResult.NotFound("Best quality only reaches VMAF ${b.vmaf.text()}", b)
                    (b.level + step(target - b.vmaf)).coerceAtMost(levels.last)
                }
                g.vmaf - target <= TOLERANCE || g.level == levels.first || (b != null && g.level - b.level <= 1) ->
                    return if (g.percent <= maxPercent) SearchResult.Found(g) else tooBig(g)
                b == null -> (g.level - step(g.vmaf - target)).coerceAtLeast(levels.first)
                else -> {
                    val t = (target + TOLERANCE / 2 - b.vmaf) / (g.vmaf - b.vmaf)
                    (b.level + t * (g.level - b.level)).roundToInt().coerceIn(b.level + 1, g.level - 1)
                }
            }
        }
    }

    private fun tooBig(p: Probe) =
        SearchResult.NotFound("VMAF ${target.text()} needs over ${p.percent.roundToInt()}% of the original size", p)

    /** Roughly 1 VMAF per 2% of the range near the top, but always enough to bracket the target quickly. */
    private fun step(vmafGap: Double): Int {
        val span = levels.last - levels.first
        return (span * (vmafGap * 0.025)).roundToInt().coerceIn(maxOf(1, span / 12), maxOf(1, span / 3))
    }

    companion object { const val TOLERANCE = 0.5 }
}

fun Double.text() = "%.1f".format(java.util.Locale.US, this)

/** A stretch of video in microseconds, end not included. */
data class Window(val startUs: Long, val endUs: Long)

/** Evenly spread samples, or the whole video in pieces when it is about as short as the samples together. */
fun sampleWindows(durationUs: Long, count: Int, lengthUs: Long): List<Window> {
    if (count * lengthUs >= durationUs * 85 / 100) {
        val pieces = ((durationUs + lengthUs - 1) / lengthUs).coerceAtLeast(1)
        return (0 until pieces).map { i ->
            Window(durationUs * i / pieces, if (i == pieces - 1) Long.MAX_VALUE else durationUs * (i + 1) / pieces)
        }
    }
    val gap = (durationUs - count * lengthUs) / (count + 1)
    return List(count) { i -> (gap * (i + 1) + lengthUs * i).let { Window(it, it + lengthUs) } }
}
