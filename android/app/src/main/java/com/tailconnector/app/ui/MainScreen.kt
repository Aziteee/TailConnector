@file:OptIn(ExperimentalMaterial3Api::class)

package com.tailconnector.app.ui

import android.content.Context
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncDisabled
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailconnector.app.BuildConfig
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.FileTarget
import com.tailconnector.app.ui.components.ContentMaxWidth
import com.tailconnector.app.ui.components.EmptyState
import com.tailconnector.app.ui.components.GroupCard
import com.tailconnector.app.ui.components.IconTile
import com.tailconnector.app.ui.components.InsetDivider
import com.tailconnector.app.ui.components.OsAvatar
import com.tailconnector.app.ui.components.PayloadCard
import com.tailconnector.app.ui.components.SectionHeader
import com.tailconnector.app.ui.components.StatusDot
import com.tailconnector.app.ui.components.TargetList
import com.tailconnector.app.ui.components.TransferCard
import com.tailconnector.app.ui.components.contentInset
import com.tailconnector.app.ui.theme.statusColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Everything the main screen can trigger. The activity implements these against the repositories. */
data class MainActions(
    val onRefresh: () -> Unit,
    val refreshTargets: suspend () -> List<FileTarget>,
    val onToggleSync: (Boolean) -> Unit,
    val onTogglePeer: (String) -> Unit,
    val onStartTransfer: (FileTarget, List<Uri>) -> Unit,
    val onPullClipboard: () -> Unit,
    val onCancelTransfer: () -> Unit,
    val onDismissTransfer: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenDaemonSettings: () -> Unit,
    val onRequestBatteryExemption: () -> Unit,
    val onInstallModule: () -> Unit
)

private data class PendingSend(val uris: List<Uri>, val names: List<String>, val targets: List<FileTarget>)

