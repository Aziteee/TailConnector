package com.tailconnector.app.xposed

object XposedStatus {
    /**
     * Hooked at runtime by [ClipboardHookEntry] inside the app's own process
     * so the UI can report whether the LSPosed module is active.
     */
    fun isModuleActive(): Boolean = false
}
