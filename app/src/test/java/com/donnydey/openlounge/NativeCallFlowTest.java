package com.donnydey.openlounge;

import static org.junit.Assert.*;

import com.donnydey.openlounge.olcall.OlCallLifecycle;
import com.donnydey.openlounge.olcall.OlCallLifecycle.Reason;
import com.donnydey.openlounge.olcall.OlCallLifecycle.State;
import org.junit.Test;

/** The screen is a pure function of the server's seven-state snapshot (BaoTime vocabulary, InRoom shown as active). */
public class NativeCallFlowTest {
    private static OlCallLifecycle l(State s, Reason r) { return new OlCallLifecycle("c1", "caller", s, r, 1, "e"); }

    @Test public void mapsAllSevenServerStates() {
        assertNull(NativeCallFlow.screenFor(l(State.Idle, null)));
        assertEquals(NativeCallFlow.Screen.RINGING, NativeCallFlow.screenFor(l(State.Ringing, null)));
        assertEquals(NativeCallFlow.Screen.ANSWERING, NativeCallFlow.screenFor(l(State.Answering, null)));
        assertEquals(NativeCallFlow.Screen.JOINING, NativeCallFlow.screenFor(l(State.JoiningUrl, null)));
        assertEquals(NativeCallFlow.Screen.CONNECTING, NativeCallFlow.screenFor(l(State.Connecting, null)));
        assertEquals(NativeCallFlow.Screen.ACTIVE, NativeCallFlow.screenFor(l(State.InRoom, null)));
        assertEquals(NativeCallFlow.Screen.FAILED, NativeCallFlow.screenFor(l(State.Terminal, Reason.Failed)));
        for (Reason r : Reason.values()) if (r != Reason.Failed)
            assertEquals(r.name(), NativeCallFlow.Screen.ENDED, NativeCallFlow.screenFor(l(State.Terminal, r)));
    }

