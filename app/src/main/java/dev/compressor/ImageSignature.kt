package dev.compressor

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import com.awxkee.jxlcoder.JxlCoder
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * What an image looks like, reduced to a [GRID] x [GRID] brightness picture followed by two coarser colour pictures.
 * Averaging whole areas hides format, quality and resolution, so re-encoded copies end up almost equal.
 */
@Entity(tableName = "signature")
class Signature(
    @PrimaryKey val path: String,
    val size: Long,
    val modified: Long,
    val width: Int,
    val height: Int,
    val cells: ByteArray,
)

/** Decoding is nearly all of the work, so signatures are kept. Repeated or interrupted searches continue from here. */
@Dao
interface SignatureDao {
    @Query("SELECT * FROM signature WHERE path IN (:paths)")
    suspend fun get(paths: List<String>): List<Signature>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(signatures: List<Signature>)

    @Query("SELECT path FROM signature")
    suspend fun paths(): List<String>

    @Query("DELETE FROM signature WHERE path IN (:paths)")
    suspend fun remove(paths: List<String>)
}

@Database(entities = [Signature::class], version = 1, exportSchema = false)
abstract class SignatureDb : RoomDatabase() {
    abstract fun signatures(): SignatureDao
}

private const val GRID = 32
private const val COLOR_GRID = 8
private const val COLOR_AREA = GRID / COLOR_GRID
private const val LUMA = GRID * GRID
private const val COLOR = COLOR_GRID * COLOR_GRID

/** Brightness and colour difference values of a square grid laid over an image. */
class Planes(val luma: FloatArray, val cb: FloatArray, val cr: FloatArray)

object SignatureReader {
    /** Decoders that average while shrinking only need a few pixels per cell. */
    private const val AVERAGED_SIDE = 256
    /** Other decoders shrink by dropping pixels, which would distort text and fine texture at a smaller size. */
    private const val DROPPED_SIDE = 1024
    private const val JXL_MAX_BYTES = 200L shl 20
    private const val JXL_MAX_PIXELS = 100_000_000L

    /** JPEG XL has no shrinking decoder, so only one full-size image may be in memory. */
    private val jxlLock = Any()

    fun read(file: File): Signature {
        val size = file.length()
        val modified = file.lastModified()
        var width = 0
        var height = 0
        val planes = planes(file, GRID, AVERAGED_SIDE, DROPPED_SIDE) { w, h -> width = w; height = h }
        val out = ByteArray(LUMA + 2 * COLOR)
        val cb = DoubleArray(COLOR)
        val cr = DoubleArray(COLOR)
        for (c in 0 until LUMA) {
            out[c] = level(planes.luma[c].toDouble())
            val i = c / GRID / COLOR_AREA * COLOR_GRID + c % GRID / COLOR_AREA
            cb[i] += planes.cb[c].toDouble()
            cr[i] += planes.cr[c].toDouble()
        }
        for (i in 0 until COLOR) {
            out[LUMA + i] = level(128 + cb[i] / (COLOR_AREA * COLOR_AREA))
            out[LUMA + COLOR + i] = level(128 + cr[i] / (COLOR_AREA * COLOR_AREA))
        }
        return Signature(file.path, size, modified, width, height, out)
    }

    /** The same picture in much finer detail, for [ImageDetail]. Too large to keep for every image. */
    fun readDetail(file: File) = planes(file, ImageDetail.GRID, 2 * AVERAGED_SIDE, 2 * DROPPED_SIDE)

