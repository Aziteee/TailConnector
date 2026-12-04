package com.tailconnector.app.clipboard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tailconnector.app.BuildConfig
import com.tailconnector.app.R
import com.tailconnector.app.TailConnectorApp
import com.tailconnector.app.data.CONTENT_TYPE_TEXT
import com.tailconnector.app.data.ClipboardPayload
import com.tailconnector.app.data.ClipboardResponse
import com.tailconnector.app.data.DEFAULT_MAX_IMAGE_BYTES
import com.tailconnector.app.data.DeviceInfo
import com.tailconnector.app.data.HEADER_EVENT_ID
import com.tailconnector.app.data.HEADER_ORIGIN_DEVICE_ID
import com.tailconnector.app.data.HEADER_ORIGIN_DEVICE_NAME
import com.tailconnector.app.data.HEADER_SHA256
import com.tailconnector.app.data.HEADER_TIMESTAMP_MS
import com.tailconnector.app.data.PROTOCOL_VERSION
import com.tailconnector.app.data.SyncLogEntry
import com.tailconnector.app.data.TailscalePeer
import com.tailconnector.app.data.constantTimeEquals
import com.tailconnector.app.data.normalizeImageMime
import com.tailconnector.app.data.percentDecodeHeader
import com.tailconnector.app.data.percentEncodeHeader
import com.tailconnector.app.data.sha256Hex
import com.tailconnector.app.ui.MainActivity
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ClipboardSyncService : Service() {

    private data class LatestImageRecord(
        val eventId: String,
        val originDeviceId: String,
        val originDeviceName: String,
        val timestampMs: Long,
        val contentType: String,
        val sha256: String,
        val file: File
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val dedupState = SyncDedupState()
    private val isApplyingRemote = AtomicBoolean(false)
    @Volatile
    private var latestImageRecord: LatestImageRecord? = null

    private lateinit var clipboardManager: ClipboardManager
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkDebounceJob: Job? = null
    private var debounceJob: Job? = null
    private var serverEngine: CIOApplicationEngine? = null
    private var boundHostPort: Pair<String, Int>? = null
    private val serverMutex = Mutex()
    @Volatile
    private var lastStatusRefreshMs: Long = 0L

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isApplyingRemote.get()) return@OnPrimaryClipChangedListener
        val settings = TailConnectorApp.instance.settingsStore.settings.value
        if (!settings.syncEnabled) return@OnPrimaryClipChangedListener

        val clip = try {
            clipboardManager.primaryClip
        } catch (_: SecurityException) {
            addLog("ERR", "system", "Clipboard access denied (check LSPosed)", false)
            null
        } ?: return@OnPrimaryClipChangedListener

        if (ClipboardImageHelper.isFromRemoteClip(clip.description)) {
            return@OnPrimaryClipChangedListener
        }
        if (settings.respectSensitive && isSensitiveClip(clip.description)) {
            return@OnPrimaryClipChangedListener
        }

        val text = extractPlainTextOnly(clip)
        if (!text.isNullOrEmpty()) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(150)
                broadcastText(text)
            }
            return@OnPrimaryClipChangedListener
        }

        if (ClipboardImageHelper.hasImageUri(this, clip)) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(150)
                broadcastImage(clip)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Initializing..."))

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        scope.launch {
            refreshAndEnsureServer(probePeers = false)
        }
        registerNetworkWatcher()
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkRefresh()
            override fun onLost(network: Network) = scheduleNetworkRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                scheduleNetworkRefresh()
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Throwable) {
        }
    }

    private fun scheduleNetworkRefresh() {
        networkDebounceJob?.cancel()
        networkDebounceJob = scope.launch {
            delay(1000)
            refreshAndEnsureServer(probePeers = false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_SYNC -> {
                val store = TailConnectorApp.instance.settingsStore
                val next = !store.settings.value.syncEnabled
                store.update { it.copy(syncEnabled = next) }
                updateNotificationText()
            }
            ACTION_REFRESH -> {
                dedupState.clearPeerBackoff()
                scope.launch { refreshAndEnsureServer(probePeers = true) }
            }
            ACTION_PULL_LATEST -> {
                scope.launch { pullLatestFromPeers() }
            }
            ACTION_BROADCAST_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT)
                if (!text.isNullOrEmpty()) {
                    scope.launch { broadcastText(text) }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        networkCallback?.let { cb ->
            try {
                connectivityManager?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null
        try {
            clipboardManager.removePrimaryClipChangedListener(clipListener)
        } catch (_: Throwable) {
        }
        stopServer()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun refreshAndEnsureServer(probePeers: Boolean = false) {
        val app = TailConnectorApp.instance
        val snapshot = app.tailscaleRepository.refreshStatus()
        lastStatusRefreshMs = System.currentTimeMillis()
        val settings = app.settingsStore.settings.value
        val desiredIp = snapshot.selfIpv4
        val desired = if (desiredIp != null) desiredIp to settings.port else null

        serverMutex.withLock {
            if (desired != boundHostPort) {
                stopServer()
                if (desired != null) {
                    startServer(desired.first, desired.second)
                }
            }
        }
        updateNotificationText()
        if (probePeers) {
            probeOnlinePeers(snapshot.sameUserPeers(), settings.port, settings.token)
        }
    }

    private fun startServer(host: String, port: Int) {
        try {
            val engine = embeddedServer(CIO, port = port, host = host) {
                routing {
                    get("/v1/info") {
                        if (!authorizeCall(call)) return@get
                        val snap = TailConnectorApp.instance.tailscaleRepository.snapshot.value
                        val info = DeviceInfo(
                            protocolVersion = PROTOCOL_VERSION,
                            deviceId = snap.selfId.ifBlank { "unknown" },
                            deviceName = snap.selfName.ifBlank { Build.MODEL },
                            os = "android",
                            appVersion = BuildConfig.VERSION_NAME,
                            capabilities = listOf("text", "image")
                        )
                        call.respondText(json.encodeToString(info), ContentType.Application.Json)
                    }

                    get("/v1/clipboard/latest") {
                        if (!authorizeCall(call)) return@get
                        val latest = dedupState.getLatestPayload()
                        if (latest == null) {
                            call.respond(HttpStatusCode.NoContent)
                        } else {
                            call.respondText(json.encodeToString(latest), ContentType.Application.Json)
                        }
                    }

                    post("/v1/clipboard") {
                        if (!authorizeCall(call)) return@post
                        val settings = TailConnectorApp.instance.settingsStore.settings.value
                        val bodyText = call.receiveText()
                        if (bodyText.toByteArray(Charsets.UTF_8).size > settings.maxTextBytes + 4096) {
                            call.respond(HttpStatusCode.PayloadTooLarge)
                            return@post
                        }

                        val payload = try {
                            json.decodeFromString<ClipboardPayload>(bodyText)
                        } catch (_: Throwable) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }

                        if (payload.contentType != CONTENT_TYPE_TEXT) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }
                        if (payload.text.toByteArray(Charsets.UTF_8).size > settings.maxTextBytes) {
                            call.respond(HttpStatusCode.PayloadTooLarge)
                            return@post
                        }
                        if (sha256Hex(payload.text) != payload.sha256) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }

                        val snap = TailConnectorApp.instance.tailscaleRepository.snapshot.value
                        val remoteIp = call.request.origin.remoteHost
                        snap.peers.firstOrNull { it.ipv4 == remoteIp }?.let {
                            dedupState.clearPeerBackoff(it.id)
                        }

                        when (val decision = dedupState.onIncomingPayload(
                            payload = payload,
                            selfId = snap.selfId,
                            syncEnabled = settings.syncEnabled
                        )) {
                            is SyncDedupState.IncomingDecision.Ignored -> {
                                call.respondText(
                                    json.encodeToString(ClipboardResponse.ignored(decision.reason)),
                                    ContentType.Application.Json
                                )
                            }
                            SyncDedupState.IncomingDecision.Apply -> {
                                applyRemoteClipboard(payload)
                                call.respondText(
                                    json.encodeToString(ClipboardResponse.applied()),
                                    ContentType.Application.Json
                                )
                            }
                        }
                    }

                    get("/v1/clipboard/image/latest") {
                        if (!authorizeCall(call)) return@get
                        val record = latestImageRecord
                        if (record == null || !record.file.exists()) {
                            call.respond(HttpStatusCode.NoContent)
                            return@get
                        }
                        val bytes = record.file.readBytes()
                        call.response.header(HEADER_EVENT_ID, record.eventId)
                        call.response.header(HEADER_ORIGIN_DEVICE_ID, record.originDeviceId)
                        call.response.header(HEADER_ORIGIN_DEVICE_NAME, percentEncodeHeader(record.originDeviceName))
                        call.response.header(HEADER_TIMESTAMP_MS, record.timestampMs.toString())
                        call.response.header(HEADER_SHA256, record.sha256)
                        call.respondBytes(bytes, ContentType.parse(record.contentType), HttpStatusCode.OK)
                    }

                    post("/v1/clipboard/image") {
                        if (!authorizeCall(call)) return@post
                        val settings = TailConnectorApp.instance.settingsStore.settings.value
                        val maxImageBytes = settings.maxImageBytes.takeIf { it > 0 } ?: DEFAULT_MAX_IMAGE_BYTES
                        val mime = normalizeImageMime(call.request.header("Content-Type"))
                        if (mime == null) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }

                        val bodyBytes = readBodyBounded(call, maxImageBytes)
                        if (bodyBytes == null) {
                            call.respond(HttpStatusCode.PayloadTooLarge)
                            return@post
                        }
                        if (bodyBytes.isEmpty()) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }

                        val expectedSha = call.request.header(HEADER_SHA256)?.trim()?.lowercase().orEmpty()
                        val actualSha = sha256Hex(bodyBytes)
                        if (expectedSha.isEmpty() || expectedSha != actualSha) {
                            call.respond(HttpStatusCode.BadRequest)
                            return@post
                        }

                        val originDeviceId = call.request.header(HEADER_ORIGIN_DEVICE_ID)?.trim().orEmpty()
                        val originDeviceName = percentDecodeHeader(
                            call.request.header(HEADER_ORIGIN_DEVICE_NAME)?.trim().orEmpty()
                        ).ifBlank { "peer" }
                        val eventId = call.request.header(HEADER_EVENT_ID)?.trim()?.ifBlank { null }
                            ?: UUID.randomUUID().toString()
                        val timestampMs = call.request.header(HEADER_TIMESTAMP_MS)?.trim()?.toLongOrNull()
                            ?: System.currentTimeMillis()

                        val snap = TailConnectorApp.instance.tailscaleRepository.snapshot.value
                        val remoteIp = call.request.origin.remoteHost
                        snap.peers.firstOrNull { it.ipv4 == remoteIp }?.let {
                            dedupState.clearPeerBackoff(it.id)
                        }

                        when (val decision = dedupState.onIncomingHash(
                            sha256 = actualSha,
                            originDeviceId = originDeviceId,
                            selfId = snap.selfId,
                            syncEnabled = settings.syncEnabled
                        )) {
                            is SyncDedupState.IncomingDecision.Ignored -> {
                                call.respondText(
                                    json.encodeToString(ClipboardResponse.ignored(decision.reason)),
                                    ContentType.Application.Json
                                )
                            }
                            SyncDedupState.IncomingDecision.Apply -> {
                                val cachedFile = ClipboardImageHelper.saveImageToCache(
                                    this@ClipboardSyncService,
                                    bodyBytes,
                                    mime,
                                    actualSha
                                )
                                latestImageRecord = LatestImageRecord(
                                    eventId = eventId,
                                    originDeviceId = originDeviceId,
                                    originDeviceName = originDeviceName,
                                    timestampMs = timestampMs,
                                    contentType = mime,
                                    sha256 = actualSha,
                                    file = cachedFile
                                )
                                applyRemoteImage(cachedFile, mime, actualSha, originDeviceName, bodyBytes.size)
                                call.respondText(
                                    json.encodeToString(ClipboardResponse.applied()),
                                    ContentType.Application.Json
                                )
                            }
                        }
                    }
                }
            }
            engine.start(wait = false)
            serverEngine = engine
            boundHostPort = host to port
            _boundAddress.value = "$host:$port"
        } catch (t: Throwable) {
            _boundAddress.value = "Bind failed: ${t.message}"
        }
    }

    private fun stopServer() {
        try {
            serverEngine?.stop(200, 500)
        } catch (_: Throwable) {
        }
        serverEngine = null
        boundHostPort = null
        _boundAddress.value = null
    }

    private suspend fun authorizeCall(call: ApplicationCall): Boolean {
        val snap = TailConnectorApp.instance.tailscaleRepository.snapshot.value
        val remoteIp = call.request.origin.remoteHost
        if (!snap.isAuthorizedPeerIp(remoteIp)) {
            call.respond(HttpStatusCode.Forbidden)
            return false
        }

        val token = TailConnectorApp.instance.settingsStore.settings.value.token
        if (token.isNotEmpty()) {
            val auth = call.request.header("Authorization").orEmpty()
            val provided = auth.removePrefix("Bearer ")
            if (!auth.startsWith("Bearer ") || !constantTimeEquals(provided, token)) {
                call.respond(HttpStatusCode.Unauthorized)
                return false
            }
        }
        return true
    }

    private fun applyRemoteClipboard(payload: ClipboardPayload) {
        scope.launch(Dispatchers.Main) {
            isApplyingRemote.set(true)
            try {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("TailConnector", payload.text))
                addLog("IN", payload.originDeviceName, payload.text, true)
            } catch (t: Throwable) {
                addLog("ERR", payload.originDeviceName, "Failed to write clip: ${t.message}", false)
            } finally {
                scope.launch(Dispatchers.Main) {
                    delay(250)
                    isApplyingRemote.set(false)
                }
            }
        }
    }

    private fun applyRemoteImage(
        file: File,
        mime: String,
        sha256: String,
        originDeviceName: String,
        sizeBytes: Int
    ) {
        scope.launch(Dispatchers.Main) {
            isApplyingRemote.set(true)
            try {
                ClipboardImageHelper.writeImageToClipboard(
                    context = this@ClipboardSyncService,
                    file = file,
                    mime = mime,
                    fromRemote = true
                )
                addLog("IN", originDeviceName, ClipboardImageHelper.formatImageLog(mime, sizeBytes), true)
            } catch (t: Throwable) {
                addLog("ERR", originDeviceName, "Failed to write image clip: ${t.message}", false)
            } finally {
                scope.launch(Dispatchers.Main) {
                    delay(350)
                    isApplyingRemote.set(false)
                }
            }
        }
        ImageNotificationHelper.showSyncedImageNotification(
            context = this@ClipboardSyncService,
            file = file,
            mime = mime,
            sha256 = sha256,
            origin = originDeviceName
        )
    }

    private suspend fun readBodyBounded(call: ApplicationCall, maxBytes: Int): ByteArray? {
        val channel = call.receiveChannel()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = channel.readAvailable(buf, 0, buf.size)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) {
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    suspend fun broadcastImage(clip: ClipData) {
        val app = TailConnectorApp.instance
        val settings = app.settingsStore.settings.value
        if (!settings.syncEnabled) return
        val maxBytes = settings.maxImageBytes.takeIf { it > 0 } ?: DEFAULT_MAX_IMAGE_BYTES
        val extracted = ClipboardImageHelper.readImageFromClip(this, clip, maxBytes) ?: return

        var snap = app.tailscaleRepository.snapshot.value
        if (snap.selfId.isBlank() || System.currentTimeMillis() - lastStatusRefreshMs > 60_000L) {
            refreshAndEnsureServer(probePeers = false)
            snap = app.tailscaleRepository.snapshot.value
        }
        if (snap.selfId.isBlank()) return
        if (!dedupState.shouldBroadcastLocalHash(extracted.sha256)) return

        val selfName = snap.selfName.ifBlank { Build.MODEL }
        val nowMs = System.currentTimeMillis()
        val eventId = UUID.randomUUID().toString()
        val cachedFile = ClipboardImageHelper.saveImageToCache(
            this,
            extracted.bytes,
            extracted.mime,
            extracted.sha256
        )
        latestImageRecord = LatestImageRecord(
            eventId = eventId,
            originDeviceId = snap.selfId,
            originDeviceName = selfName,
            timestampMs = nowMs,
            contentType = extracted.mime,
            sha256 = extracted.sha256,
            file = cachedFile
        )

        val targets = snap.sameUserPeers().filter { peer ->
            peer.online &&
                !peer.ipv4.isNullOrBlank() &&
                !settings.ignoredDeviceIds.contains(peer.id) &&
                !dedupState.isPeerBackedOff(peer.id)
        }
        if (targets.isEmpty()) return

        val mediaType = extracted.mime.toMediaType()
        val encodedName = percentEncodeHeader(selfName)
        val logPreview = ClipboardImageHelper.formatImageLog(extracted.mime, extracted.bytes.size)

        targets.map { peer ->
            scope.async {
                val ipv4 = peer.ipv4 ?: return@async
                val reqBuilder = Request.Builder()
                    .url("http://$ipv4:${settings.port}/v1/clipboard/image")
                    .header(HEADER_EVENT_ID, eventId)
                    .header(HEADER_ORIGIN_DEVICE_ID, snap.selfId)
                    .header(HEADER_ORIGIN_DEVICE_NAME, encodedName)
                    .header(HEADER_TIMESTAMP_MS, nowMs.toString())
                    .header(HEADER_SHA256, extracted.sha256)
                    .post(extracted.bytes.toRequestBody(mediaType))
                if (settings.token.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                try {
                    okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            addLog("OUT", peer.hostName, logPreview, true)
                        } else {
                            addLog("ERR", peer.hostName, "HTTP ${resp.code} (image)", false)
                        }
                    }
                } catch (_: Throwable) {
                    dedupState.markPeerBackoff(peer.id)
                }
            }
        }.awaitAll()
    }

    suspend fun broadcastText(text: String) {
        val app = TailConnectorApp.instance
        val settings = app.settingsStore.settings.value
        if (!settings.syncEnabled) return
        if (text.toByteArray(Charsets.UTF_8).size > settings.maxTextBytes) return

        var snap = app.tailscaleRepository.snapshot.value
        if (snap.selfId.isBlank() || System.currentTimeMillis() - lastStatusRefreshMs > 60_000L) {
            refreshAndEnsureServer(probePeers = false)
            snap = app.tailscaleRepository.snapshot.value
        }
        if (snap.selfId.isBlank()) return
        if (!dedupState.shouldBroadcastLocalText(text)) return

        val payload = ClipboardPayload.newText(
            originDeviceId = snap.selfId,
            originDeviceName = snap.selfName.ifBlank { Build.MODEL },
            text = text
        )
        dedupState.recordOutgoingPayload(payload)

        val targets = snap.sameUserPeers().filter { peer ->
            peer.online &&
                !peer.ipv4.isNullOrBlank() &&
                !settings.ignoredDeviceIds.contains(peer.id) &&
                !dedupState.isPeerBackedOff(peer.id)
        }
        if (targets.isEmpty()) return

        val bodyJson = json.encodeToString(payload)
        targets.map { peer ->
            scope.async {
                val ipv4 = peer.ipv4 ?: return@async
                val reqBuilder = Request.Builder()
                    .url("http://$ipv4:${settings.port}/v1/clipboard")
                    .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                if (settings.token.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.token}")
                }
                try {
                    okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            addLog("OUT", peer.hostName, text, true)
                        } else {
                            addLog("ERR", peer.hostName, "HTTP ${resp.code}", false)
                        }
                    }
                } catch (_: Throwable) {
                    dedupState.markPeerBackoff(peer.id)
                }
            }
        }.awaitAll()
    }

    suspend fun pullLatestFromPeers(): Boolean {
        val app = TailConnectorApp.instance
        val settings = app.settingsStore.settings.value
        val snap = app.tailscaleRepository.snapshot.value
        val targets = snap.sameUserPeers().filter {
            it.online && !it.ipv4.isNullOrBlank() && !settings.ignoredDeviceIds.contains(it.id)
        }

        var newest: ClipboardPayload? = null
        for (peer in targets) {
            val ipv4 = peer.ipv4 ?: continue
            val reqBuilder = Request.Builder()
                .url("http://$ipv4:${settings.port}/v1/clipboard/latest")
                .get()
            if (settings.token.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer ${settings.token}")
            }
            try {
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 200) {
                        val body = resp.body?.string() ?: return@use
                        val candidate = json.decodeFromString<ClipboardPayload>(body)
                        if (newest == null || candidate.timestampMs > newest!!.timestampMs) {
                            newest = candidate
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val chosen = newest ?: return false
        val decision = dedupState.onIncomingPayload(chosen, snap.selfId, settings.syncEnabled)
        if (decision is SyncDedupState.IncomingDecision.Apply) {
            applyRemoteClipboard(chosen)
            return true
        }
        return false
    }

    private suspend fun probeOnlinePeers(peers: List<TailscalePeer>, port: Int, token: String) {
        val activeMap = mutableMapOf<String, Boolean>()
        peers.filter { it.online && !it.ipv4.isNullOrBlank() }.map { peer ->
            scope.async {
                val ipv4 = peer.ipv4 ?: return@async
                val reqBuilder = Request.Builder()
                    .url("http://$ipv4:$port/v1/info")
                    .get()
                if (token.isNotEmpty()) {
                    reqBuilder.header("Authorization", "Bearer $token")
                }
                val reachable = try {
                    okHttpClient.newCall(reqBuilder.build()).execute().use { it.isSuccessful }
                } catch (_: Throwable) {
                    false
                }
                synchronized(activeMap) {
                    activeMap[peer.id] = reachable
                }
            }
        }.awaitAll()
        _peerReachable.value = activeMap
    }

    private fun isSensitiveClip(description: ClipDescription?): Boolean {
        if (description == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = description.extras
            if (extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
                return true
            }
        }
        return false
    }

    private fun extractPlainTextOnly(clip: ClipData): String? {
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        // Strictly use item.text only; do NOT call coerceToText() which stringifies content:// image URIs.
        return item.text?.toString()
    }

    private fun addLog(direction: String, peerName: String, rawText: String, ok: Boolean) {
        val preview = rawText.replace('\n', ' ').take(60)
        val entry = SyncLogEntry(
            timestampMs = System.currentTimeMillis(),
            direction = direction,
            peerName = peerName,
            preview = preview,
            ok = ok
        )
        val updated = (listOf(entry) + _syncLogs.value).take(20)
        _syncLogs.value = updated
    }

    private fun updateNotificationText() {
        val settings = TailConnectorApp.instance.settingsStore.settings.value
        val ip = _boundAddress.value ?: "Waiting for Tailscale IP"
        val status = if (settings.syncEnabled) "Sync ON · $ip" else "Paused · $ip"
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Clipboard Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background Tailscale clipboard synchronization"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClipboardSyncService::class.java).setAction(ACTION_TOGGLE_SYNC),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val syncEnabled = TailConnectorApp.instance.settingsStore.settings.value.syncEnabled
        val toggleLabel = if (syncEnabled) "Pause" else "Resume"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tailconnector)
            .setContentTitle("TailConnector")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, toggleLabel, toggleIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "clipboard_sync_channel"
        private const val NOTIFICATION_ID = 1001
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val ACTION_TOGGLE_SYNC = "com.tailconnector.app.action.TOGGLE_SYNC"
        const val ACTION_REFRESH = "com.tailconnector.app.action.REFRESH"
        const val ACTION_PULL_LATEST = "com.tailconnector.app.action.PULL_LATEST"
        const val ACTION_BROADCAST_TEXT = "com.tailconnector.app.action.BROADCAST_TEXT"
        const val EXTRA_TEXT = "extra_text"

        @Volatile
        var instance: ClipboardSyncService? = null
            private set

        private val _boundAddress = MutableStateFlow<String?>(null)
        val boundAddress: StateFlow<String?> = _boundAddress.asStateFlow()

        private val _peerReachable = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        val peerReachable: StateFlow<Map<String, Boolean>> = _peerReachable.asStateFlow()

        private val _syncLogs = MutableStateFlow<List<SyncLogEntry>>(emptyList())
        val syncLogs: StateFlow<List<SyncLogEntry>> = _syncLogs.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, ClipboardSyncService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ClipboardSyncService::class.java))
        }
    }
}
