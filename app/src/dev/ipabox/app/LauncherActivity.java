// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * IpaBox Route-3 Android container home: manages IPA installation, lists installed iOS apps,
 * and launches them directly inside the full-screen container.
 */
public final class LauncherActivity extends Activity {
    private static final int PICK_IPA = 101;
    private static final int BG = 0xFF0A0B0E, CARD = 0xFF171920, CARD_ALT = 0xFF20242E,
            WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, GREEN = 0xFF3DDC84, AMBER = 0xFFFFB340;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private LinearLayout content;
    private TextView statusDot, statusText;
    private Button stopBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);

        root.addView(buildHeader());
        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(28));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (savedInstanceState == null) handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (IpaInstaller.ACTION.equals(action)) {
            IpaInstaller.handle(this, intent, () -> runOnUiThread(() -> {
                refreshAll();
                startActivity(new Intent(this, ContainerActivity.class));
            }));
        } else if (HomeShortcuts.ACTION_LAUNCH_APP.equals(action)) {
            String bundleId = intent.getStringExtra(ContainerActivity.EXTRA_BUNDLE_ID);
            String appName = intent.getStringExtra(ContainerActivity.EXTRA_APP_NAME);
            setIntent(new Intent());
            if (Setup.needed(this)) {
                startActivity(new Intent(this, SetupActivity.class));
                return;
            }
            if (bundleId != null && !bundleId.isEmpty()) {
                String label = (appName != null && !appName.isEmpty()) ? appName : bundleId;
                if (!ContainerBridge.hasDirectLaunchDaemon(this)) {
                    Toast.makeText(this, getString(R.string.direct_launch_fallback, label), Toast.LENGTH_LONG).show();
                }
                Intent i = new Intent(this, ContainerActivity.class);
                i.putExtra(ContainerActivity.EXTRA_BUNDLE_ID, bundleId);
                i.putExtra(ContainerActivity.EXTRA_APP_NAME, label);
                startActivity(i);
            }
        }
    }

    private View buildHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(20), dp(16), dp(16), dp(12));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(R.string.app_name);
        t.setTextColor(WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        titles.addView(t);

        TextView sub = new TextView(this);
        sub.setText(getString(R.string.launcher_subtitle) + " · v" + versionName());
        sub.setTextColor(GREY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        Button settings = chipButton(getString(R.string.settings_title), CARD, WHITE);
        settings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        bar.addView(settings);
        return bar;
    }

    private void refreshAll() {
        final android.content.Context app = getApplicationContext();
        io.execute(() -> {
            boolean setupNeeded = Setup.needed(app);
            boolean running = !setupNeeded && Kernel.isRunning();
            List<AppRegistry.AppInfo> userApps = setupNeeded ? java.util.Collections.emptyList() : AppRegistry.scanUserApps(app);
            List<AppRegistry.AppInfo> sysApps = setupNeeded ? java.util.Collections.emptyList() : AppRegistry.scanSystemApps(app);
            if (!setupNeeded) {
                HomeShortcuts.syncShortcuts(app, userApps, sysApps);
            }
            runOnUiThread(() -> render(setupNeeded, running, userApps, sysApps));
        });
    }

    private void render(boolean setupNeeded, boolean running,
                        List<AppRegistry.AppInfo> userApps, List<AppRegistry.AppInfo> sysApps) {
        content.removeAllViews();
        content.addView(buildStatusCard(setupNeeded, running));
        if (setupNeeded) {
            content.addView(buildSetupCard());
            return;
        }
        sectionTitle(getString(R.string.section_installed_apps));
        if (userApps.isEmpty()) {
            content.addView(buildEmptyCard());
        } else {
            addAppGrid(userApps);
        }
        if (!sysApps.isEmpty()) {
            sectionTitle(getString(R.string.section_system_apps));
            addAppGrid(sysApps);
        }
    }

    private View buildStatusCard(boolean setupNeeded, boolean running) {
        LinearLayout card = card(CARD);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusDot.setTextColor(setupNeeded ? AMBER : running ? GREEN : GREY);
        statusDot.setPadding(0, 0, dp(8), 0);
        top.addView(statusDot);

        statusText = new TextView(this);
        String mode = getString(ContainerSettings.isGpuEnabled(this) ? R.string.container_mode_gpu : R.string.container_mode_cpu);
        statusText.setText(setupNeeded ? getString(R.string.container_need_setup)
                : getString(running ? R.string.container_running : R.string.container_stopped, mode));
        statusText.setTextColor(WHITE);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusText.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(statusText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        card.addView(top);

        if (!setupNeeded) {
            LinearLayout actions = new LinearLayout(this);
            actions.setPadding(0, dp(14), 0, 0);

            Button importBtn = chipButton(getString(R.string.btn_import_ipa), GREEN, Color.BLACK);
            importBtn.setOnClickListener(v -> pickIpa());
            actions.addView(importBtn, rowBtnParams(0, dp(8)));

            Button desktopBtn = chipButton(getString(R.string.btn_open_desktop), CARD_ALT, WHITE);
            desktopBtn.setOnClickListener(v -> startActivity(new Intent(this, ContainerActivity.class)));
            actions.addView(desktopBtn, rowBtnParams(0, running ? dp(8) : 0));

            if (running) {
                stopBtn = chipButton(getString(R.string.btn_stop_container), CARD_ALT, 0xFFFF6961);
                stopBtn.setOnClickListener(v -> powerOffContainer());
                actions.addView(stopBtn, rowBtnParams(0, 0));
            }
            card.addView(actions);
        }
        return card;
    }

    private View buildSetupCard() {
        LinearLayout card = card(CARD);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
        if (lp != null) lp.topMargin = dp(14);
        TextView t = new TextView(this);
        t.setText(R.string.setup_card_title);
        t.setTextColor(WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(t);

        TextView d = new TextView(this);
        d.setText(R.string.setup_card_body);
        d.setTextColor(GREY);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        d.setPadding(0, dp(8), 0, dp(14));
        card.addView(d);

        Button b = chipButton(getString(R.string.btn_start_setup), GREEN, Color.BLACK);
        b.setOnClickListener(v -> startActivity(new Intent(this, SetupActivity.class)));
        card.addView(b);
        return card;
    }

    private View buildEmptyCard() {
        LinearLayout card = card(CARD);
        TextView t = new TextView(this);
        t.setText(R.string.no_ipa_apps_title);
        t.setTextColor(WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(t);
        TextView b = new TextView(this);
        b.setText(R.string.no_ipa_apps_body);
        b.setTextColor(GREY);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setPadding(0, dp(6), 0, 0);
        card.addView(b);
        return card;
    }

    private void addAppGrid(List<AppRegistry.AppInfo> apps) {
        for (int i = 0; i < apps.size(); i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(10);

            View left = buildAppTile(apps.get(i));
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
            lp1.rightMargin = dp(5);
            row.addView(left, lp1);

            if (i + 1 < apps.size()) {
                View right = buildAppTile(apps.get(i + 1));
                LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1);
                lp2.leftMargin = dp(5);
                row.addView(right, lp2);
            } else {
                row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
            }
            content.addView(row, rlp);
        }
    }

    private View buildAppTile(AppRegistry.AppInfo app) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(12), dp(12), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(14));
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null));
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setOnClickListener(v -> launchApp(app));
        tile.setOnLongClickListener(v -> {
            showAppMenu(app);
            return true;
        });

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        if (app.icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(app.icon);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable clip = new GradientDrawable();
            clip.setCornerRadius(dp(10));
            iv.setBackground(clip);
            iv.setClipToOutline(true);
            top.addView(iv, new LinearLayout.LayoutParams(dp(42), dp(42)));
        } else {
            TextView badge = new TextView(this);
            String ch = app.displayName.isEmpty() ? "?" : app.displayName.substring(0, 1).toUpperCase();
            badge.setText(ch);
            badge.setTextColor(WHITE);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setGravity(Gravity.CENTER);
            GradientDrawable bgIcon = new GradientDrawable();
            bgIcon.setColor(HomeShortcuts.tileColor(app.bundleId));
            bgIcon.setCornerRadius(dp(10));
            badge.setBackground(bgIcon);
            top.addView(badge, new LinearLayout.LayoutParams(dp(42), dp(42)));
        }

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setPadding(dp(10), 0, 0, 0);

        TextView name = new TextView(this);
        name.setText(app.displayName);
        name.setTextColor(WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(name);

        TextView sub = new TextView(this);
        sub.setText(app.version.isEmpty() ? app.bundleId : "v" + app.version);
        sub.setTextColor(GREY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setSingleLine();
        sub.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(sub);

        top.addView(meta, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        tile.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView pinBtn = new TextView(this);
        pinBtn.setText(R.string.app_pin_home);
        pinBtn.setTextColor(GREEN);
        pinBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pinBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pinBtn.setGravity(Gravity.CENTER);
        pinBtn.setPadding(dp(8), dp(5), dp(8), dp(5));
        GradientDrawable pinBg = new GradientDrawable();
        pinBg.setColor(CARD_ALT);
        pinBg.setCornerRadius(dp(8));
        pinBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), pinBg, null));
        pinBtn.setOnClickListener(v -> HomeShortcuts.pinToHomeScreen(this, app));
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pinLp.topMargin = dp(8);
        tile.addView(pinBtn, pinLp);
        return tile;
    }

    private void launchApp(AppRegistry.AppInfo app) {
        if (!ContainerBridge.hasDirectLaunchDaemon(this)) {
            Toast.makeText(this, getString(R.string.direct_launch_fallback, app.displayName), Toast.LENGTH_LONG).show();
        }
        Intent i = new Intent(this, ContainerActivity.class);
        i.putExtra(ContainerActivity.EXTRA_BUNDLE_ID, app.bundleId);
        i.putExtra(ContainerActivity.EXTRA_APP_NAME, app.displayName);
        startActivity(i);
    }

    private void showAppMenu(AppRegistry.AppInfo app) {
        boolean canUninstall = !app.system && ContainerBridge.hasDirectLaunchDaemon(this);
        String[] items = canUninstall
                ? new String[] {
                        getString(R.string.app_launch),
                        getString(R.string.app_pin_home_detail),
                        getString(R.string.app_uninstall)
                }
                : new String[] {
                        getString(R.string.app_launch),
                        getString(R.string.app_pin_home_detail)
                };
        String title = app.version.isEmpty()
                ? app.displayName
                : app.displayName + " · v" + app.version;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        launchApp(app);
                    } else if (which == 1) {
                        HomeShortcuts.pinToHomeScreen(this, app);
                    } else if (which == 2 && canUninstall) {
                        io.execute(() -> {
                            ContainerBridge.requestUninstall(getApplicationContext(), app.bundleId);
                            runOnUiThread(() -> Toast.makeText(
                                    this, getString(R.string.app_uninstalled, app.displayName),
                                    Toast.LENGTH_SHORT).show());
                        });
                    }
                })
                .setNegativeButton(R.string.back, null)
                .show();
    }

    private void pickIpa() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(pick, PICK_IPA);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_IPA || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String name = IpaInstaller.displayName(this, uri);
        if (name != null && !name.toLowerCase(java.util.Locale.ROOT).endsWith(".ipa")) {
            Toast.makeText(this, getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, getString(R.string.ipa_installing, name != null ? name : "IPA"), Toast.LENGTH_SHORT).show();
        Intent inst = new Intent(this, ContainerActivity.class).setAction(IpaInstaller.ACTION);
        inst.setClipData(android.content.ClipData.newRawUri(null, uri));
        inst.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(inst);
    }

    private void powerOffContainer() {
        Toast.makeText(this, R.string.container_stopping, Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            Kernel.shutdown();
            refreshAll();
        });
    }

    private LinearLayout card(int color) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(16));
        l.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        l.setLayoutParams(lp);
        return l;
    }

    private void sectionTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(GREY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(4), dp(8), dp(4), dp(8));
        content.addView(t);
    }

    private Button chipButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bgColor);
        g.setCornerRadius(dp(10));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), g, null));
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setMinimumHeight(dp(38));
        return b;
    }

    private LinearLayout.LayoutParams rowBtnParams(int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = left;
        lp.rightMargin = right;
        return lp;
    }

    private String versionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.1.0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0.1.0";
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
