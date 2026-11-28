package com.donnydey.openlounge

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncomingCallBannerTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private var server: ServerSocket? = null
    private var decline: CountDownLatch? = null
    private var declinePath: String? = null

    @Before fun setUp() {
        Shadows.shadowOf(ctx).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
    }

    @After fun tearDown() {
        server?.close()
        CallApi.setDebugOrigin(ctx, null)
    }

    private fun ring(id: String, expiresAt: Long = System.currentTimeMillis() + 30_000, invitationId: String? = null): IncomingCallActivity {
        CallNotifications.show(ctx, id, "Ada Lovelace", "", true, expiresAt, invitationId)
        assertNotNull(ringNotification(id))
        return Robolectric.buildActivity(
            IncomingCallActivity::class.java,
            IncomingCallActivity.intent(ctx, id, "Ada Lovelace", "", true, expiresAt, invitationId)
        ).setup().get()
    }

    private fun ringNotification(id: String) = shadowOf(nm).getNotification(id, CallNotifications.NOTIF_ID)

    private fun button(root: View, label: String): View? {
        if (root.contentDescription == label) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) button(root.getChildAt(i), label)?.let { return it }
        return null
    }

    private fun click(act: IncomingCallActivity, label: String) {
        val root = act.findViewById<ViewGroup>(android.R.id.content)
        button(root, label)!!.performClick()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun expectDecline(id: String) {
        decline = CountDownLatch(1)
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also { socket ->
            thread(name = "incoming-banner-decline", isDaemon = true) {
                runCatching {
                    socket.accept().use { client ->
                        val input = client.getInputStream().bufferedReader()
                        declinePath = input.readLine()?.split(' ')?.getOrNull(1)
                        while (!input.readLine().isNullOrEmpty()) Unit // consume request headers
                        client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        decline?.countDown()
                    }
                }
            }
        }
        CallApi.setDebugOrigin(ctx, "http://127.0.0.1:${server!!.localPort}")
        CallApi.rememberDeclineToken(ctx, id, "v1.abcdefgh.abcdefghijklmnopqrst", System.currentTimeMillis() + 30_000)
    }

    private fun assertTerminated(id: String, act: IncomingCallActivity) {
        assertTrue("Decline must terminate the same ring invitation", decline!!.await(5, TimeUnit.SECONDS))
        assertEquals("/api/calls/$id/decline", declinePath)
        assertNull("Decline stops the marimba notification", ringNotification(id))
        assertTrue("banner dismissed", act.isFinishing)
    }

    @Test fun headerVideoIconIncomingRingsAndShowsBaoTimeBanner() {
        val id = "pair_room_header_video"
        val expiresAt = System.currentTimeMillis() + 30_000
        val delivered = CallNotifications.onIncoming(ctx, mapOf(
            "type" to "call_incoming",
            "callId" to id,
            "callerId" to "caller_a",
            "callerName" to "Ada Lovelace",
            "callerPhoto" to "",
            "video" to "1",
            "expiresAt" to expiresAt.toString(),
            "invitationId" to "invitation_header_video"
        ))
        assertTrue("header video-icon invitation reaches the native ring", delivered)
        val notification = ringNotification(id)
        assertNotNull("BaoTime incoming notification", notification)
        assertNotNull("BaoTime full-screen banner", notification.fullScreenIntent)
        val act = Robolectric.buildActivity(
            IncomingCallActivity::class.java,
            IncomingCallActivity.intent(ctx, id, "Ada Lovelace", "", true, expiresAt, "invitation_header_video")
        ).setup().get()
        val root = act.findViewById<ViewGroup>(android.R.id.content)
        assertNotNull("red X Decline", button(root, ctx.getString(R.string.call_decline)))
        assertNotNull("green check Accept", button(root, ctx.getString(R.string.call_accept)))
        assertTrue("incoming banner remains visible while ringing", !act.isFinishing)
    }

    @Test fun acceptJoinsSamePreSeededLinkId() {
        val id = "pair_room_42"
        val act = ring(id)
        click(act, ctx.getString(R.string.call_accept))
        val shadow = shadowOf(act)
        // Robolectric returns the most recently started activity first.
        val open = shadow.nextStartedActivity
        assertEquals(MainActivity::class.java.name, open.component?.className)
        assertEquals("/call/$id?accept=1", open.getStringExtra(OpenLoungeMessagingService.EXTRA_OPEN_PATH))
        assertEquals(id, open.getStringExtra("ol_native_accept_call_id"))
        val connecting = shadow.nextStartedActivity
        assertEquals(CallActivity::class.java.name, connecting.component?.className)
        assertEquals(id, connecting.getStringExtra(CallNotifications.EXTRA_CALL_ID))
        assertNull(ringNotification(id))
    }

    @Test fun redXTerminatesLinkAndStopsRing() {
        val id = "pair_room_decline"
        expectDecline(id)
        val act = ring(id)
        click(act, ctx.getString(R.string.call_decline))
        assertTerminated(id, act)
    }

    @Test fun thirtySecondTimeoutTerminatesLinkAndStopsRing() {
        val id = "pair_room_timeout"
        expectDecline(id)
        val act = ring(id)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(29, TimeUnit.SECONDS)
        assertNotNull("still ringing before the deadline", ringNotification(id))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTerminated(id, act)
    }

    @Test fun callerCancelDismissesTerminatedLinkAndStopsRing() {
        val id = "pair_room_cancel"
        val act = ring(id)
        // The caller's authoritative cancel has already terminated the invitation; native only tears down its ring UI.
        CallNotifications.cancel(ctx, id)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(ringNotification(id))
        assertTrue(act.isFinishing)
    }

    @Test fun dismissWithDifferentInvitationIdKeepsBanner() {
        val id = "pair_room_generation"
        val act = ring(id, invitationId = "invitation_new")
        CallNotifications.cancel(ctx, id, "invitation_previous")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNotNull(ringNotification(id))
        assertTrue(!act.isFinishing)
        CallNotifications.cancel(ctx, id, "invitation_new")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(ringNotification(id))
        assertTrue(act.isFinishing)
    }

    @Test fun bannerAndFullScreenPermissionOutcomesReachDiskLog() {
        CallDiskLog.init(ctx)
        ring("pair_room_logging", invitationId = "invitation_log")
        val events = CallDiskLog.tailJson(500)
        assertTrue(events.contains("banner_shown"))
        assertTrue(events.contains("fsi_permission:granted") || events.contains("fsi_permission:denied"))
    }
}
