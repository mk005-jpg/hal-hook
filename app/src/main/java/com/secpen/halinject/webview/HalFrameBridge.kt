package com.secpen.halinject.webview

import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.io.File

/**
 * Bridge between HAL-injected camera frames and a WebView.
 *
 * The native/root side writes the latest captured frame as a base64 JPEG to
 * [FRAME_FILE]. The WebView polls this bridge and draws the frame onto a
 * canvas, then exposes the canvas as a MediaStream for Jumio/WebRTC.
 */
class HalFrameBridge(private val webView: WebView) {

    @JavascriptInterface
    fun hasFrame(): Boolean = FrameStore.latestBase64 != null

    @JavascriptInterface
    fun getLatestFrameBase64(): String = FrameStore.latestBase64 ?: ""

    @JavascriptInterface
    fun getFrameWidth(): Int = FrameStore.width

    @JavascriptInterface
    fun getFrameHeight(): Int = FrameStore.height

    companion object {
        const val FRAME_FILE = "/sdcard/Android/data/com.secp.halinject/files/hal_frame.b64"

        fun updateFromDisk() {
            try {
                val f = File(FRAME_FILE)
                if (f.exists() && f.length() > 0) {
                    FrameStore.latestBase64 = f.readText().trim()
                }
            } catch (_: Exception) {
            }
        }
    }
}

object FrameStore {
    @Volatile var latestBase64: String? = null
    @Volatile var width: Int = 1280
    @Volatile var height: Int = 720
}
