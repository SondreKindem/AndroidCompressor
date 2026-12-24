package dev.compressor.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** What the app is doing with a video right now. [fraction] is null when the end is not known. */
data class VideoProgress(val text: String, val fraction: Float? = null)

class Analysis(val video: VideoTrack, val plan: EncoderPlan, val windows: List<Window>, val result: SearchResult)

/**
 * Finds the right quality for a video and encodes it. Samples only ever live in memory, one at a time, so there are no
 * sample files to clean up, even after a crash.
 */
class VideoCodec(private val context: Context) {
    private val scorer = VmafScorer { name -> context.assets.open(name).use { it.readBytes() } }

    /** Tries levels on short samples until the smallest acceptable one is found. */
    fun analyse(
        file: File, s: VideoSettings, checkStop: () -> Unit, onProgress: (VideoProgress) -> Unit, onProbe: (String) -> Unit = {},
    ): Analysis {
        onProgress(VideoProgress("Reading video"))
        val video = VideoTrack.open(file, s)
        val windows = sampleWindows(video.durationUs, s.sampleCount, s.sampleSeconds * 1_000_000L)
        val plan = Encoders.plan(s, video, colors(video))
        val sourceBytes = windows.map { sourceBytes(video, it) }
        val result = QualitySearch(plan.levels, plan.start, s.targetVmaf.toDouble(), 100.0 - s.minSavingPercent).run { level ->
            var vmaf = 0.0
            var bytes = 0L
            windows.forEachIndexed { i, window ->
                onProgress(VideoProgress("Testing ${plan.describe(level)}, sample ${i + 1} of ${windows.size}"))
                val sample = encodeSample(video, plan, level, window, checkStop)
                bytes += sample.packets.sumOf { it.data.size.toLong() }
                vmaf += scorer.score(reader(video, window), sample.reader(), video, checkStop)
            }
            val percent = video.filePercent(bytes * 100.0 / sourceBytes.sum().coerceAtLeast(1))
            Probe(level, vmaf / windows.size, percent).also {
                onProbe("${plan.describe(level)}: VMAF ${it.vmaf.text()}, ${it.percent.text()}% of the size")
            }
        }
        return Analysis(video, plan, windows, result)
    }

    private class EncodedSample : PacketSink {
        val packets = ArrayList<Packet>()
        private var format: MediaFormat? = null
        override fun format(format: MediaFormat) { this.format = format }
        override fun packet(packet: Packet) { packets += packet }
        fun reader() = FrameReader(
            MemoryPackets(format ?: throw IOException("The encoder produced nothing"), packets), Window(Long.MIN_VALUE, Long.MAX_VALUE),
        )
    }

    private fun encodeSample(v: VideoTrack, plan: EncoderPlan, level: Int, w: Window, checkStop: () -> Unit) = EncodedSample().also { out ->
        reader(v, w).use { frames ->
            plan.open(level, out).use { encoder ->
                while (true) {
                    checkStop()
                    encoder.encode(frames.next() ?: break, frames.ptsUs)
                }
                encoder.finish()
            }
        }
    }

    private fun reader(v: VideoTrack, w: Window) = FrameReader(FilePackets(v.file.path, v.index, w.startUs), w)

    private fun VmafScorer.score(ref: FrameReader, dist: FrameReader, v: VideoTrack, checkStop: () -> Unit) =
        ref.use { r -> dist.use { d -> score(r, d, v.width, v.height, checkStop) } }

    private fun colors(v: VideoTrack) = reader(v, Window(Long.MIN_VALUE, Long.MAX_VALUE)).use {
        it.next() ?: throw IOException("No frames")
        MediaFormat(v.format).apply { Encoders.copyColors(it.outputFormat, this) }
    }

