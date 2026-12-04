package com.tailconnector.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID

const val PROTOCOL_VERSION = 1
const val CONTENT_TYPE_TEXT = "text/plain"
const val DEFAULT_PORT = 19876
const val DEFAULT_MAX_TEXT_BYTES = 1_048_576
const val DEFAULT_MAX_IMAGE_BYTES = 15_728_640

const val HEADER_EVENT_ID = "X-TC-Event-Id"
const val HEADER_ORIGIN_DEVICE_ID = "X-TC-Origin-Device-Id"
const val HEADER_ORIGIN_DEVICE_NAME = "X-TC-Origin-Device-Name"
const val HEADER_TIMESTAMP_MS = "X-TC-Timestamp-Ms"
const val HEADER_SHA256 = "X-TC-Sha256"

private val SUPPORTED_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

fun normalizeImageMime(raw: String?): String? {
    val mime = raw?.substringBefore(';')?.trim()?.lowercase() ?: return null
    return if (mime in SUPPORTED_IMAGE_MIMES) mime else null
}

fun percentEncodeHeader(input: String): String {
    val bytes = input.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(bytes.size)
    for (b in bytes) {
        val u = b.toInt() and 0xFF
        val isUnreserved = (u in 'A'.code..'Z'.code) ||
            (u in 'a'.code..'z'.code) ||
            (u in '0'.code..'9'.code) ||
            u == '-'.code || u == '_'.code || u == '.'.code || u == '~'.code
        if (isUnreserved) {
            sb.append(u.toChar())
        } else {
            sb.append("%%%02X".format(u))
        }
    }
    return sb.toString()
}

