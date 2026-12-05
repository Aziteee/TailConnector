package com.tailconnector.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.transfer.FileTransferService
import com.tailconnector.app.ui.theme.TailConnectorTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/** Display name of a shared/content URI, for labels in pickers and share sheets. */
internal fun queryDisplayName(context: Context, uri: Uri): String {
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) return c.getString(idx)
                }
            }
    } catch (_: Throwable) {
    }
    return uri.lastPathSegment ?: "file"
}

class ShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val sharedUris = extractSharedUris(intent)
        val sharedText = if (sharedUris.isEmpty()) intent?.getStringExtra(Intent.EXTRA_TEXT) else null

        if (sharedUris.isEmpty() && sharedText.isNullOrEmpty()) {
            Toast.makeText(this, "Nothing supported to share", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val fileLabels = sharedUris.map { queryDisplayName(this, it) }

        setContent {
            TailConnectorTheme {
                ShareSheet(
                    fileLabels = fileLabels,
                    sharedText = sharedText,
                    onDismiss = { finish() },
                    onStartFileTransfer = { target ->
                        val urisToSend = if (sharedUris.isNotEmpty()) {
                            sharedUris
                        } else {
                            val tmpFile = File(cacheDir, "shared_text_${System.currentTimeMillis()}.txt")
                            tmpFile.writeText(sharedText.orEmpty(), Charsets.UTF_8)
                            listOf(Uri.fromFile(tmpFile))
                        }
                        FileTransferService.enqueue(this, target.stableId, target.name, urisToSend)
                    },
                    onCancelTransfer = {
                        FileTransferService.cancelActive(this)
                    },
                    onSyncTextToClipboard = { text ->
                        val repo = TailConnectorApp.instance.tailscaleRepository
                        CoroutineScope(Dispatchers.Main).launch {
                            val modState = repo.refreshDaemonState(probePeers = false)
                            if (!modState.shouldUseAppFallback && modState.running) {
                                repo.daemonBroadcastText(text)
                            } else {
                                val svcIntent = Intent(this@ShareActivity, ClipboardSyncService::class.java).apply {
                                    action = ClipboardSyncService.ACTION_BROADCAST_TEXT
                                    putExtra(ClipboardSyncService.EXTRA_TEXT, text)
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    startForegroundService(svcIntent)
                                } else {
                                    startService(svcIntent)
                                }
                            }
                            Toast.makeText(this@ShareActivity, "Broadcasted text to Tailnet", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    }
                )
            }
        }
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.toList().orEmpty()
            }
            else -> emptyList()
        }
    }
}
