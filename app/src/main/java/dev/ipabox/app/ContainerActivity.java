// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * Full-screen GPU container surface showing the running iOS display buffer and optionally
 * forwarding a requested bundleID launch once the guest runtime reaches home-ready.
 */
public final class ContainerActivity extends Activity {
    static final String EXTRA_BUNDLE_ID = "dev.ipabox.app.BUNDLE_ID";
    static final String EXTRA_APP_NAME = "dev.ipabox.app.APP_NAME";
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 2000;
    private static final long APP_SWITCH_SETTLE_MS = 420L;
    private static volatile String lastActiveBundleId;

    static void clearLastActiveBundle() {
        lastActiveBundleId = null;
    }

    private PanelLink link;
    private AudioLink sound;
    private VolumeLink volume;
    private CameraLink camera;
    private android.media.AudioManager audio;
    private int maxVolume = 1;
    private float guestVolume = -1f;
    private float sentVolume = -1f;
    private volatile long guestAt;
    private Thread bootWatch;
    private PanelView panel;
    private HomeReady homeReady;
    private String pendingBundleId;
    private volatile boolean kernelReadyForLaunch;

    private final Handler fpsHandler = new Handler(Looper.getMainLooper());
    private FrameLayout launchOverlay;
    private ImageView launchIconView;
    private TextView launchTitleView;
    private String activeLaunchBundleId;
    private String activeLaunchAppName;
    private String sessionBundleId;
    private String sessionAppName;
    private long launchOverlayShownAtMs;
    private long launchDispatchedAtMs;
    private long launchOkAtMs;
    private boolean launchOverlayFading;
    private boolean switchingFromOtherApp;
    private boolean launchOverlayFadeScheduled;
    private View edgeHandle;
    private LinearLayout controlPill;
    private TextView fpsLabel;
    private long lastFpsFrames;
    private long lastFpsTimeMs;
    private boolean activityStarted;
    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    private final Runnable fpsTick = new Runnable() {
        @Override
        public void run() {
            if (!activityStarted || controlPill == null || controlPill.getVisibility() != View.VISIBLE || fpsLabel == null) {
                return;
            }
            long nowFrames = DisplayLink.frames();
            long nowMs = SystemClock.uptimeMillis();
            long dt = nowMs - lastFpsTimeMs;
            if (dt > 0 && lastFpsTimeMs > 0) {
                int fps = Math.round((nowFrames - lastFpsFrames) * 1000f / dt);
                fpsLabel.setText(fps + " FPS");
            } else {
                fpsLabel.setText("-- FPS");
            }
            lastFpsFrames = nowFrames;
            lastFpsTimeMs = nowMs;
            fpsHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        BatteryLink.start(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        if (audio != null) {
            maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        }

        panel = new PanelView(this);
        link = new PanelLink(panel, this);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel, () -> dispatchPendingLaunch());
        FrameLayout root = new FrameLayout(this);
        root.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        launchOverlay = buildLaunchOverlay();
        root.addView(launchOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (ContainerSettings.isFloatingBarEnabled(this)) {
            attachFloatingControls(root);
        }
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        IpaInstaller.handle(this, intent, null);
        String bundle = intent.getStringExtra(EXTRA_BUNDLE_ID);
        String appName = intent.getStringExtra(EXTRA_APP_NAME);
        if (bundle != null && !bundle.isEmpty()) {
            switchingFromOtherApp = (lastActiveBundleId != null && !lastActiveBundleId.equals(bundle));
            sessionBundleId = bundle;
            sessionAppName = appName;
            showLaunchOverlay(bundle, appName);
            updateRecentsIdentity(bundle, appName);
            pendingBundleId = bundle;
            if (kernelReadyForLaunch && homeReady != null && homeReady.isReadyNow()) {
                dispatchPendingLaunch();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void updateRecentsIdentity(String bundleId, String fallbackName) {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            AppRegistry.AppInfo matched = AppRegistry.findApp(app, bundleId);
            String label = (fallbackName != null && !fallbackName.isEmpty())
                    ? fallbackName
                    : (matched != null ? matched.displayName : bundleId);
            Bitmap icon = null;
            if (matched != null) {
                icon = matched.icon != null ? matched.icon : HomeShortcuts.buildBadgedAdaptiveBitmap(matched);
            }
            final Bitmap finalIcon = icon;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    setTaskDescription(new ActivityManager.TaskDescription(label, finalIcon));
                    if (launchIconView != null && bundleId.equals(activeLaunchBundleId)) {
                        if (finalIcon != null) {
                            launchIconView.setImageBitmap(finalIcon);
                            launchIconView.setVisibility(View.VISIBLE);
                        }
                        if (launchTitleView != null) {
                            launchTitleView.setText(getString(R.string.launching_app, label));
                        }
                    }
                }
            });
        }, "recents-meta").start();
    }

