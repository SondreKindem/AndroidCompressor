package dev.compressor.video

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import dev.compressor.SkipException
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Receives encoder output. [format] comes before the first packet and can configure a decoder or a muxer. */
interface PacketSink {
    fun format(format: MediaFormat)
    fun packet(packet: Packet)
}

interface EncoderSession : Closeable {
    fun encode(image: Image, ptsUs: Long)
    fun finish()
}

/** One encoder set up for one video. [levels] rise with quality, whatever the encoder's own scale does. */
class EncoderPlan(
    val levels: IntRange,
    val start: Int,
    val describe: (Int) -> String,
    val open: (level: Int, sink: PacketSink) -> EncoderSession,
)

object Encoders {
    private fun find(mime: String, width: Int, height: Int, hardwareOnly: Boolean) =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && mime in it.supportedTypes && !(hardwareOnly && !it.isHardwareAccelerated) }
            .filter { info ->
                val caps = info.getCapabilitiesForType(mime)
                caps.videoCapabilities!!.isSizeSupported(width, height) && COLOR_FormatYUV420Flexible in caps.colorFormats
            }
            // Constant quality is what the search wants. Some phones offer it as a separate encoder.
            .maxByOrNull { (if (it.isHardwareAccelerated) 2 else 0) + (if (it.constantQuality(mime)) 1 else 0) }

    private fun MediaCodecInfo.constantQuality(mime: String) =
        getCapabilitiesForType(mime).encoderCapabilities!!.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ)

    val hasAv1Hardware by lazy { find("video/av01", 1280, 720, hardwareOnly = true) != null }
    val hasHevcHardware by lazy { find("video/hevc", 1280, 720, hardwareOnly = true) != null }

    fun plan(s: VideoSettings, v: VideoTrack, colors: MediaFormat): EncoderPlan {
        if (s.encoder == VideoEncoder.AV1) return svtPlan(s, v, colors)
        val mime = s.encoder.mime
        val info = find(mime, v.width, v.height, hardwareOnly = s.encoder == VideoEncoder.AV1_HARDWARE)
            ?: throw SkipException("This phone has no ${s.encoder.label} encoder for ${v.width}x${v.height}")
        val caps = info.getCapabilitiesForType(mime)
        val base = MediaFormat.createVideoFormat(mime, v.width, v.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_FRAME_RATE, v.fps.roundToInt().coerceAtLeast(1))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            copyColors(colors, this)
        }
        if (info.constantQuality(mime)) {
            val range = caps.encoderCapabilities!!.qualityRange
            return EncoderPlan(
                range.lower..range.upper, range.lower + (range.upper - range.lower) * 6 / 10,
                { "quality $it" },
                { level, sink ->
                    DeviceEncoder(info.name, MediaFormat(base).apply {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CQ)
                        setInteger(MediaFormat.KEY_QUALITY, level)
                    }, v.width, v.height, sink)
                },
            )
        }
        // No constant quality: search the bitrate instead, as a percentage of the source.
        val limits = caps.videoCapabilities!!.bitrateRange
        fun bitrate(level: Int) = (v.bitrate * level / 100).coerceIn(limits.lower.toLong(), limits.upper.toLong()).toInt()
        val top = (100 - s.minSavingPercent).coerceAtLeast(5)
        return EncoderPlan(
            4..top, (top / 2).coerceAtLeast(4),
            { "${(bitrate(it) / 1_000_000.0).text()} Mbps" },
            { level, sink ->
                DeviceEncoder(info.name, MediaFormat(base).apply {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate(level))
                }, v.width, v.height, sink)
            },
        )
    }

    private fun svtPlan(s: VideoSettings, v: VideoTrack, colors: MediaFormat) = EncoderPlan(
        0..(WORST_CRF - BEST_CRF), WORST_CRF - 35,
        { "CRF ${WORST_CRF - it}" },
        { level, sink -> SvtEncoder(v, WORST_CRF - level, s.preset, colors, sink) },
    )

    private const val WORST_CRF = 63
    private const val BEST_CRF = 12

    fun copyColors(from: MediaFormat, to: MediaFormat) {
        for (key in listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE)) {
            // 0 means unspecified, and encoders reject it.
            if (from.containsKey(key) && from.getInteger(key) > 0) to.setInteger(key, from.getInteger(key))
        }
    }
}