    @Test public void baoTimeWording() {
        assertEquals("Ringing…", NativeCallFlow.statusText(NativeCallFlow.Screen.RINGING, null));
        assertEquals("Waiting for them…", NativeCallFlow.statusText(NativeCallFlow.Screen.ANSWERING, null));
        assertEquals("Waiting for them…", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null));
        assertEquals("Waiting for them…", NativeCallFlow.statusText(NativeCallFlow.Screen.JOINING, null));
        assertEquals("", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null));
        assertEquals("Declined", NativeCallFlow.endedText(Reason.Declined));
        assertEquals("No answer", NativeCallFlow.endedText(Reason.Missed));
        assertEquals("Link expired", NativeCallFlow.endedText(Reason.Expired));
        assertEquals("Call ended", NativeCallFlow.endedText(Reason.Completed));
        assertEquals("Call ended", NativeCallFlow.endedText(Reason.Disconnected));
        assertEquals("Call cancelled", NativeCallFlow.endedText(Reason.CancelledByConfig));
        assertEquals("0:07", NativeCallFlow.timer(7));
        assertEquals("12:05", NativeCallFlow.timer(725));
    }

    @Test public void linkActiveStageFollowsPresenceAndFirstFrame() {
        assertEquals("Waiting for Sam…", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null, true, "Sam Rivera", false, false, false));
        assertEquals("Sam left · waiting", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null, true, "Sam Rivera", false, true, false));
        assertEquals("Sam disconnected · waiting", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null, true, "Sam Rivera", false, false, false, true));
        // t6318u: present before the first frame = their photo tile, no words (never "Connecting video…")
        assertEquals("", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null, true, "Sam Rivera", true, false, false));
        assertTrue(NativeCallFlow.awaitingFirstFrame(NativeCallFlow.Screen.ACTIVE, true, true, false));
        assertFalse(NativeCallFlow.awaitingFirstFrame(NativeCallFlow.Screen.ACTIVE, true, true, true));
        assertEquals("", NativeCallFlow.statusText(NativeCallFlow.Screen.ACTIVE, null, true, "Sam Rivera", true, false, true));
    }

    /** Must-pass G13 (Donny t6318u "no more connecting video ever"): no status any state can produce contains "Connecting". */
    @Test public void noConnectingTextReachableInAnyState() {
        NativeCallFlow.Screen[] screens = java.util.Arrays.copyOf(NativeCallFlow.Screen.values(), NativeCallFlow.Screen.values().length + 1);
        boolean[] tf = {false, true};
        for (NativeCallFlow.Screen sc : screens)
            for (OlCallLifecycle.Reason r : java.util.Arrays.copyOf(OlCallLifecycle.Reason.values(), OlCallLifecycle.Reason.values().length + 1))
                for (boolean link : tf) for (boolean present : tf) for (boolean left : tf) for (boolean frame : tf) {
                    String t = NativeCallFlow.statusText(sc, r, link, "Keiko Dey", present, left, frame);
                    assertFalse(sc + " " + r + " link=" + link + " present=" + present + " left=" + left + " frame=" + frame + ": " + t, t.toLowerCase().contains("connecting"));
                }
        for (NativeCallFlow.Screen sc : screens) for (NativeCallFlow.RingOut ro : java.util.Arrays.copyOf(NativeCallFlow.RingOut.values(), NativeCallFlow.RingOut.values().length + 1))
            for (String end : new String[]{null, "No answer"})
                assertFalse(NativeCallFlow.ringOutStatus(ro, sc, null, end).toLowerCase().contains("connecting"));
    }

    /** Must-pass (Donny 12:54 MST Nov 29): no state of any entry path reads "Connecting…"; every live state is in-room. */
    @Test public void noConnectingScreenAndEveryLiveStateIsInRoom() {
        for (NativeCallFlow.Screen sc : NativeCallFlow.Screen.values()) {
            for (boolean link : new boolean[]{false, true}) for (boolean present : new boolean[]{false, true})
                assertNotEquals(sc + " link=" + link, "Connecting…", NativeCallFlow.statusText(sc, null, link, "Keiko Dey", present, false, false));
        }
        assertEquals("Waiting for Keiko…", NativeCallFlow.statusText(NativeCallFlow.Screen.ANSWERING, null, false, "Keiko Dey", false, false, false));
        assertEquals("Waiting for Keiko…", NativeCallFlow.statusText(NativeCallFlow.Screen.CONNECTING, null, false, "Keiko Dey", false, false, false));
        assertEquals("Waiting for Keiko…", NativeCallFlow.statusText(NativeCallFlow.Screen.JOINING, null, false, "Keiko Dey", false, false, false));
        assertEquals("Ringing…", NativeCallFlow.statusText(NativeCallFlow.Screen.RINGING, null, false, "Keiko Dey", false, false, false));
        for (NativeCallFlow.Screen sc : new NativeCallFlow.Screen[]{NativeCallFlow.Screen.RINGING, NativeCallFlow.Screen.ANSWERING, NativeCallFlow.Screen.JOINING, NativeCallFlow.Screen.CONNECTING, NativeCallFlow.Screen.ACTIVE})
            assertTrue(sc.name(), NativeCallFlow.inRoomUi(sc));
        assertFalse(NativeCallFlow.inRoomUi(NativeCallFlow.Screen.ENDED));
        assertFalse(NativeCallFlow.inRoomUi(NativeCallFlow.Screen.FAILED));
        assertFalse(NativeCallFlow.inRoomUi(null));
    }

    @Test public void webToneColours() {
        assertEquals(NativeCallFlow.Tone.INITIATING, NativeCallFlow.tone(NativeCallFlow.Screen.RINGING));
        assertEquals(NativeCallFlow.Tone.INITIATING, NativeCallFlow.tone(NativeCallFlow.Screen.CONNECTING));
        assertEquals(NativeCallFlow.Tone.CONNECTED, NativeCallFlow.tone(NativeCallFlow.Screen.ACTIVE));
        assertEquals(NativeCallFlow.Tone.FAILED, NativeCallFlow.tone(NativeCallFlow.Screen.FAILED));
        assertEquals(NativeCallFlow.Tone.ENDED, NativeCallFlow.tone(NativeCallFlow.Screen.ENDED));
        assertEquals(0xFF4338CA, NativeCallFlow.Tone.INITIATING.getFrom());
        assertEquals(0L, NativeCallFlow.pulseMs(NativeCallFlow.Screen.CONNECTING));
        assertEquals(0L, NativeCallFlow.pulseMs(NativeCallFlow.Screen.ACTIVE));
    }

    @Test public void pushesSevenStatesToPage() {
        assertNull(NativeCallFlow.pageStateJson(l(State.Idle, null)));
        assertEquals(NativeCallFlow.PageState.Ringing, NativeCallFlow.pageState(l(State.Ringing, null)));
        assertEquals(NativeCallFlow.PageState.Answering, NativeCallFlow.pageState(l(State.Answering, null)));
        assertEquals(NativeCallFlow.PageState.JoiningUrl, NativeCallFlow.pageState(l(State.JoiningUrl, null)));
        assertEquals(NativeCallFlow.PageState.Connecting, NativeCallFlow.pageState(l(State.Connecting, null)));
        assertEquals(NativeCallFlow.PageState.Active, NativeCallFlow.pageState(l(State.InRoom, null)));
        assertEquals(NativeCallFlow.PageState.Failed, NativeCallFlow.pageState(l(State.Terminal, Reason.Failed)));
        for (Reason r : Reason.values()) if (r != Reason.Failed)
            assertEquals(NativeCallFlow.PageState.Terminal, NativeCallFlow.pageState(l(State.Terminal, r)));
        assertEquals("{\"type\":\"call:native-state\",\"callId\":\"c1\",\"state\":\"Active\",\"seq\":1}",
            NativeCallFlow.pageStateJson(l(State.InRoom, null)));
        assertEquals("{\"type\":\"call:native-state\",\"callId\":\"c1\",\"state\":\"Terminal\",\"reason\":\"declined\",\"seq\":1}",
            NativeCallFlow.pageStateJson(l(State.Terminal, Reason.Declined)));
        assertNull(NativeCallFlow.pageStateJson(new OlCallLifecycle("x\"});alert(1)//", "caller", State.Ringing, null, 1, "e")));
    }
}
