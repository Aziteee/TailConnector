package com.tailconnector.app.clipboard

import com.tailconnector.app.data.ClipboardPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
