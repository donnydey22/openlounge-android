package com.donnydey.openlounge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.splashscreen.SplashScreen;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONArray;
import org.json.JSONObject;

import android.database.Cursor;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.PhoneNumberUtils;
import android.telephony.TelephonyManager;
import android.view.HapticFeedbackConstants;
import android.content.res.Configuration;
import android.graphics.Color;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import android.media.AudioDeviceInfo;
import android.media.AudioDeviceCallback;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.util.List;

public class MainActivity extends AppCompatActivity implements SessionBridge.Host, CallMediaCoordinator.Host, OlCallPermissionPrompt.Launcher {
    private NativePhoneAuth phoneAuth;

    @Override
    public void phoneAuthStart(String reqId, String e164) {
        if (phoneAuth == null) phoneAuth = new NativePhoneAuth(this, webView);
        phoneAuth.start(reqId, e164);
    }

    @Override
    public void phoneAuthConfirm(String reqId, String code) {
        if (phoneAuth == null) phoneAuth = new NativePhoneAuth(this, webView);
        phoneAuth.confirm(reqId, code);
    }

    private WebView webView;
    private LinearLayout setupPanel;
    private LinearLayout loadingPanel;
    private LinearLayout errorPanel;
    private TextView errorText;
    private ImageButton gearButton;
    private TextInputEditText urlInput;

    private SessionBridge sessionBridge;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** one-time 0.2.1 → 0.2.3 move from the railway.app origin to openlounge.app (see migrateLegacyOrigin) */
    private boolean migrating = false;
    // 0.3.1 calls: the live activity (for notification Hang up / Decline fallback) + call audio state
    private static WeakReference<MainActivity> live = new WeakReference<>(null);


    /** Read-only: existing page call-screen presence (data-presence), if the WebView is up. */
    static void peekLivePresence(android.webkit.ValueCallback<String> done) {
        MainActivity a = live.get();
        if (a == null || a.webView == null) { done.onReceiveValue(null); return; }
        a.webView.evaluateJavascript(CallPresence.PEEK_JS, done);
    }

    /** Read-only: existing page call-screen profile photo src, if the WebView is up. */
    static void peekLivePhoto(android.webkit.ValueCallback<String> done) {
        MainActivity a = live.get();
        if (a == null || a.webView == null) { done.onReceiveValue(null); return; }
        a.webView.evaluateJavascript(CallPresence.PEEK_PHOTO_JS, done);
    }
    /** Read-only: existing page call-screen display name (the person's current profile name), if the WebView is up. */
    static void peekLiveName(android.webkit.ValueCallback<String> done) {
        MainActivity a = live.get();
        if (a == null || a.webView == null) { done.onReceiveValue(null); return; }
        a.webView.evaluateJavascript(CallPresence.PEEK_NAME_JS, done);
    }
    private volatile boolean pageLoaded = false;
    /** Main activity is resumed; only then may an FCM payload be exposed to the already-visible WebView. */
    private volatile boolean activityForeground = false;

