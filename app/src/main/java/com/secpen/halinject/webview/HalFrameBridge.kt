package com.secpen.halinject.webview

import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridge between the hal-inject slot JPEG (mirrored into the app's
 * external files dir by the daemon via WEBVIEW_FRAME) and the WebView's
 * injected JavaScript.
 *
 * Addresses confirmed-finding #14: @JavascriptInterface attaches to EVERY
 * frame/origin in the WebView, so a third-party iframe, ad SDK or XSS
 * inside the KYC page could call getLatestFrameBase64() directly and
 * exfiltrate the ID/selfie JPEG. Mitigation: every method requires a
 * per-page nonce. The Activity rotates the nonce on every onPageStarted
 * and bakes it into the shim JS BEFORE the page's own scripts run. Code
 * running later in cross-origin iframes never sees the nonce and gets
 * an empty string / false.
 *
 * All methods are read-only; the bridge cannot be used to push data
 * back into the app.
 */
class HalFrameBridge {
    private val nonce = AtomicReference<String>("")

    /** Rotate the nonce; call from Activity.onPageStarted. */
    fun rotateNonce(): String {
        val buf = ByteArray(16)
        SecureRandom().nextBytes(buf)
        val n = Base64.encodeToString(buf, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        nonce.set(n)
        return n
    }

    private fun ok(n: String?): Boolean =
        n != null && n.isNotEmpty() && n == nonce.get()

    @JavascriptInterface
    fun hasFrame(n: String?): Boolean =
        ok(n) && FrameStore.latestBase64 != null

    @JavascriptInterface
    fun getLatestFrameBase64(n: String?): String =
        if (ok(n)) (FrameStore.latestBase64 ?: "") else ""

    @JavascriptInterface
    fun getFrameWidth(n: String?): Int =
        if (ok(n)) FrameStore.width else 0

    @JavascriptInterface
    fun getFrameHeight(n: String?): Int =
        if (ok(n)) FrameStore.height else 0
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
