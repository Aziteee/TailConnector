package com.tailconnector.app.ui

import com.tailconnector.app.data.AppSettings
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.DaemonPeerDto
import com.tailconnector.app.data.DaemonStatusResponse
import com.tailconnector.app.data.SyncLogEntry
import com.tailconnector.app.data.TailscaleSnapshot
import com.tailconnector.app.transfer.TransferProgressState

/** Which connection check a [StatusCheck] is, so the UI can attach an action without matching on text. */
enum class CheckKind { DAEMON, ROOT, LSPOSED, IPC, TAILSCALE, BATTERY }

enum class CheckState { OK, WARN, BAD, PENDING }

/** Overall state of clipboard sync, listed from healthiest to least. */
enum class SyncHealth { ON, DEGRADED, FAILED, OFF }

data class StatusCheck(
    val kind: CheckKind,
    val label: String,
    val value: String,
    val state: CheckState,
    /** Shown as the headline when this is the first failing check. */
    val headlineWhenBad: String? = null,
    /** One line telling the user what to do about the failure. */
    val hintWhenBad: String? = null
)

data class SyncOverview(
    /** False until the KernelSU module state has been read. */
    val loaded: Boolean,
    val nativeMode: Boolean,
    val modeLabel: String,
    val headline: String,
    val detail: String,
    val health: SyncHealth,
    val syncEnabled: Boolean,
    val syncSwitchEnabled: Boolean,
    val lastError: String?,
    val checks: List<StatusCheck>
)

data class PeerItem(
    val id: String,
    val hostName: String,
    val os: String,
    val ipv4: String?,
    val online: Boolean,
    val reachable: Boolean,
    val syncEnabled: Boolean
)

data class ActivityEntry(
    val timestampMs: Long,
    val direction: String,
    val peerName: String,
    val preview: String,
    val ok: Boolean
)

/**
 * Everything the main screen renders. The activity collects this from the
 * repositories/services so the screen itself stays free of data sources.
 */
data class MainUiState(
    val settings: AppSettings = AppSettings(),
    val snapshot: TailscaleSnapshot = TailscaleSnapshot(),
    val rootGranted: Boolean? = null,
    val socketPath: String? = null,
    val lastError: String? = null,
    val daemonModuleState: DaemonModuleState? = null,
    val daemonStatus: DaemonStatusResponse? = null,
    val boundAddress: String? = null,
    val peerReachable: Map<String, Boolean> = emptyMap(),
    val syncLogs: List<SyncLogEntry> = emptyList(),
    val transferState: TransferProgressState? = null,
    val xposedActive: Boolean = false,
    val batteryExempt: Boolean = false,
    val daemonBusy: Boolean = false,
    val refreshing: Boolean = false
) {
    val nativeMode: Boolean
        get() = daemonModuleState?.shouldUseAppFallback == false
}

private const val TAILSCALE_RUNNING = "Running"
private const val TAILSCALE_UNKNOWN = "Unknown"

