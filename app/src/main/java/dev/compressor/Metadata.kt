package dev.compressor

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Raw EXIF (a TIFF structure) and XMP packets, copied byte for byte between containers. */
class Metadata(val exif: ByteArray?, val xmp: ByteArray?) {
    val isEmpty get() = exif == null && xmp == null

    companion object {
        private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)

        /** Reads JPEG, PNG and WebP. HEIF and AVIF need the platform parser, see [ImageCodec]. */
        fun read(data: ByteArray): Metadata = when {
            isJpeg(data) -> readJpeg(data)
            isPng(data) -> Metadata(pngChunks(data).find { it.type == "eXIf" }?.bytes(data)?.let(::stripExifHeader), null)
            isWebp(data) -> riffChunks(data).let { chunks ->
                Metadata(
                    chunks.find { it.type == "EXIF" }?.bytes(data)?.let(::stripExifHeader),
                    chunks.find { it.type == "XMP " }?.bytes(data),
                )
            }
            else -> Metadata(null, null)
        }

        fun stripExifHeader(b: ByteArray) =
            if (b.startsWith(EXIF_HEADER)) b.copyOfRange(EXIF_HEADER.size, b.size) else b

        private fun readJpeg(d: ByteArray): Metadata {
            var exif: ByteArray? = null
            var xmp: ByteArray? = null
            var p = 2
            while (p + 4 <= d.size && d.u8(p) == 0xFF) {
                val marker = d.u8(p + 1)
                if (marker == 0xFF) { p++; continue }
                if (marker == 0xDA || marker == 0xD9) break
                val len = (d.u8(p + 2) shl 8) or d.u8(p + 3)
                val end = p + 2 + len
                if (len < 2 || end > d.size) break
                if (marker == 0xE1) {
                    if (exif == null && d.startsWith(EXIF_HEADER, p + 4)) {
                        exif = d.copyOfRange(p + 4 + EXIF_HEADER.size, end)
                    } else if (xmp == null && d.startsWith(XMP_HEADER, p + 4)) {
                        xmp = d.copyOfRange(p + 4 + XMP_HEADER.size, end)
                    }
                }
                p = end
            }
            return Metadata(exif, xmp)
        }

        fun isJpeg(d: ByteArray) = d.size > 3 && d.u8(0) == 0xFF && d.u8(1) == 0xD8
        fun isPng(d: ByteArray) = d.size > 8 && d.u8(0) == 0x89 && d.ascii(1, 3) == "PNG"
        fun isWebp(d: ByteArray) = d.size > 12 && d.ascii(0, 4) == "RIFF" && d.ascii(8, 4) == "WEBP"

        /** APNG is announced by an acTL chunk ahead of the pixel data. The platform decoder ignores it. */
        fun isAnimatedPng(d: ByteArray) =
            isPng(d) && pngChunks(d).takeWhile { it.type != "IDAT" }.any { it.type == "acTL" }

        private val SPECIAL = listOf(
            "MotionPhoto=\"1\"", "MotionPhoto>1<", "MicroVideo=\"1\"", "MotionPhoto_Data",
        ).map { it.toByteArray() }
        private val HDR = listOf("hdrgm:Version", "urn:iso:std:iso:ts:21496").map { it.toByteArray() }

        fun isMotionPhoto(d: ByteArray) = SPECIAL.any { d.contains(it) }
        fun hasGainMap(d: ByteArray) = HDR.any { d.contains(it) }

        /** The decoder bakes rotation into the pixels, so the tag must not rotate them again. */
        fun resetOrientation(exif: ByteArray): ByteArray {
            val out = exif.copyOf()
            if (out.size < 14) return out
            val b = ByteBuffer.wrap(out)
            when (out.ascii(0, 2)) {
                "II" -> b.order(ByteOrder.LITTLE_ENDIAN)
                "MM" -> b.order(ByteOrder.BIG_ENDIAN)
                else -> return out
            }
            val ifd = b.getInt(4)
            if (ifd < 8 || ifd > out.size - 2) return out
            val count = b.getShort(ifd).toInt() and 0xFFFF
            for (i in 0 until count) {
                val e = ifd + 2 + i * 12
                if (e + 12 > out.size) break
                if ((b.getShort(e).toInt() and 0xFFFF) == 0x0112) b.putShort(e + 8, 1)
            }
            return out
        }

