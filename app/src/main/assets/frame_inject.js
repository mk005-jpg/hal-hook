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

  // Extract target dims from a MediaTrackConstraints object. Supports
  // the three constraint shapes a KYC might use:
  //   { width: 1920, height: 1080 }                (plain)
  //   { width: { ideal: 1920 }, height: { ideal: 1080 } }
  //   { width: { exact: 1920 }, height: { exact: 1080 } }
  // (confirmed-finding #26: ignoring these made MediaStreamTrack.
  // getSettings() report our fixed 1280×720 regardless of what the KYC
  // requested, and applyConstraints({ exact: … }) threw
  // OverconstrainedError.)
  function pickDim(c) {
    if (c == null) return null;
    if (typeof c === 'number') return c;
    if (typeof c !== 'object') return null;
    if (typeof c.exact === 'number') return c.exact;
    if (Array.isArray(c.exact) && c.exact.length) return c.exact[0];
    if (typeof c.ideal === 'number') return c.ideal;
    if (Array.isArray(c.ideal) && c.ideal.length) return c.ideal[0];
    if (typeof c.max === 'number')   return c.max;
    if (typeof c.min === 'number')   return c.min;
    return null;
  }

  function streamFor(constraints) {
    // Resize the canvas (and thus the captureStream's reported size) to
    // match the requested dims, inside a sane envelope so a buggy KYC
    // asking for 32K doesn't try to allocate a huge bitmap.
    var reqW = pickDim(constraints && constraints.video && constraints.video.width);
    var reqH = pickDim(constraints && constraints.video && constraints.video.height);
    if (reqW && reqH) {
      reqW = Math.max(240, Math.min(reqW, 4096)) | 0;
      reqH = Math.max(240, Math.min(reqH, 4096)) | 0;
      if (reqW !== W || reqH !== H) {
        W = reqW; H = reqH;
        canvas.width = W; canvas.height = H;
        // Reset the cache so the next draw reblits at the new size.
        cachedKey = ''; cachedImg = null;
        ctx.fillStyle = '#222'; ctx.fillRect(0, 0, W, H);
      }
    }
    return fakeStream;
  }

  // Override getUserMedia. For audio-only requests, fall through to the
  // original so mic constraints still work.
  if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
    var orig = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = async function (constraints) {
      if (constraints && constraints.video) {
        console.log('[hal-inject] intercepted getUserMedia', constraints);
        return streamFor(constraints);
      }
      return orig(constraints);
    };
  }
  // Legacy API some older KYCs still probe.
  if (navigator.getUserMedia) {
    navigator.getUserMedia = function (c, ok /*, err*/) {
      if (c && c.video) { ok(streamFor(c)); return; }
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