/** The phone's own encoder through MediaCodec. */
private class DeviceEncoder(
    name: String, format: MediaFormat, private val width: Int, private val height: Int, private val sink: PacketSink,
) : EncoderSession {
    private val mime = format.getString(MediaFormat.KEY_MIME)!!
    private val colors = format
    private val codec = MediaCodec.createByCodecName(name)
    private val info = MediaCodec.BufferInfo()
    private var ended = false

    init {
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw IOException("The phone's video encoder rejected this video", e)
        }
    }

    override fun encode(image: Image, ptsUs: Long) {
        val i = waitForInput()
        val target = codec.getInputImage(i) ?: throw IOException("The video encoder gave no input picture")
        copyImage(image, target, width, height)
        codec.queueInputBuffer(i, 0, codec.getInputBuffer(i)!!.capacity(), ptsUs, 0)
        drain(0)
    }

    private fun waitForInput(): Int {
        val since = System.nanoTime()
        while (true) {
            val i = codec.dequeueInputBuffer(2_000)
            if (i >= 0) return i
            drain(0)
            if (System.nanoTime() - since > STALL_NS) throw IOException("The video encoder stopped responding")
        }
    }

    override fun finish() {
        codec.queueInputBuffer(waitForInput(), 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var since = System.nanoTime()
        while (!ended) {
            if (drain(10_000)) since = System.nanoTime()
            else if (System.nanoTime() - since > STALL_NS) throw IOException("The video encoder stopped responding")
        }
    }

    private fun drain(waitUs: Long): Boolean {
        var any = false
        while (!ended) {
            val i = codec.dequeueOutputBuffer(info, if (any) 0 else waitUs)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) break
            any = true
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = codec.outputFormat
                sink.format(MediaFormat.createVideoFormat(mime, width, height).apply {
                    out.getByteBuffer("csd-0")?.let { setByteBuffer("csd-0", it) }
                    Encoders.copyColors(colors, this)
                })
            } else if (i >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = ByteArray(info.size)
                    codec.getOutputBuffer(i)!!.apply { position(info.offset); get(data) }
                    sink.packet(Packet(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0))
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                codec.releaseOutputBuffer(i, false)
            }
        }
        return any
    }

    override fun close() = codec.release()
}

/** SVT-AV1 in software. Slower than a chip, but far better compression and a true CRF. */
private class SvtEncoder(
    private val video: VideoTrack, crf: Int, preset: Int, colors: MediaFormat, private val sink: PacketSink,
) : EncoderSession {
    private val frame = ByteBuffer.allocateDirect(video.width * video.height * 3 / 2)
    private val times = ArrayList<Long>()
    private val info = LongArray(3)
    private var handle: Long

    init {
        val fps = video.fps.coerceIn(1f, 240f)
        // More parallelism costs memory, which 4K frames already use a lot of.
        val parallelism = if (video.width.toLong() * video.height > 2560 * 1440) 3 else 4
        fun color(key: String) = if (colors.containsKey(key)) colors.getInteger(key) else 0
        val standard = color(MediaFormat.KEY_COLOR_STANDARD)
        // Android constants to the ISO 23091-2 codes used inside the stream. 2 means unspecified.
        val primaries = when (standard) {
            MediaFormat.COLOR_STANDARD_BT709 -> 1
            MediaFormat.COLOR_STANDARD_BT601_PAL -> 5
            MediaFormat.COLOR_STANDARD_BT601_NTSC -> 6
            MediaFormat.COLOR_STANDARD_BT2020 -> 9
            else -> 2
        }
        val transfer = when (color(MediaFormat.KEY_COLOR_TRANSFER)) {
            MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> if (primaries == 1) 1 else 6
            MediaFormat.COLOR_TRANSFER_LINEAR -> 8
            else -> 2
        }
        handle = Native.svtOpen(
            video.width, video.height, (fps * 1000).roundToInt(), crf, preset, (fps * 10).roundToInt().coerceAtMost(300),
            parallelism, primaries, transfer, primaries,
            color(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL,
        )
        try {
            sink.format(MediaFormat.createVideoFormat("video/av01", video.width, video.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(av1Config(Native.svtHeader(handle))))
                Encoders.copyColors(colors, this)
            })
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun encode(image: Image, ptsUs: Long) {
        copyToI420(image, frame, video.width, video.height)
        Native.svtSend(handle, frame, times.size.toLong())
        times += ptsUs
        receive(false)
    }

    override fun finish() {
        Native.svtSend(handle, null, 0)
        receive(true)
    }

    private fun receive(finishing: Boolean) {
        while (true) {
            val data = Native.svtReceive(handle, finishing, info) ?: return
            if (data.isNotEmpty()) sink.packet(Packet(data, times[info[0].toInt()], info[1] == 1L))
            if (info[2] == 1L) return
        }
    }

    override fun close() {
        if (handle != 0L) Native.svtClose(handle)
        handle = 0
    }
}

/** Builds the av1C record that MP4 files and decoders want in front of the sequence header. */
internal fun av1Config(header: ByteArray): ByteArray {
    // OBU header (1 byte), then its size as LEB128.
    var at = 1
    while (header[at].toInt() and 0x80 != 0) at++
    at++
    var bit = at * 8
    fun bits(n: Int): Int {
        var v = 0
        repeat(n) { v = (v shl 1) or ((header[bit / 8].toInt() shr (7 - bit % 8)) and 1); bit++ }
        return v
    }
    val profile = bits(3)
    bits(1) // still_picture
    val level: Int
    var tier = 0
    if (bits(1) == 1) {
        level = bits(5)
    } else {
        if (bits(1) == 1) throw IOException("Unexpected AV1 header") // timing info, which SVT-AV1 leaves out
        bits(1) // initial_display_delay_present
        bits(5) // operating points minus one
        bits(12) // operating point idc
        level = bits(5)
        if (level > 7) tier = bits(1)
    }
    // 8-bit 4:2:0, chroma position unknown, no display delay.
    val record = byteArrayOf(0x81.toByte(), ((profile shl 5) or level).toByte(), ((tier shl 7) or 0x0C).toByte(), 0)
    return record + header
}
