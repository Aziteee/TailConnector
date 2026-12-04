package com.tailconnector.app.clipboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SaveImageReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SAVE_IMAGE) return
        val filePath = intent.getStringExtra(EXTRA_FILE_PATH)?.takeIf { it.isNotBlank() } ?: return
        val mime = intent.getStringExtra(EXTRA_MIME_TYPE) ?: "image/png"
        val sha256 = intent.getStringExtra(EXTRA_SHA256).orEmpty()
        val origin = intent.getStringExtra(EXTRA_ORIGIN).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 2000)

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        scope.launch {
            try {
                val file = File(filePath)
                if (!file.exists()) {
                    ImageNotificationHelper.cancelNotification(appContext, notifId)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, "图片缓存已过期", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val savedUri = ClipboardImageHelper.saveCachedImageToGallery(
                    context = appContext,
                    file = file,
                    mime = mime,
                    sha256 = sha256
                )
                if (savedUri != null) {
                    ImageNotificationHelper.showSavedToGalleryNotification(
                        context = appContext,
                        notifId = notifId,
                        savedUri = savedUri,
                        mime = mime,
                        origin = origin
                    )
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, "已保存到相册", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, "保存到相册失败", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_SAVE_IMAGE = "com.tailconnector.app.action.SAVE_SYNCED_IMAGE"
        const val EXTRA_FILE_PATH = "file_path"
        const val EXTRA_MIME_TYPE = "mime_type"
        const val EXTRA_SHA256 = "sha256"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_NOTIFICATION_ID = "notification_id"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
