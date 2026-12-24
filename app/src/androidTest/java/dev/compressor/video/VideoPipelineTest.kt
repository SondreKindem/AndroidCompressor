package dev.compressor.video

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.compressor.Item
import dev.compressor.OutputFiles
import dev.compressor.QueueDb
import dev.compressor.Status
import dev.compressor.StoppedException
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The clips in src/androidTest/assets are synthetic, generated with ffmpeg. phone.mov is rotated, dated and has sound. */
@RunWith(AndroidJUnit4::class)
class VideoPipelineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = File(context.getExternalFilesDir(null), "vtest")
    private val videos = File(root, "videos")
    private val out = File(root, "out")
    private val db = Room.inMemoryDatabaseBuilder(context, QueueDb::class.java).build()
    private val dao = db.queue()
    private val codec = VideoCodec(context)
    private val processor = VideoProcessor(OutputFiles(dao, root, out) {}, codec)
    private val hevc = VideoSettings(targetVmaf = 85, sampleCount = 2, sampleSeconds = 1, replaceOriginal = true)
    private val av1 = hevc.copy(encoder = VideoEncoder.AV1, preset = 12)

    @Before fun setUp() { root.deleteRecursively(); videos.mkdirs() }
    @After fun tearDown() { db.close(); root.deleteRecursively() }

    private fun clip(name: String) = File(videos, name).also { f ->
        instrumentation.context.assets.open(name).use { i -> f.outputStream().use(i::copyTo) }
    }

    private suspend fun run(f: File, s: VideoSettings, stop: () -> Unit = {}): Item {
        dao.insert(listOf(Item(path = f.path, ext = f.extension, size = f.length())))
        val item = dao.claimNext()!!
        val start = System.nanoTime()
        var last = ""
        processor.process(item, s) {
            val now = processor.progress.value?.text.orEmpty()
            if (now != last) Log.i("VideoTest", "${(System.nanoTime() - start) / 1_000_000} ms $now")
            last = now
            stop()
        }
        return dao.get(item.id)!!.also { Log.i("VideoTest", "${f.name} ${s.encoder}: ${it.status} ${it.message} ${it.size} -> ${it.outSize}") }
    }

    private fun audio(f: File): List<Pair<Long, Int>> {
        val e = MediaExtractor().apply { setDataSource(f.path) }
        e.selectTrack((0 until e.trackCount).first { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") })
        val list = ArrayList<Pair<Long, Int>>()
        while (e.sampleTrackIndex >= 0) { list += e.sampleTime to e.sampleSize.toInt(); e.advance() }
        e.release()
        return list
    }

    private fun meta(f: File, key: Int) = MediaMetadataRetriever().run { setDataSource(f.path); extractMetadata(key).also { release() } }

    private fun fullConversion(s: VideoSettings) = runBlocking {
        val f = clip("phone.mov")
        val sound = audio(f)
        val rotation = meta(f, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
        val date = meta(f, MediaMetadataRetriever.METADATA_KEY_DATE)
        val item = run(f, s)
        assertEquals(item.message, Status.DONE, item.status)
        assertFalse(f.exists())
        val o = File(videos, "phone.mp4")
        assertEquals(listOf("phone.mp4"), videos.list()!!.toList())
        assertEquals("90", rotation)
        assertEquals(rotation, meta(o, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
        assertEquals(date, meta(o, MediaMetadataRetriever.METADATA_KEY_DATE))
        val copied = audio(o)
        assertEquals("sound is copied untouched", sound.map { it.second }, copied.map { it.second })
        val shift = sound.zip(copied).maxOf { (a, b) -> kotlin.math.abs(a.first - b.first) }
        assertTrue("sound moved by $shift us", shift < 2_000)
        assertTrue(item.message!!.substringAfter("VMAF ").toDouble() in 84.0..92.0)
    }

    @Test fun hevcConversion() = fullConversion(hevc)
    @Test fun av1Conversion() = fullConversion(av1)

    @Test fun skipsWhenTargetIsOutOfReach() = runBlocking {
        val f = clip("tight.mp4")
        val before = f.readBytes()
        val item = run(f, hevc.copy(targetVmaf = 97))
        assertEquals(item.message, Status.SKIPPED, item.status)
        assertArrayEquals(before, f.readBytes())
        assertEquals(listOf("tight.mp4"), videos.list()!!.toList())
    }

    @Test fun protectsHdrAndSameCodecAndFailsOnJunk() = runBlocking {
        val hdr = run(clip("hdr.mp4"), av1)
        assertEquals("HDR or 10-bit video, colours would be lost", hdr.message)
        val same = run(clip("hevc.mp4"), hevc)
        assertEquals("Already HEVC", same.message)
        val junk = run(File(videos, "junk.mp4").apply { writeText("no video here") }, hevc)
        assertEquals(Status.FAILED, junk.status)
        assertEquals(3, videos.list()!!.size)
    }

    @Test fun stopPutsTheVideoBackAndLeavesNothingBehind() = runBlocking {
        for (s in listOf(hevc, av1)) {
            val f = clip("phone.mov")
            val item = run(f, s) {
                // Stop in the middle of the full encode, when a temporary file exists.
                if (processor.progress.value?.text?.startsWith("Encoding") == true) throw StoppedException()
            }
            assertEquals(Status.PENDING, item.status)
            assertEquals(listOf("phone.mov"), videos.list()!!.toList())
            dao.remove(item.id)
        }
    }

    @Test fun vmafOfIdenticalVideoIsNearPerfect() {
        val f = clip("phone.mov")
        val w = Window(0, 1_000_000)
        val start = System.nanoTime()
        fun reader() = FrameReader(FilePackets(f.path, VideoTrack.open(f, hevc).index, 0), w)
        val score = VmafScorer { n -> context.assets.open(n).use { it.readBytes() } }.let { s ->
            reader().use { a -> reader().use { b -> s.score(a, b, 480, 270) {} } }
        }
        Log.i("VideoTest", "identical: $score, 30 frames scored in ${(System.nanoTime() - start) / 1_000_000} ms")
        assertTrue("$score", score > 95)
    }
}
