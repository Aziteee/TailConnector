package com.tailconnector.app.tailscale

import com.tailconnector.app.data.RawFileTarget
import com.tailconnector.app.data.TailscaleRawStatus
import com.tailconnector.app.data.TailscalePeer
import com.tailconnector.app.data.TailscaleSnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleParsingTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesStatusAndFileTargetsAndAuthorizesSameUserPeers() {
        val statusJson = """
            {
              "BackendState": "Running",
              "Self": {
                "ID": "nLN8jc1Jj221CNTRL",
                "HostName": "lenovo-tb522fu",
                "OS": "android",
                "UserID": 934588759259719,
                "TailscaleIPs": ["100.108.80.84", "fd7a::1"],
                "Online": true
              },
              "Peer": {
                "k1": {
                  "ID": "nrwmzDS4MF11CNTRL",
                  "HostName": "DESKTOP-JFRDKVR",
                  "OS": "windows",
                  "UserID": 934588759259719,
                  "TailscaleIPs": ["100.102.238.116"],
                  "Online": true
                },
                "k2": {
                  "ID": "nOther",
                  "HostName": "other-user",
                  "OS": "linux",
                  "UserID": 123,
                  "TailscaleIPs": ["100.90.90.90"],
                  "Online": true
                }
              }
            }
        """.trimIndent()

        val raw = json.decodeFromString<TailscaleRawStatus>(statusJson)
        val snap = TailscaleSnapshot(
            backendState = raw.backendState,
            selfId = raw.selfNode!!.id,
            selfName = raw.selfNode!!.hostName,
            selfUserId = raw.selfNode!!.userId,
            selfIpv4 = raw.selfNode!!.tailscaleIps.first(),
            peers = raw.peer.values.map {
                TailscalePeer(it.id, it.hostName, it.os, it.userId, it.tailscaleIps.firstOrNull(), it.online)
            }
        )

        assertTrue(snap.isAuthorizedPeerIp("100.102.238.116"))
        assertFalse(snap.isAuthorizedPeerIp("100.90.90.90"))
        assertEquals(1, snap.sameUserPeers().size)

        val targetsJson = """
            [
              {
                "Node": {
                  "StableID": "nrwmzDS4MF11CNTRL",
                  "Name": "desktop-jfrdkvr.tail3d6173.ts.net.",
                  "ComputedName": "desktop-jfrdkvr",
                  "Online": true,
                  "Addresses": ["100.102.238.116/32"],
                  "Hostinfo": { "OS": "windows", "Hostname": "DESKTOP-JFRDKVR" }
                }
              }
            ]
        """.trimIndent()
        val targets = json.decodeFromString<List<RawFileTarget>>(targetsJson)
        assertEquals("nrwmzDS4MF11CNTRL", targets.first().node.stableId)
        assertEquals("windows", targets.first().node.hostinfo?.os)
    }
}
