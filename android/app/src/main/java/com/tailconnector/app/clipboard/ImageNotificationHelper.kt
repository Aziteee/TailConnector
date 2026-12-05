package com.tailconnector.app.clipboard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tailconnector.app.R
import com.tailconnector.app.ui.MainActivity
import java.io.File

object ImageNotificationHelper {
    private const val CHANNEL_ID = "clipboard_image_channel"
    private const val MAX_PREVIEW_DIM = 1024
    private const val SYNCED_IMAGE_TIMEOUT_MS = 2 * 60 * 1000L
    private const val SAVED_TO_GALLERY_TIMEOUT_MS = 10 * 1000L

    fun notificationIdForHash(sha256: String): Int {
        return 2000 + (sha256.hashCode() and 0x0FFF_FFFF)
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "图片同步通知",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "收到其他设备同步的剪切板图片时显示，支持一键保存到相册"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun hasPostNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun showSyncedImageNotification(
        context: Context,
        file: File,
        mime: String,
        sha256: String,
        origin: String
    ) {
        if (!hasPostNotificationPermission(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        val notifId = notificationIdForHash(sha256)
        val (dimsText, preview) = decodePreviewAndDimensions(file)
        val sizeText = ClipboardImageHelper.formatBytes(file.length())
        val details = buildList {
            if (dimsText != null) add(dimsText)
            add(sizeText)
        }.joinToString(" · ")

        val title = if (origin.isNotBlank()) "已同步图片 · $origin" else "已同步图片"
        val body = "已写入剪切板（$details）"

        val saveIntent = Intent(context, SaveImageReceiver::class.java).apply {
            action = SaveImageReceiver.ACTION_SAVE_IMAGE
            putExtra(SaveImageReceiver.EXTRA_FILE_PATH, file.absolutePath)
            putExtra(SaveImageReceiver.EXTRA_MIME_TYPE, mime)
            putExtra(SaveImageReceiver.EXTRA_SHA256, sha256)
            putExtra(SaveImageReceiver.EXTRA_ORIGIN, origin)
            putExtra(SaveImageReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val savePendingIntent = PendingIntent.getBroadcast(
            context,
            notifId,
            saveIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val openPendingIntent = PendingIntent.getActivity(
            context,
            notifId + 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tailconnector)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPendingIntent)
            .setAutoCancel(false)
            .setTimeoutAfter(SYNCED_IMAGE_TIMEOUT_MS)
            .addAction(0, "保存到相册", savePendingIntent)

        if (preview != null) {
            builder
                .setLargeIcon(preview)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(preview)
                        .bigLargeIcon(null as Bitmap?)
                )
        }

        nm.notify(notifId, builder.build())
    }

    fun showSavedToGalleryNotification(
        context: Context,
        notifId: Int,
        savedUri: Uri,
        mime: String,
        origin: String
    ) {
        if (!hasPostNotificationPermission(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(savedUri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val viewPendingIntent = PendingIntent.getActivity(
            context,
            notifId + 2,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (origin.isNotBlank()) "已保存到相册 · $origin" else "已保存到相册"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tailconnector)
            .setContentTitle(title)
            .setContentText("Pictures/TailConnector · 点击查看")
            .setContentIntent(viewPendingIntent)
            .setAutoCancel(true)
            .setTimeoutAfter(SAVED_TO_GALLERY_TIMEOUT_MS)
            .setSilent(true)
            .build()

        nm.notify(notifId, notification)
    }

    fun cancelNotification(context: Context, notifId: Int) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(notifId)
    }

    private fun decodePreviewAndDimensions(file: File): Pair<String?, Bitmap?> {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val w = boundsOpts.outWidth
            val h = boundsOpts.outHeight
            if (w <= 0 || h <= 0) return null to null

            var sampleSize = 1
            while (w / sampleSize > MAX_PREVIEW_DIM || h / sampleSize > MAX_PREVIEW_DIM) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            "${w}×${h}" to bmp
        } catch (_: Throwable) {
            null to null
        }
    }
}
