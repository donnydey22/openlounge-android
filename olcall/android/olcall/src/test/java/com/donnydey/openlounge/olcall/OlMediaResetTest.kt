package com.donnydey.openlounge.olcall

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OlMediaResetTest {
    @Test fun globalBudgetAndCooldownAreEnforced() {
        assertTrue(OlMediaReset.allowed(true, false, false, 0, 0, 10_000))
        assertFalse(OlMediaReset.allowed(true, false, false, 1, 9_000, 10_000))
        assertFalse(OlMediaReset.allowed(true, false, false, OlMediaReset.MAX_PER_CALL, 0, 10_000))
        assertFalse(OlMediaReset.allowed(true, true, false, 0, 0, 10_000))
        assertFalse(OlMediaReset.allowed(true, false, true, 0, 0, 10_000))
    }

    @Test fun silenceResetRequiresAnActualResumeAndNoMedia() {
        val now = OlMediaReset.SILENCE_AFTER_RESUME_MS + 1_000
        assertTrue(OlMediaReset.shouldResetOnSilence(1_000, false, true, false, false, 0, 0, now))
        assertFalse(OlMediaReset.shouldResetOnSilence(1_000, true, true, false, false, 0, 0, now))
        assertFalse(OlMediaReset.shouldResetOnSilence(0, false, true, false, false, 0, 0, now))
    }
}