@Composable
fun MainScreen(
    state: MainUiState,
    actions: MainActions,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val overview = state.toOverview()
    val peers = state.toPeerItems()
    val activity = state.toActivity()
    var pendingSend by remember { mutableStateOf<PendingSend?>(null) }
    var expandedOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // Problems expand the diagnostics by default; a manual toggle always wins afterwards.
    val checksExpanded = expandedOverride ?: overview.checks.any { it.state == CheckState.BAD }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val targets = actions.refreshTargets()
            val names = withContext(Dispatchers.IO) { uris.map { queryDisplayName(context, it) } }
            pendingSend = PendingSend(uris, names, targets)
        }
    }

    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    // The list is a centred column; line the app bar up with it on wide screens.
    val inset = contentInset()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "TailConnector",
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = inset)
                    )
                },
                actions = {
                    Row(modifier = Modifier.padding(end = inset)) {
                        IconButton(onClick = actions.onRefresh, enabled = !state.refreshing) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
                        }
                        IconButton(onClick = actions.onOpenSettings) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                        }
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = actions.onRefresh,
                modifier = Modifier
                    .widthIn(max = ContentMaxWidth)
                    .fillMaxSize()
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    state.transferState?.let { transfer ->
                        item(key = "transfer") {
                            TransferCard(state = transfer) {
                                if (transfer.isActive) {
                                    TextButton(onClick = actions.onCancelTransfer) { Text("Cancel") }
                                } else {
                                    IconButton(onClick = actions.onDismissTransfer) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Dismiss")
                                    }
                                }
                            }
                        }
                    }

                    item(key = "status") {
                        StatusCard(overview = overview, onToggleSync = actions.onToggleSync)
                    }

                    item(key = "actions") {
                        PrimaryActions(
                            onSendFiles = { filePicker.launch(arrayOf("*/*")) },
                            onPullClipboard = actions.onPullClipboard
                        )
                    }

                    item(key = "connection") {
                        ConnectionCard(
                            overview = overview,
                            expanded = checksExpanded,
                            onToggleExpanded = { expandedOverride = !checksExpanded },
                            actions = actions
                        )
                    }

                    val module = state.daemonModuleState
                    if (module != null) {
                        val versionSuffix = module.moduleVersion.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""
                        if (module.pendingReboot) {
                            item(key = "reboot-notice") {
                                NoticeCard(
                                    icon = Icons.Rounded.SystemUpdate,
                                    title = "Reboot required",
                                    text = if (overview.nativeMode) {
                                        "Module update$versionSuffix is ready. Reboot your device to apply it."
                                    } else {
                                        "KernelSU module$versionSuffix is installed. Reboot your device to switch to the native daemon."
                                    }
                                )
                            }
                        } else if (!overview.nativeMode) {
                            item(key = "daemon-offer") {
                                DaemonOfferCard(module = module, busy = state.daemonBusy, onInstall = actions.onInstallModule)
                            }
                        }
                    }

                    item(key = "devices-header") {
                        SectionHeader(
                            title = "Devices",
                            trailing = if (peers.isEmpty()) null else ({
                                val ready = peers.count { it.reachable && it.syncEnabled }
                                Text(
                                    text = "$ready of ${peers.size} ready",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            })
                        )
                    }
                    item(key = "devices") {
                        if (peers.isEmpty()) {
                            GroupCard {
                                EmptyState(
                                    icon = Icons.Rounded.Devices,
                                    title = "No devices yet",
                                    subtitle = "Other devices on your Tailnet will show up here."
                                )
                            }
                        } else {
                            PeerListCard(peers = peers, onTogglePeer = actions.onTogglePeer)
                        }
                    }

                    item(key = "activity-header") { SectionHeader(title = "Recent activity") }
                    item(key = "activity") {
                        if (activity.isEmpty()) {
                            GroupCard {
                                EmptyState(
                                    icon = Icons.Rounded.History,
                                    title = "No activity yet",
                                    subtitle = "Clipboard events will show up here."
                                )
                            }
                        } else {
                            ActivityCard(entries = activity)
                        }
                    }

                    item(key = "footer") { Footer() }
                }
            }
        }
    }

    pendingSend?.let { send ->
        ModalBottomSheet(onDismissRequest = { pendingSend = null }) {
            val count = send.uris.size
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp)
            ) {
                Text(
                    text = if (count == 1) "Send file to…" else "Send $count files to…",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(12.dp))
                PayloadCard(
                    icon = Icons.Rounded.Description,
                    title = if (count == 1) send.names.first() else "$count files",
                    subtitle = if (count == 1) "Sent with Taildrop" else send.names.joinToString(", ")
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    text = "Choose a device",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                TargetList(
                    targets = send.targets,
                    emptyText = "No devices to send to. Check that Tailscale is running.",
                    onPick = { target ->
                        pendingSend = null
                        actions.onStartTransfer(target, send.uris)
                    }
                )
            }
        }
    }
}

/** The one-glance answer to "is sync working?": state, mode, and the on/off switch. */
@Composable
private fun StatusCard(overview: SyncOverview, onToggleSync: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val on = overview.health == SyncHealth.ON || overview.health == SyncHealth.DEGRADED
    val failed = overview.health == SyncHealth.FAILED
    val container = when {
        on -> scheme.primaryContainer
        failed -> scheme.errorContainer
        else -> scheme.surfaceContainerHigh
    }
    val content = when {
        on -> scheme.onPrimaryContainer
        failed -> scheme.onErrorContainer
        else -> scheme.onSurface
    }
    val badgeBg = when {
        on -> scheme.primary
        failed -> scheme.error
        else -> scheme.surfaceContainerHighest
    }
    val badgeFg = when {
        on -> scheme.onPrimary
        failed -> scheme.onError
        else -> scheme.onSurfaceVariant
    }
    val icon = when (overview.health) {
        SyncHealth.ON -> Icons.Rounded.Sync
        SyncHealth.DEGRADED -> Icons.Rounded.SyncProblem
        SyncHealth.FAILED -> Icons.Rounded.CloudOff
        SyncHealth.OFF -> Icons.Rounded.SyncDisabled
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        border = if (overview.health == SyncHealth.OFF) BorderStroke(1.dp, scheme.outlineVariant) else null
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, contentDescription = null, tint = badgeFg, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = overview.modeLabel.uppercase(Locale.getDefault()),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp,
                        color = content.copy(alpha = 0.75f)
                    )
                    Text(
                        text = overview.headline,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = overview.syncEnabled,
                    enabled = overview.syncSwitchEnabled,
                    onCheckedChange = onToggleSync,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = badgeBg,
                        checkedThumbColor = badgeFg,
                        uncheckedTrackColor = content.copy(alpha = 0.15f),
                        uncheckedThumbColor = content.copy(alpha = 0.5f),
                        uncheckedBorderColor = content.copy(alpha = 0.3f)
                    )
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = overview.detail,
                style = MaterialTheme.typography.bodyMedium,
                color = content.copy(alpha = 0.8f),
                modifier = Modifier.padding(start = 68.dp)
            )
        }
    }
}

