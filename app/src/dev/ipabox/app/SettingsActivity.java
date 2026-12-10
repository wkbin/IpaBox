// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * IpaBox container settings, runtime power-off, GPU/120Hz/backdrop toggles, log sharing,
 * and GPL-3.0-or-later license & upstream credits.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, ABOUT, LICENSES, TEXT }

    private static final int BG = 0xFF0A0B0E, WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93,
            GREEN = 0xFF3DDC84, RED = 0xFFFF453A, CARD = 0xFF171920, LINE = 0xFF2D313B;

    private Page page = Page.MAIN;
    private String textAsset;
    private TextView back, title, logsDetail, statusDetail;
    private LinearLayout body;
    private ScrollView scroll;
    private boolean collecting;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(12), dp(16), dp(4));
        back = new TextView(this);
        back.setText("‹");
        back.setTextSize(34);
        back.setTextColor(GREEN);
        back.setPadding(dp(8), 0, dp(12), dp(4));
        back.setOnClickListener(v -> goBack());
        bar.addView(back);
        title = new TextView(this);
        title.setTextSize(28);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (saved != null) {
            page = Page.valueOf(saved.getString("page", Page.MAIN.name()));
            textAsset = saved.getString("text");
        }
        if (Build.VERSION.SDK_INT >= 33) takeBack();
        render();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    private void goBack() {
        switch (page) {
            case MAIN: finish(); return;
            case TEXT: go(Page.LICENSES); return;
            default: go(Page.MAIN);
        }
    }

    private void go(Page p) {
        page = p;
        render();
        scroll.scrollTo(0, 0);
    }

    private void render() {
        body.removeAllViews();
        logsDetail = statusDetail = null;
        switch (page) {
            case MAIN: main(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
        }
    }

    private void main() {
        title.setText(R.string.settings_title);

        LinearLayout runtime = group(getString(R.string.settings_runtime_group));
        String mode = getString(ContainerSettings.isGpuEnabled(this) ? R.string.container_mode_gpu : R.string.container_mode_cpu);
        boolean up = Kernel.isRunning();
        statusDetail = row(runtime, getString(R.string.settings_status_label),
                getString(up ? R.string.container_running : R.string.container_stopped, mode),
                v -> render());
        row(runtime, getString(R.string.settings_power_off), getString(R.string.settings_power_off_detail), v -> {
            Toast.makeText(this, R.string.container_stopping, Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                Kernel.shutdown();
                runOnUiThread(this::render);
            }).start();
        });

        LinearLayout gfx = group(getString(R.string.settings_gpu_group));
        toggleRow(gfx, getString(R.string.settings_gpu_enable), getString(R.string.settings_gpu_enable_detail),
                ContainerSettings.isGpuEnabled(this), on -> ContainerSettings.setGpuEnabled(this, on));
        toggleRow(gfx, getString(R.string.settings_hz_enable), getString(R.string.settings_hz_enable_detail),
                ContainerSettings.isHighRefreshEnabled(this), on -> ContainerSettings.setHighRefreshEnabled(this, on));
        toggleRow(gfx, getString(R.string.settings_backdrop_disable), getString(R.string.settings_backdrop_disable_detail),
                ContainerSettings.isDisableBackdropCompute(this), on -> ContainerSettings.setDisableBackdropCompute(this, on));

        LinearLayout diag = group(null);
        logsDetail = row(diag, getString(R.string.settings_logs), getString(R.string.settings_logs_detail), v -> shareLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);

        LinearLayout info = group(null);
        row(info, getString(R.string.settings_about), getString(R.string.settings_version, version()), v -> go(Page.ABOUT));
        row(info, getString(R.string.settings_licenses), "GPL-3.0-or-later", v -> go(Page.LICENSES));
    }

    private void about() {
        title.setText(R.string.settings_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, "IpaBox", 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        paragraph(getString(R.string.about_body));
        paragraph(getString(R.string.about_firmware));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "iDroid (tiann/iDroid)", "GPL-3.0-or-later",
                v -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/tiann/iDroid"))));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/steelbrain/reims-vgpu"))));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/steelbrain/metal2vulkan"))));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, readAsset(textAsset), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    private void shareLogs() {
        if (collecting) return;
        collecting = true;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (logsDetail != null) {
                    logsDetail.setText(z != null ? getString(R.string.settings_logs_detail) : getString(R.string.logs_failed, err));
                    logsDetail.setTextColor(z != null ? GREY : RED);
                }
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- IpaBox: ").append(versionOf(c)).append('\n');
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        s.append("- GPU: ").append(ContainerSettings.isGpuEnabled(c) ? "on" : "off")
                .append(", 120Hz: ").append(ContainerSettings.isHighRefreshEnabled(c) ? "on" : "off")
                .append(", DisableBackdropCompute: ").append(ContainerSettings.isDisableBackdropCompute(c) ? "on" : "off").append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", runtime ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        return s.toString();
    }

    private String version() {
        return versionOf(this);
    }

    private static String versionOf(android.content.Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.1.0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0.1.0";
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        parent.addView(t);
        return t;
    }

    private void paragraph(CharSequence s) {
        TextView t = label(body, s, 14, GREY);
        t.setPadding(dp(4), dp(16), dp(4), 0);
    }

    private LinearLayout group(String heading) {
        if (heading != null) {
            TextView h = label(body, heading, 13, GREY);
            h.setPadding(dp(16), dp(20), dp(16), 0);
        }
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        g.setBackground(bg);
        g.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(heading != null ? 8 : 16);
        body.addView(g, lp);
        return g;
    }

    private void addDivider(LinearLayout group) {
        if (group.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor(LINE);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1);
            lp.leftMargin = dp(16);
            group.addView(line, lp);
        }
    }

    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        addDivider(group);
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(12), dp(12));
        r.setMinimumHeight(dp(52));
        r.setBackground(ripple());
        r.setOnClickListener(click);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        label(texts, label, 16, WHITE);
        TextView d = detail != null ? label(texts, detail, 13, GREY) : null;
        r.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextSize(22);
        chevron.setTextColor(GREY);
        chevron.setPadding(dp(8), 0, 0, dp(2));
        r.addView(chevron);
        group.addView(r);
        return d;
    }

    interface ToggleListener {
        void onChanged(boolean value);
    }

    private void toggleRow(LinearLayout group, String label, String detail, boolean initial, ToggleListener listener) {
        addDivider(group);
        final boolean[] state = {initial};
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));
        r.setMinimumHeight(dp(52));
        r.setBackground(ripple());
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        label(texts, label, 16, WHITE);
        label(texts, detail, 13, GREY);
        r.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView badge = new TextView(this);
        badge.setTextSize(13);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setText(state[0] ? R.string.toggle_on : R.string.toggle_off);
        badge.setTextColor(state[0] ? GREEN : GREY);
        badge.setPadding(dp(8), 0, 0, 0);
        r.addView(badge);
        r.setOnClickListener(v -> {
            state[0] = !state[0];
            listener.onChanged(state[0]);
            badge.setText(state[0] ? R.string.toggle_on : R.string.toggle_off);
            badge.setTextColor(state[0] ? GREEN : GREY);
        });
        group.addView(r);
    }

    private Drawable ripple() {
        return new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null,
                new android.graphics.drawable.ColorDrawable(Color.WHITE));
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }
}