    private fun planes(file: File, grid: Int, averagedSide: Int, droppedSide: Int, onSize: (Int, Int) -> Unit = { _, _ -> }): Planes {
        val bitmap = if (extensionOf(file.path) == "jxl") synchronized(jxlLock) { decodeJxl(file, averagedSide, onSize) }
        else ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
            val width = info.size.width
            val height = info.size.height
            onSize(width, height)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val side = min(width, height)
            val averaged = info.mimeType == "image/jpeg" || info.mimeType == "image/webp"
            val sample = Integer.highestOneBit(max(1, side / if (averaged) averagedSide else droppedSide)).coerceAtMost(8)
            if (side < grid) d.setTargetSize(max(width, grid), max(height, grid)) else if (sample > 1) d.setTargetSampleSize(sample)
        }
        try {
            return average(bitmap, grid)
        } finally {
            bitmap.recycle()
        }
    }

    /** Decodes a JPEG XL file so that its shorter side is about [side] pixels. */
    fun decodeJxl(file: File, side: Int, onSize: (Int, Int) -> Unit = { _, _ -> }): Bitmap {
        if (file.length() > JXL_MAX_BYTES) throw IOException("File is too large")
        val data = file.readBytes()
        val size = JxlCoder.getSize(data) ?: throw IOException("Not a JPEG XL file")
        if (size.width.toLong() * size.height > JXL_MAX_PIXELS) throw IOException("Image is too large")
        onSize(size.width, size.height)
        val scale = side.toDouble() / min(size.width, size.height)
        return JxlCoder.decodeSampled(data, max(1, (size.width * scale).toInt()), max(1, (size.height * scale).toInt()))
    }

    /**
     * Averages by exact area: a pixel on the border of two cells counts for both in proportion. Small decodes have few
     * pixels per cell, so rounding to whole pixels would make the same image look different at another resolution.
     */
    private fun average(bitmap: Bitmap, grid: Int): Planes {
        val cells = grid * grid
        val w = bitmap.width
        val h = bitmap.height
        val red = DoubleArray(cells)
        val green = DoubleArray(cells)
        val blue = DoubleArray(cells)
        val columns = Split(w, grid)
        val rows = Split(h, grid)
        val row = IntArray(w)
        // One spare cell at the end, which only ever receives a weight of zero.
        val r = LongArray(grid + 1)
        val g = LongArray(grid + 1)
        val b = LongArray(grid + 1)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            r.fill(0); g.fill(0); b.fill(0)
            for (x in 0 until w) {
                val p = row[x]
                val a = p ushr 24
                var pr = p shr 16 and 255
                var pg = p shr 8 and 255
                var pb = p and 255
                if (a != 255) {
                    // On grey, both black and white drawings with a transparent background stay visible.
                    val back = 128 * (255 - a)
                    pr = (pr * a + back) / 255
                    pg = (pg * a + back) / 255
                    pb = (pb * a + back) / 255
                }
                val c = columns.cell[x]
                val here = columns.weight[x]
                val next = columns.one - here
                r[c] += (pr * here).toLong(); r[c + 1] += (pr * next).toLong()
                g[c] += (pg * here).toLong(); g[c + 1] += (pg * next).toLong()
                b[c] += (pb * here).toLong(); b[c + 1] += (pb * next).toLong()
            }
            val top = rows.cell[y]
            for (part in 0..1) {
                val weight = if (part == 0) rows.weight[y] else rows.one - rows.weight[y]
                if (weight == 0) continue
                val start = (top + part) * grid
                for (c in 0 until grid) {
                    red[start + c] += r[c].toDouble() * weight
                    green[start + c] += g[c].toDouble() * weight
                    blue[start + c] += b[c].toDouble() * weight
                }
            }
        }
        // Every cell covers the same area.
        val area = w.toDouble() * h / cells * grid * grid
        val out = Planes(FloatArray(cells), FloatArray(cells), FloatArray(cells))
        for (c in 0 until cells) {
            val luma = (0.299 * red[c] + 0.587 * green[c] + 0.114 * blue[c]) / area
            out.luma[c] = luma.toFloat()
            out.cb[c] = (0.564 * (blue[c] / area - luma)).toFloat()
            out.cr[c] = (0.713 * (red[c] / area - luma)).toFloat()
        }
        return out
    }

    /** For each of [length] pixels: the cell it starts in, and how much of it lies there. The rest is in the next cell. */
    private class Split(length: Int, grid: Int) {
        val cell = IntArray(length) { (it.toLong() * grid / length).toInt() }
        val weight = IntArray(length) {
            // In units of 1 / grid pixel, where a pixel is grid wide and a cell is `length` wide.
            val border = (cell[it] + 1L) * length
            minOf(grid.toLong(), border - it.toLong() * grid).toInt()
        }

        /** The weight of a whole pixel. */
        val one = grid
    }

    private fun level(v: Double) = (v + 0.5).toInt().coerceIn(0, 255).toByte()
}

