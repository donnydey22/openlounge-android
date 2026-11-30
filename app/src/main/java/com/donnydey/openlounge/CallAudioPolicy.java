package com.donnydey.openlounge;

/** When the wrapper switches the device into call (communication) audio mode. Pure logic, unit-tested. */
final class CallAudioPolicy {
    private CallAudioPolicy() {}

    /**
     * Only once media is actually flowing. Entering MODE_IN_COMMUNICATION on call:outgoing silenced/attenuated the
     * web ringback (a media-stream audio element) on Android 0.3.6.
     */
    static boolean enterCommunicationModeOn(String bridgeEvent) {
        return "call:connected".equals(bridgeEvent);
    }

    /** Outgoing ringback ToneGenerator level, percent of the media stream (ToneGenerator.MAX_VOLUME = 100).
     *  0.3.40 (57): 80 -> 100 (Donny Nov 12: louder ringer). Still the media stream, never call mode. */
    static final int RINGBACK_TONE_VOLUME = 100;

    /** Native outgoing ringback (the page skips its own when window.__olNativeRingback is set). */
    static boolean startRingbackOn(String bridgeEvent) {
        return "call:outgoing".equals(bridgeEvent);
    }

    static boolean stopRingbackOn(String bridgeEvent) {
        return "call:connected".equals(bridgeEvent) || "call:ended".equals(bridgeEvent);
    }

    /**
     * DM header video caller banner (Donny Nov 29 2026, t6318u): the page's call:ringOut drives the ringback while the
     * banner rings -- "ringing" starts it; accepted / declined / missed / cancelled / none stop it. Returns TRUE to start,
     * FALSE to stop.
     */
    static boolean ringbackOnRingOut(String state) {
        return "ringing".equals(state);
    }

    /** Safety cap for the banner ringback: the server's ring timeout (30 s) plus slack, in case no end frame arrives. */
    static final long RING_OUT_RINGBACK_CAP_MS = 40_000L;

    /** The banner's leg is already up in the pre-seeded room, so the device may be in communication mode: play on the
     *  voice stream there (the media stream is attenuated / re-routed in that mode), else on the media stream. */
    static int ringbackStream(boolean inCommunication) {
        return inCommunication ? android.media.AudioManager.STREAM_VOICE_CALL : android.media.AudioManager.STREAM_MUSIC;
    }

    /** incoming ringtone: reset the session to ring shape only when no call is live (ringtone only, never mid-call) */
    public static boolean prepareRingtoneOn(String bridgeEvent, boolean callLive) {
        return "call:ringtonePrepare".equals(bridgeEvent) && !callLive;
    }

    /**
     * Loudness (Oct 16, Donny/Keiko "not loud enough"): MODE_IN_COMMUNICATION plays on STREAM_VOICE_CALL, whose level
     * is separate from media volume and is often left low. On entering a call, raise it to at least 80% of max; never
     * lower a level the user already set higher. Returns the index to set, or -1 to leave it alone.
     */
    static int voiceCallVolumeFloor(int current, int max) {
        if (max <= 0) return -1;
        int floor = (int) Math.ceil(max * 0.8);
        return current < floor ? floor : -1;
    }
}
