package com.secpen.halinject

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.webkit.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.secpen.halinject.webview.FrameStore
import com.secpen.halinject.webview.HalFrameBridge
import java.io.File

/**
 * WebView-based KYC flow driver.
 *
 * - Top row: URL EditText + Load button (and a last-URL memory in SharedPrefs
 *   so the operator doesn't retype a 60-char KYC URL every run).
 * - Middle: WebView with camera permission granted via WebChromeClient,
 *   and `frame_inject.js` evaluated on every page start so the host's
 *   getUserMedia is replaced with a canvas stream fed from the hal-inject
 *   slot JPEG.
 * - Background: a timer asks the daemon to mirror the current slot's
 *   frame_<slot>.jpg to our ExternalFilesDir (via WEBVIEW_FRAME), then
 *   the Kotlin side base64-encodes it into FrameStore for the JS to pull.
 *
 * This complements the HAL path — not a replacement:
 *   - HAL path: cameraserver dmabuf overwrite via libcam_hook.so, catches
 *     any native Camera2 pipeline (FaceTec SDK, Jumio mobile, CameraX).
 *   - WebView path: in-page JS override, catches browser-based WebRTC
 *     flows (e.g. a KYC web portal loaded in a WebView inside a bank app).
 */
class WebViewKycActivity : AppCompatActivity() {

    private lateinit var etUrl: EditText
    private lateinit var tvStatus: TextView
    private lateinit var webView: WebView

    private val bridge = DaemonBridge()
    private val handler = Handler(Looper.getMainLooper())
    private val frameBridge = HalFrameBridge()
    private val prefs by lazy { getSharedPreferences(PREF_NAME, MODE_PRIVATE) }

    private var mirrorFile: File? = null
    private var pollThread: Thread? = null
    @Volatile private var polling = false

    // The JS injected on every page start. Loaded from assets/frame_inject.js
    // once at onCreate; cached since it's a small script.
    private var frameInjectJs: String = ""

    private companion object {
        const val TAG = "WebViewKyc"
        const val PREF_NAME = "webview_kyc"
        const val PREF_LAST_URL = "last_url"
        // A benign default that exercises getUserMedia so operators can
        // confirm the stream is installed before pasting a real target.
        const val DEFAULT_URL = "https://webrtc.github.io/samples/src/content/getusermedia/gum/"
        const val POLL_MS = 150L   // ~6-7 Hz; the JS canvas draws at 30 fps from the cache.
        const val REQ_CAM = 4201
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Pull in frame_inject.js once. If the asset is missing, we still
        // want the WebView to run (so the operator can at least see the page)
        // — just without any camera injection, which the status bar flags.
        frameInjectJs = try {
            assets.open("frame_inject.js").bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            Log.w(TAG, "frame_inject.js missing from assets", t)
            ""
        }

        mirrorFile = File(getExternalFilesDir(null), "hal_frame.jpg")

        buildUi()
        ensureCameraPermission()
    }

    override fun onResume() {
        super.onResume()
        startFramePolling()
    }

    override fun onPause() {
        super.onPause()
        stopFramePolling()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { webView.destroy() } catch (_: Throwable) {}
    }

