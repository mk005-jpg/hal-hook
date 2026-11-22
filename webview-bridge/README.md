# WebView Camera Bridge

Bridges HAL-injected camera frames into a WebView-based KYC flow (e.g. Jumio).

## Flow

1. Native/root side writes the latest frame as base64 JPEG to:
   `/sdcard/Android/data/com.secp.halinject/files/hal_frame.b64`

2. `HalFrameBridge` exposes the frame to JavaScript.

3. `frame_inject.js` overrides `navigator.mediaDevices.getUserMedia` with a canvas stream.

4. Jumio/WebRTC receives the synthetic stream instead of the real camera.

## Setup

```kotlin
val bridge = HalFrameBridge(webView)
webView.addJavascriptInterface(bridge, "HalFrameBridge")
webView.webViewClient = object : WebViewClient() {
    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        view?.evaluateJavascript(frameInjectJs, null)
    }
}
```

## Notes

- Grant `VIDEO_CAPTURE` via `WebChromeClient.onPermissionRequest`.
- Keep frame dimensions consistent with Jumio's expected capture size.
- Add slight motion to avoid static-frame detection.
