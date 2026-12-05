package com.tailconnector.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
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
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.clipboard.ClipboardSyncService
import com.tailconnector.app.transfer.FileTransferService
import com.tailconnector.app.ui.components.MessageDialog
import com.tailconnector.app.ui.components.UiMessage
import com.tailconnector.app.ui.theme.TailConnectorTheme
import com.tailconnector.app.xposed.XposedStatus
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val requestNotificationPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val batteryExempt = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            TailConnectorTheme {
                TailConnectorRoot(
                    batteryExempt = batteryExempt.value,
                    onRequestBatteryExemption = ::requestIgnoreBatteryOptimizations
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        batteryExempt.value = isIgnoringBatteryOptimizations()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun requestIgnoreBatteryOptimizations() {
        if (!isIgnoringBatteryOptimizations()) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "Couldn't open battery settings", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Already exempted from battery optimization", Toast.LENGTH_SHORT).show()
        }
    }
}

private enum class RootScreen { Main, Settings }

/**
 * Collects the repositories/services into a [MainUiState] and owns everything
 * that outlives one screen: navigation, refresh, and daemon operations.
 */
@Composable
private fun TailConnectorRoot(batteryExempt: Boolean, onRequestBatteryExemption: () -> Unit) {
    val context = LocalContext.current
    val app = TailConnectorApp.instance
    val repo = app.tailscaleRepository
    val store = app.settingsStore
    val settings by store.settings.collectAsState()
    val snapshot by repo.snapshot.collectAsState()
    val rootGranted by repo.rootGranted.collectAsState()
    val socketPath by repo.socketPath.collectAsState()
    val lastError by repo.lastError.collectAsState()
    val daemonModuleState by repo.daemonModuleState.collectAsState()
    val daemonStatus by repo.daemonStatus.collectAsState()
    val boundAddress by ClipboardSyncService.boundAddress.collectAsState()
    val peerReachable by ClipboardSyncService.peerReachable.collectAsState()
    val syncLogs by ClipboardSyncService.syncLogs.collectAsState()
    val transferState by FileTransferService.transferState.collectAsState()

    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val xposedActive = remember { XposedStatus.isModuleActive() }
    var refreshing by remember { mutableStateOf(false) }
    var daemonBusy by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<UiMessage?>(null) }
    var screen by rememberSaveable { mutableStateOf(RootScreen.Main) }

    val state = MainUiState(
        settings = settings,
        snapshot = snapshot,
        rootGranted = rootGranted,
        socketPath = socketPath,
        lastError = lastError,
        daemonModuleState = daemonModuleState,
        daemonStatus = daemonStatus,
        boundAddress = boundAddress,
        peerReachable = peerReachable,
        syncLogs = syncLogs,
        transferState = transferState,
        xposedActive = xposedActive,
        batteryExempt = batteryExempt,
        daemonBusy = daemonBusy,
        refreshing = refreshing
    )

    fun startFallbackService(action: String) {
        context.startService(
            Intent(context, ClipboardSyncService::class.java).setAction(action)
        )
    }

    fun refresh(showIndicator: Boolean) {
        scope.launch {
            if (showIndicator) refreshing = true
            try {
                val mod = repo.refreshDaemonState(probePeers = true)
                if (mod.shouldUseAppFallback) {
                    startFallbackService(ClipboardSyncService.ACTION_REFRESH)
                }
                repo.refreshStatus()
            } finally {
                if (showIndicator) refreshing = false
            }
        }
    }

    fun runDaemonOp(block: suspend () -> UiMessage?) {
        scope.launch {
            daemonBusy = true
            try {
                dialog = block()
            } finally {
                daemonBusy = false
            }
        }
    }

    // These read from the repository when invoked rather than closing over the composition's
    // snapshot, so a tap always acts on the latest config even when toggles overlap.
    fun toggleSync(enabled: Boolean) {
        if (repo.daemonModuleState.value?.shouldUseAppFallback == false) {
            val cfg = repo.daemonStatus.value?.config ?: return
            scope.launch { repo.updateDaemonConfig(cfg.copy(syncEnabled = enabled)) }
        } else {
            store.update { it.copy(syncEnabled = enabled) }
        }
    }

    fun togglePeer(peerId: String) {
        val ds = repo.daemonStatus.value
        if (repo.daemonModuleState.value?.shouldUseAppFallback == false && ds != null) {
            scope.launch {
                val latest = repo.daemonStatus.value ?: ds
                val peer = latest.peers.firstOrNull { it.id == peerId }
                val next = latest.config.ignoredDevices.toMutableList()
                if (peer != null && latest.isPeerIgnored(peer)) {
                    // Clear either form so the switch never gets stuck on a device ignored by name.
                    next.remove(peerId)
                    next.remove(peer.hostName)
                } else {
                    next.add(peerId)
                }
                repo.updateDaemonConfig(latest.config.copy(ignoredDevices = next))
            }
        } else {
            store.togglePeerIgnored(peerId)
        }
    }

    fun pullClipboard() {
        if (repo.daemonModuleState.value?.shouldUseAppFallback == false) {
            scope.launch {
                val ok = repo.daemonPullLatest()
                snackbarHostState.showSnackbar(
                    if (ok) "Applied the latest remote clipboard" else "No newer clipboard available"
                )
            }
        } else {
            startFallbackService(ClipboardSyncService.ACTION_PULL_LATEST)
        }
    }

    LaunchedEffect(Unit) { refresh(showIndicator = false) }

    val useFallback = daemonModuleState?.shouldUseAppFallback
    LaunchedEffect(useFallback) {
        when (useFallback) {
            true -> ClipboardSyncService.start(context)
            false -> ClipboardSyncService.stop(context)
            null -> Unit
        }
    }

    val installModule: () -> Unit = {
        runDaemonOp {
            val res = repo.installBundledKsuModule()
            UiMessage(
                title = if (res.ok) "Module installed" else "Install failed",
                message = buildString {
                    append(res.output.ifBlank { if (res.ok) "Installed successfully." else "Unknown error" })
                    if (res.ok) append("\n\nReboot your device to activate the Native Root Daemon.")
                }
            )
        }
    }

    val actions = MainActions(
        onRefresh = { refresh(showIndicator = true) },
        refreshTargets = { repo.refreshFileTargets() },
        onToggleSync = ::toggleSync,
        onTogglePeer = ::togglePeer,
        onStartTransfer = { target, uris ->
            FileTransferService.enqueue(context, target.stableId, target.name, uris)
        },
        onPullClipboard = ::pullClipboard,
        onCancelTransfer = { FileTransferService.cancelActive(context) },
        onDismissTransfer = { FileTransferService.clearFinishedState() },
        onOpenSettings = { screen = RootScreen.Settings },
        onOpenDaemonSettings = { screen = RootScreen.Settings },
        onRequestBatteryExemption = onRequestBatteryExemption,
        onInstallModule = installModule
    )

    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            val forward = targetState == RootScreen.Settings
            (
                slideInHorizontally(initialOffsetX = { if (forward) it / 4 else -it / 4 }) + fadeIn()
            ) togetherWith (
                slideOutHorizontally(targetOffsetX = { if (forward) -it / 4 else it / 4 }) + fadeOut()
            )
        },
        label = "rootScreen"
    ) { current ->
        when (current) {
            RootScreen.Main -> MainScreen(
                state = state,
                actions = actions,
                snackbarHostState = snackbarHostState
            )
            RootScreen.Settings -> SettingsScreen(
                nativeMode = state.nativeMode,
                daemonConfig = state.daemonStatus?.config,
                appSettings = state.settings,
                moduleState = state.daemonModuleState,
                daemonStatus = state.daemonStatus,
                batteryExempt = batteryExempt,
                daemonBusy = daemonBusy,
                onBack = { screen = RootScreen.Main },
                onSaveApp = { updated ->
                    store.update { updated }
                    screen = RootScreen.Main
                    startFallbackService(ClipboardSyncService.ACTION_REFRESH)
                },
                onSaveDaemon = { newCfg ->
                    screen = RootScreen.Main
                    scope.launch {
                        repo.updateDaemonConfig(newCfg)
                        repo.refreshDaemonState(probePeers = true)
                    }
                },
                onRequestBatteryExemption = onRequestBatteryExemption,
                onControlDaemon = { action ->
                    runDaemonOp {
                        val res = repo.controlDaemon(action)
                        if (res.ok) null else UiMessage("Daemon $action failed", res.output.ifBlank { "Unknown error" })
                    }
                },
                onInstallModule = installModule,
                onUninstallModule = {
                    runDaemonOp {
                        val res = repo.uninstallKsuModule()
                        UiMessage(
                            title = if (res.ok) "Module uninstalled" else "Uninstall failed",
                            message = res.output.ifBlank { "Done. Reboot recommended." }
                        )
                    }
                }
            )
        }
    }

    MessageDialog(message = dialog, onDismiss = { dialog = null })
}
