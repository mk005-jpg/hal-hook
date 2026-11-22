// Injected into the WebView before Jumio/WebRTC loads.
(function () {
  const canvas = document.createElement('canvas');
  canvas.width = 1280;
  canvas.height = 720;
  const ctx = canvas.getContext('2d');
  const bridge = window.HalFrameBridge;

  function drawFrame() {
    if (!bridge || !bridge.hasFrame()) return;
    const b64 = bridge.getLatestFrameBase64();
    if (!b64) return;
    const img = new Image();
    img.onload = () => ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
    img.src = 'data:image/jpeg;base64,' + b64;
  }
  setInterval(drawFrame, 33);

  const fakeStream = canvas.captureStream(30);

  if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
    const orig = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = async (constraints) => {
      if (constraints && constraints.video) return fakeStream;
      return orig(constraints);
    };
  }

  // Replace any existing <video> srcObject with the fake stream.
  const observer = new MutationObserver(() => {
    document.querySelectorAll('video').forEach(v => {
      if (v.srcObject !== fakeStream) v.srcObject = fakeStream;
      v.play().catch(() => {});
    });
  });
  observer.observe(document.documentElement, { childList: true, subtree: true });
})();
