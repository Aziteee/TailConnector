package com.tailconnector.app

import android.app.Application
import com.tailconnector.app.data.SettingsStore
import com.tailconnector.app.tailscale.TailscaleRepository
import com.topjohnwu.superuser.Shell

class TailConnectorApp : Application() {

    lateinit var settingsStore: SettingsStore
        private set

    lateinit var tailscaleRepository: TailscaleRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_MOUNT_MASTER)
                .setTimeout(10)
        )
        settingsStore = SettingsStore(this)
        tailscaleRepository = TailscaleRepository(this, settingsStore)
    }

    companion object {
        @Volatile
        lateinit var instance: TailConnectorApp
            private set
    }
}
