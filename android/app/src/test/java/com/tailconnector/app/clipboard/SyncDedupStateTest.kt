package com.tailconnector.app.clipboard

import com.tailconnector.app.data.ClipboardPayload
import com.tailconnector.app.data.normalizeImageMime
import com.tailconnector.app.data.percentDecodeHeader
import com.tailconnector.app.data.percentEncodeHeader
import com.tailconnector.app.data.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncDedupStateTest {

    @Test
    fun ignoresSelfOriginAndDuplicates() {
        val state = SyncDedupState(suppressionWindowMs = 800L)
        val selfPayload = ClipboardPayload.newText("self-1", "Pixel", "abc", 1000L)
        val selfDecision = state.onIncomingPayload(selfPayload, selfId = "self-1", syncEnabled = true, nowMs = 1000L)
        assertEquals(SyncDedupState.IncomingDecision.Ignored("self_origin"), selfDecision)

        val remotePayload = ClipboardPayload.newText("win-1", "DESKTOP", "hello", 1000L)
        assertEquals(
            SyncDedupState.IncomingDecision.Apply,
            state.onIncomingPayload(remotePayload, selfId = "self-1", syncEnabled = true, nowMs = 1100L)
        )
        // Same content immediately echoed back should not be re-broadcast or re-applied
        assertFalse(state.shouldBroadcastLocalText("hello", nowMs = 1200L))
        assertEquals(
            SyncDedupState.IncomingDecision.Ignored("duplicate"),
            state.onIncomingPayload(remotePayload, selfId = "self-1", syncEnabled = true, nowMs = 1300L)
        )

        // New local text is eligible for broadcast
        assertTrue(state.shouldBroadcastLocalText("new text", nowMs = 1400L))
        // Repeated identical local text is skipped
        assertFalse(state.shouldBroadcastLocalText("new text", nowMs = 1500L))
    }

    @Test
    fun imageHashDedupAndProtocolHelpersWork() {
        val state = SyncDedupState(suppressionWindowMs = 800L)
        val imgHash = sha256Hex(byteArrayOf(1, 2, 3, 4))
        assertEquals(
            SyncDedupState.IncomingDecision.Apply,
            state.onIncomingHash(imgHash, originDeviceId = "win-1", selfId = "self-1", syncEnabled = true, nowMs = 1000L)
        )
        assertFalse(state.shouldBroadcastLocalHash(imgHash, nowMs = 1100L))
        assertEquals(
            SyncDedupState.IncomingDecision.Ignored("duplicate"),
            state.onIncomingHash(imgHash, originDeviceId = "win-1", selfId = "self-1", syncEnabled = true, nowMs = 1200L)
        )
        val otherHash = sha256Hex(byteArrayOf(5, 6, 7, 8))
        assertTrue(state.shouldBroadcastLocalHash(otherHash, nowMs = 1300L))

        assertEquals("image/png", normalizeImageMime("IMAGE/PNG; charset=utf-8"))
        assertNull(normalizeImageMime("text/plain"))
        val encoded = percentEncodeHeader("我的手机 TB522FU")
        assertEquals("我的手机 TB522FU", percentDecodeHeader(encoded))
    }
}
