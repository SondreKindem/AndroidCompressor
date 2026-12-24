package dev.compressor

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import com.awxkee.jxlcoder.JxlChannelsConfiguration
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlCompressionOption
import com.awxkee.jxlcoder.JxlEffort
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore

class Encoded(val bytes: ByteArray, val width: Int, val height: Int)

/** Turns one image file into compressed bytes. Used unchanged by both real jobs and samples. */
class ImageCodec(context: Context) {
    /** Megabytes that all running encodes may use together, so big photos do not get the app killed. */
    private val budgetMb = ActivityManager.MemoryInfo()
        .also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        .let { (it.totalMem / (1 shl 20) * 35 / 100).toInt().coerceAtLeast(256) }
    private val memory = Semaphore(budgetMb, true)

    /** Blocking. Call from a background thread. */
    fun encode(file: File, s: Settings): Encoded {
        if (file.length() > MAX_FILE_BYTES) throw SkipException("File is over ${MAX_FILE_BYTES shr 20} MB")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) throw IOException("Not a readable image")
        if (s.format == Format.WEBP && maxOf(bounds.outWidth, bounds.outHeight) > WEBP_MAX_SIDE) {
            throw SkipException("Over $WEBP_MAX_SIDE px, too large for WebP")
        }
        val megapixels = bounds.outWidth.toLong() * bounds.outHeight / 1_000_000 + 1
        val bytesPerPixel = if (s.format == Format.JXL) 50 else 12
        val cost = (megapixels * bytesPerPixel).coerceAtMost(budgetMb.toLong()).toInt()
        memory.acquire(cost)
        try {
            return encodeLoaded(file.readBytes(), s)
        } finally {
            memory.release(cost)
        }
    }

    private fun encodeLoaded(data: ByteArray, s: Settings): Encoded {
        if (Metadata.isAnimatedPng(data)) throw SkipException("Animated image")
        if (s.protectSpecial) {
            if (Metadata.isMotionPhoto(data)) throw SkipException("Motion photo, the video would be lost")
            if (Metadata.hasGainMap(data)) throw SkipException(HDR_MESSAGE)
        }
        if (s.repackJpeg && Metadata.isJpeg(data)) return repackJpeg(data)

        val bitmap = decode(data)
        try {
            if (s.protectSpecial && Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap()) {
                throw SkipException(HDR_MESSAGE)
            }
            val meta = if (s.keepMetadata) readMetadata(data) else Metadata(null, null)
            val bytes = when (s.format) {
                Format.WEBP -> Metadata.addToWebp(encodeWebp(bitmap, s), bitmap.width, bitmap.height, meta)
                Format.JXL -> Metadata.addToJxl(encodeJxl(bitmap, s), meta)
            }
            return Encoded(bytes, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodeWebp(bitmap: Bitmap, s: Settings): ByteArray {
        val out = ByteArrayOutputStream(256 * 1024)
        val ok = if (s.lossless) bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 75, out)
        else bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, s.quality, out)
        if (!ok) throw IOException("WebP encoder failed")
        return out.toByteArray()
    }

    private fun encodeJxl(bitmap: Bitmap, s: Settings) = JxlCoder.encode(
        bitmap,
        channelsConfiguration = if (bitmap.hasAlpha()) JxlChannelsConfiguration.RGBA else JxlChannelsConfiguration.RGB,
        compressionOption = if (s.lossless) JxlCompressionOption.LOSSLESS else JxlCompressionOption.LOSSY,
        effort = JxlEffort.entries[(s.effort - 1).coerceIn(JxlEffort.entries.indices)],
        quality = s.quality,
    )

    private fun repackJpeg(data: ByteArray): Encoded {
        val packed = try {
            JxlCoder.Convenience.construct(data)
        } catch (e: Exception) {
            throw SkipException("This JPEG cannot be repacked losslessly")
        }
        // The promise is a bit-exact way back, so prove it for every file.
        if (!JxlCoder.Convenience.reconstructJPEG(packed).contentEquals(data)) {
            throw SkipException("This JPEG cannot be repacked losslessly")
        }
        val size = JxlCoder.getSize(packed) ?: throw IOException("JPEG XL output is unreadable")
        return Encoded(packed, size.width, size.height)
    }

    /** Confirms the output decodes at the right size before anything on disk is touched. */
    fun verify(e: Encoded, format: Format) {
        val decoded = when (format) {
            Format.WEBP -> decode(e.bytes)
            Format.JXL -> JxlCoder.decode(e.bytes)
        }
        val ok = decoded.width == e.width && decoded.height == e.height
        decoded.recycle()
        if (!ok) throw IOException("Compressed file failed verification")
    }

    /** Decodes any input or output file, rotated upright. */
    fun decodeFile(file: File): Bitmap {
        val data = file.readBytes()
        return if (JxlCoder.isJXL(data)) JxlCoder.decode(data) else decode(data)
    }

    private fun decode(data: ByteArray): Bitmap {
        var animated = false
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (info.isAnimated) {
                animated = true
                d.setTargetSize(1, 1)
            }
        }
        if (animated) throw SkipException("Animated image")
        return bitmap
    }

    private fun readMetadata(data: ByteArray): Metadata {
        val m = Metadata.read(data).takeUnless { it.isEmpty } ?: readHeifMetadata(data)
        return Metadata(m.exif?.let(Metadata::resetOrientation), m.xmp)
    }

    private fun readHeifMetadata(data: ByteArray): Metadata {
        if (data.size < 12 || String(data, 4, 4, Charsets.ISO_8859_1) != "ftyp") return Metadata(null, null)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(object : MediaDataSource() {
                override fun getSize() = data.size.toLong()
                override fun close() = Unit
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position >= data.size) return -1
                    val n = minOf(size, data.size - position.toInt())
                    System.arraycopy(data, position.toInt(), buffer, offset, n)
                    return n
                }
            })
            fun range(offsetKey: Int, lengthKey: Int): ByteArray? {
                val at = retriever.extractMetadata(offsetKey)?.toIntOrNull() ?: return null
                val len = retriever.extractMetadata(lengthKey)?.toIntOrNull() ?: return null
                return if (at >= 0 && len > 0 && at + len <= data.size) data.copyOfRange(at, at + len) else null
            }
            return Metadata(
                range(MediaMetadataRetriever.METADATA_KEY_EXIF_OFFSET, MediaMetadataRetriever.METADATA_KEY_EXIF_LENGTH)
                    ?.let(Metadata::stripExifHeader),
                range(MediaMetadataRetriever.METADATA_KEY_XMP_OFFSET, MediaMetadataRetriever.METADATA_KEY_XMP_LENGTH),
            )
        } catch (e: RuntimeException) {
            // Silently dropping dates and GPS from a photo that may get replaced is worse than failing it.
            throw IOException("Could not read metadata", e)
        } finally {
            retriever.release()
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 200L shl 20
        const val WEBP_MAX_SIDE = 16383
        const val HDR_MESSAGE = "HDR photo, the HDR layer would be lost"
    }
}