fun MainUiState.toOverview(): SyncOverview {
    val mod = daemonModuleState
    val nativeMode = this.nativeMode
    val ds = daemonStatus?.takeIf { nativeMode }
    val checks = ArrayList<StatusCheck>()

    if (mod != null && nativeMode) {
        if (mod.running) {
            val version = mod.moduleVersion.ifBlank { ds?.version.orEmpty() }
            checks += StatusCheck(
                CheckKind.DAEMON, "Native daemon",
                listOfNotNull("Running · PID ${mod.pid}", version.ifBlank { null }).joinToString(" · "),
                CheckState.OK
            )
        } else {
            checks += StatusCheck(
                CheckKind.DAEMON, "Native daemon", "Stopped",
                CheckState.BAD,
                headlineWhenBad = "Native daemon is stopped",
                hintWhenBad = "Start it from Settings › Native daemon."
            )
        }
        checks += if (ds?.hookConnected == true) {
            StatusCheck(CheckKind.IPC, "IPC bridge", "system_server connected", CheckState.OK)
        } else {
            StatusCheck(CheckKind.IPC, "IPC bridge", "Waiting for system_server hook", CheckState.WARN)
        }
    }

    checks += when (rootGranted) {
        true -> {
            val sock = ds?.tailscaleSocket ?: socketPath
            StatusCheck(
                CheckKind.ROOT, "Root access",
                sock ?: "Granted · tailscaled.sock not found",
                if (sock != null) CheckState.OK else CheckState.WARN
            )
        }
        false -> StatusCheck(
            CheckKind.ROOT, "Root access", "Denied · grant root access, then refresh",
            CheckState.BAD,
            headlineWhenBad = "Root access denied",
            hintWhenBad = "Grant root access to TailConnector, then refresh."
        )
        else -> StatusCheck(CheckKind.ROOT, "Root access", "Checking…", CheckState.PENDING)
    }

    checks += if (xposedActive) {
        StatusCheck(CheckKind.LSPOSED, "LSPosed hook", "Active", CheckState.OK)
    } else {
        StatusCheck(
            CheckKind.LSPOSED, "LSPosed hook",
            "Inactive · enable the module in LSPosed (scope: android) and reboot",
            CheckState.WARN
        )
    }

    val backend = ds?.backendState?.takeIf { it.isNotBlank() } ?: snapshot.backendState
    val backendRunning = backend == TAILSCALE_RUNNING
    val backendKnown = backend.isNotBlank() && backend != TAILSCALE_UNKNOWN
    val selfName = ds?.selfName?.takeIf { it.isNotBlank() } ?: snapshot.selfName
    val selfIp = ds?.selfIpv4 ?: snapshot.selfIpv4
    checks += StatusCheck(
        CheckKind.TAILSCALE, "Tailscale",
        when {
            backendRunning -> listOfNotNull(selfName.ifBlank { null }, selfIp, "Running").joinToString(" · ")
            !backendKnown -> "No status yet"
            else -> backend
        },
        when {
            backendRunning -> CheckState.OK
            !backendKnown -> CheckState.PENDING
            else -> CheckState.BAD
        },
        headlineWhenBad = if (backendKnown && !backendRunning) "Tailscale is not running" else null,
        hintWhenBad = if (backendKnown && !backendRunning) "Open Tailscale, connect, then refresh." else null
    )

    if (mod != null && !nativeMode) {
        checks += if (batteryExempt) {
            StatusCheck(CheckKind.BATTERY, "Battery", "Unrestricted", CheckState.OK)
        } else {
            StatusCheck(
                CheckKind.BATTERY, "Battery",
                "Optimized · Android may stop the sync service in the background",
                CheckState.WARN
            )
        }
    }

    val bad = checks.filter { it.state == CheckState.BAD }
    val warnings = checks.count { it.state == CheckState.WARN }
    val syncEnabled = if (nativeMode) ds?.config?.syncEnabled ?: true else settings.syncEnabled
    // The daemon's own error wins; otherwise whatever the app itself last hit still applies.
    val lastError = if (nativeMode) ds?.lastError ?: lastError else lastError
    val health = when {
        !syncEnabled -> SyncHealth.OFF
        bad.isNotEmpty() -> SyncHealth.FAILED
        warnings > 0 || lastError != null -> SyncHealth.DEGRADED
        else -> SyncHealth.ON
    }

    val modeLabel = when {
        mod == null -> "Checking…"
        nativeMode -> "Native daemon"
        else -> "App service"
    }
    val detail = when {
        mod == null -> "Checking sync mode…"
        nativeMode -> listOfNotNull(
            "Native daemon",
            if (mod.running) "Running" else "Stopped",
            ds?.boundAddress?.let { "Listening on $it" }
        ).joinToString(" · ")
        else -> listOfNotNull(
            "App service",
            boundAddress?.let { "Listening on $it" } ?: "Waiting for Tailscale IP"
        ).joinToString(" · ")
    }

    return SyncOverview(
        loaded = mod != null,
        nativeMode = nativeMode,
        modeLabel = modeLabel,
        headline = when (health) {
            SyncHealth.OFF -> "Clipboard sync is off"
            SyncHealth.FAILED -> bad.first().headlineWhenBad ?: "${bad.first().label} needs attention"
            else -> "Clipboard sync is on"
        },
        // When something is broken, the line under the headline says what to do instead of
        // repeating the mode, which the headline already implies.
        detail = if (health == SyncHealth.FAILED) bad.first().hintWhenBad ?: detail else detail,
        health = health,
        syncEnabled = syncEnabled,
        syncSwitchEnabled = !nativeMode || ds != null,
        lastError = lastError,
        checks = checks
    )
}

/** In native mode the daemon's config decides; otherwise the app's own ignored-device list does. */
fun MainUiState.toPeerItems(): List<PeerItem> {
    val ds = daemonStatus
    if (nativeMode && ds != null) {
        val ignored = ds.config.ignoredDevices
        return ds.peers.map { peer ->
            PeerItem(
                id = peer.id,
                hostName = peer.hostName,
                os = peer.os,
                ipv4 = peer.ipv4,
                online = peer.online,
                reachable = ds.peerReachable[peer.id] == true,
                syncEnabled = peer.id !in ignored && peer.hostName !in ignored
            )
        }
    }
    return snapshot.sameUserPeers().map { peer ->
        PeerItem(
            id = peer.id,
            hostName = peer.hostName,
            os = peer.os,
            ipv4 = peer.ipv4,
            online = peer.online,
            reachable = peerReachable[peer.id] == true,
            syncEnabled = !settings.ignoredDeviceIds.contains(peer.id)
        )
    }
}

fun MainUiState.toActivity(): List<ActivityEntry> {
    val ds = daemonStatus
    return if (nativeMode && ds != null) {
        ds.logs.map { ActivityEntry(it.timestampMs, it.direction, it.peerName, it.preview, it.ok) }
    } else {
        syncLogs.map { ActivityEntry(it.timestampMs, it.direction, it.peerName, it.preview, it.ok) }
    }
}

/** Mirrors [PeerItem.syncEnabled] for a daemon peer, which may be ignored by id or by host name. */
fun DaemonStatusResponse.isPeerIgnored(peer: DaemonPeerDto): Boolean =
    peer.id in config.ignoredDevices || peer.hostName in config.ignoredDevices
