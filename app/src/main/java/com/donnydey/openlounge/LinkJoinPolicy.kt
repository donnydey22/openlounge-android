package com.donnydey.openlounge

import org.json.JSONObject

/**
 * Durable Open Lounge room entry. The page's connect op carries link:true. A ring may
 * overlay the live room, but a direct link join has not necessarily run Accept, so the
 * microphone foreground service still starts at that tap. No Telecom on this path.
 */
internal object LinkJoinPolicy {
    @JvmStatic fun micFgsBeforeConnect(connectCmd: JSONObject): Boolean = connectCmd.optBoolean("link", false)

    /** Governing entry-points spec: every durable-room link opens camera ON and mic ON.
     *  The separate drop-in audio feature has link:false and keeps its audio-only default. */
    @JvmStatic fun videoOnAtEntry(connectCmd: JSONObject): Boolean =
        micFgsBeforeConnect(connectCmd) || connectCmd.optBoolean("video", false)
}