/**
 * Finds images that look the same. Every member of a group is compared with the group's largest image rather than
 * with any other member, so a burst of slightly changing photos cannot chain together.
 */
object ImageMatcher {
    /**
     * Allowed difference on the 0..255 scale. Measured on photos: copies down to JPEG quality 25 and 640 pixels differ by
     * up to 1.8, while moving the frame by 1% gives 2.5 or more. Low-contrast images differ less, so they get less room.
     */
    private const val MAX_RMS = 2.2
    private const val MIN_RMS = 0.8
    private const val RMS_PER_CONTRAST = 0.052
    /** A local change, such as one line of text, barely moves the overall difference but does move a single cell. */
    private const val MAX_CELL_PER_RMS = 7
    private const val MAX_COLOR_RMS = 5.0
    private const val MAX_ASPECT_ERROR = 0.02

    private class Candidate(val s: Signature) {
        val mean: Float
        val contrast: Double
        val coarse = FloatArray(COLOR)

        init {
            var sum = 0L
            var squares = 0L
            for (c in 0 until LUMA) {
                val v = s.cells[c].toInt() and 255
                sum += v
                squares += v * v
                coarse[c / GRID / COLOR_AREA * COLOR_GRID + c % GRID / COLOR_AREA] += v.toFloat() / (COLOR_AREA * COLOR_AREA)
            }
            val m = sum.toDouble() / LUMA
            mean = m.toFloat()
            contrast = sqrt(max(0.0, squares.toDouble() / LUMA - m * m))
        }
    }

    fun group(signatures: List<Signature>): List<List<Signature>> {
        // The difference between two means never exceeds the RMS difference, so only close neighbours can match.
        val sorted = signatures.map(::Candidate).sortedBy { it.mean }
        val taken = BooleanArray(sorted.size)
        val leaders = sorted.indices.sortedWith(
            compareByDescending<Int> { sorted[it].s.width.toLong() * sorted[it].s.height }
                .thenByDescending { sorted[it].s.size }.thenBy { sorted[it].s.path }
        )
        val groups = ArrayList<List<Signature>>()
        for (i in leaders) {
            if (taken[i]) continue
            taken[i] = true
            val leader = sorted[i]
            val members = arrayListOf(leader.s)
            fun offer(j: Int) {
                if (!taken[j] && matches(leader, sorted[j])) { taken[j] = true; members += sorted[j].s }
            }
            var j = i - 1
            while (j >= 0 && leader.mean - sorted[j].mean <= MAX_RMS) offer(j--)
            j = i + 1
            while (j < sorted.size && sorted[j].mean - leader.mean <= MAX_RMS) offer(j++)
            if (members.size > 1) groups += members
        }
        return groups
    }

    private fun matches(a: Candidate, b: Candidate): Boolean {
        val across = a.s.width.toDouble() * b.s.height
        val down = b.s.width.toDouble() * a.s.height
        if (abs(across - down) > MAX_ASPECT_ERROR * max(across, down)) return false

        val limit = (RMS_PER_CONTRAST * min(a.contrast, b.contrast)).coerceIn(MIN_RMS, MAX_RMS)
        // Averages can only shrink the RMS difference, so this cheap test never rejects a real match.
        var coarse = 0f
        for (i in 0 until COLOR) { val d = a.coarse[i] - b.coarse[i]; coarse += d * d }
        if (coarse > limit * limit * COLOR * 1.001) return false

        val most = max(3.0, limit * MAX_CELL_PER_RMS)
        val x = a.s.cells
        val y = b.s.cells
        var sum = 0
        for (i in 0 until LUMA) {
            val d = (x[i].toInt() and 255) - (y[i].toInt() and 255)
            if (abs(d) > most) return false
            sum += d * d
        }
        if (sum > limit * limit * LUMA) return false

        sum = 0
        for (i in LUMA until LUMA + 2 * COLOR) {
            val d = (x[i].toInt() and 255) - (y[i].toInt() and 255)
            sum += d * d
        }
        return sum <= MAX_COLOR_RMS * MAX_COLOR_RMS * 2 * COLOR
    }
}

