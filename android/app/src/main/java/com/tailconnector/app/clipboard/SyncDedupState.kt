package com.tailconnector.app.clipboard

import com.tailconnector.app.data.ClipboardPayload
import com.tailconnector.app.data.sha256Hex

class SyncDedupState(
    private val suppressionWindowMs: Long = 800L,
    private val peerBackoffMs: Long = 60_000L
) {
    private var lastHash: String? = null
    private var lastRemoteApplyMs: Long = 0L
    private var latestPayload: ClipboardPayload? = null
    private val peerBackoffUntil = mutableMapOf<String, Long>()

    @Synchronized
    fun onIncomingPayload(
        payload: ClipboardPayload,
        selfId: String,
        syncEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): IncomingDecision {
        val decision = onIncomingHash(
            sha256 = payload.sha256,
            originDeviceId = payload.originDeviceId,
            selfId = selfId,
            syncEnabled = syncEnabled,
            nowMs = nowMs
        )
        if (decision is IncomingDecision.Apply) {
            latestPayload = payload
        }
        return decision
    }

    @Synchronized
    fun onIncomingHash(
        sha256: String,
        originDeviceId: String,
        selfId: String,
        syncEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): IncomingDecision {
        if (selfId.isNotEmpty() && originDeviceId == selfId) {
            return IncomingDecision.Ignored("self_origin")
        }
        if (!syncEnabled) {
            return IncomingDecision.Ignored("sync_disabled")
        }
        if (lastHash == sha256) {
            return IncomingDecision.Ignored("duplicate")
        }
        lastHash = sha256
        lastRemoteApplyMs = nowMs
        return IncomingDecision.Apply
    }

    @Synchronized
    fun shouldBroadcastLocalText(
        text: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (text.isEmpty()) return false
        return shouldBroadcastLocalHash(sha256Hex(text), nowMs)
    }

    @Synchronized
    fun shouldBroadcastLocalHash(
        hash: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (hash.isEmpty()) return false
        if (lastHash == hash) {
            return false
        }
        if (nowMs - lastRemoteApplyMs <= suppressionWindowMs && lastHash == hash) {
            return false
        }
        lastHash = hash
        return true
    }

    @Synchronized
    fun recordOutgoingPayload(payload: ClipboardPayload) {
        lastHash = payload.sha256
        latestPayload = payload
    }

    @Synchronized
    fun getLatestPayload(): ClipboardPayload? = latestPayload

    @Synchronized
    fun markPeerBackoff(peerId: String, nowMs: Long = System.currentTimeMillis()) {
        peerBackoffUntil[peerId] = nowMs + peerBackoffMs
    }

    @Synchronized
    fun clearPeerBackoff(peerId: String? = null) {
        if (peerId == null) {
            peerBackoffUntil.clear()
        } else {
            peerBackoffUntil.remove(peerId)
        }
    }

    @Synchronized
    fun isPeerBackedOff(peerId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = peerBackoffUntil[peerId] ?: return false
        if (nowMs >= until) {
            peerBackoffUntil.remove(peerId)
            return false
        }
        return true
    }

    sealed class IncomingDecision {
        data object Apply : IncomingDecision()
        data class Ignored(val reason: String) : IncomingDecision()
    }
}
