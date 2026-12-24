package dev.compressor

import java.io.FileOutputStream

/** Handles one queued image from start to finish. */
class Processor(private val files: OutputFiles, private val codec: ImageCodec) {
    suspend fun process(item: Item, s: Settings) = files.process(item) { source ->
        val length = source.length()
        val encoded = codec.encode(source, s)
        val size = encoded.bytes.size.toLong()
        if (!s.isSmallEnough(length, size)) throw SkipException(savingText(length, size))
        codec.verify(encoded, s.format)
        files.publish(item, source, s.format.ext, s.replaceOriginal, size) { temp ->
            FileOutputStream(temp).use { it.write(encoded.bytes); it.fd.sync() }
        }
        null
    }
}

fun savingText(before: Long, after: Long) =
    if (after >= before) "Would not get smaller" else "Would only save ${(before - after) * 100 / before}%"
