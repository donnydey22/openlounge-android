package com.donnydey.openlounge

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Native call media: ONE engine, olcall. Every 1:1 audio/video call is a tgcalls instance (the :olcall module) whose
 * signaling blobs ride wss://turn.openlounge.app/v1/call to the Go/Pion server, with the coturn relay list the server
 * (or Railway's CallMedia.iceServers) hands out. There is no other engine in this app: no BSD/Stream WebRTC
 * PeerConnection, no RingRTC/X3DH rc:* session, no p2p leg, no fallback. A device or a CallMedia the olcall engine
 * cannot run (API < 27, non-arm ABI, provider != "olcall", no token) fails the connect with "olcall-unavailable".
 * Same host surface as before, so MainActivity / SessionBridge stay unchanged; the WebView never captures call media.
 */
object CallMediaCoordinator {
    interface Host {
        fun relay(id: String, event: String, dataJson: String): Boolean
        fun emit(detailJson: String)
        fun nativeCallAudio(on: Boolean)
        /** show/hide the native remote + local video tiles under the (transparent) WebView */
        fun nativeCallVideo(on: Boolean) {}
    }
    /** t5456: id of the call whose media is flowing (main thread). */
    @JvmStatic @Volatile var mediaFlowingId: String? = null
        private set

    @JvmStatic @Volatile var host: Host? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    private var appCtx: Context? = null
    @JvmStatic fun init(ctx: Context) { appCtx = ctx.applicationContext; CallDiskLog.init(ctx); runCatching { OlCallLogs.init(ctx) } }
    @Volatile private var videoOn = false
    @Volatile private var muted = false
    @Volatile private var callId: String? = null
    @Volatile private var linkRoom = false
    /** in-call route pick from the call screen: null = automatic (headset first, else video->speaker / audio->earpiece) */
    @Volatile private var speakerPick: Boolean? = null
    private const val ACCEPT_TIMEOUT_MS = 20_000L
    private const val CONNECT_TIMEOUT_MS = 45_000L
    private var acceptGeneration = 0L
    private var connectionGeneration = 0L
    private var acceptTimeout: Runnable? = null
    private var connectTimeout: Runnable? = null

    @JvmStatic fun handle(cmdJson: String, done: (Boolean, String?, String?) -> Unit) {
        val c = runCatching { JSONObject(cmdJson) }.getOrNull() ?: return done(false, null, "bad command")
        val op = c.optString("op")
        CallDiskLog.mark("op", op)
        when (op) {
            "close" -> { closeAll("page-close"); done(true, "true", null) }
            // legacy p2p page ops (rc:* sealed session, rtc:* ICE/SDP): the p2p engine is gone and the server refuses
            // these events (p2p_removed); acknowledged and ignored so an old page build never errors.
            "signalConnected", "rcMsg", "rtcSignal" -> done(true, "true", null)
            "prewarm" -> done(true, JSONObject().put("engine", "olcall")
                .put("available", OlcallRoute.deviceSupported(android.os.Build.VERSION.SDK_INT, android.os.Build.SUPPORTED_ABIS.toList())).toString(), null)
            "connect" -> {
                val id = c.optString("callId"); if (id.isEmpty()) return done(false, null, "callId required")
                val freshEntry = callId != id || olcall == null
                callId = id
                linkRoom = c.optBoolean("link", false)
                val media = c.optJSONObject("media")
                val wantVideo = LinkJoinPolicy.videoOnAtEntry(c)
                if (freshEntry && LinkJoinPolicy.micFgsBeforeConnect(c)) muted = false // fresh link entry opens mic ON
                val action = if (wantVideo) OlCallPermissions.Action.START_OR_ACCEPT_VIDEO
                    else OlCallPermissions.Action.START_OR_ACCEPT_AUDIO
                // mic (audio) or mic+camera in one combined request (video), only at this connect tap; denial is silent
                ensurePerms(action) { granted -> camOrAudio(id, wantVideo, granted) { ok, wantVideo ->
                    if (!ok) { OlCallLogs.failedBeforeStart(id, media?.optString("token"), wantVideo, "permission-denied"); return@camOrAudio done(false, null, "permission-denied") }
                    if (callId != id) return@camOrAudio done(false, null, "cancelled")
                    if (!OlcallRoute.eligible(media, android.os.Build.VERSION.SDK_INT, android.os.Build.SUPPORTED_ABIS.toList())) {
                        CallDiskLog.mark("olcall-unavailable", "sdk=${android.os.Build.VERSION.SDK_INT} provider=${media?.optString("provider") ?: ""}")
                        OlCallLogs.failedBeforeStart(id, media?.optString("token"), wantVideo, "olcall-unavailable")
                        return@camOrAudio done(false, null, "olcall-unavailable")
                    }
                    // A direct link join may not have run Accept even though its ring overlays the live room.
                    // Start the foreground service now, at the user's tap and before Connecting, so Android 14+
                    // grants the microphone type; the server drives Idle -> JoiningUrl -> Connecting on join.
                    if (LinkJoinPolicy.micFgsBeforeConnect(c)) appCtx?.let { CallService.start(it, id, c.optString("name"), false, true) }
                    startOlcall(id, media!!, wantVideo, c.optString("peerId"), done)
                } }
            }
            "camera" -> {
                val on = c.optBoolean("on"); val face = c.optString("facing", "user")
                val id = callId; val generation = connectionGeneration
                if (!on) main.post { if (callId == id && generation == connectionGeneration) camera(false, face, done) else done(false, null, "cancelled") }
                else ensurePerms(OlCallPermissions.Action.TOGGLE_VIDEO_ON) { ok ->
                    // A permission result belongs to the call/generation that requested it, never its successor.
                    if (callId != id || generation != connectionGeneration) return@ensurePerms done(false, null, "cancelled")
                    // denied camera mid-call: leave the call on audio, no rationale / no camera-unavailable toast
                    if (!ok) return@ensurePerms done(false, null, "permission-denied")
                    camera(true, face, done)
                }
            }
            "mute" -> { val m = c.optBoolean("muted"); muted = m; olcall?.setMuted(m); done(true, "true", null) }
            "speaker" -> { setSpeaker(c.optBoolean("on")); done(true, "true", null) }
            "restartIce" -> {
                val current = olcall
                if (current == null || callId == null) done(false, null, "no active olcall")
                else if (!current.restartIce()) done(false, null, "olcall not connected")
                else done(true, JSONObject().put("accepted", true).toString(), null) // recovery request, not a fake completion
            }
            "end" -> { closeAll("page-end"); done(true, "true", null) }
            else -> done(false, null, "unknown op: $op")
        }
    }

    private fun camera(on: Boolean, face: String, done: (Boolean, String?, String?) -> Unit) {
        val oc = olcall ?: return done(false, null, "no call")
        if (on && !CallService.cameraEnableAllowed()) {
            // Keep the audio call alive, but never capture in background without the corresponding camera FGS type.
            host?.emit(JSONObject().put("state", "camera-unavailable").put("callId", callId).toString())
            return done(false, null, "camera-requires-foreground")
        }
        oc.camera(on, face)
        appCtx?.let { CallService.setCamera(it, on) } // t6107u: camera FGS type follows the camera
        if (on && !videoOn) { videoOn = true; host?.nativeCallVideo(true) }
        done(true, "true", null)
    }

    /** Speaker / Phone toggle on the call screen (explicit pick; a connected headset still wins). */
    @JvmStatic fun setSpeaker(on: Boolean) = main.post {
        speakerPick = on
        CallDiskLog.mark("route-pick", if (on) "speaker" else "earpiece")
        olcall?.setSpeaker(on)
    }

    /** No page relay requests remain (rc:* keys/sealed messages were p2p-only); late replies are dropped. */
    @JvmStatic fun onMsReply(id: String, ok: Boolean, resultJson: String?, error: String?) {
        CallDiskLog.mark("rpc-reply-ignored", "id=$id ok=$ok")
    }

    // ---- olcall (self-hosted Pion olcall + coturn, tgcalls engine from the :olcall module)
    @Volatile private var olcall: OlcallCall? = null
    private fun startOlcall(id: String, media: JSONObject, wantVideo: Boolean, peerId: String, done: (Boolean, String?, String?) -> Unit) {
        CallDiskLog.begin(id)
        // counts only: the relay list's credentials are never logged
        CallDiskLog.mark("connect-olcall", "video=$wantVideo appIce=${OlcallRoute.appIceServers(media)?.length() ?: 0}")
        main.post {
            val ctx = appCtx ?: return@post done(false, null, "no context")
            if (callId != id) return@post done(false, null, "cancelled")
            val generation = ++connectionGeneration
            fun current() = generation == connectionGeneration && callId == id
            CallService.setCamera(ctx, wantVideo) // t6107u: a call that starts with the camera on claims the camera type
            olcall?.let { it.hangup("replaced"); olcall = null; NativeCallVideo.endOlcall() }
            var answered = false
            var earlyClosed = false
            lateinit var oc: OlcallCall
            oc = OlcallCall(ctx, id, media, wantVideo, peerId,
                // server call:state on this leg's socket -> every call screen (single writer: the olcall server)
                onLifecycle = { l -> main.post { NativeCallScreen.onServerLifecycle(l) } },
                onConnected = {
                    if (!current()) return@OlcallCall
                    connectTimeout?.let(main::removeCallbacks)
                    acceptTimeout?.let(main::removeCallbacks)
                    active = true; host?.nativeCallAudio(true)
                    if (muted) olcall?.setMuted(true)
                    speakerPick?.let { olcall?.setSpeaker(it) }
                    host?.emit(JSONObject().put("state", "connected").put("callId", id).toString())
                    if (!answered) { answered = true
                        done(true, JSONObject().put("engine", "tgcalls").put("path", "olcall").put("video", wantVideo).toString(), null) }
                },
                onMediaFlowing = {
                    if (!current()) return@OlcallCall
                    CallDiskLog.mark("media-flowing", "callId=$id")
                    mediaFlowingId = id
                },
                onRemoteVideo = { on ->
                    if (!current()) return@OlcallCall
                    if (on && !videoOn) { videoOn = true; host?.nativeCallVideo(true) }
                    host?.emit(JSONObject().put("state", "remote-video").put("callId", id).put("on", on).toString())
                },
                onRoute = { route, speaker ->
                    if (current()) host?.emit(JSONObject().put("type", "call:audioRoute").put("callId", id).put("route", route).put("speaker", speaker).toString())
                },
                onEnded = { reason, wasConnected ->
                    if (!current()) return@OlcallCall
                    connectTimeout?.let(main::removeCallbacks)
                    CallDiskLog.mark("olcall-ended", "reason=$reason connected=$wasConnected")
                    OlCallLogs.kick()
                    if (olcall === oc) {
                        if (earlyClosed && linkRoom && !wasConnected) {
                            if (!answered) { answered = true; done(false, null, "network:olcall:ws-closed-before-media") }
                            return@OlcallCall
                        }
                        val normal = reason == "local-hangup" || reason.startsWith("bye")
                        if (!normal) {
                            host?.emit(JSONObject().put("state", "failed").put("callId", id).put("reason", reason).toString())
                            if (active) { active = false; host?.nativeCallAudio(false) }
                            CallService.stop(ctx)
                        }
                        if (!answered) { answered = true; done(false, null, "network:olcall:$reason") }
                    }
                },
                onRemoteMuted = { m -> if (current()) host?.emit(JSONObject().put("state", "remote-muted").put("callId", id).put("on", m).toString()) },
                onEarlyClose = { reason ->
                    if (current() && com.donnydey.openlounge.olcall.OlRejoinRetry.shouldRetry(linkRoom, active, reason)) {
                        earlyClosed = true
                        host?.emit(JSONObject().put("state", "early-close").put("callId", id).put("reason", reason).toString())
                    }
                },
                onPeer = { present, left ->
                    if (current()) host?.emit(JSONObject().put("state", "peer").put("callId", id).put("online", present).put("left", left).toString())
                },
                onRemoteFrame = {
                    if (current()) host?.emit(JSONObject().put("state", "remote-frame").put("callId", id).toString())
                })
            olcall = oc
            oc.start()
            val timeout = Runnable {
                if (!current() || answered) return@Runnable
                answered = true
                CallDiskLog.mark("connect-timeout", "callId=$id")
                done(false, null, "network:olcall:connect-timeout")
                host?.emit(JSONObject().put("state", "failed").put("callId", id).put("reason", "connect-timeout").toString())
                if (active) { active = false; host?.nativeCallAudio(false) }
                CallService.stop(ctx)
                oc.hangup("connect-timeout")
                if (olcall === oc) { olcall = null; NativeCallVideo.endOlcall() }
            }
            connectTimeout = timeout
            main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
            if (wantVideo && !videoOn) { videoOn = true; host?.nativeCallVideo(true) }
        }
    }

    // ol-call-wake cut: the native call-signal socket (CallSignalClient) is gone. It sent {"t":"call:…"} frames and a
    // ?token= query that the server's /ws never accepted (server/ws.ts dispatch: no string `ev` → rejected; auth is
    // session:resume), so it never rang or answered anything. Push wake is PushWake; accept stays on the page.

    /** Begin Accept UX/deadline. IncomingCallActivity still drives the verified warm hook / cold Accept route. */
    @JvmStatic @JvmOverloads fun acceptIncoming(ctx: Context, callId: String, video: Boolean = false): Boolean {
        if (callId.isEmpty()) return false
        val action = if (video) OlCallPermissions.Action.START_OR_ACCEPT_VIDEO
            else OlCallPermissions.Action.START_OR_ACCEPT_AUDIO
        if (OlCallPermissions.decide(action, OlCallPermissionPrompt.granted(ctx)) != OlCallPermissions.Decision.PROCEED) {
            CallDiskLog.mark("accept-native-fail", "permission")
            return false
        }
        main.post {
            CallDiskLog.mark("accept-native", "callId=$callId")
            this.callId = callId
            val generation = ++acceptGeneration
            acceptTimeout?.let(main::removeCallbacks)
            val timeout = Runnable {
                if (generation != acceptGeneration || this.callId != callId) return@Runnable
                CallDiskLog.mark("accept-timeout", "callId=$callId")
                NativeCallScreen.onNativeMediaFailed(callId, "accept-timeout")
                host?.emit(JSONObject().put("state", "failed").put("callId", callId).put("reason", "accept-timeout").toString())
                MainActivity.dispatchNativeCall(JSONObject().put("type", "call:hangup").put("callId", callId).put("reason", "accept-timeout").toString())
                appCtx?.let { CallService.stop(it) }
                closeAll("accept-timeout")
            }
            acceptTimeout = timeout
            main.postDelayed(timeout, ACCEPT_TIMEOUT_MS)
            host?.emit(JSONObject().put("type", "call:answering").put("callId", callId).toString())
        }
        return true
    }

    /** Authoritative Go/Node lifecycle is the Accept acknowledgement; page metadata alone never completes it. */
    @JvmStatic fun onServerLifecycle(l: com.donnydey.openlounge.olcall.OlCallLifecycle) = main.post {
        if (callId != l.callId) return@post
        when (l.state) {
            com.donnydey.openlounge.olcall.OlCallLifecycle.State.Answering,
            com.donnydey.openlounge.olcall.OlCallLifecycle.State.JoiningUrl,
            com.donnydey.openlounge.olcall.OlCallLifecycle.State.Connecting,
            com.donnydey.openlounge.olcall.OlCallLifecycle.State.InRoom -> {
                acceptTimeout?.let(main::removeCallbacks)
                acceptTimeout = null
            }
            com.donnydey.openlounge.olcall.OlCallLifecycle.State.Terminal -> {
                acceptTimeout?.let(main::removeCallbacks)
                acceptTimeout = null
            }
            else -> Unit
        }
    }

    /** t6111u: every door opens with the camera on. Camera refused (mic held) = join with audio and the camera-off
     *  tile (page + call screen told "camera-unavailable"), never a failed call. Mic refused still fails silently. */
    private fun camOrAudio(id: String, wantVideo: Boolean, granted: Boolean, go: (Boolean, Boolean) -> Unit) {
        if (granted || !wantVideo) return go(granted, wantVideo)
        ensurePerms(OlCallPermissions.Action.START_OR_ACCEPT_AUDIO) { mic ->
            if (mic) host?.emit(JSONObject().put("state", "camera-unavailable").put("callId", id).toString())
            go(mic, false)
        }
    }

    private fun ensurePerms(action: OlCallPermissions.Action, then: (Boolean) -> Unit) {
        main.post {
            val ctx = appCtx ?: return@post then(false)
            OlCallPermissionPrompt.ensure(action, ctx, then)
        }
    }

    /** Wi-Fi <-> cellular: tgcalls re-gathers and re-checks candidates on its own (no app-level ICE restart). */
    @JvmStatic fun onNetworkChange() { CallDiskLog.mark("network-change") }

    /** [cause] names the path that ended the call (t5450), so an automatic end never reads like a tap. */
    @JvmStatic @JvmOverloads fun closeAll(cause: String = "app") = main.post {
        connectionGeneration++
        acceptGeneration++
        acceptTimeout?.let(main::removeCallbacks); acceptTimeout = null
        connectTimeout?.let(main::removeCallbacks); connectTimeout = null
        val ending = callId
        olcall?.let { it.hangup(cause); olcall = null; NativeCallVideo.endOlcall() }
        callId = null; linkRoom = false; muted = false; speakerPick = null; mediaFlowingId = null; CallDiskLog.mark("close-all", "cause=$cause")
        ending?.let(NativeCallScreen::onNativeMediaEnded)
        if (videoOn) { videoOn = false; host?.nativeCallVideo(false) }
        if (active) { active = false; host?.nativeCallAudio(false) }
    }
    @JvmStatic fun isActive(): Boolean = active
    /** Nothing is kept warm between calls; kept for MainActivity's idle hook. */
    @JvmStatic fun releaseIdle() { CallDiskLog.mark("release-idle") }
}
