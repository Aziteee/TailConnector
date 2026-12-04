package com.tailconnector.app.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID

const val PROTOCOL_VERSION = 1
const val CONTENT_TYPE_TEXT = "text/plain"
const val DEFAULT_PORT = 19876
const val DEFAULT_MAX_TEXT_BYTES = 1_048_576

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

fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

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
