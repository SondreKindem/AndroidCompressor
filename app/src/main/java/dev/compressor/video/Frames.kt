package dev.compressor.video

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

class Packet(val data: ByteArray, val ptsUs: Long, val key: Boolean)

/** Compressed video in decode order, from a file or from a sample held in memory. */
interface PacketSource : Closeable {
    val format: MediaFormat
    /** Fills [into] and returns its size, or -1 at the end. */
    fun read(into: ByteBuffer): Int
    val ptsUs: Long
    fun advance()
}

class FilePackets(path: String, private val track: Int, fromUs: Long) : PacketSource {
    private val extractor = MediaExtractor().apply { setDataSource(path); selectTrack(track) }
    override val format: MediaFormat = extractor.getTrackFormat(track)
    init { if (fromUs > 0) extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
    override val ptsUs get() = extractor.sampleTime
    override fun read(into: ByteBuffer) = extractor.readSampleData(into, 0)
    override fun advance() { extractor.advance() }
    override fun close() = extractor.release()
}

class MemoryPackets(override val format: MediaFormat, private val packets: List<Packet>) : PacketSource {
    private var next = 0
    override val ptsUs get() = packets[next].ptsUs
    override fun read(into: ByteBuffer): Int {
        val p = packets.getOrNull(next) ?: return -1
        into.clear()
        into.put(p.data)
        return p.data.size
    }
    override fun advance() { next++ }
    override fun close() = Unit
}

/** Decodes the frames whose timestamps fall inside [window], in display order. */
class FrameReader(private val source: PacketSource, private val window: Window) : Closeable {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var held = -1
    private var inputDone = false
    private var outputDone = false
    var ptsUs = 0L
        private set
    /** The decoder's own description, which carries the real colour details. */
    var outputFormat: MediaFormat = source.format
        private set

    init {
        val format = MediaFormat(source.format)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatYUV420Flexible)
        val created = try {
            MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        } catch (e: Exception) {
            source.close()
            throw IOException("This phone cannot decode ${format.getString(MediaFormat.KEY_MIME)}", e)
        }
        try {
            created.configure(format, null, null, 0)
            created.start()
        } catch (e: Exception) {
            created.release()
            source.close()
            throw IOException("This phone cannot decode this video", e)
        }
        codec = created
    }

    /** The image is only valid until the next call. */
    fun next(): Image? {
        release()
        var idleSince = System.nanoTime()
        while (!outputDone) {
            if (feed()) idleSince = System.nanoTime()
            when (val i = codec.dequeueOutputBuffer(info, 5_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER ->
                    if (System.nanoTime() - idleSince > STALL_NS) throw IOException("The video decoder stopped responding")
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = codec.outputFormat
                else -> if (i >= 0) {
                    idleSince = System.nanoTime()
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (info.size > 0 && info.presentationTimeUs >= window.endUs) outputDone = true
                    else if (info.size > 0 && info.presentationTimeUs >= window.startUs) {
                        held = i
                        ptsUs = info.presentationTimeUs
                        val image = codec.getOutputImage(i) ?: throw IOException("The video decoder gave no picture")
                        if (image.format != ImageFormat.YUV_420_888) throw IOException("Unsupported pixel format ${image.format}")
                        return image
                    }
                    codec.releaseOutputBuffer(i, false)
                }
            }
        }
        return null
    }

    private fun feed(): Boolean {
        if (inputDone) return false
        val i = codec.dequeueInputBuffer(0)
        if (i < 0) return false
        val size = source.read(codec.getInputBuffer(i)!!)
        if (size < 0) {
            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
        } else {
            codec.queueInputBuffer(i, 0, size, source.ptsUs, 0)
            source.advance()
        }
        return true
    }

    private fun release() {
        if (held >= 0) codec.releaseOutputBuffer(held, false)
        held = -1
    }

    override fun close() {
        codec.release()
        source.close()
    }
}

/** Copies the visible part of a frame. Both sides may pad rows or interleave colour in their own way. */
fun copyImage(from: Image, to: Image, width: Int, height: Int) {
    for (i in 0..2) {
        val s = from.planes[i]
        val d = to.planes[i]
        val shift = if (i == 0) 0 else 1
        Native.copyPlane(
            s.buffer, offset(from, i), s.rowStride, s.pixelStride,
            d.buffer, offset(to, i), d.rowStride, d.pixelStride, width shr shift, height shr shift,
        )
    }
}

fun copyToI420(from: Image, to: ByteBuffer, width: Int, height: Int) {
    var at = 0
    for (i in 0..2) {
        val s = from.planes[i]
        val w = if (i == 0) width else width / 2
        val h = if (i == 0) height else height / 2
        Native.copyPlane(s.buffer, offset(from, i), s.rowStride, s.pixelStride, to, at, w, 1, w, h)
        at += w * h
    }
}

/** Where the crop rectangle starts inside a plane. */
fun offset(image: Image, plane: Int): Int {
    val p = image.planes[plane]
    val shift = if (plane == 0) 0 else 1
    return (image.cropRect.top shr shift) * p.rowStride + (image.cropRect.left shr shift) * p.pixelStride
}

/** Scores how close [distorted] looks to [reference], 0 to 100. */
class VmafScorer(private val loadModel: (String) -> ByteArray) {
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    fun score(reference: FrameReader, distorted: FrameReader, width: Int, height: Int, checkStop: () -> Unit): Double {
        val long = maxOf(width, height)
        val short = minOf(width, height)
        // Same rules as ab-av1: 4K gets its own model, and small videos are judged at full-screen size.
        val uhd = long > 2560 || short > 1440
        val scale = if (long < 1728 && short < 972) minOf(1920.0 / long, 1080.0 / short) else 1.0
        val model = loadModel(if (uhd) "vmaf/vmaf_4k_v0.6.1.json" else "vmaf/vmaf_v0.6.1.json")
        val handle = Native.vmafOpen(model, width, height, (width * scale).toInt(), (height * scale).toInt(), threads)
        try {
            var r = reference.next()
            var d = distorted.next()
            var matched = 0
            var unmatched = 0
            while (r != null && d != null) {
                checkStop()
                val gap = reference.ptsUs - distorted.ptsUs
                if (abs(gap) <= SAME_FRAME_US) {
                    Native.vmafPush(
                        handle, r.planes[0].buffer, offset(r, 0), r.planes[0].rowStride,
                        d.planes[0].buffer, offset(d, 0), d.planes[0].rowStride,
                    )
                    matched++
                    r = reference.next()
                    d = distorted.next()
                } else {
                    // Rounded timestamps can push one frame across a window edge. More means the timing is wrong.
                    if (++unmatched > 2) throw IOException("Compressed frames do not line up with the original")
                    if (gap < 0) r = reference.next() else d = distorted.next()
                }
            }
            var left = unmatched
            while (r != null) { left++; r = reference.next() }
            while (d != null) { left++; d = distorted.next() }
            if (matched == 0 || left > 2) throw IOException("Compressed video is missing frames")
            return Native.vmafScore(handle)
        } finally {
            Native.vmafClose(handle)
        }
    }

    private companion object { const val SAME_FRAME_US = 2_000L }
}

const val STALL_NS = 15_000_000_000L
