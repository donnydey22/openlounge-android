package com.donnydey.openlounge

import org.json.JSONObject

/**
 * ol-call-wake (Nov 10 2026, Telegram VoIPPreNotificationService): pure rules for the push-woken ring, JVM-tested.
 * Frames are the server's raw WebSocket protocol (server/ws.ts): {"t":"req","id":n,"ev":…,"data":…} →
 * {"t":"res","id":n,"data":…}, server events {"t":"evt","ev":…,"data":…}. Auth is session:resume with the same
 * stored access token the app session uses (CallApi.freshAccessToken) — no new keys.
 */
object PushWakePolicy {
    const val RESUME_ID = 1
    const val ACK_ID = 2

    enum class Verdict {
        /** the server confirmed the call is still ringing for us → ring */
        RING,
        /** the call is over / unknown / answered elsewhere → never ring (cancel a fallback ring) */
        DROP,
        /** no confirmation possible on this socket (session refused) → ring now without waiting */
        NO_SOCKET,
    }

    @JvmStatic fun resumeFrame(token: String): String =
        JSONObject().put("t", "req").put("id", RESUME_ID).put("ev", "session:resume")
            .put("data", JSONObject().put("token", token)).toString()

    @JvmStatic fun ackFrame(callId: String): String =
        JSONObject().put("t", "req").put("id", ACK_ID).put("ev", "call:ack")
            .put("data", JSONObject().put("callId", callId)).toString()

    /** What a server frame means for this call's ring; null = nothing to decide (other events, re-sent offers). */
    @JvmStatic fun onFrame(text: String, callId: String): Verdict? {
        val m = try { JSONObject(text) } catch (_: Exception) { return null }
        val data = m.optJSONObject("data")
        when (m.optString("t")) {
            "res" -> when (m.optInt("id", -1)) {
                RESUME_ID -> return if (data?.optBoolean("ok") == true) null else Verdict.NO_SOCKET
                ACK_ID -> {
                    if (data?.optBoolean("ok") != true) return Verdict.DROP // "No such call"
                    return phaseVerdict(data.optJSONObject("call"), callId) ?: Verdict.DROP
                }
            }
            "evt" -> if (m.optString("ev") == "call:state") {
                val v = phaseVerdict(data?.optJSONObject("call"), callId)
                return if (v == Verdict.DROP) v else null // only an end matters here; ringing is decided by the ack
            }
        }
        return null
    }

    /**
     * The HTTP token ack's answer (POST /api/calls/<id>/ack, server/calls/api.ts handleTokenAck) for this call's ring:
     * 200 {ok, call:{id, phase}} -> the phase decides; 404 unknown call / 409 token already spent on a decline -> the
     * call is over -> DROP; anything else (401/403/429/5xx/no network = 0) -> null: no decision, keep ringing.
     */
    @JvmStatic fun tokenAckVerdict(status: Int, body: String?, callId: String): Verdict? = when (status) {
        200 -> {
            val m = try { JSONObject(body ?: "") } catch (_: Exception) { null }
            if (m?.optBoolean("ok") == true) phaseVerdict(m.optJSONObject("call"), callId) else null
        }
        // Only the ack endpoint's own answers end the ring: a server without the endpoint (or any proxy page) can
        // also say 404, and that must leave the ring exactly as it is today.
        404, 409 -> {
            val reason = try { JSONObject(body ?: "").optString("reason") } catch (_: Exception) { "" }
            if ((status == 404 && reason == "unknown") || (status == 409 && reason == "replayed")) Verdict.DROP else null
        }
        else -> null
    }

    private fun phaseVerdict(call: JSONObject?, callId: String): Verdict? {
        if (call == null || call.optString("id") != callId) return null
        return when (call.optString("phase")) {
            "calling", "ringing" -> Verdict.RING
            else -> Verdict.DROP // active (answered on another device) or ended
        }
    }

    /**
     * The invitation's absolute server deadline. Delivery time and sentAt must never create a new ring window:
     * a delayed FCM delivery is already part of the invitation's original lifetime. The arguments are retained for
     * source compatibility with older callers and tests; only expiresAt is authoritative.
     */
    @JvmStatic fun localDeadline(receivedAt: Long, expiresAt: Long, sentAt: Long): Long = expiresAt

    /** Push/session identity: a successor invitation may reuse the durable room, but must not be deduped as its predecessor. */
    @JvmStatic fun ringKey(data: Map<String, String>): String {
        val invitation = data["invitationId"].orEmpty()
        return if (invitation.matches(Regex("[A-Za-z0-9_-]{1,64}"))) invitation else data["callId"].orEmpty()
    }

    /** Dedupe by call id: the first push for a call starts the wake; repeats (the ~5 s repush) are ignored. */
    class SeenCalls(private val keepMs: Long = 5 * 60_000L, private val max: Int = 32) {
        private val seen = LinkedHashMap<String, Long>()
        @Synchronized fun first(callId: String, now: Long): Boolean {
            seen.entries.removeAll { now - it.value > keepMs }
            if (seen.containsKey(callId)) return false
            seen[callId] = now
            while (seen.size > max) seen.remove(seen.keys.first())
            return true
        }
    }
}
