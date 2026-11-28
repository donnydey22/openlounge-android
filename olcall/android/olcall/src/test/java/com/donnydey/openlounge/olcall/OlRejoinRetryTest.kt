package com.donnydey.openlounge.olcall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OlRejoinRetryTest {
    @Test fun closeBeforeMediaHasThreeBoundedFreshCredentialRetries() {
        val delays = mutableListOf<Long>()
        var attempt = 0
        while (OlRejoinRetry.shouldRetry(link = true, mediaConnected = false, reason = "ws-closed-before-media")) {
            val delay = OlRejoinRetry.delayMs(attempt) ?: break
            delays += delay
            attempt++
        }
        assertEquals(listOf(300L, 1000L, 2000L), delays)
        assertEquals(3, attempt)
        assertNull(OlRejoinRetry.delayMs(attempt))
    }

    @Test fun closeAfterMediaAndNonLinkCloseDoNotEnterLinkRetry() {
        assertFalse(OlRejoinRetry.shouldRetry(link = true, mediaConnected = true, reason = "ws-closed-before-media"))
        assertFalse(OlRejoinRetry.shouldRetry(link = false, mediaConnected = false, reason = "ws-closed-before-media"))
        assertTrue(OlRejoinRetry.shouldRetry(link = true, mediaConnected = false, reason = "ws-failure-before-media"))
    }
}
