package dev.compressor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Environment
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.awxkee.jxlcoder.JxlCoder
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DuplicateFinderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(Environment.getExternalStorageDirectory(), "Pictures/duplicate-test")
    private val db = Room.inMemoryDatabaseBuilder(context, SignatureDb::class.java).build()
    private val images = DuplicateFinder(CoroutineScope(Dispatchers.Default), Mode.IMAGES, db.signatures()) {}
    private val videos = DuplicateFinder(CoroutineScope(Dispatchers.Default), Mode.VIDEOS, db.signatures()) {}

    @Before fun setUp() { root.deleteRecursively(); root.mkdirs() }
    @After fun tearDown() { db.close(); root.deleteRecursively() }

    /** Hard edges, text and fine texture: the content that shrinking distorts most. */
    private fun scene(seed: Int, w: Int = 2400, h: Int = 1800, text: String = "seed $seed"): Bitmap {
        val r = Random(seed)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun color() = Color.rgb(r.nextInt(256), r.nextInt(256), r.nextInt(256))
        c.drawColor(color())
        repeat(25) {
            p.color = color()
            val x = r.nextInt(w).toFloat(); val y = r.nextInt(h).toFloat()
            if (it % 2 == 0) c.drawCircle(x, y, r.nextInt(50, 400).toFloat(), p) else c.drawRect(x, y, x + r.nextInt(50, 700), y + r.nextInt(50, 700), p)
        }
        p.color = Color.WHITE
        for (x in 0 until w / 2 step 6) c.drawRect(x.toFloat(), h * 0.8f, x + 3f, h.toFloat(), p)
        p.textSize = 60f
        repeat(10) { c.drawText("$text line $it of some text", 40f, 100f + it * 80, p) }
        return b
    }

    private fun save(name: String, b: Bitmap, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, q: Int = 95) =
        File(root, name).also { f -> f.outputStream().use { b.compress(format, q, it) } }

    private fun DuplicateFinder.search(match: VideoMatch = VideoMatch.CONTENT, extensions: List<String> = DUPLICATE_IMAGE_EXTENSIONS): Set<Set<String>> = runBlocking {
        clear()
        start(listOf(root, root), ScanOptions(FileFilter(extensions.toSet())), match)
        state.first { it.progress == null && it.message != null }.groups!!.map { g -> g.files.map { File(it.path).name }.toSet() }.toSet()
    }

    @Test fun findsReencodedResizedAndRotatedCopies() {
        val a = scene(1)
        save("a.jpg", a)
        save("a-low.jpg", a, q = 40)
        save("a.png", a, Bitmap.CompressFormat.PNG)
        save("a.webp", a, Bitmap.CompressFormat.WEBP_LOSSY, 60)
        save("a-small.jpg", Bitmap.createScaledBitmap(a, 800, 600, true), q = 80)
        File(root, "a.jxl").writeBytes(JxlCoder.encode(a))
        val turned = Bitmap.createBitmap(a, 0, 0, a.width, a.height, Matrix().apply { postRotate(-90f) }, true)
        ExifInterface(save("a-exif.jpg", turned)).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        repeat(6) { save("other$it.jpg", scene(10 + it)) }
        save("a-edited.jpg", scene(1, text = "different words here"))
        File(root, "broken.jpg").writeBytes(ByteArray(5000) { 1 })
        assertEquals(setOf(setOf("a.jpg", "a-low.jpg", "a.png", "a.webp", "a-small.jpg", "a.jxl", "a-exif.jpg")), images.search())
        assertTrue(images.state.value.message!!.contains("1 could not be read"))
        // Crude shrinking of fine stripes really changes them, so a-small.jpg may get a warning.
        val versions = images.state.value.groups!!.single().versions.map { v -> v.map { File(it.path).name }.toSet() - "a-small.jpg" }
        assertEquals("true copies are one version", listOf(6), versions.map { it.size }.filter { it > 0 })
        assertEquals("the second search uses the cache", 1, images.search().size)
    }

    @Test fun deletesOnlySelectedAndNeverTheLastCopyByAccident() = runBlocking {
        listOf(1, 2).forEach { save("$it.jpg", scene(it)); save("$it-copy.jpg", scene(it), q = 60) }
        images.search()
        images.select(Pick.LARGEST)
        assertEquals(setOf("1.jpg", "2.jpg"), images.state.value.selected.map { File(it).name }.toSet())
        File(root, "2-copy.jpg").delete()
        images.deleteSelected()
        val s = images.state.first { it.progress == null }
        assertEquals(setOf("1-copy.jpg", "2.jpg"), root.list()!!.toSet())
        assertTrue(s.message, s.message!!.startsWith("Deleted 1 files"))
        assertTrue(s.selected.isEmpty())
        images.clear()
        assertEquals(DuplicateState(), images.state.value)
    }

    @Test fun smallEditsAreSeparateVersionsAndSkippedByQuickSelect() {
        val a = scene(1)
        val edited = a.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(edited).drawText("7", 2000f, 300f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; textSize = 50f })
        save("a.jpg", a)
        save("a-low.jpg", a, q = 40)
        save("edited.jpg", edited, q = 97)
        assertEquals("still shown together", setOf(setOf("a.jpg", "a-low.jpg", "edited.jpg")), images.search())
        val versions = images.state.value.groups!!.single().versions.map { v -> v.map { File(it.path).name }.toSet() }.toSet()
        assertEquals(setOf(setOf("a.jpg", "a-low.jpg"), setOf("edited.jpg")), versions)
        for (pick in Pick.entries) {
            images.select(pick)
            assertEquals(1, images.state.value.selected.size)
            assertTrue(images.state.value.selected.none { it.endsWith("edited.jpg") })
        }
    }

    @Test fun videosMatchByContentOrName() {
        val data = Random(1).nextBytes(3_000_000)
        File(root, "a.mp4").writeBytes(data)
        File(root, "b.mp4").writeBytes(data)
        // Same size and samples, one different byte in between.
        File(root, "c.mp4").writeBytes(data.copyOf().also { it[500_000]++ })
        File(root, "sub").mkdirs()
        File(root, "sub/A.mkv").writeBytes(ByteArray(10))
        assertEquals(setOf(setOf("a.mp4", "b.mp4")), videos.search(VideoMatch.CONTENT, listOf("mp4", "mkv")))
        assertEquals(setOf(setOf("a.mp4", "A.mkv")), videos.search(VideoMatch.NAME, listOf("mp4", "mkv")))
    }
}
