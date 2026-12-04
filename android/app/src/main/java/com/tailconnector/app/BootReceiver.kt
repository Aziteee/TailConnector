package com.tailconnector.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.data.SettingsStore
import com.topjohnwu.superuser.Shell

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        // If KernelSU native daemon module is installed and enabled, it runs at boot;
        // keep the Android App completely out of background.
        val moduleActive = Shell.cmd(
            "[ -d /data/adb/modules/tailconnectord ] && [ ! -e /data/adb/modules/tailconnectord/disable ] && [ ! -e /data/adb/modules/tailconnectord/remove ]"
        ).exec().isSuccess
        if (moduleActive) return

        val settings = SettingsStore(context).settings.value
        if (settings.startOnBoot && settings.syncEnabled) {
            ClipboardSyncService.start(context)
        }
    }
}
