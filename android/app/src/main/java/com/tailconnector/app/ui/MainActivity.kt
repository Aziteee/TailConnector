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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.data.DaemonConfigDto
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.DaemonStatusResponse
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
                    onPullLatestAppFallback = {
                        startService(
                            Intent(this, ClipboardSyncService::class.java)
                                .setAction(ClipboardSyncService.ACTION_PULL_LATEST)
                        )
                    },
                    onRefreshAppFallback = {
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
    onPullLatestAppFallback: () -> Unit,
    onRefreshAppFallback: () -> Unit
) {
    val context = LocalContext.current
    val app = TailConnectorApp.instance
    val settings by app.settingsStore.settings.collectAsState()
    val snapshot by app.tailscaleRepository.snapshot.collectAsState()
    val fileTargets by app.tailscaleRepository.fileTargets.collectAsState()
    val rootGranted by app.tailscaleRepository.rootGranted.collectAsState()
    val socketPath by app.tailscaleRepository.socketPath.collectAsState()
    val lastError by app.tailscaleRepository.lastError.collectAsState()
    val daemonModuleState by app.tailscaleRepository.daemonModuleState.collectAsState()
    val daemonStatus by app.tailscaleRepository.daemonStatus.collectAsState()
    val boundAddress by ClipboardSyncService.boundAddress.collectAsState()
    val peerReachable by ClipboardSyncService.peerReachable.collectAsState()
    val syncLogs by ClipboardSyncService.syncLogs.collectAsState()
    val transferState by FileTransferService.transferState.collectAsState()

    val scope = rememberCoroutineScope()
    val xposedActive = remember { XposedStatus.isModuleActive() }
    var showSettings by remember { mutableStateOf(false) }
    var pendingSendUris by remember { mutableStateOf<List<Uri>?>(null) }
    var moduleActionDialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busyModuleOp by remember { mutableStateOf(false) }

    val nativeMode = daemonModuleState?.let { !it.shouldUseAppFallback } == true

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                app.tailscaleRepository.refreshFileTargets()
                pendingSendUris = uris
            }
        }
    }

    LaunchedEffect(Unit) {
        val modState = app.tailscaleRepository.refreshDaemonState(probePeers = true)
        if (modState.shouldUseAppFallback) {
            ClipboardSyncService.start(context)
            onRefreshAppFallback()
        } else {
            ClipboardSyncService.stop(context)
        }
        app.tailscaleRepository.refreshStatus()
    }

    LaunchedEffect(daemonModuleState?.shouldUseAppFallback) {
        val mod = daemonModuleState ?: return@LaunchedEffect
        if (mod.shouldUseAppFallback) {
            ClipboardSyncService.start(context)
        } else {
            ClipboardSyncService.stop(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("TailConnector") },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            val mod = app.tailscaleRepository.refreshDaemonState(probePeers = true)
                            if (mod.shouldUseAppFallback) {
                                onRefreshAppFallback()
                            }
                            app.tailscaleRepository.refreshStatus()
                        }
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
                DaemonModeCard(
                    moduleState = daemonModuleState,
                    daemonStatus = daemonStatus,
                    busy = busyModuleOp,
                    onControlDaemon = { action ->
                        scope.launch {
                            busyModuleOp = true
                            val res = app.tailscaleRepository.controlDaemon(action)
                            busyModuleOp = false
                            if (!res.ok) {
                                moduleActionDialog = "Daemon $action" to res.output
                            }
                        }
                    },
                    onInstallModule = {
                        scope.launch {
                            busyModuleOp = true
                            val res = app.tailscaleRepository.installBundledKsuModule()
                            busyModuleOp = false
                            val title = if (res.ok) "KernelSU Module Installed" else "Install Failed"
                            val detail = buildString {
                                append(res.output.ifBlank { if (res.ok) "Installed successfully." else "Unknown error" })
                                if (res.ok) {
                                    append("\n\nReboot your device to activate the Native Root Daemon.")
                                }
                            }
                            moduleActionDialog = title to detail
                        }
                    },
                    onUninstallModule = {
                        scope.launch {
                            busyModuleOp = true
                            val res = app.tailscaleRepository.uninstallKsuModule()
                            busyModuleOp = false
                            moduleActionDialog = (if (res.ok) "Module Uninstalled" else "Uninstall Failed") to
                                (res.output.ifBlank { "Done. Reboot recommended." })
                        }
                    }
                )
            }

            item {
                val effectiveSyncEnabled = if (nativeMode) {
                    daemonStatus?.config?.syncEnabled ?: true
                } else {
                    settings.syncEnabled
                }
                val effectiveBound = if (nativeMode) {
                    daemonStatus?.boundAddress
                } else {
                    boundAddress
                }
                val effectiveError = if (nativeMode) {
                    daemonStatus?.lastError ?: lastError
                } else {
                    lastError
                }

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
                                    text = effectiveBound?.let { "Listening on $it" } ?: "Not bound to Tailscale IP",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Switch(
                                checked = effectiveSyncEnabled,
                                enabled = !nativeMode || daemonStatus != null,
                                onCheckedChange = { enabled ->
                                    if (nativeMode) {
                                        val curCfg = daemonStatus?.config ?: return@Switch
                                        scope.launch {
                                            app.tailscaleRepository.updateDaemonConfig(curCfg.copy(syncEnabled = enabled))
                                        }
                                    } else {
                                        app.settingsStore.update { it.copy(syncEnabled = enabled) }
                                    }
                                }
                            )
                        }

                        StatusLine("LSPosed Hook", if (xposedActive) "Active (background clipboard enabled)" else "Inactive — enable in LSPosed (scope: android) & reboot")
                        if (nativeMode) {
                            StatusLine(
                                "IPC Bridge",
                                if (daemonStatus?.hookConnected == true) "system_server connected" else "Waiting for system_server hook"
                            )
                        }
                        StatusLine(
                            "Root & Socket",
                            when (rootGranted) {
                                true -> (daemonStatus?.tailscaleSocket ?: socketPath) ?: "Root granted, tailscaled.sock not found"
                                false -> "Root denied"
                                null -> "Checking root..."
                            }
                        )
                        StatusLine(
                            "Tailscale Node",
                            if (snapshot.selfIpv4 != null) "${snapshot.selfName} (${snapshot.selfIpv4}) · ${snapshot.backendState}" else snapshot.backendState
                        )
                        effectiveError?.let {
                            Text("Error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Send File(s)")
                            }
                            FilledTonalButton(onClick = {
                                if (nativeMode) {
                                    scope.launch {
                                        val ok = app.tailscaleRepository.daemonPullLatest()
                                        Toast.makeText(
                                            context,
                                            if (ok) "Applied latest remote clipboard" else "No newer clipboard available",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } else {
                                    onPullLatestAppFallback()
                                }
                            }) {
                                Icon(Icons.Default.ContentPasteGo, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Pull Clip")
                            }
                        }
                        if (!nativeMode) {
                            OutlinedButton(onClick = onRequestBatteryExemption) {
                                Text("Ignore Battery Optimization")
                            }
                        }
                    }
                }
            }

            item {
                Text("Tailnet Peers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            if (nativeMode && daemonStatus != null) {
                val ds = daemonStatus!!
                if (ds.peers.isEmpty()) {
                    item { Text("No peers found yet.", style = MaterialTheme.typography.bodyMedium) }
                } else {
                    items(ds.peers, key = { it.id }) { peer ->
                        val enabled = peer.id !in ds.config.ignoredDevices && peer.hostName !in ds.config.ignoredDevices
                        val reachable = ds.peerReachable[peer.id] == true
                        PeerRowCard(
                            hostName = peer.hostName,
                            os = peer.os,
                            ipv4 = peer.ipv4,
                            online = peer.online,
                            reachable = reachable,
                            enabled = enabled,
                            onToggle = {
                                scope.launch {
                                    val next = ds.config.ignoredDevices.toMutableList()
                                    if (peer.id in next) next.remove(peer.id) else next.add(peer.id)
                                    app.tailscaleRepository.updateDaemonConfig(ds.config.copy(ignoredDevices = next))
                                }
                            }
                        )
                    }
                }
            } else {
                val peers = snapshot.sameUserPeers()
                if (peers.isEmpty()) {
                    item { Text("No peers found yet.", style = MaterialTheme.typography.bodyMedium) }
                } else {
                    items(peers, key = { it.id }) { peer ->
                        val enabled = !settings.ignoredDeviceIds.contains(peer.id)
                        val reachable = peerReachable[peer.id] == true
                        PeerRowCard(
                            hostName = peer.hostName,
                            os = peer.os,
                            ipv4 = peer.ipv4,
                            online = peer.online,
                            reachable = reachable,
                            enabled = enabled,
                            onToggle = { app.settingsStore.togglePeerIgnored(peer.id) }
                        )
                    }
                }
            }

            item {
                Text("Recent Clipboard Events", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            if (nativeMode && daemonStatus != null) {
                val logs = daemonStatus!!.logs
                if (logs.isEmpty()) {
                    item { Text("No sync activity yet.", style = MaterialTheme.typography.bodySmall) }
                } else {
                    items(logs) { log ->
                        LogRowCard(log.timestampMs, log.direction, log.peerName, log.preview, log.ok)
                    }
                }
            } else {
                if (syncLogs.isEmpty()) {
                    item { Text("No sync activity yet.", style = MaterialTheme.typography.bodySmall) }
                } else {
                    items(syncLogs) { log ->
                        LogRowCard(log.timestampMs, log.direction, log.peerName, log.preview, log.ok)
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
            nativeMode = nativeMode,
            daemonConfig = daemonStatus?.config,
            onDismiss = { showSettings = false },
            onSaveAppFallback = {
                showSettings = false
                onRefreshAppFallback()
            },
            onSaveDaemon = { newCfg ->
                showSettings = false
                scope.launch {
                    app.tailscaleRepository.updateDaemonConfig(newCfg)
                    app.tailscaleRepository.refreshDaemonState(probePeers = true)
                }
            }
        )
    }

    moduleActionDialog?.let { (title, message) ->
        AlertDialog(
            onDismissRequest = { moduleActionDialog = null },
            title = { Text(title) },
            text = { Text(message, style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = { moduleActionDialog = null }) {
                    Text("OK")
                }
            }
        )
    }
}

@Composable
private fun DaemonModeCard(
    moduleState: DaemonModuleState?,
    daemonStatus: DaemonStatusResponse?,
    busy: Boolean,
    onControlDaemon: (String) -> Unit,
    onInstallModule: () -> Unit,
    onUninstallModule: () -> Unit
) {
    val nativeMode = moduleState?.let { !it.shouldUseAppFallback } == true
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (nativeMode) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (moduleState == null) {
                Text("Checking KernelSU Module...", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            } else if (nativeMode) {
                Text(
                    "Sync Mode: Native Root Daemon (KernelSU)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    "App background service is disabled — clipboard sync runs in native tailconnectord.",
                    style = MaterialTheme.typography.bodySmall
                )
                val statusStr = if (moduleState.running) {
                    "Running (PID ${moduleState.pid}) · ${moduleState.moduleVersion.ifBlank { "v0.1.0" }}"
                } else {
                    "Stopped"
                }
                StatusLine("Daemon Status", statusStr)
                daemonStatus?.let { ds ->
                    StatusLine("Daemon Version", ds.version)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (moduleState.running) {
                        OutlinedButton(enabled = !busy, onClick = { onControlDaemon("stop") }) {
                            Text("Stop")
                        }
                        FilledTonalButton(enabled = !busy, onClick = { onControlDaemon("restart") }) {
                            Text("Restart")
                        }
                    } else {
                        Button(enabled = !busy, onClick = { onControlDaemon("start") }) {
                            Text("Start Daemon")
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = onInstallModule) {
                        Text("Update Module")
                    }
                    TextButton(enabled = !busy, onClick = onUninstallModule) {
                        Text("Uninstall", color = MaterialTheme.colorScheme.error)
                    }
                }
            } else {
                Text(
                    "Sync Mode: App Foreground Service (Fallback)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (moduleState.pendingReboot) {
                    Text(
                        "KernelSU module (${moduleState.moduleVersion}) is staged. Reboot your device to activate Native Root Daemon mode.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        "Install the KernelSU module to move clipboard sync to a lightweight native root daemon so this App needs zero background presence.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(enabled = !busy, onClick = onInstallModule) {
                        Text(if (busy) "Installing..." else "Install KernelSU Module")
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerRowCard(
    hostName: String,
    os: String,
    ipv4: String?,
    online: Boolean,
    reachable: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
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
                    imageVector = if (online) Icons.Default.CloudDone else Icons.Default.CloudOff,
                    contentDescription = null,
                    tint = if (reachable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                )
                Column {
                    Text(hostName, fontWeight = FontWeight.Medium)
                    val serviceStatus = if (reachable) "TailConnector ready" else if (online) "Online (no daemon)" else "Offline"
                    Text(
                        "$os · ${ipv4 ?: "-"} · $serviceStatus",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Switch(checked = enabled, onCheckedChange = { onToggle() })
        }
    }
}

@Composable
private fun LogRowCard(
    timestampMs: Long,
    direction: String,
    peerName: String,
    preview: String,
    ok: Boolean
) {
    val timeStr = remember(timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                "[$timeStr] $direction · $peerName",
                style = MaterialTheme.typography.labelMedium,
                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Text(preview, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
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
private fun SettingsDialog(
    nativeMode: Boolean,
    daemonConfig: DaemonConfigDto?,
    onDismiss: () -> Unit,
    onSaveAppFallback: () -> Unit,
    onSaveDaemon: (DaemonConfigDto) -> Unit
) {
    val store = TailConnectorApp.instance.settingsStore
    val currentApp = store.settings.collectAsState().value

    var portText by remember {
        mutableStateOf((if (nativeMode && daemonConfig != null) daemonConfig.port else currentApp.port).toString())
    }
    var tokenText by remember {
        mutableStateOf(if (nativeMode && daemonConfig != null) daemonConfig.token else currentApp.token)
    }
    var socketText by remember {
        mutableStateOf(if (nativeMode && daemonConfig != null) daemonConfig.tailscaleSocket else currentApp.customSocketPath)
    }
    var respectSensitive by remember {
        mutableStateOf(if (nativeMode && daemonConfig != null) daemonConfig.respectSensitive else currentApp.respectSensitive)
    }
    var startOnBoot by remember { mutableStateOf(currentApp.startOnBoot) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (nativeMode) "Daemon Settings" else "Settings") },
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
                if (!nativeMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Start on boot", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = startOnBoot, onCheckedChange = { startOnBoot = it })
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val basePort = if (nativeMode && daemonConfig != null) daemonConfig.port else currentApp.port
                val parsedPort = portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: basePort
                if (nativeMode && daemonConfig != null) {
                    onSaveDaemon(
                        daemonConfig.copy(
                            port = parsedPort,
                            token = tokenText.trim(),
                            tailscaleSocket = socketText.trim(),
                            respectSensitive = respectSensitive
                        )
                    )
                } else {
                    store.update {
                        it.copy(
                            port = parsedPort,
                            token = tokenText.trim(),
                            customSocketPath = socketText.trim(),
                            respectSensitive = respectSensitive,
                            startOnBoot = startOnBoot
                        )
                    }
                    onSaveAppFallback()
                }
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
