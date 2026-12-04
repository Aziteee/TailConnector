package com.tailconnector.app.tailscale

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.tailconnector.app.data.ActionResultDto
import com.tailconnector.app.data.DaemonConfigDto
import com.tailconnector.app.data.DaemonModuleState
import com.tailconnector.app.data.DaemonStatusResponse
import com.tailconnector.app.data.FileTarget
import com.tailconnector.app.data.RawFileTarget
import com.tailconnector.app.data.SettingsStore
import com.tailconnector.app.data.TailscalePeer
import com.tailconnector.app.data.TailscaleRawStatus
import com.tailconnector.app.data.TailscaleSnapshot
import com.tailconnector.app.root.ITailscaleBridge
import com.tailconnector.app.root.ITransferCallback
import com.tailconnector.app.root.TailscaleRootService
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class TailscaleRepository(
    private val appContext: Context,
    private val settingsStore: SettingsStore
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val bindMutex = Mutex()
    private val bindingInProgress = AtomicBoolean(false)

    @Volatile
    private var bridge: ITailscaleBridge? = null
    @Volatile
    private var pendingBind: CompletableDeferred<ITailscaleBridge?>? = null

    private val _rootGranted = MutableStateFlow<Boolean?>(null)
    val rootGranted: StateFlow<Boolean?> = _rootGranted.asStateFlow()

    private val _socketPath = MutableStateFlow<String?>(null)
    val socketPath: StateFlow<String?> = _socketPath.asStateFlow()

    private val _snapshot = MutableStateFlow(TailscaleSnapshot())
    val snapshot: StateFlow<TailscaleSnapshot> = _snapshot.asStateFlow()

    private val _fileTargets = MutableStateFlow<List<FileTarget>>(emptyList())
    val fileTargets: StateFlow<List<FileTarget>> = _fileTargets.asStateFlow()

    private val _daemonModuleState = MutableStateFlow<DaemonModuleState?>(null)
    val daemonModuleState: StateFlow<DaemonModuleState?> = _daemonModuleState.asStateFlow()

    private val _daemonStatus = MutableStateFlow<DaemonStatusResponse?>(null)
    val daemonStatus: StateFlow<DaemonStatusResponse?> = _daemonStatus.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = ITailscaleBridge.Stub.asInterface(service)
            bridge = stub
            bindingInProgress.set(false)
            pendingBind?.complete(stub)
            pendingBind = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridge = null
            bindingInProgress.set(false)
            pendingBind?.complete(null)
            pendingBind = null
        }
    }

    suspend fun ensureBridge(): ITailscaleBridge? = bindMutex.withLock {
        bridge?.let { if (it.asBinder().isBinderAlive) return@withLock it }

        val hasRoot = withContext(Dispatchers.IO) {
            Shell.getShell().isRoot
        }
        _rootGranted.value = hasRoot
        if (!hasRoot) {
            _lastError.value = "Root permission denied"
            return@withLock null
        }

        val deferred = CompletableDeferred<ITailscaleBridge?>()
        pendingBind = deferred
        if (bindingInProgress.compareAndSet(false, true)) {
            withContext(Dispatchers.Main) {
                RootService.bind(Intent(appContext, TailscaleRootService::class.java), connection)
            }
        }
        val bound = deferred.await()
        if (bound == null) {
            _lastError.value = "Failed to bind TailscaleRootService"
        }
        return@withLock bound
    }

    suspend fun refreshStatus(): TailscaleSnapshot = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext _snapshot.value
        try {
            val customPath = settingsStore.settings.value.customSocketPath
            val detected = b.detectSocketPath(customPath)
            _socketPath.value = detected.ifBlank { null }
            if (detected.isBlank()) {
                _lastError.value = "tailscaled.sock not found"
                return@withContext _snapshot.value
            }

            val statusRaw = b.getStatusJson(detected)
            val parsed = parseStatusJson(statusRaw)
            _snapshot.value = parsed
            _lastError.value = null

            val targetsRaw = b.getFileTargetsJson(detected)
            _fileTargets.value = parseFileTargetsJson(targetsRaw)
            parsed
        } catch (t: Throwable) {
            _lastError.value = t.message ?: t.javaClass.simpleName
            _snapshot.value
        }
    }

    suspend fun refreshFileTargets(): List<FileTarget> = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext emptyList()
        val customPath = settingsStore.settings.value.customSocketPath
        val detected = b.detectSocketPath(customPath)
        _socketPath.value = detected.ifBlank { null }
        if (detected.isBlank()) {
            _lastError.value = "tailscaled.sock not found"
            return@withContext emptyList()
        }
        val targetsRaw = b.getFileTargetsJson(detected)
        val targets = parseFileTargetsJson(targetsRaw)
        _fileTargets.value = targets
        _lastError.value = null
        targets
    }

    suspend fun refreshDaemonState(probePeers: Boolean = false): DaemonModuleState = withContext(Dispatchers.IO) {
        val b = ensureBridge()
        if (b == null) {
            val fallback = DaemonModuleState()
            _daemonModuleState.value = fallback
            _daemonStatus.value = null
            return@withContext fallback
        }
        return@withContext try {
            val raw = b.getDaemonModuleState()
            val modState = json.decodeFromString<DaemonModuleState>(raw)
            _daemonModuleState.value = modState

            if (modState.installed && modState.enabled && modState.running) {
                val method = if (probePeers) "POST" else "GET"
                val path = if (probePeers) "/control/refresh" else "/control/status"
                try {
                    val statusJson = b.daemonControlRequest(method, path, "{}")
                    _daemonStatus.value = json.decodeFromString<DaemonStatusResponse>(statusJson)
                } catch (_: Throwable) {
                    _daemonStatus.value = null
                }
            } else {
                _daemonStatus.value = null
            }
            modState
        } catch (t: Throwable) {
            val fallback = DaemonModuleState()
            _daemonModuleState.value = fallback
            _daemonStatus.value = null
            fallback
        }
    }

    suspend fun updateDaemonConfig(config: DaemonConfigDto): DaemonStatusResponse? = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext null
        val body = json.encodeToString(config)
        val respJson = b.daemonControlRequest("POST", "/control/config", body)
        val parsed = json.decodeFromString<DaemonStatusResponse>(respJson)
        _daemonStatus.value = parsed
        parsed
    }

    suspend fun daemonPullLatest(): Boolean = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext false
        val resp = b.daemonControlRequest("POST", "/control/pull", "{}")
        val pulled = JSONObject(resp).optBoolean("pulled", false)
        refreshDaemonState(probePeers = false)
        pulled
    }

    suspend fun daemonBroadcastText(text: String): Boolean = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext false
        val body = JSONObject().put("text", text).toString()
        b.daemonControlRequest("POST", "/control/broadcast", body)
        true
    }

    suspend fun controlDaemon(action: String): ActionResultDto = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext ActionResultDto(false, "Root bridge unavailable")
        val raw = b.runDaemonCtl(action)
        val result = json.decodeFromString<ActionResultDto>(raw)
        if (action == "start" || action == "restart") {
            delay(400)
        }
        refreshDaemonState(probePeers = (action == "start" || action == "restart"))
        result
    }

    suspend fun installBundledKsuModule(): ActionResultDto = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext ActionResultDto(false, "Root bridge unavailable")
        val outFile = File(appContext.cacheDir, "tailconnectord-ksu.zip")
        try {
            appContext.assets.open("tailconnectord-ksu.zip").use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            val raw = b.installKsuModule(outFile.absolutePath)
            val result = json.decodeFromString<ActionResultDto>(raw)
            refreshDaemonState(probePeers = false)
            result
        } catch (t: Throwable) {
            ActionResultDto(false, t.message ?: t.javaClass.simpleName)
        } finally {
            outFile.delete()
        }
    }

    suspend fun uninstallKsuModule(): ActionResultDto = withContext(Dispatchers.IO) {
        val b = ensureBridge() ?: return@withContext ActionResultDto(false, "Root bridge unavailable")
        val raw = b.uninstallKsuModule()
        val result = json.decodeFromString<ActionResultDto>(raw)
        refreshDaemonState(probePeers = false)
        result
    }

    suspend fun pushFile(
        transferId: String,
        targetStableId: String,
        fileName: String,
        pfd: ParcelFileDescriptor,
        totalBytes: Long,
        callback: ITransferCallback
    ) {
        val b = ensureBridge() ?: run {
            pfd.close()
            callback.onComplete(false, "Root bridge unavailable")
            return
        }
        val customPath = settingsStore.settings.value.customSocketPath
        val detected = _socketPath.value ?: b.detectSocketPath(customPath)
        if (detected.isBlank()) {
            pfd.close()
            callback.onComplete(false, "tailscaled.sock not found")
            return
        }
        b.pushFile(transferId, detected, targetStableId, fileName, pfd, totalBytes, callback)
    }

    fun cancelTransfer(transferId: String) {
        try {
            bridge?.cancelTransfer(transferId)
        } catch (_: Throwable) {
        }
    }

    fun parseStatusJson(raw: String): TailscaleSnapshot {
        val parsed = json.decodeFromString<TailscaleRawStatus>(raw)
        val selfNode = parsed.selfNode
        val selfIpv4 = firstIpv4(selfNode?.tailscaleIps ?: parsed.tailscaleIps)
        val peers = parsed.peer.values.map { node ->
            TailscalePeer(
                id = node.id,
                hostName = node.hostName,
                os = node.os,
                userId = node.userId,
                ipv4 = firstIpv4(node.tailscaleIps),
                online = node.online
            )
        }
        return TailscaleSnapshot(
            backendState = parsed.backendState,
            selfId = selfNode?.id.orEmpty(),
            selfName = selfNode?.hostName.orEmpty(),
            selfUserId = selfNode?.userId ?: 0L,
            selfIpv4 = selfIpv4,
            peers = peers
        )
    }

    fun parseFileTargetsJson(raw: String): List<FileTarget> {
        val parsed = json.decodeFromString<List<RawFileTarget>>(raw)
        return parsed.map { entry ->
            val node = entry.node
            val displayName = node.computedName.ifBlank {
                node.hostinfo?.hostname?.ifBlank { node.name.trimEnd('.') } ?: node.name.trimEnd('.')
            }
            val ipv4 = node.addresses
                .map { it.substringBefore('/') }
                .firstOrNull { isIpv4(it) }
            FileTarget(
                stableId = node.stableId,
                name = displayName,
                os = node.hostinfo?.os.orEmpty(),
                online = node.online,
                ipv4 = ipv4
            )
        }.sortedByDescending { it.online }
    }

    private fun firstIpv4(ips: List<String>): String? = ips.firstOrNull { isIpv4(it) }

    private fun isIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }
}
