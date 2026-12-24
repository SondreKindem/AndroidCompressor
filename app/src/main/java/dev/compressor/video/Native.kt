package dev.compressor.video

import java.nio.ByteBuffer

/** SVT-AV1 and libvmaf. See videotools.cpp. Handles must be closed and used from one thread at a time. */
object Native {
    /** False on 32-bit phones, where neither library is usable. */
    val available = runCatching { System.loadLibrary("videotools") }.isSuccess

    external fun copyPlane(
        src: ByteBuffer, srcOffset: Int, srcRow: Int, srcPixel: Int,
        dst: ByteBuffer, dstOffset: Int, dstRow: Int, dstPixel: Int, width: Int, height: Int,
    )

    external fun svtOpen(
        width: Int, height: Int, fpsMilli: Int, crf: Int, preset: Int, keyInterval: Int, parallelism: Int,
        primaries: Int, transfer: Int, matrix: Int, fullRange: Boolean,
    ): Long
    external fun svtHeader(handle: Long): ByteArray
    external fun svtSend(handle: Long, i420: ByteBuffer?, index: Long)
    external fun svtReceive(handle: Long, finishing: Boolean, info: LongArray): ByteArray?
    external fun svtClose(handle: Long)

    external fun vmafOpen(model: ByteArray, width: Int, height: Int, outWidth: Int, outHeight: Int, threads: Int): Long
    external fun vmafPush(
        handle: Long, ref: ByteBuffer, refOffset: Int, refRow: Int, dist: ByteBuffer, distOffset: Int, distRow: Int,
    )
    external fun vmafScore(handle: Long): Double
    external fun vmafClose(handle: Long)
}
