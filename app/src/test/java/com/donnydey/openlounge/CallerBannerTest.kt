package com.donnydey.openlounge

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import com.donnydey.openlounge.NativeCallFlow.RingOut as R
import com.donnydey.openlounge.NativeCallFlow.Screen as S

/**
 * FIXED_ISSUES_REGISTRY R6-CALLERBANNER (Donny t6315u/t6316u/t6317u, Nov 29 2026, IPA 149 phone test): the DM header
 * VIDEO caller sees the FaceTime-style drop-down banner over the chat — never the call screen and never "Connecting…" —
 * until the server says in_room; Accept + both in the room -> the Meet-style room; decline / no answer / cancel end it.
 * ➕ middle link and shared link joins (no ring flag) keep the in-room UI from the first frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class CallerBannerTest {
    private val sent = mutableListOf<JSONObject>()
    private val seqs = HashMap<String, Long>()
    private fun texts(v: View, out: MutableList<String> = mutableListOf()): List<String> {
        if (v is TextView && shown(v)) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }
    private fun shown(v: View): Boolean { var p: View? = v; while (p != null) { if (p.visibility != View.VISIBLE) return false; p = p.parent as? View }; return true }
    private fun desc(v: View, d: String): View? {
        if (v.contentDescription == d) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) desc(v.getChildAt(i), d)?.let { return it }
        return null
    }
    private fun lc(id: String, state: String, reason: String? = null) {
        val seq = (seqs[id] ?: 0L) + 1; seqs[id] = seq
        val l = JSONObject().put("callId", id).put("leg", "caller").put("state", state).put("seq", seq).put("event", "test")
        if (reason != null) l.put("reason", reason)
        NativeCallScreen.onServerLifecycle(com.donnydey.openlounge.olcall.OlCallLifecycle.parse(l)!!)
    }
    private fun setup(): Triple<Activity, FrameLayout, NativeCallScreen> {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(act); act.setContentView(root)
        root.addView(TextView(act).apply { text = "DM with Keiko" }, FrameLayout.LayoutParams(-1, -1))
        val s = NativeCallScreen(act, root, object : NativeCallScreen.Actions {
            override fun pageCall(detailJson: String): Boolean { sent += JSONObject(detailJson); return true }
            override fun speaker(on: Boolean) {}
            override fun camera(on: Boolean, facing: String, done: (Boolean) -> Unit) { done(true) }
        })
        return Triple(act, root, s)
    }
    private fun headerTap(s: NativeCallScreen, id: String) =
        s.onPageCall("call:answering", JSONObject().put("callId", id).put("name", "Keiko 🦋").put("video", true).put("link", true).put("ring", true))
    private fun ringOut(s: NativeCallScreen, id: String, state: String) =
        s.onPageCall("call:ringOut", JSONObject().put("callId", id).put("state", state))
    private fun assertBanner(root: View, s: NativeCallScreen, tag: String, status: String) {
        val t = texts(root)
        assertTrue("$tag: banner showing", s.ringOutBannerShowing)
        assertTrue("$tag: banner pill visible", desc(root, "outgoing-call")?.let { shown(it) } == true)
        assertTrue("$tag: name in banner $t", t.contains("Keiko 🦋"))
        assertTrue("$tag: status '$status' in $t", t.contains(status))
        assertFalse("$tag: no Connecting text $t", t.any { it.contains("Connecting") })
        assertFalse("$tag: no call-screen row (Mute) $t", t.contains("Mute") || t.contains("Speaker"))
        assertFalse("$tag: no minimize chrome", desc(root, "Minimize call")?.let { shown(it) } == true)
        assertTrue("$tag: the chat under the banner stays visible", t.contains("DM with Keiko"))
    }

    @Test fun callerBannerWhileRingingThenRoomOnAccept() {
        val (_, root, s) = setup()
        headerTap(s, "CB1")
        assertBanner(root, s, "tap", "Ringing…")
        for (st in listOf("joining_url", "connecting")) { lc("CB1", st); assertBanner(root, s, st, "Ringing…") }
        ringOut(s, "CB1", "ringing"); assertBanner(root, s, "ringing", "Ringing…")
        NativeCallScreen.onNativeMediaFlowing("CB1"); assertBanner(root, s, "own leg up", "Ringing…")
        s.onPageCall("call:peer", JSONObject().put("callId", "CB1").put("online", true)); assertBanner(root, s, "peer online", "Ringing…")
        ringOut(s, "CB1", "accepted"); assertBanner(root, s, "accepted, not in room yet", "Joining…")
        lc("CB1", "in_room")
        // t6319u: Accept opens the pre-seeded room on her live video: the banner holds through in_room until her first frame
        assertBanner(root, s, "in_room before her first frame", "Joining…")
        NativeCallScreen.onRemoteFrame("CB1")
        assertFalse("first frame: banner gone", s.ringOutBannerShowing)
        val t = texts(root)
        assertFalse("room: never Connecting $t", t.any { it.contains("Connecting") })
        assertTrue("in_room: Meet-style room row $t", t.contains("End call") && t.contains("Mute"))
        assertTrue("in_room: the t6349u minimize (PiP) control", desc(root, "Minimize call") != null && texts(root).none { it.contains("Tap to return") })
        lc("CB1", "terminal", "completed"); ShadowLooper.idleMainLooper(1900, TimeUnit.MILLISECONDS)
    }

    @Test fun bannerHoldIsBoundedThenRoomWithTileAndNoWords() {
        val (_, root, s) = setup()
        headerTap(s, "CB8"); lc("CB8", "connecting"); ringOut(s, "CB8", "ringing")
        NativeCallScreen.onNativeMediaFlowing("CB8")
        s.onPageCall("call:peer", JSONObject().put("callId", "CB8").put("online", true)); ringOut(s, "CB8", "accepted")
        lc("CB8", "in_room")
        assertBanner(root, s, "hold", "Joining…")
        ShadowLooper.idleMainLooper(NativeCallFlow.RING_OUT_FRAME_HOLD_MS + 100, TimeUnit.MILLISECONDS)
        assertFalse("cap: banner released into the room", s.ringOutBannerShowing)
        val t = texts(root)
        assertTrue("cap: room row $t", t.contains("End call") && t.contains("Mute"))
        assertFalse("cap: never Connecting $t", t.any { it.contains("Connecting") })
        NativeCallScreen.onRemoteFrame("CB8")
        assertFalse("frame: never Connecting ${texts(root)}", texts(root).any { it.contains("Connecting") })
        lc("CB8", "terminal", "completed"); ShadowLooper.idleMainLooper(1900, TimeUnit.MILLISECONDS)
    }

    @Test fun ringbackFollowsTheBanner() {
        assertTrue(CallAudioPolicy.ringbackOnRingOut("ringing"))
        for (st in listOf("accepted", "declined", "missed", "cancelled", "none", "")) assertFalse(st, CallAudioPolicy.ringbackOnRingOut(st))
        assertEquals(android.media.AudioManager.STREAM_VOICE_CALL, CallAudioPolicy.ringbackStream(true))
        assertEquals(android.media.AudioManager.STREAM_MUSIC, CallAudioPolicy.ringbackStream(false))
    }

    @Test fun ringTimeoutAndDeclineEndTheBanner() {
        for ((id, outcome, words) in listOf(Triple("CB2", "missed", "No answer"), Triple("CB3", "declined", "Keiko declined"))) {
            val (_, root, s) = setup()
            headerTap(s, id); lc(id, "connecting"); ringOut(s, id, "ringing")
            ringOut(s, id, outcome)
            s.onPageCall("call:ended", JSONObject().put("callId", id).put("reason", outcome))
            assertTrue("$outcome: banner shows '$words' ${texts(root)}", texts(root).contains(words))
            assertFalse("$outcome: never the call screen", texts(root).contains("Mute"))
            lc(id, "terminal", "disconnected")
            assertTrue("$outcome: terminal keeps the banner words", texts(root).contains(words))
            ShadowLooper.idleMainLooper(1900, TimeUnit.MILLISECONDS)
            assertFalse("$outcome: banner removed", s.ringOutBannerShowing || s.showing)
        }
    }

    @Test fun callerCancelFromTheBannerHangsUpAndCloses() {
        val (_, root, s) = setup()
        headerTap(s, "CB4"); lc("CB4", "connecting"); ringOut(s, "CB4", "ringing")
        desc(root, "End call")!!.performClick()
        assertEquals("call:hangup", sent.last().optString("type"))
        assertEquals("CB4", sent.last().optString("callId"))
        s.onPageCall("call:ended", JSONObject().put("callId", "CB4"))
        ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
        assertFalse("cancel: banner gone", s.ringOutBannerShowing || s.showing)
    }

    @Test fun noRingStartedShowsTheRoomAndLinkDoorsNeverShowTheBanner() {
        val (_, root, s) = setup()
        headerTap(s, "CB5"); ringOut(s, "CB5", "none"); lc("CB5", "connecting")
        assertFalse("none: plain room", s.ringOutBannerShowing)
        assertTrue(texts(root).contains("End call"))
        lc("CB5", "terminal", "completed"); ShadowLooper.idleMainLooper(1900, TimeUnit.MILLISECONDS)
        for (id in listOf("CB6", "CB7")) { // ➕ middle link, shared link: no ring flag
            s.onPageCall("call:answering", JSONObject().put("callId", id).put("name", "Keiko 🦋").put("video", true).put("link", true))
            lc(id, "joining_url"); lc(id, "connecting")
            assertFalse("$id: no banner", s.ringOutBannerShowing)
            assertTrue("$id: room UI", texts(root).contains("End call") && desc(root, "Minimize call") != null)
            lc(id, "terminal", "completed"); ShadowLooper.idleMainLooper(1900, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun flowPolicy() {
        for (st in listOf(S.RINGING, S.ANSWERING, S.JOINING, S.CONNECTING, S.ENDED, null)) assertTrue("$st", NativeCallFlow.ringOutBanner(R.PENDING, st, false))
        assertFalse(NativeCallFlow.ringOutBanner(R.ACCEPTED, S.ACTIVE, false))
        assertTrue("in_room before her first frame: banner holds", NativeCallFlow.ringOutBanner(R.ACCEPTED, S.ACTIVE, false, frameReady = false))
        assertEquals("Joining…", NativeCallFlow.ringOutStatus(R.RINGING, S.ACTIVE, null, null))
        assertFalse(NativeCallFlow.ringOutBanner(R.RINGING, S.CONNECTING, true))
        assertFalse(NativeCallFlow.ringOutBanner(null, S.CONNECTING, false))
        assertNull(NativeCallFlow.ringOutPhase("none", R.RINGING))
        assertEquals(R.ACCEPTED, NativeCallFlow.ringOutPhase("accepted", R.RINGING))
        assertEquals("No answer", NativeCallFlow.ringOutEndText("missed", "Keiko Dey"))
        assertEquals("Keiko declined", NativeCallFlow.ringOutEndText("declined", "Keiko Dey"))
        assertNull(NativeCallFlow.ringOutEndText("cancelled", "Keiko Dey"))
        assertEquals("Ringing…", NativeCallFlow.ringOutStatus(R.RINGING, S.CONNECTING, null, null))
        assertFalse(NativeCallFlow.ringOutStatus(R.ACCEPTED, S.CONNECTING, null, null).contains("Connecting"))
    }
}
