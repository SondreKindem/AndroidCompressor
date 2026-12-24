package dev.compressor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.awxkee.jxlcoder.JxlCoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PipelineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.getExternalFilesDir(null), "test")
    private val outRoot = File(root, "out")
    private val photos = File(root, "photos")
    private val db = Room.inMemoryDatabaseBuilder(context, QueueDb::class.java).build()
    private val dao = db.queue()
    private val codec = ImageCodec(context)
    private val files = OutputFiles(dao, root, outRoot) {}
    private val processor = Processor(files, codec)
    private val webp = Settings(replaceOriginal = true)
    private val jxl = webp.copy(format = Format.JXL, effort = 3)

    @Before fun setUp() { root.deleteRecursively(); photos.mkdirs() }
    @After fun tearDown() { db.close(); root.deleteRecursively() }

    private fun picture(w: Int = 800, h: Int = 600, noise: Int = 12): Bitmap {
        val r = Random(1)
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            fun c(v: Double) = (v + r.nextInt(-noise, noise + 1)).toInt().coerceIn(0, 255)
            Color.rgb(c(128 + 100 * sin(x / 40.0)), c(255.0 * y / h), c(128 + 90 * sin((x + y) / 25.0)))
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun save(name: String, format: Bitmap.CompressFormat, q: Int = 97, bitmap: Bitmap = picture()) =
        File(photos, name).also { f -> f.outputStream().use { bitmap.compress(format, q, it) } }

    private fun jpeg(name: String, q: Int = 97) = save(name, Bitmap.CompressFormat.JPEG, q)

    private suspend fun run(s: Settings, vararg files: File): List<Item> {
        val ids = dao.insert(files.map { Item(path = it.path, ext = it.extension, size = it.length()) })
        ids.map { CoroutineScope(Dispatchers.IO).async { processor.process(dao.claimNext()!!, s) } }.awaitAll()
        return ids.map { dao.get(it)!! }
    }

    private fun psnr(a: Bitmap, b: Bitmap): Double {
        assertEquals(a.width to a.height, b.width to b.height)
        var sum = 0.0
        for (y in 0 until a.height step 3) for (x in 0 until a.width step 3) {
            val p = a.getPixel(x, y); val q = b.getPixel(x, y)
            for (s in listOf(0, 8, 16)) { val d = (p shr s and 255) - (q shr s and 255); sum += d * d }
        }
        val n = ((a.height + 2) / 3) * ((a.width + 2) / 3) * 3
        return if (sum == 0.0) 99.0 else 10 * log10(255.0 * 255 * n / sum)
    }

    private fun addExif(f: File) = ExifInterface(f).run {
        setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2020:01:02 03:04:05")
        setAttribute(ExifInterface.TAG_ORIENTATION, "6")
        setLatLong(59.9, 10.7)
        saveAttributes()
    }

    @Test fun replacesWithWebpAndKeepsMetadata() = runBlocking {
        val f = jpeg("a.jpg"); addExif(f); f.setLastModified(1_500_000_000_000)
        val item = run(webp, f).single()
        assertEquals(item.message, Status.DONE, item.status)
        assertFalse(f.exists())
        val out = File(photos, "a.webp")
        assertEquals(out.length(), item.outSize)
        assertEquals(1_500_000_000_000, out.lastModified())
        val exif = ExifInterface(out)
        assertEquals("2020:01:02 03:04:05", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals(59.9, exif.latLong!![0], 0.001)
        assertEquals(1, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(out.path, bounds)
        assertEquals("rotated upright", 600 to 800, bounds.outWidth to bounds.outHeight)
        assertEquals(listOf("a.webp"), photos.list()!!.toList())
    }

    @Test fun jxlLooksRightAndStaysReadableWithMetadata() = runBlocking {
        val f = jpeg("a.jpg"); addExif(f)
        val before = codec.decodeFile(f)
        val item = run(jxl, f).single()
        assertEquals(item.message, Status.DONE, item.status)
        val quality = psnr(before, codec.decodeFile(File(photos, "a.jxl")))
        assertTrue("PSNR $quality", quality > 28)
    }

    @Test fun qualitySettingWorksForBothFormats() {
        val f = jpeg("a.jpg")
        val original = codec.decodeFile(f)
        for (s in listOf(webp, jxl)) {
            val results = listOf(20, 50, 80, 95).map { q -> codec.encode(f, s.copy(quality = q)).bytes }
            val scores = results.map {
                psnr(original, if (s.format == Format.JXL) JxlCoder.decode(it) else BitmapFactory.decodeByteArray(it, 0, it.size))
            }
            Log.i("PipelineTest", "${s.format} sizes=${results.map { it.size }} psnr=$scores of ${f.length()}")
            assertEquals("sizes rise with quality", results.map { it.size }.sorted(), results.map { it.size })
            assertTrue("quality rises: $scores", scores.first() < scores.last())
        }
    }

    @Test fun jxlLosslessIsExactWithAlpha() {
        val b = picture(300, 200).copy(Bitmap.Config.ARGB_8888, true)
        b.eraseColor(Color.TRANSPARENT)
        for (x in 50 until 250) for (y in 50 until 150) b.setPixel(x, y, Color.rgb(x, y, 90))
        val f = save("a.png", Bitmap.CompressFormat.PNG, bitmap = b)
        for (s in listOf(webp, jxl)) {
            val e = codec.encode(f, s.copy(lossless = true))
            val back = if (s.format == Format.JXL) JxlCoder.decode(e.bytes) else BitmapFactory.decodeByteArray(e.bytes, 0, e.bytes.size)
            assertEquals("${s.format}", 0, back.getPixel(5, 5) ushr 24)
            assertEquals("${s.format}", b.getPixel(100, 100), back.getPixel(100, 100))
        }
    }

    @Test fun repackedJpegRestoresExactly() = runBlocking {
        val f = jpeg("a.jpg"); addExif(f)
        val original = f.readBytes()
        val item = run(jxl.copy(jpegLossless = true), f).single()
        assertEquals(item.message, Status.DONE, item.status)
        val packed = File(photos, "a.jxl")
        Log.i("PipelineTest", "repack ${original.size} -> ${packed.length()}")
        assertArrayEquals(original, JxlCoder.Convenience.reconstructJPEG(packed.readBytes()))
        val upright = codec.decodeFile(packed)
        assertEquals(600 to 800, upright.width to upright.height)
    }

    @Test fun keepsOriginalWhenSavingIsTooSmall() = runBlocking {
        val f = jpeg("a.jpg", 30)
        val before = f.readBytes()
        val item = run(webp.copy(quality = 100), f).single()
        assertEquals(Status.SKIPPED, item.status)
        assertArrayEquals(before, f.readBytes())
        assertEquals(1, photos.list()!!.size)
    }

    @Test fun brokenFilesFailAndSurvive() = runBlocking {
        val cut = jpeg("cut.jpg").also { it.writeBytes(it.readBytes().copyOf(it.length().toInt() / 2)) }
        val junk = File(photos, "junk.jpg").apply { writeText("not an image") }
        val gone = File(photos, "gone.jpg")
        val items = run(webp, cut, junk, gone)
        assertEquals(listOf(Status.FAILED, Status.FAILED, Status.FAILED), items.map { it.status })
        assertEquals(setOf("cut.jpg", "junk.jpg"), photos.list()!!.toSet())
    }

    @Test fun specialImagesAreLeftAlone() = runBlocking {
        val motion = jpeg("m.jpg").apply { appendText("GCamera:MotionPhoto=\"1\"") }
        val hdr = jpeg("h.jpg").apply { appendText("hdrgm:Version=\"1.0\"") }
        val png = save("p.png", Bitmap.CompressFormat.PNG)
        val d = png.readBytes()
        val body = "acTL".toByteArray() + byteArrayOf(0, 0, 0, 2, 0, 0, 0, 0)
        val crc = CRC32().apply { update(body) }.value.toInt()
        val chunk = byteArrayOf(0, 0, 0, 8) + body + byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
        png.writeBytes(d.copyOf(33) + chunk + d.copyOfRange(33, d.size))
        val items = run(webp, motion, hdr, png)
        assertEquals(items.toString(), List(3) { Status.SKIPPED }, items.map { it.status })
        assertEquals(3, photos.list()!!.size)
    }

    @Test fun sameNameDifferentExtensionNeverOverwrites() = runBlocking {
        val items = run(webp, jpeg("a.jpg"), save("a.png", Bitmap.CompressFormat.PNG))
        assertEquals(items.toString(), List(2) { Status.DONE }, items.map { it.status })
        assertEquals(setOf("a.webp", "a (1).webp"), photos.list()!!.toSet())
    }

    @Test fun webpIsReplacedInPlace() = runBlocking {
        val f = save("a.webp", Bitmap.CompressFormat.WEBP_LOSSLESS)
        val before = f.length()
        val item = run(webp, f).single()
        assertEquals(item.message, Status.DONE, item.status)
        assertTrue(f.length() < before)
        assertEquals(listOf("a.webp"), photos.list()!!.toList())
    }

    @Test fun copiesMirrorFoldersWhenNotReplacing() = runBlocking {
        val f = jpeg("a.jpg")
        run(webp.copy(replaceOriginal = false), f)
        assertTrue(f.exists())
        assertTrue(File(outRoot, "photos/a.webp").exists())
    }

    @Test fun recoversFromBeingKilled() = runBlocking {
        val both = jpeg("both.jpg")
        val stray = File(photos, "both.webp").apply { writeText("12345") }
        val finished = File(photos, "finished.webp").apply { writeText("1234567") }
        val deadly = jpeg("deadly.jpg")
        val ids = dao.insert(
            listOf(
                Item(path = both.path, ext = "jpg", size = 1, status = 1, attempts = 1, outPath = stray.path, outSize = 5),
                Item(path = File(photos, "finished.jpg").path, ext = "jpg", size = 1, status = 1, attempts = 1, outPath = finished.path, outSize = 7),
                Item(path = deadly.path, ext = "jpg", size = 1, status = 1, attempts = 3),
            )
        )
        val temp = File(photos, "${OutputFiles.TEMP_PREFIX}${ids[0]}.tmp").apply { writeText("x") }
        files.recover()
        assertEquals(listOf(Status.PENDING, Status.DONE, Status.FAILED), ids.map { dao.get(it)!!.status })
        assertFalse(temp.exists())
        assertFalse(stray.exists())
        assertTrue(both.exists() && finished.exists() && deadly.exists())
    }

    @Test fun previewsGoThroughTheQueueBeforeRepeating() = runBlocking {
        suspend fun add(vararg names: String) = dao.insert(names.map { Item(path = "/$it", ext = "jpg", size = 1) })
        val picker = PreviewPicker(dao)
        add("a", "b")
        val first = picker.others(4, emptySet()).map { it.path }.toSet()
        assertEquals(setOf("/a", "/b"), first)
        assertEquals("nothing else is waiting", emptyList<File>(), picker.others(4, first))
        add("c")
        assertEquals(listOf("/c"), picker.others(4, first).map { it.path })
        assertEquals("starts over", first, picker.others(4, setOf("/c")).map { it.path }.toSet())
        add("d", "e", "f", "g", "h", "i")
        val seen = first + picker.others(3, first).map { it.path } + picker.others(4, emptySet()).map { it.path }
        assertEquals("no repeats while unseen files remain", "abdefghi".map { "/$it" }.toSet(), seen)
    }

    @Test fun scansThousandsWithConditions() = runBlocking {
        val big = ByteArray(2048)
        repeat(20) { d ->
            val dir = File(photos, "d$d/sub").apply { mkdirs() }
            repeat(250) { File(dir, "i$it.${if (it % 2 == 0) "jpg" else "png"}").writeBytes(if (it % 10 == 0) big else ByteArray(10)) }
        }
        File(photos, ".hidden").mkdirs(); File(photos, ".hidden/x.jpg").writeBytes(big)
        val scanner = Scanner(CoroutineScope(Dispatchers.IO), dao, outRoot)
        suspend fun add(o: ScanOptions): ScanState {
            scanner.add(listOf(photos), o)
            scanner.state.first { it?.active == true }
            return scanner.state.first { it?.active == false }!!
        }
        assertEquals(500, add(ScanOptions(FileFilter(setOf("jpg"), minBytes = 1024))).added)
        val start = System.nanoTime()
        assertEquals("the rest, without duplicates", 4500, add(ScanOptions(FileFilter(INPUT_EXTENSIONS.toSet()))).added)
        Log.i("PipelineTest", "scan of 5000 took ${(System.nanoTime() - start) / 1_000_000} ms")
        assertEquals(2500, dao.removeMatching(null, setOf("png"), 0, Long.MAX_VALUE, ""))
        assertEquals(125, dao.removeMatching(0, INPUT_EXTENSIONS.toSet(), 0, Long.MAX_VALUE, "/D3/"))
    }
}
