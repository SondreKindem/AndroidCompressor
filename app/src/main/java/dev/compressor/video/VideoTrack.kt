package dev.compressor.video

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer
import dev.compressor.SkipException
import java.io.File
import java.io.IOException

/** What the compressor needs to know about a source file. */
class VideoTrack(
    val file: File,
    val index: Int,
    val format: MediaFormat,
    val audio: List<Int>,
    val durationUs: Long,
    val fps: Float,
    val rotation: Int,
    /** Video only, estimated from the file size. */
    val bitrate: Long,
    val audioBytes: Long,
    val location: String?,
    val date: String?,
    val captureFps: Float?,
) {
    val mime get() = format.getString(MediaFormat.KEY_MIME)!!
    val width = format.getInteger(MediaFormat.KEY_WIDTH)
    val height = format.getInteger(MediaFormat.KEY_HEIGHT)

    /** Whole-file percentage once the video part shrinks to [videoPercent]. */
    fun filePercent(videoPercent: Double): Double {
        val audioShare = (audioBytes.toDouble() / file.length()).coerceIn(0.0, 0.9)
        return videoPercent * (1 - audioShare) + audioShare * 100
    }

    companion object {
        /** Throws [SkipException] for videos that a re-encode would damage. */
        @OptIn(UnstableApi::class)
        fun open(file: File, s: VideoSettings): VideoTrack {
            val extractor = MediaExtractor()
            try {
                try {
                    extractor.setDataSource(file.path)
                } catch (e: IOException) {
                    throw IOException("Not a readable video", e)
                }
                val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                fun mime(i: Int) = formats[i].getString(MediaFormat.KEY_MIME).orEmpty()
                val videos = formats.indices.filter { mime(it).startsWith("video/") }
                val audio = formats.indices.filter { mime(it).startsWith("audio/") }
                if (videos.isEmpty()) throw IOException("No video track")
                if (videos.size > 1) throw SkipException("Has several video tracks")
                if (formats.indices.any { mime(it).startsWith("text/") || mime(it).contains("subrip") || mime(it).contains("quicktime-text") }) {
                    throw SkipException("Subtitles would be lost")
                }
                audio.find { mime(it) !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES }?.let {
                    throw SkipException("Audio type ${mime(it).removePrefix("audio/")} cannot be kept in MP4")
                }
                val format = formats[videos[0]]
                if (isHighDynamicRange(format)) throw SkipException("HDR or 10-bit video, colours would be lost")
                val sameCodec = mime(videos[0]) == s.encoder.mime
                if (sameCodec && s.skipSameCodec) throw SkipException("Already ${s.encoder.label.substringBefore(' ')}")
                if (format.getInteger(MediaFormat.KEY_WIDTH) % 2 != 0 || format.getInteger(MediaFormat.KEY_HEIGHT) % 2 != 0) {
                    throw SkipException("Odd frame size")
                }
                val duration = format.long(MediaFormat.KEY_DURATION) ?: throw IOException("Unknown duration")
                if (duration <= 0) throw IOException("Empty video")
                val audioBytes = audio.sumOf { (formats[it].int(MediaFormat.KEY_BIT_RATE) ?: 128_000).toLong() * duration / 8_000_000 }

                extractor.selectTrack(videos[0])
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.path)
                    fun meta(key: Int) = retriever.extractMetadata(key)
                    return VideoTrack(
                        file, videos[0], format, audio, duration,
                        fps = measureFps(extractor) ?: format.int(MediaFormat.KEY_FRAME_RATE)?.toFloat() ?: 30f,
                        rotation = format.int(MediaFormat.KEY_ROTATION) ?: 0,
                        bitrate = ((file.length() - audioBytes).coerceAtLeast(1) * 8_000_000.0 / duration).toLong(),
                        audioBytes = audioBytes,
                        location = meta(MediaMetadataRetriever.METADATA_KEY_LOCATION),
                        date = meta(MediaMetadataRetriever.METADATA_KEY_DATE),
                        captureFps = meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull(),
                    )
                } finally {
                    retriever.release()
                }
            } finally {
                extractor.release()
            }
        }

        /** Phones record at uneven rates, so the declared rate is often wrong or missing. */
        private fun measureFps(e: MediaExtractor): Float? {
            var first = Long.MAX_VALUE
            var last = Long.MIN_VALUE
            var n = 0
            while (n < 120 && e.sampleTrackIndex >= 0) {
                first = minOf(first, e.sampleTime)
                last = maxOf(last, e.sampleTime)
                n++
                e.advance()
            }
            return if (n > 1 && last > first) (n - 1) * 1_000_000f / (last - first) else null
        }

        private fun isHighDynamicRange(f: MediaFormat): Boolean {
            val transfer = f.int(MediaFormat.KEY_COLOR_TRANSFER)
            if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) return true
            val profile = f.int(MediaFormat.KEY_PROFILE)
            return when (f.getString(MediaFormat.KEY_MIME)) {
                MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> true
                MediaFormat.MIMETYPE_VIDEO_HEVC -> profile in listOf(
                    CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10, CodecProfileLevel.HEVCProfileMain10HDR10Plus,
                )
                MediaFormat.MIMETYPE_VIDEO_AV1 -> profile != null && profile != CodecProfileLevel.AV1ProfileMain8
                MediaFormat.MIMETYPE_VIDEO_VP9 -> profile != null && profile > CodecProfileLevel.VP9Profile1
                MediaFormat.MIMETYPE_VIDEO_AVC -> profile in listOf(
                    CodecProfileLevel.AVCProfileHigh10, CodecProfileLevel.AVCProfileHigh422, CodecProfileLevel.AVCProfileHigh444,
                )
                else -> false
            }
        }
    }
}

private fun MediaFormat.int(key: String) = if (containsKey(key)) getInteger(key) else null
private fun MediaFormat.long(key: String) = if (containsKey(key)) getLong(key) else null
