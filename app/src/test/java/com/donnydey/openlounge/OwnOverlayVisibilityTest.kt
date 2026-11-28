package com.donnydey.openlounge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnOverlayVisibilityTest {
    @Test fun incomingOrCallOverlayKeepsMainActivityVisible() {
        assertTrue(CallLockPolicy.shouldReportVisible(false, false, true))
        assertTrue(CallLockPolicy.shouldReportVisible(true, false, false))
    }

    @Test fun appLockStillSuppressesVisibilityAndRealBackgroundIsHidden() {
        assertFalse(CallLockPolicy.shouldReportVisible(false, true, true))
        assertFalse(CallLockPolicy.shouldReportVisible(false, false, false))
    }

    @Test fun separateOverlayFlagsDoNotClearEachOther() {
        CallChrome.incomingOverlayVisible = true
        CallChrome.callOverlayVisible = true
        CallChrome.incomingOverlayVisible = false
        assertTrue(CallChrome.ownOverlayVisible())
        CallChrome.callOverlayVisible = false
        assertFalse(CallChrome.ownOverlayVisible())
    }
}
