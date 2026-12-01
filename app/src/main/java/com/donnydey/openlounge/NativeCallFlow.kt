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

    /**
     * Caller banner (Donny t6315u/t6316u/t6317u, Nov 29 2026, after the IPA 149 phone test): the DM header VIDEO caller
     * gets the same FaceTime-style drop-down banner the callee gets, over whatever screen they are on, while this leg
     * waits silently in the pre-seeded room. No call screen and no "Connecting…" until the server says in_room (both
     * legs up, olcall legTransport); then straight into the Meet-style room. Display only: the server FSM is unchanged.
     * The page marks the header tap (call:answering ring:true) and reports the ring (call:ringOut). ➕ / shared-link
     * joins never carry ring:true and keep the room UI from the first frame.
     */
    enum class RingOut { PENDING, RINGING, ACCEPTED }

    /** call:ringOut state -> phase; null = no banner (none / cancelled: the plain room). Outcomes are handled by [ringOutEndText]. */
    @JvmStatic fun ringOutPhase(wire: String, current: RingOut?): RingOut? = when (wire) {
        "ringing" -> RingOut.RINGING
        "accepted" -> RingOut.ACCEPTED
        "none", "cancelled" -> null
        else -> current
    }

    /**
     * The banner replaces the call screen until in_room. A failure still gets the full failure screen (Call again).
     * Donny t6318u/t6319u ("her video is the room pre-seeded link"): after in_room the banner stays until the callee's
     * first video frame (or [RING_OUT_FRAME_HOLD_MS]), so Accept opens the room on her live video, with no placeholder
     * or connecting step in between. [frameReady] = that first frame (or the cap) arrived.
     */
    @JvmStatic @JvmOverloads fun ringOutBanner(ringOut: RingOut?, s: Screen?, failed: Boolean, frameReady: Boolean = true): Boolean =
        ringOut != null && !failed && !(s == Screen.ACTIVE && frameReady)

    /** Longest the caller banner waits in in_room for the callee's first frame before opening the room anyway. */
    const val RING_OUT_FRAME_HOLD_MS = 2500L

    @JvmStatic fun ringOutEndText(wire: String, peer: String): String? = when (wire) {
        "missed" -> "No answer"
        "declined" -> "${firstName(peer).let { if (it == "them") "They" else it }} declined"
        else -> null
    }

    /** Banner subtitle: "Ringing…" until Accept, "Joining…" until in_room, then the ring's end words if it ended. */
    @JvmStatic fun ringOutStatus(ringOut: RingOut?, s: Screen?, reason: Reason?, endText: String?): String = when {
        endText != null -> endText
        s == Screen.ENDED -> endedText(reason)
        ringOut == RingOut.ACCEPTED || s == Screen.ACTIVE -> "Joining…"
        else -> "Ringing…"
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
        peerDropped: Boolean = false,
        selfRejoining: Boolean = false,
        secs: Long = 0L,
    ): String = when {
        // Round 7 (Donny t6357u, Daily style): THIS phone's own leg is rejoining a room it was already in —
        // "Reconnecting… · m:ss", never the first-join "Waiting for <name>…" and never blank (same rule as iOS).
        selfRejoining -> reconnectingText(secs)
        // Donny t6350u: the other person ended (left) or their app / network went away (server offline notice): a clear
        // waiting state, the timer stops, the room stays live so they can rejoin (their return flips back).
        waitingLink && !peerPresent && peerLeft -> "${firstName(peer)} left · waiting"
        waitingLink && !peerPresent && peerDropped -> "${firstName(peer)} disconnected · waiting"
        waitingLink && !peerPresent -> waitingFor(peer)
        // Donny t6318u "no more connecting video ever": before their first frame the room shows their photo tile and no words.
        awaitingFirstFrame(s, waitingLink, peerPresent, remoteFrame) -> ""
        // in-room waiting words for an accepted ring or a link door whose own leg is not up yet (never "Connecting…")
        s == Screen.ANSWERING || s == Screen.JOINING || s == Screen.CONNECTING -> waitingFor(peer)
        else -> statusFor(s, reason)
    }

    /** The other person is in the room but their first video frame has not been drawn: avatar tile, no status text. */
    @JvmStatic fun awaitingFirstFrame(s: Screen?, waitingLink: Boolean, peerPresent: Boolean, remoteFrame: Boolean): Boolean =
        waitingLink && peerPresent && !remoteFrame &&
            (s == Screen.CONNECTING || s == Screen.JOINING || s == Screen.ANSWERING || s == Screen.ACTIVE)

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

    /** Own-leg rejoin status (round 7): the timer keeps running under the words. */
    @JvmStatic fun reconnectingText(secs: Long): String = if (secs > 0) "Reconnecting… · ${timer(secs)}" else "Reconnecting…"

    /** Own leg rejoining = a call link room whose media this phone already had, now without its media leg. */
    @JvmStatic fun selfRejoining(link: Boolean, hadMedia: Boolean, mediaUp: Boolean, failed: Boolean): Boolean =
        link && hadMedia && !mediaUp && !failed
}
