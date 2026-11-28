package com.donnydey.openlounge

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeepLinkRouteTest {
    private fun route(uri: String): String? {
        val method = MainActivity::class.java.getDeclaredMethod("openPathFrom", Intent::class.java)
        method.isAccessible = true
        return method.invoke(null, Intent().setData(Uri.parse(uri))) as String?
    }

    @Test fun customCallSchemeRoutesColdAndWarmIntents() {
        assertEquals("/call/abc", route("openlounge://call/abc"))
        assertEquals("/call/room_A-1", route("openlounge://call/room_A-1"))
    }

    @Test fun customCallSchemeRejectsInvalidRoomIds() {
        assertNull(route("openlounge://call/../x"))
        assertNull(route("openlounge://call/abc/extra"))
        assertNull(route("openlounge://call/"))
        assertNull(route("openlounge://call/${"a".repeat(65)}"))
        assertNull(route("openlounge://other/abc"))
    }

    @Test fun existingHttpsAndAuthRoutesAreUnchanged() {
        assertEquals("/call/abc?x=1", route("https://openlounge.app/call/abc?x=1"))
        assertEquals("/auth/complete?code=abc", route("openlounge://auth?code=abc"))
    }
}
