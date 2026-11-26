# facetec-inject

LSPosed/Xposed module that safely substitutes FaceTec ID-scan frames with
hal-inject's prepared slot images, preventing the `RuntimeException: 0`
crash that otherwise kills the FaceTec document→selfie transition in Wise
(and other KYC hosts using FaceTec IDScan).

Implements the four-layer plan from
[`../FACETEC_BACK_CAMERA_INJECTION_PLAN.md`](../FACETEC_BACK_CAMERA_INJECTION_PLAN.md):

```
host app → FaceTec SDK → FaceTecIDScanResult.getBackImagesCompressedBase64()
                              │
                              ▼
                 ┌─────────────────────────────┐
                 │ SdkHooks.installFaceTec     │ ← Xposed hook
                 └─────────────────────────────┘
                              │
                              ▼  original list
                 ┌─────────────────────────────┐
                 │ MediaFeedSource             │ ← reads hal-inject slot JPEGs
                 │  /data/local/tmp/hal_inject │
                 │     /frame_idfront.jpg      │
                 │     /frame_idback.jpg       │
                 └─────────────────────────────┘
                              │
                              ▼  replacement list
                 ┌─────────────────────────────┐
                 │ FaceTecFrameNormalizer      │ ← rotate + letterbox + resize
                 └─────────────────────────────┘
                              │
                              ▼
                 ┌─────────────────────────────┐
                 │ FaceTecFrameValidator       │ ← b64 + JPEG + dims + count
                 └─────────────────────────────┘
                              │
                              ▼
                       OK? → return replacement
                       no? → return ORIGINAL (never crash the SDK)
```

## Invariants the hook GUARANTEES

- Never returns `null`
- Never returns an empty list
- Always matches the SDK's original list count exactly (count mismatch is
  one of the documented ways to trigger `RuntimeException: 0`)
- Every returned entry is a valid base64 string that decodes to valid
  JPEG magic bytes and reasonable dims (240..4096 on both axes)
- On ANY validation failure, falls through to the SDK's own result
  unmodified — so you can leave the module enabled in release and it only
  takes effect when it can prove the substitute is clean

## Build

```bash
# From the hal-inject project root:
./gradlew :facetec-inject:assembleRelease
# → facetec-inject/build/outputs/apk/release/facetec-inject-release-unsigned.apk
```

Sign it (LSPosed installs unsigned APKs too, but Android 11+ sideload path
needs a signature — the debug keystore is fine):

```bash
./gradlew :facetec-inject:assembleDebug
# → facetec-inject/build/outputs/apk/debug/facetec-inject-debug.apk
```

## Install

```bash
adb install -r facetec-inject/build/outputs/apk/debug/facetec-inject-debug.apk
```

Then in LSPosed Manager:
1. **Modules** tab → enable **FaceTec Inject (hal-inject)**
2. Scope is pre-filled with Wise / Starling / Raisin — add other targets if
   you've verified they bundle the FaceTec SDK
3. Force-stop + relaunch the host app

## Scope

Default `xposed_scope` (editable in LSPosed Manager without a rebuild):

| Package | KYC host | Notes |
|---|---|---|
| `com.transferwise.android` | Wise | FaceTec + iProov; the plan's primary target |
| `com.starlingbank.android` | Starling | FaceTec IDScan path |
| `com.raisin.app` | Raisin | FaceTec IDScan path |

## Logging

All hook activity goes to the LSPosed log (`XposedBridge.log`). Tail with:

```bash
adb logcat -v time | grep facetec-inject
```

Typical output:
```
[facetec-inject] loaded into com.transferwise.android
[facetec-inject] installed hooks on com.facetec.sdk.FaceTecIDScanResult
[facetec-inject] getBackImagesCompressedBase64: replaced 6 frames (42318B each → 38521B each)
[facetec-inject] getBackImagesCompressedBase64: validation=BAD_DIMS; passthrough
[facetec-inject] slot file missing/tiny: /data/local/tmp/hal_inject/frame_idfront.jpg len=0
```

## Interaction with hal-inject HAL layer

This module is **not a replacement** for hal-inject — it's complementary.

- **hal-inject HAL hook** overwrites the camera preview + still buffers at
  the cameraserver dmabuf level. Covers 90% of KYC flows that read the
  normal Camera2 pipeline.
- **facetec-inject Xposed hook** patches the FaceTec SDK's own result
  bundle, catching the 10% case where the SDK does extra post-processing
  (compress → base64 → internal validation) that doesn't survive the
  HAL-level overwrite cleanly.

The two run independently. If hal-inject's HAL path already produces
frames FaceTec accepts, this module's `afterHookedMethod` runs but
finds the original list acceptable and… still replaces it with our
locally-prepared version. If you want HAL-only, disable this module
in LSPosed Manager — no code change needed.

## Files

```
facetec-inject/
├── build.gradle                      # Android application module
├── README.md
├── src/main/
│   ├── AndroidManifest.xml           # xposed* meta tags
│   ├── assets/xposed_init            # entry class name
│   ├── res/values/arrays.xml         # default scope
│   └── java/com/secpen/facetecinject/
│       ├── FaceTecHookModule.kt      # IXposedHookLoadPackage entry
│       ├── SdkHooks.kt               # installFaceTec + hookResultAccessor
│       ├── MediaFeedSource.kt        # hal-inject slot → base64 list
│       ├── FaceTecFrameNormalizer.kt # rotate + letterbox + resize
│       └── FaceTecFrameValidator.kt  # b64 + JPEG + dims + count checks
```

## Future work (from the plan)

- Camera2 `ImageReader` hook as fallback if the SDK-result replacement
  path still has host apps where it's the wrong layer.
- Per-host `FrameTarget` overrides via a SharedPreference + a tiny UI.
- Dedicated activity to pick slot image + preview the substitute.
