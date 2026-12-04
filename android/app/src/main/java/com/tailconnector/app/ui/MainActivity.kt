package com.tailconnector.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentPasteGo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.data.FileTarget
import com.tailconnector.app.transfer.FileTransferService
import com.tailconnector.app.transfer.TransferFormatters
import com.tailconnector.app.transfer.TransferProgressState
import com.tailconnector.app.transfer.TransferStatus
import com.tailconnector.app.xposed.XposedStatus
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val requestNotificationPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        ClipboardSyncService.start(this)

        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                MainScreen(
                    onRequestBatteryExemption = { requestIgnoreBatteryOptimizations() },
                    onStartTransfer = { target, uris ->
                        FileTransferService.enqueue(this, target.stableId, target.name, uris)
                    },
                    onCancelTransfer = {
                        FileTransferService.cancelActive(this)
                    },
                    onPullLatest = {
                        startService(
                            Intent(this, ClipboardSyncService::class.java)
                                .setAction(ClipboardSyncService.ACTION_PULL_LATEST)
                        )
                    },
                    onRefreshService = {
                        startService(
                            Intent(this, ClipboardSyncService::class.java)
                                .setAction(ClipboardSyncService.ACTION_REFRESH)
                        )
                    }
                )
            }
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } else {
            Toast.makeText(this, "Already exempted from battery optimization", Toast.LENGTH_SHORT).show()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    onRequestBatteryExemption: () -> Unit,
    onStartTransfer: (FileTarget, List<Uri>) -> Unit,
    onCancelTransfer: () -> Unit,
    onPullLatest: () -> Unit,
    onRefreshService: () -> Unit
) {
    val app = TailConnectorApp.instance
    val settings by app.settingsStore.settings.collectAsState()
    val snapshot by app.tailscaleRepository.snapshot.collectAsState()
    val fileTargets by app.tailscaleRepository.fileTargets.collectAsState()
    val rootGranted by app.tailscaleRepository.rootGranted.collectAsState()
    val socketPath by app.tailscaleRepository.socketPath.collectAsState()
    val lastError by app.tailscaleRepository.lastError.collectAsState()
    val boundAddress by ClipboardSyncService.boundAddress.collectAsState()
    val peerReachable by ClipboardSyncService.peerReachable.collectAsState()
    val syncLogs by ClipboardSyncService.syncLogs.collectAsState()
    val transferState by FileTransferService.transferState.collectAsState()

    val scope = rememberCoroutineScope()
    val xposedActive = remember { XposedStatus.isModuleActive() }
    var showSettings by remember { mutableStateOf(false) }
    var pendingSendUris by remember { mutableStateOf<List<Uri>?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                app.tailscaleRepository.refreshFileTargets()
                pendingSendUris = uris
            }
        }
    }

    LaunchedEffect(Unit) {
        onRefreshService()
        app.tailscaleRepository.refreshStatus()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("TailConnector") },
                actions = {
                    IconButton(onClick = {
                        onRefreshService()
                        scope.launch { app.tailscaleRepository.refreshStatus() }
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            transferState?.let { activeTransfer ->
                item {
                    Spacer(Modifier.height(4.dp))
                    TransferProgressCard(
                        state = activeTransfer,
                        onCancel = onCancelTransfer,
                        onDismiss = { FileTransferService.clearFinishedState() }
                    )
                }
            }

            item {
                Spacer(Modifier.height(4.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("Clipboard Sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = boundAddress?.let { "Listening on $it" } ?: "Not bound to Tailscale IP",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Switch(
                                checked = settings.syncEnabled,
                                onCheckedChange = { enabled ->
                                    app.settingsStore.update { it.copy(syncEnabled = enabled) }
                                }
                            )
                        }

                        StatusLine("LSPosed Hook", if (xposedActive) "Active (background clipboard enabled)" else "Inactive — enable in LSPosed (scope: android) & reboot")
                        StatusLine(
                            "Root & Socket",
                            when (rootGranted) {
                                true -> socketPath ?: "Root granted, tailscaled.sock not found"
                                false -> "Root denied"
                                null -> "Checking root..."
                            }
                        )
                        StatusLine(
                            "Tailscale Node",
                            if (snapshot.selfIpv4 != null) "${snapshot.selfName} (${snapshot.selfIpv4}) · ${snapshot.backendState}" else snapshot.backendState
                        )
                        lastError?.let {
                            Text("Error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Send File(s)")
                            }
                            FilledTonalButton(onClick = onPullLatest) {
                                Icon(Icons.Default.ContentPasteGo, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Pull Clip")
                            }
                        }
                        OutlinedButton(onClick = onRequestBatteryExemption) {
                            Text("Ignore Battery Optimization")
                        }
                    }
                }
            }

            item {
                Text("Tailnet Peers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            val peers = snapshot.sameUserPeers()
            if (peers.isEmpty()) {
                item {
                    Text("No peers found yet.", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                items(peers, key = { it.id }) { peer ->
                    val enabled = !settings.ignoredDeviceIds.contains(peer.id)
                    val reachable = peerReachable[peer.id] == true
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (peer.online) Icons.Default.CloudDone else Icons.Default.CloudOff,
                                    contentDescription = null,
                                    tint = if (reachable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                )
                                Column {
                                    Text(peer.hostName, fontWeight = FontWeight.Medium)
                                    val serviceStatus = if (reachable) "TailConnector ready" else if (peer.online) "Online (no daemon)" else "Offline"
                                    Text(
                                        "${peer.os} · ${peer.ipv4 ?: "-"} · $serviceStatus",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            Switch(
                                checked = enabled,
                                onCheckedChange = { app.settingsStore.togglePeerIgnored(peer.id) }
                            )
                        }
                    }
                }
            }

            item {
                Text("Recent Clipboard Events", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            if (syncLogs.isEmpty()) {
                item {
                    Text("No sync activity yet.", style = MaterialTheme.typography.bodySmall)
                }
            } else {
                items(syncLogs) { log ->
                    val timeStr = remember(log.timestampMs) {
                        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestampMs))
                    }
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                "[$timeStr] ${log.direction} · ${log.peerName}",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (log.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                            Text(log.preview, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    pendingSendUris?.let { uris ->
        AlertDialog(
            onDismissRequest = { pendingSendUris = null },
            title = { Text("Send ${uris.size} file(s) via Taildrop") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (fileTargets.isEmpty()) {
                        Text("No Taildrop targets available.")
                    } else {
                        fileTargets.forEach { target ->
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    pendingSendUris = null
                                    onStartTransfer(target, uris)
                                }
                            ) {
                                Text("${target.name} (${target.os})${if (target.online) "" else " [offline]"}")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingSendUris = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showSettings) {
        SettingsDialog(
            onDismiss = { showSettings = false },
            onSaved = {
                showSettings = false
                onRefreshService()
            }
        )
    }
}

@Composable
private fun TransferProgressCard(
    state: TransferProgressState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val heading = when (state.status) {
                    TransferStatus.PREPARING -> "Preparing transfer to ${state.targetName}"
                    TransferStatus.TRANSFERRING -> "Sending (${state.fileIndex + 1}/${state.totalFiles}) → ${state.targetName}"
                    TransferStatus.COMPLETED -> "Sent ${state.succeededCount} file(s) → ${state.targetName}"
                    TransferStatus.FAILED -> "Transfer failed → ${state.targetName}"
                    TransferStatus.CANCELLED -> "Transfer cancelled"
                }
                Text(heading, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (state.isActive) {
                    TextButton(
                        onClick = onCancel,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Cancel")
                    }
                } else {
                    TextButton(onClick = onDismiss) {
                        Text("Dismiss")
                    }
                }
            }

            Text(
                text = state.fileName,
                style = MaterialTheme.typography.bodySmall,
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
            } else {
                state.errorMessage?.let { err ->
                    Text(
                        text = err,
                        color = if (state.status == TransferStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit, onSaved: () -> Unit) {
    val store = TailConnectorApp.instance.settingsStore
    val current = store.settings.collectAsState().value

    var portText by remember { mutableStateOf(current.port.toString()) }
    var tokenText by remember { mutableStateOf(current.token) }
    var socketText by remember { mutableStateOf(current.customSocketPath) }
    var respectSensitive by remember { mutableStateOf(current.respectSensitive) }
    var startOnBoot by remember { mutableStateOf(current.startOnBoot) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Sync Port") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = tokenText,
                    onValueChange = { tokenText = it },
                    label = { Text("Bearer Token (optional)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = socketText,
                    onValueChange = { socketText = it },
                    label = { Text("Custom tailscaled.sock (optional)") },
                    singleLine = true
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Skip sensitive/password clips", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = respectSensitive, onCheckedChange = { respectSensitive = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Start on boot", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = startOnBoot, onCheckedChange = { startOnBoot = it })
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val parsedPort = portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: current.port
                store.update {
                    it.copy(
                        port = parsedPort,
                        token = tokenText.trim(),
                        customSocketPath = socketText.trim(),
                        respectSensitive = respectSensitive,
                        startOnBoot = startOnBoot
                    )
                }
                onSaved()
            }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
