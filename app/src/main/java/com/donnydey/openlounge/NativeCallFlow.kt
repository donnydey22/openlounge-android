package com.donnydey.openlounge

import com.donnydey.openlounge.olcall.OlCallLifecycle
import com.donnydey.openlounge.olcall.OlCallLifecycle.Reason
import com.donnydey.openlounge.olcall.OlCallLifecycle.State

/**
 * BaoTime binding (Donny, Nov 19 2026): the native call screen is driven ONLY by the call server's seven-state
 * lifecycle (olcall/server/states.go, {t:"call:state"}). No page call:* message ever moves the screen; page messages
 * carry metadata only (name, photo, video). The server is the single writer; this maps its snapshot to a surface.
 *
 *   idle        -> no surface
 *   ringing     -> RINGING     "Ringing…"   (one Ringing state; the callee's ring surface is the incoming screen)
 *   answering   -> ANSWERING   "Waiting for <first name>…" (in-room UI; no standalone Connecting screen, Donny 12:54 MST Nov 29)
 *   joining_url -> JOINING     "Joining…"   (link door)
 *   connecting  -> CONNECTING  "Waiting for <first name>…" (in-room UI)
 *   in_room     -> ACTIVE      timer        (InRoom internally, the active layout on screen)
 *   terminal    -> FAILED (reason failed: Failed screen with Call again) or ENDED (reason text)
 */
object NativeCallFlow {
    enum class Screen { RINGING, ANSWERING, JOINING, CONNECTING, ACTIVE, ENDED, FAILED }

    /**
     * Meet-style room (Donny 12:54 MST Nov 29 2026): every live call surface — the DM header video caller from the first
     * tap (ringing), the accepted callee (answering / connecting) and both link doors (joining) — IS the in-room UI:
     * self-view, the in-room row and minimize, waiting/ringing words in the room. No separate pre-room "Connecting…"
     * card. Display only: the server lifecycle and every transition are unchanged.
     */
    @JvmStatic fun inRoomUi(s: Screen?): Boolean = when (s) {
        Screen.RINGING, Screen.ANSWERING, Screen.JOINING, Screen.CONNECTING, Screen.ACTIVE -> true
        Screen.ENDED, Screen.FAILED, null -> false
    }

    /** BaoTime state colours, same values as web calls.module.css tint_*. */
    enum class Tone(val from: Int, val to: Int) {
        INITIATING(0xFF4338CA.toInt(), 0xFF7C3AED.toInt()),
        CONNECTED(0xFF0284C7.toInt(), 0xFF059669.toInt()),
        FAILED(0xFF7F1D1D.toInt(), 0xFFB91C1C.toInt()),
        ENDED(0xFF1E293B.toInt(), 0xFF334155.toInt()),
    }

    @JvmStatic fun screenFor(l: OlCallLifecycle): Screen? = when (l.state) {
        State.Idle -> null
        State.Ringing -> Screen.RINGING
        State.Answering -> Screen.ANSWERING
        State.JoiningUrl -> Screen.JOINING
        State.Connecting -> Screen.CONNECTING
        State.InRoom -> Screen.ACTIVE
        State.Terminal -> if (l.reason == Reason.Failed) Screen.FAILED else Screen.ENDED
    }

    /**
     * Native -> page (Donny t6053u): the seven server-frame states pushed back to the web page through the WebView
     * bridge as openlounge:native-call {type:"call:native-state", callId, state, reason?, seq}. Idle is never sent.
     * Terminal with reason failed is Failed; every other terminal reason is Terminal (reason carried).
     */
    enum class PageState { Ringing, Answering, JoiningUrl, Connecting, Active, Failed, Terminal }

    @JvmStatic fun pageState(l: OlCallLifecycle): PageState? = when (l.state) {
        State.Idle -> null
        State.Ringing -> PageState.Ringing
        State.Answering -> PageState.Answering
        State.JoiningUrl -> PageState.JoiningUrl
        State.Connecting -> PageState.Connecting
        State.InRoom -> PageState.Active
        State.Terminal -> if (l.reason == Reason.Failed) PageState.Failed else PageState.Terminal
    }

    /** JSON detail for the page, or null for Idle / an unsafe call id. Built by hand: every field is a fixed token. */
    @JvmStatic fun pageStateJson(l: OlCallLifecycle): String? {
        val ps = pageState(l) ?: return null
        if (!l.callId.matches(Regex("^[A-Za-z0-9_-]{1,128}$"))) return null
        val reason = l.reason?.let { ",\"reason\":\"${it.wire}\"" } ?: ""
        return "{\"type\":\"call:native-state\",\"callId\":\"${l.callId}\",\"state\":\"${ps.name}\"$reason,\"seq\":${l.seq}}"
    }

    /**
     * [waitingLink]: a call link whose own leg is up while the server still says connecting (the other person has not
     * joined yet): "Waiting for <first name>…", the same words as the web page and iOS (t6093u).
     */
    @JvmStatic @JvmOverloads fun statusText(
        s: Screen?,
        reason: Reason? = null,
        waitingLink: Boolean = false,
        peer: String = "",
        peerPresent: Boolean = false,
        peerLeft: Boolean = false,
        remoteFrame: Boolean = false,
    ): String = when {
        waitingLink && !peerPresent && peerLeft -> "${firstName(peer)} left"
        waitingLink && !peerPresent -> waitingFor(peer)
        waitingLink && !remoteFrame && (s == Screen.CONNECTING || s == Screen.JOINING || s == Screen.ANSWERING || s == Screen.ACTIVE) -> "Connecting video…"
        // in-room waiting words for an accepted ring or a link door whose own leg is not up yet (never "Connecting…")
        s == Screen.ANSWERING || s == Screen.JOINING || s == Screen.CONNECTING -> waitingFor(peer)
        else -> statusFor(s, reason)
    }

    private fun firstName(peer: String): String = peer.trim().split(" ").firstOrNull()?.ifEmpty { null } ?: "them"
    @JvmStatic fun waitingFor(peer: String): String = "Waiting for ${firstName(peer)}…"

    private fun statusFor(s: Screen?, reason: Reason?): String = when (s) {
        Screen.RINGING -> "Ringing…"
        Screen.ANSWERING, Screen.CONNECTING, Screen.JOINING -> "Joining…"
        Screen.FAILED -> "Call failed"
        Screen.ENDED -> endedText(reason)
        Screen.ACTIVE, null -> ""
    }

    @JvmStatic fun endedText(r: Reason?): String = when (r) {
        Reason.Declined -> "Declined"
        Reason.Missed -> "No answer"
        Reason.Expired -> "Link expired"
        Reason.CancelledByConfig -> "Call cancelled"
        Reason.Failed -> "Call failed"
        Reason.Disconnected, Reason.Completed, null -> "Call ended"
    }

    @JvmStatic fun tone(s: Screen?): Tone = when (s) {
        Screen.ACTIVE -> Tone.CONNECTED
        Screen.FAILED -> Tone.FAILED
        Screen.ENDED -> Tone.ENDED
        else -> Tone.INITIATING
    }

    /** Avatar rings: slow pulse while ringing only; in-room states never pulse like a pre-room card (Donny 12:54). */
    @JvmStatic fun pulseMs(s: Screen?): Long = when (s) {
        Screen.RINGING -> 2400L
        Screen.ANSWERING, Screen.JOINING, Screen.CONNECTING -> 0L
        else -> 0L
    }

    @JvmStatic fun timer(sec: Long): String = String.format("%d:%02d", sec / 60, sec % 60)
}
