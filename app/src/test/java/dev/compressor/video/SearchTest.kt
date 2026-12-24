package dev.compressor.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private var calls = 0

    /** A smooth, saturating quality curve with file size growing exponentially, like real encoders. */
    private fun search(target: Double, maxPercent: Double, start: Int = 28, vmaf: (Int) -> Double = { 100 - 40 * Math.exp(-it / 14.0) }): SearchResult {
        calls = 0
        return QualitySearch(0..51, start, target, maxPercent).run { calls++; Probe(it, vmaf(it), 5 * Math.exp(it / 14.0)) }
    }

    @Test fun findsTheSmallestLevelNearTheTarget() {
        for (target in 70..98) for (start in listOf(0, 28, 51)) {
            val r = search(target.toDouble(), 1000.0, start) as SearchResult.Found
            val best = (0..51).first { 100 - 40 * Math.exp(-it / 14.0) >= target }
            assertTrue("target $target from $start", r.probe.level == best || r.probe.vmaf - target <= QualitySearch.TOLERANCE)
            assertTrue("$calls tries for $target", calls <= 8)
        }
    }

    @Test fun givesUpWhenItCannotWork() {
        assertTrue((search(95.0, 10.0) as SearchResult.NotFound).reason.contains("original size"))
        val flat = search(95.0, 1000.0) { 60.0 } as SearchResult.NotFound
        assertEquals("Best quality only reaches VMAF 60.0", flat.reason)
    }

    @Test fun handlesNoisyAndAlwaysGoodVideos() {
        assertEquals(0, (search(90.0, 80.0) { 99.0 } as SearchResult.Found).probe.level)
        // Scores that jump around must still end the search.
        search(90.0, 1000.0) { if (it % 2 == 0) 91.0 else 89.0 }
        assertTrue(calls < 20)
    }

    @Test fun windowsCoverShortVideosAndSpreadOverLongOnes() {
        val short = sampleWindows(10_000_000, 3, 4_000_000)
        assertEquals(0L, short.first().startUs)
        assertEquals(Long.MAX_VALUE, short.last().endUs)
        short.zipWithNext().forEach { (a, b) -> assertEquals(a.endUs, b.startUs) }
        val long = sampleWindows(100_000_000, 3, 4_000_000)
        assertEquals(listOf(22_000_000L, 48_000_000L, 74_000_000L), long.map { it.startUs })
        assertEquals(1, sampleWindows(500_000, 3, 4_000_000).size)
    }

    @Test fun metadataParsing() {
        assertEquals(59.9139f to 10.7522f, parseLocation("+59.9139+010.7522/"))
        assertEquals(-33.8f to -151.2f, parseLocation("-33.8000-151.2000+012.0/"))
        assertNull(parseLocation("junk"))
        assertEquals(1_577_934_245_000, parseDate("20200102T030405.000Z"))
        assertNull(parseDate("19040101T000000.000Z"))
        assertNull(parseDate(null))
    }
}
