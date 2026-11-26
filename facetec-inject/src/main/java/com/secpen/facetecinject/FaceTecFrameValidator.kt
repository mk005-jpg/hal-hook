package com.secpen.facetecinject

import android.graphics.BitmapFactory
import android.util.Base64
import de.robv.android.xposed.XposedBridge

/**
 * Strict validation of a list of candidate compressed-base64 frames BEFORE
 * returning them from a hooked FaceTec result accessor. Any failure → caller
 * falls back to the SDK's own (real-camera) result; NEVER return an empty
 * list to the SDK (that's one of the ways FaceTec throws RuntimeException: 0).
 *
 * Checks (ordered cheap→expensive):
 *  1. list not null, not empty, count matches expected
 *  2. each entry is a decodable base64 string
 *  3. decoded bytes start with the JPEG SOI marker (0xFF 0xD8 0xFF)
 *  4. bounds-decode succeeds and dims are within a sane envelope
 *     (prevents gigapixel OOM and 1×1 placeholder garbage)
 *
 * Returns a result enum so the caller can log *why* it fell through.
 */
object FaceTecFrameValidator {

    enum class Result { OK, EMPTY, SIZE_MISMATCH, BAD_BASE64, NOT_JPEG, BAD_DIMS }

    // JPEG Start Of Image marker; every valid JPEG starts with these 3 bytes.
    private val JPEG_SOI = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())

    // Sane dim envelope — covers everything from FaceTec's 640x480 minimum
    // (per their dev docs) up to the Pixel 7a sensor max (4080x3072).
    private const val MIN_DIM = 240
    private const val MAX_DIM = 4096

    fun validate(list: List<String>?, expectedCount: Int): Result {
        if (list == null || list.isEmpty()) return Result.EMPTY
        if (list.size != expectedCount) {
            XposedBridge.log("[facetec-inject] size mismatch: got ${list.size}, expected $expectedCount")
            return Result.SIZE_MISMATCH
        }
        for ((idx, s) in list.withIndex()) {
            if (s.isEmpty()) {
                XposedBridge.log("[facetec-inject] frame $idx empty b64"); return Result.BAD_BASE64
            }
            val bytes = try {
                Base64.decode(s, Base64.DEFAULT)
            } catch (t: Throwable) {
                XposedBridge.log("[facetec-inject] frame $idx b64 decode err: $t")
                return Result.BAD_BASE64
            }
            if (bytes.size < 4 || !startsWith(bytes, JPEG_SOI)) {
                XposedBridge.log("[facetec-inject] frame $idx not JPEG (prefix=${bytes.take(4).map { "%02x".format(it.toInt() and 0xff) }})")
                return Result.NOT_JPEG
            }
            // Cheap bounds-only decode — no pixel buffer alloc.
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth !in MIN_DIM..MAX_DIM || opts.outHeight !in MIN_DIM..MAX_DIM) {
                XposedBridge.log("[facetec-inject] frame $idx dims out of envelope: " +
                    "${opts.outWidth}x${opts.outHeight}")
                return Result.BAD_DIMS
            }
        }
        return Result.OK
    }

    private fun startsWith(buf: ByteArray, prefix: ByteArray): Boolean {
        if (buf.size < prefix.size) return false
        for (i in prefix.indices) if (buf[i] != prefix[i]) return false
        return true
    }
}
