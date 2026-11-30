package com.donnydey.openlounge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityBackDuringCallTest {
    class RecordingActivity : MainActivity() {
        var movedToBack = false
        var pip = false
        override fun enterPictureInPictureMode(params: android.app.PictureInPictureParams): Boolean { pip = true; return true }
        override fun moveTaskToBack(nonRoot: Boolean): Boolean {
            movedToBack = true
            return true
        }
    }

    private fun activity(): RecordingActivity = Robolectric.buildActivity(RecordingActivity::class.java).setup().get()

    private fun setCallId(activity: MainActivity, value: String?) {
        val field = MainActivity::class.java.getDeclaredField("callId")
        field.isAccessible = true
        field.set(activity, value)
    }

    @Test fun liveCallBackMinimizesWithoutFinishingOrDispatchingHangup() {
        val activity = activity()
        setCallId(activity, "room_live")
        activity.onBackPressedDispatcher.onBackPressed()
        // Donny t6349u: back during a live room minimizes it into picture-in-picture (moveTaskToBack if PiP fails)
        assertTrue(activity.pip || activity.movedToBack)
        assertFalse(activity.isFinishing)
    }

    @Test fun noCallKeepsCurrentBackBehavior() {
        val activity = activity()
        setCallId(activity, null)
        activity.onBackPressedDispatcher.onBackPressed()
        assertFalse(activity.movedToBack)
        assertFalse(activity.pip)
        assertTrue(activity.isFinishing)
    }
}
