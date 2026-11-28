package com.donnydey.openlounge.olcall

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import org.olwrtc.ContextUtils
import org.olwrtc.EglBase
import org.olwrtc.RendererCommon
import org.olwrtc.SurfaceViewRenderer
import org.olwrtc.VideoFrame
import org.olwrtc.VideoSink
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.voip.VideoCapturerDevice

/**
 * One OL phone call (audio or video) on the tgcalls engine, for the EXISTING
 * Open Lounge call screen. This class renders nothing itself: the original OL
 * call UI (peer avatar in the squircle frame, name, timer, mute / camera /
 * speaker / hang-up controls) stays exactly as it is in the app repo and is
 * driven through [OlCallUi.render]. Video is drawn into two SurfaceViewRenderers
 * the screen already lays out (remote full-bleed, local preview); call
 * [attachRenderers] with them before [start].
 *
 * Lifecycle: the app's existing ringing flow (OL backend call:start / accept)
 * stays unchanged; on accept the backend hands each party an olcall join token
 * (docs/PROTOCOL.md "Integration with the existing OL WS"). Then:
 *   OlCallKit.init(appContext)            // once, Application.onCreate
 *   val s = OlCallSession(ctx, url, token, peer, video = true, ui = screen)
 *   s.attachRenderers(remoteView, localView)
 *   s.start()
 *   ... s.setMuted / s.setCameraEnabled / s.switchCamera / s.setSpeaker ...
 *   s.hangup()
 */
