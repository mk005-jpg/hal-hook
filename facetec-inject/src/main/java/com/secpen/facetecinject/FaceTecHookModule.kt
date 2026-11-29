package com.secpen.facetecinject

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Xposed entry point. LSPosed instantiates this class once per target process
 * matching our xposed_scope (see AndroidManifest). Default scope:
 *   com.transferwise.android  (Wise)
 *   com.starlingbank.android  (Starling)
 *   com.raisin.app            (Raisin)
 * Users can extend via LSPosed Manager without rebuilding.
 */
class FaceTecHookModule : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // Only act for app's main process — FaceTec SDK is loaded once per
        // host process, and hooking the same accessor twice on an isolated
        // process (:webview etc.) can double-replace or race.
        if (lpparam.processName != lpparam.packageName) return

        XposedBridge.log("[facetec-inject] loaded into ${lpparam.packageName}")
        try {
            SdkHooks.installFaceTec(lpparam.classLoader)
        } catch (t: Throwable) {
            // Catch at the outermost scope so a hook install failure in one
            // app doesn't poison the module for all apps.
            XposedBridge.log("[facetec-inject] install failed for ${lpparam.packageName}: $t")
        }
    }
}
