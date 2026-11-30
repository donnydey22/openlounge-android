package com.donnydey.openlounge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 6 (Donny t6339u): marimba ringback stream mapping + the posted-room join chime scope. */
class CallTonesTest {
    @Test fun postRoomIsTheMeetStyleCodeOnly() {
        assertTrue(CallTones.isPostRoom("abc-defg-hij"))
        assertFalse(CallTones.isPostRoom("8e15b30c-5f14-440e-baa9-a4772bbea2ef")) // the pair's ring room never chimes
        assertFalse(CallTones.isPostRoom("ABC-defg-hij"))
        assertFalse(CallTones.isPostRoom("abc-def-hij"))
        assertFalse(CallTones.isPostRoom(null))
    }
    @Test fun marimbaRingbackKeepsTheStreamDecision() {
        assertEquals(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION, CallTones.usageFor(CallAudioPolicy.ringbackStream(true)))
        assertEquals(android.media.AudioAttributes.USAGE_MEDIA, CallTones.usageFor(CallAudioPolicy.ringbackStream(false)))
    }
    @Test fun ringbackIsTheMarimbaOnly_noToneGenerator_noOutgoingStart_verifiedReports() {
        val src = java.io.File("src/main/java/com/donnydey/openlounge/MainActivity.java").readText()
        // t6346u static gate: the deleted ringback paths must not come back
        assertFalse(src.contains("ToneGenerator"))
        assertFalse(src.contains("TONE_SUP_RINGTONE"))
        assertFalse(src.contains("startRingbackOn"))
        assertFalse(java.io.File("src/main/java/com/donnydey/openlounge/CallAudioPolicy.java").readText().let { it.contains("RINGBACK_TONE_VOLUME") || it.contains("startRingbackOn") })
        assertTrue(src.contains("CallTones.marimbaRingback"))
        assertTrue(src.contains("case \"call:ringbackStop\""))
        assertTrue(java.io.File("src/main/res/raw/ol_join_chime.ogg").length() > 4000)
        assertTrue(SessionBridge.CALLS_FLAG.contains("__olNativeRingback=2"))
        assertTrue(SessionBridge.CALLS_FLAG.contains("__olNativeJoinChime=1"))
        assertTrue(CallTones.ringbackEventJs(true).contains("'openlounge:native-ringback',{detail:{playing:true}}"))
    }
}