    private synchronized void dispatchPendingLaunch() {
        if (pendingBundleId == null) return;
        final String target = pendingBundleId;
        pendingBundleId = null;
        final android.content.Context app = getApplicationContext();
        runOnUiThread(() -> startLaunchPolling(target));
        new Thread(() -> {
            ContainerBridge.clearLastLaunchResult(app);
            ContainerBridge.clearForegroundState(app);
            ContainerBridge.requestLaunch(app, target);
        }, "launch-app").start();
    }

    private void backWithoutGesture() {
        // Leave container warm in background and return to IpaBox home.
        finish();
    }

    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;

                    @Override
                    public void onBackStarted(BackEvent e) {
                        following = e.getSwipeEdge() != BackEvent.EDGE_RIGHT && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        following = false;
                        if (wasFollowing) panel.backEnd(true);
                        else backWithoutGesture();
                    }
                });
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
            return true;
        }
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: usage = PanelLink.USAGE_VOLUME_UP; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: usage = PanelLink.USAGE_VOLUME_DOWN; break;
            default: return super.dispatchKeyEvent(e);
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars()))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || insets.isVisible(WindowInsets.Type.navigationBars());
    }

    private void applyImmersiveMode() {
        if (isFinishing()) return;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
        if (panel != null) panel.refreshLayout();
    }

    @Override
    protected void onPause() {
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        } else {
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (sessionBundleId == null && pendingBundleId == null) {
            finish();
            return;
        }
        if (sessionBundleId != null && pendingBundleId == null && ContainerBridge.hasDirectLaunchDaemon(this)) {
            String fg = ContainerBridge.readForegroundState(getApplicationContext());
            if (fg != null) {
                String exitedPrefix = "EXITED " + sessionBundleId;
                String crashedPrefix = "CRASHED " + sessionBundleId;
                if (fg.equals(crashedPrefix) || fg.startsWith(crashedPrefix + " ")) {
                    sessionBundleId = null;
                    finish();
                    return;
                }
                if (fg.equals(exitedPrefix) || fg.startsWith(exitedPrefix + " ")) {
                    long elapsedMs = parseElapsedMs(fg, exitedPrefix);
                    if (elapsedMs >= 0 && elapsedMs < 2500L) {
                        sessionBundleId = null;
                        finish();
                        return;
                    }
                    showLaunchOverlay(sessionBundleId, sessionAppName);
                    pendingBundleId = sessionBundleId;
                } else {
                    fpsHandler.removeCallbacks(pollForegroundState);
                    fpsHandler.post(pollForegroundState);
                }
            } else {
                fpsHandler.removeCallbacks(pollForegroundState);
                fpsHandler.post(pollForegroundState);
            }
        }
        activityStarted = true;
        kernelReadyForLaunch = false;
        final android.content.Context app = getApplicationContext();
        final PanelLink startLink = link;
        final AudioLink startSound = new AudioLink(this);
        sound = startSound;
        new Thread(() -> {
            boolean first = Setup.firstBoot(app);
            Kernel.State state = Kernel.boot(app);
            int port = Kernel.panelPort;
            if (state != Kernel.State.FAILED && port > 0) {
                startLink.start(port);
                startSound.start(port + 1);
            }
            kernelReadyForLaunch = (state == Kernel.State.RUNNING);
            homeReady.start();
            if (state == Kernel.State.FAILED) {
                runOnUiThread(this::hideLaunchOverlayImmediate);
                String why = Kernel.why(app);
                panel.setStatus(app.getString(R.string.status_failed),
                        why != null ? why : app.getString(R.string.status_failed_detail));
            } else if (first) {
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app);
        }, "boot").start();
        volume = new VolumeLink(new java.io.File(getFilesDir(), "volume.sock").getPath(), this::onGuestVolume);
        volume.start();
        if (audio != null) {
            audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
            volumeHandler.postDelayed(volumePoll, 1000L);
        }
        try {
            camera = new CameraLink(this);
        } catch (java.io.IOException e) {
            Log.w("IpaBoxCamera", "Cannot serve camera", e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null) {
            camera.permissionResult(results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
    }

    private void watchBoot(android.content.Context app) {
        if (bootWatch != null && bootWatch.isAlive()) return;
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150 && activityStarted; i++) {
                SystemClock.sleep(2000L);
                if (!activityStarted) return;
                if (!Kernel.ended()) continue;
                String why = Kernel.why(app);
                runOnUiThread(this::hideLaunchOverlayImmediate);
                panel.setStatus(app.getString(R.string.status_failed),
                        why != null ? why : app.getString(R.string.status_failed_detail));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private final Handler volumeHandler = new Handler(Looper.getMainLooper());
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            if (!activityStarted || audio == null) return;
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = SystemClock.uptimeMillis() - guestAt < 1500L;
            if (!landing && (sentVolume < 0f || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000L);
        }
    };

    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = SystemClock.uptimeMillis();
        sentVolume = v;
        applyGuestVolume();
    }

    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0f || audio == null) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step) {
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
        }
    }

    @Override
    protected void onStop() {
        activityStarted = false;
        kernelReadyForLaunch = false;
        if (bootWatch != null) {
            bootWatch.interrupt();
            bootWatch = null;
        }
        volumeHandler.removeCallbacks(volumePoll);
        if (audio != null) audio.unregisterAudioDeviceCallback(deviceCallback);
        if (volume != null) {
            volume.stop();
            volume = null;
        }
        fpsHandler.removeCallbacks(fpsTick);
        fpsHandler.removeCallbacks(pollLaunchResult);
        fpsHandler.removeCallbacks(pollForegroundState);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        hideLaunchOverlayImmediate();
        if (sound != null) {
            sound.stop();
            sound = null;
        }
        if (link != null) link.stop();
        homeReady.stop();
        if (camera != null) {
            camera.close();
            camera = null;
        }
        link = new PanelLink(panel, this);
        panel.setLink(link);
        super.onStop();
    }

    private final Runnable fadeOutOverlayTask = this::fadeOutLaunchOverlay;

    private final Runnable pollLaunchResult = new Runnable() {
        @Override
        public void run() {
            String target = activeLaunchBundleId;
            if (!activityStarted || target == null || launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE) {
                return;
            }
            String result = ContainerBridge.readLastLaunchResult(getApplicationContext());
            String okPrefix = "OK " + target;
            String failPrefix = "FAIL " + target;
            if (result != null && (result.equals(okPrefix) || result.startsWith(okPrefix + " "))) {
                if (launchOkAtMs == 0L) launchOkAtMs = SystemClock.uptimeMillis();
                String fg = ContainerBridge.readForegroundState(getApplicationContext());
                if (fg != null && (fg.equals("ACTIVE " + target) || fg.startsWith("ACTIVE " + target + " "))) {
                    revealLaunchedApp(target);
                    return;
                }
                if (fg == null && SystemClock.uptimeMillis() - launchOkAtMs >= 1500L) {
                    revealLaunchedApp(target);
                    return;
                }
                fpsHandler.postDelayed(this, 50L);
                return;
            }
            if (result != null && (result.equals(failPrefix) || result.startsWith(failPrefix + " "))) {
                String reason = result.length() > failPrefix.length() ? result.substring(failPrefix.length()).trim() : "unknown";
                String label = (activeLaunchAppName != null && !activeLaunchAppName.isEmpty()) ? activeLaunchAppName : target;
                sessionBundleId = null;
                hideLaunchOverlayImmediate();
                Toast.makeText(ContainerActivity.this,
                        getString(R.string.direct_launch_failed, label, reason), Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            if (launchDispatchedAtMs > 0 && SystemClock.uptimeMillis() - launchDispatchedAtMs >= 12000L) {
                String label = (activeLaunchAppName != null && !activeLaunchAppName.isEmpty()) ? activeLaunchAppName : target;
                Log.w("IpaBox", target + " launch timed out without foreground, returning to IpaBox");
                sessionBundleId = null;
                hideLaunchOverlayImmediate();
                Toast.makeText(ContainerActivity.this,
                        getString(R.string.app_crashed_on_launch, label), Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            fpsHandler.postDelayed(this, 50L);
        }
    };

    private final Runnable pollForegroundState = new Runnable() {
        @Override
        public void run() {
            String target = sessionBundleId;
            if (!activityStarted || target == null || !ContainerBridge.hasDirectLaunchDaemon(ContainerActivity.this)) {
                return;
            }
            String state = ContainerBridge.readForegroundState(getApplicationContext());
            if (state != null) {
                String activePrefix = "ACTIVE " + target;
                String exitedPrefix = "EXITED " + target;
                String crashedPrefix = "CRASHED " + target;
                if (state.equals(activePrefix) || state.startsWith(activePrefix + " ")) {
                    revealLaunchedApp(target);
                } else if (state.equals(exitedPrefix) || state.startsWith(exitedPrefix + " ")) {
                    long elapsedMs = parseElapsedMs(state, exitedPrefix);
                    String label = (sessionAppName != null && !sessionAppName.isEmpty()) ? sessionAppName : target;
                    Log.i("IpaBox", target + " exited (" + elapsedMs + "ms), returning to IpaBox");
                    sessionBundleId = null;
                    hideLaunchOverlayImmediate();
                    if (elapsedMs >= 0 && elapsedMs < 2500L) {
                        Toast.makeText(ContainerActivity.this,
                                getString(R.string.app_exited_unexpectedly, label), Toast.LENGTH_LONG).show();
                    }
                    finish();
                    return;
                } else if (state.equals(crashedPrefix) || state.startsWith(crashedPrefix + " ")) {
                    long elapsedMs = parseElapsedMs(state, crashedPrefix);
                    String label = (sessionAppName != null && !sessionAppName.isEmpty()) ? sessionAppName : target;
                    Log.w("IpaBox", target + " crashed on launch (" + elapsedMs + "ms), returning to IpaBox");
                    sessionBundleId = null;
                    hideLaunchOverlayImmediate();
                    Toast.makeText(ContainerActivity.this,
                            getString(R.string.app_crashed_on_launch, label), Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
            }
            long nextPoll = (launchOverlay != null && launchOverlay.getVisibility() == View.VISIBLE
                    && !launchOverlayFading && !launchOverlayFadeScheduled)
                    ? 50L : 400L;
            fpsHandler.postDelayed(this, nextPoll);
        }
    };

    private static long parseElapsedMs(String line, String prefix) {
        if (line.length() <= prefix.length()) return -1L;
        String tail = line.substring(prefix.length()).trim();
        int space = tail.indexOf(' ');
        if (space >= 0) tail = tail.substring(0, space);
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private FrameLayout buildLaunchOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xFF0E1117);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(32), dp(32), dp(32), dp(32));

        launchIconView = new ImageView(this);
        launchIconView.setVisibility(View.GONE);
        launchIconView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        final float iconRadius = dp(19);
        launchIconView.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), iconRadius);
            }
        });
        launchIconView.setClipToOutline(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(84), dp(84));
        ilp.bottomMargin = dp(20);
        center.addView(launchIconView, ilp);

        launchTitleView = new TextView(this);
        launchTitleView.setTextColor(0xFFF5F5F7);
        launchTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        launchTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        launchTitleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(8);
        center.addView(launchTitleView, tlp);

        TextView subtitle = new TextView(this);
        subtitle.setText(R.string.launching_app_hint);
        subtitle.setTextColor(0xFF9EA4B0);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(24);
        center.addView(subtitle, slp);

        CupertinoSpinnerView spinner = new CupertinoSpinnerView(this);
        center.addView(spinner, new LinearLayout.LayoutParams(dp(30), dp(30)));

        overlay.addView(center, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return overlay;
    }

    private void showLaunchOverlay(String bundleId, String appName) {
        if (launchOverlay == null || !ContainerBridge.hasDirectLaunchDaemon(this)) return;
        fpsHandler.removeCallbacks(pollLaunchResult);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        activeLaunchBundleId = bundleId;
        activeLaunchAppName = appName;
        launchOverlayShownAtMs = SystemClock.uptimeMillis();
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        String label = (appName != null && !appName.isEmpty()) ? appName : bundleId;
        launchIconView.setImageDrawable(null);
        launchIconView.setVisibility(View.GONE);
        launchTitleView.setText(getString(R.string.launching_app, label));
        launchOverlay.animate().cancel();
        launchOverlayFading = false;
        launchOverlayFadeScheduled = false;
        launchOverlay.setClickable(true);
        launchOverlay.setFocusable(true);
        launchOverlay.setAlpha(1f);
        launchOverlay.setVisibility(View.VISIBLE);
    }

    private void revealLaunchedApp(String target) {
        lastActiveBundleId = target;
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE
                || launchOverlayFading || launchOverlayFadeScheduled) {
            return;
        }
        if (switchingFromOtherApp) {
            switchingFromOtherApp = false;
            launchOverlayFadeScheduled = true;
            fpsHandler.removeCallbacks(pollLaunchResult);
            fpsHandler.removeCallbacks(fadeOutOverlayTask);
            fpsHandler.postDelayed(fadeOutOverlayTask, APP_SWITCH_SETTLE_MS);
        } else {
            fadeOutLaunchOverlay();
        }
    }

    private void startLaunchPolling(String bundleId) {
        if (ContainerBridge.hasDirectLaunchDaemon(this) && sessionBundleId != null) {
            fpsHandler.removeCallbacks(pollForegroundState);
            fpsHandler.postDelayed(pollForegroundState, 50L);
        }
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE) return;
        if (activeLaunchBundleId != null && !activeLaunchBundleId.equals(bundleId)) return;
        activeLaunchBundleId = bundleId;
        launchDispatchedAtMs = SystemClock.uptimeMillis();
        fpsHandler.removeCallbacks(pollLaunchResult);
        fpsHandler.postDelayed(pollLaunchResult, 50L);
    }

    private void fadeOutLaunchOverlay() {
        fpsHandler.removeCallbacks(pollLaunchResult);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE || launchOverlayFading) return;
        launchOverlayFading = true;
        launchOverlayFadeScheduled = false;
        activeLaunchBundleId = null;
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        launchOverlay.setClickable(false);
        launchOverlay.setFocusable(false);
        launchOverlay.animate()
                .alpha(0f)
                .setDuration(120L)
                .withEndAction(() -> {
                    launchOverlayFading = false;
                    if (launchOverlay != null) {
                        launchOverlay.setVisibility(View.GONE);
                        launchOverlay.setAlpha(1f);
                    }
                })
                .start();
    }

    private void hideLaunchOverlayImmediate() {
        fpsHandler.removeCallbacks(pollLaunchResult);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        launchOverlayFading = false;
        launchOverlayFadeScheduled = false;
        activeLaunchBundleId = null;
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        if (launchOverlay != null) {
            launchOverlay.animate().cancel();
            launchOverlay.setClickable(false);
            launchOverlay.setFocusable(false);
            launchOverlay.setVisibility(View.GONE);
            launchOverlay.setAlpha(1f);
        }
    }

    private void attachFloatingControls(FrameLayout root) {
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(0x9914181E);
        handleBg.setCornerRadius(dp(4));
        handleBg.setStroke(dp(1), 0xCC3DDC84);
        handle.setBackground(handleBg);

        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(8), dp(52), Gravity.END | Gravity.CENTER_VERTICAL);
        hlp.rightMargin = dp(4);
        edgeHandle = handle;

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(10), dp(6), dp(8), dp(6));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xE614181E);
        pillBg.setCornerRadius(dp(16));
        pillBg.setStroke(dp(1.5f), 0xFF3DDC84);
        pill.setBackground(pillBg);
        pill.setVisibility(View.GONE);
        controlPill = pill;

        fpsLabel = new TextView(this);
        fpsLabel.setText("-- FPS");
        fpsLabel.setTextColor(0xFF3DDC84);
        fpsLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fpsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        fpsLabel.setPadding(dp(2), 0, dp(8), 0);
        pill.addView(fpsLabel);

        TextView homeBtn = pillAction(getString(R.string.overlay_home), 0xFFF5F5F7, 0xFF242A32);
        homeBtn.setOnClickListener(v -> backWithoutGesture());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.rightMargin = dp(6);
        pill.addView(homeBtn, btnLp);

        TextView stopBtn = pillAction(getString(R.string.overlay_stop), 0xFFFF6961, 0xFF2D1E22);
        stopBtn.setOnClickListener(v -> {
            new Thread(Kernel::shutdown, "overlay-stop").start();
            finish();
        });
        pill.addView(stopBtn, btnLp);

        TextView closeBtn = pillAction("×", 0xFF8E8E93, 0xFF242A32);
        closeBtn.setOnClickListener(v -> setOverlayExpanded(false));
        pill.addView(closeBtn);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        plp.rightMargin = dp(10);

        handle.setOnTouchListener(new View.OnTouchListener() {
            private float startRawY, startTransY;
            private boolean dragged;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startRawY = e.getRawY();
                        startTransY = v.getTranslationY();
                        dragged = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - startRawY;
                        if (Math.abs(dy) > dp(6)) dragged = true;
                        if (dragged) {
                            float limit = Math.max(dp(120), root.getHeight() * 0.35f);
                            float clamped = Math.max(-limit, Math.min(limit, startTransY + dy));
                            v.setTranslationY(clamped);
                            pill.setTranslationY(clamped);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!dragged) setOverlayExpanded(true);
                        return true;
                    default:
                        return false;
                }
            }
        });

        root.addView(handle, hlp);
        root.addView(pill, plp);
    }

    private void setOverlayExpanded(boolean expanded) {
        if (edgeHandle == null || controlPill == null) return;
        if (expanded) {
            edgeHandle.setVisibility(View.GONE);
            controlPill.setVisibility(View.VISIBLE);
            lastFpsFrames = DisplayLink.frames();
            lastFpsTimeMs = SystemClock.uptimeMillis();
            fpsLabel.setText("-- FPS");
            fpsHandler.removeCallbacks(fpsTick);
            fpsHandler.postDelayed(fpsTick, 1000L);
        } else {
            fpsHandler.removeCallbacks(fpsTick);
            controlPill.setVisibility(View.GONE);
            edgeHandle.setVisibility(View.VISIBLE);
        }
    }

    private TextView pillAction(String label, int textColor, int bgColor) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(5), dp(8), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(10));
        tv.setBackground(bg);
        return tv;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /**
     * Classic 12-spoke Apple-style activity indicator that advances while attached and visible.
     */
    private static final class CupertinoSpinnerView extends View {
        private static final int SPOKES = 12;
        private static final long FRAME_DELAY_MS = 80L;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int step;
        private boolean animating;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!animating) return;
                step = (step + 1) % SPOKES;
                invalidate();
                postDelayed(this, FRAME_DELAY_MS);
            }
        };

        CupertinoSpinnerView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        private void updateAnimationState() {
            boolean shouldRun = isAttachedToWindow()
                    && getWindowVisibility() == View.VISIBLE
                    && isShown();
            if (shouldRun == animating) return;
            animating = shouldRun;
            removeCallbacks(tick);
            if (shouldRun) {
                postDelayed(tick, FRAME_DELAY_MS);
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateAnimationState();
        }

        @Override
        protected void onDetachedFromWindow() {
            animating = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            updateAnimationState();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            updateAnimationState();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            int size = Math.min(w, h);
            if (size <= 0) return;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float inner = size * 0.23f;
            float outer = size * 0.45f;
            paint.setStrokeWidth(Math.max(2f, size * 0.088f));

            for (int i = 0; i < SPOKES; i++) {
                int dist = (step - i + SPOKES) % SPOKES;
                float fraction = 1f - (dist / (float) (SPOKES - 1));
                int alpha = Math.round((0.18f + 0.82f * fraction * fraction) * 255f);
                paint.setARGB(alpha, 0xEB, 0xEB, 0xF5);
                double rad = Math.toRadians(i * (360.0 / SPOKES) - 90.0);
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                canvas.drawLine(
                        cx + inner * cos,
                        cy + inner * sin,
                        cx + outer * cos,
                        cy + outer * sin,
                        paint
                );
            }
        }
    }
}