/** Edges as fractions of the image's width and height, so they fit every resolution. */
data class DetailArea(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Tells copies of one image from distinct images that differ only in small details, which [ImageMatcher] cannot see.
 * Compression errors grow with the texture around them, so a difference counts relative to that texture.
 */
object ImageDetail {
    const val GRID = 256
    /**
     * Measured on photos: copies down to JPEG quality 25 or a third of the size stay below this, while nearly all added
     * text and objects of 1% of the image height exceed it. Some copies shrunk to about 640 pixels exceed it too. They
     * get a needless warning, which is the safe side.
     */
    private const val LIMIT = 1.25f
    private const val BASE_TEXTURE = 4f

    /** Differences closer than this many cells are reported as one area. */
    private const val JOIN = 4

    fun sameDetails(a: Planes, b: Planes): Boolean {
        compare(a, b) { _, _, _ -> return false }
        return true
    }

    /** The places that make [sameDetails] false, largest first. */
    fun differences(a: Planes, b: Planes): List<DetailArea> {
        val open = BooleanArray(GRID * GRID)
        compare(a, b) { x, y, window ->
            for (row in y until y + window) open.fill(true, row * GRID + x, row * GRID + x + window)
        }
        val areas = ArrayList<DetailArea>()
        val queue = ArrayDeque<Int>()
        for (start in open.indices) {
            if (!open[start]) continue
            open[start] = false
            queue += start
            var left = GRID; var top = GRID; var right = 0; var bottom = 0
            while (queue.isNotEmpty()) {
                val c = queue.removeLast()
                val x = c % GRID
                val y = c / GRID
                left = min(left, x); right = max(right, x + 1)
                top = min(top, y); bottom = max(bottom, y + 1)
                for (ny in max(0, y - JOIN)..min(GRID - 1, y + JOIN)) for (nx in max(0, x - JOIN)..min(GRID - 1, x + JOIN)) {
                    val n = ny * GRID + nx
                    if (open[n]) { open[n] = false; queue += n }
                }
            }
            areas += DetailArea(left.toFloat() / GRID, top.toFloat() / GRID, right.toFloat() / GRID, bottom.toFloat() / GRID)
        }
        return areas.sortedByDescending { (it.right - it.left) * (it.bottom - it.top) }
    }

    private inline fun compare(a: Planes, b: Planes, onDifferent: (x: Int, y: Int, window: Int) -> Unit) {
        compare(a.luma, b.luma, 3) { x, y -> onDifferent(x, y, 3) }
        compare(a.cb, b.cb, 5) { x, y -> onDifferent(x, y, 5) }
        compare(a.cr, b.cr, 5) { x, y -> onDifferent(x, y, 5) }
    }

    /** Compares the averages of all [window] x [window] areas. */
    private inline fun compare(a: FloatArray, b: FloatArray, window: Int, onDifferent: (x: Int, y: Int) -> Unit) {
        val n = window * window
        for (y in 0..GRID - window) for (x in 0..GRID - window) {
            var sumA = 0f
            var sumB = 0f
            var squaresA = 0f
            var squaresB = 0f
            for (row in y until y + window) for (i in row * GRID + x until row * GRID + x + window) {
                sumA += a[i]
                sumB += b[i]
                squaresA += a[i] * a[i]
                squaresB += b[i] * b[i]
            }
            // Of the smoother image, because an added detail is texture itself and would hide its own difference.
            val variance = min(squaresA / n - sumA / n * (sumA / n), squaresB / n - sumB / n * (sumB / n))
            val texture = sqrt(max(0f, variance))
            if (abs(sumA - sumB) / n > LIMIT * (BASE_TEXTURE + texture)) onDifferent(x, y)
        }
    }
}
