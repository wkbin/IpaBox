// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Creates Android Home Screen pinned shortcuts and launcher dynamic shortcuts for installed
 * container iOS apps, with a crisp "iOS" container badge positioned inside the adaptive safe zone.
 */
final class HomeShortcuts {
    static final String ACTION_LAUNCH_APP = "dev.ipabox.app.LAUNCH_APP";
    private static final String ID_PREFIX = "ios_app_";
    private static final int ICON_SIZE = 256;

    static final int[] TILE_PALETTE = {
            0xFF2E7D32, 0xFF1565C0, 0xFF6A1B9A, 0xFFC62828, 0xFF00695C, 0xFFEF6C00
    };

    private HomeShortcuts() { }

    static int tileColor(String bundleId) {
        return TILE_PALETTE[Math.abs(bundleId.hashCode()) % TILE_PALETTE.length];
    }

    static Bitmap buildBadgedAdaptiveBitmap(AppRegistry.AppInfo app) {
        Bitmap out = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);

        if (app.icon != null) {
            Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            // Bleed to edges for full adaptive icon layer coverage across all launcher masks.
            canvas.drawBitmap(app.icon, null, new Rect(0, 0, ICON_SIZE, ICON_SIZE), imgPaint);
            canvas.drawBitmap(app.icon, null, new Rect(36, 36, 220, 220), imgPaint);
        } else {
            int base = tileColor(app.bundleId);
            int dark = darken(base, 0.72f);
            Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgPaint.setShader(new LinearGradient(0f, 0f, 0f, ICON_SIZE, base, dark, Shader.TileMode.CLAMP));
            canvas.drawRect(0f, 0f, ICON_SIZE, ICON_SIZE, bgPaint);

            String ch = app.displayName.isEmpty() ? "?" : app.displayName.substring(0, 1).toUpperCase();
            Paint letterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            letterPaint.setColor(0xFFF5F5F7);
            letterPaint.setTextSize(92f);
            letterPaint.setTypeface(Typeface.DEFAULT_BOLD);
            letterPaint.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = letterPaint.getFontMetrics();
            float y = (ICON_SIZE / 2f) - ((fm.ascent + fm.descent) / 2f);
            canvas.drawText(ch, ICON_SIZE / 2f, y, letterPaint);
        }

