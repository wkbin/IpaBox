// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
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

    private PanelLink link;
    private AudioLink sound;
    private PanelView panel;
    private HomeReady homeReady;
    private String pendingBundleId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel, () -> dispatchPendingLaunch());
        setContentView(panel);
        if (android.os.Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (android.os.Build.VERSION.SDK_INT >= 33) takeBack();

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
            updateRecentsIdentity(bundle, appName);
            pendingBundleId = bundle;
            if (homeReady != null && homeReady.isReadyNow()) dispatchPendingLaunch();
        }
    }

    @SuppressWarnings("deprecation")
    private void updateRecentsIdentity(String bundleId, String fallbackName) {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            AppRegistry.AppInfo matched = null;
            for (AppRegistry.AppInfo info : AppRegistry.scanUserApps(app)) {
                if (bundleId.equals(info.bundleId)) {
                    matched = info;
                    break;
                }
            }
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
                }
            });
        }, "recents-meta").start();
    }

    private synchronized void dispatchPendingLaunch() {
        if (pendingBundleId == null) return;
        String target = pendingBundleId;
        pendingBundleId = null;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> ContainerBridge.requestLaunch(app, target), "launch-app").start();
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

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            boolean first = Setup.firstBoot(app);
            Kernel.State state = Kernel.boot(app);
            homeReady.start();
            if (state == Kernel.State.FAILED)
                panel.setStatus(app.getString(R.string.status_failed), app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
        }, "boot").start();
        link.start();
        sound = new AudioLink();
        sound.start();
    }

    @Override
    protected void onStop() {
        sound.stop();
        link.stop();
        homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
