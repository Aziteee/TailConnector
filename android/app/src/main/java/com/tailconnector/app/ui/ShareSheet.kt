@file:OptIn(ExperimentalMaterial3Api::class)

package com.tailconnector.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.data.FileTarget
import com.tailconnector.app.transfer.FileTransferService
import com.tailconnector.app.transfer.TransferProgressState
import com.tailconnector.app.transfer.TransferStatus
import com.tailconnector.app.ui.components.PayloadCard
import com.tailconnector.app.ui.components.TargetList
import com.tailconnector.app.ui.components.TransferCard
import kotlinx.coroutines.delay

@Composable
fun ShareSheet(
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
private fun SheetColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        content()
    }
}

@Composable
private fun TransferProgressSheetContent(
    state: TransferProgressState?,
    onBackground: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit
) {
    SheetColumn {
        if (state == null) {
            Text("Starting transfer…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            TransferCard(state) {}
            if (state.isActive) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = onBackground,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                    ) {
                        Text("Run in background")
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Cancel")
                    }
                }
            } else {
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.status == TransferStatus.COMPLETED) "Done" else "Close")
                }
            }
        }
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
    val isTextShare = fileLabels.isEmpty() && !sharedText.isNullOrEmpty()
    SheetColumn {
        if (isTextShare) {
            PayloadCard(
                icon = Icons.AutoMirrored.Rounded.Subject,
                title = "Text",
                subtitle = sharedText.orEmpty().take(300)
            )
            Button(
                onClick = { onSyncTextToClipboard(sharedText.orEmpty()) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Sync to Tailnet clipboard", fontWeight = FontWeight.SemiBold)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                HorizontalDivider(modifier = Modifier.weight(1f))
                Text(
                    text = "or send as a text file",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
                HorizontalDivider(modifier = Modifier.weight(1f))
            }
        } else {
            val count = fileLabels.size
            PayloadCard(
                icon = Icons.Rounded.Description,
                title = if (count == 1) fileLabels.first() else "$count files",
                subtitle = if (count == 1) "Sent with Taildrop" else fileLabels.joinToString(", ")
            )
            Text("Send to", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }

        when {
            loading -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator()
            }
            targets.isEmpty() -> Text(
                text = errorMsg ?: "No devices to send to. Check that Tailscale is running.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
            else -> TargetList(targets = targets, emptyText = "", onPick = onPickFileTarget)
        }
    }
}
