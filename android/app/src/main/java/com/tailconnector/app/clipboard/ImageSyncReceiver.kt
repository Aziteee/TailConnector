package com.tailconnector.app.clipboard

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.data.DEFAULT_MAX_IMAGE_BYTES
import com.tailconnector.app.data.HEADER_SHA256
import com.tailconnector.app.data.normalizeImageMime
import com.tailconnector.app.data.sha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class ImageSyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_REMOTE_IMAGE_RECEIVED && action != ACTION_LOCAL_IMAGE_COPIED) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        scope.launch {
            try {
                when (action) {
                    ACTION_REMOTE_IMAGE_RECEIVED -> handleRemoteImage(appContext, intent)
                    ACTION_LOCAL_IMAGE_COPIED -> handleLocalImage(appContext, intent)
                }
            } catch (_: Throwable) {
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleRemoteImage(context: Context, intent: Intent) {
        val imageId = intent.getStringExtra(EXTRA_IMAGE_ID)?.takeIf { it.isNotBlank() } ?: return
        val mime = normalizeImageMime(intent.getStringExtra(EXTRA_MIME)) ?: return
        val expectedSha = intent.getStringExtra(EXTRA_SHA256)?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        val origin = intent.getStringExtra(EXTRA_ORIGIN).orEmpty()
        val handoffPort = intent.getIntExtra(EXTRA_HANDOFF_PORT, 0)
        val handoffToken = intent.getStringExtra(EXTRA_HANDOFF_TOKEN).orEmpty()
        if (handoffPort <= 0 || handoffToken.isEmpty()) return

        val req = Request.Builder()
            .url("http://127.0.0.1:$handoffPort/ipc/image/$imageId")
            .header(HEADER_IPC_TOKEN, handoffToken)
            .get()
            .build()

        val bytes = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            resp.body?.bytes() ?: return
        }
        if (bytes.isEmpty() || sha256Hex(bytes) != expectedSha) return

        val cachedFile = ClipboardImageHelper.saveImageToCache(context, bytes, mime, expectedSha)
        withContext(Dispatchers.Main) {
            ClipboardImageHelper.writeImageToClipboard(
                context = context,
                file = cachedFile,
                mime = mime,
                fromRemote = true
            )
        }
        ImageNotificationHelper.showSyncedImageNotification(
            context = context,
            file = cachedFile,
            mime = mime,
            sha256 = expectedSha,
            origin = origin
        )
    }

    private suspend fun handleLocalImage(context: Context, intent: Intent) {
        val handoffPort = intent.getIntExtra(EXTRA_HANDOFF_PORT, 0)
        val handoffToken = intent.getStringExtra(EXTRA_HANDOFF_TOKEN).orEmpty()
        if (handoffPort <= 0 || handoffToken.isEmpty()) return

        val sensitive = intent.getBooleanExtra(EXTRA_SENSITIVE, false)
        val settings = TailConnectorApp.instance.settingsStore.settings.value
        if (sensitive && settings.respectSensitive) return

        val clip = withContext(Dispatchers.Main) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            try {
                cm.primaryClip
            } catch (_: Throwable) {
                null
            }
        } ?: return

        if (ClipboardImageHelper.isFromRemoteClip(clip.description)) return
        val maxBytes = settings.maxImageBytes.takeIf { it > 0 } ?: DEFAULT_MAX_IMAGE_BYTES
        val extracted = ClipboardImageHelper.readImageFromClip(context, clip, maxBytes) ?: return

        val req = Request.Builder()
            .url("http://127.0.0.1:$handoffPort/ipc/local-image")
            .header(HEADER_IPC_TOKEN, handoffToken)
            .header(HEADER_SHA256, extracted.sha256)
            .header(HEADER_SENSITIVE, sensitive.toString())
            .post(extracted.bytes.toRequestBody(extracted.mime.toMediaType()))
            .build()

        httpClient.newCall(req).execute().close()
    }

    companion object {
        const val ACTION_REMOTE_IMAGE_RECEIVED = "com.tailconnector.app.action.REMOTE_IMAGE_RECEIVED"
        const val ACTION_LOCAL_IMAGE_COPIED = "com.tailconnector.app.action.LOCAL_IMAGE_COPIED"

        const val EXTRA_IMAGE_ID = "image_id"
        const val EXTRA_MIME = "mime"
        const val EXTRA_SHA256 = "sha256"
        const val EXTRA_ORIGIN = "origin"
        const val EXTRA_SIZE = "size"
        const val EXTRA_HANDOFF_PORT = "handoff_port"
        const val EXTRA_HANDOFF_TOKEN = "handoff_token"
        const val EXTRA_SENSITIVE = "sensitive"
        const val EXTRA_SOURCE_PKG = "source_pkg"

        private const val HEADER_IPC_TOKEN = "X-IPC-Token"
        private const val HEADER_SENSITIVE = "X-TC-Sensitive"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
