package com.donnydey.openlounge

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.donnydey.openlounge.olcall.OlCallKit
import com.donnydey.openlounge.olcall.OlCallLifecycle
import com.donnydey.openlounge.olcall.OlCallSession
import com.donnydey.openlounge.olcall.OlCallUi
import org.json.JSONObject

/**
 * One olcall (tgcalls) call driven by [CallMediaCoordinator] when [OlcallRoute.eligible] (the only call engine).
 * Maps OlCallSession.UiState onto the coordinator's host events (connected / failed / remote-video / audio route).
 */
internal class OlcallCall(
    ctx: Context,
    private val id: String,
    media: JSONObject,
    video: Boolean,
    peerId: String,
    private val onConnected: () -> Unit,
    private val onRemoteVideo: (Boolean) -> Unit,
    /** t5456: first inbound media after connect (OlCallSession.UiState.mediaFlowing) */
    private val onMediaFlowing: () -> Unit,
    /** route label (speaker/earpiece/wired/usb/bluetooth), speaker on */
    private val onRoute: (route: String, speaker: Boolean) -> Unit,
    /** reason; connectedBefore = the call had reached InCall */
    private val onEnded: (reason: String, connectedBefore: Boolean) -> Unit,
    /** Server-owned lifecycle (olcall states.go via call:state). Observer only: this class never writes it. */
    private val onLifecycle: (OlCallLifecycle) -> Unit = {},
    /** the other person's mic is off (their tgcalls audio state), web mute badge parity (t6106u) */
    private val onRemoteMuted: (Boolean) -> Unit = {},
    private val onEarlyClose: (String) -> Unit = {},
    private val onPeer: (present: Boolean, left: Boolean) -> Unit = { _, _ -> },
    private val onRemoteFrame: () -> Unit = {},
) {
    private var remoteMuted = false
    private var earlyClose: String? = null
    private var peerState: Pair<Boolean, Boolean>? = null
    private var remoteFrame = false
    private val main = Handler(Looper.getMainLooper())
    private var connected = false
    private var ended = false
    private var remoteVideo = false
    private var flowing = false
    private var route: String? = null
    /** Last lifecycle snapshot forwarded (dedupe only; the server owns the state). */
    private var lifecycle: OlCallLifecycle? = null
    private val session: OlCallSession

    init {
        OlCallKit.init(ctx.applicationContext)
        val ui = OlCallUi { s ->
            if (ended) return@OlCallUi
            if (s.phase == OlCallSession.Phase.InCall && !connected) { connected = true; onConnected() }
            if (s.mediaFlowing && !flowing) { flowing = true; onMediaFlowing() }
            // both edges (t6093u): the call screens show the avatar tile while the other camera is off
            if (s.remoteVideoOn != remoteVideo) { remoteVideo = s.remoteVideoOn; onRemoteVideo(s.remoteVideoOn) }
            if (s.remoteMuted != remoteMuted) { remoteMuted = s.remoteMuted; onRemoteMuted(s.remoteMuted) }
            s.earlyClose?.takeIf { it != earlyClose }?.let { earlyClose = it; onEarlyClose(it) }
            val nextPeer = s.peerPresent to s.peerLeft
            if (nextPeer != peerState) { peerState = nextPeer; onPeer(s.peerPresent, s.peerLeft) }
            if (s.remoteFrame && !remoteFrame) { remoteFrame = true; onRemoteFrame() }
            s.lifecycle?.let { l -> if (OlCallLifecycle.newer(lifecycle, l)) { lifecycle = l; onLifecycle(l) } }
            if (s.audioRoute != route) { route = s.audioRoute; onRoute(s.audioRoute, s.speakerOn) }
            if (s.phase == OlCallSession.Phase.Ended) { ended = true; onEnded(s.endReason ?: "ended", connected) }
        }
        session = OlCallSession(ctx.applicationContext, media.optString("url"), media.optString("token"),
            OlCallSession.Peer(peerId, "", null), video, ui,
            appIceServers = OlcallRoute.appIceServers(media),
            callLog = OlCallLogs.recorder(id, media.optString("token"), video))
        val (remote, local) = NativeCallVideo.olcallRenderers(ctx)
        session.attachRenderers(remote, local)
    }

    fun start() = session.start()
    fun setMuted(m: Boolean) = session.setMuted(m)
    fun setSpeaker(on: Boolean) = session.setSpeaker(on)
    /** True only when the existing bounded native resume/reset owner accepted the recovery request. */
    fun restartIce(): Boolean = !ended && session.restartIce()
    private var front = true
    fun camera(on: Boolean, facing: String) {
        session.setCameraEnabled(on)
        val wantFront = facing != "environment"
        if (on && wantFront != front) { front = wantFront; session.switchCamera() }
    }
    fun hangup(cause: String = "app") { if (!ended) runCatching { session.hangup(cause) } }
}
