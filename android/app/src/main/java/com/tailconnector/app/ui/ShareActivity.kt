package com.tailconnector.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.data.FileTarget
import com.tailconnector.app.transfer.FileTransferService
import com.tailconnector.app.transfer.TransferFormatters
import com.tailconnector.app.transfer.TransferProgressState
import com.tailconnector.app.transfer.TransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class ShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedUris = extractSharedUris(intent)
        val sharedText = if (sharedUris.isEmpty()) intent?.getStringExtra(Intent.EXTRA_TEXT) else null

        if (sharedUris.isEmpty() && sharedText.isNullOrEmpty()) {
            Toast.makeText(this, "Nothing supported to share", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val fileLabels = sharedUris.map { resolveDisplayName(it) }

        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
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

    private fun resolveDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) return c.getString(idx)
                }
            }
        return uri.lastPathSegment ?: "file"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareSheet(
    fileLabels: List<String>,
    sharedText: String?,
    onDismiss: () -> Unit,
    onStartFileTransfer: (FileTarget) -> String,
    onCancelTransfer: () -> Unit,
    onSyncTextToClipboard: (String) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var loading by remember { mutableStateOf(true) }
    var targets by remember { mutableStateOf<List<FileTarget>>(emptyList()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var activeJobId by remember { mutableStateOf<String?>(null) }

    val transferState by FileTransferService.transferState.collectAsState()
    val currentJobState = transferState?.takeIf { it.jobId == activeJobId }

    LaunchedEffect(Unit) {
        try {
            val repo = TailConnectorApp.instance.tailscaleRepository
            targets = repo.refreshFileTargets()
            errorMsg = repo.lastError.value
        } catch (t: Throwable) {
            errorMsg = t.message
        } finally {
            loading = false
        }
    }

    LaunchedEffect(currentJobState?.status) {
        if (currentJobState?.status == TransferStatus.COMPLETED) {
            delay(1500)
            onDismiss()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        if (activeJobId != null) {
            TransferProgressSheetContent(
                state = currentJobState,
                onBackground = onDismiss,
                onCancel = onCancelTransfer,
                onClose = onDismiss
            )
        } else {
            TargetSelectionContent(
                fileLabels = fileLabels,
                sharedText = sharedText,
                loading = loading,
                targets = targets,
                errorMsg = errorMsg,
                onPickFileTarget = { target ->
                    activeJobId = onStartFileTransfer(target)
                },
                onSyncTextToClipboard = onSyncTextToClipboard
            )
        }
    }
}

@Composable
private fun TransferProgressSheetContent(
    state: TransferProgressState?,
    onBackground: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state == null) {
            Text("Starting transfer...", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            val titleText = when (state.status) {
                TransferStatus.PREPARING -> "Preparing transfer to ${state.targetName}"
                TransferStatus.TRANSFERRING -> "Sending to ${state.targetName} (${state.fileIndex + 1}/${state.totalFiles})"
                TransferStatus.COMPLETED -> "Sent ${state.succeededCount} file(s) to ${state.targetName}"
                TransferStatus.FAILED -> "Transfer failed"
                TransferStatus.CANCELLED -> "Transfer cancelled"
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (state.status) {
                    TransferStatus.COMPLETED -> Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    TransferStatus.FAILED -> Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    TransferStatus.CANCELLED -> Icon(Icons.Default.Cancel, contentDescription = null, tint = MaterialTheme.colorScheme.outline)
                    else -> {}
                }
                Text(titleText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            Text(
                text = state.fileName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (state.isActive) {
                val frac = state.fraction
                if (frac != null) {
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val summary = TransferFormatters.formatProgressSummary(state)
                if (summary.isNotEmpty()) {
                    Text(summary, style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = onBackground
                    ) {
                        Text("Run in Background")
                    }
                    Button(
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        onClick = onCancel
                    ) {
                        Text("Cancel")
                    }
                }
            } else {
                state.errorMessage?.let { err ->
                    Text(
                        text = err,
                        color = if (state.status == TransferStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onClose
                ) {
                    Text(if (state.status == TransferStatus.COMPLETED) "Done" else "Close")
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun TargetSelectionContent(
    fileLabels: List<String>,
    sharedText: String?,
    loading: Boolean,
    targets: List<FileTarget>,
    errorMsg: String?,
    onPickFileTarget: (FileTarget) -> Unit,
    onSyncTextToClipboard: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = if (fileLabels.isNotEmpty()) {
                "Send ${fileLabels.size} file(s) via Taildrop"
            } else {
                "Share Text via TailConnector"
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        if (fileLabels.isNotEmpty()) {
            Text(
                text = fileLabels.take(3).joinToString(", ") + if (fileLabels.size > 3) " +${fileLabels.size - 3} more" else "",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        } else if (!sharedText.isNullOrEmpty()) {
            Text(
                text = sharedText.take(120),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSyncTextToClipboard(sharedText) }
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Sync to Tailnet Clipboard")
            }
        }

        Text(
            text = if (fileLabels.isNotEmpty()) "Choose target device:" else "Or send as .txt file to:",
            style = MaterialTheme.typography.labelLarge
        )

        if (loading) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator()
            }
        } else if (targets.isEmpty()) {
            Text(
                text = errorMsg ?: "No Taildrop targets found. Check Root & Shellscaled status.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            targets.forEach { target ->
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onPickFileTarget(target) }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (target.online) Icons.Default.CloudDone else Icons.Default.CloudOff,
                                contentDescription = null
                            )
                            Text("${target.name} (${target.os})")
                        }
                        Text(
                            text = if (target.online) "Online" else "Offline",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
