package com.donnydey.openlounge;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class LinkJoinPolicyTest {
    @Test public void durableLinkAlwaysOpensVideo() throws Exception {
        assertTrue(LinkJoinPolicy.videoOnAtEntry(new JSONObject().put("link", true).put("video", false)));
        assertTrue(LinkJoinPolicy.videoOnAtEntry(new JSONObject().put("link", true)));
    }

    @Test public void explicitVideoAndSeparateAudioFeatureArePreserved() throws Exception {
        assertTrue(LinkJoinPolicy.videoOnAtEntry(new JSONObject().put("video", true)));
        assertFalse(LinkJoinPolicy.videoOnAtEntry(new JSONObject().put("video", false)));
        assertFalse(LinkJoinPolicy.videoOnAtEntry(new JSONObject()));
    }

    @Test public void directLinkJoinStillStartsMicFgsBeforeConnect() throws Exception {
        assertTrue(LinkJoinPolicy.micFgsBeforeConnect(new JSONObject().put("link", true)));
        assertFalse(LinkJoinPolicy.micFgsBeforeConnect(new JSONObject().put("link", false)));
    }
}
