package com.donnydey.openlounge

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkJoinPolicyTest {
    @Test fun linkJoinStartsMicFgsBeforeConnect() {
        assertTrue(LinkJoinPolicy.micFgsBeforeConnect(JSONObject().put("op", "connect").put("link", true)))
    }

    @Test fun ringCallLeavesFgsToOutgoingAndAccept() {
        assertFalse(LinkJoinPolicy.micFgsBeforeConnect(JSONObject().put("op", "connect")))
        assertFalse(LinkJoinPolicy.micFgsBeforeConnect(JSONObject().put("op", "connect").put("link", false)))
    }

    @Test fun durableLinkAlwaysOpensVideo() {
        assertTrue(LinkJoinPolicy.videoOnAtEntry(JSONObject().put("link", true).put("video", false)))
        assertTrue(LinkJoinPolicy.videoOnAtEntry(JSONObject().put("link", true)))
    }

    @Test fun explicitVideoAndSeparateAudioFeatureArePreserved() {
        assertTrue(LinkJoinPolicy.videoOnAtEntry(JSONObject().put("video", true)))
        assertFalse(LinkJoinPolicy.videoOnAtEntry(JSONObject().put("video", false)))
        assertFalse(LinkJoinPolicy.videoOnAtEntry(JSONObject()))
    }

    @Test fun directLinkJoinStillStartsMicFgsBeforeConnect() {
        assertTrue(LinkJoinPolicy.micFgsBeforeConnect(JSONObject().put("link", true)))
        assertFalse(LinkJoinPolicy.micFgsBeforeConnect(JSONObject().put("link", false)))
    }
}