@Composable
private fun PrimaryActions(onSendFiles: () -> Unit, onPullClipboard: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = onSendFiles, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Send files", fontWeight = FontWeight.SemiBold)
        }
        FilledTonalButton(onClick = onPullClipboard, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
            Icon(Icons.Rounded.ContentPasteGo, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Pull clipboard", fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Collapsible list of connection checks: one line when healthy, the full picture when not. */
@Composable
private fun ConnectionCard(
    overview: SyncOverview,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    actions: MainActions
) {
    val status = MaterialTheme.statusColors
    val scheme = MaterialTheme.colorScheme
    val bad = overview.checks.count { it.state == CheckState.BAD }
    val warnings = overview.checks.count { it.state == CheckState.WARN }
    val pending = overview.checks.any { it.state == CheckState.PENDING }
    val summary = when {
        bad > 0 -> if (bad == 1) "1 issue" else "$bad issues"
        warnings > 0 -> if (warnings == 1) "1 warning" else "$warnings warnings"
        pending -> "Checking…"
        else -> "All checks passed"
    }
    val summaryColor = when {
        bad > 0 -> status.bad
        warnings > 0 -> status.warn
        pending -> scheme.onSurfaceVariant
        else -> status.ok
    }
    val dotColor = when {
        bad > 0 -> status.bad
        warnings > 0 -> status.warn
        pending && overview.checks.none { it.state == CheckState.OK } -> status.idle
        else -> status.ok
    }

    GroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(dotColor, size = 10.dp)
            Spacer(Modifier.width(16.dp))
            Text(
                text = "Connection",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = summaryColor
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Collapse connection checks" else "Expand connection checks",
                tint = scheme.onSurfaceVariant
            )
        }
        AnimatedVisibility(visible = expanded, enter = expandVertically(), exit = shrinkVertically()) {
            Column {
                InsetDivider()
                overview.checks.forEach { check ->
                    val retry: (() -> Unit)? =
                        if (check.kind == CheckKind.ROOT && check.state != CheckState.OK) actions.onRefresh else null
                    val open: (() -> Unit)? = when (check.kind) {
                        CheckKind.DAEMON ->
                            if (check.state == CheckState.BAD) actions.onOpenDaemonSettings else null
                        CheckKind.BATTERY ->
                            if (check.state == CheckState.WARN) actions.onRequestBatteryExemption else null
                        else -> null
                    }
                    CheckRow(check = check, onRetry = retry, onOpen = open)
                    InsetDivider()
                }
                overview.lastError?.let { message ->
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = status.bad,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(16.dp))
                        Text(
                            text = "Last error: $message",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckRow(check: StatusCheck, onRetry: (() -> Unit)?, onOpen: (() -> Unit)?) {
    val status = MaterialTheme.statusColors
    val scheme = MaterialTheme.colorScheme
    val dotColor = when (check.state) {
        CheckState.OK -> status.ok
        CheckState.WARN -> status.warn
        CheckState.BAD -> status.bad
        CheckState.PENDING -> scheme.outline
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        StatusDot(dotColor, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(check.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(
                text = check.value,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
        }
        if (onRetry != null) {
            IconButton(onClick = onRetry) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Retry", tint = scheme.onSurfaceVariant)
            }
        } else if (onOpen != null) {
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun DaemonOfferCard(module: DaemonModuleState, busy: Boolean, onInstall: () -> Unit) {
    val text = if (module.ksuAvailable) {
        "Install the KernelSU module to run clipboard sync in a native daemon, with no background app service."
    } else {
        "Install the KernelSU module to run clipboard sync in a native daemon. KernelSU wasn't detected, but Magisk works too."
    }
    NoticeCard(
        icon = Icons.Rounded.Memory,
        title = "Switch to the native daemon",
        text = text,
        action = {
            FilledTonalButton(onClick = onInstall, enabled = !busy) {
                Text(if (busy) "Working…" else "Install module")
            }
        }
    )
}

/** Secondary card for notices and offers; lighter than the main groups so it never competes with them. */
@Composable
private fun NoticeCard(
    icon: ImageVector,
    title: String,
    text: String,
    action: (@Composable () -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconTile(
                    icon = icon,
                    containerColor = scheme.primaryContainer,
                    contentColor = scheme.onPrimaryContainer
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                }
            }
            if (action != null) {
                Spacer(Modifier.height(16.dp))
                action()
            }
        }
    }
}

@Composable
private fun PeerListCard(peers: List<PeerItem>, onTogglePeer: (String) -> Unit) {
    GroupCard {
        peers.forEachIndexed { index, peer ->
            PeerRow(peer = peer, onToggle = { onTogglePeer(peer.id) })
            if (index < peers.lastIndex) {
                InsetDivider(startIndent = 72.dp)
            }
        }
    }
}

@Composable
private fun PeerRow(peer: PeerItem, onToggle: () -> Unit) {
    val status = MaterialTheme.statusColors
    val scheme = MaterialTheme.colorScheme
    val (dotColor, statusText) = when {
        !peer.syncEnabled -> status.idle to "Sync paused"
        peer.reachable -> status.ok to "Ready"
        peer.online -> status.warn to "No daemon"
        else -> status.idle to "Offline"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OsAvatar(peer.os, dimmed = !peer.online)
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = peer.hostName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(dotColor, size = 6.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = listOfNotNull(statusText, peer.ipv4).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = peer.syncEnabled, onCheckedChange = { onToggle() })
    }
}

@Composable
private fun ActivityCard(entries: List<ActivityEntry>) {
    GroupCard {
        entries.forEachIndexed { index, entry ->
            ActivityRow(entry = entry)
            if (index < entries.lastIndex) {
                InsetDivider(startIndent = 64.dp)
            }
        }
    }
}

@Composable
private fun ActivityRow(entry: ActivityEntry) {
    val scheme = MaterialTheme.colorScheme
    val failed = !entry.ok || entry.direction == "ERR"
    val received = entry.direction == "IN"
    val sent = entry.direction == "OUT"
    val icon = when {
        failed -> Icons.Rounded.ErrorOutline
        received -> Icons.Rounded.Download
        sent -> Icons.Rounded.Upload
        else -> Icons.Rounded.History
    }
    val iconBg = if (failed) scheme.errorContainer else scheme.secondaryContainer
    val iconFg = if (failed) scheme.onErrorContainer else scheme.onSecondaryContainer
    val title = when {
        failed -> "Failed · ${entry.peerName}"
        received -> "Received from ${entry.peerName}"
        sent -> "Sent to ${entry.peerName}"
        else -> "${entry.direction} · ${entry.peerName}"
    }
    val context = LocalContext.current
    val timeLabel = remember(entry.timestampMs) { formatEventTime(context, entry.timestampMs) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top
    ) {
        IconTile(icon, containerColor = iconBg, contentColor = iconFg, size = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = entry.preview.ifBlank { "—" },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = timeLabel,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant
        )
    }
}

/** Time for today's events, otherwise the date — the year is never useful in a "recent" list. */
private fun formatEventTime(context: Context, timestampMs: Long): String {
    return if (DateUtils.isToday(timestampMs)) {
        DateUtils.formatDateTime(context, timestampMs, DateUtils.FORMAT_SHOW_TIME)
    } else {
        DateUtils.formatDateTime(
            context,
            timestampMs,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_ABBREV_MONTH
        )
    }
}

@Composable
private fun Footer() {
    Text(
        text = "TailConnector ${BuildConfig.VERSION_NAME}",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.outline,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
    )
}
