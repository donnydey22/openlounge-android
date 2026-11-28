package com.donnydey.openlounge;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.view.MotionEvent;
import android.view.animation.PathInterpolator;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * FSI trampoline (Claude native-UI first cut): lock-screen ring chrome. Accept → (CallSignalClient cut, ol-call-wake)
 * call:accept, then forward into CallActivity (active phase, no WebView call paint). Decline → POST
 * /api/calls/<id>/decline. Finishes on call_cancel and at expiresAt.
 */
public class IncomingCallActivity extends Activity {
    static final String ACTION_ACCEPT = "com.donnydey.openlounge.CALL_ACCEPT";
    private static WeakReference<IncomingCallActivity> current = new WeakReference<>(null);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** False under unit tests so looping pulse/blob animators cannot stall Robolectric setup. */
    private static boolean runCallAnimations() {
        String fp = Build.FINGERPRINT == null ? "" : Build.FINGERPRINT;
        if (fp.toLowerCase(java.util.Locale.US).contains("robolectric")) return false;
        try {
            Class.forName("org.robolectric.RuntimeEnvironment");
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private String callId;
    private String invitationId;
    private final Runnable expire = this::decline;

    static Intent intent(Context ctx, String callId, String name, String photo, boolean video, long expiresAt) {
        return intent(ctx, callId, name, photo, video, expiresAt, null);
    }

    static Intent intent(Context ctx, String callId, String name, String photo, boolean video, long expiresAt, String invitationId) {
        return new Intent(ctx, IncomingCallActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                .putExtra(CallNotifications.EXTRA_CALL_ID, callId)
                .putExtra(CallNotifications.EXTRA_CALLER, name)
                .putExtra(CallNotifications.EXTRA_PHOTO, photo)
                .putExtra(CallNotifications.EXTRA_VIDEO, video)
                .putExtra(CallNotifications.EXTRA_EXPIRES, expiresAt)
                .putExtra(CallNotifications.EXTRA_INVITATION_ID, invitationId);
    }

    /** Explicit local actions may dismiss every ring for this room. */
    static void dismiss(String callId) {
        dismiss(callId, null);
    }

    /** A terminal invitation must not dismiss a successor ring for the same durable room. */
    static void dismiss(String callId, String invitationId) {
        MAIN.post(() -> {
            IncomingCallActivity a = current.get();
            if (a != null && !a.isFinishing() && (callId == null || callId.equals(a.callId))
                    && (invitationId == null || invitationId.isEmpty() || invitationId.equals(a.invitationId))) a.finishQuietly();
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().setGravity(Gravity.TOP);
        getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handle(intent);
    }

    private void handle(Intent i) {
        String id = i == null ? null : i.getStringExtra(CallNotifications.EXTRA_CALL_ID);
        if (id == null || !id.matches(CallApi.CALL_ID_RE)) { finish(); return; }
        long expiresAt = i.getLongExtra(CallNotifications.EXTRA_EXPIRES, 0);
        long latest = System.currentTimeMillis() + 30_000L;
        if (expiresAt <= 0 || expiresAt > latest) expiresAt = latest;
        i.putExtra(CallNotifications.EXTRA_EXPIRES, expiresAt);
        if (expiresAt <= System.currentTimeMillis()) {
            CallNotifications.cancel(this, id);
            finish();
            return;
        }
        callId = id;
        invitationId = i.getStringExtra(CallNotifications.EXTRA_INVITATION_ID);
        current = new WeakReference<>(this);
        CallChrome.setIncomingOverlayVisible(true);
        CallDiskLog.mark("banner_shown", "callId=" + id + " invitationId=" + (invitationId == null ? "" : invitationId));
        String name = i.getStringExtra(CallNotifications.EXTRA_CALLER);
        boolean video = i.getBooleanExtra(CallNotifications.EXTRA_VIDEO, true);
        if (ACTION_ACCEPT.equals(i.getAction())) {
            OlCallPermissions.Action action = video
                    ? OlCallPermissions.Action.START_OR_ACCEPT_VIDEO
                    : OlCallPermissions.Action.START_OR_ACCEPT_AUDIO;
            if (OlCallPermissions.decide(action, OlCallPermissionPrompt.granted(this))
                    == OlCallPermissions.Decision.PROCEED) {
                acceptAfterPermission();
                return;
            }
            // Need a prompt (or a prior silent deny): show the ring so denial isn't a blank screen.
            buildUi(name == null ? getString(R.string.app_name) : name, video, i.getStringExtra(CallNotifications.EXTRA_PHOTO));
            MAIN.removeCallbacks(expire);
            if (expiresAt > 0) MAIN.postDelayed(expire, expiresAt - System.currentTimeMillis());
            accept();
            return;
        }
        buildUi(name == null ? getString(R.string.app_name) : name, video, i.getStringExtra(CallNotifications.EXTRA_PHOTO));
        MAIN.removeCallbacks(expire);
        if (expiresAt > 0) MAIN.postDelayed(expire, expiresAt - System.currentTimeMillis());
    }

    private void accept() {
        boolean video = getIntent().getBooleanExtra(CallNotifications.EXTRA_VIDEO, true);
        OlCallPermissions.Action action = video
                ? OlCallPermissions.Action.START_OR_ACCEPT_VIDEO
                : OlCallPermissions.Action.START_OR_ACCEPT_AUDIO;
        // Same rule as an outgoing tap: mic on accept, mic+camera together for a video call.
        // Denial fails this accept silently (no rationale, no re-prompt). The ring stays up.
        OlCallPermissionPrompt.ensure(this, action, ok -> {
            if (!ok) return;
            acceptAfterPermission();
        });
    }

    private void acceptAfterPermission() {
        String id = callId;
        CallNotifications.cancel(this, id);
        boolean video = getIntent().getBooleanExtra(CallNotifications.EXTRA_VIDEO, true);
        // Android 12+: the call FGS must be up before media; starting it from this user tap (visible
        // activity) is exempt from background-start limits and lets Android 14+ grant the microphone type.
        CallService.start(getApplicationContext(), id, getIntent().getStringExtra(CallNotifications.EXTRA_CALLER), false, true);
        // Linphone cut: native owns accept signaling — no /call/<id>?accept=1 WebView path.
        boolean nativeOk = CallMediaCoordinator.acceptIncoming(getApplicationContext(), id, video);
        // Connecting UI only. The server's Answering/Connecting/InRoom snapshots, followed by the native engine,
        // advance the call; tapping Accept is not itself proof that Accept or media succeeded.
        startActivity(CallActivity.intent(this, id,
                getIntent().getStringExtra(CallNotifications.EXTRA_CALLER),
                getIntent().getStringExtra(CallNotifications.EXTRA_PHOTO),
                video,
                CallActivity.PHASE_ANSWERING));
        Intent open = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                // Warm pages execute __olAcceptCall(id); cold pages load this same authoritative Accept route.
                // The previous custom extras were not consumed by MainActivity and could leave Accept unissued.
                .putExtra(OpenLoungeMessagingService.EXTRA_OPEN_PATH, "/call/" + id + "?accept=1")
                .putExtra("ol_native_accept_call_id", id)
                .putExtra("ol_native_accept_ok", nativeOk);
        if (Build.VERSION.SDK_INT >= 26) {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                // locked phone: ask for unlock, then open the call (MainActivity isn't shown over the lock screen)
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override public void onDismissSucceeded() { open(open); }
                    // FX-062: never open the call page behind the lock screen. MainActivity is not shown over the
                    // keyguard, so its mic/camera dialogs could not be tapped. Stay on the call screen; Accept retries.
                    @Override public void onDismissCancelled() { }
                    @Override public void onDismissError() { open(open); }
                });
                return;
            }
        }
        open(open);
    }

    private boolean opened;

    private void open(Intent open) {
        if (opened) return;
        opened = true;
        startActivity(open);
        finishQuietly();
    }

    private void decline() {
        String id = callId;
        CallNotifications.cancel(this, id);
        CallActionReceiver.declineAsync(getApplicationContext(), id, null);
        finishQuietly();
    }

    private void finishQuietly() {
        MAIN.removeCallbacks(expire);
        if (current.get() == this) current = new WeakReference<>(null);
        if (!isFinishing()) finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        CallChrome.setIncomingOverlayVisible(true);
        OlCallPermissionPrompt.attach(this);
    }

    @Override
    protected void onPause() {
        CallChrome.setIncomingOverlayVisible(false);
        OlCallPermissionPrompt.detach(this);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (!OlCallPermissionPrompt.onResult(requestCode, permissions, grantResults))
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    @Override
    protected void onDestroy() {
        MAIN.removeCallbacks(expire);
        MAIN.removeCallbacks(presenceTick);
        if (current.get() == this) {
            current = new WeakReference<>(null);
            CallChrome.setIncomingOverlayVisible(false);
        }
        super.onDestroy();
    }

    // ---------- UI: first Open Lounge call screen (web 101e00a, 2026-10-07 MST) ----------
    // Full-screen #0b1220 stage, drifting blobs + blurred photo, 112dp circle avatar with the
    // 101e00a / PresenceAvatar online dot (16dp + 3dp ring, bottom-right). Even 56dp Decline /
    // Message / Accept discs (24dp icon, 12sp label). Pulsing emerald Accept with swipe-up.
    // Quick-reply sheet declines the call. Accept / Decline / permission paths above this line
    // are unchanged.

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private final java.util.ArrayList<View> rings = new java.util.ArrayList<>();
    private View acceptDisc;
    private View haloA;
    private View haloB;
    private View replies;
    private View presenceDot;
    private float acceptDragY;
    private Float acceptStartY;
    private final Runnable presenceTick = this::peekPresence;
    private ImageView photoView;
    private ImageView backdrop;
    private TextView initialView;
    private final java.util.ArrayList<View> blobs = new java.util.ArrayList<>();

    /** Slim incoming overlay only. The activity window is transparent and wrap-height, so the existing canvas below
     *  keeps its layout and remains visible. Accept / Decline continue through the existing call paths above. */
    private void buildUi(String name, boolean video, String photoUrl) {
        MAIN.removeCallbacks(presenceTick);
        rings.clear();
        blobs.clear();
        presenceDot = null;
        acceptDisc = null;
        haloA = null;
        haloB = null;
        replies = null;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.TRANSPARENT);
        int status = getResources().getDimensionPixelSize(getResources().getIdentifier("status_bar_height", "dimen", "android"));
        root.setPadding(0, status, 0, 0);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB81C1C1E);
        bg.setCornerRadius(dp(18));
        pill.setBackground(bg);
        pill.setElevation(dp(8));

        FrameLayout avatar = new FrameLayout(this);
        initialView = new TextView(this);
        initialView.setText(initials(name));
        initialView.setTextColor(Color.WHITE);
        initialView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        initialView.setTypeface(CallChrome.semibold());
        initialView.setGravity(Gravity.CENTER);
        GradientDrawable initialBg = new GradientDrawable();
        initialBg.setShape(GradientDrawable.OVAL);
        initialBg.setColor(0xFF4B5563);
        initialView.setBackground(initialBg);
        avatar.addView(initialView, new FrameLayout.LayoutParams(dp(48), dp(48)));
        photoView = new ImageView(this);
        CallAvatar.applyOutline(photoView, dp(24));
        avatar.addView(photoView, new FrameLayout.LayoutParams(dp(48), dp(48)));
        backdrop = null;
        LinearLayout.LayoutParams avp = new LinearLayout.LayoutParams(dp(48), dp(48));
        avp.setMarginEnd(dp(10));
        pill.addView(avatar, avp);

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(name);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(CallChrome.semibold());
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setIncludeFontPadding(false);
        labels.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        ImageView subIcon = new ImageView(this);
        subIcon.setImageResource(video ? R.drawable.ol_call_video : R.drawable.ol_call_phone);
        subIcon.setColorFilter(0xA6FFFFFF);
        subIcon.setContentDescription("Incoming call type");
        subRow.addView(subIcon, new LinearLayout.LayoutParams(dp(13), dp(13)));
        TextView sub = new TextView(this);
        sub.setText(video ? R.string.call_incoming_video : R.string.call_incoming_audio);
        sub.setTextColor(0xA6FFFFFF);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setSingleLine(true);
        sub.setIncludeFontPadding(false);
        LinearLayout.LayoutParams sip = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sip.setMarginStart(dp(5));
        subRow.addView(sub, sip);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        labels.addView(subRow, slp);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.setMarginEnd(dp(8));
        pill.addView(labels, llp);

        // FaceTime order is deliberate: red X on the left, green checkmark on the right.
        pill.addView(bannerAction("✕", getString(R.string.call_decline), 0xFFEF4444, v -> decline()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(40), dp(40));
        alp.setMarginStart(dp(10));
        pill.addView(bannerAction("✓", getString(R.string.call_accept), 0xFF22C55E, v -> accept()), alp);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        plp.setMargins(dp(12), dp(8), dp(12), 0);
        root.addView(pill, plp);
        setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        loadPhoto(photoUrl, photoView, null);
        if (runCallAnimations()) {
            pill.setTranslationY(-dp(88));
            pill.animate().translationY(0).setDuration(180).start();
        }
    }

    private View bannerAction(String glyph, String label, int color, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(glyph);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setContentDescription(label);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        b.setBackground(g);
        b.setOnClickListener(onClick);
        return b;
    }

    private View blob(int color, int gravity, float dx, float dy, int vmax) {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientRadius(vmax * 0.35f);
        g.setColors(new int[]{(0x8C << 24) | (color & 0xFFFFFF), color & 0xFFFFFF});
        v.setBackground(g);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams((int) (vmax * 0.7), (int) (vmax * 0.7), gravity);
        if ((gravity & Gravity.START) == Gravity.START) {
            lp.leftMargin = (int) (-vmax * 0.25);
            lp.topMargin = (int) (-vmax * 0.2);
        } else {
            lp.rightMargin = (int) (-vmax * 0.3);
            lp.bottomMargin = (int) (-vmax * 0.25);
        }
        v.setLayoutParams(lp);
        if (runCallAnimations()) v.animate().translationX(dx * vmax).translationY(dy * vmax).setDuration(14000).start();
        return v;
    }

    private View roundAction(String label, int color, int iconRes, View.OnClickListener onClick) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout disc = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        disc.setBackground(g);
        ImageView ic = new ImageView(this);
        ic.setImageResource(iconRes);
        if (color == 0x26FFFFFF) ic.setColorFilter(Color.WHITE);
        disc.addView(ic, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        disc.setContentDescription(label);
        disc.setOnClickListener(onClick);
        b.addView(disc, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xD9FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.addView(t, lp);
        return b;
    }

    private View acceptButton(boolean video) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER_HORIZONTAL);
        b.setClipChildren(false);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setClipChildren(false);
        haloA = halo();
        haloB = halo();
        wrap.addView(haloA, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
        wrap.addView(haloB, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
        FrameLayout disc = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0xFF10B981);
        disc.setBackground(g);
        disc.setElevation(dp(8));
        ImageView ic = new ImageView(this);
        ic.setImageResource(video ? R.drawable.ol_call_video : R.drawable.ol_call_phone);
        ic.setColorFilter(Color.WHITE);
        disc.addView(ic, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        String label = getString(R.string.call_accept);
        disc.setContentDescription(video ? "Accept video call" : label);
        disc.setOnClickListener(v -> accept());
        disc.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    acceptStartY = ev.getRawY();
                    acceptDragY = 0;
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (acceptStartY != null) {
                        acceptDragY = Math.min(0, ev.getRawY() - acceptStartY);
                        float dy = Math.max(-120, acceptDragY);
                        disc.setTranslationY(dy);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (acceptDragY < -dp(60)) accept();
                    else if (ev.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(acceptDragY) < dp(8)) accept();
                    acceptStartY = null;
                    acceptDragY = 0;
                    disc.animate().translationY(0).setDuration(140).start();
                    return true;
            }
            return false;
        });
        acceptDisc = disc;
        wrap.addView(disc, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
        b.addView(wrap, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView swipe = new TextView(this);
        swipe.setText(getString(R.string.call_swipe_up));
        swipe.setTextColor(0x99FFFFFF);
        swipe.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        swipe.setGravity(Gravity.CENTER);
        // place the hint above the button visually: add it first then move via index — keep below for compactness on short screens
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xD9FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.addView(t, lp);
        if (runCallAnimations()) swipeHint(swipe); // looping; skipped under Robolectric like the rings
        // insert swipe hint as a sibling above the disc column by wrapping? first UI has hint above the button.
        // We add it as translation animation on a small label above: rebuild order — hint is already animated; put it in wrap top.
        TextView hint = swipe;
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        hlp.topMargin = -dp(22);
        wrap.addView(hint, hlp);
        return b;
    }

    private View halo() {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0x7334D399);
        v.setBackground(g);
        v.setAlpha(0.7f);
        return v;
    }

    private void pulseAccept() {
        if (acceptDisc == null || isFinishing()) return;
        ObjectAnimator a = ObjectAnimator.ofFloat(acceptDisc, View.SCALE_X, 1f, 1.08f, 1f);
        ObjectAnimator b = ObjectAnimator.ofFloat(acceptDisc, View.SCALE_Y, 1f, 1.08f, 1f);
        a.setDuration(1400);
        b.setDuration(1400);
        a.setRepeatCount(ValueAnimator.INFINITE);
        b.setRepeatCount(ValueAnimator.INFINITE);
        a.start();
        b.start();
        pulseHalo(haloA, 0);
        pulseHalo(haloB, 700);
    }

    private void pulseHalo(View v, long delay) {
        if (v == null) return;
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setAlpha(0.7f);
        v.animate().setStartDelay(delay).scaleX(1.8f).scaleY(1.8f).alpha(0f).setDuration(1400)
                .withEndAction(() -> { if (!isFinishing()) pulseHalo(v, 0); }).start();
    }

    private void pulseRing(View rv, long delay) {
        if (isFinishing()) return;
        rv.setScaleX(1f);
        rv.setScaleY(1f);
        rv.setAlpha(0.8f);
        rv.animate().setStartDelay(delay).scaleX(1.9f).scaleY(1.9f).alpha(0f).setDuration(2400)
                .setInterpolator(new PathInterpolator(0.2f, 0.6f, 0.35f, 1f))
                .withEndAction(() -> { if (!isFinishing()) pulseRing(rv, 0); }).start();
    }

    private void swipeHint(View v) {
        v.setAlpha(0.5f);
        v.animate().translationY(-dp(6)).alpha(1f).setDuration(800)
                .withEndAction(() -> v.animate().translationY(0).alpha(0.5f).setDuration(800)
                        .withEndAction(() -> { if (!isFinishing()) swipeHint(v); }).start())
                .start();
    }

    private View buildReplies() {
        FrameLayout sheet = new FrameLayout(this);
        sheet.setBackgroundColor(0x66000000);
        sheet.setOnClickListener(v -> showReplies(false));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF217171A);
        bg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        col.setBackground(bg);
        col.setPadding(dp(12), dp(12), dp(12), dp(24));
        col.setOnClickListener(v -> { /* swallow */ });
        View handle = new View(this);
        GradientDrawable hg = new GradientDrawable();
        hg.setColor(0x33FFFFFF);
        hg.setCornerRadius(dp(2));
        handle.setBackground(hg);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(40), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(8);
        col.addView(handle, hlp);
        int[] ids = {R.string.call_quick_1, R.string.call_quick_2, R.string.call_quick_3, R.string.call_quick_4};
        for (int id : ids) {
            TextView row = new TextView(this);
            row.setText(getString(id));
            row.setTextColor(Color.WHITE);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            row.setPadding(dp(16), dp(14), dp(16), dp(14));
            row.setOnClickListener(v -> decline()); // same decline path; canned text is not posted (native decline has no message field)
            col.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView cancel = new TextView(this);
        cancel.setText(getString(R.string.call_cancel));
        cancel.setTextColor(0xFF34D399);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(16), dp(14), dp(16), dp(14));
        cancel.setOnClickListener(v -> showReplies(false));
        col.addView(cancel);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheet.addView(col, lp);
        return sheet;
    }

    private void showReplies(boolean on) {
        if (replies == null) return;
        replies.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** web utils initials(): one word -> first two, 2+ words -> first + last. */
    private static String initials(String n) {
        String[] w = n.trim().split("\\s+");
        if (n.trim().isEmpty()) return "?";
        if (w.length == 1) return w[0].substring(0, w[0].offsetByCodePoints(0, Math.min(2, w[0].codePointCount(0, w[0].length())))).toUpperCase(java.util.Locale.getDefault());
        return (w[0].substring(0, w[0].offsetByCodePoints(0, 1)) + w[w.length - 1].substring(0, w[w.length - 1].offsetByCodePoints(0, 1))).toUpperCase(java.util.Locale.getDefault());
    }

    private void startPresencePeek() {
        MAIN.removeCallbacks(presenceTick);
        peekPresence();
    }

    private void peekPresence() {
        if (isFinishing() || presenceDot == null) return;
        MainActivity.peekLivePresence(raw -> {
            if (isFinishing() || presenceDot == null) return;
            String t = CallPresence.rawFromJs(raw);
            if (t == null || t.isEmpty()) t = raw == null ? "" : raw.trim();
            if (!t.isEmpty()) applyPresence(CallPresence.of(t));
            if (photoView != null && photoView.getDrawable() == null) {
                MainActivity.peekLivePhoto(photoRaw -> {
                    if (isFinishing() || photoView == null) return;
                    String u = CallPresence.rawFromJs(photoRaw);
                    if (u == null || u.isEmpty()) u = photoRaw == null ? "" : photoRaw.trim();
                    if (u.startsWith("http://") || u.startsWith("https://")) loadPhoto(u, photoView, IncomingCallActivity.this.backdrop);
                });
            }
            if (!isFinishing()) MAIN.postDelayed(presenceTick, 2000);
        });
    }

    private void applyPresence(String status) {
        if (presenceDot == null) return;
        String s = CallPresence.of(status);
        if (s == null) {
            presenceDot.setVisibility(View.GONE);
            presenceDot.setContentDescription(null);
        } else {
            android.graphics.drawable.GradientDrawable g = (android.graphics.drawable.GradientDrawable) presenceDot.getBackground();
            g.setColor(CallPresence.color(s));
            g.setStroke(dp(3), CallPresence.RING);
            presenceDot.setVisibility(View.VISIBLE);
            presenceDot.setContentDescription(s);
        }
    }

    private void applyDecodedPhoto(Bitmap bmp, ImageView photo, ImageView backdrop) {
        if (isFinishing() || photo == null || bmp == null) return;
        CallAvatar.setPhoto(photo, bmp);
        if (initialView != null) initialView.setText("");
        if (backdrop != null) {
            // Same pixels on every Android version and in Robolectric (no RenderEffect).
            CallBackdrop.attach(backdrop, bmp);
            backdrop.setAlpha(1f);
        }
        for (View b : blobs) b.setVisibility(View.GONE);
    }

    /** http(s) photo, or file:// under this app's cache/files; ≤ 2 MB. file: is decoded on this thread. */
    private void loadPhoto(String url, ImageView photo, ImageView backdrop) {
        if (!CallPresence.allowedPhotoUrl(url, getCacheDir(), getFilesDir()) || photo == null) return;
        final String src = url;
        if (src.startsWith("file:")) {
            try {
                java.io.File f = new java.io.File(new java.net.URI(src).getPath());
                if (!f.isFile() || f.length() > 2_000_000) return;
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getAbsolutePath(), o);
                int s = 1;
                while (Math.max(o.outWidth, o.outHeight) / s > 512) s *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = s;
                Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
                if (bmp != null) applyDecodedPhoto(bmp, photo, backdrop);
            } catch (Exception ignored) {}
            return;
        }
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                byte[] data;
                {
                    c = (HttpURLConnection) new URL(src).openConnection();
                    c.setConnectTimeout(5000);
                    c.setReadTimeout(5000);
                    if (c.getResponseCode() != 200) return;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (InputStream in = c.getInputStream()) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            if (out.size() > 2_000_000) return;
                        }
                    }
                    data = out.toByteArray();
                }
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                int s = 1;
                while (Math.max(o.outWidth, o.outHeight) / s > 512) s *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = s;
                Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o2);
                if (bmp == null) return;
                MAIN.post(() -> applyDecodedPhoto(bmp, photo, backdrop));
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }, "ol-call-photo").start();
    }
}
