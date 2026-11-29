package com.secpen.halinject

import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.app.Activity
import com.secpen.halinject.webview.HalFrameBridge
import java.io.BufferedReader
import java.io.InputStreamReader

class WebViewActivity : Activity() {
    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        val bridge = HalFrameBridge(webView)
        webView.addJavascriptInterface(bridge, "HalFrameBridge")

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.allowFileAccess = true

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                request?.grant(request.resources)
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                val js = readAsset("frame_inject.js")
                view?.evaluateJavascript(js, null)
            }
        }

        val url = intent.getStringExtra(EXTRA_URL) ?: "https://www.jumio.com"
        webView.loadUrl(url)
    }

    private fun readAsset(name: String): String {
        return assets.open(name).use { input ->
            BufferedReader(InputStreamReader(input)).use { it.readText() }
        }
    }

    companion object {
        const val EXTRA_URL = "extra_url"
    }
}