    private fun sourceBytes(v: VideoTrack, w: Window): Long {
        val e = MediaExtractor()
        try {
            e.setDataSource(v.file.path)
            e.selectTrack(v.index)
            e.seekTo(w.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var sum = 0L
            // Decode order differs from display order by a few frames, so look a little past the end.
            while (e.sampleTrackIndex >= 0 && (w.endUs == Long.MAX_VALUE || e.sampleTime < w.endUs + 1_000_000)) {
                if (e.sampleTime >= w.startUs && e.sampleTime < w.endUs) sum += e.sampleSize
                e.advance()
            }
            return sum
        } finally {
            e.release()
        }
    }

    /** Encodes the whole video into [target], with the original audio copied untouched. */
    fun encode(a: Analysis, level: Int, target: File, checkStop: () -> Unit, onProgress: (VideoProgress) -> Unit) {
        val v = a.video
        val label = "Encoding at ${a.plan.describe(level)}"
        var frames = 0
        val muxer = MuxerSink(FileOutputStream(target), v)
        muxer.use {
            reader(v, Window(Long.MIN_VALUE, Long.MAX_VALUE)).use { source ->
                a.plan.open(level, muxer).use { encoder ->
                    while (true) {
                        checkStop()
                        encoder.encode(source.next() ?: break, source.ptsUs)
                        if (frames++ % 15 == 0) onProgress(VideoProgress(label, (source.ptsUs.toFloat() / v.durationUs).coerceIn(0f, 1f)))
                    }
                    encoder.finish()
                }
            }
            muxer.finishAudio()
        }
        // The muxer writes the index and closes its stream itself, so flush through a new handle.
        RandomAccessFile(target, "rw").use { it.fd.sync() }
        if (frames == 0 || muxer.videoPackets != frames) {
            throw IOException("Encoder returned ${muxer.videoPackets} of $frames frames")
        }
        if (countPackets(target) != listOf(frames) + muxer.audioPackets) throw IOException("Compressed video is incomplete")
    }

    /** Scores the finished file at the sample positions. Proves it plays, is in sync and looks right. */
    fun check(a: Analysis, output: File, checkStop: () -> Unit, onProgress: (VideoProgress) -> Unit): Double {
        val track = videoTrack(output)
        return a.windows.mapIndexed { i, w ->
            onProgress(VideoProgress("Checking result", i.toFloat() / a.windows.size))
            scorer.score(reader(a.video, w), FrameReader(FilePackets(output.path, track, w.startUs), w), a.video, checkStop)
        }.average()
    }

    /** The middle frame of every sample, before and after, for the comparison view. */
    fun framePairs(a: Analysis, level: Int, checkStop: () -> Unit): Sequence<Pair<Bitmap, Bitmap>> = a.windows.asSequence().map { w ->
        val sample = encodeSample(a.video, a.plan, level, w, checkStop)
        val middle = sample.packets.size / 2
        fun grab(reader: FrameReader) = reader.use { r ->
            repeat(middle) { r.next() }
            toBitmap(r.next() ?: throw IOException("Sample has no frames"), a.video)
        }
        grab(reader(a.video, w)) to grab(sample.reader())
    }

    private fun countPackets(file: File): List<Int> {
        val e = MediaExtractor()
        try {
            e.setDataSource(file.path)
            val counts = IntArray(e.trackCount)
            val order = (0 until e.trackCount).sortedBy { if (e.isVideo(it)) 0 else 1 }
            order.forEach(e::selectTrack)
            while (e.sampleTrackIndex >= 0) { counts[e.sampleTrackIndex]++; e.advance() }
            return order.map { counts[it] }
        } finally {
            e.release()
        }
    }

    private fun videoTrack(file: File): Int {
        val e = MediaExtractor()
        try {
            e.setDataSource(file.path)
            return (0 until e.trackCount).first(e::isVideo)
        } finally {
            e.release()
        }
    }

    private fun toBitmap(image: Image, v: VideoTrack): Bitmap {
        val w = v.width
        val h = v.height
        val i420 = ByteBuffer.allocateDirect(w * h * 3 / 2)
        copyToI420(image, i420, w, h)
        val yuv = ByteArray(i420.capacity()).also { i420.get(it) }
        // Both pictures go through the same BT.709 maths, so any difference between them is real.
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = w * h + (y / 2) * (w / 2) + x / 2
            val l = 1.164f * ((yuv[y * w + x].toInt() and 255) - 16)
            val u = (yuv[c].toInt() and 255) - 128
            val vv = (yuv[c + w * h / 4].toInt() and 255) - 128
            fun b(f: Float) = f.toInt().coerceIn(0, 255)
            pixels[y * w + x] = (255 shl 24) or (b(l + 1.793f * vv) shl 16) or (b(l - 0.213f * u - 0.533f * vv) shl 8) or b(l + 2.112f * u)
        }
        val bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        if (v.rotation == 0) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, w, h, Matrix().apply { postRotate(v.rotation.toFloat()) }, true)
    }
}

