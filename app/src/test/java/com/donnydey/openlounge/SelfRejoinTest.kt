package com.donnydey.openlounge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 7 (Donny t6357u): this phone's own leg rejoining reads "Reconnecting… · m:ss" — the same rule as iOS OLSelfRejoinTests. */
class SelfRejoinTest {
    @Test fun ownRejoinIsReconnectingNotWaiting() {
        for (s in listOf(NativeCallFlow.Screen.ANSWERING, NativeCallFlow.Screen.JOINING, NativeCallFlow.Screen.CONNECTING, NativeCallFlow.Screen.ACTIVE)) {
            val t = NativeCallFlow.statusText(s, null, false, "Keiko Tanaka", selfRejoining = true, secs = 192)
            assertEquals("Reconnecting… · 3:12", t)
            assertFalse(t.contains("Waiting for"))
        }
        assertEquals("Reconnecting…", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null, false, "Keiko", selfRejoining = true))
        assertEquals("Reconnecting… · 0:05", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null, true, "Keiko", peerDropped = true, selfRejoining = true, secs = 5))
    }

    @Test fun firstJoinAndPeerStatesUnchanged() {
        assertEquals("Waiting for Keiko…", NativeCallFlow.statusText(NativeCallFlow.Screen.JOINING, null, false, "Keiko Tanaka"))
        assertEquals("Keiko disconnected · waiting", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null, true, "Keiko", peerDropped = true))
        assertEquals("Keiko left · waiting", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null, true, "Keiko", peerLeft = true))
    }

    @Test fun selfRejoiningRule() {
        assertTrue(NativeCallFlow.selfRejoining(link = true, hadMedia = true, mediaUp = false, failed = false))
        assertFalse(NativeCallFlow.selfRejoining(link = true, hadMedia = false, mediaUp = false, failed = false))
        assertFalse(NativeCallFlow.selfRejoining(link = true, hadMedia = true, mediaUp = true, failed = false))
        assertFalse(NativeCallFlow.selfRejoining(link = false, hadMedia = true, mediaUp = false, failed = false))
        assertFalse(NativeCallFlow.selfRejoining(link = true, hadMedia = true, mediaUp = false, failed = true))
        for (secs in listOf(0L, 1L, 61L, 3600L)) assertFalse(NativeCallFlow.reconnectingText(secs).contains("Connecting video"))
    }
}
