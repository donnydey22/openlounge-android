package com.donnydey.openlounge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.Person;
import androidx.core.content.ContextCompat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Incoming call ring (NATIVE_SPEC.md §4): FCM data {type:"call_incoming", callId, callerId, callerName, callerPhoto,
 * video "0"|"1", expiresAt (epoch ms), url} → a ringing CATEGORY_CALL notification on the "calls_v2" channel
 * (Open Lounge ring res/raw/ol_ring_facetime_style.ogg, insistent, vibration, public on the lock screen, times out at
 * expiresAt) with a full-screen intent (IncomingCallActivity) and Accept / Decline; CallStyle.forIncomingCall on
 * Android 12+. {type:"call_cancel"}
 * removes it. Android 14+: if the full-screen intent permission was revoked it still rings as a heads-up (and
 * FullScreenIntentPrompt offers the setting once). 0.3.2: data.declineToken → CallApi (Decline without a session).
 */
final class CallNotifications {
    private static final String TAG = "OLCalls";
    /** Ring channel. A channel's sound is fixed once created, so the id changes whenever the ring does. */
    static final String CHANNEL_CALLS = "calls_v2";
    /** The ring channel of builds up to 0.3.43 (60), which rang with the phone's default ringtone: deleted at startup. */
    static final String CHANNEL_CALLS_V1 = "calls";
    static final String CHANNEL_ONGOING = "call_ongoing";
    static final int NOTIF_ID = 7001;
    static final String EXTRA_CALL_ID = "call_id";
    static final String EXTRA_CALLER = "caller_name";
    static final String EXTRA_PHOTO = "caller_photo";
    static final String EXTRA_VIDEO = "video";
    static final String EXTRA_EXPIRES = "expires_at";
    static final String EXTRA_INVITATION_ID = "invitation_id";
    private static final Map<String, String> ACTIVE_INVITATIONS = new ConcurrentHashMap<>();
    static final long[] VIBRATION = {0, 800, 600, 800, 600, 800, 600, 800};

    private CallNotifications() {}

    static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.deleteNotificationChannel(CHANNEL_CALLS_V1); // no-op once it is gone
        NotificationChannel c = new NotificationChannel(CHANNEL_CALLS, ctx.getString(R.string.channel_calls), NotificationManager.IMPORTANCE_HIGH);
        c.setSound(ringtone(ctx), new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
        c.enableVibration(true);
        c.setVibrationPattern(VIBRATION);
        c.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        c.setShowBadge(false);
        nm.createNotificationChannel(c);
        NotificationChannel o = new NotificationChannel(CHANNEL_ONGOING, ctx.getString(R.string.channel_call_ongoing), NotificationManager.IMPORTANCE_LOW);
        o.setShowBadge(false);
        o.setSound(null, null);
        o.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(o);
    }

    /** Handles an FCM call_incoming. Returns false if it was ignored (expired / malformed). */
    static boolean onIncoming(Context ctx, Map<String, String> d) {
        return onIncoming(ctx, d, System.currentTimeMillis());
    }

    /** [receivedAt] is used only for compatibility with old pushes that have no absolute expiry. */
    static boolean onIncoming(Context ctx, Map<String, String> d, long receivedAt) {
        String callId = d.get("callId");
        if (callId == null || !callId.matches(CallApi.CALL_ID_RE)) return false;
        // A late delivery never earns another full ring window. New servers always supply expiresAt; the bounded
        // fallback is only for the previous push payload and is still confirmed against authoritative call state.
        long expiresAt = PushWakePolicy.localDeadline(receivedAt, parseLong(d.get("expiresAt"), 0), parseLong(d.get("sentAt"), 0));
        if (expiresAt <= 0) expiresAt = receivedAt + 30_000;
        if (expiresAt <= System.currentTimeMillis()) return false; // stale push: never ring for an old invitation
        String name = d.get("callerName");
        if (name == null || name.trim().isEmpty()) name = ctx.getString(R.string.app_name);
        name = name.trim();
        if (name.length() > 80) name = name.substring(0, 80);
        String photo = d.get("callerPhoto");
        boolean video = "1".equals(d.get("video")) || "true".equals(d.get("video"));
        CallApi.rememberDeclineToken(ctx, callId, d.get("declineToken"), expiresAt); // 0.3.2: session-less Decline
        show(ctx, callId, name, photo, video, expiresAt, d.get("invitationId"));
        return true;
    }

    static void show(Context ctx, String callId, String name, String photo, boolean video, long expiresAt) {
        show(ctx, callId, name, photo, video, expiresAt, null);
    }