private fun MediaExtractor.isVideo(track: Int) = getTrackFormat(track).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")

/** Writes encoded video plus the source's own audio into an MP4, interleaved as they go. */
@OptIn(UnstableApi::class)
private class MuxerSink(file: FileOutputStream, private val video: VideoTrack) : PacketSink, AutoCloseable {
    private val muxer = Mp4Muxer.Builder(file).build()
    private var videoTrack = -1
    private val tracks = HashMap<Int, Int>()
    private val counts = LinkedHashMap<Int, Int>()
    private val audio: MediaExtractor? = if (video.audio.isEmpty()) null else MediaExtractor().apply {
        setDataSource(video.file.path)
        video.audio.forEach(::selectTrack)
    }
    private var buffer = ByteBuffer.allocateDirect(64 * 1024)
    var videoPackets = 0
        private set
    val audioPackets get() = counts.values.toList()

    override fun format(format: MediaFormat) {
        if (videoTrack >= 0) return
        videoTrack = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(format))
        for (i in video.audio) {
            tracks[i] = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(audio!!.getTrackFormat(i)))
            counts[i] = 0
        }
        muxer.addMetadataEntry(Mp4OrientationData(video.rotation))
        parseLocation(video.location)?.let { (lat, lon) -> muxer.addMetadataEntry(Mp4LocationData(lat, lon)) }
        parseDate(video.date)?.let {
            val seconds = Mp4TimestampData.unixTimeToMp4TimeSeconds(it)
            muxer.addMetadataEntry(Mp4TimestampData(seconds, seconds))
        }
        video.captureFps?.let {
            val value = ByteBuffer.allocate(4).putFloat(it).array()
            muxer.addMetadataEntry(MdtaMetadataEntry(MdtaMetadataEntry.KEY_ANDROID_CAPTURE_FPS, value, MdtaMetadataEntry.TYPE_INDICATOR_FLOAT32))
        }
    }

    override fun packet(packet: Packet) {
        if (videoTrack < 0) throw IOException("The encoder sent no format")
        copyAudio(packet.ptsUs)
        val flags = if (packet.key) androidx.media3.common.C.BUFFER_FLAG_KEY_FRAME else 0
        muxer.writeSampleData(videoTrack, ByteBuffer.wrap(packet.data), BufferInfo(packet.ptsUs, packet.data.size, flags))
        videoPackets++
    }

    fun finishAudio() = copyAudio(Long.MAX_VALUE)

    private fun copyAudio(untilUs: Long) {
        val a = audio ?: return
        while (a.sampleTrackIndex >= 0 && a.sampleTime <= untilUs) {
            if (a.sampleSize > buffer.capacity()) buffer = ByteBuffer.allocateDirect(a.sampleSize.toInt() * 2)
            val size = a.readSampleData(buffer, 0)
            if (size < 0) return
            buffer.position(0).limit(size)
            muxer.writeSampleData(
                tracks.getValue(a.sampleTrackIndex), buffer, BufferInfo(a.sampleTime, size, androidx.media3.common.C.BUFFER_FLAG_KEY_FRAME),
            )
            buffer.clear()
            counts[a.sampleTrackIndex] = counts.getValue(a.sampleTrackIndex) + 1
            a.advance()
        }
    }

    override fun close() {
        audio?.release()
        muxer.close()
    }
}

/** ISO 6709, such as "+59.9139+010.7522/". */
internal fun parseLocation(s: String?): kotlin.Pair<Float, Float>? {
    val m = Regex("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?).*").matchEntire(s ?: return null) ?: return null
    val lat = m.groupValues[1].toFloat()
    val lon = m.groupValues[2].toFloat()
    return if (lat in -90f..90f && lon in -180f..180f) lat to lon else null
}

/** The platform reports 1904 when a file has no date. */
internal fun parseDate(s: String?): Long? = runCatching {
    SimpleDateFormat("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s!!)!!.time
}.getOrNull()?.takeIf { it > 0 }
