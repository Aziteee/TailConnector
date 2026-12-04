package com.tailconnector.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.data.SettingsStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = SettingsStore(context).settings.value
        if (settings.startOnBoot && settings.syncEnabled) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ClipboardSyncService::class.java)
            )
        }
    }
}
