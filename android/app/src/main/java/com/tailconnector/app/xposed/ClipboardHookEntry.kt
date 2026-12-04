package com.tailconnector.app.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class ClipboardHookEntry : IXposedHookLoadPackage {

    companion object {
        private const val TARGET_PACKAGE = "com.tailconnector.app"
        private const val TAG = "TailConnector-Xposed"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == TARGET_PACKAGE) {
            try {
                XposedHelpers.findAndHookMethod(
                    "$TARGET_PACKAGE.xposed.XposedStatus",
                    lpparam.classLoader,
                    "isModuleActive",
                    XC_MethodReplacement.returnConstant(true)
                )
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: failed to hook XposedStatus: ${t.message}")
            }
            return
        }

        if (lpparam.packageName == "android") {
            hookClipboardService(lpparam.classLoader)
        }
    }

    private fun hookClipboardService(classLoader: ClassLoader) {
        try {
            val serviceClass = XposedHelpers.findClass(
                "com.android.server.clipboard.ClipboardService",
                classLoader
            )

            // Android 10-16: clipboardAccessAllowed(int op, String callingPackage, String attributionTag, int uid, int userId, ...)
            XposedBridge.hookAllMethods(
                serviceClass,
                "clipboardAccessAllowed",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        val pkg = args.getOrNull(1) as? String
                        if (pkg == TARGET_PACKAGE) {
                            param.result = true
                        }
                    }
                }
            )

            // Suppress "TailConnector pasted from your clipboard" access toast for TailConnector itself
            XposedBridge.hookAllMethods(
                serviceClass,
                "showAccessNotificationLocked",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        val pkg = args.getOrNull(0) as? String
                        if (pkg == TARGET_PACKAGE) {
                            param.result = null
                        }
                    }
                }
            )

            XposedBridge.log("$TAG: hooked ClipboardService successfully")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: ClipboardService hook failed: ${t.message}")
        }
    }
}
