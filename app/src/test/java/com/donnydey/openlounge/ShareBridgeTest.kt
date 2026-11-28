package com.donnydey.openlounge

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareBridgeTest {
    @Test fun shareStartsChooserAndCopySetsPrimaryClip() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val url = "https://openlounge.app/call/room_1"

        activity.copy(url)
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(url, clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        activity.share("Join my Open Lounge call", url)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent ?: error("Missing send intent")
        assertEquals(Intent.ACTION_SEND, send.action)
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT).orEmpty().contains(url))
    }
}