fun percentDecodeHeader(input: String): String {
    val bytes = input.toByteArray(Charsets.UTF_8)
    val out = ArrayList<Byte>(bytes.size)
    var i = 0
    while (i < bytes.size) {
        if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) {
            val hex = String(bytes, i + 1, 2, Charsets.US_ASCII)
            val parsed = hex.toIntOrNull(16)
            if (parsed != null) {
                out.add(parsed.toByte())
                i += 3
                continue
            }
        }
        out.add(bytes[i])
        i++
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

@Serializable
data class DeviceInfo(
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("os") val os: String,
    @SerialName("app_version") val appVersion: String,
    @SerialName("capabilities") val capabilities: List<String> = listOf("text")
)

@Serializable
data class ClipboardPayload(
    @SerialName("event_id") val eventId: String,
    @SerialName("origin_device_id") val originDeviceId: String,
    @SerialName("origin_device_name") val originDeviceName: String,
    @SerialName("timestamp_ms") val timestampMs: Long,
    @SerialName("content_type") val contentType: String,
    @SerialName("sha256") val sha256: String,
    @SerialName("text") val text: String
) {
    companion object {
        fun newText(
            originDeviceId: String,
            originDeviceName: String,
            text: String,
            timestampMs: Long = System.currentTimeMillis()
        ): ClipboardPayload = ClipboardPayload(
            eventId = UUID.randomUUID().toString(),
            originDeviceId = originDeviceId,
            originDeviceName = originDeviceName,
            timestampMs = timestampMs,
            contentType = CONTENT_TYPE_TEXT,
            sha256 = sha256Hex(text),
            text = text
        )
    }
}

@Serializable
data class ClipboardResponse(
    @SerialName("status") val status: String,
    @SerialName("reason") val reason: String? = null
) {
    companion object {
        fun applied() = ClipboardResponse(status = "applied", reason = null)
        fun ignored(reason: String) = ClipboardResponse(status = "ignored", reason = reason)
    }
}

@Serializable
data class TailscaleRawStatus(
    @SerialName("Version") val version: String = "",
    @SerialName("BackendState") val backendState: String = "",
    @SerialName("TailscaleIPs") val tailscaleIps: List<String> = emptyList(),
    @SerialName("Self") val selfNode: TailscaleRawNode? = null,
    @SerialName("Peer") val peer: Map<String, TailscaleRawNode> = emptyMap()
)

@Serializable
data class TailscaleRawNode(
    @SerialName("ID") val id: String = "",
    @SerialName("HostName") val hostName: String = "",
    @SerialName("DNSName") val dnsName: String = "",
    @SerialName("OS") val os: String = "",
    @SerialName("UserID") val userId: Long = 0L,
    @SerialName("TailscaleIPs") val tailscaleIps: List<String> = emptyList(),
    @SerialName("Online") val online: Boolean = false
)

@Serializable
data class RawFileTarget(
    @SerialName("Node") val node: RawFileTargetNode
)

@Serializable
data class RawFileTargetNode(
    @SerialName("StableID") val stableId: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("ComputedName") val computedName: String = "",
    @SerialName("Online") val online: Boolean = false,
    @SerialName("Addresses") val addresses: List<String> = emptyList(),
    @SerialName("Hostinfo") val hostinfo: RawHostinfo? = null
)

@Serializable
data class RawHostinfo(
    @SerialName("OS") val os: String = "",
    @SerialName("Hostname") val hostname: String = ""
)

data class TailscalePeer(
    val id: String,
    val hostName: String,
    val os: String,
    val userId: Long,
    val ipv4: String?,
    val online: Boolean
)

data class TailscaleSnapshot(
    val backendState: String = "Unknown",
    val selfId: String = "",
    val selfName: String = "",
    val selfUserId: Long = 0L,
    val selfIpv4: String? = null,
    val peers: List<TailscalePeer> = emptyList()
) {
    fun isAuthorizedPeerIp(ip: String?): Boolean {
        if (ip.isNullOrBlank() || selfUserId == 0L) return false
        return peers.any { it.userId == selfUserId && it.ipv4 == ip }
    }

    fun sameUserPeers(): List<TailscalePeer> {
        if (selfUserId == 0L) return emptyList()
        return peers.filter { it.userId == selfUserId }
    }
}

data class FileTarget(
    val stableId: String,
    val name: String,
    val os: String,
    val online: Boolean,
    val ipv4: String?
)

data class SyncLogEntry(
    val timestampMs: Long,
    val direction: String,
    val peerName: String,
    val preview: String,
    val ok: Boolean
)

@Serializable
data class DaemonModuleState(
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val pendingReboot: Boolean = false,
    val running: Boolean = false,
    val pid: Int = 0,
    val ksuAvailable: Boolean = false,
    val moduleVersion: String = ""
) {
    val shouldUseAppFallback: Boolean
        get() = !(installed && enabled)
}

@Serializable
data class DaemonConfigDto(
    @SerialName("port") val port: Int = DEFAULT_PORT,
    @SerialName("ipc_port") val ipcPort: Int = 19877,
    @SerialName("token") val token: String = "",
    @SerialName("sync_enabled") val syncEnabled: Boolean = true,
    @SerialName("respect_sensitive") val respectSensitive: Boolean = true,
    @SerialName("max_text_bytes") val maxTextBytes: Int = DEFAULT_MAX_TEXT_BYTES,
    @SerialName("max_image_bytes") val maxImageBytes: Int = DEFAULT_MAX_IMAGE_BYTES,
    @SerialName("tailscale_socket") val tailscaleSocket: String = "",
    @SerialName("ignored_devices") val ignoredDevices: List<String> = emptyList()
)

@Serializable
data class DaemonPeerDto(
    @SerialName("id") val id: String = "",
    @SerialName("host_name") val hostName: String = "",
    @SerialName("os") val os: String = "",
    @SerialName("ipv4") val ipv4: String? = null,
    @SerialName("online") val online: Boolean = false
)

@Serializable
data class DaemonLogEntry(
    @SerialName("timestamp_ms") val timestampMs: Long = 0L,
    @SerialName("direction") val direction: String = "",
    @SerialName("peer_name") val peerName: String = "",
    @SerialName("preview") val preview: String = "",
    @SerialName("ok") val ok: Boolean = true
)

@Serializable
data class DaemonStatusResponse(
    @SerialName("running") val running: Boolean = false,
    @SerialName("pid") val pid: Int = 0,
    @SerialName("version") val version: String = "",
    @SerialName("bound_address") val boundAddress: String? = null,
    @SerialName("hook_connected") val hookConnected: Boolean = false,
    @SerialName("tailscale_socket") val tailscaleSocket: String? = null,
    @SerialName("backend_state") val backendState: String = "",
    @SerialName("self_id") val selfId: String = "",
    @SerialName("self_name") val selfName: String = "",
    @SerialName("self_ipv4") val selfIpv4: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("config") val config: DaemonConfigDto = DaemonConfigDto(),
    @SerialName("peers") val peers: List<DaemonPeerDto> = emptyList(),
    @SerialName("peer_reachable") val peerReachable: Map<String, Boolean> = emptyMap(),
    @SerialName("logs") val logs: List<DaemonLogEntry> = emptyList()
)

@Serializable
data class ActionResultDto(
    val ok: Boolean = false,
    val output: String = ""
)

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

fun constantTimeEquals(a: String, b: String): Boolean {
    val ab = a.toByteArray(Charsets.UTF_8)
    val bb = b.toByteArray(Charsets.UTF_8)
    val maxLen = maxOf(ab.size, bb.size)
    var diff = ab.size xor bb.size
    for (i in 0 until maxLen) {
        val x = if (i < ab.size) ab[i].toInt() else 0
        val y = if (i < bb.size) bb[i].toInt() else 0
        diff = diff or (x xor y)
    }
    return diff == 0
}
