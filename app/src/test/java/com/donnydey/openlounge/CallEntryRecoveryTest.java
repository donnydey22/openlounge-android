package com.donnydey.openlounge;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.webkit.JavascriptInterface;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** DM header entry keeps signaling in the page; this bridge contributes only confirmed device connectivity. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class CallEntryRecoveryTest {
    @Test public void callEntryOnlineIsOriginGated() {
        Context context = RuntimeEnvironment.getApplication();
        SessionBridge bridge = new SessionBridge(context);
        bridge.setCurrentUrl("https://openlounge.app/dm/b");
        assertTrue("the no-op test host is online", bridge.callEntryOnline());
        bridge.setCurrentUrl("https://openlounge.app.evil.example/dm/b");
        assertFalse("an untrusted page cannot inspect native connectivity", bridge.callEntryOnline());
    }

    @Test public void activityAndJavascriptEntryPointsExist() throws Exception {
        assertNotNull(MainActivity.class.getMethod("callEntryOnline"));
        assertNotNull(SessionBridge.Host.class.getMethod("callEntryOnline"));
        assertNotNull(SessionBridge.class.getMethod("callEntryOnline").getAnnotation(JavascriptInterface.class));
    }
}
