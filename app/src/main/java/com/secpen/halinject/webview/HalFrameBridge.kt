package com.secpen.halinject.webview

import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.File

/**
 * Bridge between the hal-inject slot JPEG (mirrored into the app's
 * external files dir by the daemon via WEBVIEW_FRAME) and the WebView's
 * injected JavaScript. The Kotlin side keeps [FrameStore.latestBase64]
 * fresh on a timer; the JS pulls it over @JavascriptInterface and draws
 * it onto a <canvas> whose captureStream() replaces getUserMedia's
 * output.
 *
 * Everything is designed to be read-only from the JS side — the host
 * KYC page cannot push anything back through this surface.
 */
class HalFrameBridge {

    @JavascriptInterface
    fun hasFrame(): Boolean = FrameStore.latestBase64 != null

    @JavascriptInterface
    fun getLatestFrameBase64(): String = FrameStore.latestBase64 ?: ""

    @JavascriptInterface
    fun getFrameWidth(): Int = FrameStore.width

    @JavascriptInterface
    fun getFrameHeight(): Int = FrameStore.height
}

object FrameStore {
    @Volatile var latestBase64: String? = null
    @Volatile var width: Int = 1280
    @Volatile var height: Int = 720

    /**
     * Load [file] (the daemon's WEBVIEW_FRAME output) into [latestBase64].
     * Idempotent + cheap: skips when the file's size and mtime haven't
     * changed since the last load (avoids re-b64-encoding a 1-2 MB JPEG
     * on every tick when the slot JPEG itself isn't changing).
     */
    @Volatile private var lastLen: Long = -1L
    @Volatile private var lastMtime: Long = -1L

    fun loadFromFile(file: File): Boolean {
        return try {
            if (!file.exists() || file.length() == 0L) return false
            val len = file.length()
            val mtime = file.lastModified()
            if (len == lastLen && mtime == lastMtime && latestBase64 != null) {
                return true   // no change
            }
            val bytes = file.readBytes()
            // JPEG magic check so we don't feed garbage into the JS canvas.
            if (bytes.size < 2 || bytes[0] != 0xFF.toByte() ||
                bytes[1] != 0xD8.toByte()) {
                return false
            }
            latestBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            lastLen = len
            lastMtime = mtime
            true
        } catch (_: Throwable) {
            false
        }
    }
}
