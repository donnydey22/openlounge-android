package com.donnydey.openlounge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Bundle;

import androidx.core.app.NotificationCompat;

import com.google.firebase.messaging.RemoteMessage;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** A link join is an ordinary social alert, never an incoming call. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CallJoinedNotificationTest {
    @Test public void callJoinedPostsNormalAlertAndStartsNoCallComponent() {
        Context ctx = RuntimeEnvironment.getApplication();
        OpenLoungeMessagingService service = Robolectric.buildService(OpenLoungeMessagingService.class).create().get();
        Bundle data = new Bundle();
        data.putString("type", "call_joined");
        data.putString("title", "Open Lounge");
        data.putString("body", "Donny joined your Open Lounge call — tap to join");
        data.putString("tag", "call-joined:c1:a");
        data.putString("url", "/call/c1");
        data.putString("callId", "c1");
        data.putString("by", "a");
        service.onMessageReceived(new RemoteMessage(data));

        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        Notification n = Shadows.shadowOf(nm).getNotification("call-joined:c1:a", 0);
        assertNotNull(n);
        assertEquals("social", n.getChannelId());
        assertEquals(NotificationCompat.PRIORITY_DEFAULT, n.priority);
        assertEquals(NotificationCompat.CATEGORY_SOCIAL, n.category);
        assertNull(n.fullScreenIntent);
        assertNotNull(n.contentIntent);
        assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
        assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
        assertNull(Shadows.shadowOf(nm).getNotification("c1", CallNotifications.NOTIF_ID));
    }
}