class OlCallSession(
    context: Context,
    serverUrl: String,
    joinToken: String,
    private val peer: Peer,
    private val video: Boolean,
    private val ui: OlCallUi,
    crumbs: OlBreadcrumbs = OlBreadcrumbs(OlCallKit.crumbUrlFor(serverUrl), OlTgcallsEngine.ENGINE),
    /** CallMedia.iceServers from the OL JS layer (optional; the server's joined frame wins). */
    private val appIceServers: org.json.JSONArray? = null,
    /** Durable call log for this leg (OlCallLog); null = not logged. */
    private val callLog: OlCallLog? = null,
) {
    data class Peer(val userId: String, val displayName: String, val avatarUrl: String?)

    enum class Phase { Connecting, InCall, Reconnecting, Ended }

    /** Everything the existing call screen needs to draw itself. */
    data class UiState(
        val peer: Peer,
        val phase: Phase,
        val isVideoCall: Boolean,
        val elapsedSec: Long,
        val muted: Boolean,
        val cameraOn: Boolean,
        val frontCamera: Boolean,
        val speakerOn: Boolean,
        val remoteMuted: Boolean,
        val remoteVideoOn: Boolean,
        /** Non-null once ended: "local-hangup", "bye:...", "ws-failure", "tg-failed", ... */
        val endReason: String? = null,
        /** Verbatim native audio-open status when the microphone could not be opened. */
        val audioError: String? = null,
        /** Where call audio plays: speaker / earpiece / wired / usb / bluetooth (OlAudioRouting). */
        val audioRoute: String = if (isVideoCall) "speaker" else "earpiece",
        /**
         * t5456: first inbound media after connect: the server's stats frame shows audio packets sent to this
         * phone, or a remote video frame was rendered. The call timer starts on this (not on the answer/join).
         */
        val mediaFlowing: Boolean = false,
        /** Latest server-owned lifecycle snapshot (call:state); null until the server sends one. Read-only mirror. */
        val lifecycle: OlCallLifecycle? = null,
        /** Relay/page presence and actual first decoded remote frame drive the link stage. */
        val peerPresent: Boolean = false,
        val peerLeft: Boolean = false,
        val remoteFrame: Boolean = false,
        /** Non-null when the signaling socket closed before media; the page retries with fresh credentials. */
        val earlyClose: String? = null,
    )

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focus: AudioFocusRequest? = null
    private var focusHeld = false
    private var focusSuppressed = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            if (state.phase == Phase.Ended) return@post
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    crumbs.event("audio", "focus-lost", "warning")
                    if (::engine.isInitialized) engine.hangup("audio-focus-lost")
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focusSuppressed = true
                    crumbs.event("audio", "focus-suppressed:$change", "warning")
                    if (::engine.isInitialized) engine.setMuted(true)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focusSuppressed = false
                    crumbs.event("audio", "focus-gained")
                    if (::engine.isInitialized) engine.setMuted(state.muted)
                }
            }
        }
    }
    private var savedMode = AudioManager.MODE_NORMAL
    private var connectedAt = 0L
    private var remote: SurfaceViewRenderer? = null
    private var local: SurfaceViewRenderer? = null

    @Volatile private var state = UiState(
        peer = peer, phase = Phase.Connecting, isVideoCall = video, elapsedSec = 0, muted = false,
        cameraOn = video, frontCamera = true, speakerOn = video, remoteMuted = false, remoteVideoOn = false,
    )

    private val joinKeyframes = OlKeyframeOnJoin(
        send = { if (::engine.isInitialized) engine.requestKeyframe("join") },
        clock = object : OlKeyframeOnJoin.Clock {
            override fun now(): Long = SystemClock.elapsedRealtime()
            override fun setTimeout(fn: () -> Unit, ms: Long): OlKeyframeOnJoin.Timer {
                val task = Runnable { fn() }
                main.postDelayed(task, ms)
                return object : OlKeyframeOnJoin.Timer { override fun cancel() { main.removeCallbacks(task) } }
            }
        },
    )

    private val engineListener = object : OlTgcallsEngine.Listener {
        override fun onState(s: OlTgcallsEngine.State) {
            update {
                if (it.phase == Phase.Ended) return@update it // an ended call never goes back to Reconnecting/InCall
                when (s) {
                    OlTgcallsEngine.State.Established -> {
                        if (connectedAt == 0L) connectedAt = SystemClock.elapsedRealtime()
                        it.copy(phase = Phase.InCall)
                    }
                    OlTgcallsEngine.State.Reconnecting -> if (connectedAt == 0L) it else it.copy(phase = Phase.Reconnecting)
                    OlTgcallsEngine.State.Failed -> { main.post { finish("tg-failed") }; it }
                    else -> it
                }
            }
            joinKeyframes.update(s == OlTgcallsEngine.State.Established, state.peerPresent)
        }
        override fun onAudioOpenReport(json: String) {
            if (JSONObject(json).optInt("ok") != 1) update { it.copy(audioError = json) }
        }
        override fun onRemoteMedia(audioActive: Boolean, video: OlTgcallsEngine.RemoteVideo) {
            val videoOn = video == OlTgcallsEngine.RemoteVideo.Active
            val turnedOn = videoOn && !state.remoteVideoOn
            update { it.copy(remoteMuted = !audioActive, remoteVideoOn = videoOn, peerPresent = true, peerLeft = false, remoteFrame = if (turnedOn) false else it.remoteFrame) }
            joinKeyframes.update(state.phase == Phase.InCall, true)
            if (turnedOn) joinKeyframes.peerVideoOn()
        }
        override fun onPeer(present: Boolean) {
            update { it.copy(peerPresent = present, peerLeft = if (present) false else it.peerLeft, remoteFrame = if (present && !it.peerPresent) false else it.remoteFrame) }
            joinKeyframes.update(state.phase == Phase.InCall, present)
        }
        override fun onEarlyClose(reason: String) { update { it.copy(earlyClose = reason) } }
        override fun onStats(json: JSONObject) {
            // Pion stats frame (every 2 s): PacketsOut[0] = audio packets the server forwarded to this phone
            val audioToUs = json.optJSONArray("PacketsOut")?.optLong(0) ?: 0L
            if (audioToUs > 0) main.post { markFlowing("audio-packets") }
        }
        override fun onEnded(reason: String) { main.post { finish(reason) } }
        override fun onLifecycle(lifecycle: OlCallLifecycle) = update {
            if (OlCallLifecycle.newer(it.lifecycle, lifecycle)) it.copy(lifecycle = lifecycle) else it
        }
    }

    private lateinit var engine: OlTgcallsEngine
    private val engineArgs = Triple(serverUrl, joinToken, crumbs)
    private val crumbs = crumbs

    // ---- t5450 video health: counting sinks in front of the renderers, 5 s stats, frozen-frame watchdog
    private inner class CountingSink(private val side: String, private val target: VideoSink) : VideoSink {
        @Volatile var frames = 0
        @Volatile var rotation = -1
        @Volatile var size = ""
        override fun onFrame(frame: VideoFrame) {
            frames++
            if (frame.rotation != rotation) { rotation = frame.rotation; crumbs.event("video.rotation", "$side:${frame.rotation}") }
            size = "${frame.rotatedWidth}x${frame.rotatedHeight}"
            target.onFrame(frame)
            if (side == "remote" && frames == 1) main.post {
                joinKeyframes.remoteFrame()
                if (!state.remoteFrame) update { it.copy(remoteFrame = true, peerPresent = true, peerLeft = false) }
                markFlowing("video")
            }
        }
        fun take(): Int { val n = frames; frames = 0; return n }
    }
    // ---- logs as armor (t5614u): 1 s fps samples + network type; logging only
    private val fps = OlFpsSeries()
    private val startedAt = SystemClock.elapsedRealtime()
    private var netType: String? = null
    private val cm = context.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: android.net.Network, caps: android.net.NetworkCapabilities) {
            val t = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "wired"
                else -> "other"
            }
            main.post { onNetType(t) }
        }
        override fun onLost(n: android.net.Network) { main.post { onNetType("none") } }
    }

    private fun onNetType(t: String) {
        if (state.phase == Phase.Ended || t == netType) return
        val from = netType
        netType = t
        engine.netType = t
        val ms = SystemClock.elapsedRealtime() - startedAt
        if (from == null) engine.logEvent("network", t, mapOf("type" to t, "msSinceStart" to ms))
        else {
            crumbs.event("net", "change:$from->$t", "warning")
            engine.logEvent("network_change", "$from->$t", mapOf("from" to from, "to" to t, "msSinceStart" to ms, "phase" to state.phase.name))
            engine.onNetworkPathChange(from, t)
        }
    }

    private fun logFpsTail() {
        if (!::engine.isInitialized) return
        fps.flush()?.let { (i, o) -> engine.logEvent("video_fps", extra = mapOf("in" to OlFpsSeries.csv(i), "out" to OlFpsSeries.csv(o))) }
        if (fps.inSamples.isEmpty()) return
        engine.logEvent("video_fps_summary", extra = fps.summary() + mapOf("video" to video))
        callLog?.kickUpload()
    }

    private var remoteCount: CountingSink? = null
    private var localCount: CountingSink? = null
    private val remoteWatch = OlStallWatch()
    private val localWatch = OlStallWatch()
    private var window = IntArray(3) // remote frames, local frames, ticks
    private var cameraRestarts = 0

    /** Remote = far side's video (full screen); local = camera preview. Either may be null for audio calls. */
    fun attachRenderers(remoteView: SurfaceViewRenderer?, localView: SurfaceViewRenderer?) {
        val egl: EglBase.Context = VideoCapturerDevice.getSharedEGLContext()
        remoteView?.apply { init(egl, null); setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL); setEnableHardwareScaler(true) }
        localView?.apply { init(egl, null); setMirror(true); setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL); setZOrderMediaOverlay(true) }
        remote = remoteView
        local = localView
    }

    fun start() {
        if (!startAudio()) { finish("audio-focus-denied"); return }
        val (url, token, crumbs) = engineArgs
        remoteCount = remote?.let { CountingSink("remote", it) }
        localCount = local?.let { CountingSink("local", it) }
        // t5457 portrait capture: Telegram's own switch in the capturer (OrientationHelper.getOrientation returns 0,
        // so Camera2Session.getFrameOrientation = SENSOR_ORIENTATION): frames stay portrait whatever the tilt.
        org.olwrtc.OrientationHelper.cameraRotationDisabled = true
        engine = OlTgcallsEngine(url, token, crumbs, engineListener, startWithVideo = video,
            remoteVideoSink = remoteCount, localVideoSink = localCount, appIceServers = appIceServers, callLog = callLog)
        engine.start(device = Build.MODEL, os = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        runCatching { cm?.registerDefaultNetworkCallback(netCallback) }
            .onFailure { crumbs.event("net", "callback-failed:${it.javaClass.simpleName}", "warning") }
        tick()
        main.postDelayed({ videoTick() }, 1000)
        push()
    }

    fun setMuted(muted: Boolean) { engine.setMuted(muted || focusSuppressed); update { it.copy(muted = muted) } }

    fun setCameraEnabled(on: Boolean) {
        engine.setVideoEnabled(on); update { it.copy(cameraOn = on, isVideoCall = it.isVideoCall || on) }
        if (on && !routeVideo) { routeVideo = true; main.post { applyRoute() } }
    }

    fun switchCamera() {
        val front = !state.frontCamera
        engine.switchCamera(front)
        local?.setMirror(front)
        update { it.copy(frontCamera = front) }
    }

    /** Speaker / Phone toggle (explicit pick). A connected headset still takes "Phone". */
    fun setSpeaker(on: Boolean) {
        speakerPick = on
        applyRoute()
    }

    fun hangup(cause: String = "app") = engine.hangup(cause)

    /** Route ICE recovery through the existing bounded signaling-resume/media-reset owner. */
    fun restartIce(): Boolean {
        if (!::engine.isInitialized || (state.phase != Phase.InCall && state.phase != Phase.Reconnecting)) return false
        engine.restartIce()
        return true
    }

    /** Main thread; once per call, only after media connected. */
    private fun markFlowing(source: String) {
        val st = state
        if (st.mediaFlowing || st.phase != Phase.InCall) return
        crumbs.event("call", "media-flowing:$source")
        runCatching { callLog?.event("media_flowing", source) }
        engine.markMediaFlowing()
        update { it.copy(mediaFlowing = true) }
    }

    /** t5457: freeze start: when, the last remote frame, and the media path state (relay -> Pion; no candidate pair exposed). */
    private fun logFreeze(nowMs: Long, stalledMs: Long) {
        val wall = System.currentTimeMillis()
        val detail = "at=$wall:lastFrame=${wall - stalledMs}:phase=${state.phase}:path=relay-pion"
        crumbs.event("video", "freeze:$detail", "warning")
        runCatching { callLog?.event("video_freeze", "remote", detail) }
    }

    private fun videoTick() {
        val st = state
        if (st.phase == Phase.Ended) return
        val r = remoteCount?.take() ?: 0
        if (r > 0) markFlowing("video")
        val l = localCount?.take() ?: 0
        window[0] += r; window[1] += l; window[2]++
        if (st.phase == Phase.InCall || st.phase == Phase.Reconnecting) fps.add(r, l)?.let { (i, o) ->
            engine.logEvent("video_fps", extra = mapOf("in" to OlFpsSeries.csv(i), "out" to OlFpsSeries.csv(o), "remoteOn" to st.remoteVideoOn))
        }
        if (window[2] >= 5 && (st.cameraOn || st.remoteVideoOn || window[0] + window[1] > 0)) {
            val t = window[2]
            crumbs.event("video", "stats:remoteFps=${window[0] / t}:localFps=${window[1] / t}:remoteOn=${st.remoteVideoOn}:cameraOn=${st.cameraOn}" +
                ":remote=${remoteCount?.size ?: "-"}@${remoteCount?.rotation ?: 0}:local=${localCount?.size ?: "-"}@${localCount?.rotation ?: 0}" +
                ":stalls=${remoteWatch.stalls}/${localWatch.stalls}:cameraRestarts=$cameraRestarts")
            window = IntArray(3)
        } else if (window[2] >= 5) window = IntArray(3)
        val now = SystemClock.elapsedRealtime()
        val inCall = st.phase == Phase.InCall
        val stallsBefore = remoteWatch.stalls
        when (val a = remoteWatch.tick(now, r, inCall && st.mediaFlowing && st.remoteVideoOn && remoteCount != null)) {
            is OlStallWatch.Action.First -> { if (remoteWatch.stalls != stallsBefore) logFreeze(now, a.stalledMs); crumbs.event("video", "stall:remote:${a.stalledMs}ms:keyframe-request", "warning"); engine.requestKeyframe("stall-${a.stalledMs}ms") }
            is OlStallWatch.Action.Second -> { crumbs.event("video", "stall:remote:${a.stalledMs}ms:keyframe-request", "warning"); engine.requestKeyframe("stall-${a.stalledMs}ms") }
            is OlStallWatch.Action.Recovered -> crumbs.event("video", "recovered:remote:after=${a.stalledMs}ms")
            OlStallWatch.Action.None -> {}
        }
        when (val a = localWatch.tick(now, l, inCall && st.cameraOn && localCount != null)) {
            is OlStallWatch.Action.First -> crumbs.event("video", "stall:capture:${a.stalledMs}ms", "warning")
            is OlStallWatch.Action.Second -> {
                // the camera stopped delivering frames (capturer stall, camera taken away): restart only the camera
                cameraRestarts++
                crumbs.event("video", "stall:capture:${a.stalledMs}ms:camera-restart", "warning")
                engine.setVideoEnabled(false)
                main.postDelayed({ if (state.phase != Phase.Ended && state.cameraOn) engine.setVideoEnabled(true) }, 300)
            }
            is OlStallWatch.Action.Recovered -> crumbs.event("video", "recovered:capture:after=${a.stalledMs}ms")
            OlStallWatch.Action.None -> {}
        }
        main.postDelayed({ videoTick() }, 1000)
    }

    // ---------------------------------------------------------------- internals

    private fun update(f: (UiState) -> UiState) {
        synchronized(this) { state = f(state) }
        push()
    }

    private fun push() {
        val s = state
        main.post { ui.render(s) }
    }

    private fun tick() {
        if (state.phase == Phase.Ended) return
        if (connectedAt != 0L) {
            val sec = (SystemClock.elapsedRealtime() - connectedAt) / 1000
            if (sec != state.elapsedSec) update { it.copy(elapsedSec = sec) }
        }
        main.postDelayed({ tick() }, 500)
    }

    private fun finish(reason: String) {
        if (state.phase == Phase.Ended) return
        joinKeyframes.stop()
        update { it.copy(phase = Phase.Ended, endReason = reason) }
        runCatching { cm?.unregisterNetworkCallback(netCallback) }
        logFpsTail()
        org.olwrtc.OrientationHelper.cameraRotationDisabled = false
        stopAudio()
        remote?.release(); local?.release()
        remote = null; local = null
    }

    // ---------------------------------------------------------------- audio route (headset first, OL defaults)
    private var speakerPick: Boolean? = null
    private var routeVideo = video
    private var scoOn = false
    private val deviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) { main.post { applyRoute() } }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) { main.post { applyRoute() } }
    }

    private fun kindOf(type: Int): OlAudioRouting.Kind? = when (type) {
        android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OlAudioRouting.Kind.SPEAKER
        android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> OlAudioRouting.Kind.EARPIECE
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> OlAudioRouting.Kind.WIRED
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> OlAudioRouting.Kind.USB
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> OlAudioRouting.Kind.BLUETOOTH
        else -> if (Build.VERSION.SDK_INT >= 31 && type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) OlAudioRouting.Kind.BLUETOOTH else null
    }

    private fun applyRoute() {
        if (state.phase == Phase.Ended) return
        runCatching {
            val chosen: OlAudioRouting.Kind
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = audio.availableCommunicationDevices
                val byKind = devs.mapNotNull { d -> kindOf(d.type)?.let { it to d } }.toMap()
                chosen = OlAudioRouting.choose(byKind.keys, routeVideo, speakerPick)
                byKind[chosen]?.let { audio.setCommunicationDevice(it) }
            } else {
                val kinds = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { kindOf(it.type) }.toMutableSet()
                kinds += OlAudioRouting.Kind.SPEAKER
                if (app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY)) kinds += OlAudioRouting.Kind.EARPIECE
                chosen = OlAudioRouting.choose(kinds, routeVideo, speakerPick)
                @Suppress("DEPRECATION")
                if (chosen == OlAudioRouting.Kind.BLUETOOTH) {
                    audio.isSpeakerphoneOn = false
                    if (!scoOn) { audio.startBluetoothSco(); audio.isBluetoothScoOn = true; scoOn = true }
                } else {
                    if (scoOn) { audio.isBluetoothScoOn = false; audio.stopBluetoothSco(); scoOn = false }
                    audio.isSpeakerphoneOn = chosen == OlAudioRouting.Kind.SPEAKER
                }
            }
            val label = OlAudioRouting.label(chosen)
            if (label != state.audioRoute || (chosen == OlAudioRouting.Kind.SPEAKER) != state.speakerOn)
                update { it.copy(audioRoute = label, speakerOn = chosen == OlAudioRouting.Kind.SPEAKER) }
        }
    }

    private fun startAudio(): Boolean {
        savedMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        // headset first, else video calls on the speaker and audio calls on the earpiece (OL behaviour)
        applyRoute()
        runCatching { audio.registerAudioDeviceCallback(deviceCallback, main) }
        val granted = if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focus = req
            audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        focusHeld = granted
        if (!granted) {
            crumbs.event("audio", "focus-denied", "error")
            stopAudio()
        }
        return granted
    }

    private fun stopAudio() {
        if (focusHeld) {
            if (Build.VERSION.SDK_INT >= 26) focus?.let { audio.abandonAudioFocusRequest(it) }
            else {
                @Suppress("DEPRECATION")
                audio.abandonAudioFocus(focusListener)
            }
        }
        focusHeld = false
        focusSuppressed = false
        focus = null
        runCatching { audio.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            if (scoOn) { audio.isBluetoothScoOn = false; audio.stopBluetoothSco(); scoOn = false }
        }
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = false
        audio.mode = savedMode
    }
}

/** Implemented by the existing OL call screen (Activity/Fragment/Compose host). Called on the main thread. */
fun interface OlCallUi {
    fun render(state: OlCallSession.UiState)
}

/** Process-wide setup. Call once from Application.onCreate. */
object OlCallKit {
    fun init(appContext: Context) {
        ContextUtils.initialize(appContext.applicationContext)
        // Telegram's org.olwrtc (OrientationHelper) reads this; OL shim in libwebrtc-java.jar.
        ApplicationLoader.applicationContext = appContext.applicationContext
    }

    /** Breadcrumbs go to the same self-hosted olcall server: wss://host/v1/call -> https://host/v1/crumbs. */
    fun crumbUrlFor(callUrl: String): String {
        val u = android.net.Uri.parse(callUrl)
        val scheme = if (u.scheme == "ws") "http" else "https"
        return u.buildUpon().scheme(scheme).path("/v1/crumbs").clearQuery().build().toString()
    }
}
