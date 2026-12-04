package com.tailconnector.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppSettings(
    val port: Int = DEFAULT_PORT,
    val token: String = "",
    val syncEnabled: Boolean = true,
    val respectSensitive: Boolean = true,
    val startOnBoot: Boolean = true,
    val customSocketPath: String = "",
    val maxTextBytes: Int = DEFAULT_MAX_TEXT_BYTES,
    val maxImageBytes: Int = DEFAULT_MAX_IMAGE_BYTES,
    val ignoredDeviceIds: Set<String> = emptySet()
)

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("tailconnector_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun readFromPrefs(): AppSettings = AppSettings(
        port = prefs.getInt(KEY_PORT, DEFAULT_PORT),
        token = prefs.getString(KEY_TOKEN, "") ?: "",
        syncEnabled = prefs.getBoolean(KEY_SYNC_ENABLED, true),
        respectSensitive = prefs.getBoolean(KEY_RESPECT_SENSITIVE, true),
        startOnBoot = prefs.getBoolean(KEY_START_ON_BOOT, true),
        customSocketPath = prefs.getString(KEY_CUSTOM_SOCKET_PATH, "") ?: "",
        maxTextBytes = prefs.getInt(KEY_MAX_TEXT_BYTES, DEFAULT_MAX_TEXT_BYTES),
        maxImageBytes = prefs.getInt(KEY_MAX_IMAGE_BYTES, DEFAULT_MAX_IMAGE_BYTES),
        ignoredDeviceIds = prefs.getStringSet(KEY_IGNORED_DEVICES, emptySet())?.toSet() ?: emptySet()
    )

    fun update(transform: (AppSettings) -> AppSettings) {
        val updated = transform(_settings.value)
        prefs.edit()
            .putInt(KEY_PORT, updated.port)
            .putString(KEY_TOKEN, updated.token)
            .putBoolean(KEY_SYNC_ENABLED, updated.syncEnabled)
            .putBoolean(KEY_RESPECT_SENSITIVE, updated.respectSensitive)
            .putBoolean(KEY_START_ON_BOOT, updated.startOnBoot)
            .putString(KEY_CUSTOM_SOCKET_PATH, updated.customSocketPath)
            .putInt(KEY_MAX_TEXT_BYTES, updated.maxTextBytes)
            .putInt(KEY_MAX_IMAGE_BYTES, updated.maxImageBytes)
            .putStringSet(KEY_IGNORED_DEVICES, updated.ignoredDeviceIds)
            .apply()
        _settings.value = updated
    }

    fun togglePeerIgnored(peerId: String) {
        update { current ->
            val next = current.ignoredDeviceIds.toMutableSet()
            if (!next.add(peerId)) {
                next.remove(peerId)
            }
            current.copy(ignoredDeviceIds = next)
        }
    }

    companion object {
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_RESPECT_SENSITIVE = "respect_sensitive"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_CUSTOM_SOCKET_PATH = "custom_socket_path"
        private const val KEY_MAX_TEXT_BYTES = "max_text_bytes"
        private const val KEY_MAX_IMAGE_BYTES = "max_image_bytes"
        private const val KEY_IGNORED_DEVICES = "ignored_devices"
    }
}