        /** Adds metadata to an encoder's WebP output, upgrading it to the extended layout if needed. */
        fun addToWebp(webp: ByteArray, width: Int, height: Int, m: Metadata): ByteArray {
            if (m.isEmpty) return webp
            val chunks = riffChunks(webp).filter { it.type != "EXIF" && it.type != "XMP " }
            val vp8x = chunks.find { it.type == "VP8X" }?.bytes(webp) ?: ByteArray(10).also { h ->
                val vp8l = chunks.find { it.type == "VP8L" }
                // VP8L keeps its alpha hint in bit 28 after the one-byte signature.
                val alpha = chunks.any { it.type == "ALPH" } ||
                    (vp8l != null && webp.u8(vp8l.start + 4) and 0x10 != 0)
                if (alpha) h[0] = 0x10
                putU24(h, 4, width - 1)
                putU24(h, 7, height - 1)
            }
            if (m.exif != null) vp8x[0] = (vp8x[0].toInt() or 0x08).toByte()
            if (m.xmp != null) vp8x[0] = (vp8x[0].toInt() or 0x04).toByte()

            val body = ByteArrayOutputStream(webp.size + 64 + (m.exif?.size ?: 0) + (m.xmp?.size ?: 0))
            fun chunk(type: String, src: ByteArray, from: Int = 0, len: Int = src.size) {
                body.write(type.toByteArray())
                body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(len).array())
                body.write(src, from, len)
                if (len and 1 == 1) body.write(0)
            }
            chunk("VP8X", vp8x)
            chunks.filter { it.type != "VP8X" }.forEach { chunk(it.type, webp, it.start, it.length) }
            m.exif?.let { chunk("EXIF", it) }
            m.xmp?.let { chunk("XMP ", it) }

            val out = ByteBuffer.allocate(12 + body.size()).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray()).putInt(4 + body.size()).put("WEBP".toByteArray()).put(body.toByteArray())
            return out.array()
        }

        /** Adds metadata boxes to a JPEG XL file, wrapping a bare codestream in the container format. */
        fun addToJxl(jxl: ByteArray, m: Metadata): ByteArray {
            if (m.isEmpty) return jxl
            val out = ByteArrayOutputStream(jxl.size + 64 + (m.exif?.size ?: 0) + (m.xmp?.size ?: 0))
            fun header(type: String, payload: Int) {
                out.write(ByteBuffer.allocate(4).putInt(payload + 8).array())
                out.write(type.toByteArray())
            }
            fun metadataBoxes() {
                m.exif?.let { header("Exif", it.size + 4); out.write(ByteArray(4)); out.write(it) }
                m.xmp?.let { header("xml ", it.size); out.write(it) }
            }
            if (jxl.u8(0) == 0xFF && jxl.u8(1) == 0x0A) {
                out.write(byteArrayOf(0, 0, 0, 12, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87.toByte(), 0x0A))
                header("ftyp", 12)
                out.write("jxl \u0000\u0000\u0000\u0000jxl ".toByteArray(Charsets.ISO_8859_1))
                metadataBoxes()
                header("jxlc", jxl.size)
                out.write(jxl)
                return out.toByteArray()
            }
            // Already a container. Its last box may use size 0 ("until end of file"), so give it a real size.
            val copy = jxl.copyOf()
            val b = ByteBuffer.wrap(copy)
            var p = 0
            while (p + 8 <= copy.size) {
                val size = b.getInt(p).toLong() and 0xFFFFFFFFL
                if (size == 0L) { b.putInt(p, copy.size - p); break }
                val step = if (size == 1L && p + 16 <= copy.size) b.getLong(p + 8) else size
                if (step < 8 || step > copy.size - p) break
                p += step.toInt()
            }
            out.write(copy)
            metadataBoxes()
            return out.toByteArray()
        }

        private class Chunk(val type: String, val start: Int, val length: Int) {
            fun bytes(d: ByteArray) = d.copyOfRange(start, start + length)
        }

        private fun pngChunks(d: ByteArray): Sequence<Chunk> = sequence {
            val b = ByteBuffer.wrap(d)
            var p = 8
            while (p + 12 <= d.size) {
                val len = b.getInt(p)
                if (len < 0 || len > d.size - p - 12) break
                yield(Chunk(d.ascii(p + 4, 4), p + 8, len))
                p += 12 + len
            }
        }

        private fun riffChunks(d: ByteArray): List<Chunk> = buildList {
            val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
            var p = 12
            while (p + 8 <= d.size) {
                val len = b.getInt(p + 4)
                if (len < 0 || len > d.size - p - 8) break
                add(Chunk(d.ascii(p, 4), p + 8, len))
                p += 8 + len + (len and 1)
            }
        }

        private fun putU24(b: ByteArray, at: Int, v: Int) {
            b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte(); b[at + 2] = (v shr 16).toByte()
        }
    }
}

private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
private fun ByteArray.ascii(at: Int, len: Int) = String(this, at, len, Charsets.ISO_8859_1)

private fun ByteArray.startsWith(p: ByteArray, at: Int = 0): Boolean {
    if (at + p.size > size) return false
    for (i in p.indices) if (this[at + i] != p[i]) return false
    return true
}

private fun ByteArray.contains(needle: ByteArray): Boolean {
    val first = needle[0]
    for (i in 0..size - needle.size) if (this[i] == first && startsWith(needle, i)) return true
    return false
}
