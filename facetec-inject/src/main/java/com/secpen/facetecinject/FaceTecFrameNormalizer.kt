package com.secpen.facetecinject

import android.graphics.Bitmap
import android.graphics.Matrix

/**
 * Describes the shape FaceTec expects from the hooked accessor. Different
 * SDK versions and host-app configurations negotiate different capture dims,
 * so this is a target the caller picks (often matches the KYC app's
 * declared camera preview resolution).
 */
data class FrameTarget(
    val width: Int,
    val height: Int,
    /** Rotation to apply to the source before resize, CW degrees. 0 if unknown. */
    val rotateDeg: Int = 0
) {
    companion object {
        /** Conservative FaceTec default — fits every version of their SDK we
         *  know about. Can be overridden per-host via SharedPreferences. */
        val DEFAULT = FrameTarget(width = 1280, height = 720, rotateDeg = 0)
    }
}

/**
 * Takes an already-decoded Bitmap and produces a NEW Bitmap matching the
 * requested FrameTarget: rotate → scale (letterbox-fit, aspect preserved).
 * Returns null on failure. The INPUT bitmap is left untouched (caller
 * decides whether to recycle it).
 */
object FaceTecFrameNormalizer {

    fun normalize(src: Bitmap, target: FrameTarget): Bitmap? {
        if (target.width <= 0 || target.height <= 0) return null
        if (src.width <= 0 || src.height <= 0 || src.isRecycled) return null

        // 1. Rotate if the target's rotateDeg isn't a no-op.
        val rotated: Bitmap = if (target.rotateDeg % 360 != 0) {
            val m = Matrix().apply { postRotate(target.rotateDeg.toFloat()) }
            try {
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            } catch (t: Throwable) { return null }
        } else src

        // 2. Letterbox-fit onto a target-sized ARGB_8888 canvas with black
        //    bars. Preserves aspect ratio — distorting the ID would fail
        //    FaceTec's internal aspect check. Fill color is black (0,0,0) —
        //    FaceTec's content detector ignores the border area.
        val dst = try {
            Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            if (rotated !== src) rotated.recycle()
            return null
        }
        try {
            val canvas = android.graphics.Canvas(dst)
            canvas.drawColor(android.graphics.Color.BLACK)
            val sw = rotated.width.toFloat(); val sh = rotated.height.toFloat()
            val tw = target.width.toFloat();  val th = target.height.toFloat()
            val scale = minOf(tw / sw, th / sh)
            val dw = sw * scale; val dh = sh * scale
            val left = (tw - dw) / 2f; val top = (th - dh) / 2f
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(rotated, null,
                android.graphics.RectF(left, top, left + dw, top + dh), paint)
        } catch (t: Throwable) {
            dst.recycle()
            if (rotated !== src) rotated.recycle()
            return null
        }
        if (rotated !== src) rotated.recycle()
        return dst
    }
}