    static void show(Context ctx, String callId, String name, String photo, boolean video, long expiresAt, String invitationId) {
        // One ringing door (t6093u): every ring is a video ring into the always-alive A/V room. An old build's audio
        // ring (video=false) rings the same video surface; the audio-call ring path is gone.
        video = true;
        if (invitationId == null || invitationId.isEmpty()) ACTIVE_INVITATIONS.remove(callId);
        else ACTIVE_INVITATIONS.put(callId, invitationId);
        ensureChannels(ctx);
        Intent full = IncomingCallActivity.intent(ctx, callId, name, photo, video, expiresAt, invitationId);
        if (MainActivity.isVisible()) {
            // A full-screen intent does not launch while the app is in front; show the same native overlay there.
            CallChrome.setIncomingOverlayVisible(true);
            try {
                ctx.startActivity(full);
                CallDiskLog.mark("banner_shown", "callId=" + callId + " invitationId=" + (invitationId == null ? "" : invitationId));
            } catch (RuntimeException e) {
                CallChrome.setIncomingOverlayVisible(false);
                CallDiskLog.mark("banner_failed:" + e.getClass().getSimpleName(), "callId=" + callId);
                Log.w(TAG, "incoming overlay failed: " + e.getClass().getSimpleName());
            }
        }
        PendingIntent fullPi = PendingIntent.getActivity(ctx, callId.hashCode(), full,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent accept = IncomingCallActivity.intent(ctx, callId, name, photo, video, expiresAt, invitationId).setAction(IncomingCallActivity.ACTION_ACCEPT);
        PendingIntent acceptPi = PendingIntent.getActivity(ctx, callId.hashCode() + 1, accept,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent declinePi = CallActionReceiver.pending(ctx, CallActionReceiver.ACTION_DECLINE, callId);

        Person caller = new Person.Builder().setName(name).setImportant(true).build();
        String text = ctx.getString(R.string.call_incoming_video); // one ringing door: always the video ring (t6093u)
        long timeout = Math.max(1_000, expiresAt - System.currentTimeMillis());
        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_CALLS)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setColor(ContextCompat.getColor(ctx, R.color.openlounge_accent))
                .setContentTitle(name)
                .setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setTimeoutAfter(timeout)
                .setContentIntent(fullPi)
                .setFullScreenIntent(fullPi, true)
                // < Android 8: no channels, so sound/vibration go on the notification itself
                .setSound(ringtone(ctx), AudioManager.STREAM_RING)
                .setVibrate(VIBRATION)
                .addPerson(caller);
        Notification n;
        try {
            b.setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, declinePi, acceptPi).setIsVideo(video));
            n = b.build();
        } catch (RuntimeException e) {
            // CallStyle refused on this device: plain actions instead
            b.setStyle(null)
                    .addAction(0, ctx.getString(R.string.call_decline), declinePi)
                    .addAction(0, ctx.getString(R.string.call_accept), acceptPi);
            n = b.build();
        }
        n.flags |= Notification.FLAG_INSISTENT; // keep ringing until answered / declined / cancelled
        if (Build.VERSION.SDK_INT >= 34) {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) {
                boolean granted = nm.canUseFullScreenIntent();
                CallDiskLog.mark("fsi_permission:" + (granted ? "granted" : "denied"), "callId=" + callId);
                if (!granted) {
                    Log.i(TAG, "full-screen intent not allowed: heads-up ring only");
                    FullScreenIntentPrompt.markRangWithoutFullScreen(ctx); // one more explainer after a real missed lock-screen ring
                }
            }
        }
        try {
            NotificationManagerCompat.from(ctx).notify(callId, NOTIF_ID, n);
            Log.i(TAG, "incoming call notification posted");
        } catch (SecurityException e) {
            CallDiskLog.mark("banner_failed:" + e.getClass().getSimpleName(), "callId=" + callId);
            Log.w(TAG, "POST_NOTIFICATIONS not granted: no native ring");
        }
    }

    static void cancel(Context ctx, String callId) {
        cancel(ctx, callId, null);
    }

    static void cancel(Context ctx, String callId, String invitationId) {
        if (callId == null) return;
        if (invitationId != null && !invitationId.isEmpty()) {
            String active = ACTIVE_INVITATIONS.get(callId);
            if (active != null && !invitationId.equals(active)) return;
        }
        ACTIVE_INVITATIONS.remove(callId);
        PushWake.release(callId); // ring over here: no push-wake ring for this call any more
        NotificationManagerCompat.from(ctx).cancel(callId, NOTIF_ID);
        IncomingCallActivity.dismiss(callId, invitationId);
    }

    /**
     * The incoming ring: android.resource://&lt;applicationId&gt;/raw/ol_ring_facetime_style (20 s, loops through
     * FLAG_INSISTENT). Addressed by name, since the channel stores this Uri across app updates and a numeric
     * resource id may differ from one build to the next.
     */
    static Uri ringtone(Context ctx) {
        android.content.res.Resources r = ctx.getResources();
        int id = R.raw.ol_ring_facetime_style;
        return new Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(ctx.getPackageName())
                .appendPath(r.getResourceTypeName(id))
                .appendPath(r.getResourceEntryName(id))
                .build();
    }

    static long parseLong(String s, long dflt) {
        try {
            return s == null ? dflt : (long) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }
}
