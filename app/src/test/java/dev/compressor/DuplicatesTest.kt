package dev.compressor

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicatesTest {
    private fun signature(path: String, seed: Int, noise: Int = 0, width: Int = 4000, height: Int = 3000, change: (ByteArray) -> Unit = {}): Signature {
        val r = Random(seed)
        // Similar overall brightness, as in a real photo library, so the brightness window alone separates little.
        val cells = ByteArray(1152) { if (it < 1024) (70 + r.nextInt(120)).toByte() else (118 + r.nextInt(20)).toByte() }
        if (noise > 0) Random(path.hashCode()).let { n -> for (i in cells.indices) cells[i] = (cells[i] + n.nextInt(-noise, noise + 1)).toByte() }
        change(cells)
        return Signature(path, 1000, 0, width, height, cells)
    }

    private fun groups(vararg s: Signature) = ImageMatcher.group(s.toList()).map { g -> g.map { it.path }.toSet() }.toSet()

    @Test fun matchesSmallDifferencesAndOtherResolutions() {
        assertEquals(setOf(setOf("a", "b")), groups(signature("a", 1), signature("b", 1, noise = 2, width = 1333, height = 1000), signature("c", 2)))
    }

    @Test fun rejectsLocalChangeColorChangeAndOtherShape() {
        val original = signature("a", 1)
        assertEquals(emptySet<Any>(), groups(original, signature("local", 1) { it[500] = (it[500] + 40).toByte() }))
        assertEquals(emptySet<Any>(), groups(original, signature("color", 1) { for (i in 1024 until 1152) it[i] = (it[i] + 9).toByte() }))
        assertEquals(emptySet<Any>(), groups(original, signature("shape", 1, width = 3000)))
    }

    @Test fun slowlyChangingImagesDoNotChain() {
        val burst = Array(10) { step -> signature("s$step", 1, width = 4000 - step * 4, height = 3000 - step * 3) { c -> for (i in 0 until 1024) c[i] = (c[i] + step).toByte() } }
        assertTrue(ImageMatcher.group(burst.toList()).all { it.size <= 3 })
    }

    @Test fun tenThousandImagesCompareQuickly() {
        val all = List(5000) { listOf(signature("a$it", it), signature("b$it", it, noise = 1)) }.flatten().shuffled(Random(3))
        val start = System.nanoTime()
        val found = ImageMatcher.group(all)
        val ms = (System.nanoTime() - start) / 1_000_000
        println("10000 images compared in $ms ms")
        assertEquals(5000, found.size)
        assertTrue(found.all { g -> g.size == 2 && g[0].path.drop(1) == g[1].path.drop(1) })
        assertTrue("took $ms ms", ms < 5000)
    }

    @Test fun picksOneFileAndKeepsTheBestCopyOnEqualDates() {
        val big = DuplicateFile("big", 900, 50)
        val small = DuplicateFile("small", 100, 50)
        val old = DuplicateFile("old", 500, 10)
        assertEquals(big, Pick.LARGEST.from(listOf(small, big, old)))
        assertEquals(old, Pick.OLDEST.from(listOf(small, big, old)))
        assertEquals(small, Pick.NEWEST.from(listOf(big, small, old)))
        assertEquals(small, Pick.OLDEST.from(listOf(big, small)))
    }

    @Test fun detailsIgnoreNoiseButNotSmallChangesInEitherDirection() {
        val n = ImageDetail.GRID * ImageDetail.GRID
        fun planes(noise: Int) = Random(noise).let { r -> Planes(FloatArray(n) { 100f + if (noise > 0) r.nextInt(-3, 4) else 0 }, FloatArray(n), FloatArray(n)) }
        val original = planes(0)
        val edited = planes(1).also { p -> for (y in 90..92) for (x in 40..41) p.luma[y * ImageDetail.GRID + x] = 160f }
        assertTrue(ImageDetail.sameDetails(original, planes(1)))
        assertEquals(false, ImageDetail.sameDetails(original, edited))
        assertEquals(false, ImageDetail.sameDetails(edited, original))

        assertEquals(emptyList<DetailArea>(), ImageDetail.differences(original, planes(1)))
        // A second edit far away is an area of its own.
        for (y in 200..204) for (x in 10..16) edited.luma[y * ImageDetail.GRID + x] = 160f
        val (large, small) = ImageDetail.differences(original, edited).also { assertEquals(2, it.size) }
        fun DetailArea.holds(x: Int, y: Int) = x / 256f in left..right && y / 256f in top..bottom && right - left < 0.06f && bottom - top < 0.06f
        assertTrue("$large", large.holds(13, 202))
        assertTrue("$small", small.holds(41, 91))
    }
}
