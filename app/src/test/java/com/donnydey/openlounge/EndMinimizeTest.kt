package com.donnydey.openlounge

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Donny t6349u (Nov 30 2026) registry gates, Android:
 *  R6-END  End is instant: the call screen is gone in the same tap (no "Call ended" card, no linger), then the page
 *          hang-up goes out; a normal server end leaves no call UI either.
 *  R6-MIN  Minimize = picture-in-picture: the control asks the activity for PiP; PiP shows the stage only; restoring
 *          brings the room UI back; minimize / restore never touch media or the page (no hang-up, no media op).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class EndMinimizeTest {
    private val sent = mutableListOf<JSONObject>()
    private var minimizes = 0
    private val seqs = HashMap<String, Long>()
    private fun shown(v: View): Boolean { var p: View? = v; while (p != null) { if (p.visibility != View.VISIBLE) return false; p = p.parent as? View }; return true }
    private fun texts(v: View, out: MutableList<String> = mutableListOf()): List<String> {
        if (v is TextView && shown(v)) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }
    private fun find(v: View, pred: (View) -> Boolean): View? {
        if (pred(v)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), pred)?.let { return it }
        return null
    }
    private fun lc(id: String, state: String, reason: String? = null) {
        val seq = (seqs[id] ?: 0L) + 1; seqs[id] = seq
        val l = JSONObject().put("callId", id).put("leg", "caller").put("state", state).put("seq", seq).put("event", "test")
        if (reason != null) l.put("reason", reason)
        NativeCallScreen.onServerLifecycle(com.donnydey.openlounge.olcall.OlCallLifecycle.parse(l)!!)
    }
    private fun room(id: String): Pair<FrameLayout, NativeCallScreen> {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(act); act.setContentView(root)
        root.addView(TextView(act).apply { text = "DM with Keiko" }, FrameLayout.LayoutParams(-1, -1))
        val s = NativeCallScreen(act, root, object : NativeCallScreen.Actions {
            override fun pageCall(detailJson: String): Boolean { sent += JSONObject(detailJson); return true }
            override fun speaker(on: Boolean) {}
            override fun camera(on: Boolean, facing: String, done: (Boolean) -> Unit) { done(true) }
            override fun minimize(): Boolean { minimizes++; return true }
        })
        s.onPageCall("call:answering", JSONObject().put("callId", id).put("name", "Keiko").put("video", true).put("link", true))
        lc(id, "joining_url"); lc(id, "connecting"); lc(id, "in_room")
        assertTrue(texts(root).contains("End call"))
        return root to s
    }
    private fun callUiGone(root: View) = texts(root).let { t -> t.none { it == "End call" || it.startsWith("Call ended") || it.contains("Tap to return") } } && find(root) { it.contentDescription == "Minimize call" } == null

    @Test fun endTapLeavesNoCallUiImmediately() {
        val (root, _) = room("E1")
        var end: View = find(root) { it is TextView && it.text == "End call" }!!
        while (!end.isClickable) end = end.parent as View // the End button itself (not a clickable ancestor container)
        end.performClick() // no looper idle: same tap
        assertTrue("0 call UI right after End: ${texts(root)}", callUiGone(root))
        assertEquals("call:hangup", sent.last().optString("type"))
        assertEquals("E1", sent.last().optString("callId"))
    }

    @Test fun serverEndLeavesNoCardOrLinger() {
        val (root, _) = room("E2")
        lc("E2", "terminal", "completed")
        assertTrue("no 'Call ended' card: ${texts(root)}", callUiGone(root))
    }

    @Test fun minimizeIsPipAndKeepsMedia() {
        val (root, s) = room("M1")
        val before = sent.size
        val btn = find(root) { it.contentDescription == "Minimize call" }!!
        assertTrue(shown(btn)); btn.performClick()
        assertEquals(1, minimizes)
        s.setPip(true)
        assertFalse("PiP: stage only, no controls", texts(root).contains("End call"))
        assertTrue("still in the room (screen kept)", s.liveRoom)
        s.setPip(false)
        assertTrue("restored: room UI back", texts(root).contains("End call"))
        assertEquals("minimize / restore never message the page (no hang-up / media op)", before, sent.size)
    }

    // Donny t6350u: Keiko ended but Donny's screen stayed "in call" (timer counting). The remaining side flips to a
    // waiting state at once on the server's call:peer (End = left, app kill / network loss = offline), stays in the
    // room, and flips back when they rejoin.
    private fun peer(s: NativeCallScreen, id: String, online: Boolean, left: Boolean) =
        s.onPageCall("call:peer", JSONObject().put("callId", id).put("online", online).put("left", left))
    private val timer = Regex("^\\d+:\\d\\d$")

    @Test fun peerEndShowsLeftWaitingAtOnceAndRejoinFlipsBack() {
        val (root, s) = room("P1")
        peer(s, "P1", true, false)
        assertFalse(s.peerGoneForTest)
        peer(s, "P1", false, true) // no looper idle: same frame
        val t = texts(root)
        assertTrue("left · waiting at once: $t", t.contains("Keiko left · waiting"))
        assertTrue("timer stopped: $t", t.none { timer.matches(it) })
        assertTrue("avatar dimmed", s.peerGoneForTest)
        assertTrue("still in the live room (End stays, no end card): $t", t.contains("End call") && t.none { it.startsWith("Call ended") })
        peer(s, "P1", true, false)
        assertFalse("rejoin flips back: ${texts(root)}", texts(root).any { it.contains("left") || it.contains("waiting") })
        assertFalse(s.peerGoneForTest)
    }

    @Test fun peerAppKillShowsDisconnectedWaitingAtOnce() {
        val (root, s) = room("P2")
        peer(s, "P2", true, false)
        peer(s, "P2", false, false) // server offline notice (socket closed / silent), not an End
        val t = texts(root)
        assertTrue("disconnected · waiting: $t", t.contains("Keiko disconnected · waiting"))
        assertTrue(t.none { timer.matches(it) }); assertTrue(s.peerGoneForTest)
        assertTrue("still in the room", t.contains("End call"))
        peer(s, "P2", false, true) // then the grace releases them: left
        assertTrue(texts(root).contains("Keiko left · waiting"))
    }

    @Test fun manifestAllowsPip() {
        val m = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(m.contains("android:supportsPictureInPicture=\"true\""))
        val src = java.io.File("src/main/java/com/donnydey/openlounge/NativeCallScreen.kt").readText()
        assertFalse("the end card stays deleted", src.contains("endedCard"))
        assertFalse(src.contains("Tap to return"))
    }
}
