package com.secpen.facetecinject

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import de.robv.android.xposed.XposedBridge
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Reads the hal-inject prepared slot JPEGs and exposes them as the list of
 * compressed base64 frames FaceTec expects.
 *
 * Source files, written by the hal-inject daemon on SET_SLOT_IMAGE:
 *   /data/local/tmp/hal_inject/frame_idfront.jpg   (the front of the ID)
 *   /data/local/tmp/hal_inject/frame_idback.jpg    (the back of the ID)
 *
 * The hal-inject daemon chmods them world-readable so the host app (untrusted
 * uid) can `open()` them without root. The LSPosed hook runs INSIDE the host
 * app's own process, so file IO goes through that uid's SELinux context —
 * hal_inject_sepolicy module (ksu_module) allows untrusted_app → shell_data_file
 * dir search + file read, which covers this access.
 *
 * FaceTec's `getBackImagesCompressedBase64()` returns a LIST (normally 3-10
 * frames captured while the user turned the card). We duplicate our single
 * injected JPEG across that count, with per-frame jitter in the base64 output
 * (not the decoded pixels) so exact-byte duplicate detection doesn't trip.
 */
object MediaFeedSource {

    private const val FRONT_PATH = "/data/local/tmp/hal_inject/frame_idfront.jpg"
    private const val BACK_PATH  = "/data/local/tmp/hal_inject/frame_idback.jpg"

    enum class Side { FRONT, BACK }

    /**
     * Build a list of `count` base64-JPEG strings from the slot image for the
     * requested side. Each entry is a valid JPEG at normalized dims so the
     * FaceTec decode pass doesn't choke. Returns null if the source file is
     * missing / unreadable / not a valid image — caller MUST fall back to the
     * original SDK list in that case.
     */
    fun readSlotBase64List(side: Side, count: Int, target: FrameTarget): List<String>? {
        val path = when (side) { Side.FRONT -> FRONT_PATH; Side.BACK -> BACK_PATH }
        val f = File(path)
        if (!f.isFile || f.length() < 100L) {
            XposedBridge.log("[facetec-inject] slot file missing/tiny: $path len=${f.length()}")
            return null
        }
        val srcBytes = try { f.readBytes() } catch (t: Throwable) {
            XposedBridge.log("[facetec-inject] read $path failed: $t"); return null
        }
        val srcBmp = try {
            BitmapFactory.decodeByteArray(srcBytes, 0, srcBytes.size)
        } catch (t: Throwable) {
            XposedBridge.log("[facetec-inject] decode $path failed: $t"); return null
        } ?: run {
            XposedBridge.log("[facetec-inject] decode returned null: $path"); return null
        }
        val normalized = try {
            FaceTecFrameNormalizer.normalize(srcBmp, target)
        } finally {
            if (!srcBmp.isRecycled) srcBmp.recycle()
        }
        if (normalized == null) {
            XposedBridge.log("[facetec-inject] normalize failed for $path"); return null
        }

        // Encode once (base), then emit `count` strings. We jitter each frame
        // by recompressing at a slightly different JPEG quality so bytes
        // differ frame-to-frame while the decoded image is visually identical
        // — defeats the easy exact-duplicate dedupe check.
        val out = ArrayList<String>(count)
        val qBase = 88
        try {
            val n = count.coerceAtLeast(1)
            for (i in 0 until n) {
                val q = (qBase - (i % 5)).coerceIn(80, 92)   // 88,87,86,85,84,88,...
                val baos = ByteArrayOutputStream(normalized.width * normalized.height / 4)
                val ok = normalized.compress(Bitmap.CompressFormat.JPEG, q, baos)
                if (!ok || baos.size() < 100) {
                    XposedBridge.log("[facetec-inject] compress frame $i failed")
                    return null
                }
                out.add(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
            }
        } finally {
            if (!normalized.isRecycled) normalized.recycle()
        }
        return out
    }
}
