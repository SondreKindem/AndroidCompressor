package dev.compressor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    @Test fun savingThreshold() {
        val s = Settings(minSavingPercent = 10)
        assertTrue(s.isSmallEnough(1000, 900))
        assertFalse(s.isSmallEnough(1000, 901))
        assertFalse(s.isSmallEnough(1000, 2000))
        val any = Settings(minSavingPercent = 0)
        assertTrue(any.isSmallEnough(1000, 999))
        assertFalse("same size is never worth it", any.isSmallEnough(1000, 1000))
    }

    @Test fun filter() {
        val f = FileFilter(setOf("jpg"), minBytes = 100, maxBytes = 200, pathContains = "Trip")
        assertTrue(f.matches("/a/trip/X.JPG", 100))
        assertFalse(f.matches("/a/trip/x.png", 150))
        assertFalse(f.matches("/a/trip/x.jpg", 99))
        assertFalse(f.matches("/a/trip/x.jpg", 201))
        assertFalse(f.matches("/a/home/x.jpg", 150))
        assertEquals("", extensionOf("/a.b/noext"))
    }

    private fun tiff(order: ByteOrder): ByteArray {
        val b = ByteBuffer.allocate(26).order(order)
        b.put((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray()).putShort(42).putInt(8)
        b.putShort(1).putShort(0x0112).putShort(3).putInt(1).putShort(6).putShort(0).putInt(0)
        return b.array()
    }

    @Test fun orientationIsReset() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val out = ByteBuffer.wrap(Metadata.resetOrientation(tiff(order))).order(order)
            assertEquals(1, out.getShort(18).toInt())
        }
        assertEquals(3, Metadata.resetOrientation(ByteArray(3)).size)
    }

    @Test fun webpMetadataRoundTrip() {
        // Odd payload length, to cover RIFF padding.
        val simple = "RIFF".toByteArray() + byteArrayOf(16, 0, 0, 0) + "WEBPVP8 ".toByteArray() +
            byteArrayOf(3, 0, 0, 0) + byteArrayOf(1, 2, 3, 0)
        val exif = tiff(ByteOrder.LITTLE_ENDIAN) + 7
        val out = Metadata.addToWebp(simple, 640, 480, Metadata(exif, "<x/>".toByteArray()))
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(out.size - 8, b.getInt(4))
        assertEquals("VP8X", String(out, 12, 4))
        assertEquals(0x0C, out[20].toInt())
        assertEquals(639, b.getInt(23) ushr 8)
        val back = Metadata.read(out)
        assertArrayEquals(exif, back.exif)
        assertEquals("<x/>", String(back.xmp!!))
    }

    @Test fun jxlBoxesCoverTheWholeFile() {
        val meta = Metadata(tiff(ByteOrder.BIG_ENDIAN), "<x/>".toByteArray())
        val bare = Metadata.addToJxl(byteArrayOf(0xFF.toByte(), 0x0A, 1, 2, 3), meta)
        assertEquals(listOf("JXL ", "ftyp", "Exif", "xml ", "jxlc"), boxes(bare))
        // Existing container whose last box runs to the end of the file.
        val open = byteArrayOf(0, 0, 0, 12) + "JXL ".toByteArray() + byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A) +
            byteArrayOf(0, 0, 0, 0) + "jxlc".toByteArray() + byteArrayOf(9, 9)
        assertEquals(listOf("JXL ", "jxlc", "Exif", "xml "), boxes(Metadata.addToJxl(open, meta)))
    }

    private fun boxes(d: ByteArray): List<String> {
        val b = ByteBuffer.wrap(d)
        var p = 0
        return buildList {
            while (p < d.size) { add(String(d, p + 4, 4)); p += b.getInt(p) }
            assertEquals(d.size, p)
        }
    }
}