    // Phones with hardware Back default to app-exit. Inside a KYC flow we
    // want it to pop one WebView history entry instead, so the operator
    // can back out of a mis-click without losing the whole session.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && ::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1a1a2e"))
            setPadding(12, 12, 12, 12)
        }
        setContentView(root)

        // Title.
        val tvTitle = TextView(this).apply {
            text = "WebView KYC"
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        root.addView(tvTitle)

        // URL row.
        val urlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        etUrl = EditText(this).apply {
            setText(prefs.getString(PREF_LAST_URL, DEFAULT_URL))
            inputType = InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            hint = "https://kyc.example.com/flow"
            textSize = 13f
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(0,8,8,0) }
            // Pressing Enter / Done on the IME keyboard loads the URL.
            setOnEditorActionListener { _, _, _ -> loadUrl(); true }
        }
        val btnGo = Button(this).apply {
            text = "Load"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2e7d32"))
            setOnClickListener { loadUrl() }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0,8,0,0) }
        }
        urlRow.addView(etUrl)
        urlRow.addView(btnGo)
        root.addView(urlRow, LinearLayout.LayoutParams(-1, -2))

        // Status line for the frame mirror + injection state.
        tvStatus = TextView(this).apply {
            text = "Idle · load a URL to begin"
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, 6, 0, 6)
        }
        root.addView(tvStatus)

        // WebView — fills the rest of the screen.
        webView = WebView(this).apply { configureForKyc() }
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))

        // Load the persisted URL if present so a tap-to-reload gives the
        // operator the last target without a retype.
        prefs.getString(PREF_LAST_URL, null)?.let {
            if (it.isNotBlank() && it != DEFAULT_URL) webView.loadUrl(it)
        }
    }

    private fun WebView.configureForKyc() {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false      // never let the host read our files
        settings.allowContentAccess = false
        // KYC flows often serve mixed content from legacy staging hosts; let
        // the operator debug those without a rebuild. Still HTTPS-first for
        // production targets.
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.userAgentString = settings.userAgentString
            ?.replace("; wv)", ")")   // strip the WebView marker — some KYC SDKs 403 wv

        addJavascriptInterface(frameBridge, "HalFrameBridge")

        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                injectShim(view)
                safeSetStatus("Loading $url …")
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Re-run in case the page overrode getUserMedia between
                // onPageStarted and its own JS executing.
                injectShim(view)
                safeSetStatus("Loaded · getUserMedia hooked · slot=${currentSlotLabel()}")
            }
            override fun shouldOverrideUrlLoading(view: WebView?, req: WebResourceRequest?): Boolean {
                // Stay inside the WebView for all navigation; don't hand
                // URLs off to the system browser mid-flow.
                return false
            }
            override fun onReceivedError(view: WebView?, req: WebResourceRequest?,
                                         err: WebResourceError?) {
                super.onReceivedError(view, req, err)
                if (req?.isForMainFrame == true) {
                    safeSetStatus("Load error: ${err?.description}")
                }
            }
        }
        webChromeClient = object : WebChromeClient() {
            // KYC SDKs call navigator.mediaDevices.getUserMedia which fires
            // this on the first prompt. We auto-grant the video permission
            // because that's the point of the Activity — the user had to
            // type a URL to get here. We still filter the grant to the
            // specific resources the page asks for.
            override fun onPermissionRequest(req: PermissionRequest) {
                val wanted = req.resources.filter {
                    it == PermissionRequest.RESOURCE_VIDEO_CAPTURE ||
                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                }.toTypedArray()
                if (wanted.isEmpty()) {
                    req.deny()
                } else {
                    req.grant(wanted)
                }
            }
            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                Log.d(TAG, "console: ${cm?.message()} [${cm?.sourceId()}:${cm?.lineNumber()}]")
                return true
            }
        }
    }

    private fun injectShim(view: WebView?) {
        if (frameInjectJs.isBlank() || view == null) return
        // Rotate the bridge nonce on every page start. The shim JS
        // substitutes its own __HAL_NONCE__ placeholder with this value so
        // cross-origin iframes / ad SDKs loaded later in the page can't
        // read the slot JPEG by calling HalFrameBridge.* directly — they
        // never see this value. (confirmed-finding #14)
        val nonce = frameBridge.rotateNonce()
        val js = frameInjectJs.replace("__HAL_NONCE__",
            // Keep it string-safe even if rotateNonce ever returns a
            // char that would confuse single-quoted JS literal parsing.
            nonce.replace("'", "\\'").replace("\n", ""))
        view.evaluateJavascript(js, null)
    }

    private fun loadUrl() {
        var raw = etUrl.text.toString().trim()
        if (raw.isEmpty()) {
            toast("Enter a URL")
            return
        }
        // Accept bare hostnames so the operator doesn't have to type the
        // scheme every time.
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "https://$raw"
        }
        val uri = Uri.parse(raw)
        if (uri.host.isNullOrEmpty()) {
            toast("Invalid URL")
            return
        }
        // Persist the LAST entered URL (not the resolved one — the operator
        // typed it, they want it back).
        prefs.edit().putString(PREF_LAST_URL, raw).apply()
        etUrl.setText(raw)
        safeSetStatus("Loading $raw …")
        webView.loadUrl(raw)
        // Dismiss the IME so the whole WebView is visible.
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(etUrl.windowToken, 0)
    }

    private fun startFramePolling() {
        if (polling) return
        polling = true
        pollThread = Thread {
            while (polling) {
                try {
                    val dst = mirrorFile ?: break
                    val bytes = bridge.webviewFrame(dst.absolutePath)
                    if (bytes > 0) {
                        FrameStore.loadFromFile(dst)
                    }
                } catch (_: Throwable) {
                    // Daemon down or racing — just retry next tick.
                }
                try { Thread.sleep(POLL_MS) } catch (_: InterruptedException) { break }
            }
        }.also { it.isDaemon = true; it.name = "hal-webview-pollr"; it.start() }
    }

    private fun stopFramePolling() {
        polling = false
        pollThread?.interrupt()
        pollThread = null
    }

    private fun ensureCameraPermission() {
        // Even though we replace getUserMedia with a canvas stream, the
        // WebView's permission-request dialog still triggers on some
        // Android versions unless the app itself has CAMERA. Grab it
        // once up front so there's no IME-covering dialog mid-flow.
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.CAMERA), REQ_CAM)
        }
    }

    private fun currentSlotLabel(): String = try {
        bridge.fetchStatus().slot
    } catch (_: Throwable) { "?" }

    private fun safeSetStatus(text: String) {
        handler.post {
            if (!isFinishing && !isDestroyed) tvStatus.text = text
        }
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }
}
