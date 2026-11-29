package com.secpen.facetecinject

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Installs the FaceTec hooks for a loaded host app's classloader.
 *
 * We hook `getBackImagesCompressedBase64` and `getFrontImagesCompressedBase64`
 * on `com.facetec.sdk.FaceTecIDScanResult` — these are the SDK's accessors
 * the host app calls to retrieve the ID-scan payload before shipping it to
 * FaceTec's backend.
 *
 * SAFETY RULES (per FACETEC_BACK_CAMERA_INJECTION_PLAN.md):
 *  - NEVER return null or an empty list (both crash FaceTec with internal
 *    RuntimeException: 0).
 *  - ALWAYS preserve the list count the SDK originally produced; count
 *    mismatch between what we return and what the backend bundle expects
 *    is one of the documented failure modes.
 *  - If our replacement fails validation at any step, RETURN THE ORIGINAL
 *    SDK RESULT UNMODIFIED — never return garbage just because we thought
 *    we could do better.
 *  - Keep hook failures silent to the host app (log via XposedBridge only).
 */
object SdkHooks {

    private const val FACETEC_ID_SCAN_RESULT = "com.facetec.sdk.FaceTecIDScanResult"

    fun installFaceTec(classLoader: ClassLoader) {
        val cls = try {
            XposedHelpers.findClass(FACETEC_ID_SCAN_RESULT, classLoader)
        } catch (t: Throwable) {
            // Not a FaceTec-bearing app — nothing to do. Normal for apps on
            // our xposed_scope list that don't actually ship the SDK yet
            // (feature-flagged rollout).
            XposedBridge.log("[facetec-inject] FaceTec SDK not present in classloader")
            return
        }
        hookResultAccessor(cls, "getBackImagesCompressedBase64", MediaFeedSource.Side.BACK)
        hookResultAccessor(cls, "getFrontImagesCompressedBase64", MediaFeedSource.Side.FRONT)
        XposedBridge.log("[facetec-inject] installed hooks on $FACETEC_ID_SCAN_RESULT")
    }

    private fun hookResultAccessor(
        cls: Class<*>,
        methodName: String,
        side: MediaFeedSource.Side
    ) {
        try {
            XposedHelpers.findAndHookMethod(cls, methodName, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val original = param.result as? List<*>
                    val origCount = original?.size ?: 0
                    if (origCount == 0) {
                        // SDK itself returned nothing — don't try to replace or
                        // we'd introduce EMPTY where the SDK had EMPTY (either
                        // way the backend rejects, but keep hook invisible).
                        XposedBridge.log("[facetec-inject] $methodName: SDK returned empty; passthrough")
                        return
                    }

                    // Build our replacement, matching the SDK's frame count.
                    val replacement = MediaFeedSource.readSlotBase64List(
                        side = side,
                        count = origCount,
                        target = FrameTarget.DEFAULT
                    )

                    if (replacement == null) {
                        XposedBridge.log("[facetec-inject] $methodName: replacement build failed; passthrough")
                        return
                    }

                    val verdict = FaceTecFrameValidator.validate(replacement, origCount)
                    if (verdict != FaceTecFrameValidator.Result.OK) {
                        XposedBridge.log("[facetec-inject] $methodName: validation=$verdict; passthrough")
                        return
                    }

                    val origBytes = (original?.firstOrNull() as? String)?.length ?: 0
                    val repBytes  = replacement.firstOrNull()?.length ?: 0
                    XposedBridge.log("[facetec-inject] $methodName: replaced " +
                        "$origCount frames (${origBytes}B each → ${repBytes}B each)")
                    param.result = replacement
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("[facetec-inject] hook $methodName failed: $t")
        }
    }
}