    /** true while the main activity is resumed (CallService: Android 14+ microphone FGS type needs a visible start) */
    static boolean isVisible() {
        MainActivity a = live.get();
        return a != null && a.activityForeground;
    }
    private boolean callAudioOn = false;
    private final AudioManager.OnAudioFocusChangeListener callFocus = focusChange -> {};
    private boolean callSpeaker = true;
    /** explicit route pick from the call screen; null = automatic (headset first, else speaker/earpiece toggle) */
    private CallAudioRoute.Device callUserPick = null;
    private String lastRouteReport = null;
    private String callId = null;
    private String callInvitationId = null;
    private String callName = null;
    private AudioManager callAudioManager;
    private CallWakeLocks callWake;
    private int modeBeforeCall = AudioManager.MODE_NORMAL;
    private boolean callDeviceCallbackRegistered = false;
    private final AudioDeviceCallback callDeviceCallback = new AudioDeviceCallback() {
        // a device connected/disconnected: new situation → automatic routing again (and the page announces the change)
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            handler.post(() -> { if (callAudioOn) { callUserPick = null; applyCallRoute(); } });
        }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            handler.post(() -> { if (callAudioOn) { callUserPick = null; applyCallRoute(); } });
        }
    };
    private int loadRetries = 0;
    private final Runnable retryLoad = this::loadConfiguredUrl;

    private PermissionRequest pendingWebPerm;
    /** FX-062: WebView mic + camera requests arrive back to back on call accept. One system dialog at a time, in order;
     *  a second request used to overwrite pendingWebPerm and relaunch the launcher over an open dialog, so the first
     *  (microphone) request was never answered, its getUserMedia hung and the call sat on "Connecting". */
    private final java.util.ArrayDeque<PermissionRequest> webPermQueue = new java.util.ArrayDeque<>();
    private ValueCallback<Uri[]> fileCallback;

    /** Call-flow permissions only (tap-to-call / mid-call video). Separate from the WebView queue. */
    private final ActivityResultLauncher<String[]> callPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    OlCallPermissionPrompt::onLaunchResult);

    @Override
    public void launchCallPermissions(String[] permissions) {
        callPermLauncher.launch(permissions);
    }

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                boolean granted = true;
                for (java.util.Map.Entry<String, Boolean> e : result.entrySet()) {
                    // Bluetooth is optional: denying it must never block the microphone/camera.
                    if (Manifest.permission.BLUETOOTH_CONNECT.equals(e.getKey())) continue;
                    Boolean v = e.getValue();
                    if (v == null || !v) {
                        granted = false;
                        break;
                    }
                }
                if (callAudioOn) applyCallRoute();
                PermissionRequest req = pendingWebPerm;
                pendingWebPerm = null;
                if (req != null) answerWebPermission(req);
                // FX-062: next queued WebView request (mic, then camera) only after this dialog closed
                handler.post(this::nextWebPermission);
            });

    /** deep link from a tapped notification, applied once the WebView is ready */
    private String pendingOpenPath = null;

    private final ActivityResultLauncher<String> contactsPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) readContactsAsync();
                else deliverContacts("{\"granted\":false}");
            });

    private final ActivityResultLauncher<String> notifPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {});

    private final ActivityResultLauncher<Intent> settingsLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK) {
                    loadConfiguredUrl();
                }
            });

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileCallback == null) return;
                Uri[] uris = WebChromeClient.FileChooserParams.parseResult(
                        result.getResultCode(), result.getData());
                fileCallback.onReceiveValue(uris);
                fileCallback = null;
            });

    private LaunchOverlay launchOverlay;

    // ---- opt-in biometric app lock (BiometricLock) ----
    private View lockOverlay;
    private View lockActions;
    private TextView lockMessage;
    private boolean locked = false;
    /** Set when opening /call/…?accept=1 so showLock is skipped until the call connects. */
    private boolean unlockForCall = false;
    private boolean prompting = false;
    /** elapsedRealtime when the app went to the background; 0 = cold start */
    private long backgroundedAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Static native splash = plain brand background (no icon); the wordmark animation is LaunchOverlay.
        SplashScreen splash = SplashScreen.installSplashScreen(this);
        splash.setOnExitAnimationListener(v -> v.remove()); // hand off instantly: overlay has the same bg
        super.onCreate(savedInstanceState);
        live = new WeakReference<>(this);
        setContentView(R.layout.activity_main);
        watchNetworkHandoff();
        EdgeToEdge.apply(this, findViewById(R.id.root)); // 0.3.0: target SDK 36 (edge-to-edge enforced on Android 15+)
        // 0.3.0: predictive back (default on for target 36) never calls onBackPressed(); use the dispatcher
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (locked) { moveTaskToBack(true); return; }
                if (callId != null || CallMediaCoordinator.isActive()) { if (!enterCallPip("back")) moveTaskToBack(true); return; }
                if (webView != null && webView.getVisibility() == View.VISIBLE && webView.canGoBack()) {
                    webView.goBack();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });
        pendingOpenPath = openPathFrom(getIntent());
        OpenLoungeMessagingService.ensureChannels(this);
        PushTokens.setListener(token -> handler.post(() -> {
            if (webView != null && !migrating)
                webView.evaluateJavascript("window.__olPushToken&&window.__olPushToken(" + JSONObject.quote(token) + ")", null);
        }));
        PushTokens.refresh(this);
        launchOverlay = new LaunchOverlay(findViewById(R.id.launch_overlay), findViewById(R.id.launch_word));
        launchOverlay.start();

        webView = findViewById(R.id.webview);
        installCallVideoViews();
        setupPanel = findViewById(R.id.setup_panel);
        loadingPanel = findViewById(R.id.loading_panel);
        errorPanel = findViewById(R.id.error_panel);
        errorText = findViewById(R.id.error_text);
        gearButton = findViewById(R.id.btn_gear);
        urlInput = findViewById(R.id.url_input);

        findViewById(R.id.btn_save).setOnClickListener(v -> saveFromSetup());
        findViewById(R.id.btn_retry).setOnClickListener(v -> loadConfiguredUrl());
        findViewById(R.id.btn_change_url).setOnClickListener(v -> openSettings());
        gearButton.setOnClickListener(v -> openSettings());

        lockOverlay = findViewById(R.id.lock_overlay);
        lockActions = findViewById(R.id.lock_actions);
        lockMessage = findViewById(R.id.lock_message);
        findViewById(R.id.btn_unlock).setOnClickListener(v -> promptUnlock(false));
        findViewById(R.id.btn_unlock_other).setOnClickListener(v -> promptUnlock(true));
        // cold start: lock before anything from the WebView is visible (the page still loads behind the overlay).
        // Incoming-call Accept deep links bypass the lock so the user can join immediately.
        if (CallLockPolicy.isCallAcceptPath(pendingOpenPath)) {
            unlockForCall = true;
        } else if (BiometricLock.shouldLock(BiometricLock.isEnabled(this), 0, 0, BiometricLock.LOCK_AFTER_MS)) {
            showLock();
        }

        setupWebView();

        String url = Prefs.getServerUrl(this);
        if (Prefs.isValidUrl(url)) {
            loadConfiguredUrl();
        } else {
            showSetup();
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);

        // Durable native token store mirrored by src/lib/session.ts (window.OpenLoungeNative)
        sessionBridge = new SessionBridge(this, this);
        // 0.3.16 native call media: process-wide (survives page reloads); this activity is its page relay
        CallMediaCoordinator.init(this);
        CallMediaCoordinator.setHost(this);
        // native feel: theme-colored background (no white flash before the page paints), no overscroll glow
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO;
        webView.setBackgroundColor(Color.parseColor(dark ? "#0b0b0d" : "#f4f3ee"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.addJavascriptInterface(sessionBridge, SessionBridge.JS_NAME);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                java.util.Set<String> origins = new java.util.HashSet<>(java.util.Arrays.asList(
                        "https://openlounge.app", "https://www.openlounge.app", Prefs.LEGACY_RAILWAY_URL));
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, SessionBridge.BIOMETRICS_SHIM, origins);
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, SessionBridge.CALLS_FLAG, origins);
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, SessionBridge.NATIVE_MEDIA_SHIM, origins);
                if (Prefs.nativeCallUi(this)) androidx.webkit.WebViewCompat.addDocumentStartJavaScript(webView, CallWebOverlay.HIDE_JS, origins);
            } catch (Exception ignored) {
            }
        }

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        // Always fetch fresh HTML/JS so "Let's go" fixes ship to the WebView.
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setUserAgentString(s.getUserAgentString()
                + " OpenLounge/android/" + BuildConfig.VERSION_NAME + "(" + BuildConfig.VERSION_CODE + ")"
                + " OpenLoungeAndroid/" + BuildConfig.VERSION_NAME);

        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            // Let the web app control its own theme via Settings toggle
            WebSettingsCompat.setForceDark(s, WebSettingsCompat.FORCE_DARK_OFF);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                sessionBridge.setCurrentUrl(url);
                pageLoaded = false;
                if (!migrating) showLoading();
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                sessionBridge.setCurrentUrl(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                if (migrating) {
                    if (url != null && url.startsWith(Prefs.LEGACY_RAILWAY_URL)) readLegacyOriginSession();
                    return;
                }
                loadRetries = 0;
                view.evaluateJavascript(SessionBridge.BIOMETRICS_SHIM, null); // no-op if already defined
                view.evaluateJavascript(SessionBridge.CALLS_FLAG, null);
                view.evaluateJavascript(SessionBridge.NATIVE_MEDIA_SHIM, null);
                // one call screen: the native first design; the page's CallOverlay stays hidden under it
                if (Prefs.nativeCallUi(MainActivity.this)) view.evaluateJavascript(CallWebOverlay.HIDE_JS, null);
                pageLoaded = true;
                showWeb();
                launchOverlay.markReady();
                scheduleFsiPrompt();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request == null || !request.isForMainFrame()) return;
                if (migrating) {
                    // can't reach the old origin right now: carry on, try the migration again next launch
                    finishMigration(false);
                    return;
                }
                // No raw network errors on screen: a calm message and a quiet automatic retry.
                showError(getString(R.string.offline_message));
                handler.removeCallbacks(retryLoad);
                long delay = Math.min(30_000L, 2_000L << Math.min(loadRetries++, 4));
                handler.postDelayed(retryLoad, delay);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                boolean web = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
                if (web && (Prefs.isTrustedOrigin(uri) || isConfiguredHost(uri))) {
                    return false; // stays in the app
                }
                // 0.3.0: other sites open in a Chrome Custom Tab over the app; tel:, mailto:, … go to the system
                InAppBrowser.open(MainActivity.this, uri);
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> handleWebPermission(request));
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    fileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                // no-op; loading panel covers initial load
            }
        });
    }

    private void handleWebPermission(PermissionRequest request) {
        // only our own site may use the mic/camera
        if (request.getOrigin() == null || !isConfiguredHost(request.getOrigin())) {
            request.deny();
            return;
        }
        List<String> androidPerms = new ArrayList<>();
        boolean wantsRoomAudio = false;
        for (String res : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                androidPerms.add(Manifest.permission.RECORD_AUDIO);
                // Headset mics (BT SCO / LE audio) need BLUETOOTH_CONNECT at runtime on Android 12+.
                if (Build.VERSION.SDK_INT >= 31) androidPerms.add(Manifest.permission.BLUETOOTH_CONNECT);
                wantsRoomAudio = true;
            } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                androidPerms.add(Manifest.permission.CAMERA);
            }
        }
        if (wantsRoomAudio && callId == null) roomAudio(true);
        wantsRoomAudio = false;
        if (androidPerms.isEmpty()) {
            request.grant(request.getResources());
            return;
        }
        List<String> needed = new ArrayList<>();
        for (String p : androidPerms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (needed.isEmpty()) {
            request.grant(request.getResources());
        } else {
            webPermQueue.add(request);
            nextWebPermission();
        }
    }

    private void nextWebPermission() {
        if (pendingWebPerm != null) return; // a system dialog is up: wait for its result
        PermissionRequest next;
        while ((next = webPermQueue.poll()) != null) {
            List<String> needed = new ArrayList<>();
            for (String res : next.getResources()) {
                String p = PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) ? Manifest.permission.RECORD_AUDIO
                        : PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) ? Manifest.permission.CAMERA : null;
                if (p != null && ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED && !needed.contains(p)) needed.add(p);
            }
            if (Build.VERSION.SDK_INT >= 31 && needed.contains(Manifest.permission.RECORD_AUDIO)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (needed.isEmpty()) { answerWebPermission(next); continue; } // granted meanwhile by the earlier dialog
            pendingWebPerm = next;
            permissionLauncher.launch(needed.toArray(new String[0]));
            return;
        }
    }

    /** Grant exactly the resources the user allowed: a denied camera keeps the call going on audio (and vice versa). */
    private void answerWebPermission(PermissionRequest req) {
        List<String> ok = new ArrayList<>();
        for (String res : req.getResources()) {
            String p = PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) ? Manifest.permission.RECORD_AUDIO
                    : PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) ? Manifest.permission.CAMERA : null;
            if (p == null || ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED) ok.add(res);
        }
        try {
            if (ok.isEmpty()) req.deny();
            else req.grant(ok.toArray(new String[0]));
        } catch (IllegalStateException ignored) {
            // the page already gave up on this request (navigated / call ended)
        }
    }

    private void saveFromSetup() {
        String raw = urlInput.getText() != null ? urlInput.getText().toString() : "";
        if (!Prefs.isValidUrl(raw)) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_LONG).show();
            return;
        }
        Prefs.setServerUrl(this, raw);
        loadConfiguredUrl();
    }

    private boolean isConfiguredHost(Uri uri) {
        Uri conf = Uri.parse(Prefs.getServerUrl(this));
        return conf.getHost() != null && conf.getHost().equalsIgnoreCase(uri.getHost());
    }

    private void loadConfiguredUrl() {
        handler.removeCallbacks(retryLoad);
        webView.clearCache(true); // HTTP cache only — localStorage, cookies and the token store are kept
        CookieManager.getInstance().flush();
        String url = Prefs.getServerUrl(this);
        if (!Prefs.isValidUrl(url)) {
            showSetup();
            return;
        }
        if (!Prefs.originMigrated(this) && !sessionBridge.hasStoredSession()
                && !url.startsWith(Prefs.LEGACY_RAILWAY_URL)) {
            migrateLegacyOrigin();
            return;
        }
        ensureMicPermissionThen(() -> {
            showLoading();
            String target = withPendingPath(url);
            sessionBridge.setCurrentUrl(target);
            CallDiskLog.mark("reload", "loadUrl site 1"); webView.loadUrl(target);
        });
    }

    /**
     * 0.2.1 and earlier opened https://openlounge-production.up.railway.app, so a signed-in user's token lives in
     * THAT origin's localStorage. 0.2.3 opens https://openlounge.app (separate localStorage). Before the first
     * load, open a tiny same-origin page on the old origin (/api/health, plain JSON), read the stored session
     * from its localStorage and seed the native token store, which the web app adopts on launch. Nobody is
     * signed out by the update.
     */
    private void migrateLegacyOrigin() {
        migrating = true;
        showLoading();
        String legacy = Prefs.LEGACY_RAILWAY_URL + "/api/health";
        sessionBridge.setCurrentUrl(legacy);
        CallDiskLog.mark("reload", "loadUrl site 2"); webView.loadUrl(legacy);
        handler.postDelayed(() -> {
            if (migrating) finishMigration(false);
        }, 8_000);
    }

    private static final String READ_LEGACY_JS =
            "(function(){try{var g=function(k){try{return localStorage.getItem(k)}catch(e){return null}};"
                    + "var r=g('openlounge:session')||g('lounge:session')||g('clubroom:session');if(!r)return '';"
                    + "var a=null;try{a=JSON.parse(g('openlounge:access')||'null')}catch(e){}"
                    + "return JSON.stringify({v:1,refresh:r,access:(a&&a.t)||null,accessExp:(a&&a.exp)||0,"
                    + "uid:g('openlounge:uid'),savedAt:Number(g('openlounge:saved'))||0})}catch(e){return ''}})()";

    private void readLegacyOriginSession() {
        webView.evaluateJavascript(READ_LEGACY_JS, value -> {
            try {
                // evaluateJavascript hands back a JSON-encoded JS value
                String decoded = value == null || "null".equals(value) ? "" : new JSONArray("[" + value + "]").getString(0);
                if (decoded.length() >= 20) sessionBridge.seedIfEmpty(decoded);
            } catch (Exception ignored) {
            }
            finishMigration(true);
        });
    }

    private void finishMigration(boolean done) {
        if (!migrating) return;
        migrating = false;
        if (done) Prefs.setOriginMigrated(this);
        webView.stopLoading();
        loadConfiguredUrlAfterMigration();
    }

    private void loadConfiguredUrlAfterMigration() {
        String url = Prefs.getServerUrl(this);
        ensureMicPermissionThen(() -> {
            showLoading();
            String target = withPendingPath(url);
            sessionBridge.setCurrentUrl(target);
            CallDiskLog.mark("reload", "loadUrl site 3"); webView.loadUrl(target);
        });
    }

    private void ensureMicPermissionThen(Runnable next) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            next.run();
            return;
        }
        // Store compliance (Play User Data / Apple 5.1.1(iv)): no mic/camera prompt at launch. The OS prompt is shown
        // in context, when the user first speaks / joins a call (WebChromeClient.onPermissionRequest → handleWebPermission).
        next.run();
    }

    private void openSettings() {
        settingsLauncher.launch(new Intent(this, SettingsActivity.class));
    }

    private void showSetup() {
        if (launchOverlay != null) launchOverlay.markReady();
        setupPanel.setVisibility(View.VISIBLE);
        loadingPanel.setVisibility(View.GONE);
        errorPanel.setVisibility(View.GONE);
        webView.setVisibility(View.GONE);
        gearButton.setVisibility(View.GONE);
        urlInput.setText(Prefs.getServerUrl(this));
    }

    private void showLoading() {
        setupPanel.setVisibility(View.GONE);
        loadingPanel.setVisibility(View.VISIBLE);
        errorPanel.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        gearButton.setVisibility(View.GONE);
    }

    private void showWeb() {
        setupPanel.setVisibility(View.GONE);
        loadingPanel.setVisibility(View.GONE);
        errorPanel.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        gearButton.setVisibility(View.GONE); // no developer chrome over the app
    }

    private void showError(String msg) {
        if (launchOverlay != null) launchOverlay.markReady();
        setupPanel.setVisibility(View.GONE);
        loadingPanel.setVisibility(View.GONE);
        errorPanel.setVisibility(View.VISIBLE);
        webView.setVisibility(View.GONE);
        gearButton.setVisibility(View.VISIBLE);
        errorText.setText(msg);
    }

    // ---------- 0.2.5: notifications deep link, push token, share, contacts, haptics ----------

    private static String openPathFrom(Intent i) {
        if (i == null) return null;
        Uri data = i.getData();
        if (data != null && "openlounge".equals(data.getScheme()) && "auth".equals(data.getHost())) {
            // OAuth return from the Custom Tab → the web app's /auth/complete (it redeems the code with its PKCE verifier)
            String q = data.getEncodedQuery();
            return (q == null || q.length() > 2000) ? "/auth/complete" : "/auth/complete?" + q;
        }
        if (data != null && "openlounge".equals(data.getScheme()) && "call".equals(data.getHost())) {
            String path = data.getEncodedPath();
            return path != null && path.matches("^/[A-Za-z0-9_-]{1,64}$") ? "/call" + path : null;
        }
        if (data != null && "https".equals(data.getScheme()) && "openlounge.app".equals(data.getHost())) {
            String path = data.getEncodedPath();
            if (path != null && path.matches("^/call/[A-Za-z0-9_-]{1,64}$")) {
                String q = data.getEncodedQuery();
                return q == null || q.isEmpty() ? path : (q.length() <= 300 && !q.contains("\\") ? path + "?" + q : path);
            }
            return null;
        }
        String p = i.getStringExtra(OpenLoungeMessagingService.EXTRA_OPEN_PATH);
        // relative in-app paths only ("/room/x", "/messages/u_1") — never another origin
        if (p == null || !p.startsWith("/") || p.startsWith("//") || p.contains("\\") || p.length() > 300) return null;
        return p;
    }

    private String withPendingPath(String base) {
        String p = pendingOpenPath;
        pendingOpenPath = null;
        if (p == null) return base;
        bypassLockForCallPath(p);
        Uri b = Uri.parse(base);
        return b.getScheme() + "://" + b.getEncodedAuthority() + p;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String p = openPathFrom(intent);
        if (p == null || webView == null) return;
        bypassLockForCallPath(p);
        String base = Prefs.getServerUrl(this);
        if (!Prefs.isValidUrl(base) || migrating) {
            pendingOpenPath = p;
            return;
        }
        // client-side navigation keeps the socket/session alive; full load as fallback
        // Accept on a warm page: accept in place (no navigation/reboot; same as iOS 0.3.11) — web __olAcceptCall
        String acceptId = null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^/call/([A-Za-z0-9_-]{1,64})\\?accept=1(?:&.*)?$").matcher(p);
        if (m.find()) acceptId = m.group(1);
        String pre = acceptId == null ? "" : "try{if(window.__olAcceptCall&&window.__olAcceptCall(" + JSONObject.quote(acceptId) + "))return 1}catch(e){}";
        String js = "(function(){" + pre + "try{if(window.next&&window.next.router){window.next.router.push(" + JSONObject.quote(p) + ");return 1}}catch(e){}location.assign("
                + JSONObject.quote(p) + ");return 1})()";
        webView.evaluateJavascript(js, null);
    }

    @Override
    public String pushToken() {
        return PushTokens.get(this);
    }

    @Override
    public void share(String text, String url) {
        handler.post(() -> {
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, (text + " " + url).trim());
            startActivity(Intent.createChooser(send, getString(R.string.share_title)));
        });
    }

    @Override
    public void copy(String text) {
        android.content.ClipboardManager clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Open Lounge call link", text == null ? "" : text));
    }

    @Override
    public String contactsPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                ? "granted"
                : (getSharedPreferences("ol_perm", MODE_PRIVATE).getBoolean("contactsAsked", false)
                        && !shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)) ? "denied" : "prompt";
    }

    /** The web app shows its explainer first; only then calls this, which shows the OS prompt if needed. */
    @Override
    public void requestContacts() {
        handler.post(() -> {
            if ("granted".equals(contactsPermission())) readContactsAsync();
            else {
                getSharedPreferences("ol_perm", MODE_PRIVATE).edit().putBoolean("contactsAsked", true).apply();
                contactsPermLauncher.launch(Manifest.permission.READ_CONTACTS); // if permanently denied this returns false at once → page shows Open Settings
            }
        });
    }

    private void readContactsAsync() {
        new Thread(() -> {
            String country = countryIso();
            Map<String, List<String>> byName = new LinkedHashMap<>();
            try (Cursor c = getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, null)) {
                while (c != null && c.moveToNext()) { // no cap: the page batches matching
                    String name = c.getString(0);
                    String num = c.getString(1);
                    if (num == null) continue;
                    String e164 = PhoneNumberUtils.formatNumberToE164(num, country);
                    List<String> l = byName.get(name == null ? "" : name);
                    if (l == null) byName.put(name == null ? "" : name, l = new ArrayList<>());
                    l.add(e164 != null ? e164 : num);
                }
            } catch (Exception ignored) {
            }
            try {
                JSONArray arr = new JSONArray();
                for (Map.Entry<String, List<String>> e : byName.entrySet())
                    arr.put(new JSONObject().put("name", e.getKey()).put("numbers", new JSONArray(e.getValue())));
                deliverContacts(new JSONObject().put("granted", true).put("country", country).put("accessPrivileges", "all").put("contacts", arr).toString());
            } catch (Exception e) {
                deliverContacts("{\"granted\":false}");
            }
        }).start();
    }

    private String countryIso() {
        try {
            TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
            String iso = tm != null ? tm.getSimCountryIso() : null;
            if (iso != null && iso.length() == 2) return iso.toUpperCase(Locale.US);
        } catch (Exception ignored) {
        }
        String c = Locale.getDefault().getCountry();
        return c == null || c.isEmpty() ? "US" : c.toUpperCase(Locale.US);
    }

    /** Contacts stay on the device side of the bridge; the page hashes numbers before anything is uploaded. */
    private void deliverContacts(String json) {
        handler.post(() -> {
            if (webView != null) webView.evaluateJavascript("window.__olContacts&&window.__olContacts(" + JSONObject.quote(json) + ")", null);
        });
    }

    @Override
    public void openAppSettings() {
        handler.post(() -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
    }

    @Override
    public void requestNotificationPermission() {
        handler.post(() -> {
            if (Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
            PushTokens.refresh(this);
        });
    }

    @Override
    public void openAuth(String url) {
        handler.post(() -> {
            Uri u = Uri.parse(url);
            if (!"https".equalsIgnoreCase(u.getScheme()) || !(Prefs.isTrustedOrigin(u) || isConfiguredHost(u))
                    || u.getPath() == null || !u.getPath().matches("/(api/)?auth/(google|apple|link)/.*")) return;
            try {
                new androidx.browser.customtabs.CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, u);
            } catch (Exception e) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
            }
        });
    }

    @Override
    public void setBadge(int count) {
        AppBadge.set(getApplicationContext(), count);
        if (count == 0) {
            // everything read: drop the DM notifications still in the shade
            try { androidx.core.app.NotificationManagerCompat.from(this).cancelAll(); } catch (Exception ignored) {}
        }
    }

    // ---------- biometric app lock ----------

    private void showLock() {
        if (unlockForCall) return; // Accept /call/…?accept=1 is in flight — never cover the call UI
        locked = true;
        lockMessage.setText(R.string.lock_locked);
        lockActions.setVisibility(View.GONE);
        lockOverlay.setVisibility(View.VISIBLE);
        if (webView != null) webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        dispatchNativeLock(true);
        dispatchNativeVisibility(false); // presence:visible false → server sends FCM CallStyle ring
    }

    private void hideLock() {
        locked = false;
        unlockForCall = false;
        lockOverlay.setVisibility(View.GONE);
        if (webView != null) webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        dispatchNativeLock(false);
        if (activityForeground) dispatchNativeVisibility(true);
    }

    /** Tell the page the App Lock overlay is up/down (openlounge:native-lock). */
    private void dispatchNativeLock(boolean lockedNow) {
        if (webView == null || migrating) return;
        webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('openlounge:native-lock',{detail:{locked:"
                + lockedNow + "}}))", null);
    }

    /** Clear App Lock for an incoming-call deep link so Accept can join immediately. */
    private void bypassLockForCallPath(String path) {
        if (!CallLockPolicy.isCallAcceptPath(path)) return;
        unlockForCall = true;
        if (locked || (lockOverlay != null && lockOverlay.getVisibility() == View.VISIBLE)) hideLock();
    }

    private void promptUnlock(boolean otherWay) {
        if (prompting) return;
        if (!BiometricLock.isAvailable(this)) { // device security was removed: never lock the user out
            BiometricLock.setEnabledFlag(this, false);
            hideLock();
            return;
        }
        prompting = true;
        lockActions.setVisibility(View.GONE);
        BiometricLock.prompt(this, getString(R.string.lock_prompt_title), null, otherWay, (status, msg) -> {
            prompting = false;
            if ("success".equals(status)) {
                hideLock();
            } else if ("unavailable".equals(status) && !BiometricLock.isAvailable(this)) {
                BiometricLock.setEnabledFlag(this, false);
                hideLock();
            } else {
                // cancelled / failed: stay locked, offer retry and "Use another way" (device PIN / pattern / password)
                lockMessage.setText("cancelled".equals(status) ? getString(R.string.lock_locked) : getString(R.string.lock_failed));
                lockActions.setVisibility(View.VISIBLE);
            }
        });
    }

    @Override
    public boolean biometricsAvailable() {
        return BiometricLock.isAvailable(this);
    }

    @Override
    public boolean biometricsEnabled() {
        return BiometricLock.isEnabled(this);
    }

    @Override
    public void biometricsSetEnabled(String reqId, boolean on) {
        handler.post(() -> {
            if (!on) {
                BiometricLock.setEnabledFlag(this, false);
                deliverBio(reqId, false);
                return;
            }
            if (prompting) { deliverBio(reqId, BiometricLock.isEnabled(this)); return; }
            prompting = true;
            // turning it on requires a successful prompt first
            BiometricLock.prompt(this, getString(R.string.lock_prompt_enable), null, false, (status, msg) -> {
                prompting = false;
                boolean ok = "success".equals(status);
                if (ok) BiometricLock.setEnabledFlag(this, true);
                deliverBio(reqId, BiometricLock.isEnabled(this));
            });
        });
    }

    @Override
    public void biometricsAuthenticate(String reqId) {
        handler.post(() -> {
            if (prompting || !BiometricLock.isAvailable(this) || !BiometricLock.isEnabled(this)) { deliverBio(reqId, false); return; }
            prompting = true;
            BiometricLock.prompt(this, getString(R.string.lock_prompt_title), null, false, (status, msg) -> {
                prompting = false;
                deliverBio(reqId, "success".equals(status));
            });
        });
    }

    private void deliverBio(String reqId, boolean enabled) {
        if (webView != null)
            webView.evaluateJavascript("window.__olBio&&window.__olBio(" + JSONObject.quote(reqId) + ",'" + enabled + "')", null);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!prompting) backgroundedAt = android.os.SystemClock.elapsedRealtime();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (backgroundedAt > 0 && !locked && BiometricLock.shouldLock(BiometricLock.isEnabled(this), backgroundedAt,
                android.os.SystemClock.elapsedRealtime(), BiometricLock.LOCK_AFTER_MS)) {
            showLock();
        }
        backgroundedAt = 0;
    }

    @Override
    public void haptic(String type) {
        // legacy 0.2.x names (raiseHand/joinStage/sendDm) map onto the 0.3.0 vocabulary
        String t = "joinStage".equals(type) ? "success" : ("raiseHand".equals(type) || "sendDm".equals(type)) ? "light" : type;
        haptics(t);
    }

    @Override
    public void haptics(String type) {
        handler.post(() -> NativeHaptics.play(this, webView, type));
    }

    @Override
    public void openBrowser(String url) {
        handler.post(() -> {
            Uri u = Uri.parse(url);
            if (InAppBrowser.isWeb(u) && (Prefs.isTrustedOrigin(u) || isConfiguredHost(u))) {
                if (webView != null) webView.loadUrl(u.toString()); // openlounge.app stays in the app
            } else {
                InAppBrowser.open(this, u);
            }
        });
    }

    /** Tell the page the app went to the background / came back (a WebView often keeps reporting "visible"). */
    private void dispatchNativeVisibility(boolean visible) {
        if (webView == null || migrating) return;
        webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('openlounge:native-visibility',{detail:{visible:"
                + visible + "}}))", null);
    }

    @Override
    protected void onPause() {
        activityForeground = false;
        OlCallPermissionPrompt.detach(this);
        super.onPause();
        CookieManager.getInstance().flush();
        dispatchNativeVisibility(CallLockPolicy.shouldReportVisible(false, locked, CallChrome.ownOverlayVisible()));
        // privacy: cover the page in the recents thumbnail while the lock is on (unless our own prompt is up)
        if (!prompting && !locked && BiometricLock.isEnabled(this)) lockOverlay.setVisibility(View.VISIBLE);
    }

    // ---------- 0.3.2: Android 14+ full-screen call permission, one-time prompt (FullScreenIntentPrompt) ----------
    private androidx.appcompat.app.AlertDialog fsiDialog;
    private final Runnable fsiCheck = () -> {
        if (isFinishing() || locked || prompting || !pageLoaded || (fsiDialog != null && fsiDialog.isShowing())) return;
        if (!hasWindowFocus()) return; // something else (permission sheet, Custom Tab) is in front: next resume
        fsiDialog = FullScreenIntentPrompt.maybeShow(this);
    };

    private void scheduleFsiPrompt() {
        if (Build.VERSION.SDK_INT < 34) return;
        handler.removeCallbacks(fsiCheck);
        handler.postDelayed(fsiCheck, 3_000); // after the launch animation / first paint
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityForeground = true;
        OlCallPermissionPrompt.attach(this);
        dispatchNativeVisibility(CallLockPolicy.shouldReportVisible(true, locked, CallChrome.ownOverlayVisible()));
        if (locked) dispatchNativeLock(true);
        scheduleFsiPrompt();
        if (locked) {
            if (!prompting && lockActions.getVisibility() != View.VISIBLE) handler.post(() -> promptUnlock(false));
        } else if (lockOverlay != null) {
            lockOverlay.setVisibility(View.GONE);
        }
    }

    // ---------- 0.3.1: native call ringing / in-call (NATIVE_SPEC.md §4, §5) ----------

    /** Native FCM → page only while the already-loaded WebView is visibly foregrounded. */
    static boolean dispatchForegroundNotification(ForegroundNotification notice) {
        MainActivity a = live.get();
        if (notice == null || a == null || a.isFinishing() || !a.activityForeground || !a.pageLoaded) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) return a.forwardForegroundNotification(notice);
        final boolean[] forwarded = {false};
        CountDownLatch settled = new CountDownLatch(1);
        a.handler.post(() -> {
            try {
                forwarded[0] = a.forwardForegroundNotification(notice);
            } finally {
                settled.countDown();
            }
        });
        try {
            // The FCM callback has only a short budget. Wait briefly for the UI-thread decision so a busy/navigating
            // WebView falls back to the durable system notification instead of silently dropping the event.
            return settled.await(150, TimeUnit.MILLISECONDS) && forwarded[0];
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean forwardForegroundNotification(ForegroundNotification notice) {
        if (webView == null || migrating || !activityForeground || !pageLoaded) return false;
        try {
            JSONObject d = new JSONObject();
            d.put("type", notice.type).put("title", notice.title).put("body", notice.body).put("tag", notice.tag)
                    .put("url", notice.url).put("channel", notice.channel).put("clear", notice.clear);
            if (!notice.badge.isEmpty()) d.put("badge", notice.badge);
            if (!notice.sentAt.isEmpty()) d.put("sentAt", notice.sentAt);
            if (!notice.peerId.isEmpty()) d.put("peerId", notice.peerId);
            if (!notice.groupId.isEmpty()) d.put("groupId", notice.groupId);
            if (!notice.roomId.isEmpty()) d.put("roomId", notice.roomId);
            webView.evaluateJavascript("(function(){try{window.dispatchEvent(new CustomEvent('openlounge:native-notification',{detail:"
                    + d.toString() + "}))}catch(e){}})()", null);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Native → page: openlounge:native-call {type: call:hangup | call:decline | …}. False if no page is up. */
    static boolean dispatchNativeCall(String detailJson) {
        MainActivity a = live.get();
        if (a == null || a.isFinishing()) return false;
        a.handler.post(() -> {
            if (a.webView == null || a.migrating || !a.pageLoaded) return;
            a.webView.evaluateJavascript("(function(){try{window.dispatchEvent(new CustomEvent('openlounge:native-call',{detail:"
                    + detailJson + "}))}catch(e){}})()", null);
        });
        return a.pageLoaded;
    }

    // ---- 0.3.16 native call media host (CallMediaCoordinator.Host + SessionBridge.Host.nativeMediaResolve) ----
    @Override
    public boolean callEntryOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException ignored) {
            return true; // inability to inspect the radio is not proof that the device is offline
        }
    }

    @Override
    public void nativeMediaResolve(String reqId, boolean ok, String resultJson, String error) {
        String r = resultJson == null || resultJson.isEmpty() ? "null" : resultJson;
        String js = "(function(){try{window.__olNativeMediaResolve&&window.__olNativeMediaResolve(" + JSONObject.quote(reqId) + ","
                + ok + "," + r + "," + JSONObject.quote(error == null ? "" : error) + ")}catch(e){}})()";
        handler.post(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
    }

    @Override
    public boolean relay(String id, String event, String dataJson) {
        if (webView == null || migrating || !pageLoaded) return false;
        String js = "(function(){try{window.__olNativeMsReq(" + JSONObject.quote(id) + "," + JSONObject.quote(event) + ","
                + dataJson + ")}catch(e){try{window.OpenLoungeNative.nativeMsReply(" + JSONObject.quote(id) + ",false,'null','no relay')}catch(_){}}})()";
        handler.post(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
        return true;
    }

    @Override
    public void emit(String detailJson) {
        // t5456: olcall media is flowing -> the call screens leave the pre-answer card once the answer is in.
        try {
            org.json.JSONObject d = new org.json.JSONObject(detailJson);
            String st = d.optString("state", "");
            String cid = d.optString("callId", "");
            if ("connected".equals(st)) handler.post(() -> NativeCallScreen.onNativeMediaFlowing(cid));
            else if ("failed".equals(st)) { String reason = d.optString("reason", ""); handler.post(() -> NativeCallScreen.onNativeMediaFailed(cid, reason)); }
            else if ("ended".equals(st)) handler.post(() -> NativeCallScreen.onNativeMediaEnded(cid));
            else if ("remote-video".equals(st)) { boolean on = d.optBoolean("on", false); handler.post(() -> NativeCallScreen.onRemoteVideo(cid, on)); }
            else if ("remote-frame".equals(st)) handler.post(() -> NativeCallScreen.onRemoteFrame(cid));
            else if ("peer".equals(st)) { boolean on = d.optBoolean("online", false); boolean left = d.optBoolean("left", false); handler.post(() -> NativeCallScreen.onPeer(cid, on, left)); }
            else if ("camera-unavailable".equals(st)) handler.post(() -> NativeCallScreen.onCameraUnavailable(cid));
            else if ("remote-muted".equals(st)) { boolean on = d.optBoolean("on", false); handler.post(() -> NativeCallScreen.onRemoteMuted(cid, on)); }
        } catch (Exception ignored) {}
        if (webView == null || !pageLoaded) return;
        String js = "(function(){try{window.dispatchEvent(new CustomEvent('openlounge:native-media',{detail:"
                + detailJson + "}))}catch(e){}})()";
        handler.post(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
    }

    // ---- in-app call video: remote full-screen + local PiP WebRTC renderers under a transparent WebView ----
    private android.view.SurfaceView remoteVideo, localVideo; // layout slots for the olcall org.olwrtc renderers (NativeCallVideo)
    private Integer savedWebBg;
    private void installCallVideoViews() {
        FrameLayout root = findViewById(R.id.root);
        if (root == null || webView == null) return;
        remoteVideo = NativeCallVideo.INSTANCE.renderer(this, false);
        localVideo = NativeCallVideo.INSTANCE.renderer(this, true); // PiP above the full-screen remote surface
        float d = getResources().getDisplayMetrics().density;
        // first UI PiP (101e00a) 100×150 dp; NativeCallScreen puts it in its Telegram corner slot (CallPip, NativeCallVideo.placeLocal)
        FrameLayout.LayoutParams pip = new FrameLayout.LayoutParams((int) (100 * d), (int) (150 * d), android.view.Gravity.TOP | android.view.Gravity.START);
        int at = root.indexOfChild(webView);
        root.addView(remoteVideo, at, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(localVideo, at + 1, pip);
        remoteVideo.setVisibility(View.GONE);
        localVideo.setVisibility(View.GONE);
        NativeCallVideo.INSTANCE.bind(remoteVideo, localVideo);
        callScreen = new NativeCallScreen(this, root, new NativeCallScreen.Actions() {
            @Override public boolean pageCall(String detailJson) {
                if (detailJson.contains("call:hangup")) CallDiskLog.mark("hangup-tap", "source=call-screen");
                return dispatchNativeCall(detailJson);
            }
            @Override public void speaker(boolean on) {
                callSpeaker = on;
                callUserPick = on ? CallAudioRoute.Device.SPEAKER : CallAudioRoute.Device.EARPIECE;
                CallMediaCoordinator.setSpeaker(on); // olcall call: OlCallSession routes (a connected headset still wins)
                if (callAudioOn) applyCallRoute(); // rooms only now; reportCallRoute tells the page (openlounge:native-audio-route)
            }
            @Override public void camera(boolean on, String facing, kotlin.jvm.functions.Function1<? super Boolean, kotlin.Unit> done) {
                try {
                    CallMediaCoordinator.handle(new JSONObject().put("op", "camera").put("on", on).put("facing", facing).toString(),
                            (ok, r, e) -> { done.invoke(ok); return kotlin.Unit.INSTANCE; });
                } catch (Exception ignored) { done.invoke(false); }
            }
            @Override public void peekCallPresence(kotlin.jvm.functions.Function1<? super String, kotlin.Unit> done) {
                peekLivePresence(v -> done.invoke(v));
            }
            @Override public void peekCallPhoto(kotlin.jvm.functions.Function1<? super String, kotlin.Unit> done) {
                peekLivePhoto(v -> done.invoke(v));
            }
            @Override public void peekCallName(kotlin.jvm.functions.Function1<? super String, kotlin.Unit> done) {
                peekLiveName(v -> done.invoke(v));
            }
            @Override public boolean minimize() { return enterCallPip("button"); }
        });
    }
    private NativeCallScreen callScreen;

    /** Donny t6349u: a live room minimizes into Android picture-in-picture (the room's own window, media keeps
     *  flowing; the expand control restores the full room). Never the deleted green in-call bar. */
    boolean enterCallPip(String source) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return false;
        if (callId == null && (callScreen == null || !callScreen.getLiveRoom())) return false;
        try {
            boolean ok = enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(new android.util.Rational(9, 16)).build());
            CallDiskLog.mark("pip", "enter source=" + source + " ok=" + ok);
            return ok;
        } catch (RuntimeException e) {
            CallDiskLog.mark("pip", "enter failed " + e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Home / app switch during a live room: keep it on screen as picture-in-picture (Meet-style)
        if (callScreen != null && callScreen.getLiveRoom()) enterCallPip("leave-hint");
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, android.content.res.Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPip, newConfig);
        CallDiskLog.mark("pip", "mode=" + inPip);
        if (callScreen != null) callScreen.setPip(inPip);
    }
    @Override
    public void nativeCallVideo(boolean on) {
        handler.post(() -> {
            if (remoteVideo == null || webView == null) return;
            // Camera is requested only on a video-call tap or a mid-call video toggle, never when tiles appear.
            NativeCallVideo.show(on); // the olcall call's org.olwrtc renderer pair
            if (on && savedWebBg == null) savedWebBg = webView.getSolidColor();
            webView.setBackgroundColor(on ? android.graphics.Color.TRANSPARENT : (savedWebBg != null ? savedWebBg : android.graphics.Color.BLACK));
            if (!on) savedWebBg = null;
            if (callScreen != null) callScreen.onNativeVideo(on);
            if (on) webView.evaluateJavascript("document.documentElement.classList.add('ol-native-video')", null);
            else webView.evaluateJavascript("document.documentElement.classList.remove('ol-native-video')", null);
        });
    }

    @Override
    public void nativeCallAudio(boolean on) {
        // olcall's OlCallSession owns call focus/mode/route. Rooms keep callAudio().
    }

    @Override
    public void callMessage(String json) {
        handler.post(() -> onPageCall(json));
    }

    private void onPageCall(String json) {
        try { CallDiskLog.mark("page-call", new JSONObject(json).optString("type")); } catch (Exception ignored) {}
        JSONObject m;
        try {
            m = new JSONObject(json);
        } catch (Exception e) {
            return;
        }
        String type = m.optString("type", "");
        String id = m.optString("callId", "");
        if (!id.isEmpty() && !id.matches(CallApi.CALL_ID_RE)) return;
        // Metadata + the backend's relayed server snapshot (call:lifecycle) only; the screen's state comes from the server.
        if (callScreen != null) callScreen.onPageCall(type, m);
        switch (type) {
            case "call:incoming": {
                // Page got call:incoming over WS while App Lock / backgrounded — surface IncomingCallActivity
                // over the lock (FCM may still be in flight). Same UI as CallNotifications.onIncoming.
                if (id.isEmpty()) break;
                String name = m.optString("name", getString(R.string.app_name));
                if (name.length() > 80) name = name.substring(0, 80);
                String photo = m.optString("photo", null);
                boolean video = m.optBoolean("video", false);
                long expiresAt = m.optLong("expiresAt", System.currentTimeMillis() + 30_000L);
                if (expiresAt <= System.currentTimeMillis()) break;
                callInvitationId = m.optString("invitationId", null);
                CallNotifications.show(this, id, name, photo, video, expiresAt, callInvitationId);
                break;
            }
            case "call:outgoing":
                callId = id;
                callInvitationId = m.optString("invitationId", null);
                callName = m.optString("name", "");
                if (callName.length() > 80) callName = callName.substring(0, 80);
                // Do NOT enter MODE_IN_COMMUNICATION yet: the page's ringback is a normal media <audio> element and
                // communication mode re-routes/attenuates it (earpiece, voice stream) so the caller hears silence.
                // Call mode + route are applied on call:connected (CallAudioPolicy).
                // call focus/mode/route owned solely by the olcall engine (OlCallSession)
                CallService.start(this, callId, callName, false);
                break;
            case "call:connected":
                if (CallAudioPolicy.stopRingbackOn(type)) ringback(false);
                // a call taking over from a room keeps the same audio session
                if (!id.isEmpty()) {
                    CallNotifications.cancel(this, id); // answered on the page's own ring screen
                    callId = id;
                }
                // call focus/mode/route owned solely by the olcall engine (OlCallSession)
                CallService.start(this, callId, callName, true);
                break;
            case "call:ended": {
                String endedInvitation = m.optString("invitationId", "");
                if (!endedInvitation.isEmpty() && callInvitationId != null && !endedInvitation.equals(callInvitationId)) break;
                if (CallAudioPolicy.stopRingbackOn(type)) ringback(false);
                CallMediaCoordinator.closeAll("page-call-ended"); // the only native-media teardown besides the page's op 'close'
                if (!id.isEmpty()) CallNotifications.cancel(this, id, endedInvitation);
                CallService.stop(this);
                callAudio(false);
                callId = null;
                callInvitationId = null;
                callName = null;
                unlockForCall = false; // re-enable App Lock after the call
                break;
            }
            case "call:ringtonePrepare":
                // the page is about to play the incoming ringtone: no live call → no left-over call-mode session
                // (communication mode / voice stream made the ring thin and quiet) and the native engine stopped
                if (CallAudioPolicy.prepareRingtoneOn(type, callId != null || roomAudioLive)) {
                    CallMediaCoordinator.releaseIdle();
                    callAudio(false);
                    AudioManager ram = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (ram != null) try { ram.setMode(AudioManager.MODE_NORMAL); } catch (RuntimeException ignored) {}
                }
                break;
            case "call:ringbackStop":
                ringback(false, false); // the page's watchdog took the ringback over: one owner
                break;
            case "call:ringOut":
                // Caller banner ringback (t6318u): rings while the banner rings; any outcome stops it.
                if (!CallAudioPolicy.ringbackOnRingOut(m.optString("state", ""))) ringback(false);
                else if (!id.isEmpty() && (callId == null || id.equals(callId))) ringback(true);
                break;
            case "room:joined":
                if (callId == null) roomAudio(true);
                break;
            case "room:left":
                roomAudio(false);
                break;
            case "call:audioRoute":
                if (m.has("speaker")) {
                    callSpeaker = m.optBoolean("speaker", true);
                    // newer pages send route (kind) + user:true for a pick from the route sheet; auto guesses clear it
                    if (m.optBoolean("user", false) && m.has("route")) callUserPick = CallAudioRoute.fromKind(m.optString("route"));
                    else if (!m.optBoolean("user", false)) callUserPick = null;
                    if (callAudioOn) applyCallRoute();
                }
                break;
            default:
                break; // call:muted has no system UI on Android
        }
    }

    /**
     * Makes a WebView call behave like a normal phone call: communication mode plus a route policy that follows
     * Bluetooth/wired devices as they appear or disappear. The WebView/WebRTC media pipeline owns audio focus: it
     * requests it when remote playback actually begins and handles a loss/re-gain with its live media state. Taking
     * transient focus here at the outgoing-ring stage could leave an Android 12+ WebView's later remote player faded
     * or muted, so the wrapper deliberately manages the route but does not compete for playback focus.
     */
    /** Round 6 B (t6339u/t6346u): the ONE caller ringback = the marimba (CallTones). The old tone-generator
     *  SUP_RINGTONE player was deleted; if this cannot play, the page's watchdog plays the same marimba
     *  (window.__olNativeRingback = 2 + 'openlounge:native-ringback' {playing}). */
    private android.media.MediaPlayer ringbackPlayer;

    private final Runnable ringbackCap = () -> ringback(false);

    private void ringback(boolean on) { ringback(on, true); }

    private void ringback(boolean on, boolean report) {
        if (on) {
            if (ringbackPlayer != null) return;
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            boolean inComm = am != null && am.getMode() == AudioManager.MODE_IN_COMMUNICATION;
            ringbackPlayer = CallTones.marimbaRingback(this, CallAudioPolicy.ringbackStream(inComm));
            CallDiskLog.mark("ringback", "marimba ok=" + (ringbackPlayer != null) + " inComm=" + inComm);
            if (ringbackPlayer != null) {
                handler.removeCallbacks(ringbackCap);
                handler.postDelayed(ringbackCap, CallAudioPolicy.RING_OUT_RINGBACK_CAP_MS);
            }
            if (report) reportRingback(ringbackPlayer != null);
        } else {
            handler.removeCallbacks(ringbackCap);
            boolean was = ringbackPlayer != null;
            if (ringbackPlayer != null) {
                try { ringbackPlayer.stop(); } catch (RuntimeException ignored) {}
                try { ringbackPlayer.release(); } catch (RuntimeException ignored) {}
                ringbackPlayer = null;
            }
            if (was && report) reportRingback(false);
        }
    }

    /** The page's verified native-ringback watchdog (tones.ts nativeRingbackMode "verified"). */
    private void reportRingback(boolean playing) {
        if (webView == null) return;
        webView.evaluateJavascript(CallTones.ringbackEventJs(playing), null);
    }

    private void callAudio(boolean on) {
        CallDiskLog.mark("audio-session", "callAudio on=" + on);
        AudioManager am = callAudioManager;
        if (am == null) callAudioManager = am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        if (on) {
            if (!callAudioOn) {
                modeBeforeCall = am.getMode();
                callAudioOn = true;
                registerCallDeviceCallback(am);
                try { am.setMode(AudioManager.MODE_IN_COMMUNICATION); } catch (RuntimeException ignored) {}
                // Copied from Telegram DrKLO/Telegram@3de37c8 TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java:4870 (GPL-2.0); listener arg adapted (VoIPService.this -> callFocus)
                int focusResult = am.requestAudioFocus(callFocus, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                try {
                    int target = CallAudioPolicy.voiceCallVolumeFloor(am.getStreamVolume(AudioManager.STREAM_VOICE_CALL), am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL));
                    if (target >= 0) am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0);
                } catch (RuntimeException ignored) {}
                setVolumeControlStream(AudioManager.STREAM_VOICE_CALL); // hardware keys adjust the call level
                if (callWake == null) callWake = new CallWakeLocks(this);
                callWake.start(); // partial wake lock for the call; proximity follows the route below
            }
            applyCallRoute();
        } else if (callAudioOn) {
            callAudioOn = false;
            if (callWake != null) callWake.stop();
            unregisterCallDeviceCallback(am);
            try {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
                else clearLegacySco(am);
            } catch (RuntimeException ignored) {}
            try { am.setSpeakerphoneOn(false); } catch (RuntimeException ignored) {}
            try { am.setMode(modeBeforeCall); } catch (RuntimeException ignored) {}
            // Copied from Telegram DrKLO/Telegram@3de37c8 VoIPService.java:4254 (GPL-2.0); listener arg adapted (this -> callFocus)
            am.abandonAudioFocus(callFocus);
            setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE);
            callSpeaker = true;
            callUserPick = null;
            lastRouteReport = null;
        }
    }

    /**
     * Rooms get the same headset policy as calls: communication mode so a wired / USB-C / Bluetooth headset's mic
     * and speaker are used together, falling back to the loudspeaker when the headset is removed.
     */
    /** a live room owns communication mode; the ringtone prep must not reset it */
    private boolean roomAudioLive;

    private void roomAudio(boolean on) {
        roomAudioLive = on;
        if (on) {
            if (callAudioOn) return;
            callSpeaker = true;
            callAudio(true);
        } else if (callId == null) {
            callAudio(false);
        }
    }

    private void registerCallDeviceCallback(AudioManager am) {
        if (callDeviceCallbackRegistered) return;
        try {
            am.registerAudioDeviceCallback(callDeviceCallback, handler);
            callDeviceCallbackRegistered = true;
        } catch (RuntimeException ignored) {
        }
    }

    private void unregisterCallDeviceCallback(AudioManager am) {
        if (!callDeviceCallbackRegistered) return;
        try {
            am.unregisterAudioDeviceCallback(callDeviceCallback);
        } catch (RuntimeException ignored) {
        }
        callDeviceCallbackRegistered = false;
    }

    private static CallAudioRoute.Device routeType(AudioDeviceInfo d) {
        if (d == null) return null;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return CallAudioRoute.Device.SPEAKER;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return CallAudioRoute.Device.EARPIECE;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return CallAudioRoute.Device.WIRED;
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE: return CallAudioRoute.Device.USB;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_HEARING_AID:
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return CallAudioRoute.Device.BLUETOOTH;
            default: return null;
        }
    }

    @SuppressWarnings("deprecation")
    private void applyCallRoute() {
        AudioManager am = callAudioManager;
        if (am == null || !callAudioOn) return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                EnumMap<CallAudioRoute.Device, AudioDeviceInfo> devices = new EnumMap<>(CallAudioRoute.Device.class);
                for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                    CallAudioRoute.Device type = routeType(d);
                    if (type != null) devices.put(type, d);
                }
                CallAudioRoute.Device selected = CallAudioRoute.choose(callUserPick, callSpeaker, devices.keySet());
                if (callWake != null) callWake.route(selected);
                AudioDeviceInfo target = selected == null ? null : devices.get(selected);
                if (target != null) am.setCommunicationDevice(target);
                else am.clearCommunicationDevice();
                // report what Android actually routed to (getCommunicationDevice), not just what we asked for
                AudioDeviceInfo actual = am.getCommunicationDevice();
                CallAudioRoute.Device actualType = routeType(actual);
                reportCallRoute(actualType != null ? actualType : selected, actual != null ? actual : target, devices);
                return;
            }

            EnumSet<CallAudioRoute.Device> devices = EnumSet.noneOf(CallAudioRoute.Device.class);
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                CallAudioRoute.Device type = routeType(d);
                if (type != null) devices.add(type);
            }
            CallAudioRoute.Device selected = CallAudioRoute.choose(callUserPick, callSpeaker, devices);
            if (callWake != null) callWake.route(selected);
            EnumMap<CallAudioRoute.Device, AudioDeviceInfo> legacy = new EnumMap<>(CallAudioRoute.Device.class);
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                CallAudioRoute.Device type = routeType(d);
                if (type != null && !legacy.containsKey(type)) legacy.put(type, d);
            }
            for (CallAudioRoute.Device t : devices) if (!legacy.containsKey(t)) legacy.put(t, null);
            reportCallRoute(selected, selected == null ? null : legacy.get(selected), legacy);
            if (CallAudioRoute.usesLegacyBluetoothSco(selected)) {
                am.startBluetoothSco();
                am.setBluetoothScoOn(true);
                am.setSpeakerphoneOn(false);
            } else {
                clearLegacySco(am);
                am.setSpeakerphoneOn(selected == CallAudioRoute.Device.SPEAKER);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static String deviceName(CallAudioRoute.Device type, AudioDeviceInfo d) {
        if (d == null || type == CallAudioRoute.Device.SPEAKER || type == CallAudioRoute.Device.EARPIECE) return "";
        CharSequence n = d.getProductName();
        String s = n == null ? "" : n.toString().trim();
        // built-in product names are the phone model ("Pixel 8"), which reads wrong on a headset button
        return s.equals(Build.MODEL) ? "" : (s.length() > 64 ? s.substring(0, 64) : s);
    }

    /**
     * Tell the page the actual call route + every pickable output (Speaker / Phone / Headphones / AirPods …) as
     * openlounge:native-audio-route, the event the iOS app already sends. Deduplicated so device callbacks don't spam.
     */
    private void reportCallRoute(CallAudioRoute.Device current, AudioDeviceInfo currentInfo, java.util.Map<CallAudioRoute.Device, AudioDeviceInfo> available) {
        if (webView == null) return;
        try {
            JSONArray routes = new JSONArray();
            for (java.util.Map.Entry<CallAudioRoute.Device, AudioDeviceInfo> e : available.entrySet()) {
                String n = deviceName(e.getKey(), e.getValue());
                routes.put(new JSONObject().put("kind", CallAudioRoute.kind(e.getKey())).put("id", CallAudioRoute.id(e.getKey(), n)).put("name", n));
            }
            String name = deviceName(current, currentInfo);
            JSONObject d = new JSONObject()
                    .put("kind", CallAudioRoute.kind(current)).put("id", CallAudioRoute.id(current, name)).put("name", name)
                    .put("speaker", current == CallAudioRoute.Device.SPEAKER)
                    .put("headset", current != null && current != CallAudioRoute.Device.SPEAKER && current != CallAudioRoute.Device.EARPIECE)
                    .put("routes", routes).put("user", callUserPick != null).put("source", "android");
            if (currentInfo != null) d.put("type", currentInfo.getType());
            String json = d.toString();
            if (json.equals(lastRouteReport)) return;
            lastRouteReport = json;
            webView.evaluateJavascript("(function(){try{window.dispatchEvent(new CustomEvent('openlounge:native-audio-route',{detail:" + json + "}))}catch(e){}})();", null);
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void clearLegacySco(AudioManager am) {
        try {
            am.setBluetoothScoOn(false);
            am.stopBluetoothSco();
        } catch (RuntimeException ignored) {
        }
    }

    // Wi-Fi <-> cellular handoff: tell the page so a live call restarts ICE in place on the new interface
    // (native-only call adaptation, web netAdapt.ts). WebView's navigator.connection "change" is unreliable here.
    private ConnectivityManager.NetworkCallback netCallback;
    private String lastNetType = null;
    private void watchNetworkHandoff() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null || android.os.Build.VERSION.SDK_INT < 24) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                    String t = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                        : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular"
                        : c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "ethernet" : "other";
                    String key = t + ":" + n;
                    if (key.equals(lastNetType)) return;
                    boolean first = lastNetType == null;
                    lastNetType = key;
                    if (first) return;
                    handler.post(() -> {
                        CallMediaCoordinator.onNetworkChange(); // app-owned media: fresh ICE now, even mid page reload
                        if (webView != null) webView.evaluateJavascript("try{window.__olNetworkChanged&&window.__olNetworkChanged('" + key + "')}catch(e){}", null);
                    });
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (RuntimeException ignored) {}
    }

    @Override
    protected void onDestroy() {
        if (netCallback != null) {
            try { ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCallback); } catch (RuntimeException ignored) {}
            netCallback = null;
        }
        activityForeground = false;
        if (CallMediaCoordinator.getHost() == this) CallMediaCoordinator.setHost(null);
        if (isFinishing()) {
            if (callId != null || CallMediaCoordinator.isActive()) {
                CallDiskLog.mark("activity-finish-during-call", "callId=" + callId);
                if (callId != null) {
                    try { dispatchNativeCall(new JSONObject().put("type", "call:hangup").put("callId", callId).put("reason", "activity-finish").toString()); }
                    catch (Exception ignored) {}
                }
                CallMediaCoordinator.closeAll("activity-finish");
            }
            CallService.stop(this);
            callAudio(false);
        }
        if (live.get() == this) live = new WeakReference<>(null);
        handler.removeCallbacksAndMessages(null);
        if (fsiDialog != null && fsiDialog.isShowing()) fsiDialog.dismiss();
        if (webView != null) {
            ((FrameLayout) findViewById(R.id.root)).removeView(webView);
            webView.destroy();
        }
        ringback(false);
        super.onDestroy();
    }
}
