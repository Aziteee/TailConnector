package com.tailconnector.app.ui

import com.tailconnector.app.data.AppSettings
import com.tailconnector.app.data.DaemonConfigDto
import com.tailconnector.app.data.DaemonLogEntry
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.DaemonPeerDto
import com.tailconnector.app.data.DaemonStatusResponse
import com.tailconnector.app.data.SyncLogEntry
import com.tailconnector.app.data.TailscalePeer
import com.tailconnector.app.data.TailscaleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusOverviewTest {

    private val nativeModule = DaemonModuleState(
        installed = true,
        enabled = true,
        running = true,
        pid = 4242,
        moduleVersion = "0.1.0"
    )

    @Test
    fun moduleStateUnknownReportsCheckingWithoutDaemonOrBatteryChecks() {
        val overview = MainUiState().toOverview()

        assertFalse(overview.loaded)
        assertFalse(overview.nativeMode)
        assertEquals("Checking…", overview.modeLabel)
        assertEquals("Checking sync mode…", overview.detail)
        assertTrue(overview.checks.none { it.kind == CheckKind.DAEMON })
        assertTrue(overview.checks.none { it.kind == CheckKind.BATTERY })
        assertEquals(CheckState.PENDING, overview.checks.first { it.kind == CheckKind.ROOT }.state)
    }

    @Test
    fun appServiceModeListsBatteryCheckAndUsesAppSettingForSyncSwitch() {
        val overview = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = true,
            socketPath = "/data/adb/tailscale/run/tailscaled.sock",
            xposedActive = true,
            boundAddress = "100.64.0.1:19876"
        ).toOverview()

        assertTrue(overview.loaded)
        assertFalse(overview.nativeMode)
        assertEquals("App service", overview.modeLabel)
        assertEquals("App service · Listening on 100.64.0.1:19876", overview.detail)
        assertEquals(CheckState.WARN, overview.checks.first { it.kind == CheckKind.BATTERY }.state)
        assertTrue(overview.checks.none { it.kind == CheckKind.DAEMON })

        val healthy = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = true,
            batteryExempt = true,
            snapshot = TailscaleSnapshot(backendState = "Running", selfName = "phone", selfIpv4 = "100.64.0.1")
        ).toOverview()
        assertEquals(SyncHealth.ON, healthy.health)
        assertEquals("Clipboard sync is on", healthy.headline)
        assertTrue(healthy.checks.all { it.state == CheckState.OK })
    }

    @Test
    fun nativeModeReadsSyncSwitchAndChecksFromTheDaemon() {
        val status = DaemonStatusResponse(
            running = true,
            version = "0.2.0",
            hookConnected = true,
            boundAddress = "100.64.0.2:19876",
            backendState = "Running",
            config = DaemonConfigDto(syncEnabled = false),
            lastError = null
        )
        val overview = MainUiState(
            settings = AppSettings(syncEnabled = true),
            daemonModuleState = nativeModule,
            daemonStatus = status,
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = true,
            batteryExempt = false,
            lastError = "stale app error"
        ).toOverview()

        assertTrue(overview.nativeMode)
        assertFalse(overview.syncEnabled)
        assertTrue(overview.syncSwitchEnabled)
        assertEquals(SyncHealth.OFF, overview.health)
        assertEquals("Clipboard sync is off", overview.headline)
        assertEquals("Native daemon · Running · Listening on 100.64.0.2:19876", overview.detail)
        assertEquals("Running · PID 4242 · 0.1.0", overview.checks.first { it.kind == CheckKind.DAEMON }.value)
        assertEquals(CheckState.OK, overview.checks.first { it.kind == CheckKind.IPC }.state)
        assertTrue(overview.checks.none { it.kind == CheckKind.BATTERY })
        assertEquals("the app-level error still applies when the daemon reports none", "stale app error", overview.lastError)
        val daemonError = MainUiState(
            daemonModuleState = nativeModule,
            daemonStatus = status.copy(lastError = "daemon error"),
            lastError = "stale app error"
        ).toOverview()
        assertEquals("daemon error", daemonError.lastError)
    }

    @Test
    fun stoppedDaemonDisablesTheSyncSwitchAndBecomesTheHeadline() {
        val overview = MainUiState(
            daemonModuleState = nativeModule.copy(running = false, pid = 0),
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = true
        ).toOverview()

        assertTrue(overview.nativeMode)
        assertEquals(SyncHealth.FAILED, overview.health)
        assertEquals("Native daemon is stopped", overview.headline)
        assertEquals("a failure explains the next step instead of repeating the mode", "Start it from Settings › Native daemon.", overview.detail)
        assertFalse(overview.syncSwitchEnabled)
    }

    @Test
    fun rootDeniedBecomesTheHeadline() {
        val overview = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = false,
            xposedActive = true
        ).toOverview()

        assertEquals(SyncHealth.FAILED, overview.health)
        assertEquals("Root access denied", overview.headline)
        assertEquals("Grant root access to TailConnector, then refresh.", overview.detail)
    }

    @Test
    fun inactiveLsposedHookOnlyDegradesSync() {
        val overview = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = false,
            batteryExempt = true,
            snapshot = TailscaleSnapshot(backendState = "Running")
        ).toOverview()

        assertEquals(SyncHealth.DEGRADED, overview.health)
        assertEquals("Clipboard sync is on", overview.headline)
        assertEquals(CheckState.WARN, overview.checks.first { it.kind == CheckKind.LSPOSED }.state)
    }

    @Test
    fun tailscaleMustBeRunningButUnknownStateIsOnlyPending() {
        val base = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = true,
            batteryExempt = true
        )

        val stopped = base.copy(snapshot = TailscaleSnapshot(backendState = "Stopped")).toOverview()
        assertEquals(SyncHealth.FAILED, stopped.health)
        assertEquals("Tailscale is not running", stopped.headline)

        val unknown = base.copy(snapshot = TailscaleSnapshot(backendState = "Unknown")).toOverview()
        assertEquals("no status yet is not a problem by itself", SyncHealth.ON, unknown.health)
        assertEquals(CheckState.PENDING, unknown.checks.first { it.kind == CheckKind.TAILSCALE }.state)
    }

    @Test
    fun aRecordedErrorPreventsTheHeaderFromClaimingAllIsWell() {
        val base = MainUiState(
            daemonModuleState = DaemonModuleState(),
            rootGranted = true,
            socketPath = "/sock",
            xposedActive = true,
            batteryExempt = true,
            snapshot = TailscaleSnapshot(backendState = "Running")
        )
        assertEquals(SyncHealth.ON, base.toOverview().health)

        val degraded = base.copy(lastError = "LocalAPI GET /localapi/v0/status failed").toOverview()
        assertEquals(SyncHealth.DEGRADED, degraded.health)
        assertEquals("Clipboard sync is on", degraded.headline)
        assertEquals("LocalAPI GET /localapi/v0/status failed", degraded.lastError)

        val off = base
            .copy(settings = AppSettings(syncEnabled = false), lastError = "LocalAPI GET /localapi/v0/status failed")
            .toOverview()
        assertEquals("turning sync off outranks a lingering error", SyncHealth.OFF, off.health)
    }

    @Test
    fun peersComeFromDaemonConfigInNativeModeAndFromAppSettingsOtherwise() {
        val peers = listOf(
            DaemonPeerDto(id = "nA", hostName = "laptop", os = "windows", ipv4 = "100.64.0.10", online = true),
            DaemonPeerDto(id = "nB", hostName = "mac", os = "macOS", ipv4 = "100.64.0.11", online = true)
        )
        val nativeState = MainUiState(
            settings = AppSettings(ignoredDeviceIds = setOf("nA")),
            daemonModuleState = nativeModule,
            daemonStatus = DaemonStatusResponse(
                config = DaemonConfigDto(ignoredDevices = listOf("mac")),
                peers = peers,
                peerReachable = mapOf("nA" to true)
            ),
            peerReachable = mapOf("nA" to true, "nB" to true)
        )

        val nativeItems = nativeState.toPeerItems()
        assertEquals(2, nativeItems.size)
        assertTrue("nA is ignored only by the (irrelevant) app settings", nativeItems[0].syncEnabled)
        assertTrue(nativeItems[0].reachable)
        assertFalse("nB is ignored by host name", nativeItems[1].syncEnabled)
        assertFalse("fallback reachability must not be used in native mode", nativeItems[1].reachable)
        val daemonStatus = nativeState.daemonStatus!!
        assertTrue(daemonStatus.isPeerIgnored(peers[1]))
        assertFalse(daemonStatus.isPeerIgnored(peers[0]))

        val fallback = MainUiState(
            settings = AppSettings(ignoredDeviceIds = setOf("nA")),
            daemonModuleState = DaemonModuleState(),
            snapshot = TailscaleSnapshot(
                selfUserId = 7L,
                peers = listOf(
                    TailscalePeer("nA", "laptop", "windows", 7L, "100.64.0.10", true),
                    TailscalePeer("nC", "other-user", "linux", 9L, "100.64.0.12", true)
                )
            ),
            peerReachable = mapOf("nB" to true)
        )
        val fallbackItems = fallback.toPeerItems()
        assertEquals(1, fallbackItems.size)
        assertEquals("nA", fallbackItems[0].id)
        assertFalse(fallbackItems[0].syncEnabled)
        assertFalse(fallbackItems[0].reachable)
    }

    @Test
    fun activityComesFromTheMatchingSource() {
        val native = MainUiState(
            daemonModuleState = nativeModule,
            daemonStatus = DaemonStatusResponse(
                logs = listOf(DaemonLogEntry(1L, "IN", "laptop", "from daemon", true))
            ),
            syncLogs = listOf(SyncLogEntry(2L, "OUT", "laptop", "from app", true))
        )
        assertEquals(listOf("from daemon"), native.toActivity().map { it.preview })

        val fallback = native.copy(daemonModuleState = DaemonModuleState(), daemonStatus = null)
        assertEquals(listOf("from app"), fallback.toActivity().map { it.preview })
    }
}
