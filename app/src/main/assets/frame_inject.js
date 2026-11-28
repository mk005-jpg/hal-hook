// Injected into the WebView before the host page's JS runs (via
// WebViewClient.onPageStarted → evaluateJavascript). Replaces
// navigator.mediaDevices.getUserMedia with a canvas stream fed from
// HalFrameBridge, which the Kotlin side keeps fresh via the daemon's
// WEBVIEW_FRAME mirror of the hal-inject slot JPEG.
//
// Idempotent: a KYC SPA may navigate between document / selfie steps
// inside the same WebView without a full reload, so re-running this
// script must not double-wrap getUserMedia or leak observers.
//
// __HAL_NONCE__ is substituted at evaluateJavascript time with a fresh
// per-page nonce the bridge rotates on onPageStarted. Cross-origin
// iframes / ad SDKs / XSS loaded later never see this value, so their
// direct calls into HalFrameBridge.* return empty / false
// (confirmed-finding #14).
(function () {
  if (window.__halInjectWebViewInstalled) return;
  window.__halInjectWebViewInstalled = true;

  var bridge = window.HalFrameBridge;
  if (!bridge) {
    console.warn('[hal-inject] HalFrameBridge missing — no injection');
    return;
  }
  var N = '__HAL_NONCE__';

  // Canvas dimensions come from the bridge so the native side can match
  // what the HAL path negotiates with the KYC app (defaults to 1280x720
  // if the bridge returns 0).
  var W = bridge.getFrameWidth(N)  || 1280;
  var H = bridge.getFrameHeight(N) || 720;

  var canvas = document.createElement('canvas');
  canvas.width = W;
  canvas.height = H;
  var ctx = canvas.getContext('2d');

  // Prime with a grey frame so captureStream has pixels to clock out
  // before the first real frame arrives (WebRTC drops empty streams).
  ctx.fillStyle = '#222';
  ctx.fillRect(0, 0, W, H);

  // Cache decoded Image by its b64 fingerprint so we don't redecode a
  // 1-2 MB JPEG 30 times a second when the slot hasn't changed.
  var cachedKey = '';
  var cachedImg = null;

  // Backoff state for repeated decode failures — stops the 30 fps paint
  // loop from retrying the same corrupt frame every tick (finding #27).
  var decodeFail = 0;

  function drawFrame() {
    try {
      if (!bridge.hasFrame(N)) return;
      var b64 = bridge.getLatestFrameBase64(N);
      if (!b64) return;
      // Cheap change detection: length + first/last 16 bytes. Collision
      // is astronomically unlikely and avoids hashing the full blob.
      var key = b64.length + '|' + b64.substring(0, 16) + '|' +
                b64.substring(b64.length - 16);
      if (key === cachedKey && cachedImg) {
        ctx.drawImage(cachedImg, 0, 0, W, H);
        return;
      }
      // After 3 consecutive onerror fires on the SAME key, stop retrying
      // this frame — it is undecodable. Next frame refresh resets.
      if (decodeFail >= 3 && key === cachedKey) return;
      var img = new Image();
      img.onload = function () {
        cachedKey = key;
        cachedImg = img;
        decodeFail = 0;
        ctx.drawImage(img, 0, 0, W, H);
      };
      img.onerror = function (e) {
        decodeFail++;
        if (decodeFail <= 3) console.warn('[hal-inject] decode fail', decodeFail, e);
      };
      img.src = 'data:image/jpeg;base64,' + b64;
    } catch (e) {
      console.warn('[hal-inject] drawFrame', e);
    }
  }

  // 30 fps paint loop. The underlying frame refreshes at whatever rate
  // the Kotlin side polls WEBVIEW_FRAME at (~10 Hz by default), so most
  // ticks hit the cachedImg fast path above.
  setInterval(drawFrame, 33);

  var fakeStream = canvas.captureStream(30);

  // Override getUserMedia. For audio-only requests, fall through to the
  // original so mic constraints still work.
  if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
    var orig = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = async function (constraints) {
      if (constraints && constraints.video) {
        console.log('[hal-inject] intercepted getUserMedia', constraints);
        return fakeStream;
      }
      return orig(constraints);
    };
  }
  // Legacy API some older KYCs still probe.
  if (navigator.getUserMedia) {
    navigator.getUserMedia = function (c, ok /*, err*/) {
      if (c && c.video) { ok(fakeStream); return; }
      ok(fakeStream);
    };
  }

  // Also replace srcObject on any <video> element that gets created by
  // the host — covers the pattern where the SDK sets srcObject = null
  // and re-attaches a different stream mid-flow.
  var observer = new MutationObserver(function () {
    document.querySelectorAll('video').forEach(function (v) {
      if (v.srcObject !== fakeStream) {
        try { v.srcObject = fakeStream; } catch (_) {}
      }
      // Autoplay the element so the KYC can read pixels.
      v.play().catch(function () {});
    });
  });
  observer.observe(document.documentElement, { childList: true, subtree: true });

  console.log('[hal-inject] WebView bridge installed, ' + W + 'x' + H);
})();