        // Top-right "iOS" container badge inside circular safe zone so it never collides with Android's
        // bottom-right app icon badge or clips under launcher masks.
        RectF pill = new RectF(126f, 64f, 186f, 94f);
        float radius = 15f;

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xEB11141B);
        fill.setShadowLayer(6f, 0f, 3f, 0x80000000);
        canvas.drawRoundRect(pill, radius, radius, fill);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(3f);
        stroke.setColor(0xFF3DDC84);
        canvas.drawRoundRect(pill, radius, radius, stroke);

        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(0xFFF5F5F7);
        text.setTextSize(19f);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics tfm = text.getFontMetrics();
        float ty = pill.centerY() - ((tfm.ascent + tfm.descent) / 2f);
        canvas.drawText("iOS", pill.centerX(), ty, text);

        return out;
    }

    static ShortcutInfo buildShortcutInfo(Context c, AppRegistry.AppInfo app) {
        Intent launch = new Intent(c, LauncherActivity.class)
                .setAction(ACTION_LAUNCH_APP)
                .putExtra(ContainerActivity.EXTRA_BUNDLE_ID, app.bundleId)
                .putExtra(ContainerActivity.EXTRA_APP_NAME, app.displayName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new ShortcutInfo.Builder(c, shortcutId(app.bundleId))
                .setShortLabel(app.displayName)
                .setLongLabel(app.displayName + " (iOS)")
                .setIcon(Icon.createWithAdaptiveBitmap(buildBadgedAdaptiveBitmap(app)))
                .setIntent(launch)
                .build();
    }

    static void pinToHomeScreen(Activity activity, AppRegistry.AppInfo app) {
        ShortcutManager sm = activity.getSystemService(ShortcutManager.class);
        if (sm == null || !sm.isRequestPinShortcutSupported()) {
            Toast.makeText(activity, R.string.shortcut_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        ShortcutInfo info = buildShortcutInfo(activity, app);
        try {
            String targetId = shortcutId(app.bundleId);
            for (ShortcutInfo pinned : sm.getPinnedShortcuts()) {
                if (targetId.equals(pinned.getId()) && pinned.isEnabled()) {
                    sm.updateShortcuts(Collections.singletonList(info));
                    Toast.makeText(activity, activity.getString(R.string.shortcut_updated, app.displayName),
                            Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            if (sm.requestPinShortcut(info, null)) {
                Toast.makeText(activity, activity.getString(R.string.shortcut_pin_requested, app.displayName),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(activity, R.string.shortcut_unsupported, Toast.LENGTH_LONG).show();
            }
        } catch (RuntimeException e) {
            Toast.makeText(activity, R.string.shortcut_unsupported, Toast.LENGTH_LONG).show();
        }
    }

    static void syncShortcuts(Context c, List<AppRegistry.AppInfo> userApps, List<AppRegistry.AppInfo> sysApps) {
        try {
            ShortcutManager sm = c.getSystemService(ShortcutManager.class);
            if (sm == null) return;

            int maxDyn = Math.min(3, userApps.size());
            List<ShortcutInfo> dynamic = new ArrayList<>(maxDyn);
            for (int i = 0; i < maxDyn; i++) {
                dynamic.add(buildShortcutInfo(c, userApps.get(i)));
            }
            sm.setDynamicShortcuts(dynamic);

            List<ShortcutInfo> pinned = sm.getPinnedShortcuts();
            if (pinned.isEmpty()) return;
            Map<String, AppRegistry.AppInfo> byId = new HashMap<>();
            for (AppRegistry.AppInfo app : userApps) byId.put(shortcutId(app.bundleId), app);
            for (AppRegistry.AppInfo app : sysApps) byId.put(shortcutId(app.bundleId), app);

            List<ShortcutInfo> updates = new ArrayList<>();
            List<String> reEnable = new ArrayList<>();
            List<String> gone = new ArrayList<>();
            for (ShortcutInfo s : pinned) {
                if (!s.getId().startsWith(ID_PREFIX)) continue;
                AppRegistry.AppInfo app = byId.get(s.getId());
                if (app != null) {
                    if (!s.isEnabled()) reEnable.add(s.getId());
                    updates.add(buildShortcutInfo(c, app));
                } else if (s.isEnabled()) {
                    gone.add(s.getId());
                }
            }
            if (!reEnable.isEmpty()) sm.enableShortcuts(reEnable);
            if (!updates.isEmpty()) sm.updateShortcuts(updates);
            if (!gone.isEmpty()) sm.disableShortcuts(gone, c.getString(R.string.shortcut_app_uninstalled));
        } catch (RuntimeException ignored) { }
    }

    /**
     * Android offers apps no way to delete a pinned Home Screen shortcut; the launcher owns it.
     * Disabling it is the supported path: launchers grey it out (many hide or drop it) and show
     * {@code R.string.shortcut_app_uninstalled} when tapped, so it can no longer start the container.
     */
    static void removeForApp(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return;
        try {
            ShortcutManager sm = c.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            List<String> ids = Collections.singletonList(shortcutId(bundleId));
            sm.removeDynamicShortcuts(ids);
            if (android.os.Build.VERSION.SDK_INT >= 30) sm.removeLongLivedShortcuts(ids);
            sm.disableShortcuts(ids, c.getString(R.string.shortcut_app_uninstalled));
        } catch (RuntimeException ignored) { }
    }

    private static String shortcutId(String bundleId) {
        return ID_PREFIX + bundleId;
    }

    private static int darken(int color, float factor) {
        int r = Math.round(Color.red(color) * factor);
        int g = Math.round(Color.green(color) * factor);
        int b = Math.round(Color.blue(color) * factor);
        return Color.argb(Color.alpha(color), r, g, b);
    }
}
